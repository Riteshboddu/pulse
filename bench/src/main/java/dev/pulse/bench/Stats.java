package dev.pulse.bench;

import java.util.Arrays;

/** Percentiles over recorded latencies (exact: sorts a copy). */
final class Stats {
    private double[] v = new double[1024];
    private int n;

    synchronized void add(double x) {
        if (n == v.length) v = Arrays.copyOf(v, n * 2);
        v[n++] = x;
    }

    synchronized int count() { return n; }

    synchronized double percentile(double p) {
        if (n == 0) return Double.NaN;
        double[] s = Arrays.copyOf(v, n);
        Arrays.sort(s);
        int rank = (int) Math.ceil(p / 100.0 * n);
        return s[Math.max(0, Math.min(n - 1, rank - 1))];
    }

    synchronized double mean() {
        double sum = 0;
        for (int i = 0; i < n; i++) sum += v[i];
        return n == 0 ? Double.NaN : sum / n;
    }
}
