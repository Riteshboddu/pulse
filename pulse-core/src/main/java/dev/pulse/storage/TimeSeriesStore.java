package dev.pulse.storage;

import java.io.Closeable;
import java.io.IOException;
import java.util.List;
import java.util.Set;

/**
 * What the query layer and the server need from storage. {@link StorageEngine} is the real
 * implementation; tests and experiments can plug in another (for example an in-memory map)
 * without touching the query engine. This is the "depend on an interface" part of OO design.
 */
public interface TimeSeriesStore extends Closeable {

    /** Durably stores the points (per the sync mode) before returning. */
    void write(List<Point> points) throws IOException;

    /** Points of one key with from <= timestamp < to, in time order, newest value per timestamp. */
    List<Sample> scan(String key, long from, long to) throws IOException;

    /** Every key ("series|field") that has data. */
    Set<String> keys();

    EngineStats stats();
}
