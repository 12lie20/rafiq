package com.rafiq.gemini;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Raw WebSocket client for the Gemini Live API (BidiGenerateContent).
 * No SDK: JDK HttpClient WebSocket + Gson (bundled with Minecraft).
 *
 * Protocol notes (verified against Google docs, 2026-12-30):
 *  - Endpoint: wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent
 *  - Model gemini-4-live: text/image/audio/video in, text+audio out,
 *    NON_BLOCKING function calling in default (fast) mode.
 *  - Audio in: raw PCM16 mono 16 kHz, mime audio/pcm;rate=16000, 20-40 ms chunks.
 *  - Audio out: raw PCM16 mono 24 kHz.
 *  - Video frames: realtimeInput.video image/jpeg.
 *  - serverContent.interrupted=true => drop buffered playback immediately.
 *  - contextWindowCompression extends sessions past the 15 min / 2 min limits;
 *    sessionResumption + goAway handle the ~60 min connection lifetime.
 *  - 120 s client-inactivity timeout (close 1008): keepalive frames or a
 *    clean close + reconnect are required. Ping/pong does not count.
 */
public final class GeminiLiveClient {
    private static final Gson GSON = new Gson();
    private static final String ENDPOINT =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent";

    public interface Listener {
        void onSetupComplete();
        void onAudio(byte[] pcm24k);
        void onInterrupted();
        void onTurnComplete();
        void onInputTranscript(String text);
        void onOutputTranscript(String text);
        void onToolCall(String id, String name, JsonObject args);
        void onGoAway(String timeLeft);
        void onResumptionHandle(String handle);
        void onUsage(long totalTokenCount);
        void onClosed(int code, String reason);
        void onError(String message);
    }

    private final Listener listener;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();
    private volatile WebSocket socket;
    private final AtomicBoolean open = new AtomicBoolean(false);
    private final AtomicBoolean setupDone = new AtomicBoolean(false);
    /** Serialises sends: WebSocket allows only one outstanding send. */
    private CompletableFuture<WebSocket> sendChain = CompletableFuture.completedFuture(null);
    private final Object sendLock = new Object();

    /** Set false if the server ever rejects the scheduling field. */
    public volatile boolean useScheduling = true;

    public GeminiLiveClient(Listener listener) {
        this.listener = listener;
    }

    public boolean isOpen() { return open.get(); }
    public boolean isSetupDone() { return setupDone.get(); }

    /**
     * @param setupLevel 0 = full setup, 1 = minimal (fallback if the server
     *                   rejects an optional field), 2 = bare essentials.
     */
    public void connect(String apiKey, String model, String voice, String resumptionHandle, int setupLevel) {
        closeQuietly();
        setupDone.set(false);
        http.newWebSocketBuilder()
                .header("x-goog-api-key", apiKey)
                .connectTimeout(Duration.ofSeconds(15))
                .buildAsync(URI.create(ENDPOINT), new WebSocket.Listener() {
                    private final StringBuilder partial = new StringBuilder();
                    private final java.io.ByteArrayOutputStream binaryBuf =
                            new java.io.ByteArrayOutputStream();
                    @Override
                    public void onOpen(WebSocket ws) {
                        socket = ws;
                        open.set(true);
                        ws.request(1);
                        send(buildSetup(model, voice, resumptionHandle, setupLevel));
                    }

                    @Override
                    public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                        if (ws != socket) return null;
                        partial.append(data);
                        if (last) {
                            String msg = partial.toString();
                            partial.setLength(0);
                            handleMessage(msg);
                        }
                        ws.request(1);
                        return null;
                    }

                    @Override
                    public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
                        if (ws != socket) return null;
                        // Server may send JSON as binary frames.
                        byte[] bytes = new byte[data.remaining()];
                        data.get(bytes);
                        binaryBuf.write(bytes, 0, bytes.length);
                        if (last) {
                            String msg = binaryBuf.toString(java.nio.charset.StandardCharsets.UTF_8);
                            binaryBuf.reset();
                            handleMessage(msg);
                        }
                        ws.request(1);
                        return null;
                    }

                    @Override
                    public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
                        if (ws != socket) return null;
                        open.set(false);
                        setupDone.set(false);
                        listener.onClosed(statusCode, reason == null ? "" : reason);
                        return null;
                    }

                    @Override
                    public void onError(WebSocket ws, Throwable error) {
                        if (ws != socket) return;
                        open.set(false);
                        setupDone.set(false);
                        listener.onError(String.valueOf(error.getMessage()));
                    }
                })
                .exceptionally(e -> {
                    open.set(false);
                    listener.onError(rootMessage(e));
                    return null;
                });
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null) t = t.getCause();
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }

    public void closeQuietly() {
        WebSocket ws = socket;
        socket = null;
        open.set(false);
        setupDone.set(false);
        if (ws != null) {
            try {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye")
                        .orTimeout(300, java.util.concurrent.TimeUnit.MILLISECONDS)
                        .exceptionally(e -> { try { ws.abort(); } catch (Exception ignored) {} return null; });
            } catch (Exception ignored) {
                try { ws.abort(); } catch (Exception ignored2) {}
            }
        }
    }

    // ---------------------------------------------------------------- setup

    private String buildSetup(String model, String voice, String resumptionHandle, int level) {
        JsonObject setup = new JsonObject();
        setup.addProperty("model", "models/" + model);

        JsonObject gen = new JsonObject();
        JsonArray modalities = new JsonArray();
        modalities.add("AUDIO");
        gen.add("responseModalities", modalities);
        JsonObject speech = new JsonObject();
        JsonObject voiceCfg = new JsonObject();
        JsonObject prebuilt = new JsonObject();
        prebuilt.addProperty("voiceName", voice);
        voiceCfg.add("prebuiltVoiceConfig", prebuilt);
        speech.add("voiceConfig", voiceCfg);
        gen.add("speechConfig", speech);
        setup.add("generationConfig", gen);

        JsonObject sys = new JsonObject();
        JsonArray parts = new JsonArray();
        JsonObject part = new JsonObject();
        part.addProperty("text", Persona.systemInstruction());
        parts.add(part);
        sys.add("parts", parts);
        setup.add("systemInstruction", sys);

        if (level <= 1) {
            setup.add("tools", buildTools());
        }
        if (level == 0) {
            setup.add("inputAudioTranscription", new JsonObject());
            setup.add("outputAudioTranscription", new JsonObject());
            JsonObject compression = new JsonObject();
            compression.add("slidingWindow", new JsonObject());
            setup.add("contextWindowCompression", compression);
            JsonObject resumption = new JsonObject();
            if (resumptionHandle != null && !resumptionHandle.isEmpty()) {
                resumption.addProperty("handle", resumptionHandle);
            }
            setup.add("sessionResumption", resumption);
        }

        JsonObject root = new JsonObject();
        root.add("setup", setup);
        return GSON.toJson(root);
    }

    private JsonArray buildTools() {
        JsonArray decls = new JsonArray();

        decls.add(function("look_at_screen",
                "التقط صورة جديدة الآن من شاشة صاحبك واعرضها عليك. نادِ هذه الأداة فوراً كلما سألك صاحبك عن أي شيء بصري أو احتجت تتأكد مما يظهر أمامه الآن، بعد ما تتفاعل بصوتك بجملة عفوية قصيرة أثناء الفحص. لا تعطِ إجابة بصرية قبل وصول نتيجتها.",
                new JsonObject()));

        decls.add(function("get_game_state",
                "اجلب بيانات اللعبة الداخلية الحالية: الموقع، الاتجاه، المنطقة الحيوية، الوقت، الطقس، الصحة، الجوع، العنصر باليد، وأقرب الكائنات. هذه بيانات داخلية وليست رؤية؛ لا تدّعِ أنك رأيت شيئاً اعتماداً عليها وحدها.",
                new JsonObject()));

        JsonObject noteProps = new JsonObject();
        JsonObject noteProp = new JsonObject();
        noteProp.addProperty("type", "STRING");
        noteProp.addProperty("description", "ملاحظة قصيرة تستحق الحفظ عن صاحبك أو عالمه أو خططه");
        noteProps.add("note", noteProp);
        JsonObject noteParams = new JsonObject();
        noteParams.addProperty("type", "OBJECT");
        noteParams.add("properties", noteProps);
        JsonArray required = new JsonArray();
        required.add("note");
        noteParams.add("required", required);
        decls.add(function("remember_note",
                "احفظ ملاحظة مهمة عن صاحبك أو عالمه لتتذكرها في جلسات قادمة. استخدمها بصمت دون إعلان.",
                noteParams));

        JsonObject moveProps = new JsonObject();
        JsonObject modeProp = new JsonObject();
        modeProp.addProperty("type", "STRING");
        modeProp.addProperty("description", "follow = امش معي/لحقني، stay = وقف/خلك هنا، come = تعال هنا/اطلع لي، go = روح قدام/روح للشجرة ذيك/تقدم، attack = اضربهم/هاجم/ادعسهم");
        JsonArray modeEnum = new JsonArray();
        modeEnum.add("follow"); modeEnum.add("stay"); modeEnum.add("come"); modeEnum.add("go"); modeEnum.add("attack");
        modeProp.add("enum", modeEnum);
        moveProps.add("mode", modeProp);
        JsonObject distProp = new JsonObject();
        distProp.addProperty("type", "NUMBER");
        distProp.addProperty("description", "لـgo بس: كم بلوك يتدحرج قدام باتجاه نظر صاحبك، قدّرها من الصورة، الافتراضي 8");
        moveProps.add("distance", distProp);
        JsonObject moveParams = new JsonObject();
        moveParams.addProperty("type", "OBJECT");
        moveParams.add("properties", moveProps);
        JsonArray moveRequired = new JsonArray();
        moveRequired.add("mode");
        moveParams.add("required", moveRequired);
        decls.add(function("set_movement",
                "حرّك جسمك الكروي الذهبي اللي يتدحرج جنب صاحبك. نادِها فوراً إذا قال امش معي (follow)، وقف (stay)، تعال هنا (come)، روح للشجرة/تقدم قدام (go مع distance)، اضربهم (attack). ممنوع تقول إنك تحركت أو ضربت بدون ما تناديها فعلياً. رد بجملة قصيرة طبيعية بنفس اللحظة.",
                moveParams));

        JsonObject tool = new JsonObject();
        tool.add("functionDeclarations", decls);
        JsonArray tools = new JsonArray();
        tools.add(tool);
        return tools;
    }

    private JsonObject function(String name, String description, JsonObject params) {
        JsonObject fn = new JsonObject();
        fn.addProperty("name", name);
        fn.addProperty("description", description);
        if (params.size() == 0) {
            JsonObject empty = new JsonObject();
            empty.addProperty("type", "OBJECT");
            empty.add("properties", new JsonObject());
            fn.add("parameters", empty);
        } else {
            fn.add("parameters", params);
        }
        // Async: the model keeps talking (the natural filler) while we work.
        fn.addProperty("behavior", "NON_BLOCKING");
        return fn;
    }

    // ---------------------------------------------------------------- sends

    private void send(String json) {
        WebSocket ws = socket;
        if (ws == null || !open.get()) return;
        synchronized (sendLock) {
            sendChain = sendChain
                    .exceptionally(e -> null)
                    .thenCompose(ignored -> {
                        WebSocket current = socket;
                        if (current == null || !open.get()) return CompletableFuture.completedFuture(null);
                        return current.sendText(json, true);
                    });
        }
    }

    public void sendAudio(byte[] pcm16k) {
        if (!setupDone.get()) return;
        JsonObject audio = new JsonObject();
        audio.addProperty("data", Base64.getEncoder().encodeToString(pcm16k));
        audio.addProperty("mimeType", "audio/pcm;rate=16000");
        JsonObject input = new JsonObject();
        input.add("audio", audio);
        JsonObject root = new JsonObject();
        root.add("realtimeInput", input);
        send(GSON.toJson(root));
    }

    public void sendAudioStreamEnd() {
        if (!setupDone.get()) return;
        JsonObject input = new JsonObject();
        input.addProperty("audioStreamEnd", true);
        JsonObject root = new JsonObject();
        root.add("realtimeInput", input);
        send(GSON.toJson(root));
    }

    public void sendFrame(byte[] jpeg) {
        if (!setupDone.get()) return;
        JsonObject video = new JsonObject();
        video.addProperty("data", Base64.getEncoder().encodeToString(jpeg));
        video.addProperty("mimeType", "image/jpeg");
        JsonObject input = new JsonObject();
        input.add("video", video);
        JsonObject root = new JsonObject();
        root.add("realtimeInput", input);
        send(GSON.toJson(root));
    }

    /** Background context that must not trigger a reply by itself. */
    public void sendContext(String text) {
        sendClientContent(text, false);
    }

    /** Urgent game event: interrupts current generation so he can warn. */
    public void sendUrgentEvent(String text) {
        sendClientContent(text, true);
    }

    private void sendClientContent(String text, boolean turnComplete) {
        if (!setupDone.get()) return;
        JsonObject part = new JsonObject();
        part.addProperty("text", text);
        JsonArray parts = new JsonArray();
        parts.add(part);
        JsonObject turn = new JsonObject();
        turn.addProperty("role", "user");
        turn.add("parts", parts);
        JsonArray turns = new JsonArray();
        turns.add(turn);
        JsonObject content = new JsonObject();
        content.add("turns", turns);
        content.addProperty("turnComplete", turnComplete);
        JsonObject root = new JsonObject();
        root.add("clientContent", content);
        send(GSON.toJson(root));
    }

    public void sendToolResponse(String id, String name, JsonObject response, boolean interrupt) {
        JsonObject fr = new JsonObject();
        if (id != null) fr.addProperty("id", id);
        fr.addProperty("name", name);
        fr.add("response", response);
        if (useScheduling) {
            fr.addProperty("scheduling", interrupt ? "INTERRUPT" : "WHEN_IDLE");
        }
        JsonArray responses = new JsonArray();
        responses.add(fr);
        JsonObject toolResponse = new JsonObject();
        toolResponse.add("functionResponses", responses);
        JsonObject root = new JsonObject();
        root.add("toolResponse", toolResponse);
        send(GSON.toJson(root));
    }

    // ------------------------------------------------------------- receiving

    private void handleMessage(String msg) {
        JsonObject root;
        try {
            root = JsonParser.parseString(msg).getAsJsonObject();
        } catch (Exception e) {
            return;
        }
        try {
            if (root.has("setupComplete")) {
                setupDone.set(true);
                listener.onSetupComplete();
            }
            if (root.has("serverContent")) {
                JsonObject sc = root.getAsJsonObject("serverContent");
                if (sc.has("interrupted") && sc.get("interrupted").getAsBoolean()) {
                    listener.onInterrupted();
                }
                if (sc.has("modelTurn")) {
                    JsonObject turn = sc.getAsJsonObject("modelTurn");
                    if (turn.has("parts")) {
                        for (var el : turn.getAsJsonArray("parts")) {
                            JsonObject p = el.getAsJsonObject();
                            if (p.has("inlineData")) {
                                JsonObject inline = p.getAsJsonObject("inlineData");
                                if (inline.has("data")) {
                                    listener.onAudio(Base64.getDecoder().decode(inline.get("data").getAsString()));
                                }
                            }
                        }
                    }
                }
                if (sc.has("inputTranscription")) {
                    JsonObject t = sc.getAsJsonObject("inputTranscription");
                    if (t.has("text")) listener.onInputTranscript(t.get("text").getAsString());
                }
                if (sc.has("outputTranscription")) {
                    JsonObject t = sc.getAsJsonObject("outputTranscription");
                    if (t.has("text")) listener.onOutputTranscript(t.get("text").getAsString());
                }
                if (sc.has("turnComplete") && sc.get("turnComplete").getAsBoolean()) {
                    listener.onTurnComplete();
                }
            }
            if (root.has("toolCall")) {
                JsonObject tc = root.getAsJsonObject("toolCall");
                if (tc.has("functionCalls")) {
                    for (var el : tc.getAsJsonArray("functionCalls")) {
                        JsonObject call = el.getAsJsonObject();
                        String id = call.has("id") ? call.get("id").getAsString() : null;
                        String name = call.has("name") ? call.get("name").getAsString() : "";
                        JsonObject args = call.has("args") && call.get("args").isJsonObject()
                                ? call.getAsJsonObject("args") : new JsonObject();
                        listener.onToolCall(id, name, args);
                    }
                }
            }
            if (root.has("goAway")) {
                JsonObject g = root.getAsJsonObject("goAway");
                listener.onGoAway(g.has("timeLeft") ? g.get("timeLeft").getAsString() : "");
            }
            if (root.has("sessionResumptionUpdate")) {
                JsonObject u = root.getAsJsonObject("sessionResumptionUpdate");
                if (u.has("newHandle")) {
                    listener.onResumptionHandle(u.get("newHandle").getAsString());
                }
            }
            if (root.has("usageMetadata")) {
                JsonObject u = root.getAsJsonObject("usageMetadata");
                if (u.has("totalTokenCount")) {
                    listener.onUsage(u.get("totalTokenCount").getAsLong());
                }
            }
        } catch (Exception ignored) {
            // A malformed field must never kill the session thread.
        }
    }

    public static List<String> knownVoices() {
        return List.of(com.rafiq.config.RafiqConfig.VOICES);
    }
}
