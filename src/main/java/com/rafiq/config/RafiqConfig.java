package com.rafiq.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * User configuration, stored in config/rafiq.json.
 *
 * The API key can come from the GEMINI_API_KEY environment variable (preferred,
 * nothing secret on disk) or from this file. The key is never logged.
 */
public final class RafiqConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static RafiqConfig instance;

    // --- Gemini ---
    public String apiKey = "";
    public String model = "gemini-4-live";
    public String voice = "Charon";
    /** Voices offered in the settings screen (prebuilt Live voices). */
    public static final String[] VOICES = {
            "Charon", "Orus", "Achird", "Puck", "Fenrir", "Iapetus",
            "Algenib", "Sadaltager", "Aoede", "Kore", "Leda", "Sulafat"
    };
    public static String voiceDescription(String voice) {
        return switch (voice) {
            case "Charon" -> "deep male, calm - best Saudi friend feel";
            case "Orus" -> "firm male";
            case "Achird" -> "friendly male";
            case "Puck" -> "upbeat young male";
            case "Fenrir" -> "excitable male";
            case "Iapetus" -> "clear male";
            case "Algenib" -> "gravelly male";
            case "Sadaltager" -> "knowledgeable male";
            case "Aoede" -> "breezy female";
            case "Kore" -> "firm female";
            case "Leda" -> "youthful female";
            case "Sulafat" -> "warm female";
            default -> "";
        };
    }

    // --- Behaviour ---
    public boolean companionEnabled = false;
    /** true = always listening (local voice gate), false = push-to-talk only. */
    public boolean continuousListening = true;
    public boolean micMuted = false;
    public double volume = 0.9;
    /** RMS threshold (0..1) for the local voice gate. */
    public double micGateThreshold = 0.012;
    public String micDevice = "";      // substring of mixer name, "" = system default
    public String speakerDevice = "";  // substring of mixer name, "" = system default

    // --- Vision ---
    public boolean visionEnabled = true;
    /** Seconds between ambient screen frames (sent only when the scene changed). */
    public double visionIntervalSeconds = 1.5;
    public int visionWidth = 768;
    public int lookWidth = 1024;
    public float jpegQuality = 0.62f;

    // --- Orb body ---
    public boolean orbEnabled = true;
    public String orbMode = "follow"; // follow | stay

    // --- Memory / transcript ---
    public boolean saveTranscript = true;
    public List<String> notes = new ArrayList<>();

    public static synchronized RafiqConfig get() {
        if (instance == null) {
            instance = load();
        }
        return instance;
    }

    public static Path configPath() {
        return FabricLoader.getInstance().getConfigDir().resolve("rafiq.json");
    }

    public static Path memoryPath() {
        return FabricLoader.getInstance().getConfigDir().resolve("rafiq-memory.json");
    }

    private static RafiqConfig load() {
        Path path = configPath();
        try {
            if (Files.exists(path)) {
                RafiqConfig cfg = GSON.fromJson(Files.readString(path, StandardCharsets.UTF_8), RafiqConfig.class);
                if (cfg != null) {
                    if (cfg.notes == null) cfg.notes = new ArrayList<>();
                    return cfg;
                }
            }
        } catch (Exception ignored) {
            // Corrupt config: fall back to defaults rather than crash the game.
        }
        RafiqConfig cfg = new RafiqConfig();
        cfg.save();
        return cfg;
    }

    public synchronized void save() {
        try {
            Files.createDirectories(configPath().getParent());
            Files.writeString(configPath(), GSON.toJson(this), StandardCharsets.UTF_8);
        } catch (IOException ignored) {
        }
    }

    /** Effective key: environment wins over the file. Never logged anywhere. */
    public String effectiveApiKey() {
        String env = System.getenv("GEMINI_API_KEY");
        if (env != null && !env.isBlank()) return env.trim();
        return apiKey == null ? "" : apiKey.trim();
    }

    public boolean hasApiKey() {
        return !effectiveApiKey().isEmpty();
    }
}
