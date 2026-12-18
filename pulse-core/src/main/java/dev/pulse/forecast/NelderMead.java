package dev.pulse.forecast;

import java.util.Arrays;
import java.util.Comparator;
import java.util.function.ToDoubleFunction;

/**
 * Nelder-Mead simplex method: minimizes a function of n variables without derivatives.
 *
 * <p>Keep n+1 points (a "simplex": a triangle when n = 2, a tetrahedron when n = 3). Each
 * iteration replaces the worst point by trying, in order:
 * <ol>
 *   <li><b>reflect</b> it through the centroid of the others (move away from the bad region);</li>
 *   <li>if that is the new best, <b>expand</b> further in that direction;</li>
 *   <li>if it is still bad, <b>contract</b> back toward the centroid;</li>
 *   <li>if even that fails, <b>shrink</b> every point toward the best one.</li>
 * </ol>
 * It stops when the function values at the corners are within {@code tolerance} of each other.
 *
 * <p>Why this optimizer for Holt-Winters? The squared-error surface of (α, β, γ) is smooth
 * but nonlinear and non-convex, and its gradient is awkward to derive through the recursive
 * smoothing equations. Nelder-Mead needs only function values, costs one or two evaluations
 * per iteration, and works well in 3 dimensions. It can stop at a local minimum, so we
 * restart from several starting points and keep the best (see {@link HoltWinters}).
 *
 * <p>Cost: each iteration is O(n) function evaluations at worst (a shrink), usually 1 to 2.
 * One evaluation of the Holt-Winters error is O(length of the series).
 */
public final class NelderMead {
    private static final double REFLECT = 1.0, EXPAND = 2.0, CONTRACT = 0.5, SHRINK = 0.5;

    public record Result(double[] x, double value, int iterations, int evaluations) {}

    private NelderMead() {}

    public static Result minimize(ToDoubleFunction<double[]> f, double[] start, double step,
                                  int maxIterations, double tolerance) {
        int n = start.length;
        double[][] simplex = new double[n + 1][];
        double[] values = new double[n + 1];
        int evals = 0;
        simplex[0] = start.clone();
        for (int i = 0; i < n; i++) {                    // the other corners: one step along each axis
            double[] p = start.clone();
            p[i] += step;
            simplex[i + 1] = p;
        }
        for (int i = 0; i <= n; i++) { values[i] = f.applyAsDouble(simplex[i]); evals++; }

        int iter = 0;
        Integer[] order = new Integer[n + 1];
        for (; iter < maxIterations; iter++) {
            for (int i = 0; i <= n; i++) order[i] = i;
            final double[] v = values;
            Arrays.sort(order, Comparator.comparingDouble(i -> v[i]));
            int best = order[0], worst = order[n], secondWorst = order[n - 1];
            if (Math.abs(values[worst] - values[best]) <= tolerance * (Math.abs(values[best]) + 1e-12)) break;

            double[] centroid = new double[n];
            for (int i = 0; i <= n; i++) {
                if (i == worst) continue;
                for (int d = 0; d < n; d++) centroid[d] += simplex[i][d] / n;
            }
            double[] reflected = along(centroid, simplex[worst], -REFLECT);
            double fr = f.applyAsDouble(reflected); evals++;

            if (fr < values[best]) {
                double[] expanded = along(centroid, simplex[worst], -EXPAND);
                double fe = f.applyAsDouble(expanded); evals++;
                if (fe < fr) { simplex[worst] = expanded; values[worst] = fe; }
                else { simplex[worst] = reflected; values[worst] = fr; }
            } else if (fr < values[secondWorst]) {
                simplex[worst] = reflected; values[worst] = fr;
            } else {
                // Contract: toward the reflected point if it beat the worst, otherwise toward the worst.
                boolean outside = fr < values[worst];
                double[] contracted = along(centroid, outside ? reflected : simplex[worst], CONTRACT);
                double fc = f.applyAsDouble(contracted); evals++;
                if (fc < Math.min(fr, values[worst])) {
                    simplex[worst] = contracted; values[worst] = fc;
                } else {
                    for (int i = 0; i <= n; i++) {           // shrink everything toward the best point
                        if (i == best) continue;
                        simplex[i] = along(simplex[best], simplex[i], SHRINK);
                        values[i] = f.applyAsDouble(simplex[i]); evals++;
                    }
                }
            }
        }
        int best = 0;
        for (int i = 1; i <= n; i++) if (values[i] < values[best]) best = i;
        return new Result(simplex[best], values[best], iter, evals);
    }

    /** centroid + t · (p − centroid). t = -1 reflects p through the centroid; t = 0.5 is halfway. */
    private static double[] along(double[] centroid, double[] p, double t) {
        double[] out = new double[centroid.length];
        for (int d = 0; d < out.length; d++) out[d] = centroid[d] + t * (p[d] - centroid[d]);
        return out;
    }
}
