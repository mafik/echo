package eu.mrogalski.saidit;

import android.content.SharedPreferences;
import android.media.AudioFormat;
import android.media.AudioRecord;

public enum AudioPreset {
    OPUS_20K("opus_20k", true, 16000, 20000, ".ogg", "audio/ogg"),
    OPUS_64K("opus_64k", true, 48000, 64000, ".ogg", "audio/ogg"),
    WAV_48K("wav_48k", false, 48000, 48000 * 16, ".wav", "audio/wav");

    public static final AudioPreset DEFAULT = OPUS_64K;

    public final String id;
    public final boolean isOpus;
    public final int preferredSampleRate;
    public final int bitrateBps;
    public final String extension;
    public final String mimeType;

    AudioPreset(String id, boolean isOpus, int preferredSampleRate, int bitrateBps, String extension, String mimeType) {
        this.id = id;
        this.isOpus = isOpus;
        this.preferredSampleRate = preferredSampleRate;
        this.bitrateBps = bitrateBps;
        this.extension = extension;
        this.mimeType = mimeType;
    }

    public static AudioPreset fromPreferences(SharedPreferences preferences) {
        String id = preferences.getString(SaidIt.AUDIO_PRESET_KEY, null);
        if (id != null) {
            if ("opus_16k".equals(id)) {
                return OPUS_20K;
            }
            for (AudioPreset preset : values()) {
                if (preset.id.equals(id)) {
                    return preset;
                }
            }
        }
        if (preferences.contains(SaidIt.SAMPLE_RATE_KEY)) {
            int legacySampleRate = preferences.getInt(SaidIt.SAMPLE_RATE_KEY, 48000);
            if (legacySampleRate <= 8000) {
                return OPUS_20K;
            } else if (legacySampleRate <= 22050) {
                return OPUS_64K;
            }
            return WAV_48K;
        }
        return DEFAULT;
    }

    public int resolveSampleRate() {
        if (isSampleRateSupported(preferredSampleRate)) {
            return preferredSampleRate;
        }
        if (!isOpus && isSampleRateSupported(44100)) {
            return 44100;
        }
        if (isOpus && preferredSampleRate != 48000 && isSampleRateSupported(48000)) {
            return 48000;
        }
        if (isOpus && isSampleRateSupported(16000)) {
            return 16000;
        }
        return preferredSampleRate;
    }

    private static boolean isSampleRateSupported(int sampleRate) {
        return AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT) > 0;
    }

    /**
     * Estimated RAM consumption in bytes per second (including 1-byte varint length prefix
     * per 20 ms Opus packet for Opus presets, or exact 16-bit mono PCM rate for WAV).
     */
    public float estimatedBytesPerSecond(int actualSampleRate) {
        if (isOpus) {
            return (bitrateBps / 8f) + 50f;
        }
        return actualSampleRate * 2f;
    }

    public String getOutputMimeType() {
        if (!isOpus) {
            return RecordingStorage.getWavMimeType();
        }
        return mimeType;
    }
}
