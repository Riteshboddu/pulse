package dev.pulse.bench;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Duration;

/**
 * Distributed forecasting: how long does it take to fit and forecast every series, and how is
 * the work split across nodes? Run it against a single node and against the 3-node cluster
 * with the same data and CPU limits (scripts/speedup.sh does exactly that).
 *
 * <pre>
 *   ./gradlew :bench:fitspeedup -Pargs="--url http://localhost:7001 --load true --series 1000"
 * </pre>
 */
public final class FitSpeedup {
    public static void main(String[] args) throws Exception {
        Args a = new Args(args);
        String url = a.str("url", "http://localhost:7001");
        int series = a.integer("series", 1000);
        int days = a.integer("days", 28);
        int repeats = a.integer("repeats", 3);
        String label = a.str("label", url);
        PulseHttp http = new PulseHttp();
        long end = 1_767_225_600_000L;                      // fixed, so every run fits the same window

        if (a.flag("load", false)) {
            System.out.printf("Loading %d series x %d days hourly (%,d points) of synthetic demand...%n", series, days, (long) series * days * 24);
            double[][] d = ForecastBench.synthetic(series, (days + 6) / 7, 11, 1.0);
            StringBuilder sb = new StringBuilder();
            int n = 0;
            for (int s = 0; s < series; s++) {
                int len = days * 24;
                for (int h = 0; h < len; h++) {
                    long ts = end - (long) (len - h) * 3_600_000L;
                    sb.append("fit_").append(s).append(" orders=").append((int) d[s][d[s].length - len + h]).append(' ').append(ts).append('\n');
                    if (++n % 10_000 == 0) { send(http, url, sb); }
                }
            }
            send(http, url, sb);
        }

        String q = "FORECAST sum(orders) FROM fit_* NEXT 24h STEP 1h SEASON 1w TRAINING " + days + "d AS OF " + end;
        Stats wall = new Stats();
        JsonNode last = null;
        for (int i = 0; i < repeats; i++) {
            long t0 = System.nanoTime();
            last = http.query(url, q, Duration.ofMinutes(10));
            wall.add((System.nanoTime() - t0) / 1e6);
        }
        int ok = last.get("total").get("series_forecast").asInt();
        System.out.printf("%s: forecast %d series (weekly season, %d days history) in median %.0f ms over %d runs%n",
                label, ok, days, wall.percentile(50), repeats);
        last.get("nodes").fields().forEachRemaining(e -> System.out.printf("  %-10s %5d series, %8.0f ms on the node%n",
                e.getKey(), e.getValue().get("series").asInt(), e.getValue().get("node_ms").asDouble()));
        Results.append("fitspeedup.csv", "label,url,series,days,median_ms,nodes",
                label + "," + url + "," + ok + "," + days + "," + wall.percentile(50) + "," + last.get("nodes").size());
    }

    private static void send(PulseHttp http, String url, StringBuilder sb) throws Exception {
        if (sb.length() == 0) return;
        int status = http.write(url, sb.toString());
        if (status != 204) throw new IllegalStateException("write failed with HTTP " + status);
        sb.setLength(0);
    }
}
