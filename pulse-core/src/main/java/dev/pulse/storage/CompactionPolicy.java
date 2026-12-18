package dev.pulse.storage;

import java.util.List;

/**
 * Decides which SSTables to merge. An interface so strategies can be swapped and compared:
 * size-tiered (below), leveled (LevelDB/RocksDB) or time-window (Cassandra's TWCS, a natural
 * fit for time series) all fit behind it.
 */
public interface CompactionPolicy {
    /** Returns the tables to merge into one, or an empty list if nothing should be compacted now. */
    List<SSTableReader> pick(List<SSTableReader> tables);
}
