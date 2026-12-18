package dev.pulse.query;

/**
 * The parsed form of a query (its abstract syntax tree). A sealed interface means the
 * compiler knows every kind of query, so a {@code switch} over them must handle all three.
 */
public sealed interface Query permits Query.Select, Query.Forecast, Query.ShowSeries {

    /** Which series this query reads, possibly a glob like {@code zone_*}. */
    String seriesPattern();

    /**
     * {@code SELECT [fn(]field[)] FROM series [WHERE time ...] [GROUP BY interval] [LIMIT n]}
     *
     * @param agg        null for raw points
     * @param groupByMs  0 for a single aggregate over the whole range
     */
    record Select(Aggregation agg, String field, String seriesPattern, TimeRange range,
                  long groupByMs, int limit) implements Query {}

    /**
     * {@code FORECAST [fn(]field[)] FROM series NEXT horizon [STEP s] [SEASON p] [TRAINING t] [MODEL m] [AS OF time]}
     *
     * <p>The history [asOf - training, asOf) is downsampled to one value per step using
     * {@code agg}, a model is fitted, and {@code horizon / step} future values are predicted.
     */
    record Forecast(Aggregation agg, String field, String seriesPattern, long horizonMs, long stepMs,
                    long seasonMs, long trainingMs, long asOf, String model) implements Query {

        public int horizonSteps() { return (int) Math.max(1, horizonMs / stepMs); }
        public int seasonSteps() { return (int) (seasonMs / stepMs); }
        public int trainingSteps() { return (int) (trainingMs / stepMs); }
        /** History ends at a step boundary so every bucket is complete. */
        public long alignedEnd() { return Math.floorDiv(asOf, stepMs) * stepMs; }
    }

    /** {@code SHOW SERIES [FROM pattern]}: lists the series (and fields) that exist. */
    record ShowSeries(String seriesPattern) implements Query {}

    /** Half-open time range [from, to) in epoch milliseconds. */
    record TimeRange(long from, long to) {
        public static final TimeRange ALL = new TimeRange(0, Long.MAX_VALUE);
    }
}
