package dev.pulse.storage;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Recent writes, kept sorted in memory until there are enough of them to write one sorted
 * file (an SSTable) to disk. Every write here was first appended to the write-ahead log, so
 * losing this memory in a crash loses nothing: the log is replayed on restart.
 *
 * <p>Not thread-safe; {@link StorageEngine} holds a lock around it.
 */
public final class MemTable {
    /** Rough per-entry memory cost: key reference, boxed Double, skip-list node and arrays. */
    private static final int ENTRY_OVERHEAD = 96;

    private final SkipList<InternalKey, Double> map = new SkipList<>(InternalKey.ORDER);
    private final Set<String> keys = new TreeSet<>();
    private long approxBytes;

    public void put(String key, long ts, double value) {
        if (map.put(new InternalKey(key, ts), value) == null) {
            approxBytes += ENTRY_OVERHEAD + 2L * key.length();
            keys.add(key);
        }
    }

    public long approxBytes() {
        return approxBytes;
    }

    public int size() {
        return map.size();
    }

    public boolean isEmpty() {
        return map.size() == 0;
    }

    public Set<String> keys() {
        return keys;
    }

    /** Points of one key with from <= ts < to, in time order. O(log n + k). */
    public void scan(String key, long from, long to, List<Sample> out) {
        Iterator<Map.Entry<InternalKey, Double>> it = map.iteratorFrom(new InternalKey(key, from));
        while (it.hasNext()) {
            Map.Entry<InternalKey, Double> e = it.next();
            if (!e.getKey().key().equals(key) || e.getKey().timestamp() >= to) break;
            out.add(new Sample(e.getKey().timestamp(), e.getValue()));
        }
    }

    /** Every entry in sorted order, used when flushing to an SSTable. */
    public List<Entry> sortedEntries() {
        List<Entry> out = new ArrayList<>(map.size());
        for (Map.Entry<InternalKey, Double> e : map) {
            out.add(new Entry(e.getKey().key(), e.getKey().timestamp(), e.getValue()));
        }
        return out;
    }
}
