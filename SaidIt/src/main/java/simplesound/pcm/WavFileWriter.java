package simplesound.pcm;

import android.os.ParcelFileDescriptor;

import org.jcaki.Bytes;

import java.io.Closeable;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/**
 * Writes a wav file. Careful that it writes the total amount of the bytes information once the close method
 * is called. It has a counter in it to calculate the samle size.
 */
public class WavFileWriter implements Closeable {

    private final WavAudioFormat pcmAudioFormat;
    private final PcmMonoOutputStream pos;
    private int totalSampleBytesWritten = 0;
    private final File file;
    private final ParcelFileDescriptor pfd;
    private final FileOutputStream fileOutputStream;
    private boolean closed = false;

    public WavFileWriter(WavAudioFormat wavAudioFormat, File file) throws IOException {
        validateFormat(wavAudioFormat);
        this.pcmAudioFormat = wavAudioFormat;
        this.file = file;
        this.pfd = null;
        this.fileOutputStream = null;
        this.pos = new PcmMonoOutputStream(wavAudioFormat, file);
        pos.write(new RiffHeaderData(wavAudioFormat, 0).asByteArray());
    }

    public WavFileWriter(WavAudioFormat wavAudioFormat, ParcelFileDescriptor pfd) throws IOException {
        validateFormat(wavAudioFormat);
        if (pfd == null) {
            throw new IllegalArgumentException("ParcelFileDescriptor cannot be null.");
        }
        this.pcmAudioFormat = wavAudioFormat;
        this.file = null;
        this.pfd = pfd;
        this.fileOutputStream = new FileOutputStream(pfd.getFileDescriptor());
        this.pos = new PcmMonoOutputStream(wavAudioFormat, new DataOutputStream(this.fileOutputStream));
        pos.write(new RiffHeaderData(wavAudioFormat, 0).asByteArray());
    }

    private static void validateFormat(WavAudioFormat wavAudioFormat) {
        if (wavAudioFormat.isBigEndian())
            throw new IllegalArgumentException("Wav file cannot contain bigEndian sample data.");
        if (wavAudioFormat.getSampleSizeInBits() > 8 && !wavAudioFormat.isSigned())
            throw new IllegalArgumentException("Wav file cannot contain unsigned data for this sampleSize:"
                    + wavAudioFormat.getSampleSizeInBits());
    }

    public WavFileWriter write(byte[] bytes) throws IOException {
        checkLimit(totalSampleBytesWritten, bytes.length);
        pos.write(bytes);
        totalSampleBytesWritten += bytes.length;
        return this;
    }

    public WavFileWriter write(byte[] bytes, int offset, int count) throws IOException {
        checkLimit(totalSampleBytesWritten, count);
        pos.write(bytes, offset, count);
        totalSampleBytesWritten += count;
        return this;
    }

    private void checkLimit(int total, int toAdd) {
        final long result = (long) total + toAdd;
        if (result >= Integer.MAX_VALUE) {
            throw new IllegalStateException("Size of bytes is too big:" + result);
        }
    }

    public WavFileWriter write(int[] samples) throws IOException {
        final int bytePerSample = pcmAudioFormat.getBytePerSample();
        checkLimit(totalSampleBytesWritten, samples.length * bytePerSample);
        pos.write(samples);
        totalSampleBytesWritten += samples.length * bytePerSample;
        return this;
    }

    public WavFileWriter write(short[] samples) throws IOException {
        checkLimit(totalSampleBytesWritten, samples.length * 2);
        pos.write(samples);
        totalSampleBytesWritten += samples.length * 2;
        return this;
    }

    WavFileWriter writeNormalized(double[] samples) throws IOException {
        return this;
    }

    private static void writeFully(FileChannel channel, long position, byte[] data) throws IOException {
        channel.position(position);
        ByteBuffer buffer = ByteBuffer.wrap(data);
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
    }

    public void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        if (pfd != null) {
            IOException firstError = null;
            try {
                pos.flush();
                FileChannel channel = fileOutputStream.getChannel();
                writeFully(channel, RiffHeaderData.RIFF_CHUNK_SIZE_INDEX, Bytes.toByteArray(totalSampleBytesWritten + 36, false));
                writeFully(channel, RiffHeaderData.RIFF_SUBCHUNK2_SIZE_INDEX, Bytes.toByteArray(totalSampleBytesWritten, false));
            } catch (IOException e) {
                firstError = e;
            } finally {
                pos.close();
                try {
                    pfd.close();
                } catch (IOException e) {
                    if (firstError == null) {
                        firstError = e;
                    }
                }
            }
            if (firstError != null) {
                throw firstError;
            }
        } else {
            pos.close();
            PcmAudioHelper.modifyRiffSizeData(file, totalSampleBytesWritten);
        }
    }

    public PcmAudioFormat getWavFormat() {
        return pcmAudioFormat;
    }


    public int getTotalSampleBytesWritten() {
        return totalSampleBytesWritten;
    }
}
