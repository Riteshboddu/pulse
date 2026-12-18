package dev.pulse.server.cluster;

import dev.pulse.storage.Entry;
import dev.pulse.storage.WriteAheadLog;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * Hinted handoff (from Amazon's Dynamo paper, 2007): when a replica is down, another node
 * accepts its writes "on its behalf" and keeps them in a hint log. When the replica comes
 * back, the hints are replayed to it and deleted.
 *
 * <p>This is what lets writes keep succeeding with 2 copies while one of 3 nodes is dead. The
 * hint log is a {@link WriteAheadLog}, so hints are fsynced before the write is acknowledged
 * and survive a crash of the node holding them.
 *
 * <p>Hints are NOT queryable on the node holding them: reads go to the live replica, which has
 * every write. Known limitation: if the node holding the hints also dies for good before
 * replaying them, the recovered replica stays behind until an anti-entropy repair (not built;
 * see the design doc).
 */
public final class HintStore implements AutoCloseable {

    /** Sends a chunk of hinted entries to their real owner. */
    public interface Sender {
        void send(List<Entry> chunk) throws IOException;
    }

    private static final int CHUNK = 5_000;

    private final Path dir;
    private final Map<String, WriteAheadLog> logs = new ConcurrentHashMap<>();
    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();
    private final AtomicLong stored = new AtomicLong();
    private final AtomicLong replayed = new AtomicLong();

    public HintStore(Path dir) throws IOException {
        this.dir = dir;
        Files.createDirectories(dir);
    }

    public void store(String target, List<Entry> entries) throws IOException {
        ReentrantLock lock = locks.computeIfAbsent(target, t -> new ReentrantLock());
        WriteAheadLog wal;
        long pos;
        lock.lock();
        try {
            wal = logs.get(target);
            if (wal == null) {
                wal = WriteAheadLog.open(dir.resolve(target + ".hints"), WriteAheadLog.SyncMode.ALWAYS);
                logs.put(target, wal);
            }
            pos = wal.append(WriteAheadLog.encode(entries));
        } finally {
            lock.unlock();
        }
        wal.sync(pos);
        stored.addAndGet(entries.size());
    }

    /**
     * Replays every hint for {@code target}. The live log is first renamed to a ".replay" file
     * (so new hints can keep arriving in a fresh log), then sent in chunks, then deleted.
     * If sending fails, the file stays and the next attempt resends it; that is safe because
     * writes are idempotent upserts.
     */
    public void replayTo(String target, Sender sender) throws IOException {
        ReentrantLock lock = locks.computeIfAbsent(target, t -> new ReentrantLock());
        lock.lock();
        try {
            WriteAheadLog wal = logs.remove(target);
            if (wal != null) {
                wal.close();
                if (Files.size(wal.path()) > 0) {
                    Files.move(wal.path(), dir.resolve(target + "." + System.nanoTime() + ".replay"));
                } else {
                    Files.deleteIfExists(wal.path());
                }
            } else {
                Path live = dir.resolve(target + ".hints");      // left over from before a restart
                if (Files.exists(live) && Files.size(live) > 0) {
                    Files.move(live, dir.resolve(target + "." + System.nanoTime() + ".replay"));
                }
            }
            for (Path file : replayFiles(target)) {
                List<Entry> all = new ArrayList<>();
                WriteAheadLog.replay(file, payload -> all.addAll(WriteAheadLog.decode(payload)));
                for (int i = 0; i < all.size(); i += CHUNK) {
                    sender.send(all.subList(i, Math.min(all.size(), i + CHUNK)));
                }
                Files.delete(file);
                replayed.addAndGet(all.size());
            }
        } finally {
            lock.unlock();
        }
    }

    private List<Path> replayFiles(String target) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> {
                String n = p.getFileName().toString();
                return n.startsWith(target + ".") && n.endsWith(".replay");
            }).sorted().toList();
        }
    }

    /** Bytes of hints waiting for {@code target} (0 = nothing to replay). */
    public long pendingBytes(String target) {
        long total = 0;
        WriteAheadLog wal = logs.get(target);
        if (wal != null) total += wal.sizeBytes();
        try {
            Path live = dir.resolve(target + ".hints");
            if (wal == null && Files.exists(live)) total += Files.size(live);
            for (Path p : replayFiles(target)) total += Files.size(p);
        } catch (IOException ignored) {
            // best effort, only used for display and scheduling
        }
        return total;
    }

    public long storedCount() { return stored.get(); }
    public long replayedCount() { return replayed.get(); }

    @Override
    public void close() throws IOException {
        for (WriteAheadLog w : logs.values()) w.close();
    }
}
