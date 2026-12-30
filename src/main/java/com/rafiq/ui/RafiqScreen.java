package com.rafiq.ui;

import com.rafiq.audio.AudioDevices;
import com.rafiq.config.RafiqConfig;
import com.rafiq.core.Companion;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.Text;

import java.util.List;

/**
 * Settings screen. Every control here works: companion on/off, listening
 * mode, mute, voice, volume, vision, mic/speaker device, API key, plus live
 * status, token usage and the recent transcript.
 */
public final class RafiqScreen extends Screen {
    private final RafiqConfig config = RafiqConfig.get();
    private final Companion companion = Companion.get();
    private TextFieldWidget apiKeyField;
    private boolean devicesChanged;

    public RafiqScreen() {
        super(Text.literal("Rafiq - AI Companion"));
    }

    @Override
    protected void init() {
        int cx = width / 2;
        int y = 40;
        int w = 300;
        int x = cx - w / 2;
        int rowH = Math.max(17, Math.min(21, (height - 90) / 13));

        addDrawableChild(ButtonWidget.builder(
                Text.literal("Companion: " + (config.companionEnabled ? "ON" : "OFF")),
                b -> {
                    saveApiKey();
                    companion.setEnabled(!config.companionEnabled);
                    clearAndInit();
                }).dimensions(x, y, w, 18).build());
        y += rowH;

        addDrawableChild(ButtonWidget.builder(
                Text.literal("Listening: " + (config.continuousListening ? "Always (voice gate)" : "Push-to-talk (hold V)")),
                b -> {
                    config.continuousListening = !config.continuousListening;
                    config.save();
                    companion.applyMicSettings();
                    com.rafiq.core.RafiqLog.session("listening mode -> "
                            + (config.continuousListening ? "continuous" : "push-to-talk"));
                    clearAndInit();
                }).dimensions(x, y, w, 18).build());
        y += rowH;

        addDrawableChild(ButtonWidget.builder(
                Text.literal("Microphone: " + (config.micMuted ? "MUTED" : "On")),
                b -> {
                    companion.setMuted(!config.micMuted);
                    clearAndInit();
                }).dimensions(x, y, w, 18).build());
        y += rowH;

        addDrawableChild(ButtonWidget.builder(
                Text.literal("Mic sensitivity: " + sensitivityLabel()),
                b -> {
                    config.micGateThreshold = config.micGateThreshold < 0.009 ? 0.012
                            : config.micGateThreshold < 0.015 ? 0.018 : 0.006;
                    config.save();
                    companion.applyMicSettings();
                    clearAndInit();
                }).dimensions(x, y, w, 18).build());
        y += rowH;

        addDrawableChild(ButtonWidget.builder(
                Text.literal("Voice: " + config.voice + " (" + RafiqConfig.voiceDescription(config.voice) + ")"),
                b -> {
                    config.voice = nextIn(RafiqConfig.VOICES, config.voice);
                    config.save();
                    companion.restart();
                    clearAndInit();
                }).dimensions(x, y, w, 18).build());
        y += rowH;

        addDrawableChild(ButtonWidget.builder(
                Text.literal("Volume: " + Math.round(config.volume * 100) + "%"),
                b -> {
                    config.volume = config.volume >= 1.0 ? 0.2 : Math.min(1.0, config.volume + 0.2);
                    config.save();
                    companion.applyMicSettings();
                    clearAndInit();
                }).dimensions(x, y, w, 18).build());
        y += rowH;

        addDrawableChild(ButtonWidget.builder(
                Text.literal("Vision: " + (config.visionEnabled
                        ? "ON (frame every " + config.visionIntervalSeconds + "s when scene changes)"
                        : "OFF (looks only when asked)")),
                b -> {
                    config.visionEnabled = !config.visionEnabled;
                    config.save();
                    clearAndInit();
                }).dimensions(x, y, w, 18).build());
        y += rowH;

        addDrawableChild(ButtonWidget.builder(
                Text.literal("Orb body: " + (!config.orbEnabled ? "OFF"
                        : "stay".equals(config.orbMode) ? "Staying (وقف)" : "Following (يمشي معك)")),
                b -> {
                    if (!config.orbEnabled) {
                        config.orbEnabled = true;
                        config.orbMode = "follow";
                    } else if ("follow".equals(config.orbMode)) {
                        config.orbMode = "stay";
                    } else {
                        config.orbEnabled = false;
                    }
                    config.save();
                    com.rafiq.orb.OrbCompanion orb = com.rafiq.orb.OrbCompanion.get();
                    orb.setVisible(config.orbEnabled && config.companionEnabled);
                    orb.setMode("stay".equals(config.orbMode)
                            ? com.rafiq.orb.OrbCompanion.Mode.STAY
                            : com.rafiq.orb.OrbCompanion.Mode.FOLLOW);
                    clearAndInit();
                }).dimensions(x, y, w, 18).build());
        y += rowH;

        List<String> mics = AudioDevices.micNames();
        addDrawableChild(ButtonWidget.builder(
                Text.literal("Mic device: " + shortName(config.micDevice)),
                b -> {
                    config.micDevice = cycleDevice(mics, config.micDevice);
                    config.save();
                    devicesChanged = true;
                    clearAndInit();
                }).dimensions(x, y, w, 18).build());
        y += rowH;

        List<String> speakers = AudioDevices.speakerNames();
        addDrawableChild(ButtonWidget.builder(
                Text.literal("Speaker device: " + shortName(config.speakerDevice)),
                b -> {
                    config.speakerDevice = cycleDevice(speakers, config.speakerDevice);
                    config.save();
                    devicesChanged = true;
                    clearAndInit();
                }).dimensions(x, y, w, 18).build());
        y += rowH + 2;

        apiKeyField = new TextFieldWidget(textRenderer, x, y, w, 20, Text.literal("Gemini API key"));
        apiKeyField.setMaxLength(200);
        apiKeyField.setText(config.apiKey);
        apiKeyField.setPlaceholder(Text.literal("Gemini API key (from Google AI Studio)"));
        // Mask the key on screen; it is never logged.
        apiKeyField.setRenderTextProvider((text, firstCharacterIndex) ->
                Text.literal("*".repeat(text.length())).asOrderedText());
        addDrawableChild(apiKeyField);
        y += rowH;

        addDrawableChild(ButtonWidget.builder(Text.literal("Save & apply"), b -> {
            saveApiKey();
            if (devicesChanged) {
                devicesChanged = false;
                companion.restart();
            } else if (config.companionEnabled) {
                companion.restart();
            }
            clearAndInit();
        }).dimensions(x, y, w, 18).build());
    }

    private void saveApiKey() {
        if (apiKeyField != null) {
            config.apiKey = apiKeyField.getText().trim();
            config.save();
        }
    }

    @Override
    public void close() {
        saveApiKey();
        super.close();
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        renderBackground(context, mouseX, mouseY, delta);
        super.render(context, mouseX, mouseY, delta);
        int cx = width / 2;
        context.drawCenteredTextWithShadow(textRenderer, title, cx, 14, 0xFFFFFF);

        String status = "Status: " + companion.state()
                + (companion.statusDetail().isEmpty() ? "" : " - " + companion.statusDetail());
        context.drawCenteredTextWithShadow(textRenderer, Text.literal(status), cx, 28, 0xAAAAAA);

        long tpm = companion.tokensLastMinute();
        String usage = "Tokens/min: " + tpm + "/" + Companion.TPM_BUDGET
                + " | Mic level: " + String.format(java.util.Locale.ROOT, "%.3f", companion.micLevel())
                + " peak " + String.format(java.util.Locale.ROOT, "%.3f", companion.micPeak())
                + (companion.micGateOpen() ? " [gate open]" : " [gate closed]")
                + " | Audio chunks sent: " + companion.audioChunksSent();
        context.drawCenteredTextWithShadow(textRenderer, Text.literal(usage), cx, height - 14, 0x888888);

        List<String> lines = companion.transcriptLines();
        int start = Math.max(0, lines.size() - 3);
        int ly = height - 50;
        for (int i = start; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.length() > 90) line = line.substring(0, 90) + "...";
            context.drawCenteredTextWithShadow(textRenderer, Text.literal(line), cx, ly, 0xCCCCCC);
            ly += 12;
        }
    }

    private String sensitivityLabel() {
        if (config.micGateThreshold <= 0.007) return "High (quiet mic)";
        if (config.micGateThreshold <= 0.012) return "Medium";
        return "Low (loud room)";
    }

    private static String nextIn(String[] options, String current) {
        for (int i = 0; i < options.length; i++) {
            if (options[i].equals(current)) return options[(i + 1) % options.length];
        }
        return options[0];
    }

    private static String cycleDevice(List<String> devices, String current) {
        if (devices.isEmpty()) return "";
        if (current == null || current.isBlank()) return devices.get(0);
        int idx = devices.indexOf(current);
        if (idx < 0 || idx == devices.size() - 1) return "";
        return devices.get(idx + 1);
    }

    private static String shortName(String name) {
        if (name == null || name.isBlank()) return "System default";
        return name.length() > 38 ? name.substring(0, 38) + "..." : name;
    }
}
