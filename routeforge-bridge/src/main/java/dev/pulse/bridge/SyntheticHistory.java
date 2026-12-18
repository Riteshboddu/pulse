package dev.pulse.bridge;

import java.util.Random;
import java.util.UUID;

/**
 * DEMO ONLY. RouteForge's simulator creates orders at a constant rate and has only been
 * running for minutes, so there is no daily pattern to learn. With {@code BACKFILL_DAYS > 0}
 * the bridge writes N days of made-up order history for each zone the first time it sees
 * it, with a lunch and a dinner peak, so the forecast has something seasonal to fit.
 *
 * Never quote accuracy numbers from backfilled zones as real results; the bridge logs a
 * warning for every zone it backfills.
 */
final class SyntheticHistory {
    private SyntheticHistory() {}

    /** Line-protocol text: one point per synthetic order, for the {@code days} before {@code endMs}. */
    static String generate(String zone, int days, long endMs) {
        Random r = new Random(zone.hashCode());
        double base = 1 + r.nextDouble() * 3;                     // orders per hour off-peak
        StringBuilder sb = new StringBuilder();
        long startHour = Math.floorDiv(endMs, 3_600_000L) - days * 24L;
        for (long h = startHour; h < Math.floorDiv(endMs, 3_600_000L); h++) {
            int hourOfDay = (int) Math.floorMod(h, 24L);
            double peak = 2.5 * bump(hourOfDay, 13) + 3.5 * bump(hourOfDay, 20);
            int n = poisson(r, base * (0.3 + peak));
            for (int i = 0; i < n; i++) {
                long ts = h * 3_600_000L + r.nextInt(3_600_000);
                OrderPoints.OrderPoint p = OrderPoints.of(zone, ts, new UUID(r.nextLong(), r.nextLong()));
                sb.append(p.line()).append('\n');
            }
        }
        return sb.toString();
    }

    private static double bump(int hour, double center) {
        double d = hour - center;
        return Math.exp(-d * d / 4.5);
    }

    private static int poisson(Random r, double lambda) {
        double l = Math.exp(-lambda), p = 1;
        int k = 0;
        do { k++; p *= r.nextDouble(); } while (p > l);
        return k - 1;
    }
}
