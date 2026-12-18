package dev.pulse.query;

import java.util.Arrays;

/**
 * An aggregate function such as avg or p99. Each enum constant carries its own logic, so
 * adding a function means adding one constant (open for extension, closed for modification).
 *
 * <p>Complexity per bucket of n values: O(n) for everything except percentiles, which sort a
 * copy, O(n log n). A streaming sketch (t-digest) would make percentiles O(n) with bounded
 * memory at the cost of a small error; exact is fine at this scale and easier to verify.
 */
public record Aggregation(Fn fn, double percentile) {

    public enum Fn {
        COUNT { double apply(double[] v, int n, double p) { return n; } },
        SUM   { double apply(double[] v, int n, double p) { double s = 0; for (int i = 0; i < n; i++) s += v[i]; return s; } },
        AVG   { double apply(double[] v, int n, double p) { return SUM.apply(v, n, p) / n; } },
        MIN   { double apply(double[] v, int n, double p) { double m = v[0]; for (int i = 1; i < n; i++) m = Math.min(m, v[i]); return m; } },
        MAX   { double apply(double[] v, int n, double p) { double m = v[0]; for (int i = 1; i < n; i++) m = Math.max(m, v[i]); return m; } },
        FIRST { double apply(double[] v, int n, double p) { return v[0]; } },
        LAST  { double apply(double[] v, int n, double p) { return v[n - 1]; } },
        STDDEV {
            double apply(double[] v, int n, double p) {
                if (n < 2) return 0;
                double mean = AVG.apply(v, n, p), ss = 0;
                for (int i = 0; i < n; i++) ss += (v[i] - mean) * (v[i] - mean);
                return Math.sqrt(ss / (n - 1));                       // sample standard deviation
            }
        },
        PERCENTILE {
            double apply(double[] v, int n, double p) {
                double[] sorted = Arrays.copyOf(v, n);
                Arrays.sort(sorted);
                int rank = (int) Math.ceil(p / 100.0 * n);            // nearest-rank method
                return sorted[Math.max(0, Math.min(n - 1, rank - 1))];
            }
        };

        abstract double apply(double[] values, int n, double p);
    }

    /** Applies the function to the first n values (n >= 1). */
    public double apply(double[] values, int n) {
        return fn.apply(values, n, percentile);
    }

    /** Value to use for a bucket with no points when a regular grid is needed (forecasting). */
    public boolean emptyBucketIsZero() {
        return fn == Fn.COUNT || fn == Fn.SUM;
    }

    public String label() {
        return fn == Fn.PERCENTILE ? "p" + (percentile % 1 == 0 ? String.valueOf((long) percentile) : String.valueOf(percentile))
                : fn.name().toLowerCase();
    }

    /** Parses avg, sum, p99, percentile ... Returns null if the name is not a function. */
    public static Aggregation byName(String name) {
        String n = name.toLowerCase();
        if (n.matches("p\\d{1,2}(\\.\\d+)?")) return new Aggregation(Fn.PERCENTILE, Double.parseDouble(n.substring(1)));
        if (n.equals("mean")) return new Aggregation(Fn.AVG, 0);
        for (Fn f : Fn.values()) {
            if (f != Fn.PERCENTILE && f.name().equalsIgnoreCase(n)) return new Aggregation(f, 0);
        }
        return null;
    }
}
