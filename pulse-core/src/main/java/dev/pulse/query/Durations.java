package dev.pulse.query;

/** Parses and formats durations like 500ms, 30s, 15m, 1h, 7d, 2w. */
public final class Durations {
    private Durations() {}

    public static long parse(String text, int pos) {
        int i = 0;
        while (i < text.length() && Character.isDigit(text.charAt(i))) i++;
        if (i == 0 || i == text.length()) throw new QueryException("bad duration '" + text + "'", pos);
        long n = Long.parseLong(text.substring(0, i));
        long unit = switch (text.substring(i).toLowerCase()) {
            case "ms" -> 1L;
            case "s" -> 1_000L;
            case "m" -> 60_000L;
            case "h" -> 3_600_000L;
            case "d" -> 86_400_000L;
            case "w" -> 7 * 86_400_000L;
            default -> throw new QueryException("unknown time unit in '" + text + "' (ms, s, m, h, d, w)", pos);
        };
        if (n <= 0) throw new QueryException("duration must be positive", pos);
        return n * unit;
    }

    public static long parse(String text) {
        return parse(text, -1);
    }
}
