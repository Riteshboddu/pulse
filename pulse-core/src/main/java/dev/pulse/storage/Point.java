package dev.pulse.storage;

/**
 * One measurement: "series zone_42 had field orders = 3.0 at time t".
 *
 * <p>Data model (the same idea as InfluxDB or Prometheus, simplified):
 * <ul>
 *   <li><b>series</b>: what is being measured, for example {@code zone_tdr1q}. Sharding is by
 *       series, so every field of one series lives on the same nodes.</li>
 *   <li><b>field</b>: which number, for example {@code orders} or {@code latency_ms}.</li>
 *   <li><b>timestamp</b>: milliseconds since 1970 (UTC).</li>
 *   <li><b>value</b>: a double.</li>
 * </ul>
 * Writing the same (series, field, timestamp) twice keeps the newer value. That makes every
 * write an idempotent "upsert", which is what lets clients retry safely.
 */
public record Point(String series, String field, long timestamp, double value) {

    public Point {
        SeriesKey.validateName(series);
        SeriesKey.validateName(field);
    }

    /** The storage key "series|field" that the engine sorts by. */
    public String key() {
        return SeriesKey.of(series, field);
    }
}
