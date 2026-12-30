package com.rafiq.audio;

import javax.sound.sampled.TargetDataLine;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.Consumer;

/**
 * Captures 16 kHz PCM16 mono in 32 ms chunks.
 *
 * A local energy gate decides what is worth sending: silence is never
 * streamed, which keeps audio token spend (and the 65k TPM budget) for
 * actual speech. A short pre-roll ring keeps the first syllable, and a
 * hangover keeps word endings. Push-to-talk bypasses the gate.
 */
public final class MicCapture {
    private static final int CHUNK_BYTES = 1024; // 512 samples = 32 ms @16kHz
    private static final int PRE_ROLL_CHUNKS = 12; // ~384 ms
    private static final long HANGOVER_MS = 900;

    private final Consumer<byte[]> onSpeechChunk;
    private final Runnable onSpeechStart;
    private final Runnable onSpeechEnd;

    private volatile boolean running;
    private volatile boolean pushToTalkHeld;
    private volatile boolean pushToTalkMode;
    private volatile boolean muted;
    private volatile double threshold = 0.012;
    /** Raised while the companion speaks so his own voice doesn't trigger barge-in. */
    private volatile double thresholdMultiplier = 1.0;

    private Thread thread;
    private TargetDataLine line;
    private volatile String deviceName = "";
    private volatile double lastRms;
    private volatile double peakRms;
    private volatile boolean gateOpen;
    private double hpPrevIn, hpPrevOut;
    private volatile double noiseFloor = 0.002;
    private volatile double lastGain = 1.0;
    private volatile double lastOutputRms;
    private long speechStartMs;
    private int loudChunks;
    private double rmsSum;

    public double noiseFloor() { return noiseFloor; }
    public double lastGain() { return lastGain; }
    public double lastOutputRms() { return lastOutputRms; }
    public String speechStats() {
        long dur = speechStartMs == 0 ? 0 : System.currentTimeMillis() - speechStartMs;
        double avg = loudChunks == 0 ? 0 : rmsSum / loudChunks;
        return String.format("durationMs=%d agcGain=%.2f avgRms=%.4f peakAfterAgc=%.3f noiseFloor=%.4f loudChunks=%d",
                dur, lastGain, avg, lastOutputRms, noiseFloor, loudChunks);
    }

    /** DC removal + 85Hz high-pass + soft AGC/limiter. Returns processed PCM. */
    private byte[] process(byte[] pcm, double rms, double dynamicGate) {
        int n = pcm.length / 2;
        double[] x = new double[n];
        double mean = 0;
        for (int i = 0; i < n; i++) {
            short v = (short) ((pcm[i * 2] & 0xFF) | (pcm[i * 2 + 1] << 8));
            x[i] = v / 32768.0;
            mean += x[i];
        }
        mean /= Math.max(1, n);
        double gain = lastGain;
        if (rms > Math.max(0.0008, noiseFloor * 2.0)) {
            double desired = Math.min(32.0, 0.12 / Math.max(rms, 0.0005));
            double alpha = desired > gain ? 0.25 : 0.08;
            gain = gain + (desired - gain) * alpha;
        }
        lastGain = gain;
        byte[] out = new byte[pcm.length];
        double outSum = 0;
        for (int i = 0; i < n; i++) {
            double in = x[i] - mean;
            double y = 0.967 * (hpPrevOut + in - hpPrevIn);
            hpPrevIn = in;
            hpPrevOut = y;
            double v = Math.tanh(y * gain);
            outSum += v * v;
            short sv = (short) Math.max(-32767, Math.min(32767, v * 32767));
            out[i * 2] = (byte) (sv & 0xFF);
            out[i * 2 + 1] = (byte) ((sv >> 8) & 0xFF);
        }
        lastOutputRms = n == 0 ? 0 : Math.sqrt(outSum / n);
        return out;
    }

    public MicCapture(Consumer<byte[]> onSpeechChunk, Runnable onSpeechStart, Runnable onSpeechEnd) {
        this.onSpeechChunk = onSpeechChunk;
        this.onSpeechStart = onSpeechStart;
        this.onSpeechEnd = onSpeechEnd;
    }

    public synchronized void start(String preferredDevice) throws Exception {
        if (running) return;
        line = AudioDevices.openMic(preferredDevice);
        deviceName = preferredDevice == null || preferredDevice.isBlank() ? "Default" : preferredDevice;
        line.start();
        running = true;
        thread = new Thread(this::loop, "rafiq-mic");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void stop() {
        running = false;
        if (line != null) {
            try { line.stop(); } catch (Exception ignored) {}
            try { line.close(); } catch (Exception ignored) {}
            line = null;
        }
        if (thread != null) {
            thread.interrupt();
            thread = null;
        }
    }

    public boolean isRunning() { return running; }
    public double lastRms() { return lastRms; }
    public double peakRms() { return peakRms; }
    public boolean gateOpen() { return gateOpen; }
    public void resetPeak() { peakRms = 0; }
    public String deviceName() { return deviceName; }
    public void setPushToTalkHeld(boolean held) { this.pushToTalkHeld = held; }
    public void setPushToTalkMode(boolean mode) { this.pushToTalkMode = mode; }
    public void setMuted(boolean muted) { this.muted = muted; }
    public void setThreshold(double threshold) { this.threshold = threshold; }
    public void setThresholdMultiplier(double m) { this.thresholdMultiplier = m; }

    private void loop() {
        byte[] buffer = new byte[CHUNK_BYTES];
        Deque<byte[]> preRoll = new ArrayDeque<>();
        boolean speaking = false;
        long lastLoudAt = 0;
        int consecutiveLoud = 0;

        while (running) {
            int read;
            try {
                read = line.read(buffer, 0, buffer.length);
            } catch (Exception e) {
                break;
            }
            if (read <= 0) continue;
            byte[] chunk = new byte[read];
            System.arraycopy(buffer, 0, chunk, 0, read);

            if (muted) {
                if (speaking) {
                    speaking = false;
                    onSpeechEnd.run();
                }
                preRoll.clear();
                continue;
            }

            double rms = rms(chunk);
            lastRms = rms;
            if (rms > peakRms) peakRms = rms;
            if (!speaking) noiseFloor = noiseFloor * 0.98 + rms * 0.02;
            double dynamicGate = Math.max(Math.min(threshold, 0.0012), noiseFloor * 2.8);
            chunk = process(chunk, rms, dynamicGate);
            // In push-to-talk mode the gate opens ONLY while the key is held;
            // room noise must never look like sending.
            boolean loud = pushToTalkMode ? pushToTalkHeld
                    : rms > dynamicGate * thresholdMultiplier;
            gateOpen = speaking || loud;
            long now = System.currentTimeMillis();
            if (loud) lastLoudAt = now;

            // While the companion talks (multiplier > 1), require sustained
            // loudness before barging in, so echo/game noise can't cut him off.
            consecutiveLoud = loud ? consecutiveLoud + 1 : 0;
            int requiredChunks = pushToTalkMode ? 1 : thresholdMultiplier > 1.0 ? 8 : 2;
            if (loud) { loudChunks++; rmsSum += rms; }
            if (!speaking && loud && consecutiveLoud >= requiredChunks) {
                speaking = true;
                speechStartMs = now;
                loudChunks = 1;
                rmsSum = rms;
                onSpeechStart.run();
                for (byte[] pre : preRoll) onSpeechChunk.accept(pre);
                preRoll.clear();
                onSpeechChunk.accept(chunk);
            } else if (speaking) {
                onSpeechChunk.accept(chunk);
                if (!loud && now - lastLoudAt > HANGOVER_MS) {
                    speaking = false;
                    onSpeechEnd.run();
                }
            } else {
                preRoll.addLast(chunk);
                while (preRoll.size() > PRE_ROLL_CHUNKS) preRoll.pollFirst();
            }
        }
    }

    static double rms(byte[] pcm16le) {
        long sum = 0;
        int samples = pcm16le.length / 2;
        if (samples == 0) return 0;
        for (int i = 0; i + 1 < pcm16le.length; i += 2) {
            int s = (pcm16le[i] & 0xFF) | (pcm16le[i + 1] << 8);
            sum += (long) s * s;
        }
        return Math.sqrt(sum / (double) samples) / 32768.0;
    }
}
