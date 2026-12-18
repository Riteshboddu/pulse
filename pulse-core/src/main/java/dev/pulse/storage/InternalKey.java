package dev.pulse.storage;

import java.util.Comparator;

/**
 * The sort key inside the engine: (series|field, timestamp). Sorting by key first, then time,
 * keeps each field's points contiguous and in time order.
 */
public record InternalKey(String key, long timestamp) {
    public static final Comparator<InternalKey> ORDER =
            Comparator.comparing(InternalKey::key).thenComparingLong(InternalKey::timestamp);
}
