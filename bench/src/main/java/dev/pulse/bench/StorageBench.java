package dev.pulse.bench;

import dev.pulse.query.Parser;
import dev.pulse.query.Query;
import dev.pulse.query.QueryExecutor;
import dev.pulse.storage.EngineStats;
import dev.pulse.storage.Point;
import dev.pulse.storage.StorageEngine;
import dev.pulse.storage.StorageOptions;
import dev.pulse.storage.WriteAheadLog;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

/**
 * Storage engine benchmark, in process (no network), on seeded synthetic data.
 *
 * <pre>
 *   ./gradlew :bench:storage                                  100 series x 7 days at 1-minute resolution (~1M points)
 *   ./gradlew :bench:storage -Pargs="--series 200 --days 14 --values gauge"
 * </pre>
 *
 * Measures:
 * <ol>
 *   <li>Write throughput with fsync on every group commit vs no fsync, {@code --writers} threads.</li>
 *   <li>Bytes per point on disk, after flushing and after a full compaction.</li>
 *   <li>Latency of a 7-day {@code avg ... GROUP BY 1h} query, with and without the sparse index
 *       and Bloom filters, on three file layouts (see {@link #queryLatency}).</li>
 * </ol>
 * Data is in the OS page cache after loading, so query numbers measure CPU and decoding, not
 * disk seeks. Say so when quoting them.
 */
public final class StorageBench {
    private static final long MIN = 60_000L, DAY = 86_400_000L;

    private final int series, days, intervalS, batch, writers, queries;
    private final boolean gauge;
    private final long end;

    StorageBench(Args a) {
        series = a.integer("series", 100);
        days = a.integer("days", 7);
        intervalS = a.integer("interval-s", 60);
        batch = a.integer("batch", 1000);
        writers = a.integer("writers", 4);
        queries = a.integer("queries", 300);
        gauge = a.str("values", "counts").equals("gauge");
        end = 1_767_225_600_000L;                    // 2026-01-01T00:00Z, fixed so runs are comparable
    }

    public static void main(String[] args) throws Exception {
        StorageBench b = new StorageBench(new Args(args));
        long points = (long) b.series * b.days * 86_400 / b.intervalS;
        System.out.printf("Pulse storage benchmark: %d series x %d days at %ds = %,d points, %s values, %d writers, %d cores%n%n",
                b.series, b.days, b.intervalS, points, b.gauge ? "gauge" : "count", b.writers, Runtime.getRuntime().availableProcessors());
        b.writeThroughput(WriteAheadLog.SyncMode.ALWAYS);
        b.writeThroughput(WriteAheadLog.SyncMode.NONE);
        b.queryLatency();
    }

    /** The value of series s at step i: Poisson-like counts with a daily cycle, or a random-walk gauge. */
    private double value(Random r, int s, long ts, double prev) {
        if (gauge) return Math.round((prev + r.nextGaussian() * 0.5) * 100) / 100.0;
        double hour = (ts % DAY) / 3_600_000.0;
        double mean = 3 + (s % 5) + 2.5 * Math.sin(2 * Math.PI * (hour - 6) / 24);
        int k = 0;                                           // Poisson sample by inversion (small means)
        double p = Math.exp(-Math.max(0.1, mean)), cdf = p, u = r.nextDouble();
        while (u > cdf && k < 100) { k++; p *= Math.max(0.1, mean) / k; cdf += p; }
        return k;
    }

    /** Loads every point. timeOrdered: all series advance together (live ingest); else one series at a time (backfill). */
    private long load(StorageEngine e, boolean timeOrdered) throws Exception {
        long start = end - (long) days * DAY, step = intervalS * 1000L;
        int steps = (int) ((end - start) / step);
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        List<Future<Long>> futures = new ArrayList<>();
        for (int w = 0; w < writers; w++) {
            final int wid = w;
            futures.add(pool.submit(() -> {
                Random r = new Random(1000 + wid);
                List<Integer> mine = new ArrayList<>();
                for (int s = wid; s < series; s += writers) mine.add(s);
                double[] prev = new double[series];
                long written = 0;
                List<Point> buf = new ArrayList<>(batch);
                if (timeOrdered) {
                    for (int i = 0; i < steps; i++) {
                        for (int s : mine) {
                            long ts = start + i * step;
                            prev[s] = value(r, s, ts, prev[s]);
                            buf.add(new Point("bench_" + s, "v", ts, prev[s]));
                            if (buf.size() == batch) { e.write(buf); written += buf.size(); buf = new ArrayList<>(batch); }
                        }
                    }
                } else {
                    for (int s : mine) {
                        for (int i = 0; i < steps; i++) {
                            long ts = start + i * step;
                            prev[s] = value(r, s, ts, prev[s]);
                            buf.add(new Point("bench_" + s, "v", ts, prev[s]));
                            if (buf.size() == batch) { e.write(buf); written += buf.size(); buf = new ArrayList<>(batch); }
                        }
                    }
                }
                if (!buf.isEmpty()) { e.write(buf); written += buf.size(); }
                return written;
            }));
        }
        long total = 0;
        for (Future<Long> f : futures) total += f.get();
        pool.shutdown();
        return total;
    }

    private void writeThroughput(WriteAheadLog.SyncMode mode) throws Exception {
        Path dir = Files.createTempDirectory("pulse-bench-write");
        try {
            StorageOptions opts = StorageOptions.defaults().withSyncMode(mode);
            long t0 = System.nanoTime();
            long n;
            EngineStats st;
            try (StorageEngine e = StorageEngine.open(dir, opts)) {
                n = load(e, true);
                double sec = (System.nanoTime() - t0) / 1e9;
                st = e.stats();
                System.out.printf("WRITE  fsync=%-6s %,10d points in %6.2f s = %,9.0f points/s   (%,d batches of %d, %,d fsyncs: %.1f batches per fsync)%n",
                        mode, n, sec, n / sec, n / batch, batch, st.walSyncs(), st.walSyncs() == 0 ? 0 : (double) (n / batch) / st.walSyncs());
                Results.append("storage-write.csv", "fsync,points,seconds,points_per_s,writers,batch",
                        mode + "," + n + "," + sec + "," + (n / sec) + "," + writers + "," + batch);
                e.flush();
                EngineStats flushed = e.stats();
                e.compactAll();
                EngineStats compacted = e.stats();
                if (mode == WriteAheadLog.SyncMode.ALWAYS) {
                    System.out.printf("DISK   after flush: %d files, %.2f bytes/point   after full compaction: %d file, %.2f bytes/point   (raw = 16 bytes/point)%n%n",
                            flushed.sstables(), (double) flushed.sstableBytes() / flushed.sstablePoints(),
                            compacted.sstables(), (double) compacted.sstableBytes() / compacted.sstablePoints());
                    Results.append("storage-disk.csv", "values,points,bytes_per_point_flushed,bytes_per_point_compacted",
                            (gauge ? "gauge" : "counts") + "," + compacted.sstablePoints() + ","
                                    + (double) flushed.sstableBytes() / flushed.sstablePoints() + ","
                                    + (double) compacted.sstableBytes() / compacted.sstablePoints());
                }
            }
        } finally {
            deleteTree(dir);
        }
    }

    /**
     * Three layouts, four read configurations each:
     * <ul>
     *   <li>time-ordered, uncompacted: live ingest; every file holds a slice of time for EVERY series,
     *       so Bloom filters cannot help, but the index lets each file skip to the right blocks.</li>
     *   <li>series-ordered, uncompacted: a backfill; each file holds a few series, so Bloom filters
     *       skip most files without reading them.</li>
     *   <li>compacted: one file; the sparse index does all the work.</li>
     * </ul>
     */
    private void queryLatency() throws Exception {
        System.out.printf("QUERY  SELECT avg(v) FROM bench_N WHERE time >= end-7d GROUP BY 1h, %d random series per config, warm page cache%n", queries);
        System.out.printf("  %-28s %-18s %6s %10s %10s %14s%n", "layout", "read config", "files", "p50 ms", "p99 ms", "blocks/query");
        for (String layout : List.of("time-ordered", "series-ordered", "compacted")) {
            Path dir = Files.createTempDirectory("pulse-bench-query");
            try {
                StorageOptions loadOpts = StorageOptions.defaults().withCompaction(false).withMemtableBytes(2L << 20)
                        .withSyncMode(WriteAheadLog.SyncMode.NONE);
                try (StorageEngine e = StorageEngine.open(dir, loadOpts)) {
                    load(e, !layout.equals("series-ordered"));
                    e.flush();
                    if (layout.equals("compacted")) e.compactAll();
                }
                for (boolean index : new boolean[]{true, false}) {
                    for (boolean bloom : new boolean[]{true, false}) {
                        StorageOptions readOpts = loadOpts.withIndex(index).withBloom(bloom);
                        try (StorageEngine e = StorageEngine.open(dir, readOpts)) {
                            QueryExecutor ex = new QueryExecutor(e);
                            Random r = new Random(7);
                            Stats lat = new Stats();
                            long blocksBefore = e.stats().blocksRead();
                            int warm = Math.min(50, queries);
                            for (int i = 0; i < warm + queries; i++) {
                                String s = "bench_" + r.nextInt(series);
                                Query.Select q = (Query.Select) Parser.parse(
                                        "SELECT avg(v) FROM " + s + " WHERE time >= " + (end - 7 * DAY) + " GROUP BY 1h", end);
                                if (i == warm) blocksBefore = e.stats().blocksRead();
                                long t0 = System.nanoTime();
                                ex.select(q, s);
                                if (i >= warm) lat.add((System.nanoTime() - t0) / 1e6);
                            }
                            double blocks = (double) (e.stats().blocksRead() - blocksBefore) / queries;
                            String cfg = (index ? "index" : "no-index") + "+" + (bloom ? "bloom" : "no-bloom");
                            System.out.printf("  %-28s %-18s %6d %10.3f %10.3f %14.1f%n", layout, cfg, e.stats().sstables(),
                                    lat.percentile(50), lat.percentile(99), blocks);
                            Results.append("storage-query.csv", "layout,config,files,p50_ms,p99_ms,blocks_per_query,series,days",
                                    layout + "," + cfg + "," + e.stats().sstables() + "," + lat.percentile(50) + ","
                                            + lat.percentile(99) + "," + blocks + "," + series + "," + days);
                        }
                    }
                }
            } finally {
                deleteTree(dir);
            }
        }
    }

    static void deleteTreeIfExists(Path dir) throws IOException {
        if (Files.exists(dir)) deleteTree(dir);
    }

    static void deleteTree(Path dir) throws IOException {
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }
}
