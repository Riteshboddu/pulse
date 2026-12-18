package dev.pulse.storage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.zip.CRC32C;

/**
 * Writes a sorted stream of entries into an immutable SSTable ("sorted string table") file.
 *
 * <p>File layout:
 * <pre>
 *   [block 0][crc][block 1][crc] ... [block N][crc]      data: each block = up to blockSize points of ONE key
 *   [sparse index]                                       one entry per block: key, minTs, maxTs, offset, length, count
 *   [bloom filter]                                       over the distinct keys in this file
 *   [footer: indexOffset, indexLen, bloomOffset, bloomLen, pointCount, MAGIC]   fixed 40 bytes at the end
 * </pre>
 *
 * <p>Why "sparse"? A dense index would have one entry per point. Ours has one per block
 * (~1000 points), so the index for a 100 MB file is a few KB and always fits in memory. To find
 * a time range we binary-search the index, then read only the blocks that overlap the range.
 *
 * <p>The file is written to a temporary name, fsynced, then atomically renamed. A crash
 * during writing leaves only a ".tmp" file, which startup deletes. Readers never see a
 * half-written SSTable.
 */
public final class SSTableWriter {
    static final long MAGIC = 0x50554c5345535354L;  // "PULSESST"
    static final int FOOTER_BYTES = 40;

    private SSTableWriter() {}

    /** Summary of a written file. */
    public record Result(Path path, long points, int blocks, long bytes) {}

    public static Result write(Path path, Iterator<Entry> sorted, int blockSize) throws IOException {
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        List<IndexEntry> index = new ArrayList<>();
        List<String> distinctKeys = new ArrayList<>();
        long points = 0;
        try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            long[] ts = new long[blockSize];
            double[] vals = new double[blockSize];
            int n = 0;
            String blockKey = null;
            long offset = 0;
            while (sorted.hasNext()) {
                Entry e = sorted.next();
                if (blockKey != null && (n == blockSize || !e.key().equals(blockKey))) {
                    offset = writeBlock(ch, offset, blockKey, ts, vals, n, index);
                    n = 0;
                }
                if (blockKey == null || !e.key().equals(blockKey)) {
                    distinctKeys.add(e.key());   // input is sorted, so a new key is never seen again later
                    blockKey = e.key();
                }
                ts[n] = e.timestamp();
                vals[n] = e.value();
                n++;
                points++;
            }
            if (n > 0) offset = writeBlock(ch, offset, blockKey, ts, vals, n, index);

            // Sparse index
            ByteArrayOutputStream idx = new ByteArrayOutputStream();
            VarInts.writeVarLong(idx, index.size());
            for (IndexEntry ie : index) {
                VarInts.writeString(idx, ie.key());
                VarInts.writeLong(idx, ie.minTs());
                VarInts.writeLong(idx, ie.maxTs());
                VarInts.writeVarLong(idx, ie.offset());
                VarInts.writeVarLong(idx, ie.length());
                VarInts.writeVarLong(idx, ie.count());
            }
            byte[] indexBytes = idx.toByteArray();
            long indexOffset = offset;
            writeFully(ch, ByteBuffer.wrap(indexBytes));

            // Bloom filter over distinct keys, 1% false positives
            BloomFilter bloom = BloomFilter.create(distinctKeys.size(), 0.01);
            for (String k : distinctKeys) bloom.add(k);
            byte[] bloomBytes = bloom.toBytes();
            long bloomOffset = indexOffset + indexBytes.length;
            writeFully(ch, ByteBuffer.wrap(bloomBytes));

            ByteBuffer footer = ByteBuffer.allocate(FOOTER_BYTES);
            footer.putLong(indexOffset).putInt(indexBytes.length)
                  .putLong(bloomOffset).putInt(bloomBytes.length)
                  .putLong(points).putLong(MAGIC).flip();
            writeFully(ch, footer);
            ch.force(true);
        }
        Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE);
        fsyncDirectory(path.getParent());
        return new Result(path, points, index.size(), Files.size(path));
    }

    private static long writeBlock(FileChannel ch, long offset, String key, long[] ts, double[] vals, int n,
                                   List<IndexEntry> index) throws IOException {
        byte[] block = BlockCodec.encode(ts, vals, n);
        CRC32C crc = new CRC32C();
        crc.update(block);
        ByteBuffer buf = ByteBuffer.allocate(block.length + 4);
        buf.put(block).putInt((int) crc.getValue()).flip();
        writeFully(ch, buf);
        index.add(new IndexEntry(key, ts[0], ts[n - 1], offset, block.length, n));
        return offset + block.length + 4;
    }

    private static void writeFully(FileChannel ch, ByteBuffer buf) throws IOException {
        while (buf.hasRemaining()) ch.write(buf);
    }

    /**
     * A rename is only durable once the directory entry is flushed too. On Linux, opening the
     * directory and calling force() does that. (Silently skipped where unsupported.)
     */
    static void fsyncDirectory(Path dir) {
        try (FileChannel d = FileChannel.open(dir, StandardOpenOption.READ)) {
            d.force(true);
        } catch (IOException | UnsupportedOperationException ignored) {
            // Windows cannot open directories; acceptable for development.
        }
    }

    /** One sparse-index entry: where a block is and which time range it covers. */
    public record IndexEntry(String key, long minTs, long maxTs, long offset, int length, int count) {}
}
