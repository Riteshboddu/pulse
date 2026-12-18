package dev.pulse.forecast;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Additive Holt-Winters ("triple exponential smoothing"): level + trend + seasonality.
 *
 * <p>The model keeps three running estimates and updates them at every step t:
 * <pre>
 *   level     ℓ_t = α (y_t − s_{t−m}) + (1 − α)(ℓ_{t−1} + b_{t−1})
 *   trend     b_t = β (ℓ_t − ℓ_{t−1}) + (1 − β) b_{t−1}
 *   season    s_t = γ (y_t − ℓ_t)     + (1 − γ) s_{t−m}
 *   forecast  ŷ_{t+h} = ℓ_t + h·b_t + s_{t+h−m·(⌊(h−1)/m⌋+1)}
 * </pre>
 * m is the season length in steps. α, β, γ in (0, 1) say how fast each estimate forgets the
 * past: near 1 reacts quickly to new data, near 0 averages over a long history. From a
 * signal-processing view, each line is a first-order IIR low-pass filter.
 *
 * <p><b>Fitting is a nonlinear optimization problem.</b> We choose (α, β, γ) to minimize the
 * sum of squared one-step-ahead errors over the history:
 * <pre>
 *   minimize  SSE(α, β, γ) = Σ_t (y_t − ŷ_{t|t−1})²    subject to 0 < α, β, γ < 1
 * </pre>
 * SSE is a nonlinear, non-convex function of the parameters (they multiply each other through
 * the recursion). We remove the bounds with a change of variables, α = sigmoid(u), and run
 * {@link NelderMead} on the unconstrained u from several starting points, keeping the best.
 *
 * <p>Initialization (classical): ℓ_0 = mean of the first season, b_0 = (mean of the second
 * season − mean of the first) / m, s_i = y_i − ℓ_0. So the model needs at least 2 seasons.
 *
 * <p>Cost: one SSE evaluation is O(n); a fit is O(restarts × iterations × n), about
 * 4 × 300 × 672 ≈ 800k multiply-adds for 4 weeks of hourly data. Milliseconds per series, which
 * is why fitting thousands of series is worth spreading across nodes.
 */
public final class HoltWinters implements Forecaster {

    private static final double[][] STARTS = {      // (α, β, γ) starting guesses
            {0.3, 0.05, 0.1}, {0.1, 0.01, 0.3}, {0.6, 0.1, 0.05}, {0.05, 0.001, 0.05}};

    private final int maxIterations;

    public HoltWinters() {
        this(300);
    }

    public HoltWinters(int maxIterations) {
        this.maxIterations = maxIterations;
    }

    @Override
    public String name() {
        return "holt_winters";
    }

    @Override
    public Model fit(double[] y, int m) {
        if (m < 2) throw new IllegalArgumentException("season must be at least 2 steps");
        if (y.length < 2 * m) {
            throw new IllegalArgumentException("Holt-Winters needs at least 2 seasons of history (" + 2 * m + " steps), got " + y.length);
        }
        NelderMead.Result best = null;
        int evals = 0;
        for (double[] s : STARTS) {
            double[] u = {logit(s[0]), logit(s[1]), logit(s[2])};
            NelderMead.Result r = NelderMead.minimize(
                    v -> run(y, m, sigmoid(v[0]), sigmoid(v[1]), sigmoid(v[2]), null), u, 0.5, maxIterations, 1e-9);
            evals += r.evaluations();
            if (best == null || r.value() < best.value()) best = r;
        }
        double a = sigmoid(best.x()[0]), b = sigmoid(best.x()[1]), g = sigmoid(best.x()[2]);
        State state = new State();
        double sse = run(y, m, a, b, g, state);
        int residuals = y.length - m;
        double rmse = Math.sqrt(sse / residuals);
        int totalEvals = evals;
        return new Model() {
            @Override public double[] predict(int h) {
                double[] out = new double[h];
                for (int i = 1; i <= h; i++) {
                    double seasonal = state.season[Math.floorMod(state.t + i - 1, m)];
                    out[i - 1] = state.level + i * state.trend + seasonal;
                }
                return out;
            }
            @Override public double fitRmse() { return rmse; }
            @Override public Map<String, Double> params() {
                Map<String, Double> p = new LinkedHashMap<>();
                p.put("alpha", a);
                p.put("beta", b);
                p.put("gamma", g);
                p.put("evaluations", (double) totalEvals);
                return p;
            }
        };
    }

    /** Final smoothing state after the last observation. season[] is indexed by t mod m. */
    private static final class State {
        double level, trend;
        double[] season;
        int t;   // number of observations consumed
    }

    /**
     * Runs the smoothing recursion over the whole history and returns the sum of squared
     * one-step-ahead errors. If {@code out} is non-null, stores the final state there.
     */
    static double run(double[] y, int m, double alpha, double beta, double gamma, State out) {
        double mean1 = 0, mean2 = 0;
        for (int i = 0; i < m; i++) { mean1 += y[i]; mean2 += y[m + i]; }
        mean1 /= m;
        mean2 /= m;
        double level = mean1;
        double trend = (mean2 - mean1) / m;
        double[] season = new double[m];
        for (int i = 0; i < m; i++) season[i] = y[i] - mean1;

        double sse = 0;
        for (int t = m; t < y.length; t++) {
            int si = t % m;                                   // s_{t−m} lives in the same slot as s_t
            double forecast = level + trend + season[si];
            double err = y[t] - forecast;
            sse += err * err;
            double prevLevel = level;
            level = alpha * (y[t] - season[si]) + (1 - alpha) * (level + trend);
            trend = beta * (level - prevLevel) + (1 - beta) * trend;
            season[si] = gamma * (y[t] - level) + (1 - gamma) * season[si];
        }
        if (out != null) {
            out.level = level;
            out.trend = trend;
            out.season = season;
            out.t = y.length;
        }
        return sse;
    }

    static double sigmoid(double x) {
        return 1 / (1 + Math.exp(-x));
    }

    static double logit(double p) {
        return Math.log(p / (1 - p));
    }
}
