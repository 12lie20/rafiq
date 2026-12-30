package com.rafiq;

import com.rafiq.config.RafiqConfig;
import com.rafiq.core.Companion;
import com.rafiq.ui.RafiqScreen;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.text.Text;
import org.lwjgl.glfw.GLFW;

/**
 * Rafiq - a Saudi-dialect AI companion (Gemini Live) for Fabric 1.21.1.
 * Client-side only: he hears your mic, sees your screen, talks back.
 *
 * Keys (rebindable): F8 settings, N toggle companion, V push-to-talk, M mute.
 */
public final class RafiqClient implements ClientModInitializer {
    private KeyBinding toggleKey;
    private KeyBinding pushToTalkKey;
    private KeyBinding muteKey;
    private KeyBinding settingsKey;
    private boolean pttWasDown;

    @Override
    public void onInitializeClient() {
        String category = "key.rafiq.category";
        settingsKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.rafiq.settings", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_F8, category));
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.rafiq.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_N, category));
        pushToTalkKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.rafiq.push_to_talk", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_V, category));
        muteKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.rafiq.mute", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_M, category));

        Companion companion = Companion.get();
        RafiqConfig config = RafiqConfig.get();

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (settingsKey.wasPressed()) {
                client.setScreen(new RafiqScreen());
            }
            while (toggleKey.wasPressed()) {
                companion.setEnabled(!config.companionEnabled);
                if (client.player != null) {
                    client.player.sendMessage(Text.literal(
                            config.companionEnabled ? "Rafiq: ON" : "Rafiq: OFF"), true);
                }
            }
            while (muteKey.wasPressed()) {
                companion.setMuted(!config.micMuted);
                if (client.player != null) {
                    client.player.sendMessage(Text.literal(
                            config.micMuted ? "Rafiq mic: MUTED" : "Rafiq mic: ON"), true);
                }
            }
            // Raw key state, not the binding: Simple Voice Chat also binds V,
            // which starved our binding. V or Caps Lock both work as PTT.
            long window = client.getWindow().getHandle();
            com.rafiq.orb.OrbCompanion.get().tick();
            companion.tickAudio();
            com.rafiq.orb.OrbCompanion.get().setSpeaking(companion.isCompanionSpeaking());
            com.rafiq.orb.OrbCompanion.get().setVoiceLevel(companion.voiceLevel());
            if (client.player != null) {
                double[] spatial = com.rafiq.orb.OrbCompanion.get().spatialAudio(client);
                companion.setSpatialAudio(spatial[0], spatial[1]);
            }
            InputUtil.Key bound = net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper
                    .getBoundKeyOf(pushToTalkKey);
            boolean boundDown = bound.getCategory() == InputUtil.Type.KEYSYM
                    && bound.getCode() != GLFW.GLFW_KEY_UNKNOWN
                    && InputUtil.isKeyPressed(window, bound.getCode());
            // Caps Lock stays as a spare only while PTT is still on V,
            // where Simple Voice Chat starves the binding.
            boolean spareDown = bound.getCode() == GLFW.GLFW_KEY_V
                    && InputUtil.isKeyPressed(window, GLFW.GLFW_KEY_CAPS_LOCK);
            boolean pttDown = client.currentScreen == null && (boundDown || spareDown);
            if (pttDown != pttWasDown) {
                pttWasDown = pttDown;
                com.rafiq.core.RafiqLog.audio("push-to-talk key " + (pttDown ? "DOWN" : "UP"));
                companion.setPushToTalkHeld(pttDown);
            }
        });

        // Minimal HUD status, top-left. Hidden when the companion is off.
        HudRenderCallback.EVENT.register((drawContext, tickCounter) ->
                com.rafiq.ui.VoiceHudOverlay.render(drawContext, companion));
        HudRenderCallback.EVENT.register((drawContext, tickCounter) -> {
            if (!config.companionEnabled) return;
            String label;
            int color;
            if (config.micMuted) {
                label = "Rafiq: muted";
                color = 0xFF5555;
            } else if (companion.isCompanionSpeaking()) {
                label = "Rafiq: talking";
                color = 0x55FF55;
            } else if (companion.isUserSpeaking()) {
                label = "Rafiq: listening to you";
                color = 0xFFFF55;
            } else {
                label = "Rafiq: " + companion.state().name().toLowerCase();
                color = 0xAAAAAA;
            }
            drawContext.drawTextWithShadow(
                    net.minecraft.client.MinecraftClient.getInstance().textRenderer,
                    Text.literal(label), 6, 6, color);
        });

        WorldRenderEvents.AFTER_TRANSLUCENT.register(context ->
                com.rafiq.orb.OrbCompanion.get().render(context));

        if (config.companionEnabled) {
            companion.start();
        }
    }
}
