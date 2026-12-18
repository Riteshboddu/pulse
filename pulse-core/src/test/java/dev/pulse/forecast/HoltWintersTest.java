package dev.pulse.forecast;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class HoltWintersTest {

    @Test
    void nelderMeadFindsTheRosenbrockMinimum() {
        // The classic hard test: a curved, narrow valley with its minimum at (1, 1).
        NelderMead.Result r = NelderMead.minimize(
                x -> 100 * Math.pow(x[1] - x[0] * x[0], 2) + Math.pow(1 - x[0], 2),
                new double[]{-1.2, 1.0}, 0.5, 5000, 1e-14);
        assertThat(r.x()[0]).isCloseTo(1.0, within(1e-3));
        assertThat(r.x()[1]).isCloseTo(1.0, within(1e-3));
    }

    @Test
    void tracksTrendAndSeasonality() {
        int m = 24;
        double[] y = new double[m * 10];
        for (int t = 0; t < y.length; t++) y[t] = 50 + 0.1 * t + 8 * Math.sin(2 * Math.PI * t / m);
        Forecaster.Model model = new HoltWinters().fit(y, m);
        double[] pred = model.predict(m);
        for (int h = 0; h < m; h++) {
            int t = y.length + h;
            assertThat(pred[h]).isCloseTo(50 + 0.1 * t + 8 * Math.sin(2 * Math.PI * t / m), within(1.0));
        }
        assertThat(model.params().get("alpha")).isBetween(0.0, 1.0);
    }

    @Test
    void beatsTheSeasonalNaiveBaselineOnNoisyData() {
        // Noise averages out in Holt-Winters' smoothed seasonal profile but is copied verbatim by naive.
        Random r = new Random(7);
        int m = 24, weeks = 4;
        double[] y = new double[m * 7 * weeks];
        for (int t = 0; t < y.length; t++) y[t] = 20 + 6 * Math.sin(2 * Math.PI * t / m) + r.nextGaussian() * 2;
        int train = y.length - m;
        double[] history = java.util.Arrays.copyOf(y, train);
        Accuracy.Accumulator hw = new Accuracy.Accumulator(), naive = new Accuracy.Accumulator();
        double[] p1 = new HoltWinters().fit(history, m).predict(m);
        double[] p2 = new SeasonalNaive().fit(history, m).predict(m);
        for (int h = 0; h < m; h++) {
            hw.add(y[train + h], p1[h]);
            naive.add(y[train + h], p2[h]);
        }
        assertThat(hw.mae()).isLessThan(naive.mae());
    }

    @Test
    void refusesTooLittleHistory() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new HoltWinters().fit(new double[30], 24))
                .hasMessageContaining("at least 2 seasons");
    }
}
