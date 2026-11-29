package eu.mrogalski.saidit;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.ResultReceiver;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;
import android.text.format.DateUtils;
import android.util.Log;
import android.widget.Toast;

import java.io.IOException;

import simplesound.pcm.WavAudioFormat;
import simplesound.pcm.WavFileWriter;
import static eu.mrogalski.saidit.SaidIt.*;

public class SaidItService extends Service {
    static final String TAG = SaidItService.class.getSimpleName();
    private static final int FOREGROUND_NOTIFICATION_ID = 458;
    private static final String LEGACY_NOTIFICATION_CHANNEL_ID = "SaidItServiceChannel";
    private static final String NOTIFICATION_CHANNEL_ID = "EchoBackgroundListeningChannel";
    static final String EXTRA_RESULT_RECEIVER = "result_receiver";
    private static final int OPUS_PREROLL_PACKETS = 4; // 80 ms seek pre-roll (RFC 7845)
    private static final int AUDIO_RECORD_MAX_BUFFER_BYTES = 1920000;
    private static final int OPUS_PCM_SCRATCH_BYTES = 65536;

    volatile AudioPreset currentPreset;
    volatile int SAMPLE_RATE;
    volatile int FILL_RATE;

    RecordingStorage.PendingRecording pendingRecording; // used only in the audio thread
    AudioRecord audioRecord; // used only in the audio thread
    OpusStreamEncoder opusEncoder; // used only in the audio thread (non-null in Opus mode)
    OggOpusWriter oggOpusWriter; // used only in the audio thread (non-null while recording Opus)
    WavFileWriter wavFileWriter; // used only in the audio thread (non-null while recording WAV)
    byte[] opusPcmScratch; // used only in the audio thread
    final AudioMemory audioMemory = new AudioMemory(); // used only in the audio thread

    HandlerThread audioThread;
    Handler audioHandler; // used to post messages to audio thread

    private boolean isForeground = false;
    private boolean foregroundRequested = false;

    @Override
    public void onCreate() {
        final SharedPreferences preferences = this.getSharedPreferences(PACKAGE_NAME, MODE_PRIVATE);
        currentPreset = AudioPreset.fromPreferences(preferences);
        SAMPLE_RATE = currentPreset.resolveSampleRate();
        FILL_RATE = 2 * SAMPLE_RATE;
        Log.d(TAG, "Audio preset: " + currentPreset.id + ", sample rate: " + SAMPLE_RATE);

        audioThread = new HandlerThread("audioThread", Thread.MAX_PRIORITY);
        audioThread.start();
        audioHandler = new Handler(audioThread.getLooper());
    }

    @Override
    public void onDestroy() {
        stopRecording(null, "");
        innerStopListening();
        stopForeground(true);
        isForeground = false;
        foregroundRequested = false;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return new BackgroundRecorderBinder();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        return true;
    }

    public void ensureListeningIfEnabled() {
        if (state != STATE_READY) {
            return;
        }
        if (getSharedPreferences(PACKAGE_NAME, MODE_PRIVATE).getBoolean(AUDIO_MEMORY_ENABLED_KEY, true)) {
            innerStartListening();
        }
    }

    public void enableListening() {
        getSharedPreferences(PACKAGE_NAME, MODE_PRIVATE)
                .edit().putBoolean(AUDIO_MEMORY_ENABLED_KEY, true).commit();

        innerStartListening();
    }

    public void disableListening() {
        getSharedPreferences(PACKAGE_NAME, MODE_PRIVATE)
                .edit().putBoolean(AUDIO_MEMORY_ENABLED_KEY, false).commit();

        innerStopListening();
    }

    int state;

    static final int STATE_READY = 0;
    static final int STATE_LISTENING = 1;
    static final int STATE_RECORDING = 2;

    private void innerStartListening() {
        switch(state) {
            case STATE_READY:
                break;
            case STATE_LISTENING:
            case STATE_RECORDING:
                return;
        }

        if (!isForeground && !foregroundRequested) {
            foregroundRequested = true;
            try {
                startForegroundService(new Intent(this, this.getClass()));
            } catch (RuntimeException e) {
                foregroundRequested = false;
                Log.e(TAG, "Failed to start foreground service in innerStartListening", e);
                return;
            }
        }

        startAudioCapture(null);
    }

    private void startAudioCapture(final ResultReceiver resultReceiver) {
        switch(state) {
            case STATE_READY:
                break;
            case STATE_LISTENING:
            case STATE_RECORDING:
                if (resultReceiver != null) {
                    resultReceiver.send(Activity.RESULT_OK, null);
                }
                return;
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "RECORD_AUDIO permission missing, cannot start listening");
            if (resultReceiver != null) {
                resultReceiver.send(Activity.RESULT_CANCELED, null);
            }
            return;
        }
        state = STATE_LISTENING;

        Log.d(TAG, "Queueing: START LISTENING");

        final long memorySize = getSharedPreferences(PACKAGE_NAME, MODE_PRIVATE).getLong(AUDIO_MEMORY_SIZE_KEY, Runtime.getRuntime().maxMemory() / 4);
        final AudioPreset preset = currentPreset;
        final int sampleRate = SAMPLE_RATE;

        audioHandler.post(new Runnable() {
            @SuppressLint("MissingPermission")
            @Override
            public void run() {
                Log.d(TAG, "Executing: START LISTENING (" + preset.id + " @ " + sampleRate + " Hz)");
                Log.d(TAG, "Audio: INITIALIZING AUDIO_RECORD");

                int minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                int targetBuf = Math.max(minBuf * 4, Math.min(AUDIO_RECORD_MAX_BUFFER_BYTES, sampleRate * 2 * 10));
                audioRecord = new AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        targetBuf);
                if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED && minBuf > 0 && targetBuf > minBuf * 2) {
                    audioRecord.release();
                    audioRecord = new AudioRecord(
                            MediaRecorder.AudioSource.MIC,
                            sampleRate,
                            AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT,
                            minBuf * 2);
                }

                if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                    Log.e(TAG, "Audio: INITIALIZATION ERROR - releasing resources");
                    audioRecord.release();
                    audioRecord = null;
                    state = STATE_READY;
                    if (resultReceiver != null) {
                        resultReceiver.send(Activity.RESULT_CANCELED, null);
                    }
                    return;
                }

                if (opusEncoder != null) {
                    opusEncoder.close();
                    opusEncoder = null;
                }
                if (preset.isOpus) {
                    try {
                        opusEncoder = new OpusStreamEncoder(sampleRate, preset.bitrateBps);
                        if (opusPcmScratch == null) {
                            opusPcmScratch = new byte[OPUS_PCM_SCRATCH_BYTES];
                        }
                    } catch (IOException e) {
                        Log.e(TAG, "Audio: OPUS ENCODER INIT ERROR - releasing resources", e);
                        audioRecord.release();
                        audioRecord = null;
                        state = STATE_READY;
                        if (resultReceiver != null) {
                            resultReceiver.send(Activity.RESULT_CANCELED, null);
                        }
                        return;
                    }
                }

                Log.d(TAG, "Audio: ALLOCATING AudioMemory");
                audioMemory.clear();
                audioMemory.allocate(memorySize);

                Log.d(TAG, "Audio: STARTING AudioRecord");
                try {
                    audioRecord.startRecording();
                } catch (IllegalStateException | SecurityException e) {
                    Log.e(TAG, "Audio: START RECORDING ERROR - releasing resources", e);
                    audioRecord.release();
                    audioRecord = null;
                    if (opusEncoder != null) {
                        opusEncoder.close();
                        opusEncoder = null;
                    }
                    state = STATE_READY;
                    if (resultReceiver != null) {
                        resultReceiver.send(Activity.RESULT_CANCELED, null);
                    }
                    return;
                }
                audioHandler.post(audioReader);
                if (resultReceiver != null) {
                    resultReceiver.send(Activity.RESULT_OK, null);
                }
            }
        });
    }

    private void stopAudioCaptureOnly() {
        switch(state) {
            case STATE_READY:
            case STATE_RECORDING:
                return;
            case STATE_LISTENING:
                break;
        }
        state = STATE_READY;
        Log.d(TAG, "Queueing: STOP LISTENING");

        audioHandler.post(new Runnable() {
            @Override
            public void run() {
                Log.d(TAG, "Executing: STOP LISTENING");
                if (audioRecord != null) {
                    audioRecord.release();
                    audioRecord = null;
                }
                if (opusEncoder != null) {
                    opusEncoder.close();
                    opusEncoder = null;
                }
                audioHandler.removeCallbacks(audioReader);
                audioMemory.clear();
                audioMemory.allocate(0);
            }
        });
    }

    private void innerStopListening() {
        switch(state) {
            case STATE_READY:
            case STATE_RECORDING:
                return;
            case STATE_LISTENING:
                break;
        }
        stopAudioCaptureOnly();
        stopForeground(true);
        isForeground = false;
        foregroundRequested = false;
        stopService(new Intent(this, this.getClass()));
    }

    private String buildAutoBaseNameFromSeconds(float durationSeconds) {
        long millis = System.currentTimeMillis() - (long) (durationSeconds * 1000.0);
        final int flags = DateUtils.FORMAT_SHOW_TIME | DateUtils.FORMAT_SHOW_WEEKDAY | DateUtils.FORMAT_SHOW_DATE;
        final String dateTime = DateUtils.formatDateTime(SaidItService.this, millis, flags);
        return "Echo - " + dateTime;
    }

    private static int secondsToOpusPackets(float seconds) {
        if (seconds <= 0f) {
            return 0;
        }
        double packets = Math.ceil(seconds * 50.0);
        if (packets >= Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        return (int) packets;
    }

    public void dumpRecording(final float memorySeconds, final WavFileReceiver wavFileReceiver, final String newFileName) {
        if (state != STATE_LISTENING) throw new IllegalStateException("Not listening!");

        audioHandler.post(new Runnable() {
            @Override
            public void run() {
                flushAudioRecord();
                final AudioPreset preset = currentPreset;
                if (preset.isOpus) {
                    dumpOpusRecording(preset, memorySeconds, wavFileReceiver, newFileName);
                } else {
                    dumpWavRecording(preset, memorySeconds, wavFileReceiver, newFileName);
                }
            }
        });
    }

    private void dumpOpusRecording(final AudioPreset preset, float memorySeconds,
                                   final WavFileReceiver wavFileReceiver, String newFileName) {
        int requestedPackets = secondsToOpusPackets(memorySeconds);
        int availablePackets = audioMemory.countFilledPackets();
        int usePackets = Math.min(requestedPackets, availablePackets);

        String baseName = (newFileName != null && !newFileName.isEmpty())
                ? newFileName
                : buildAutoBaseNameFromSeconds(usePackets * 0.02f);

        RecordingStorage.PendingRecording pending;
        try {
            pending = RecordingStorage.createPendingRecording(
                    SaidItService.this, baseName, preset.extension, preset.getOutputMimeType());
        } catch (IOException e) {
            String targetDisplay = RecordingStorage.getDisplayDirectory(SaidItService.this) + "/" + baseName + preset.extension;
            Log.e(TAG, "Can't create output recording " + targetDisplay, e);
            showToast(getString(R.string.cant_create_file) + targetDisplay);
            return;
        }

        final String displayTarget = pending.displayDirectory + "/" + pending.requestedName;
        final int encoderPreSkip = (opusEncoder != null) ? opusEncoder.getEncoderPreSkipSamples() : 312;
        final OggOpusWriter[] writerHolder = new OggOpusWriter[1];
        float writtenRuntime = 0f;
        boolean wroteFile = false;

        try {
            audioMemory.readLastPackets(requestedPackets, OPUS_PREROLL_PACKETS, new AudioMemory.PacketSink() {
                @Override
                public void onStart(int prerollPackets, int audioPackets) throws IOException {
                    int totalPreSkip = encoderPreSkip + prerollPackets * OggOpusWriter.SAMPLES_PER_20MS_FRAME_48K;
                    writerHolder[0] = new OggOpusWriter(pending.pfd, SAMPLE_RATE, totalPreSkip, prerollPackets);
                }

                @Override
                public void onPacket(byte[] data, int offset, int length) throws IOException {
                    writerHolder[0].writePacket(data, offset, length);
                }
            });
            if (writerHolder[0] != null) {
                writtenRuntime = writerHolder[0].getAudioSecondsWritten();
                writerHolder[0].close();
                wroteFile = true;
            }
        } catch (IOException e) {
            if (writerHolder[0] != null) {
                try {
                    writerHolder[0].close();
                } catch (IOException ignored) {
                }
            }
            RecordingStorage.deletePendingRecording(SaidItService.this, pending);
            showToast(getString(R.string.error_during_writing_history_into) + displayTarget);
            Log.e(TAG, "Error writing Ogg Opus recording " + displayTarget, e);
        }

        if (wroteFile) {
            RecordingStorage.SavedRecording saved = RecordingStorage.finalizeRecording(
                    SaidItService.this, pending, 0L);
            if (wavFileReceiver != null) {
                wavFileReceiver.fileReady(saved, writtenRuntime);
            }
        }
    }

    private void dumpWavRecording(final AudioPreset preset, float memorySeconds,
                                  final WavFileReceiver wavFileReceiver, String newFileName) {
        int prependBytes = (int) Math.min(Integer.MAX_VALUE, (long) (memorySeconds * FILL_RATE));
        int bytesAvailable = audioMemory.countFilled();

        int skipBytes = Math.max(0, bytesAvailable - prependBytes);
        int useBytes = bytesAvailable - skipBytes;

        String baseName = (newFileName != null && !newFileName.isEmpty())
                ? newFileName
                : buildAutoBaseNameFromSeconds(useBytes / (float) FILL_RATE);

        RecordingStorage.PendingRecording pending;
        try {
            pending = RecordingStorage.createPendingRecording(
                    SaidItService.this, baseName, preset.extension, preset.getOutputMimeType());
        } catch (IOException e) {
            String targetDisplay = RecordingStorage.getDisplayDirectory(SaidItService.this) + "/" + baseName + preset.extension;
            Log.e(TAG, "Can't create output recording " + targetDisplay, e);
            showToast(getString(R.string.cant_create_file) + targetDisplay);
            return;
        }

        final String displayTarget = pending.displayDirectory + "/" + pending.requestedName;
        final WavAudioFormat format = new WavAudioFormat.Builder().sampleRate(SAMPLE_RATE).build();
        float writtenRuntime = 0f;
        long writtenBytes = 0L;
        boolean wroteFile = false;
        try (WavFileWriter writer = new WavFileWriter(format, pending.pfd)) {
            try {
                audioMemory.read(skipBytes, new AudioMemory.Consumer() {
                    @Override
                    public int consume(byte[] array, int offset, int count) throws IOException {
                        writer.write(array, offset, count);
                        return 0;
                    }
                });
            } catch (IOException e) {
                showToast(getString(R.string.error_during_writing_history_into) + displayTarget);
                Log.e(TAG, "Error during writing history into " + displayTarget, e);
            }
            writtenBytes = writer.getTotalSampleBytesWritten();
            writtenRuntime = writtenBytes / (float) FILL_RATE;
            wroteFile = true;
        } catch (IOException e) {
            RecordingStorage.deletePendingRecording(SaidItService.this, pending);
            showToast(getString(R.string.cant_create_file) + displayTarget);
            Log.e(TAG, "Can't create file " + displayTarget, e);
        }

        if (wroteFile) {
            RecordingStorage.SavedRecording saved = RecordingStorage.finalizeRecording(
                    SaidItService.this, pending, 44L + writtenBytes);
            if (wavFileReceiver != null) {
                wavFileReceiver.fileReady(saved, writtenRuntime);
            }
        }
    }

    private void showToast(final String message) {
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(SaidItService.this, message, Toast.LENGTH_LONG).show();
            }
        });
    }

    public void startRecording(final float prependedMemorySeconds) {
        switch(state) {
            case STATE_READY:
                innerStartListening();
                break;
            case STATE_LISTENING:
                break;
            case STATE_RECORDING:
                return;
        }
        state = STATE_RECORDING;

        audioHandler.post(new Runnable() {
            @Override
            public void run() {
                flushAudioRecord();
                final AudioPreset preset = currentPreset;
                if (preset.isOpus) {
                    startOpusRecording(preset, prependedMemorySeconds);
                } else {
                    startWavRecording(preset, prependedMemorySeconds);
                }
            }
        });
    }

    private void startOpusRecording(final AudioPreset preset, float prependedMemorySeconds) {
        int requestedPackets = secondsToOpusPackets(prependedMemorySeconds);
        int availablePackets = audioMemory.countFilledPackets();
        int usePackets = Math.min(requestedPackets, availablePackets);
        String baseName = buildAutoBaseNameFromSeconds(usePackets * 0.02f);

        try {
            pendingRecording = RecordingStorage.createPendingRecording(
                    SaidItService.this, baseName, preset.extension, preset.getOutputMimeType());
        } catch (IOException e) {
            final String targetDisplay = RecordingStorage.getDisplayDirectory(SaidItService.this) + "/" + baseName + preset.extension;
            final String errorMessage = getString(R.string.cant_create_file) + targetDisplay;
            showToast(errorMessage);
            Log.e(TAG, errorMessage, e);
            state = STATE_LISTENING;
            return;
        }

        final String finalPath = pendingRecording.displayDirectory + "/" + pendingRecording.requestedName;
        final int encoderPreSkip = (opusEncoder != null) ? opusEncoder.getEncoderPreSkipSamples() : 312;

        try {
            audioMemory.readLastPackets(requestedPackets, OPUS_PREROLL_PACKETS, new AudioMemory.PacketSink() {
                @Override
                public void onStart(int prerollPackets, int audioPackets) throws IOException {
                    int totalPreSkip = encoderPreSkip + prerollPackets * OggOpusWriter.SAMPLES_PER_20MS_FRAME_48K;
                    oggOpusWriter = new OggOpusWriter(pendingRecording.pfd, SAMPLE_RATE, totalPreSkip, prerollPackets);
                }

                @Override
                public void onPacket(byte[] data, int offset, int length) throws IOException {
                    oggOpusWriter.writePacket(data, offset, length);
                }
            });
        } catch (IOException e) {
            final String errorMessage = getString(R.string.error_during_writing_history_into) + finalPath;
            showToast(errorMessage);
            Log.e(TAG, errorMessage, e);
            if (oggOpusWriter != null) {
                stopRecording(null, "");
            } else {
                RecordingStorage.deletePendingRecording(SaidItService.this, pendingRecording);
                pendingRecording = null;
                state = STATE_LISTENING;
            }
        }
    }

    private void startWavRecording(final AudioPreset preset, float prependedMemorySeconds) {
        int prependBytes = (int) Math.min(Integer.MAX_VALUE, (long) (prependedMemorySeconds * FILL_RATE));
        int bytesAvailable = audioMemory.countFilled();

        int skipBytes = Math.max(0, bytesAvailable - prependBytes);
        int useBytes = bytesAvailable - skipBytes;

        String baseName = buildAutoBaseNameFromSeconds(useBytes / (float) FILL_RATE);
        try {
            pendingRecording = RecordingStorage.createPendingRecording(
                    SaidItService.this, baseName, preset.extension, preset.getOutputMimeType());
        } catch (IOException e) {
            final String targetDisplay = RecordingStorage.getDisplayDirectory(SaidItService.this) + "/" + baseName + preset.extension;
            final String errorMessage = getString(R.string.cant_create_file) + targetDisplay;
            showToast(errorMessage);
            Log.e(TAG, errorMessage, e);
            state = STATE_LISTENING;
            return;
        }

        final String finalPath = pendingRecording.displayDirectory + "/" + pendingRecording.requestedName;
        WavAudioFormat format = new WavAudioFormat.Builder().sampleRate(SAMPLE_RATE).build();
        try {
            wavFileWriter = new WavFileWriter(format, pendingRecording.pfd);
        } catch (IOException e) {
            RecordingStorage.deletePendingRecording(SaidItService.this, pendingRecording);
            pendingRecording = null;
            final String errorMessage = getString(R.string.cant_create_file) + finalPath;
            showToast(errorMessage);
            Log.e(TAG, errorMessage, e);
            state = STATE_LISTENING;
            return;
        }

        if (skipBytes < bytesAvailable) {
            try {
                audioMemory.read(skipBytes, new AudioMemory.Consumer() {
                    @Override
                    public int consume(byte[] array, int offset, int count) throws IOException {
                        wavFileWriter.write(array, offset, count);
                        return 0;
                    }
                });
            } catch (IOException e) {
                final String errorMessage = getString(R.string.error_during_writing_history_into) + finalPath;
                showToast(errorMessage);
                Log.e(TAG, errorMessage, e);
                stopRecording(null, "");
            }
        }
    }

    public long getMemorySize() {
        return audioMemory.getAllocatedMemorySize();
    }

    public void setMemorySize(final long memorySize) {
        final SharedPreferences preferences = this.getSharedPreferences(PACKAGE_NAME, MODE_PRIVATE);
        preferences.edit().putLong(AUDIO_MEMORY_SIZE_KEY, memorySize).commit();

        if (preferences.getBoolean(AUDIO_MEMORY_ENABLED_KEY, true)) {
            audioHandler.post(new Runnable() {
                @Override
                public void run() {
                    audioMemory.allocate(memorySize);
                }
            });
        }
    }

    public AudioPreset getAudioPreset() {
        return currentPreset;
    }

    public int getSamplingRate() {
        return SAMPLE_RATE;
    }

    public void setAudioPreset(AudioPreset preset) {
        if (preset == null) {
            return;
        }
        switch(state) {
            case STATE_RECORDING:
                return;
            case STATE_READY:
            case STATE_LISTENING:
                break;
        }

        final SharedPreferences preferences = this.getSharedPreferences(PACKAGE_NAME, MODE_PRIVATE);
        preferences.edit().putString(AUDIO_PRESET_KEY, preset.id).commit();

        boolean wasListening = (state == STATE_LISTENING);
        if (wasListening) {
            stopAudioCaptureOnly();
        }
        currentPreset = preset;
        SAMPLE_RATE = preset.resolveSampleRate();
        FILL_RATE = 2 * SAMPLE_RATE;
        if (wasListening) {
            startAudioCapture(null);
        }
    }

    public interface WavFileReceiver {
        public void fileReady(RecordingStorage.SavedRecording recording, float runtime);
    }

    public void stopRecording(final WavFileReceiver wavFileReceiver, String newFileName) {
        switch(state) {
            case STATE_READY:
            case STATE_LISTENING:
                return;
            case STATE_RECORDING:
                break;
        }
        state = STATE_LISTENING;

        audioHandler.post(new Runnable() {
            @Override
            public void run() {
                flushAudioRecord();
                if (oggOpusWriter != null && pendingRecording != null) {
                    float runtime = oggOpusWriter.getAudioSecondsWritten();
                    try {
                        oggOpusWriter.close();
                    } catch (IOException e) {
                        Log.e(TAG, "CLOSING OPUS ERROR", e);
                    }
                    RecordingStorage.SavedRecording saved = RecordingStorage.finalizeRecording(
                            SaidItService.this, pendingRecording, 0L);
                    if (wavFileReceiver != null) {
                        wavFileReceiver.fileReady(saved, runtime);
                    }
                    oggOpusWriter = null;
                    pendingRecording = null;
                } else if (wavFileWriter != null && pendingRecording != null) {
                    long writtenBytes = wavFileWriter.getTotalSampleBytesWritten();
                    try {
                        wavFileWriter.close();
                    } catch (IOException e) {
                        Log.e(TAG, "CLOSING WAV ERROR", e);
                    }
                    RecordingStorage.SavedRecording saved = RecordingStorage.finalizeRecording(
                            SaidItService.this, pendingRecording, 44L + writtenBytes);
                    if (wavFileReceiver != null) {
                        wavFileReceiver.fileReady(saved, writtenBytes / (float) FILL_RATE);
                    }
                    wavFileWriter = null;
                    pendingRecording = null;
                }
            }
        });

        final SharedPreferences preferences = this.getSharedPreferences(PACKAGE_NAME, MODE_PRIVATE);
        if (!preferences.getBoolean(AUDIO_MEMORY_ENABLED_KEY, true)) {
            innerStopListening();
        }

        stopForeground(true);
    }

    private void flushAudioRecord() {
        // Only allowed on the audio thread
        assert audioHandler.getLooper() == Looper.myLooper();
        audioHandler.removeCallbacks(audioReader); // remove any delayed callbacks
        audioReader.run();
        if (opusEncoder != null) {
            try {
                opusEncoder.drainAvailable(opusPacketListener);
            } catch (IOException e) {
                Log.e(TAG, "Error draining Opus encoder during flush", e);
            }
        }
    }

    private void scheduleNextAudioRead() {
        if (audioRecord == null) {
            return;
        }
        float bufferSizeInSeconds = audioRecord.getBufferSizeInFrames() / (float) SAMPLE_RATE;
        float delaySeconds = bufferSizeInSeconds - 1;
        delaySeconds = Math.max(delaySeconds, bufferSizeInSeconds * 0.5f);
        delaySeconds = Math.min(delaySeconds, bufferSizeInSeconds * 0.9f);
        delaySeconds = Math.max(delaySeconds, 0.1f);
        audioHandler.postDelayed(audioReader, (long) (delaySeconds * 1000));
    }

    final OpusStreamEncoder.PacketListener opusPacketListener = new OpusStreamEncoder.PacketListener() {
        @Override
        public void onEncodedPacket(byte[] data, int offset, int length) throws IOException {
            audioMemory.appendPacket(data, offset, length);
            if (oggOpusWriter != null) {
                oggOpusWriter.writePacket(data, offset, length);
            }
        }
    };

    final AudioMemory.Consumer filler = new AudioMemory.Consumer() {
        @Override
        public int consume(final byte[] array, final int offset, final int count) throws IOException {
            if (audioRecord == null) {
                return 0;
            }
            final int read = audioRecord.read(array, offset, count, AudioRecord.READ_NON_BLOCKING);
            if (read == AudioRecord.ERROR_BAD_VALUE) {
                Log.e(TAG, "AUDIO RECORD ERROR - BAD VALUE");
                return 0;
            }
            if (read == AudioRecord.ERROR_INVALID_OPERATION) {
                Log.e(TAG, "AUDIO RECORD ERROR - INVALID OPERATION");
                return 0;
            }
            if (read == AudioRecord.ERROR) {
                Log.e(TAG, "AUDIO RECORD ERROR - UNKNOWN ERROR");
                return 0;
            }
            if (wavFileWriter != null && read > 0) {
                wavFileWriter.write(array, offset, read);
            }
            if (read == count) {
                // We've filled the buffer, so let's read again.
                audioHandler.post(audioReader);
            } else {
                scheduleNextAudioRead();
            }
            return read;
        }
    };

    final Runnable audioReader = new Runnable() {
        @Override
        public void run() {
            try {
                if (opusEncoder != null) {
                    if (audioRecord == null) {
                        return;
                    }
                    final int read = audioRecord.read(opusPcmScratch, 0, opusPcmScratch.length, AudioRecord.READ_NON_BLOCKING);
                    if (read == AudioRecord.ERROR_BAD_VALUE) {
                        Log.e(TAG, "AUDIO RECORD ERROR - BAD VALUE");
                        return;
                    }
                    if (read == AudioRecord.ERROR_INVALID_OPERATION) {
                        Log.e(TAG, "AUDIO RECORD ERROR - INVALID OPERATION");
                        return;
                    }
                    if (read == AudioRecord.ERROR) {
                        Log.e(TAG, "AUDIO RECORD ERROR - UNKNOWN ERROR");
                        return;
                    }
                    if (read > 0) {
                        opusEncoder.encode(opusPcmScratch, 0, read, opusPacketListener);
                    }
                    if (read == opusPcmScratch.length) {
                        audioHandler.post(audioReader);
                    } else {
                        scheduleNextAudioRead();
                    }
                } else {
                    audioMemory.fill(filler);
                }
            } catch (IOException e) {
                String name = (pendingRecording != null) ? pendingRecording.requestedName : "";
                final String errorMessage = getString(R.string.error_during_recording_into) + name;
                showToast(errorMessage);
                Log.e(TAG, errorMessage, e);
                stopRecording(null, "");
            }
        }
    };

    public interface StateCallback {
        public void state(boolean listeningEnabled, boolean recording, float memorized, float totalMemory, float recorded);
    }

    public void getState(final StateCallback stateCallback) {
        final SharedPreferences preferences = this.getSharedPreferences(PACKAGE_NAME, MODE_PRIVATE);
        final boolean listeningEnabled = preferences.getBoolean(AUDIO_MEMORY_ENABLED_KEY, true);
        final boolean recording = (state == STATE_RECORDING);
        final Handler sourceHandler = new Handler();
        // Note that we may not run this for quite a while, if audioReader decides to read a lot of audio!
        audioHandler.post(new Runnable() {
            @Override
            public void run() {
                flushAudioRecord();
                final AudioPreset preset = currentPreset;
                final AudioMemory.Stats stats = audioMemory.getStats(FILL_RATE);

                final float memorizedSeconds;
                final float totalSeconds;
                final float recordedSeconds;
                if (preset.isOpus) {
                    memorizedSeconds = stats.filledPackets * 0.02f;
                    totalSeconds = stats.totalBytes / preset.estimatedBytesPerSecond(SAMPLE_RATE);
                    recordedSeconds = (oggOpusWriter != null) ? oggOpusWriter.getAudioSecondsWritten() : 0f;
                } else {
                    float pcmBytesToSec = 1f / FILL_RATE;
                    memorizedSeconds = (stats.filledBytes + stats.estimationBytes) * pcmBytesToSec;
                    totalSeconds = stats.totalBytes * pcmBytesToSec;
                    recordedSeconds = (wavFileWriter != null)
                            ? (wavFileWriter.getTotalSampleBytesWritten() + stats.estimationBytes) * pcmBytesToSec
                            : 0f;
                }

                sourceHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        stateCallback.state(listeningEnabled, recording,
                                memorizedSeconds,
                                totalSeconds,
                                recordedSeconds);
                    }
                });
            }
        });
    }

    public float getBytesToSeconds() {
        return 1f / currentPreset.estimatedBytesPerSecond(SAMPLE_RATE);
    }

    class BackgroundRecorderBinder extends Binder {
        public SaidItService getService() {
            return SaidItService.this;
        }
    }

    @SuppressWarnings("deprecation")
    private static ResultReceiver getResultReceiver(Intent intent) {
        if (intent == null) {
            return null;
        }
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableExtra(EXTRA_RESULT_RECEIVER, ResultReceiver.class);
        }
        return intent.getParcelableExtra(EXTRA_RESULT_RECEIVER);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        ResultReceiver resultReceiver = getResultReceiver(intent);

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "RECORD_AUDIO permission missing in onStartCommand");
            foregroundRequested = false;
            if (resultReceiver != null) {
                resultReceiver.send(Activity.RESULT_CANCELED, null);
            }
            stopSelf();
            return START_NOT_STICKY;
        }

        if (!isForeground || foregroundRequested || resultReceiver != null) {
            try {
                Log.d(TAG, "Entering foreground service (microphone)");
                startForeground(FOREGROUND_NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
                isForeground = true;
                foregroundRequested = false;
            } catch (SecurityException | IllegalStateException e) {
                isForeground = false;
                foregroundRequested = false;
                Log.e(TAG, "Failed to enter foreground with microphone type", e);
                if (resultReceiver != null) {
                    resultReceiver.send(Activity.RESULT_CANCELED, null);
                }
                stopSelf();
                return START_NOT_STICKY;
            }
        }

        final SharedPreferences preferences = this.getSharedPreferences(PACKAGE_NAME, MODE_PRIVATE);
        if (preferences.getBoolean(AUDIO_MEMORY_ENABLED_KEY, true)) {
            startAudioCapture(resultReceiver);
        } else if (resultReceiver != null) {
            resultReceiver.send(Activity.RESULT_OK, null);
        }
        return START_STICKY;
    }

    static void ensureNotificationChannel(Context context) {
        NotificationManager notificationManager = context.getSystemService(NotificationManager.class);
        if (notificationManager == null) {
            return;
        }
        notificationManager.deleteNotificationChannel(LEGACY_NOTIFICATION_CHANNEL_ID);
        NotificationChannel channel = new NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                "Background listening",
                NotificationManager.IMPORTANCE_MIN
        );
        channel.setSound(null, null);
        channel.enableVibration(false);
        channel.setShowBadge(false);
        notificationManager.createNotificationChannel(channel);
    }

    private Notification buildNotification() {
        Intent intent = new Intent(this, SaidItActivity.class);
        PendingIntent pendingIntent = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE);

        ensureNotificationChannel(this);

        return new NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
                .setContentTitle(getString(R.string.recording))
                .setSmallIcon(R.drawable.ic_stat_notify_recording)
                .setContentIntent(pendingIntent)
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
                .build();
    }

}
