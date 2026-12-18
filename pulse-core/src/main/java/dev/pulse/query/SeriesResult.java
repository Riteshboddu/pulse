package dev.pulse.query;

import java.util.List;

/**
 * Result of a SELECT for one key.
 *
 * @param scannedPoints raw points read to produce this result. The coordinator uses it to pick
 *                      the more complete answer when two replicas disagree (see the design doc).
 * @param rows          [time, value] pairs
 */
public record SeriesResult(String series, String field, String column, long scannedPoints, List<Row> rows) {
    public record Row(long time, double value) {}
}
