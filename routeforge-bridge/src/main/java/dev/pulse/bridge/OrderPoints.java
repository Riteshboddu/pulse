package dev.pulse.bridge;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.UUID;

/**
 * Turns one RouteForge {@code OrderCreated} event into one Pulse line:
 * <pre>
 *   zone_tdr1q orders=1 1765980123417
 * </pre>
 * Then {@code SELECT sum(orders) ... GROUP BY 15m} is "orders per zone per 15 minutes".
 *
 * <p><b>Why this makes the bridge exactly-once in effect.</b> Kafka delivers at least once: after
 * a crash the bridge re-reads events it may already have written. Pulse writes are upserts on
 * (series, field, timestamp), so writing the same order twice must produce the same key. We
 * derive the timestamp from the order itself: its creation second plus a millisecond offset
 * taken from a hash of the order id. Re-delivery gives the identical point (no double count);
 * two different orders in the same zone and second almost always get different offsets (a
 * collision needs the same zone, same second and same 1-in-1000 offset). The shift is under a
 * second, which does not matter for 15-minute buckets.
 */
public final class OrderPoints {
    private OrderPoints() {}

    public record OrderPoint(String series, long timestamp) {
        public String line() {
            return series + " orders=1 " + timestamp;
        }
    }

    public static OrderPoint fromEvent(JsonNode event) {
        String zone = event.get("zone").asText();
        long created = Instant.parse(event.get("createdAt").asText()).toEpochMilli();
        UUID id = UUID.fromString(event.get("orderId").asText());
        return of(zone, created, id);
    }

    public static OrderPoint of(String zone, long createdMs, UUID orderId) {
        long second = Math.floorDiv(createdMs, 1000) * 1000;
        long offset = Math.floorMod(orderId.getLeastSignificantBits() ^ orderId.getMostSignificantBits(), 1000L);
        return new OrderPoint(seriesFor(zone), second + offset);
    }

    public static String seriesFor(String zone) {
        return "zone_" + zone;
    }
}
