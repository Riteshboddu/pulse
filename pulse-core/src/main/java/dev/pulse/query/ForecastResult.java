package dev.pulse.query;

import java.util.List;
import java.util.Map;

/**
 * Result of a FORECAST for one key.
 *
 * @param historySteps number of regular steps the model was fitted on
 * @param fitRmse      root-mean-square one-step-ahead error on the history
 * @param fitMillis    time spent fitting this series (the work spread across shards)
 * @param error        non-null if this series could not be forecast (e.g. not enough history)
 */
public record ForecastResult(String series, String field, String model, Map<String, Double> params,
                             int historySteps, double fitRmse, long fitMillis,
                             List<SeriesResult.Row> forecast, String error) {}
