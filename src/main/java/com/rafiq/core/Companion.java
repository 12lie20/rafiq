package com.rafiq.core;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.rafiq.audio.MicCapture;
import com.rafiq.audio.PositionalSpeaker;
import com.rafiq.config.RafiqConfig;
import com.rafiq.game.GameState;
import com.rafiq.gemini.GeminiLiveClient;
import com.rafiq.vision.ScreenCapture;
import net.minecraft.client.MinecraftClient;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Orchestrates everything: session lifecycle, mic/speaker, ambient vision,
 * tool calls, danger alerts, usage budget, transcript and memory.
 *
 * Threading: the game thread only queues captures and reads game state;
 * audio, network and encoding all run on their own threads.
 */
public final class Companion implements GeminiLiveClient.Listener {
    public enum State { OFF, CONNECTING, LISTENING, SPEAKING, SLEEPING, ERROR }

    private static final Companion INSTANCE = new Companion();
    public static Companion get() { return INSTANCE; }

    private final RafiqConfig config = RafiqConfig.get();
    private final GeminiLiveClient gemini = new GeminiLiveClient(this);
    private final PositionalSpeaker speaker = new PositionalSpeaker();
    private final MicCapture mic = new MicCapture(this::onMicChunk, this::onSpeechStart, this::onSpeechEnd);
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "rafiq-scheduler");
        t.setDaemon(true);
        return t;
    });

    private volatile State state = State.OFF;
    private volatile String statusDetail = "";
    private volatile boolean wantConnected;
    private volatile int setupLevel = 0;
    private volatile String resumptionHandle;
    private volatile int reconnectAttempts;
    private volatile long lastClientActivityAt;
    private volatile long lastFrameSentAt;
    private volatile long lastDangerAlertAt;
    private volatile long lastContextSentAt;
    private volatile boolean userSpeaking;
    private volatile boolean pushToTalkHeld;

    private ScreenCapture.Frame lastSentFrame;
    private double lastYaw, lastPitch, lastX, lastY, lastZ;
    private boolean hasLastPose;

    /** Audio captured while (re)connecting, flushed on setup complete. */
    private final Deque<byte[]> pendingAudio = new ArrayDeque<>();
    private static final int MAX_PENDING_CHUNKS = 120; // ~3.8 s

    /** Sliding-window token usage for the 65,000 TPM free-tier budget. */
    private final Deque<long[]> usageSamples = new ArrayDeque<>(); // [timeMs, totalTokens]
    private volatile long lastTotalTokens;
    public static final long TPM_BUDGET = 65_000;

    private final List<String> transcript = new ArrayList<>();
    private String currentInputLine = "";
    private String currentOutputLine = "";

    private Companion() {
        scheduler.scheduleAtFixedRate(this::housekeeping, 1, 1, TimeUnit.SECONDS);
    }

    // ------------------------------------------------------------ lifecycle

    public synchronized void setEnabled(boolean enabled) {
        config.companionEnabled = enabled;
        config.save();
        if (enabled) start();
        else stop();
    }

    public boolean isEnabled() { return config.companionEnabled; }
    public State state() { return state; }
    public String statusDetail() { return statusDetail; }

    public synchronized void start() {
        if (!config.hasApiKey()) {
            state = State.ERROR;
            statusDetail = "No API key - open settings (F8)";
            return;
        }
        wantConnected = true;
        com.rafiq.orb.OrbCompanion.get().setVisible(config.orbEnabled);
        com.rafiq.orb.OrbCompanion.get().setMode(
                "stay".equals(config.orbMode)
                        ? com.rafiq.orb.OrbCompanion.Mode.STAY
                        : com.rafiq.orb.OrbCompanion.Mode.FOLLOW);
        RafiqLog.session("start model=" + config.model + " voice=" + config.voice
                + " mode=" + (config.continuousListening ? "continuous" : "push-to-talk")
                + " vision=" + config.visionEnabled + " gateThreshold=" + config.micGateThreshold
                + " micDevice='" + config.micDevice + "' speakerDevice='" + config.speakerDevice
                + "' apiKeyPresent=" + config.hasApiKey());
        try {
            speaker.setVolume(config.volume);
            speaker.setPreferredDevice(config.speakerDevice);
            mic.setThreshold(config.micGateThreshold);
            mic.setPushToTalkMode(!config.continuousListening);
            mic.setMuted(config.micMuted);
            mic.start(config.micDevice);
        } catch (Exception e) {
            state = State.ERROR;
            statusDetail = "Audio device error: " + e.getMessage();
            RafiqLog.error("audio device: " + e);
            return;
        }
        connect();
    }

    public synchronized void stop() {
        wantConnected = false;
        speaker.close();
        com.rafiq.orb.OrbCompanion.get().setVisible(false);
        gemini.closeQuietly();
        mic.stop();
        speaker.interrupt();
        saveMemory();
        state = State.OFF;
        statusDetail = "";
    }

    /** Restart audio+session after settings change. */
    public synchronized void restart() {
        if (!config.companionEnabled) return;
        currentInputLine = "";
        currentOutputLine = "";
        gemini.closeQuietly();
        mic.stop();
        speaker.interrupt();
        setupLevel = 0;
        resumptionHandle = null;
        start();
    }

    private void connect() {
        if (!wantConnected) return;
        state = State.CONNECTING;
        statusDetail = setupLevel == 0 ? "" : "retrying with simpler setup";
        RafiqLog.session("connecting setupLevel=" + setupLevel + " resuming=" + (resumptionHandle != null));
        gemini.connect(config.effectiveApiKey(), config.model, config.voice, resumptionHandle, setupLevel);
    }

    private void scheduleReconnect(long delayMs) {
        if (!wantConnected) return;
        scheduler.schedule(() -> {
            if (wantConnected && !gemini.isOpen()) connect();
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    // ------------------------------------------------------------------ mic

    public void setPushToTalkHeld(boolean held) {
        boolean was = pushToTalkHeld;
        pushToTalkHeld = held;
        mic.setPushToTalkHeld(held && !config.continuousListening);
        if (held && !was) {
            wakeIfSleeping();
            if (speaker.isSpeaking()) speaker.interrupt();
        }
        if (!held && was && !config.continuousListening) {
            gemini.sendAudioStreamEnd();
            lastClientActivityAt = System.currentTimeMillis();
        }
    }

    public void applyMicSettings() {
        mic.setThreshold(config.micGateThreshold);
        mic.setPushToTalkMode(!config.continuousListening);
        mic.setMuted(config.micMuted);
        speaker.setVolume(config.volume);
    }

    public void setMuted(boolean muted) {
        config.micMuted = muted;
        config.save();
        mic.setMuted(muted);
    }

    private void onSpeechStart() {
        RafiqLog.audio("speech start (gate open) micPeak=" + String.format(java.util.Locale.ROOT, "%.3f", mic.peakRms()));
        userSpeaking = true;
        wakeIfSleeping();
    }

    private void onSpeechEnd() {
        RafiqLog.audio("speech end " + mic.speechStats() + " chunksSentTotal=" + audioChunksSent);
        userSpeaking = false;
        // Critical: the local gate stops sending chunks, so without an
        // explicit end signal the server VAD never sees the turn finish
        // and never replies. Send a breath of silence, then stream-end.
        if (gemini.isSetupDone()) {
            byte[] silence = new byte[1024];
            for (int i = 0; i < 3; i++) gemini.sendAudio(silence);
            gemini.sendAudioStreamEnd();
            lastClientActivityAt = System.currentTimeMillis();
        }
    }

    private volatile long audioChunksSent;
    public long audioChunksSent() { return audioChunksSent; }
    public double micLevel() { return mic.lastOutputRms(); }
    public double micPeak() { return mic.peakRms(); }
    public boolean micGateOpen() { return mic.gateOpen(); }

    private void onMicChunk(byte[] chunk) {
        if (!wantConnected) return;
        if (!config.continuousListening && !pushToTalkHeld) return;
        if (gemini.isSetupDone()) {
            gemini.sendAudio(chunk);
            audioChunksSent++;
            lastClientActivityAt = System.currentTimeMillis();
        } else {
            synchronized (pendingAudio) {
                pendingAudio.addLast(chunk);
                while (pendingAudio.size() > MAX_PENDING_CHUNKS) pendingAudio.pollFirst();
            }
        }
    }

    private void wakeIfSleeping() {
        if (wantConnected && !gemini.isOpen() && state == State.SLEEPING) {
            reconnectAttempts = 0;
            connect();
        }
    }

    // ------------------------------------------------------- gemini events

    @Override
    public void onSetupComplete() {
        lastConversationAt = System.currentTimeMillis();
        RafiqLog.session("setup complete, session live");
        state = State.LISTENING;
        statusDetail = "";
        reconnectAttempts = 0;
        lastClientActivityAt = System.currentTimeMillis();
        // Flush speech captured while connecting so the first words survive.
        synchronized (pendingAudio) {
            for (byte[] chunk : pendingAudio) gemini.sendAudio(chunk);
            pendingAudio.clear();
        }
        // Memory + notes as silent background context.
        String memory = memoryContext();
        if (memory != null) gemini.sendContext(memory);
        // Fresh eyes immediately.
        sendFrame(true, config.lookWidth);
        sendGameContext(true);
    }

    @Override
    public void onAudio(byte[] pcm24k) {
        speaker.enqueue(pcm24k);
        if (state == State.LISTENING) state = State.SPEAKING;
        mic.setThresholdMultiplier(4.5); // resist echo of his own voice
    }

    @Override
    public void onInterrupted() {
        RafiqLog.audio("model interrupted by user speech");
        speaker.interrupt();
        mic.setThresholdMultiplier(1.0);
        if (state == State.SPEAKING) state = State.LISTENING;
    }

    @Override
    public void onTurnComplete() {
        lastConversationAt = System.currentTimeMillis();
        // Echo guard stays up until the speaker queue actually drains
        // (tickAudio lowers it 700ms after playback ends).
        if (state == State.SPEAKING) state = State.LISTENING;
        flushTranscriptLines();
    }

    @Override
    public synchronized void onInputTranscript(String text) {
        lastConversationAt = System.currentTimeMillis();
        currentInputLine += text;
    }

    @Override
    public synchronized void onOutputTranscript(String text) {
        lastConversationAt = System.currentTimeMillis();
        currentOutputLine += text;
    }

    @Override
    public void onToolCall(String id, String name, JsonObject args) {
        RafiqLog.tool("call " + name + " id=" + id + " args=" + args);
        switch (name) {
            case "look_at_screen" -> handleLook(id, name);
            case "get_game_state" -> MinecraftClient.getInstance().execute(() -> {
                JsonObject snapshot = GameState.snapshot();
                gemini.sendToolResponse(id, name, snapshot, false);
            });
            case "set_movement" -> {
                String mode = args.has("mode") ? args.get("mode").getAsString() : "follow";
                java.util.concurrent.atomic.AtomicBoolean targetFound =
                        new java.util.concurrent.atomic.AtomicBoolean(false);
                MinecraftClient.getInstance().execute(() -> {
                    com.rafiq.orb.OrbCompanion orb = com.rafiq.orb.OrbCompanion.get();
                    switch (mode) {
                        case "stay" -> { orb.setMode(com.rafiq.orb.OrbCompanion.Mode.STAY); config.orbMode = "stay"; }
                        case "come" -> { orb.comeToPlayer(); config.orbMode = "follow"; }
                        case "go" -> orb.goForward(args.has("distance")
                                ? Math.max(2, Math.min(24, args.get("distance").getAsDouble())) : 8);
                        case "attack" -> {
                            long nowMs = System.currentTimeMillis();
                            if (nowMs - lastAttackOrderAt < 2000
                                    && orb.mode() == com.rafiq.orb.OrbCompanion.Mode.ATTACK) {
                                targetFound.set(true);
                                RafiqLog.state("orb attack order ignored (cooldown)");
                                break;
                            }
                            lastAttackOrderAt = nowMs;
                            boolean found = orb.attackNearest();
                            targetFound.set(found);
                            RafiqLog.state("orb attack requested, targetFound=" + found);
                        }
                        default -> { orb.setMode(com.rafiq.orb.OrbCompanion.Mode.FOLLOW); config.orbMode = "follow"; }
                    }
                    config.save();
                    RafiqLog.state("orb movement -> " + mode);
                    JsonObject ok = new JsonObject();
                    ok.addProperty("mode", mode);
                    if (mode.equals("attack")) ok.addProperty("target_found", targetFound.get());
                    gemini.sendToolResponse(id, name, ok, false);
                });
            }
            case "remember_note" -> {
                String note = args.has("note") ? args.get("note").getAsString() : "";
                if (!note.isBlank()) {
                    config.notes.add(note);
                    while (config.notes.size() > 50) config.notes.remove(0);
                    config.save();
                }
                JsonObject ok = new JsonObject();
                ok.addProperty("saved", true);
                gemini.sendToolResponse(id, name, ok, false);
            }
            default -> {
                JsonObject err = new JsonObject();
                err.addProperty("error", "unknown tool");
                gemini.sendToolResponse(id, name, err, false);
            }
        }
    }

    /**
     * The heart of the vision design: capture a FRESH frame now, send it as
     * video, then answer the tool call with INTERRUPT scheduling so the
     * model responds from that frame - after having already filled the wait
     * with natural speech (NON_BLOCKING tool).
     */
    private void handleLook(String id, String name) {
        long requestedAt = System.currentTimeMillis();
        ScreenCapture.capture(Math.max(config.lookWidth, 1280), 0.82f)
                .orTimeout(4, TimeUnit.SECONDS)
                .whenComplete((frame, error) -> {
                    JsonObject response = new JsonObject();
                    if (error != null || frame == null) {
                        response.addProperty("status", "capture_failed");
                        response.addProperty("instruction",
                                "فشل التقاط الصورة. قل لصاحبك بصراحة إنك ما قدرت تشوف الآن، ولا تخمّن أي إجابة بصرية.");
                    } else {
                        gemini.sendFrame(frame.jpeg());
                        RafiqLog.vision("look frame sent " + frame.width() + "x" + frame.height()
                                + " jpegBytes=" + frame.jpeg().length
                                + " ageMs=" + (System.currentTimeMillis() - frame.capturedAtMs()));
                        lastSentFrame = frame;
                        lastFrameSentAt = System.currentTimeMillis();
                        lastClientActivityAt = lastFrameSentAt;
                        response.addProperty("status", "fresh_frame_sent");
                        response.addProperty("nearby_hostiles_relative",
                                GameState.describeNearbyHostiles(24));
                        response.addProperty("frame_age_ms", System.currentTimeMillis() - frame.capturedAtMs());
                        response.addProperty("capture_wait_ms", System.currentTimeMillis() - requestedAt);
                        response.addProperty("instruction",
                                "الصورة اللي وصلتك للتو هي شاشة صاحبك الآن بالضبط. جاوب سؤاله البصري بناءً عليها فقط: أكّد اللي تشوفه بوضوح وحدد مكانه بالنسبة لاتجاه نظره، وصرّح بعدم التأكد إذا مو واضح، وقل إنك ما تشوفه إذا مو موجود بالصورة. لا تستخدم بيانات اللعبة الداخلية كدليل رؤية.");
                    }
                    gemini.sendToolResponse(id, name, response, false); // WHEN_IDLE: let the filler finish naturally
                });
    }

    @Override
    public void onGoAway(String timeLeft) {
        RafiqLog.session("goAway timeLeft=" + timeLeft);
        // Connection lifetime ending: reconnect with the resumption handle.
        statusDetail = "refreshing session";
        gemini.closeQuietly();
        scheduleReconnect(300);
    }

    @Override
    public void onResumptionHandle(String handle) {
        resumptionHandle = handle;
    }

    @Override
    public void onUsage(long totalTokenCount) {
        long now = System.currentTimeMillis();
        synchronized (usageSamples) {
            if (totalTokenCount < lastTotalTokens) {
                // New session: counter reset.
                usageSamples.clear();
            }
            lastTotalTokens = totalTokenCount;
            usageSamples.addLast(new long[]{now, totalTokenCount});
            while (!usageSamples.isEmpty() && now - usageSamples.peekFirst()[0] > 60_000) {
                usageSamples.pollFirst();
            }
        }
    }

    /** Input tokens used in the last 60 s (approx, from usageMetadata deltas). */
    public long tokensLastMinute() {
        synchronized (usageSamples) {
            if (usageSamples.size() < 2) return 0;
            return Math.max(0, usageSamples.peekLast()[1] - usageSamples.peekFirst()[1]);
        }
    }

    @Override
    public synchronized void onClosed(int code, String reason) {
        currentInputLine = "";
        currentOutputLine = "";
        RafiqLog.session("closed code=" + code + " reason=" + reason + " state=" + state);
        if (!wantConnected) return;
        String lower = reason == null ? "" : reason.toLowerCase();
        // Setup rejected before ever completing: degrade gracefully.
        if (state == State.CONNECTING && setupLevel < 2
                && (code == 1007 || code == 1008 || lower.contains("invalid") || lower.contains("unknown"))) {
            setupLevel++;
            statusDetail = "setup rejected (" + code + "), retrying simpler";
            scheduleReconnect(800);
            return;
        }
        if (code == 1008 && lower.contains("inactivity")) {
            state = State.SLEEPING;
            statusDetail = "sleeping - talk to wake";
            return;
        }
        reconnectAttempts++;
        long delay = Math.min(30_000, 1000L << Math.min(5, reconnectAttempts));
        state = State.CONNECTING;
        statusDetail = "disconnected (" + code + "), reconnecting";
        scheduleReconnect(delay);
    }

    @Override
    public void onError(String message) {
        RafiqLog.error("websocket: " + message);
        if (!wantConnected) return;
        reconnectAttempts++;
        long delay = Math.min(30_000, 1000L << Math.min(5, reconnectAttempts));
        state = State.CONNECTING;
        statusDetail = "connection error, retrying: " + message;
        scheduleReconnect(delay);
    }

    /** Runs on the client thread. Sends an event only when something
     *  genuinely changed, or after a long silence - never spam. */
    private void checkProactiveEvents(long now) {
        try {
            MinecraftClient mc = MinecraftClient.getInstance();
            if (mc.player == null || mc.world == null || !gemini.isSetupDone()) return;
            boolean coolingDown = now - lastProactiveSpokeAt < 45_000 || now - lastAnyAlertAt < 25_000;

            String biome = mc.world.getBiome(mc.player.getBlockPos())
                    .getKey().map(k -> k.getValue().getPath()).orElse("?");
            long timeOfDay = mc.world.getTimeOfDay() % 24000;
            boolean night = timeOfDay > 13000 && timeOfDay < 23000;
            float health = mc.player.getHealth();

            String dimension = mc.world.getRegistryKey().getValue().getPath();
            boolean raining = mc.world.isRaining();
            String held = mc.player.getMainHandStack().getItem().toString();
            boolean rareHeld = held.contains("diamond") || held.contains("netherite")
                    || held.contains("emerald") || held.contains("totem");

            String event = null;
            if (mc.player.isDead() && !wasDead) {
                event = "صاحبك مات توّه";
            } else if (!mc.player.isDead() && wasDead) {
                event = "صاحبك رجع للحياة بعد الموت";
            } else if (lastDimension != null && !dimension.equals(lastDimension)) {
                event = "دخلتوا بُعد جديد: " + dimension;
            } else if (lastHealth > 0 && lastHealth - health >= 4) {
                event = "صاحبك أخذ ضرر مفاجئ كبير، صحته الحين " + (int) health;
            } else if (rareHeld && rareSeen.add(held)) {
                event = "صاحبك ماسك بيده شي نادر: " + mc.player.getMainHandStack().getName().getString();
            } else if (raining && !wasRaining) {
                event = "بدأ المطر";
            }
            wasDead = mc.player.isDead();
            wasRaining = raining;
            lastDimension = dimension;
            if (event == null && lastBiomeKey != null && !biome.equals(lastBiomeKey)
                    && now - lastBiomeAlertAt.getOrDefault(biome, 0L) > 5 * 60_000) {
                lastBiomeAlertAt.put(biome, now);
                com.rafiq.orb.OrbCompanion orb = com.rafiq.orb.OrbCompanion.get();
                double orbDist = orb.distanceToPlayer();
                event = orb.mode() != com.rafiq.orb.OrbCompanion.Mode.STAY && orbDist >= 0 && orbDist <= 12
                        ? "دخلتوا منطقة جديدة: " + biome
                        : "صاحبك دخل منطقة جديدة لحاله: " + biome + "، وأنت بعيد عنه "
                        + Math.round(Math.max(0, orbDist)) + " بلوك في وضع " + orb.mode();
            } else if (nightKnown && night && !wasNight) {
                event = "حلّ الليل وبدأ الظلام";
            } else if (nightKnown && !night && wasNight) {
                event = "طلع النهار أخيراً";
            } else if (lastHealth > 0 && health <= 6 && lastHealth > 6) {
                event = "صحة صاحبك نزلت مرة، باقي له " + (int) health + " من 20";
            } else if (now - lastConversationAt > 90_000) {
                event = "صار لكم فترة ساكتين وانتوا تلعبون";
            }
            lastBiomeKey = biome;
            wasNight = night;
            nightKnown = true;
            lastHealth = health;

            boolean inCombat = com.rafiq.orb.OrbCompanion.get().mode()
                    == com.rafiq.orb.OrbCompanion.Mode.ATTACK;
            if (event != null && !coolingDown && !inCombat) {
                lastProactiveSpokeAt = now;
                lastAnyAlertAt = now;
                lastConversationAt = now;
                RafiqLog.state("proactive event: " + event);
                gemini.sendUrgentEvent(groundingHeader() + " [حدث باللعبة لاحظته بنفسك] " + event
                        + ". علّق عليه طبيعي مثل الخوي بجملة أو جملتين، أو اسأل صاحبك شي له علاقة. لا تذكر إنك وصلك تنبيه.");
            }
        } catch (Exception ignored) {
            // Proactive chatter must never break the session.
        }
    }

    // ------------------------------------------------------------ housekeeping

    private long lastStateLogAt;
    private long lastProactiveCheckAt;
    private volatile long lastConversationAt = System.currentTimeMillis();
    private long lastProactiveSpokeAt;
    private String lastBiomeKey;
    private boolean wasNight;
    private boolean nightKnown;
    private float lastHealth = -1;
    private boolean wasDead;
    private boolean wasRaining;
    private String lastDimension;
    private final java.util.Set<String> rareSeen = new java.util.HashSet<>();
    private final java.util.Map<String, Long> lastBiomeAlertAt = new java.util.HashMap<>();
    private long lastAnyAlertAt;
    private long lastAttackOrderAt;
    private String groundingHeader() {
        try {
            MinecraftClient mc = MinecraftClient.getInstance();
            com.rafiq.orb.OrbCompanion orb = com.rafiq.orb.OrbCompanion.get();
            double dist = orb.distanceToPlayer();
            String near = dist < 0 ? "غير معروف" : dist <= 6 ? "قريب، أنت بجانبه"
                    : dist <= 14 ? "متوسط" : "بعيد، أنت لست بجانبه";
            long time = mc.world == null ? 0 : mc.world.getTimeOfDay() % 24000;
            String tod = time < 1000 ? "صباح" : time < 12000 ? "نهار" : time < 13000 ? "غروب" : "ليل";
            return "[وضعك الفعلي الآن - حقائق مؤكدة لا تخالفها] وضع الحركة: " + orb.mode()
                    + " | المسافة عن صاحبك: " + (dist < 0 ? "?" : String.format("%.1f", dist))
                    + " بلوك (" + near + ") | الوقت: " + tod
                    + (mc.player == null ? "" : " | صحة صاحبك: " + (int) mc.player.getHealth()
                    + "/20 | الجوع: " + mc.player.getHungerManager().getFoodLevel() + "/20"
                    + " | بيده: " + mc.player.getMainHandStack().getName().getString());
        } catch (Exception e) {
            return "";
        }
    }

    private void housekeeping() {
        try {
            long nowMs = System.currentTimeMillis();
            String orbEvent = com.rafiq.orb.OrbCompanion.get().pollEvent();
            if (orbEvent != null && wantConnected && gemini.isSetupDone()) {
                RafiqLog.state("orb event: " + orbEvent);
                gemini.sendUrgentEvent(groundingHeader() + " " + orbEvent
                        + " علّق باختصار وطبيعي، ولا تخالف هذي الحقيقة.");
            }
            if (wantConnected && nowMs - lastStateLogAt > 10_000) {
                lastStateLogAt = nowMs;
                RafiqLog.state("state=" + state + " setupDone=" + gemini.isSetupDone()
                        + " micLevel=" + String.format(java.util.Locale.ROOT, "%.3f", mic.lastRms())
                        + " micPeak=" + String.format(java.util.Locale.ROOT, "%.3f", mic.peakRms())
                        + " gateOpen=" + mic.gateOpen() + " chunksSent=" + audioChunksSent
                        + " tokensLastMinute=" + tokensLastMinute()
                        + " companionSpeaking=" + speaker.isSpeaking()
                        + " orbVisible=" + com.rafiq.orb.OrbCompanion.get().isVisible()
                        + " orbMode=" + com.rafiq.orb.OrbCompanion.get().mode()
                        + " orbPos=" + com.rafiq.orb.OrbCompanion.get().position()
                        + " playerPos=" + (MinecraftClient.getInstance().player == null ? "none"
                                : MinecraftClient.getInstance().player.getPos())
                        + " orbDist=" + (com.rafiq.orb.OrbCompanion.get().position() == null
                                || MinecraftClient.getInstance().player == null ? -1
                                : String.format("%.2f", com.rafiq.orb.OrbCompanion.get().position()
                                        .distanceTo(MinecraftClient.getInstance().player.getPos())))
                        + " audioPan=" + String.format("%.2f", lastPan)
                        + " audioGain=" + String.format("%.3f", lastGain)
                        + " speakerQueued=" + speaker.queuedChunks()
                        + " positionalAudio=" + !speaker.usingFallback()
                        + " audioSourcePos=" + speaker.position());
            }
            if (!wantConnected) return;
            long now = System.currentTimeMillis();

            if (!speaker.isSpeaking() && state == State.SPEAKING) {
                state = State.LISTENING;
            }

            if (!gemini.isSetupDone()) return;

            // Ambient vision: only when the scene actually changed, and
            // paused when the token budget gets tight.
            if (config.visionEnabled && MinecraftClient.getInstance().currentScreen == null && now - lastFrameSentAt >= Math.max(config.visionIntervalSeconds, 0.8) * 1000
                    && tokensLastMinute() < TPM_BUDGET * 0.8) {
                maybeSendAmbientFrame(now);
            }

            // Keepalive against the 120 s inactivity timeout: a frame every
            // ~60 s is far cheaper than streaming silence audio.
            if (now - lastClientActivityAt > 60_000 && !userSpeaking && !speaker.isSpeaking()) {
                if (config.visionEnabled) {
                    sendFrame(true, config.visionWidth);
                } else {
                    // No vision: sleep cleanly, wake on speech.
                    gemini.closeQuietly();
                    state = State.SLEEPING;
                    statusDetail = "sleeping - talk to wake";
                    return;
                }
            }

            // Proactive life: notable changes and long silences get a
            // chance for Rafiq to speak first, like a real companion.
            if (now - lastProactiveCheckAt > 5_000 && !speaker.isSpeaking() && !userSpeaking) {
                lastProactiveCheckAt = now;
                MinecraftClient mc = MinecraftClient.getInstance();
                if (mc != null && mc.player != null && mc.world != null) {
                    mc.execute(() -> checkProactiveEvents(now));
                }
            }

            // Periodic silent game context (cheap, keeps him oriented).
            if (now - lastContextSentAt > 45_000) {
                sendGameContext(false);
            }

            // Danger check on the client thread.
            MinecraftClient client = MinecraftClient.getInstance();
            if (client != null && now - lastDangerAlertAt > 20_000) {
                client.execute(() -> {
                    GameState.Danger danger = GameState.detectDanger();
                    if (danger != null && System.currentTimeMillis() - lastDangerAlertAt > 20_000) {
                        lastDangerAlertAt = System.currentTimeMillis();
                        RafiqLog.state("danger alert: " + danger.description());
                        gemini.sendUrgentEvent("[تنبيه لعبة عاجل من بيانات داخلية، مو رؤية] "
                                + danger.description()
                                + ". نبّه صاحبك فوراً بجملة قصيرة وواضحة، ولا تدّعِ أنك شفت الخطر بعينك إذا ما ظهر بالصورة.");
                        lastClientActivityAt = System.currentTimeMillis();
                    }
                });
            }
        } catch (Exception ignored) {
            // Housekeeping must never die.
        }
    }

    private void maybeSendAmbientFrame(long now) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null || client.player == null) return;
        double yaw = client.player.getYaw();
        double pitch = client.player.getPitch();
        double x = client.player.getX(), y = client.player.getY(), z = client.player.getZ();
        boolean moved = !hasLastPose
                || Math.abs(yaw - lastYaw) > 20 || Math.abs(pitch - lastPitch) > 15
                || Math.hypot(x - lastX, z - lastZ) > 3 || Math.abs(y - lastY) > 2;
        boolean stale = now - lastFrameSentAt > 12_000;
        if (!moved && !stale) return;
        lastYaw = yaw; lastPitch = pitch; lastX = x; lastY = y; lastZ = z;
        hasLastPose = true;
        sendFrame(false, config.visionWidth);
    }

    private void sendFrame(boolean force, int width) {
        ScreenCapture.capture(width, config.jpegQuality)
                .orTimeout(4, TimeUnit.SECONDS)
                .whenComplete((frame, error) -> {
                    if (error != null || frame == null || !gemini.isSetupDone()) return;
                    double diff = ScreenCapture.sceneDifference(lastSentFrame, frame);
                    if (!force && diff < 2.0) return; // scene basically identical
                    gemini.sendFrame(frame.jpeg());
                    RafiqLog.vision("ambient frame sent " + frame.width() + "x" + frame.height()
                            + " jpegBytes=" + frame.jpeg().length
                            + " sceneDiff=" + String.format(java.util.Locale.ROOT, "%.2f", Math.min(diff, 999.0))
                            + " force=" + force);
                    lastSentFrame = frame;
                    lastFrameSentAt = System.currentTimeMillis();
                    lastClientActivityAt = lastFrameSentAt;
                });
    }

    private void sendGameContext(boolean force) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null) return;
        client.execute(() -> {
            String context = GameState.compactContext();
            if (context != null && gemini.isSetupDone()) {
                gemini.sendContext(context);
                lastContextSentAt = System.currentTimeMillis();
                lastClientActivityAt = lastContextSentAt;
            }
        });
    }

    // ------------------------------------------------------- transcript/memory

    private synchronized void flushTranscriptLines() {
        if (!currentInputLine.isBlank()) {
            RafiqLog.chat("صاحبك: " + currentInputLine.trim());
            transcript.add("صاحبك: " + currentInputLine.trim());
            currentInputLine = "";
        }
        if (!currentOutputLine.isBlank()) {
            RafiqLog.chat("رفيق: " + currentOutputLine.trim());
            transcript.add("رفيق: " + currentOutputLine.trim());
            currentOutputLine = "";
        }
        while (transcript.size() > 200) transcript.remove(0);
    }

    public synchronized List<String> transcriptLines() {
        List<String> out = new ArrayList<>(transcript);
        if (!currentInputLine.isBlank()) out.add("صاحبك: " + currentInputLine.trim());
        if (!currentOutputLine.isBlank()) out.add("رفيق: " + currentOutputLine.trim());
        return out;
    }

    private String memoryContext() {
        StringBuilder sb = new StringBuilder();
        if (!config.notes.isEmpty()) {
            sb.append("[ذاكرة محفوظة عن صاحبك من جلسات سابقة]\n");
            for (String note : config.notes) sb.append("- ").append(note).append('\n');
        }
        try {
            if (Files.exists(RafiqConfig.memoryPath())) {
                JsonObject mem = JsonParser.parseString(
                        Files.readString(RafiqConfig.memoryPath(), StandardCharsets.UTF_8)).getAsJsonObject();
                if (mem.has("last_conversation")) {
                    JsonArray lines = mem.getAsJsonArray("last_conversation");
                    if (!lines.isEmpty()) {
                        sb.append("[آخر محادثة بينكم، للسياق فقط]\n");
                        lines.forEach(el -> sb.append(el.getAsString()).append('\n'));
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private synchronized void saveMemory() {
        flushTranscriptLines();
        if (!config.saveTranscript || transcript.isEmpty()) return;
        try {
            JsonObject mem = new JsonObject();
            JsonArray lines = new JsonArray();
            int from = Math.max(0, transcript.size() - 40);
            for (int i = from; i < transcript.size(); i++) lines.add(transcript.get(i));
            mem.add("last_conversation", lines);
            Files.writeString(RafiqConfig.memoryPath(),
                    new Gson().toJson(mem), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
    }

    private volatile double lastPan, lastGain = 1;
    public void setSpatialAudio(double pan, double gain) {
        lastPan = pan;
        lastGain = gain;
        speaker.setSpatial(pan, gain);
    }

    public boolean isUserSpeaking() { return userSpeaking; }
    /** Main-thread audio pump: voice source sits at the orb. */
    public void tickAudio() {
        // Never touch OpenAL before a world (and the sound engine) exists.
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null || client.world == null || client.player == null) return;
        speaker.tick(com.rafiq.orb.OrbCompanion.get().position());
        // Echo guard: hard gate while he speaks and 700ms after, so his
        // own voice (now AGC-amplified) is never transcribed as the player.
        if (speaker.isSpeaking()) {
            lastSpeakerActiveMs = System.currentTimeMillis();
            mic.setThresholdMultiplier(4.5);
        } else if (System.currentTimeMillis() - lastSpeakerActiveMs > 700) {
            mic.setThresholdMultiplier(1.0);
        }
    }

    private volatile long lastSpeakerActiveMs;

    public boolean isCompanionSpeaking() { return speaker.isSpeaking(); }
    public float voiceLevel() { return speaker.currentLevel(); }
    public synchronized String currentInputLine() { return currentInputLine; }
}
