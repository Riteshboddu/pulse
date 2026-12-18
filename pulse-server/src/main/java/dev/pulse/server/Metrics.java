package dev.pulse.server;

import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Minimal Prometheus-style metrics: counters and latency histograms, rendered as text on
 * /metrics. Hand-rolled (about 60 lines) instead of a library, so it is clear what a
 * histogram is: a counter per latency bucket, from which p50/p99 can be estimated.
 */
public final class Metrics {
    private static final double[] BUCKETS_MS = {1, 2, 5, 10, 25, 50, 100, 250, 500, 1000, 2500, 5000, 10000, 30000};

    private final Map<String, AtomicLong> counters = new ConcurrentSkipListMap<>();
    private final Map<String, Histogram> histograms = new ConcurrentSkipListMap<>();

    public void inc(String name, long by) {
        counters.computeIfAbsent(name, n -> new AtomicLong()).addAndGet(by);
    }

    public void observeMs(String name, double ms) {
        histograms.computeIfAbsent(name, n -> new Histogram()).observe(ms);
    }

    public long counter(String name) {
        AtomicLong c = counters.get(name);
        return c == null ? 0 : c.get();
    }

    public String render(Map<String, Number> gauges) {
        StringBuilder sb = new StringBuilder();
        counters.forEach((k, v) -> sb.append("pulse_").append(k).append(' ').append(v.get()).append('\n'));
        gauges.forEach((k, v) -> sb.append("pulse_").append(k).append(' ').append(v).append('\n'));
        histograms.forEach((k, h) -> {
            long cumulative = 0;
            for (int i = 0; i < BUCKETS_MS.length; i++) {
                cumulative += h.counts.get(i);
                sb.append("pulse_").append(k).append("_ms_bucket{le=\"").append(BUCKETS_MS[i]).append("\"} ").append(cumulative).append('\n');
            }
            cumulative += h.counts.get(BUCKETS_MS.length);
            sb.append("pulse_").append(k).append("_ms_bucket{le=\"+Inf\"} ").append(cumulative).append('\n');
            sb.append("pulse_").append(k).append("_ms_count ").append(h.count.get()).append('\n');
            sb.append("pulse_").append(k).append("_ms_sum ").append(h.sumMicros.get() / 1000.0).append('\n');
        });
        return sb.toString();
    }

    private static final class Histogram {
        final AtomicLongArray counts = new AtomicLongArray(BUCKETS_MS.length + 1);
        final AtomicLong count = new AtomicLong();
        final AtomicLong sumMicros = new AtomicLong();

        void observe(double ms) {
            int i = 0;
            while (i < BUCKETS_MS.length && ms > BUCKETS_MS[i]) i++;
            counts.incrementAndGet(i);
            count.incrementAndGet();
            sumMicros.addAndGet((long) (ms * 1000));
        }
    }
}
