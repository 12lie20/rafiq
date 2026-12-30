package com.rafiq.audio;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.Mixer;
import javax.sound.sampled.SourceDataLine;
import javax.sound.sampled.TargetDataLine;
import java.util.ArrayList;
import java.util.List;

/** Microphone / speaker discovery and opening via javax.sound (no natives to bundle). */
public final class AudioDevices {
    private AudioDevices() {}

    public static final AudioFormat MIC_FORMAT = new AudioFormat(16000f, 16, 1, true, false);
    public static final AudioFormat SPEAKER_FORMAT = new AudioFormat(24000f, 16, 2, true, false);

    public static List<String> micNames() {
        return names(new DataLine.Info(TargetDataLine.class, MIC_FORMAT));
    }

    public static List<String> speakerNames() {
        return names(new DataLine.Info(SourceDataLine.class, SPEAKER_FORMAT));
    }

    private static List<String> names(DataLine.Info info) {
        List<String> out = new ArrayList<>();
        for (Mixer.Info mixerInfo : AudioSystem.getMixerInfo()) {
            Mixer mixer = AudioSystem.getMixer(mixerInfo);
            if (mixer.isLineSupported(info)) {
                String name = mixerInfo.getName();
                if (!out.contains(name)) out.add(name);
            }
        }
        return out;
    }

    public static TargetDataLine openMic(String preferredSubstring) throws LineUnavailableException {
        DataLine.Info info = new DataLine.Info(TargetDataLine.class, MIC_FORMAT);
        Mixer mixer = findMixer(info, preferredSubstring);
        TargetDataLine line = mixer != null
                ? (TargetDataLine) mixer.getLine(info)
                : (TargetDataLine) AudioSystem.getLine(info);
        line.open(MIC_FORMAT, 16000); // ~0.5 s buffer
        return line;
    }

    public static SourceDataLine openSpeaker(String preferredSubstring) throws LineUnavailableException {
        DataLine.Info info = new DataLine.Info(SourceDataLine.class, SPEAKER_FORMAT);
        Mixer mixer = findMixer(info, preferredSubstring);
        SourceDataLine line = mixer != null
                ? (SourceDataLine) mixer.getLine(info)
                : (SourceDataLine) AudioSystem.getLine(info);
        line.open(SPEAKER_FORMAT, 96000); // ~1 s stereo buffer
        return line;
    }

    private static Mixer findMixer(DataLine.Info info, String preferredSubstring) {
        if (preferredSubstring == null || preferredSubstring.isBlank()) return null;
        String needle = preferredSubstring.toLowerCase();
        for (Mixer.Info mixerInfo : AudioSystem.getMixerInfo()) {
            if (mixerInfo.getName().toLowerCase().contains(needle)) {
                Mixer mixer = AudioSystem.getMixer(mixerInfo);
                if (mixer.isLineSupported(info)) return mixer;
            }
        }
        return null;
    }
}
