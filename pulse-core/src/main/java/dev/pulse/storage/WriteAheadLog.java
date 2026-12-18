package dev.pulse.storage;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.zip.CRC32C;

/**
 * Write-ahead log: an append-only file that every write goes to before it is acknowledged.
 *
 * <p>The rule that makes a database durable is "log first, then change memory". If the
 * process dies, memory is gone but the log is on disk, so replaying it rebuilds the memtable.
 *
 * <p>Record format, one per write batch:
 * <pre>
 *   [int length][int CRC32C of payload][payload: varint count, then count × (key, long ts, double value)]
 * </pre>
 * A crash can stop in the middle of a record (a "torn write"). On replay we stop at the first
 * record whose length runs past the end of the file or whose checksum is wrong. Anything
 * before it was fully written; anything after it was never acknowledged, because we only
 * acknowledge after the record (and the fsync) completed.
 *
 * <p><b>Group commit.</b> fsync is slow (0.1 to 10 ms depending on the disk) and its cost
 * barely depends on how many bytes are waiting. So instead of one fsync per write, a writer
 * appends its record, then calls {@link #sync(long)}. If another writer's fsync already
 * covered its position, it returns immediately. Under load, one fsync acknowledges many
 * writers at once. That is the single biggest throughput lever in the engine.
 */
public final class WriteAheadLog implements Closeable {

    /** ALWAYS: fsync (with group commit) before acknowledging. NONE: leave it to the OS (fast, unsafe on power loss). */
    public enum SyncMode { ALWAYS, NONE }

    private final Path path;
    private final FileChannel channel;
    private final SyncMode mode;
    private final ReentrantLock appendLock = new ReentrantLock();
    private final ReentrantLock syncLock = new ReentrantLock();
    private volatile long written;   // bytes appended so far
    private volatile long synced;    // bytes known to be on stable storage
    private volatile long syncCount;

    private WriteAheadLog(Path path, FileChannel channel, SyncMode mode) throws IOException {
        this.path = path;
        this.channel = channel;
        this.mode = mode;
        this.written = channel.size();
        this.synced = written;
    }

    /** Opens (creating if needed) a log file for appending. */
    public static WriteAheadLog open(Path path, SyncMode mode) throws IOException {
        FileChannel ch = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
        return new WriteAheadLog(path, ch, mode);
    }

    public Path path() {
        return path;
    }

    public long syncCount() {
        return syncCount;
    }

    public long sizeBytes() {
        return written;
    }

    /** Appends one record (not yet durable). Returns the log position to pass to {@link #sync}. */
    public long append(byte[] payload) throws IOException {
        CRC32C crc = new CRC32C();
        crc.update(payload);
        ByteBuffer buf = ByteBuffer.allocate(8 + payload.length);
        buf.putInt(payload.length).putInt((int) crc.getValue()).put(payload).flip();
        appendLock.lock();
        try {
            while (buf.hasRemaining()) channel.write(buf);
            written += 8 + payload.length;
            return written;
        } finally {
            appendLock.unlock();
        }
    }

    /** Blocks until every byte up to {@code position} is on stable storage (group commit). */
    public void sync(long position) throws IOException {
        if (mode == SyncMode.NONE || synced >= position) return;
        syncLock.lock();
        try {
            if (synced >= position) return;      // a concurrent fsync already covered us
            long target = written;               // this fsync covers everything appended so far
            channel.force(false);
            synced = target;
            syncCount++;
        } finally {
            syncLock.unlock();
        }
    }

    public void syncAll() throws IOException {
        if (mode == SyncMode.NONE) {
            channel.force(false);   // still flush on rotation/close so a clean shutdown is durable
            synced = written;
            return;
        }
        sync(written);
    }

    @Override
    public void close() throws IOException {
        syncAll();
        channel.close();
    }

    // ------------------------------------------------------------------ replay

    /** What replay found. {@code tornTail} means the file ended in a partial or corrupt record. */
    public record ReplayResult(int records, long validBytes, boolean tornTail) {}

    /** Calls {@code consumer} with each intact record's payload, in order. */
    public static ReplayResult replay(Path path, Consumer<ByteBuffer> consumer) throws IOException {
        if (!Files.exists(path)) return new ReplayResult(0, 0, false);
        ByteBuffer buf = ByteBuffer.wrap(Files.readAllBytes(path));
        int records = 0;
        while (buf.remaining() > 0) {
            int start = buf.position();
            if (buf.remaining() < 8) return new ReplayResult(records, start, true);
            int len = buf.getInt();
            int expected = buf.getInt();
            if (len < 0 || len > buf.remaining()) return new ReplayResult(records, start, true);
            byte[] payload = new byte[len];
            buf.get(payload);
            CRC32C crc = new CRC32C();
            crc.update(payload);
            if ((int) crc.getValue() != expected) return new ReplayResult(records, start, true);
            consumer.accept(ByteBuffer.wrap(payload));
            records++;
        }
        return new ReplayResult(records, buf.position(), false);
    }

    // ------------------------------------------------------------------ payload encoding

    public static byte[] encode(List<Entry> entries) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(16 + entries.size() * 32);
        VarInts.writeVarLong(out, entries.size());
        for (Entry e : entries) {
            VarInts.writeString(out, e.key());
            VarInts.writeLong(out, e.timestamp());
            VarInts.writeLong(out, Double.doubleToRawLongBits(e.value()));
        }
        return out.toByteArray();
    }

    public static List<Entry> decode(ByteBuffer payload) {
        int n = (int) VarInts.readVarLong(payload);
        List<Entry> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            String key = VarInts.readString(payload);
            long ts = payload.getLong();
            double v = Double.longBitsToDouble(payload.getLong());
            out.add(new Entry(key, ts, v));
        }
        return out;
    }
}
