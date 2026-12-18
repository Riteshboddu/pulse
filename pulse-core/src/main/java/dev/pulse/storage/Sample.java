package dev.pulse.storage;

/** A (timestamp, value) pair returned by a scan. */
public record Sample(long timestamp, double value) {}
