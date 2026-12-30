package com.rafiq.audio;

import com.rafiq.core.RafiqLog;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.openal.AL10;
import org.lwjgl.openal.AL11;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Plays the companion's voice as a REAL positional sound source in
 * Minecraft's own OpenAL engine, located at the orb. The game's listener
 * (the player) then produces genuine distance attenuation, direction and
 * doppler-free spatialisation - a far orb sounds far, not merely quieter.
 *
 * All OpenAL calls happen on the client (main) thread via tick(); audio
 * chunks arriving from the network thread are queued lock-free.
 * Falls back to plain stereo playback if OpenAL is unavailable.
 */
public final class PositionalSpeaker {
    private final ConcurrentLinkedQueue<byte[]> pending = new ConcurrentLinkedQueue<>();
    private final Queue<Integer> freeBuffers = new ArrayDeque<>();
    private final SpeakerPlayer fallback = new SpeakerPlayer();
    private int source = -1;
    private boolean alFailed;
    private volatile boolean playing;
    private volatile long lastAudioAt;
    private volatile double volume = 0.9;
    private Vec3d position;
    private volatile String preferredSpeakerDevice = "";
    private volatile float currentLevel;

    public void setPreferredDevice(String device) {
        preferredSpeakerDevice = device == null ? "" : device;
    }

    public void setSpatial(double pan, double gain) {
        fallback.setSpatial(pan, gain);
    }

    /** Real voice loudness 0..1 for lip-sync. */
    public float currentLevel() {
        currentLevel *= 0.92f;
        return currentLevel;
    }

    public void setVolume(double volume) {
        this.volume = volume;
        fallback.setVolume(volume);
    }

    public void enqueue(byte[] monoPcm24k) {
        double sum = 0;
        int samples = 0;
        for (int i = 0; i + 1 < monoPcm24k.length; i += 2) {
            int v = (monoPcm24k[i] & 0xFF) | (monoPcm24k[i + 1] << 8);
            sum += (double) v * v;
            samples++;
        }
        if (samples > 0) {
            float rms = (float) Math.min(1.0, Math.sqrt(sum / samples) / 9000.0);
            currentLevel = Math.max(currentLevel, rms);
        }
        if (alFailed) {
            fallback.enqueue(monoPcm24k);
            return;
        }
        pending.add(monoPcm24k);
        lastAudioAt = System.currentTimeMillis();
    }

    private volatile boolean interruptRequested;

    public void interrupt() {
        // May be called from the network thread: only flag it here,
        // the actual OpenAL stop happens in tick() on the main thread.
        pending.clear();
        fallback.interrupt();
        interruptRequested = true;
        playing = false;
    }

    private void applyInterrupt() {
        if (!interruptRequested) return;
        interruptRequested = false;
        if (source != -1) {
            AL10.alSourceStop(source);
            int queued = AL10.alGetSourcei(source, AL10.AL_BUFFERS_QUEUED);
            for (int i = 0; i < queued; i++) {
                int buffer = AL10.alSourceUnqueueBuffers(source);
                if (buffer != 0) freeBuffers.add(buffer);
            }
        }
    }

    public boolean isSpeaking() {
        return playing || !pending.isEmpty()
                || System.currentTimeMillis() - lastAudioAt < 400;
    }

    public int queuedChunks() { return pending.size(); }

    /** Main-thread pump: position the source at the orb and feed buffers. */
    public void tick(Vec3d orbPosition) {
        if (alFailed) return;
        try {
            if (source == -1) initSource();
            applyInterrupt();
            if (orbPosition != null) {
                position = orbPosition;
                AL10.alSource3f(source, AL10.AL_POSITION,
                        (float) orbPosition.x, (float) orbPosition.y, (float) orbPosition.z);
            }
            AL10.alSourcef(source, AL10.AL_GAIN, (float) volume);

            // Recycle finished buffers.
            int processed = AL10.alGetSourcei(source, AL10.AL_BUFFERS_PROCESSED);
            for (int i = 0; i < processed; i++) {
                int buffer = AL10.alSourceUnqueueBuffers(source);
                if (buffer != 0) freeBuffers.add(buffer);
            }

            byte[] chunk;
            while ((chunk = pending.poll()) != null) {
                Integer buffer = freeBuffers.poll();
                if (buffer == null) {
                    buffer = AL10.alGenBuffers();
                    if (AL10.alGetError() != AL10.AL_NO_ERROR || buffer == 0) {
                        pending.add(chunk);
                        break;
                    }
                }
                ByteBuffer data = ByteBuffer.allocateDirect(chunk.length)
                        .order(ByteOrder.LITTLE_ENDIAN);
                data.put(chunk).flip();
                AL10.alBufferData(buffer, AL10.AL_FORMAT_MONO16, data, 24000);
                AL10.alSourceQueueBuffers(source, buffer);
            }

            int state = AL10.alGetSourcei(source, AL10.AL_SOURCE_STATE);
            int queued = AL10.alGetSourcei(source, AL10.AL_BUFFERS_QUEUED);
            if (queued > 0 && state != AL10.AL_PLAYING) {
                AL10.alSourcePlay(source);
            }
            playing = state == AL10.AL_PLAYING || queued > 0;
        } catch (Throwable t) {
            alFailed = true;
            RafiqLog.error("positional audio failed, falling back to stereo: " + t);
            try {
                fallback.start(preferredSpeakerDevice);
            } catch (Exception e) {
                RafiqLog.error("fallback speaker failed to start: " + e);
            }
        }
    }

    private void initSource() {
        source = AL10.alGenSources();
        int error = AL10.alGetError();
        if (error != AL10.AL_NO_ERROR || source == 0) {
            throw new IllegalStateException("alGenSources error " + error);
        }
        AL10.alSourcei(source, AL10.AL_SOURCE_RELATIVE, AL10.AL_FALSE);
        AL10.alSourcef(source, AL10.AL_REFERENCE_DISTANCE, 3.0f);
        AL10.alSourcef(source, AL11.AL_MAX_DISTANCE, 64.0f);
        AL10.alSourcef(source, AL10.AL_ROLLOFF_FACTOR, 1.1f);
        RafiqLog.state("positional audio source created id=" + source
                + " referenceDistance=3 maxDistance=64");
    }

    public void close() {
        interrupt();
        fallback.stop();
        if (source != -1) {
            try {
                AL10.alSourceStop(source);
                int queued = AL10.alGetSourcei(source, AL10.AL_BUFFERS_QUEUED);
                for (int i = 0; i < queued; i++) {
                    int b = AL10.alSourceUnqueueBuffers(source);
                    if (b != 0) AL10.alDeleteBuffers(b);
                }
                Integer b;
                while ((b = freeBuffers.poll()) != null) AL10.alDeleteBuffers(b);
                AL10.alDeleteSources(source);
            } catch (Throwable ignored) {}
            source = -1;
        }
    }

    public Vec3d position() { return position; }
    public boolean usingFallback() { return alFailed; }
}
