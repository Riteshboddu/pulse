package dev.pulse.bench;

import java.util.HashMap;
import java.util.Map;

/** Tiny "--name value" parser shared by the benchmarks. */
final class Args {
    private final Map<String, String> values = new HashMap<>();

    Args(String[] args) {
        for (int i = 0; i < args.length; i++) {
            if (!args[i].startsWith("--")) throw new IllegalArgumentException("unexpected argument " + args[i]);
            String key = args[i].substring(2);
            boolean hasValue = i + 1 < args.length && !args[i + 1].startsWith("--");
            values.put(key, hasValue ? args[++i] : "true");
        }
    }

    String str(String k, String def) { return values.getOrDefault(k, def); }
    int integer(String k, int def) { return Integer.parseInt(values.getOrDefault(k, String.valueOf(def))); }
    long lng(String k, long def) { return Long.parseLong(values.getOrDefault(k, String.valueOf(def))); }
    boolean flag(String k, boolean def) { return Boolean.parseBoolean(values.getOrDefault(k, String.valueOf(def))); }
}
