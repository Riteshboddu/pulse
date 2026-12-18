package dev.pulse.bench;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * HTTP query latency against a running cluster.
 *
 * <pre>
 *   ./gradlew :bench:queryload -Pargs="--url http://localhost:7001 --load true"   load 7 days of 1-minute data for 100 series first
 *   ./gradlew :bench:queryload -Pargs="--url http://localhost:7001 --queries 1000 --concurrency 4"
 * </pre>
 *
 * The query is the plan's example, a 7-day range aggregate on one random series:
 * {@code SELECT avg(v) FROM q_N WHERE time > now() - 7d GROUP BY 1h}.
 * Latency is measured at the client, so it includes HTTP, routing to a replica, the scan and JSON.
 */
public final class QueryLoad {
    public static void main(String[] args) throws Exception {
        Args a = new Args(args);
        String url = a.str("url", "http://localhost:7001");
        int series = a.integer("series", 100);
        int queries = a.integer("queries", 500);
        int concurrency = a.integer("concurrency", 4);
        String query = a.str("query", "SELECT avg(v) FROM %s WHERE time > now() - 7d GROUP BY 1h");
        PulseHttp http = new PulseHttp();

        if (a.flag("load", false)) {
            long now = System.currentTimeMillis();
            long start = now - 7 * 86_400_000L;
            System.out.printf("Loading %d series x 7 days at 1-minute resolution (%,d points)...%n", series, series * 7L * 1440);
            Random r = new Random(3);
            for (int s = 0; s < series; s++) {
                StringBuilder sb = new StringBuilder();
                int n = 0;
                for (long ts = start; ts < now; ts += 60_000) {
                    sb.append("q_").append(s).append(" v=").append(r.nextInt(50)).append(' ').append(ts).append('\n');
                    if (++n % 5000 == 0) { check(http.write(url, sb.toString())); sb.setLength(0); }
                }
                if (sb.length() > 0) check(http.write(url, sb.toString()));
            }
        }

        Stats lat = new Stats();
        int warm = 50;
        List<Thread> ts = new ArrayList<>();
        for (int c = 0; c < concurrency; c++) {
            final int cid = c;
            ts.add(Thread.ofPlatform().start(() -> {
                Random r = new Random(100 + cid);
                for (int i = cid; i < warm + queries; i += concurrency) {
                    String q = String.format(query, "q_" + r.nextInt(series));
                    long t0 = System.nanoTime();
                    try {
                        http.query(url, q, Duration.ofSeconds(30));
                    } catch (Exception e) {
                        System.err.println("query failed: " + e.getMessage());
                        continue;
                    }
                    if (i >= warm) lat.add((System.nanoTime() - t0) / 1e6);
                }
            }));
        }
        for (Thread t : ts) t.join();
        System.out.printf("%d queries, concurrency %d: p50 %.2f ms, p99 %.2f ms, mean %.2f ms%n  query: %s%n",
                lat.count(), concurrency, lat.percentile(50), lat.percentile(99), lat.mean(), String.format(query, "q_N"));
        Results.append("queryload.csv", "url,query,concurrency,queries,p50_ms,p99_ms",
                url + ",\"" + String.format(query, "q_N") + "\"," + concurrency + "," + lat.count() + "," + lat.percentile(50) + "," + lat.percentile(99));
    }

    private static void check(int status) {
        if (status != 204) throw new IllegalStateException("write failed with HTTP " + status);
    }
}
