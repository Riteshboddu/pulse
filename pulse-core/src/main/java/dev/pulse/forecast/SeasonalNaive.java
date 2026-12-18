package dev.pulse.forecast;

import java.util.Map;

/**
 * The baseline every forecast must beat: "the same as one season ago". For hourly demand with
 * a weekly season this is "same hour last week". It is surprisingly hard to beat on strongly
 * seasonal data, which is exactly why it is the honest comparison.
 */
public final class SeasonalNaive implements Forecaster {

    @Override
    public String name() {
        return "naive";
    }

    @Override
    public Model fit(double[] y, int m) {
        if (y.length < m) throw new IllegalArgumentException("need at least one season of history");
        double sse = 0;
        int count = 0;
        for (int t = m; t < y.length; t++) {
            double e = y[t] - y[t - m];
            sse += e * e;
            count++;
        }
        double rmse = count == 0 ? Double.NaN : Math.sqrt(sse / count);
        return new Model() {
            @Override public double[] predict(int h) {
                double[] out = new double[h];
                for (int i = 0; i < h; i++) out[i] = y[y.length - m + (i % m)];
                return out;
            }
            @Override public double fitRmse() { return rmse; }
            @Override public Map<String, Double> params() { return Map.of("season", (double) m); }
        };
    }
}
