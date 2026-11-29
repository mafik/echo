package eu.mrogalski.saidit;

import android.os.ParcelFileDescriptor;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Random;

/**
 * Pure-Java RFC 3533 / RFC 7845 Ogg Opus streaming writer.
 * Writes OpusHead (with exact pre-skip for pre-roll) and OpusTags headers followed by
 * sequential Ogg pages containing 20 ms Opus packets, requiring no seeking on close.
 */
public final class OggOpusWriter implements Closeable {

    public static final int SAMPLES_PER_20MS_FRAME_48K = 960;
    private static final int MAX_PACKETS_PER_PAGE = 50; // ~1 second per Ogg page
    private static final int MAX_SEGMENTS_PER_PAGE = 255;

    private static final int HEADER_FLAG_BOS = 0x02;
    private static final int HEADER_FLAG_EOS = 0x04;

    private static final int[] CRC_TABLE = buildCrcTable();

    private final ParcelFileDescriptor pfd;
    private final OutputStream out;
    private final int serialNumber;
    private final int prerollPackets;

    private int pageSequenceNumber = 0;
    private long granulePosition = 0L;
    private int totalPacketsWritten = 0;
    private boolean closed = false;

    // Buffered packets for the currently accumulating Ogg audio page
    private final ByteArrayOutputStream pagePayload = new ByteArrayOutputStream(8192);
    private final byte[] segmentTable = new byte[MAX_SEGMENTS_PER_PAGE];
    private int segmentCount = 0;
    private int bufferedPacketCount = 0;

    public OggOpusWriter(ParcelFileDescriptor pfd, int inputSampleRate, int preSkipSamples, int prerollPackets) throws IOException {
        if (pfd == null) {
            throw new IllegalArgumentException("ParcelFileDescriptor cannot be null");
        }
        this.pfd = pfd;
        this.out = new BufferedOutputStream(new FileOutputStream(pfd.getFileDescriptor()), 16384);
        this.serialNumber = new Random().nextInt();
        this.prerollPackets = Math.max(0, prerollPackets);

        writeSinglePacketPage(buildOpusHead(inputSampleRate, preSkipSamples), HEADER_FLAG_BOS, 0L);
        writeSinglePacketPage(buildOpusTags("Echo"), 0, 0L);
    }

    public void writePacket(byte[] data, int offset, int length) throws IOException {
        if (closed) {
            throw new IOException("OggOpusWriter is already closed");
        }
        if (length <= 0) {
            return;
        }
        int neededSegments = (length / 255) + 1;
        if (bufferedPacketCount > 0 && (bufferedPacketCount >= MAX_PACKETS_PER_PAGE || segmentCount + neededSegments > MAX_SEGMENTS_PER_PAGE)) {
            flushAudioPage(0);
        }

        int remaining = length;
        while (remaining >= 255) {
            segmentTable[segmentCount++] = (byte) 0xFF;
            remaining -= 255;
        }
        segmentTable[segmentCount++] = (byte) remaining;

        pagePayload.write(data, offset, length);
        bufferedPacketCount++;
        totalPacketsWritten++;
        granulePosition += SAMPLES_PER_20MS_FRAME_48K;
    }

    public int getTotalPacketsWritten() {
        return totalPacketsWritten;
    }

    public float getAudioSecondsWritten() {
        int audioPackets = Math.max(0, totalPacketsWritten - prerollPackets);
        return audioPackets * 0.02f;
    }

    private void flushAudioPage(int headerFlags) throws IOException {
        byte[] payload = pagePayload.toByteArray();
        writePage(headerFlags, granulePosition, segmentTable, segmentCount, payload, payload.length);
        pagePayload.reset();
        segmentCount = 0;
        bufferedPacketCount = 0;
    }

    @Override
    public void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        IOException firstError = null;
        try {
            // Emit final audio page with EOS flag (even if 0 packets were buffered, emits clean EOS page)
            flushAudioPage(HEADER_FLAG_EOS);
            out.flush();
        } catch (IOException e) {
            firstError = e;
        } finally {
            try {
                out.close();
            } catch (IOException e) {
                if (firstError == null) {
                    firstError = e;
                }
            }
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
    }

    private void writeSinglePacketPage(byte[] packet, int headerFlags, long granulePos) throws IOException {
        int neededSegments = (packet.length / 255) + 1;
        byte[] lacing = new byte[neededSegments];
        int idx = 0;
        int remaining = packet.length;
        while (remaining >= 255) {
            lacing[idx++] = (byte) 0xFF;
            remaining -= 255;
        }
        lacing[idx] = (byte) remaining;
        writePage(headerFlags, granulePos, lacing, neededSegments, packet, packet.length);
    }

    private void writePage(int headerFlags, long granulePos, byte[] lacing, int lacingCount, byte[] payload, int payloadLen) throws IOException {
        int headerSize = 27 + lacingCount;
        byte[] header = new byte[headerSize];

        // Capture pattern "OggS"
        header[0] = 'O';
        header[1] = 'g';
        header[2] = 'g';
        header[3] = 'S';
        header[4] = 0; // stream structure version
        header[5] = (byte) headerFlags;
        writeLe64(header, 6, granulePos);
        writeLe32(header, 14, serialNumber);
        writeLe32(header, 18, pageSequenceNumber++);
        // CRC placeholder at bytes 22..25 (zeros during CRC calculation)
        header[26] = (byte) lacingCount;
        System.arraycopy(lacing, 0, header, 27, lacingCount);

        int crc = 0;
        crc = updateCrc(crc, header, 0, headerSize);
        crc = updateCrc(crc, payload, 0, payloadLen);
        writeLe32(header, 22, crc);

        out.write(header, 0, headerSize);
        if (payloadLen > 0) {
            out.write(payload, 0, payloadLen);
        }
    }

    private static byte[] buildOpusHead(int inputSampleRate, int preSkipSamples) {
        byte[] head = new byte[19];
        byte[] magic = "OpusHead".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, head, 0, 8);
        head[8] = 1; // version
        head[9] = 1; // channel count (mono)
        int clampedPreSkip = Math.max(0, Math.min(0xFFFF, preSkipSamples));
        head[10] = (byte) (clampedPreSkip & 0xFF);
        head[11] = (byte) ((clampedPreSkip >>> 8) & 0xFF);
        writeLe32(head, 12, inputSampleRate);
        head[16] = 0; // output gain LE
        head[17] = 0;
        head[18] = 0; // channel mapping family 0 (mono/stereo)
        return head;
    }

    private static byte[] buildOpusTags(String vendor) {
        byte[] vendorBytes = vendor.getBytes(StandardCharsets.UTF_8);
        byte[] tags = new byte[8 + 4 + vendorBytes.length + 4];
        byte[] magic = "OpusTags".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, tags, 0, 8);
        writeLe32(tags, 8, vendorBytes.length);
        System.arraycopy(vendorBytes, 0, tags, 12, vendorBytes.length);
        writeLe32(tags, 12 + vendorBytes.length, 0); // user comment list length = 0
        return tags;
    }

    private static void writeLe32(byte[] buf, int offset, int value) {
        buf[offset] = (byte) (value & 0xFF);
        buf[offset + 1] = (byte) ((value >>> 8) & 0xFF);
        buf[offset + 2] = (byte) ((value >>> 16) & 0xFF);
        buf[offset + 3] = (byte) ((value >>> 24) & 0xFF);
    }

    private static void writeLe64(byte[] buf, int offset, long value) {
        buf[offset] = (byte) (value & 0xFF);
        buf[offset + 1] = (byte) ((value >>> 8) & 0xFF);
        buf[offset + 2] = (byte) ((value >>> 16) & 0xFF);
        buf[offset + 3] = (byte) ((value >>> 24) & 0xFF);
        buf[offset + 4] = (byte) ((value >>> 32) & 0xFF);
        buf[offset + 5] = (byte) ((value >>> 40) & 0xFF);
        buf[offset + 6] = (byte) ((value >>> 48) & 0xFF);
        buf[offset + 7] = (byte) ((value >>> 56) & 0xFF);
    }

    private static int[] buildCrcTable() {
        int[] table = new int[256];
        for (int i = 0; i < 256; i++) {
            int r = i << 24;
            for (int j = 0; j < 8; j++) {
                if ((r & 0x80000000) != 0) {
                    r = (r << 1) ^ 0x04C11DB7;
                } else {
                    r <<= 1;
                }
            }
            table[i] = r;
        }
        return table;
    }

    private static int updateCrc(int crc, byte[] data, int offset, int length) {
        for (int i = 0; i < length; i++) {
            crc = (crc << 8) ^ CRC_TABLE[((crc >>> 24) ^ (data[offset + i] & 0xFF)) & 0xFF];
        }
        return crc;
    }
}
