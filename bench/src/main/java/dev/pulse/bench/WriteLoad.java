package dev.pulse.bench;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * HTTP write load against a running cluster, with a per-second timeline and an optional
 * durability check at the end.
 *
 * <pre>
 *   ./gradlew :bench:writeload -Pargs="--urls http://localhost:7001,http://localhost:7002,http://localhost:7003 --seconds 60"
 *   ./gradlew :bench:writeload -Pargs="--urls http://localhost:7000 --seconds 60"          (single node)
 *   ./gradlew :bench:writeload -Pargs="... --verify"      check every acknowledged point can be read back
 * </pre>
 *
 * Each client thread owns its own series and sends batches round-robin to the given URLs.
 * A point counts as acknowledged only when the server answered 204 (stored on all replicas).
 * The timeline shows acked points/s, errors/s and p99 latency, so a node failure during the
 * run (scripts/availability-test.sh) shows up as a visible dip, and its recovery as the return.
 */
public final class WriteLoad {
    public static void main(String[] args) throws Exception {
        Args a = new Args(args);
        String[] urls = a.str("urls", "http://localhost:7001").split(",");
        int threads = a.integer("threads", 8);
        int batch = a.integer("batch", 500);
        int seriesPerThread = a.integer("series-per-thread", 10);
        int seconds = a.integer("seconds", 30);
        boolean verify = a.flag("verify", false);
        String run = "load" + (System.currentTimeMillis() % 100000);
        PulseHttp http = new PulseHttp();

        AtomicLong acked = new AtomicLong(), errors = new AtomicLong(), requests = new AtomicLong();
        Stats latency = new Stats();
        Stats[] secondLatency = {new Stats()};
        ConcurrentHashMap<String, List<long[]>> ackedRanges = new ConcurrentHashMap<>();   // series -> [fromTs, toTs) acked
        long deadline = System.currentTimeMillis() + seconds * 1000L;
        long baseTs = 1_767_225_600_000L;

        List<Thread> workers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            workers.add(Thread.ofPlatform().start(() -> {
                long[] next = new long[seriesPerThread];
                int i = 0;
                while (System.currentTimeMillis() < deadline) {
                    int s = i % seriesPerThread;
                    String series = run + "_" + tid + "_" + s;
                    StringBuilder sb = new StringBuilder(batch * 48);
                    long from = baseTs + next[s];
                    for (int k = 0; k < batch; k++) {
                        sb.append(series).append(" v=").append(k % 97).append(' ').append(from + k).append('\n');
                    }
                    String url = urls[(tid + i) % urls.length];
                    long t0 = System.nanoTime();
                    int status;
                    try {
                        status = http.write(url, sb.toString());
                    } catch (Exception e) {
                        status = -1;
                    }
                    double ms = (System.nanoTime() - t0) / 1e6;
                    requests.incrementAndGet();
                    if (status == 204) {
                        acked.addAndGet(batch);
                        latency.add(ms);
                        secondLatency[0].add(ms);
                        ackedRanges.computeIfAbsent(series, x -> java.util.Collections.synchronizedList(new ArrayList<>())).add(new long[]{from, from + batch});
                    } else {
                        errors.incrementAndGet();
                        try { Thread.sleep(50); } catch (InterruptedException ie) { return; }
                    }
                    next[s] += batch;      // never reuse timestamps, even after an error (keeps the check exact)
                    i++;
                }
            }));
        }

        System.out.printf("Write load: %d threads x batches of %d points -> %s for %d s (run id %s)%n", threads, batch, String.join(",", urls), seconds, run);
        System.out.printf("%5s %14s %10s %10s%n", "sec", "acked pts/s", "errors/s", "p99 ms");
        long lastAcked = 0, lastErrors = 0;
        long start = System.currentTimeMillis();
        for (int sec = 1; System.currentTimeMillis() < deadline + 500; sec++) {
            Thread.sleep(Math.max(0, start + sec * 1000L - System.currentTimeMillis()));
            long a1 = acked.get(), e1 = errors.get();
            Stats s = secondLatency[0];
            secondLatency[0] = new Stats();
            System.out.printf("%5d %,14d %10d %10.1f%n", sec, a1 - lastAcked, e1 - lastErrors, s.percentile(99));
            lastAcked = a1;
            lastErrors = e1;
            if (sec >= seconds) break;
        }
        for (Thread w : workers) w.join();
        double rate = acked.get() / (double) seconds;
        System.out.printf("%nTotal: %,d points acknowledged (%,.0f points/s), %d failed requests of %d, latency p50 %.1f ms p99 %.1f ms%n",
                acked.get(), rate, errors.get(), requests.get(), latency.percentile(50), latency.percentile(99));
        Results.append("writeload.csv", "urls,threads,batch,seconds,acked_points,points_per_s,failed_requests,p50_ms,p99_ms",
                "\"" + String.join(" ", urls) + "\"," + threads + "," + batch + "," + seconds + "," + acked.get() + "," + rate + ","
                        + errors.get() + "," + latency.percentile(50) + "," + latency.percentile(99));

        if (verify) {
            System.out.println("\nVerifying every acknowledged point is readable...");
            long lost = 0, checked = 0;
            for (var e : ackedRanges.entrySet()) {
                JsonNode res = http.query(urls[0], "SELECT v FROM " + e.getKey(), Duration.ofSeconds(60));
                Set<Long> present = new HashSet<>();
                for (JsonNode s : res.get("series")) for (JsonNode row : s.get("rows")) present.add(row.get(0).asLong());
                for (long[] r : e.getValue()) {
                    for (long ts = r[0]; ts < r[1]; ts++) {
                        checked++;
                        if (!present.contains(ts)) lost++;
                    }
                }
            }
            System.out.printf("Checked %,d acknowledged points: %,d lost%n", checked, lost);
            Results.append("writeload-verify.csv", "run,checked,lost", run + "," + checked + "," + lost);
            if (lost > 0) System.exit(1);
        }
    }
}
