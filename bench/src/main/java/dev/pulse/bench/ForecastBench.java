package dev.pulse.bench;

import dev.pulse.forecast.Accuracy;
import dev.pulse.forecast.Forecaster;
import dev.pulse.forecast.HoltWinters;
import dev.pulse.forecast.SeasonalNaive;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

/**
 * Forecast accuracy, rolling-origin backtest on seeded SYNTHETIC zone demand.
 *
 * <pre>
 *   ./gradlew :bench:forecast
 *   ./gradlew :bench:forecast -Pargs="--zones 100 --seed 2 --noise 1.0"
 * </pre>
 *
 * Data: hourly order counts per zone for 8 weeks with a lunch and a dinner peak, busier
 * weekends, slow growth, and Poisson noise. Backtest: at midnight on each of the last 14 days,
 * fit on the previous 28 days and forecast the next 24 hours, then compare with what happened.
 *
 * Every model sees exactly the same history and is scored on exactly the same hours.
 * The baselines are "same hour yesterday" and "same hour last week". Quote the result as
 * "on synthetic data" unless you re-run it on real data.
 */
public final class ForecastBench {
    private static final int HOURS_PER_WEEK = 168;

    public static void main(String[] args) {
        Args a = new Args(args);
        int zones = a.integer("zones", 50);
        int weeks = a.integer("weeks", 8);
        int trainDays = a.integer("train-days", 28);
        int testDays = a.integer("test-days", 14);
        long seed = a.lng("seed", 1);
        double noise = Double.parseDouble(a.str("noise", "1.0"));   // 1.0 = Poisson; >1 adds extra variance

        double[][] demand = synthetic(zones, weeks, seed, noise);
        int n = demand[0].length;
        Map<String, Forecaster> models = new LinkedHashMap<>();
        Map<String, Integer> seasons = new LinkedHashMap<>();
        models.put("naive, same hour yesterday", new SeasonalNaive()); seasons.put("naive, same hour yesterday", 24);
        models.put("naive, same hour last week", new SeasonalNaive()); seasons.put("naive, same hour last week", HOURS_PER_WEEK);
        models.put("holt-winters, daily season", new HoltWinters()); seasons.put("holt-winters, daily season", 24);
        models.put("holt-winters, weekly season", new HoltWinters()); seasons.put("holt-winters, weekly season", HOURS_PER_WEEK);

        System.out.printf("Forecast backtest on SYNTHETIC demand: %d zones, %d weeks hourly, seed %d, noise x%.1f%n", zones, weeks, seed, noise);
        System.out.printf("%d origins (midnight of each of the last %d days) x 24 h horizon, %d days of training each%n%n", testDays, testDays, trainDays);
        System.out.printf("  %-30s %8s %8s %9s %12s%n", "model", "MAE", "RMSE", "MAPE %", "fit ms/series");

        Map<String, Accuracy.Accumulator> acc = new LinkedHashMap<>();
        for (Map.Entry<String, Forecaster> m : models.entrySet()) {
            Accuracy.Accumulator ac = new Accuracy.Accumulator();
            long fitNanos = 0;
            int fits = 0;
            for (int d = testDays; d >= 1; d--) {
                int origin = n - d * 24;
                for (int z = 0; z < zones; z++) {
                    double[] history = Arrays.copyOfRange(demand[z], origin - trainDays * 24, origin);
                    long t0 = System.nanoTime();
                    double[] pred = m.getValue().fit(history, seasons.get(m.getKey())).predict(24);
                    fitNanos += System.nanoTime() - t0;
                    fits++;
                    for (int h = 0; h < 24; h++) ac.add(demand[z][origin + h], Math.max(0, pred[h]));
                }
            }
            acc.put(m.getKey(), ac);
            double fitMs = fitNanos / 1e6 / fits;
            System.out.printf("  %-30s %8.3f %8.3f %9.2f %12.2f%n", m.getKey(), ac.mae(), ac.rmse(), ac.mape(), fitMs);
            Results.append("forecast.csv", "model,zones,seed,noise,mae,rmse,mape,fit_ms",
                    "\"" + m.getKey() + "\"," + zones + "," + seed + "," + noise + "," + ac.mae() + "," + ac.rmse() + "," + ac.mape() + "," + fitMs);
        }
        Accuracy.Accumulator base = acc.get("naive, same hour last week");
        System.out.println();
        for (String m : acc.keySet()) {
            if (!m.startsWith("holt")) continue;
            System.out.printf("  %s vs same-hour-last-week: MAE %+.1f%%, MAPE %+.1f%% (negative = better)%n", m,
                    100 * (acc.get(m).mae() / base.mae() - 1), 100 * (acc.get(m).mape() / base.mape() - 1));
        }
        System.out.printf("  (MAPE skips hours with 0 actual orders: %d of %d)%n", base.skippedZeros(), base.count());
    }

    /** Hourly counts: base x daily profile x weekday factor x growth, then Poisson noise. */
    static double[][] synthetic(int zones, int weeks, long seed, double noise) {
        Random r = new Random(seed);
        int n = weeks * HOURS_PER_WEEK;
        double[] weekday = {1.0, 0.95, 0.95, 1.0, 1.1, 1.35, 1.25};
        double[][] out = new double[zones][n];
        for (int z = 0; z < zones; z++) {
            double base = 3 + r.nextDouble() * 12;
            double lunch = 0.8 + r.nextDouble(), dinner = 1.0 + r.nextDouble();
            double growthPerWeek = r.nextDouble() * 0.01;
            for (int t = 0; t < n; t++) {
                int hour = t % 24, day = (t / 24) % 7;
                double profile = 0.25 + lunch * bump(hour, 13, 1.5) + dinner * bump(hour, 20, 1.8) + 0.3 * bump(hour, 9, 2);
                double mean = base * profile * weekday[day] * (1 + growthPerWeek * t / HOURS_PER_WEEK);
                double lambda = Math.max(0.01, mean * (noise > 1 ? Math.exp(r.nextGaussian() * Math.sqrt(noise - 1) * 0.3) : 1));
                out[z][t] = poisson(r, lambda);
            }
        }
        return out;
    }

    private static double bump(int hour, double center, double width) {
        double d = hour - center;
        return Math.exp(-d * d / (2 * width * width));
    }

    /** Knuth's method for small means, normal approximation for large ones. */
    private static int poisson(Random r, double lambda) {
        if (lambda > 30) return Math.max(0, (int) Math.round(lambda + Math.sqrt(lambda) * r.nextGaussian()));
        double l = Math.exp(-lambda), p = 1;
        int k = 0;
        do { k++; p *= r.nextDouble(); } while (p > l);
        return k - 1;
    }
}
