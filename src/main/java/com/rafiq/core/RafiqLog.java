package com.rafiq.core;

import net.fabricmc.loader.api.FabricLoader;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Diagnostic log: logs/rafiq.log in the game directory.
 * Everything needed to debug without guessing: session lifecycle, setup
 * level, close codes, speech gate events, chunk/frame counters, tool calls,
 * usage, danger alerts, transcripts. The API key is NEVER written here.
 */
public final class RafiqLog {
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");
    private static final long MAX_BYTES = 2_000_000;
    private static BufferedWriter writer;
    private static boolean failed;

    private RafiqLog() {}

    public static Path path() {
        return FabricLoader.getInstance().getGameDir().resolve("logs").resolve("rafiq.log");
    }

    private static synchronized void ensureOpen() {
        if (writer != null || failed) return;
        try {
            Path p = path();
            Files.createDirectories(p.getParent());
            if (Files.exists(p) && Files.size(p) > MAX_BYTES) {
                Path old = p.resolveSibling("rafiq.old.log");
                Files.deleteIfExists(old);
                Files.move(p, old);
            }
            writer = Files.newBufferedWriter(p, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            writeRaw("==== Rafiq session started " + LocalDateTime.now() + " ====");
        } catch (IOException e) {
            failed = true;
        }
    }

    private static void writeRaw(String line) {
        try {
            writer.write(line);
            writer.newLine();
            writer.flush();
        } catch (IOException ignored) {
        }
    }

    public static synchronized void log(String category, String message) {
        ensureOpen();
        if (writer == null) return;
        writeRaw("[" + LocalTimeNow() + "] [" + category + "] " + message);
    }

    private static String LocalTimeNow() {
        return java.time.LocalTime.now().format(TS);
    }

    public static void session(String m) { log("SESSION", m); }
    public static void audio(String m) { log("AUDIO", m); }
    public static void vision(String m) { log("VISION", m); }
    public static void tool(String m) { log("TOOL", m); }
    public static void usage(String m) { log("USAGE", m); }
    public static void error(String m) { log("ERROR", m); }
    public static void chat(String m) { log("CHAT", m); }
    public static void state(String m) { log("STATE", m); }
}
