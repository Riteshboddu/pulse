package dev.pulse.server;

import dev.pulse.storage.Entry;
import dev.pulse.storage.Point;
import dev.pulse.storage.SeriesKey;

import java.util.ArrayList;
import java.util.List;

/**
 * The write format, one point (or several fields of one series) per line:
 * <pre>
 *   zone_tdr1q orders=3 1765980000000
 *   server_a cpu=0.71,mem=0.42            (no timestamp: the receiving node's clock)
 *   # comments and blank lines are ignored
 * </pre>
 * Text is easy to produce from any language and to debug with curl. A binary protocol would be
 * faster to parse; the write benchmark shows how much that would matter.
 */
public final class LineProtocol {
    private LineProtocol() {}

    public static List<Point> parse(String body, long defaultTimestamp) {
        List<Point> out = new ArrayList<>();
        int lineNo = 0;
        for (String raw : body.split("\n")) {
            lineNo++;
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] parts = line.split("\\s+");
            if (parts.length < 2 || parts.length > 3) {
                throw new IllegalArgumentException("line " + lineNo + ": expected 'series field=value[,field=value] [timestamp_ms]'");
            }
            long ts;
            try {
                ts = parts.length == 3 ? Long.parseLong(parts[2]) : defaultTimestamp;
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("line " + lineNo + ": bad timestamp '" + parts[2] + "' (epoch milliseconds)");
            }
            for (String fv : parts[1].split(",")) {
                int eq = fv.indexOf('=');
                if (eq <= 0) throw new IllegalArgumentException("line " + lineNo + ": expected field=value, got '" + fv + "'");
                double v;
                try {
                    v = Double.parseDouble(fv.substring(eq + 1));
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("line " + lineNo + ": bad number in '" + fv + "'");
                }
                if (Double.isNaN(v) || Double.isInfinite(v)) throw new IllegalArgumentException("line " + lineNo + ": value must be finite");
                try {
                    out.add(new Point(parts[0], fv.substring(0, eq), ts, v));
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("line " + lineNo + ": " + e.getMessage());
                }
            }
        }
        return out;
    }

    /** Internal format between nodes: always one field and an explicit timestamp per line. */
    public static String format(List<Entry> entries) {
        StringBuilder sb = new StringBuilder(entries.size() * 40);
        for (Entry e : entries) {
            sb.append(SeriesKey.series(e.key())).append(' ').append(SeriesKey.field(e.key())).append('=')
              .append(e.value()).append(' ').append(e.timestamp()).append('\n');
        }
        return sb.toString();
    }

    public static List<Entry> toEntries(List<Point> points) {
        List<Entry> out = new ArrayList<>(points.size());
        for (Point p : points) out.add(new Entry(p.key(), p.timestamp(), p.value()));
        return out;
    }
}
