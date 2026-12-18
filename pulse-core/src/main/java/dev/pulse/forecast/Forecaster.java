package dev.pulse.forecast;

import java.util.Map;

/**
 * A forecasting method. Holt-Winters and the seasonal-naive baseline both implement it, so the
 * query engine and the backtest treat them the same way and comparisons are apples to apples.
 */
public interface Forecaster {

    String name();

    /**
     * Fits the model to a regularly spaced history.
     *
     * @param history one value per step, oldest first, no gaps
     * @param season  steps per seasonal cycle (24 for hourly data with a daily cycle)
     */
    Model fit(double[] history, int season);

    /** A fitted model. */
    interface Model {
        /** The next {@code horizon} values after the end of the history. */
        double[] predict(int horizon);

        /** Root-mean-square of the one-step-ahead errors on the history (how well it fits). */
        double fitRmse();

        /** Fitted parameters, for display. */
        Map<String, Double> params();
    }
}
