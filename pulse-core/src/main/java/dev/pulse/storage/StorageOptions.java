package dev.pulse.storage;

/**
 * Tuning knobs for one storage engine. Defaults are sensible for a laptop; the benchmarks
 * flip individual switches (Bloom filters, the sparse index, fsync) to measure what each one buys.
 *
 * @param memtableBytes     flush the memtable to an SSTable once it holds about this many bytes
 * @param blockSize         points per SSTable block (one sparse-index entry per block)
 * @param syncMode          fsync the WAL before acknowledging (ALWAYS) or not (NONE)
 * @param useBloom          consult Bloom filters before reading a file
 * @param useIndex          use the sparse index; false means scan every block of every file
 * @param compaction        run background compaction
 * @param compactionMin     merge a tier once it has this many files
 * @param compactionMax     merge at most this many files at once
 * @param maxImmutable      frozen memtables waiting to flush before writers are made to wait (backpressure)
 */
public record StorageOptions(long memtableBytes, int blockSize, WriteAheadLog.SyncMode syncMode,
                             boolean useBloom, boolean useIndex, boolean compaction,
                             int compactionMin, int compactionMax, int maxImmutable) {

    public static StorageOptions defaults() {
        return new StorageOptions(8L << 20, 1024, WriteAheadLog.SyncMode.ALWAYS, true, true, true, 4, 8, 2);
    }

    public StorageOptions withMemtableBytes(long v) { return new StorageOptions(v, blockSize, syncMode, useBloom, useIndex, compaction, compactionMin, compactionMax, maxImmutable); }
    public StorageOptions withBlockSize(int v) { return new StorageOptions(memtableBytes, v, syncMode, useBloom, useIndex, compaction, compactionMin, compactionMax, maxImmutable); }
    public StorageOptions withSyncMode(WriteAheadLog.SyncMode v) { return new StorageOptions(memtableBytes, blockSize, v, useBloom, useIndex, compaction, compactionMin, compactionMax, maxImmutable); }
    public StorageOptions withBloom(boolean v) { return new StorageOptions(memtableBytes, blockSize, syncMode, v, useIndex, compaction, compactionMin, compactionMax, maxImmutable); }
    public StorageOptions withIndex(boolean v) { return new StorageOptions(memtableBytes, blockSize, syncMode, useBloom, v, compaction, compactionMin, compactionMax, maxImmutable); }
    public StorageOptions withCompaction(boolean v) { return new StorageOptions(memtableBytes, blockSize, syncMode, useBloom, useIndex, v, compactionMin, compactionMax, maxImmutable); }
}
