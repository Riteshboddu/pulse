package dev.pulse.query;

import dev.pulse.forecast.Forecaster;
import dev.pulse.forecast.HoltWinters;
import dev.pulse.forecast.SeasonalNaive;
import dev.pulse.storage.Sample;
import dev.pulse.storage.SeriesKey;
import dev.pulse.storage.TimeSeriesStore;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;

/**
 * Executes a parsed query against ONE node's local storage. The cluster layer decides which
 * node handles which series; this class does not know the cluster exists.
 */
public final class QueryExecutor {
    private final TimeSeriesStore store;

    public QueryExecutor(TimeSeriesStore store) {
        this.store = store;
    }

    /** Local series names matching a glob (for SHOW SERIES and wildcard queries). */
    public List<String> matchingSeries(String pattern, String field) {
        TreeSet<String> out = new TreeSet<>();
        for (String key : store.keys()) {
            String s = SeriesKey.series(key);
            if ((field == null || SeriesKey.field(key).equals(field)) && SeriesKey.globMatches(pattern, s)) out.add(s);
        }
        return new ArrayList<>(out);
    }

    /** Fields per local series, for SHOW SERIES. Returns "series|field" keys. */
    public List<String> matchingKeys(String pattern) {
        TreeSet<String> out = new TreeSet<>();
        for (String key : store.keys()) {
            if (SeriesKey.globMatches(pattern, SeriesKey.series(key))) out.add(key);
        }
        return new ArrayList<>(out);
    }

    /**
     * SELECT for one series. Without GROUP BY: one aggregate row (or the raw points).
     * With GROUP BY: one row per non-empty bucket. Buckets are aligned to multiples of the
     * interval since 1970, so "1h" buckets start on the hour in UTC.
     */
    public SeriesResult select(Query.Select q, String series) throws IOException {
        List<Sample> samples = store.scan(SeriesKey.of(series, q.field()), q.range().from(), q.range().to());
        List<SeriesResult.Row> rows = new ArrayList<>();
        if (q.agg() == null) {
            for (Sample s : samples) {
                if (rows.size() >= q.limit()) break;
                rows.add(new SeriesResult.Row(s.timestamp(), s.value()));
            }
            return new SeriesResult(series, q.field(), "value", samples.size(), rows);
        }
        double[] buf = new double[Math.max(1, samples.size())];
        if (q.groupByMs() == 0) {
            if (!samples.isEmpty()) {
                for (int i = 0; i < samples.size(); i++) buf[i] = samples.get(i).value();
                rows.add(new SeriesResult.Row(samples.get(0).timestamp(), q.agg().apply(buf, samples.size())));
            }
        } else {
            int i = 0;
            while (i < samples.size() && rows.size() < q.limit()) {     // samples are sorted: one pass, bucket by bucket
                long bucket = Math.floorDiv(samples.get(i).timestamp(), q.groupByMs()) * q.groupByMs();
                int n = 0;
                while (i < samples.size() && samples.get(i).timestamp() < bucket + q.groupByMs()) {
                    buf[n++] = samples.get(i++).value();
                }
                rows.add(new SeriesResult.Row(bucket, q.agg().apply(buf, n)));
            }
        }
        return new SeriesResult(series, q.field(), q.agg().label(), samples.size(), rows);
    }

    /** FORECAST for one series: downsample to a regular grid, fit the model, predict. */
    public ForecastResult forecast(Query.Forecast q, String series) throws IOException {
        long started = System.nanoTime();
        int n = q.trainingSteps();
        long end = q.alignedEnd();
        long start = end - (long) n * q.stepMs();
        Forecaster forecaster = q.model().equals("naive") ? new SeasonalNaive() : new HoltWinters();
        try {
            double[] history = regularize(store.scan(SeriesKey.of(series, q.field()), start, end), q.agg(), start, q.stepMs(), n);
            Forecaster.Model model = forecaster.fit(history, q.seasonSteps());
            double[] pred = model.predict(q.horizonSteps());
            List<SeriesResult.Row> rows = new ArrayList<>(pred.length);
            for (int i = 0; i < pred.length; i++) rows.add(new SeriesResult.Row(end + (long) i * q.stepMs(), pred[i]));
            return new ForecastResult(series, q.field(), forecaster.name(), model.params(), n, model.fitRmse(),
                    (System.nanoTime() - started) / 1_000_000, rows, null);
        } catch (IllegalArgumentException e) {
            return new ForecastResult(series, q.field(), forecaster.name(), null, n, Double.NaN,
                    (System.nanoTime() - started) / 1_000_000, List.of(), e.getMessage());
        }
    }

    /**
     * Turns irregular points into exactly {@code n} values, one per step, starting at {@code start}.
     * Empty buckets become 0 for count/sum (no orders means zero orders) and carry the previous
     * value forward for gauges such as avg (a missing temperature reading is not zero degrees).
     */
    static double[] regularize(List<Sample> samples, Aggregation agg, long start, long step, int n) {
        double[] out = new double[n];
        Arrays.fill(out, Double.NaN);
        double[] buf = new double[Math.max(1, samples.size())];
        int i = 0;
        while (i < samples.size()) {
            int b = (int) ((samples.get(i).timestamp() - start) / step);
            int k = 0;
            while (i < samples.size() && (samples.get(i).timestamp() - start) / step == b) buf[k++] = samples.get(i++).value();
            if (b >= 0 && b < n) out[b] = agg.apply(buf, k);
        }
        int firstReal = -1;
        for (int j = 0; j < n; j++) if (!Double.isNaN(out[j])) { firstReal = j; break; }
        if (firstReal < 0) throw new IllegalArgumentException("no data in the training window");
        for (int j = 0; j < n; j++) {
            if (!Double.isNaN(out[j])) continue;
            if (agg.emptyBucketIsZero()) out[j] = 0;
            else out[j] = j < firstReal ? out[firstReal] : out[j - 1];
        }
        return out;
    }
}
