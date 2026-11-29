package eu.mrogalski.saidit;

import android.os.SystemClock;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;

/**
 * Unified circular RAM buffer supporting both raw PCM byte streams (WAV)
 * and variable-length Opus packets (inline 1-2 byte varint length prefix)
 * using recycled 256 KB Chunks.
 */
public class AudioMemory {

    static final int CHUNK_SIZE = 256 * 1024; // 256 KB per chunk

    static final class Chunk {
        final byte[] data = new byte[CHUNK_SIZE];
        int used = 0;
        int packetCount = 0; // Used for Opus packets (20 ms each); ignored (0) for WAV

        void reset() {
            used = 0;
            packetCount = 0;
        }
    }

    private final LinkedList<Chunk> filled = new LinkedList<>();
    private final LinkedList<Chunk> free = new LinkedList<>();

    private long fillingStartUptimeMillis;
    private boolean filling = false;
    private Chunk current = null;

    public synchronized void allocate(long sizeToEnsure) {
        long currentSize = getAllocatedMemorySize();
        while (currentSize < sizeToEnsure) {
            currentSize += CHUNK_SIZE;
            free.addLast(new Chunk());
        }
        while (!free.isEmpty() && (currentSize - CHUNK_SIZE >= sizeToEnsure)) {
            currentSize -= CHUNK_SIZE;
            free.removeLast();
        }
        while (!filled.isEmpty() && (currentSize - CHUNK_SIZE >= sizeToEnsure)) {
            currentSize -= CHUNK_SIZE;
            filled.removeFirst();
        }
        if ((current != null) && (currentSize - CHUNK_SIZE >= sizeToEnsure)) {
            current = null;
        }
        System.gc();
    }

    public synchronized void clear() {
        while (!filled.isEmpty()) {
            Chunk chunk = filled.removeFirst();
            chunk.reset();
            free.addLast(chunk);
        }
        if (current != null) {
            current.reset();
            free.addLast(current);
            current = null;
        }
        filling = false;
    }

    public synchronized long getAllocatedMemorySize() {
        return (long) (free.size() + filled.size() + (current == null ? 0 : 1)) * CHUNK_SIZE;
    }

    public interface Consumer {
        int consume(byte[] array, int offset, int count) throws IOException;
    }

    public interface PacketSink {
        void onStart(int prerollPackets, int audioPackets) throws IOException;
        void onPacket(byte[] data, int offset, int length) throws IOException;
    }

    // --- Raw PCM (WAV) operations ---

    private int skipAndFeed(int bytesToSkip, byte[] arr, int offset, int length, Consumer consumer) throws IOException {
        if (bytesToSkip >= length) {
            return length;
        } else if (bytesToSkip > 0) {
            consumer.consume(arr, offset + bytesToSkip, length - bytesToSkip);
            return bytesToSkip;
        }
        consumer.consume(arr, offset, length);
        return 0;
    }

    public void read(int skipBytes, Consumer reader) throws IOException {
        synchronized (this) {
            for (Chunk chunk : filled) {
                if (chunk.used > 0) {
                    skipBytes -= skipAndFeed(skipBytes, chunk.data, 0, chunk.used, reader);
                }
            }
            if (current != null && current.used > 0) {
                skipAndFeed(skipBytes, current.data, 0, current.used, reader);
            }
        }
    }

    public synchronized int countFilled() {
        int sum = 0;
        for (Chunk chunk : filled) {
            sum += chunk.used;
        }
        if (current != null) {
            sum += current.used;
        }
        return sum;
    }

    public void fill(Consumer filler) throws IOException {
        Chunk target;
        int startOffset;
        synchronized (this) {
            if (current == null) {
                current = acquireChunkLocked();
                if (current == null) {
                    return;
                }
            }
            target = current;
            startOffset = current.used;
            filling = true;
            fillingStartUptimeMillis = SystemClock.uptimeMillis();
        }

        final int read = filler.consume(target.data, startOffset, CHUNK_SIZE - startOffset);

        synchronized (this) {
            if (current == target) {
                target.used = startOffset + read;
                if (target.used >= CHUNK_SIZE) {
                    filled.addLast(target);
                    current = null;
                }
            }
            filling = false;
        }
    }

    // --- Compressed packet (Opus) operations ---

    public synchronized void appendPacket(byte[] packet, int offset, int length) {
        if (length <= 0 || length > 16383) {
            return;
        }
        int headerLen = (length < 128) ? 1 : 2;
        int needed = headerLen + length;
        if (needed > CHUNK_SIZE) {
            return;
        }

        if (current != null && current.used + needed > CHUNK_SIZE) {
            filled.addLast(current);
            current = null;
        }
        if (current == null) {
            current = acquireChunkLocked();
            if (current == null) {
                return;
            }
        }

        if (headerLen == 1) {
            current.data[current.used++] = (byte) length;
        } else {
            current.data[current.used++] = (byte) ((length & 0x7F) | 0x80);
            current.data[current.used++] = (byte) (length >>> 7);
        }
        System.arraycopy(packet, offset, current.data, current.used, length);
        current.used += length;
        current.packetCount++;
    }

    public synchronized int countFilledPackets() {
        int sum = 0;
        for (Chunk chunk : filled) {
            sum += chunk.packetCount;
        }
        if (current != null) {
            sum += current.packetCount;
        }
        return sum;
    }

    public void readLastPackets(int requestedAudioPackets, int maxPrerollPackets, PacketSink sink) throws IOException {
        synchronized (this) {
            int totalPackets = countFilledPackets();
            int audioPackets = Math.min(Math.max(0, requestedAudioPackets), totalPackets);
            int availableBeforeCut = totalPackets - audioPackets;
            int prerollPackets = Math.min(Math.max(0, maxPrerollPackets), availableBeforeCut);
            int totalToRead = audioPackets + prerollPackets;

            sink.onStart(prerollPackets, audioPackets);
            if (totalToRead == 0) {
                return;
            }

            // Collect ordered chunks containing packets
            List<Chunk> ordered = new ArrayList<>(filled.size() + 1);
            for (Chunk chunk : filled) {
                if (chunk.packetCount > 0) {
                    ordered.add(chunk);
                }
            }
            if (current != null && current.packetCount > 0) {
                ordered.add(current);
            }

            // Walk backwards from the newest chunk to find the starting chunk and in-chunk skip count
            int remaining = totalToRead;
            int startChunkIndex = ordered.size() - 1;
            int skipInStartChunk = 0;
            for (int i = ordered.size() - 1; i >= 0; i--) {
                Chunk c = ordered.get(i);
                if (c.packetCount >= remaining) {
                    startChunkIndex = i;
                    skipInStartChunk = c.packetCount - remaining;
                    break;
                }
                remaining -= c.packetCount;
                startChunkIndex = i;
                skipInStartChunk = 0;
            }

            // Stream packets forward from the starting chunk through the newest chunk
            for (int i = startChunkIndex; i < ordered.size(); i++) {
                Chunk c = ordered.get(i);
                int pos = 0;
                int skip = (i == startChunkIndex) ? skipInStartChunk : 0;
                int pktIdx = 0;
                while (pos < c.used && pktIdx < c.packetCount) {
                    int b0 = c.data[pos++] & 0xFF;
                    int len;
                    if ((b0 & 0x80) == 0) {
                        len = b0;
                    } else {
                        if (pos >= c.used) {
                            break;
                        }
                        int b1 = c.data[pos++] & 0xFF;
                        len = (b0 & 0x7F) | (b1 << 7);
                    }
                    if (pos + len > c.used) {
                        break;
                    }
                    if (pktIdx >= skip) {
                        sink.onPacket(c.data, pos, len);
                    }
                    pos += len;
                    pktIdx++;
                }
            }
        }
    }

    private Chunk acquireChunkLocked() {
        if (!free.isEmpty()) {
            Chunk c = free.removeFirst();
            c.reset();
            return c;
        }
        if (!filled.isEmpty()) {
            Chunk c = filled.removeFirst();
            c.reset();
            return c;
        }
        return null;
    }

    public static class Stats {
        public long filledBytes;
        public long totalBytes;
        public int filledPackets;
        public int estimationBytes;
    }

    public synchronized Stats getStats(int pcmFillRate) {
        final Stats stats = new Stats();
        stats.filledBytes = countFilled();
        stats.totalBytes = getAllocatedMemorySize();
        stats.filledPackets = countFilledPackets();
        stats.estimationBytes = (int) (filling ? (SystemClock.uptimeMillis() - fillingStartUptimeMillis) * pcmFillRate / 1000 : 0);
        return stats;
    }
}
