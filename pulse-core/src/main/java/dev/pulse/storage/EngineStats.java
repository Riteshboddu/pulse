package dev.pulse.storage;

/** A snapshot of engine counters, exported on /metrics and printed by the benchmarks. */
public record EngineStats(
        long memtablePoints,
        long memtableBytes,
        int immutableMemtables,
        int sstables,
        long sstableBytes,
        long sstablePoints,
        long walBytes,
        long pointsWritten,
        long walSyncs,
        long flushes,
        long compactions,
        long compactionBytesWritten,
        long blocksRead,
        long bloomSkips,
        long recoveredRecords,
        long tornTails) {}
