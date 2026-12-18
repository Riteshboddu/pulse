package dev.pulse.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.pulse.query.ForecastResult;
import dev.pulse.query.SeriesResult;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * JSON for results, both for clients and between nodes. Rows are written as [time, value]
 * arrays rather than objects: a 7-day raw query is then about half the bytes.
 */
public final class Json {
    public static final ObjectMapper MAPPER = new ObjectMapper();

    private Json() {}

    public static ObjectNode object() {
        return MAPPER.createObjectNode();
    }

    public static ObjectNode toJson(SeriesResult r) {
        ObjectNode o = object();
        o.put("series", r.series());
        o.put("field", r.field());
        o.put("column", r.column());
        o.put("points_scanned", r.scannedPoints());
        o.set("rows", rows(r.rows()));
        return o;
    }

    public static SeriesResult seriesResult(JsonNode o) {
        return new SeriesResult(o.get("series").asText(), o.get("field").asText(), o.get("column").asText(),
                o.get("points_scanned").asLong(), rows(o.get("rows")));
    }

    public static ObjectNode toJson(ForecastResult r) {
        ObjectNode o = object();
        o.put("series", r.series());
        o.put("field", r.field());
        o.put("model", r.model());
        if (r.params() != null) {
            ObjectNode p = o.putObject("params");
            r.params().forEach((k, v) -> p.put(k, v));
        }
        o.put("history_steps", r.historySteps());
        putNumber(o, "fit_rmse", r.fitRmse());
        o.put("fit_ms", r.fitMillis());
        o.set("forecast", rows(r.forecast()));
        if (r.error() != null) o.put("error", r.error());
        return o;
    }

    public static ForecastResult forecastResult(JsonNode o) {
        Map<String, Double> params = null;
        if (o.has("params")) {
            params = new LinkedHashMap<>();
            Map<String, Double> p = params;
            o.get("params").fields().forEachRemaining(e -> p.put(e.getKey(), e.getValue().asDouble()));
        }
        return new ForecastResult(o.get("series").asText(), o.get("field").asText(), o.get("model").asText(), params,
                o.get("history_steps").asInt(), o.path("fit_rmse").isNull() ? Double.NaN : o.path("fit_rmse").asDouble(Double.NaN),
                o.get("fit_ms").asLong(), rows(o.get("forecast")), o.has("error") ? o.get("error").asText() : null);
    }

    public static ArrayNode rows(List<SeriesResult.Row> rows) {
        ArrayNode a = MAPPER.createArrayNode();
        for (SeriesResult.Row r : rows) {
            ArrayNode pair = a.addArray();
            pair.add(r.time());
            if (Double.isFinite(r.value())) pair.add(r.value());
            else pair.addNull();
        }
        return a;
    }

    public static List<SeriesResult.Row> rows(JsonNode a) {
        List<SeriesResult.Row> out = new ArrayList<>(a.size());
        for (JsonNode pair : a) out.add(new SeriesResult.Row(pair.get(0).asLong(), pair.get(1).isNull() ? Double.NaN : pair.get(1).asDouble()));
        return out;
    }

    /** JSON has no NaN; write null instead. */
    public static void putNumber(ObjectNode o, String field, double v) {
        if (Double.isFinite(v)) o.put(field, v);
        else o.putNull(field);
    }
}
