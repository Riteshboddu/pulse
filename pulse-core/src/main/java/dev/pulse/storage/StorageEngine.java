package dev.pulse.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.stream.Stream;

/**
 * A log-structured merge-tree (LSM tree) storage engine for time series, written from scratch.
 *
 * <pre>
 *   write ──► WAL (append + fsync) ──► memtable (skip list)
 *                                          │ full?
 *                                          ▼
 *                               frozen memtable ──flush──► SSTable (sorted, immutable, indexed)
 *                                                               │ many similar-sized files?
 *                                                               ▼
 *                                                compaction (k-way merge) ──► one bigger SSTable
 *
 *   read  ──► memtable + frozen memtables + SSTables (Bloom filter → sparse index → blocks), merged, newest wins
 * </pre>
 *
 * <p>Why an LSM tree for time series? Writes vastly outnumber reads, and they arrive roughly
 * in time order. An LSM tree turns every write into a sequential append (fast on any disk)
 * and does the sorting in memory, then in bulk in the background. A B-tree would do a
 * random page write per insert instead.
 *
 * <p><b>Concurrency</b> (kept deliberately simple so it can be explained on a whiteboard):
 * <ul>
 *   <li>One read-write lock guards the engine's structure (active memtable, frozen memtables,
 *       table list). Writers take it briefly to append to the WAL and insert into the memtable.
 *       Readers hold the read lock for the duration of a scan.</li>
 *   <li>The fsync happens <i>after</i> releasing the lock, so many writers share one fsync
 *       (group commit, see {@link WriteAheadLog}).</li>
 *   <li>One background thread does all flushes and compactions, one at a time. It writes new
 *       files without any lock and only takes the write lock to swap the table list.</li>
 *   <li>Old files are deleted after the swap. A reader that started before the swap holds the
 *       read lock, so the swap (and therefore the delete) waits for it. A production engine
 *       would use reference-counted "versions" instead (LevelDB does) so reads never block the swap.</li>
 * </ul>
 */
public final class StorageEngine implements TimeSeriesStore {

    private record Frozen(MemTable mem, WriteAheadLog wal) {}

    private final Path dir;
    private final StorageOptions opts;
    private final CompactionPolicy policy;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final Condition roomForWrite = lock.writeLock().newCondition();
    private final ExecutorService background = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "pulse-flush-compact");
        t.setDaemon(true);
        return t;
    });
    private final Set<String> allKeys = new ConcurrentSkipListSet<>();

    // Guarded by lock
    private MemTable active = new MemTable();
    private WriteAheadLog activeWal;
    private final List<Frozen> frozen = new ArrayList<>();          // newest first
    private final List<SSTableReader> tables = new ArrayList<>();   // newest first
    private long nextSeq;
    private volatile boolean closed;
    private volatile Throwable backgroundError;

    // Counters
    private final AtomicLong pointsWritten = new AtomicLong();
    private final AtomicLong flushes = new AtomicLong();
    private final AtomicLong compactions = new AtomicLong();
    private final AtomicLong compactionBytes = new AtomicLong();
    private final AtomicLong blocksRead = new AtomicLong();
    private final AtomicLong bloomSkips = new AtomicLong();
    private final AtomicLong walSyncsFromOldLogs = new AtomicLong();
    private long recoveredRecords;
    private long tornTails;

    private StorageEngine(Path dir, StorageOptions opts) {
        this.dir = dir;
        this.opts = opts;
        this.policy = new SizeTieredCompaction(opts.compactionMin(), opts.compactionMax());
    }

    /** Opens the database in {@code dir}, recovering from a crash if needed. */
    public static StorageEngine open(Path dir, StorageOptions opts) throws IOException {
        StorageEngine e = new StorageEngine(dir, opts);
        e.recover();
        return e;
    }

    // ================================================================== recovery

    /**
     * Startup sequence. Each step is safe to repeat if we crash during it:
     * <ol>
     *   <li>Read the manifest: it lists the live SSTables.</li>
     *   <li>Delete leftovers: *.tmp files and SSTables not in the manifest (a flush or compaction
     *       that did not finish publishing).</li>
     *   <li>Replay every WAL segment, oldest first, into a fresh memtable. Stop at a torn tail.</li>
     *   <li>Flush that memtable to an SSTable, publish it in the manifest, then delete the old logs.</li>
     * </ol>
     */
    private void recover() throws IOException {
        Files.createDirectories(dir);
        Manifest.State state = Manifest.read(dir);
        long maxSeq = state.nextSeq() - 1;
        List<Path> wals = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path p : files.toList()) {
                String name = p.getFileName().toString();
                if (name.endsWith(".tmp")) {
                    Files.deleteIfExists(p);
                } else if (name.startsWith("sst-") && name.endsWith(".sst")) {
                    long seq = seqOf(name);
                    maxSeq = Math.max(maxSeq, seq);
                    if (!state.tables().contains(seq)) Files.deleteIfExists(p);    // unpublished leftover
                } else if (name.startsWith("wal-") && name.endsWith(".log")) {
                    maxSeq = Math.max(maxSeq, seqOf(name));
                    wals.add(p);
                }
            }
        }
        nextSeq = maxSeq + 1;
        for (long seq : state.tables()) {
            SSTableReader r = SSTableReader.open(dir.resolve(Manifest.sstName(seq)), seq);
            tables.add(r);
            allKeys.addAll(r.keys());
        }

        wals.sort((a, b) -> Long.compare(seqOf(a.getFileName().toString()), seqOf(b.getFileName().toString())));
        MemTable replayed = new MemTable();
        for (Path wal : wals) {
            WriteAheadLog.ReplayResult rr = WriteAheadLog.replay(wal, payload -> {
                for (Entry e : WriteAheadLog.decode(payload)) replayed.put(e.key(), e.timestamp(), e.value());
            });
            recoveredRecords += rr.records();
            if (rr.tornTail()) tornTails++;
        }
        if (!replayed.isEmpty()) {
            long seq = nextSeq++;
            SSTableWriter.write(dir.resolve(Manifest.sstName(seq)), replayed.sortedEntries().iterator(), opts.blockSize());
            SSTableReader r = SSTableReader.open(dir.resolve(Manifest.sstName(seq)), seq);
            tables.add(0, r);
            allKeys.addAll(r.keys());
        }
        long walSeq = nextSeq++;
        writeManifest();                                   // publish before deleting the logs it replaces
        for (Path wal : wals) Files.deleteIfExists(wal);
        activeWal = WriteAheadLog.open(dir.resolve(Manifest.walName(walSeq)), opts.syncMode());
        if (opts.compaction()) background.submit(this::compactSafely);
    }

    private static long seqOf(String fileName) {
        return Long.parseLong(fileName.substring(4, fileName.indexOf('.')));
    }

    // ================================================================== writes

    @Override
    public void write(List<Point> points) throws IOException {
        if (points.isEmpty()) return;
        List<Entry> entries = new ArrayList<>(points.size());
        for (Point p : points) entries.add(new Entry(p.key(), p.timestamp(), p.value()));
        writeEntries(entries);
    }

    /** Same as {@link #write} for already-keyed entries (used by the server's internal replication path). */
    public void writeEntries(List<Entry> entries) throws IOException {
        if (entries.isEmpty()) return;
        byte[] payload = WriteAheadLog.encode(entries);   // encode outside the lock
        WriteAheadLog wal;
        long position;
        lock.writeLock().lock();
        try {
            ensureHealthy();
            // Backpressure: if flushing cannot keep up, make writers wait instead of growing memory forever.
            while (frozen.size() >= opts.maxImmutable() && backgroundError == null && !closed) {
                roomForWrite.awaitUninterruptibly();
            }
            ensureHealthy();
            wal = activeWal;
            position = wal.append(payload);                 // 1. log first ...
            for (Entry e : entries) {                       // 2. ... then memory
                active.put(e.key(), e.timestamp(), e.value());
                allKeys.add(e.key());
            }
            if (active.approxBytes() >= opts.memtableBytes()) rotate();
        } finally {
            lock.writeLock().unlock();
        }
        wal.sync(position);                                 // 3. durable (group commit), then acknowledge
        pointsWritten.addAndGet(entries.size());
    }

    private void ensureHealthy() throws IOException {
        if (closed) throw new IOException("engine is closed");
        if (backgroundError != null) throw new IOException("background flush/compaction failed", backgroundError);
    }

    /** Freeze the memtable, start a new WAL segment, and schedule a flush. Caller holds the write lock. */
    private void rotate() throws IOException {
        if (active.isEmpty()) return;
        activeWal.syncAll();
        walSyncsFromOldLogs.addAndGet(activeWal.syncCount());
        frozen.add(0, new Frozen(active, activeWal));
        active = new MemTable();
        activeWal = WriteAheadLog.open(dir.resolve(Manifest.walName(nextSeq++)), opts.syncMode());
        background.submit(this::flushSafely);
    }

    private void flushSafely() {
        try {
            flushOldestFrozen();
            if (opts.compaction()) compactOnce();
        } catch (Throwable t) {
            failBackground(t);
        }
    }

    private void compactSafely() {
        try {
            compactOnce();
        } catch (Throwable t) {
            failBackground(t);
        }
    }

    private void failBackground(Throwable t) {
        backgroundError = t;
        lock.writeLock().lock();
        try {
            roomForWrite.signalAll();
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** Runs on the background thread only. */
    private void flushOldestFrozen() throws IOException {
        Frozen f;
        long seq;
        lock.readLock().lock();
        try {
            if (frozen.isEmpty()) return;
            f = frozen.get(frozen.size() - 1);              // oldest first, so the table list stays in age order
        } finally {
            lock.readLock().unlock();
        }
        lock.writeLock().lock();
        try {
            seq = nextSeq++;
        } finally {
            lock.writeLock().unlock();
        }
        Path path = dir.resolve(Manifest.sstName(seq));
        SSTableWriter.write(path, f.mem().sortedEntries().iterator(), opts.blockSize());   // slow part, no lock held
        SSTableReader reader = SSTableReader.open(path, seq);
        lock.writeLock().lock();
        try {
            tables.add(0, reader);
            frozen.remove(f);
            writeManifest();                                // the flush is now "committed"
            roomForWrite.signalAll();
        } finally {
            lock.writeLock().unlock();
        }
        f.wal().close();
        Files.deleteIfExists(f.wal().path());               // safe: its contents are in a published SSTable
        flushes.incrementAndGet();
    }

    /** Merges one run of tables if the policy picks one. Runs on the background thread only. */
    private void compactOnce() throws IOException {
        while (true) {
            List<SSTableReader> picked;
            long seq;
            lock.writeLock().lock();
            try {
                picked = List.copyOf(policy.pick(tables));
                if (picked.size() < 2) return;
                seq = nextSeq++;
            } finally {
                lock.writeLock().unlock();
            }
            mergeTables(picked, seq);
        }
    }

    private void mergeTables(List<SSTableReader> picked, long seq) throws IOException {
        List<Iterator<Entry>> inputs = new ArrayList<>();
        for (SSTableReader t : picked) inputs.add(t.iterator());          // newest first
        Path path = dir.resolve(Manifest.sstName(seq));
        SSTableWriter.Result res = SSTableWriter.write(path, new MergeIterator(inputs), opts.blockSize());
        SSTableReader merged = SSTableReader.open(path, seq);
        lock.writeLock().lock();
        try {
            int at = tables.indexOf(picked.get(0));         // the merged file takes the place of its newest input
            tables.removeAll(picked);
            tables.add(at, merged);
            writeManifest();
        } finally {
            lock.writeLock().unlock();
        }
        for (SSTableReader t : picked) {                    // no reader can be using them: see class comment
            t.close();
            Files.deleteIfExists(t.path());
        }
        compactions.incrementAndGet();
        compactionBytes.addAndGet(res.bytes());
    }

    private void writeManifest() throws IOException {
        List<Long> seqs = new ArrayList<>();
        for (SSTableReader t : tables) seqs.add(t.seq());
        Manifest.write(dir, nextSeq, seqs);
    }

    // ================================================================== reads

    @Override
    public List<Sample> scan(String key, long from, long to) throws IOException {
        List<List<Sample>> sources = new ArrayList<>();     // newest first
        lock.readLock().lock();
        try {
            List<Sample> mem = new ArrayList<>();
            active.scan(key, from, to, mem);
            sources.add(mem);
            for (Frozen f : frozen) {
                List<Sample> s = new ArrayList<>();
                f.mem().scan(key, from, to, s);
                sources.add(s);
            }
            for (SSTableReader t : tables) {
                if (opts.useBloom() && !t.mightContain(key)) {
                    bloomSkips.incrementAndGet();
                    continue;
                }
                List<Sample> s = new ArrayList<>();
                blocksRead.addAndGet(t.scan(key, from, to, opts.useIndex(), s));
                sources.add(s);
            }
        } finally {
            lock.readLock().unlock();
        }
        return mergeSamples(sources);
    }

    /** Merge per-source results (each sorted), newest source wins on equal timestamps. */
    static List<Sample> mergeSamples(List<List<Sample>> newestFirst) {
        List<List<Sample>> nonEmpty = newestFirst.stream().filter(l -> !l.isEmpty()).toList();
        if (nonEmpty.isEmpty()) return List.of();
        if (nonEmpty.size() == 1) return nonEmpty.get(0);   // the common case: one file holds the range
        List<Iterator<Entry>> its = new ArrayList<>();
        for (List<Sample> l : nonEmpty) {
            its.add(l.stream().map(s -> new Entry("", s.timestamp(), s.value())).iterator());
        }
        List<Sample> out = new ArrayList<>();
        MergeIterator m = new MergeIterator(its);
        while (m.hasNext()) {
            Entry e = m.next();
            out.add(new Sample(e.timestamp(), e.value()));
        }
        return out;
    }

    @Override
    public Set<String> keys() {
        return allKeys;
    }

    // ================================================================== maintenance

    /** Flushes everything in memory to SSTables and waits. Used by tests and benchmarks. */
    public void flush() throws IOException {
        lock.writeLock().lock();
        try {
            ensureHealthy();
            rotate();
        } finally {
            lock.writeLock().unlock();
        }
        awaitBackground();
    }

    /** Merges ALL tables into one and waits (a "major compaction"). Used by the storage benchmark. */
    public void compactAll() throws IOException {
        flush();
        runInBackground(() -> {
            List<SSTableReader> all;
            long seq;
            lock.writeLock().lock();
            try {
                all = List.copyOf(tables);
                seq = nextSeq++;
            } finally {
                lock.writeLock().unlock();
            }
            if (all.size() > 1) mergeTables(all, seq);
            return null;
        });
    }

    private void awaitBackground() throws IOException {
        runInBackground(() -> null);
    }

    private void runInBackground(java.util.concurrent.Callable<Void> task) throws IOException {
        try {
            background.submit(task).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw e.getCause() instanceof IOException io ? io : new IOException(e.getCause());
        }
        ensureHealthy();
    }

    @Override
    public EngineStats stats() {
        lock.readLock().lock();
        try {
            long tBytes = 0, tPoints = 0, fBytes = 0, fPoints = 0, walBytes = activeWal.sizeBytes();
            for (SSTableReader t : tables) { tBytes += t.fileBytes(); tPoints += t.points(); }
            for (Frozen f : frozen) { fBytes += f.mem().approxBytes(); fPoints += f.mem().size(); walBytes += f.wal().sizeBytes(); }
            return new EngineStats(active.size() + fPoints, active.approxBytes() + fBytes, frozen.size(),
                    tables.size(), tBytes, tPoints, walBytes, pointsWritten.get(),
                    walSyncsFromOldLogs.get() + activeWal.syncCount(), flushes.get(), compactions.get(),
                    compactionBytes.get(), blocksRead.get(), bloomSkips.get(), recoveredRecords, tornTails);
        } finally {
            lock.readLock().unlock();
        }
    }

    public Path dir() {
        return dir;
    }

    /**
     * Stops background work and closes files. Data still in the memtable stays in the WAL and
     * is replayed on the next open, exactly like after a crash, so there is only one recovery path to test.
     */
    @Override
    public void close() throws IOException {
        if (closed) return;
        closed = true;
        background.shutdown();
        try {
            background.awaitTermination(60, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        lock.writeLock().lock();
        try {
            roomForWrite.signalAll();
            activeWal.close();
            for (Frozen f : frozen) f.wal().close();
            for (SSTableReader t : tables) t.close();
        } finally {
            lock.writeLock().unlock();
        }
    }
}
