package dev.pulse.storage;

import java.util.regex.Pattern;

/**
 * Helpers for the storage key {@code series|field}.
 *
 * <p>The engine sorts by (key, timestamp). Because the key starts with the series name, all
 * fields of a series sit next to each other on disk, and all points of one field are stored
 * contiguously in time order. A time-range query is then one seek plus a sequential read.
 */
public final class SeriesKey {
    /** Letters, digits, underscore, dot, colon and dash. No '|', so splitting is unambiguous. */
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.:\\-]{1,128}");

    private SeriesKey() {}

    public static String of(String series, String field) {
        return series + "|" + field;
    }

    public static String series(String key) {
        return key.substring(0, key.indexOf('|'));
    }

    public static String field(String key) {
        return key.substring(key.indexOf('|') + 1);
    }

    public static void validateName(String name) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("invalid name '" + name + "': use letters, digits, _ . : - (max 128)");
        }
    }

    /**
     * Glob match where '*' means "any characters". {@code zone_*} matches {@code zone_tdr1q}.
     * Hand-written because it is tiny and avoids regex-escaping surprises.
     */
    public static boolean globMatches(String pattern, String text) {
        int p = 0, t = 0, star = -1, mark = 0;
        while (t < text.length()) {
            if (p < pattern.length() && pattern.charAt(p) == text.charAt(t)) {
                p++; t++;
            } else if (p < pattern.length() && pattern.charAt(p) == '*') {
                star = p++; mark = t;          // remember where '*' started; first try matching nothing
            } else if (star >= 0) {
                p = star + 1; t = ++mark;      // backtrack: let '*' swallow one more character
            } else {
                return false;
            }
        }
        while (p < pattern.length() && pattern.charAt(p) == '*') p++;
        return p == pattern.length();
    }
}
