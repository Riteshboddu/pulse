package dev.pulse.storage;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.zip.CRC32C;

/**
 * Reads an SSTable. Opening it loads the sparse index and Bloom filter into memory (a few KB);
 * data blocks are read on demand with positional reads, so many threads can read one file at
 * once without locking.
 *
 * <p>Cost of a range query for one key:
 * <ol>
 *   <li>Bloom filter check: O(k) hashes, no disk I/O. "No" means skip the file.</li>
 *   <li>Binary search of the sparse index: O(log B) for B blocks, no disk I/O.</li>
 *   <li>Read and decode only the blocks that overlap [from, to): O(points in range / blockSize) reads.</li>
 * </ol>
 * Without the index we would have to read every block in the file. The storage benchmark
 * measures both ways ({@code --no-index}, {@code --no-bloom}).
 */
public final class SSTableReader implements Closeable {
    private final Path path;
    private final FileChannel ch;
    private final long fileBytes;
    private final long points;
    private final BloomFilter bloom;
    private final String[] keys;
    private final long[] minTs, maxTs, offsets;
    private final int[] lengths, counts;
    private final long seq;

    private SSTableReader(Path path, FileChannel ch, long fileBytes, long points, BloomFilter bloom,
                          List<SSTableWriter.IndexEntry> index, long seq) {
        this.path = path;
        this.ch = ch;
        this.fileBytes = fileBytes;
        this.points = points;
        this.bloom = bloom;
        this.seq = seq;
        int n = index.size();
        keys = new String[n]; minTs = new long[n]; maxTs = new long[n]; offsets = new long[n];
        lengths = new int[n]; counts = new int[n];
        for (int i = 0; i < n; i++) {
            SSTableWriter.IndexEntry e = index.get(i);
            keys[i] = e.key(); minTs[i] = e.minTs(); maxTs[i] = e.maxTs();
            offsets[i] = e.offset(); lengths[i] = e.length(); counts[i] = e.count();
        }
    }

    public static SSTableReader open(Path path, long seq) throws IOException {
        FileChannel ch = FileChannel.open(path, StandardOpenOption.READ);
        try {
            long size = ch.size();
            if (size < SSTableWriter.FOOTER_BYTES) throw new IOException("too small to be an SSTable: " + path);
            ByteBuffer footer = readAt(ch, size - SSTableWriter.FOOTER_BYTES, SSTableWriter.FOOTER_BYTES);
            long indexOffset = footer.getLong();
            int indexLen = footer.getInt();
            long bloomOffset = footer.getLong();
            int bloomLen = footer.getInt();
            long points = footer.getLong();
            if (footer.getLong() != SSTableWriter.MAGIC) throw new IOException("bad magic number in " + path);

            ByteBuffer idx = readAt(ch, indexOffset, indexLen);
            int n = (int) VarInts.readVarLong(idx);
            List<SSTableWriter.IndexEntry> index = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                index.add(new SSTableWriter.IndexEntry(VarInts.readString(idx), idx.getLong(), idx.getLong(),
                        VarInts.readVarLong(idx), (int) VarInts.readVarLong(idx), (int) VarInts.readVarLong(idx)));
            }
            BloomFilter bloom = BloomFilter.fromBytes(readAt(ch, bloomOffset, bloomLen));
            return new SSTableReader(path, ch, size, points, bloom, index, seq);
        } catch (IOException | RuntimeException e) {
            ch.close();
            throw e;
        }
    }

    public Path path() { return path; }
    public long seq() { return seq; }
    public long fileBytes() { return fileBytes; }
    public long points() { return points; }
    public int blocks() { return keys.length; }

    public Set<String> keys() {
        Set<String> out = new LinkedHashSet<>();
        for (String k : keys) out.add(k);
        return out;
    }

    public boolean mightContain(String key) {
        return bloom.mightContain(key);
    }

    /**
     * Appends points of {@code key} with from <= ts < to. Returns how many blocks were read
     * from disk (for metrics and the benchmark).
     */
    public int scan(String key, long from, long to, boolean useIndex, List<Sample> out) throws IOException {
        int blocksRead = 0;
        long[] ts = new long[maxCount()];
        double[] vals = new double[ts.length];
        int start = useIndex ? firstBlock(key, from) : 0;
        for (int i = start; i < keys.length; i++) {
            if (useIndex) {
                int c = keys[i].compareTo(key);
                if (c != 0 || minTs[i] >= to) break;     // blocks are sorted: nothing further can match
            }
            ByteBuffer block = readBlock(i);
            blocksRead++;
            if (!keys[i].equals(key)) continue;           // only happens without the index (full scan)
            int n = BlockCodec.decode(block, ts, vals);
            for (int j = 0; j < n; j++) {
                if (ts[j] >= from && ts[j] < to) out.add(new Sample(ts[j], vals[j]));
            }
        }
        return blocksRead;
    }

    /** Binary search: first block with key == k and maxTs >= from (or the insertion point). */
    private int firstBlock(String key, long from) {
        int lo = 0, hi = keys.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            int c = keys[mid].compareTo(key);
            if (c < 0 || (c == 0 && maxTs[mid] < from)) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    private int maxCount() {
        int m = 1;
        for (int c : counts) m = Math.max(m, c);
        return m;
    }

    private ByteBuffer readBlock(int i) throws IOException {
        ByteBuffer buf = readAt(ch, offsets[i], lengths[i] + 4);
        CRC32C crc = new CRC32C();
        crc.update(buf.array(), 0, lengths[i]);
        if ((int) crc.getValue() != buf.getInt(lengths[i])) {
            throw new IOException("checksum mismatch in block " + i + " of " + path + " (disk corruption?)");
        }
        return ByteBuffer.wrap(buf.array(), 0, lengths[i]);
    }

    private static ByteBuffer readAt(FileChannel ch, long pos, int len) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(len);
        while (buf.hasRemaining()) {
            int r = ch.read(buf, pos + buf.position());
            if (r < 0) throw new IOException("unexpected end of file");
        }
        return buf.flip();
    }

    /** Every entry in sorted order, block by block. Used by compaction. */
    public Iterator<Entry> iterator() {
        return new Iterator<>() {
            int block = 0, pos = 0, n = 0;
            final long[] ts = new long[maxCount()];
            final double[] vals = new double[ts.length];

            @Override public boolean hasNext() {
                while (pos >= n) {
                    if (block >= keys.length) return false;
                    try {
                        n = BlockCodec.decode(readBlock(block), ts, vals);
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                    pos = 0;
                    block++;
                }
                return true;
            }

            @Override public Entry next() {
                if (!hasNext()) throw new NoSuchElementException();
                Entry e = new Entry(keys[block - 1], ts[pos], vals[pos]);
                pos++;
                return e;
            }
        };
    }

    @Override
    public void close() throws IOException {
        ch.close();
    }
}
