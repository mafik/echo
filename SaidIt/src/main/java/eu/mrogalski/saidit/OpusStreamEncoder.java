package eu.mrogalski.saidit;

import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Log;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Continuous streaming Opus encoder backed by Android's MediaCodec ("audio/opus").
 * Buffers incoming 16-bit mono PCM into exact 20 ms frames and emits raw RFC 6716 Opus packets.
 */
public final class OpusStreamEncoder implements Closeable {

    private static final String TAG = "OpusStreamEncoder";
    private static final int DEFAULT_PRE_SKIP_48K = 312; // Standard libopus 6.5 ms lookahead at 48 kHz

    public interface PacketListener {
        void onEncodedPacket(byte[] data, int offset, int length) throws IOException;
    }

    private final MediaCodec codec;
    private final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
    private final int sampleRate;
    private final int frameBytes; // Exact bytes for one 20 ms mono 16-bit PCM frame
    private final byte[] pendingPcm;
    private int pendingPcmBytes = 0;
    private byte[] outputScratch = new byte[2048];
    private long presentationTimeUs = 0L;
    private int encoderPreSkipSamples = DEFAULT_PRE_SKIP_48K;
    private boolean closed = false;

    public OpusStreamEncoder(int sampleRate, int bitrateBps) throws IOException {
        this.sampleRate = sampleRate;
        this.frameBytes = (sampleRate * 2) / 50; // 20 ms: 640 B @ 16 kHz, 1920 B @ 48 kHz
        this.pendingPcm = new byte[frameBytes];

        MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, sampleRate, 1);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps);
        format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT);

        try {
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
        } catch (Exception e) {
            throw new IOException("Failed to initialize Opus MediaCodec encoder (" + sampleRate + " Hz, " + bitrateBps + " bps)", e);
        }
    }

    public int getEncoderPreSkipSamples() {
        return encoderPreSkipSamples;
    }

    public void encode(byte[] pcm, int offset, int count, PacketListener listener) throws IOException {
        if (closed || count <= 0) {
            return;
        }
        int pos = offset;
        int remaining = count;

        // Complete any partial 20 ms frame left over from the previous read
        if (pendingPcmBytes > 0) {
            int needed = frameBytes - pendingPcmBytes;
            int toCopy = Math.min(needed, remaining);
            System.arraycopy(pcm, pos, pendingPcm, pendingPcmBytes, toCopy);
            pendingPcmBytes += toCopy;
            pos += toCopy;
            remaining -= toCopy;

            if (pendingPcmBytes == frameBytes) {
                queueAndDrain(pendingPcm, 0, frameBytes, listener);
                pendingPcmBytes = 0;
            }
        }

        // Feed whole multiples of 20 ms directly
        int wholeBytes = (remaining / frameBytes) * frameBytes;
        if (wholeBytes > 0) {
            queueAndDrain(pcm, pos, wholeBytes, listener);
            pos += wholeBytes;
            remaining -= wholeBytes;
        }

        // Save any trailing partial frame (< 20 ms) for the next call
        if (remaining > 0) {
            System.arraycopy(pcm, pos, pendingPcm, 0, remaining);
            pendingPcmBytes = remaining;
        }
    }

    private void queueAndDrain(byte[] data, int offset, int length, PacketListener listener) throws IOException {
        int pos = offset;
        int remaining = length;

        while (remaining > 0) {
            int inputIndex = codec.dequeueInputBuffer(10_000);
            if (inputIndex < 0) {
                drainOutput(listener);
                continue;
            }

            ByteBuffer inputBuffer = codec.getInputBuffer(inputIndex);
            if (inputBuffer == null) {
                codec.queueInputBuffer(inputIndex, 0, 0, presentationTimeUs, 0);
                drainOutput(listener);
                continue;
            }

            int maxFrames = Math.max(1, inputBuffer.capacity() / frameBytes);
            int maxBytes = maxFrames * frameBytes;
            int toWrite = Math.min(remaining, maxBytes);
            // Keep writes aligned to 20 ms frames
            toWrite = (toWrite / frameBytes) * frameBytes;
            if (toWrite == 0) {
                toWrite = Math.min(remaining, inputBuffer.capacity());
            }

            inputBuffer.clear();
            inputBuffer.put(data, pos, toWrite);

            long pts = presentationTimeUs;
            long frames = toWrite / frameBytes;
            presentationTimeUs += frames * 20_000L;

            codec.queueInputBuffer(inputIndex, 0, toWrite, pts, 0);

            pos += toWrite;
            remaining -= toWrite;

            drainOutput(listener);
        }
    }

    public void drainAvailable(PacketListener listener) throws IOException {
        if (closed) {
            return;
        }
        drainOutput(listener, 5_000);
    }

    private void drainOutput(PacketListener listener) throws IOException {
        drainOutput(listener, 0);
    }

    private void drainOutput(PacketListener listener, long initialTimeoutUs) throws IOException {
        long timeoutUs = initialTimeoutUs;
        while (true) {
            int outputIndex = codec.dequeueOutputBuffer(bufferInfo, timeoutUs);
            timeoutUs = 0;
            if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                extractPreSkipFromFormat(codec.getOutputFormat());
                continue;
            }
            if (outputIndex < 0) {
                break;
            }

            ByteBuffer outputBuffer = codec.getOutputBuffer(outputIndex);
            try {
                if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    if (outputBuffer != null && bufferInfo.size >= 19) {
                        extractPreSkipFromOpusHead(outputBuffer, bufferInfo.offset, bufferInfo.size);
                    }
                    continue;
                }
                if (outputBuffer != null && bufferInfo.size > 0 && listener != null) {
                    if (bufferInfo.size > outputScratch.length) {
                        outputScratch = new byte[bufferInfo.size];
                    }
                    outputBuffer.position(bufferInfo.offset);
                    outputBuffer.limit(bufferInfo.offset + bufferInfo.size);
                    outputBuffer.get(outputScratch, 0, bufferInfo.size);
                    listener.onEncodedPacket(outputScratch, 0, bufferInfo.size);
                }
            } finally {
                codec.releaseOutputBuffer(outputIndex, false);
            }
        }
    }

    private void extractPreSkipFromFormat(MediaFormat format) {
        if (format == null) {
            return;
        }
        ByteBuffer csd0 = format.getByteBuffer("csd-0");
        if (csd0 != null && csd0.remaining() >= 19) {
            extractPreSkipFromOpusHead(csd0, csd0.position(), csd0.remaining());
            return;
        }
        ByteBuffer csd1 = format.getByteBuffer("csd-1");
        if (csd1 != null && csd1.remaining() >= 8) {
            ByteBuffer dup = csd1.duplicate().order(ByteOrder.LITTLE_ENDIAN);
            long preSkipNs = dup.getLong();
            if (preSkipNs > 0 && preSkipNs < 1_000_000_000L) {
                encoderPreSkipSamples = (int) ((preSkipNs * 48_000L) / 1_000_000_000L);
                Log.d(TAG, "Extracted Opus pre-skip from csd-1: " + encoderPreSkipSamples + " samples");
            }
        }
    }

    private void extractPreSkipFromOpusHead(ByteBuffer buffer, int offset, int size) {
        ByteBuffer dup = buffer.duplicate();
        dup.position(offset);
        dup.limit(offset + size);
        // Check for raw 19-byte "OpusHead" or Android's AOPUSHDR wrapper
        for (int i = offset; i <= offset + size - 19; i++) {
            if (dup.get(i) == 'O' && dup.get(i + 1) == 'p' && dup.get(i + 2) == 'u' && dup.get(i + 3) == 's'
                    && dup.get(i + 4) == 'H' && dup.get(i + 5) == 'e' && dup.get(i + 6) == 'a' && dup.get(i + 7) == 'd') {
                int lo = dup.get(i + 10) & 0xFF;
                int hi = dup.get(i + 11) & 0xFF;
                int preSkip = lo | (hi << 8);
                if (preSkip > 0 && preSkip < 48_000) {
                    encoderPreSkipSamples = preSkip;
                    Log.d(TAG, "Extracted Opus pre-skip from OpusHead: " + encoderPreSkipSamples + " samples");
                }
                return;
            }
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            codec.stop();
        } catch (RuntimeException e) {
            Log.w(TAG, "Error stopping Opus encoder", e);
        }
        try {
            codec.release();
        } catch (RuntimeException e) {
            Log.w(TAG, "Error releasing Opus encoder", e);
        }
    }
}
