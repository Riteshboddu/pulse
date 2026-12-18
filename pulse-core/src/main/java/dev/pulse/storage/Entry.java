package dev.pulse.storage;

/** A full (key, timestamp, value) triple, used when flushing and compacting. */
public record Entry(String key, long timestamp, double value) {}
