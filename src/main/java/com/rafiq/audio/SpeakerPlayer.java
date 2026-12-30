package com.rafiq.audio;

import javax.sound.sampled.SourceDataLine;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Plays the model's 24 kHz PCM16 audio. interrupt() drops everything queued
 * and flushes the line so barge-in feels instant.
 */
public final class SpeakerPlayer {
    private final BlockingQueue<byte[]> queue = new LinkedBlockingQueue<>();
    private final AtomicBoolean playing = new AtomicBoolean(false);
    private volatile boolean running;
    private volatile double volume = 0.9;
    private volatile double pan;   // -1 left .. 1 right (orb position)
    private volatile double gain = 1.0;
    private Thread thread;
    private SourceDataLine line;
    private volatile long lastAudioAt = 0;

    public synchronized void start(String preferredDevice) throws Exception {
        if (running) return;
        line = AudioDevices.openSpeaker(preferredDevice);
        line.start();
        running = true;
        thread = new Thread(this::loop, "rafiq-speaker");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void stop() {
        running = false;
        queue.clear();
        if (thread != null) {
            thread.interrupt();
            thread = null;
        }
        if (line != null) {
            try { line.stop(); } catch (Exception ignored) {}
            try { line.close(); } catch (Exception ignored) {}
            line = null;
        }
        playing.set(false);
    }

    public void enqueue(byte[] pcm24k) {
        if (!running || pcm24k == null || pcm24k.length == 0) return;
        lastAudioAt = System.currentTimeMillis();
        queue.offer(pcm24k);
    }

    /** Barge-in: stop talking right now. */
    public void interrupt() {
        queue.clear();
        SourceDataLine l = line;
        if (l != null) {
            try { l.flush(); } catch (Exception ignored) {}
        }
        playing.set(false);
    }

    public int queuedChunks() { return queue.size(); }

    public boolean isSpeaking() {
        return playing.get() || !queue.isEmpty()
                || System.currentTimeMillis() - lastAudioAt < 400;
    }

    public void setSpatial(double pan, double gain) {
        this.pan = Math.max(-1, Math.min(1, pan));
        this.gain = Math.max(0, Math.min(1, gain));
    }

    public void setVolume(double volume) {
        this.volume = Math.max(0.0, Math.min(1.0, volume));
    }

    private void loop() {
        while (running) {
            byte[] chunk;
            try {
                chunk = queue.take();
            } catch (InterruptedException e) {
                break;
            }
            SourceDataLine l = line;
            if (l == null) continue;
            playing.set(true);
            byte[] scaled = toStereo(chunk, volume * gain, pan);
            int offset = 0;
            while (offset < scaled.length && running) {
                int written = l.write(scaled, offset, scaled.length - offset);
                if (written <= 0) break;
                offset += written;
                // If interrupt() flushed the queue, abandon the rest fast.
                if (queue.isEmpty() && !playing.get()) break;
            }
            if (queue.isEmpty()) playing.set(false);
        }
    }

    /** Mono 24 kHz -> stereo with equal-power pan from the orb's position. */
    private static byte[] toStereo(byte[] mono, double volume, double pan) {
        double angle = (pan + 1.0) * Math.PI / 4.0;
        double leftGain = Math.cos(angle) * volume;
        double rightGain = Math.sin(angle) * volume;
        byte[] out = new byte[mono.length * 2];
        for (int i = 0, j = 0; i + 1 < mono.length; i += 2, j += 4) {
            int s = (mono[i] & 0xFF) | (mono[i + 1] << 8);
            int l = clamp16((int) Math.round(s * leftGain));
            int r = clamp16((int) Math.round(s * rightGain));
            out[j] = (byte) (l & 0xFF);
            out[j + 1] = (byte) ((l >> 8) & 0xFF);
            out[j + 2] = (byte) (r & 0xFF);
            out[j + 3] = (byte) ((r >> 8) & 0xFF);
        }
        return out;
    }

    private static int clamp16(int v) {
        return Math.max(-32768, Math.min(32767, v));
    }
}
