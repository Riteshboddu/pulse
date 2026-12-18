package dev.pulse.forecast;

/**
 * Forecast error measures. Report more than one: each has a blind spot.
 * <ul>
 *   <li>MAE: average absolute error, in the data's own units ("off by 1.8 orders per hour").</li>
 *   <li>RMSE: like MAE but punishes big misses more.</li>
 *   <li>MAPE: average percentage error. Easy to read, but undefined when the actual value is 0,
 *       so zero actuals are skipped and the count of skipped points is reported.</li>
 * </ul>
 */
public final class Accuracy {
    private Accuracy() {}

    /** Accumulates errors over many forecasts. */
    public static final class Accumulator {
        private double absSum, sqSum, pctSum;
        private long n, pctN, skippedZeros;

        public void add(double actual, double predicted) {
            double e = actual - predicted;
            absSum += Math.abs(e);
            sqSum += e * e;
            n++;
            if (actual != 0) {
                pctSum += Math.abs(e / actual);
                pctN++;
            } else {
                skippedZeros++;
            }
        }

        public double mae() { return n == 0 ? Double.NaN : absSum / n; }
        public double rmse() { return n == 0 ? Double.NaN : Math.sqrt(sqSum / n); }
        public double mape() { return pctN == 0 ? Double.NaN : 100 * pctSum / pctN; }
        public long count() { return n; }
        public long skippedZeros() { return skippedZeros; }
    }
}
