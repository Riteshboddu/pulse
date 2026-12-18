package dev.pulse.query;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ParserTest {
    static final long NOW = 1_800_000_000_000L;
    static final long H = 3_600_000L, D = 24 * H;

    @Test
    void parsesTheExampleFromThePlan() {
        Query.Select q = (Query.Select) Parser.parse(
                "SELECT avg(orders) FROM zone_42 WHERE time > now() - 7d GROUP BY 1h", NOW);
        assertThat(q.agg().fn()).isEqualTo(Aggregation.Fn.AVG);
        assertThat(q.field()).isEqualTo("orders");
        assertThat(q.seriesPattern()).isEqualTo("zone_42");
        assertThat(q.range().from()).isEqualTo(NOW - 7 * D + 1);
        assertThat(q.range().to()).isEqualTo(Long.MAX_VALUE);
        assertThat(q.groupByMs()).isEqualTo(H);
    }

    @Test
    void parsesForecastWithOptions() {
        Query.Forecast q = (Query.Forecast) Parser.parse(
                "forecast sum(orders) from zone_* next 6h step 15m season 1d training 14d model naive as of '2026-12-01'", NOW);
        assertThat(q.agg().fn()).isEqualTo(Aggregation.Fn.SUM);
        assertThat(q.seriesPattern()).isEqualTo("zone_*");
        assertThat(q.horizonSteps()).isEqualTo(24);
        assertThat(q.seasonSteps()).isEqualTo(96);
        assertThat(q.trainingSteps()).isEqualTo(14 * 96);
        assertThat(q.model()).isEqualTo("naive");
        assertThat(q.asOf()).isEqualTo(java.time.Instant.parse("2026-12-01T00:00:00Z").toEpochMilli());
    }

    @Test
    void parsesPercentilesRangesAndShow() {
        Query.Select q = (Query.Select) Parser.parse(
                "SELECT percentile(latency, 99.9) FROM api WHERE time >= 1000 AND time < 5000;", NOW);
        assertThat(q.agg().percentile()).isEqualTo(99.9);
        assertThat(q.range()).isEqualTo(new Query.TimeRange(1000, 5000));
        assertThat(((Query.Select) Parser.parse("SELECT p95(x) FROM y", NOW)).agg().label()).isEqualTo("p95");
        assertThat(Parser.parse("SHOW SERIES FROM zone_*", NOW)).isEqualTo(new Query.ShowSeries("zone_*"));
        Query.Select raw = (Query.Select) Parser.parse("SELECT value FROM \"eu-west\" LIMIT 10", NOW);
        assertThat(raw.agg()).isNull();
        assertThat(raw.seriesPattern()).isEqualTo("eu-west");
        assertThat(raw.limit()).isEqualTo(10);
    }

    @Test
    void reportsWhereTheErrorIs() {
        assertThatThrownBy(() -> Parser.parse("SELECT avg(orders) FORM zone_42", NOW))
                .isInstanceOf(QueryException.class)
                .hasMessageContaining("expected FROM, found 'FORM'")
                .hasMessageContaining("character 19");
        assertThatThrownBy(() -> Parser.parse("SELECT median(x) FROM y", NOW)).hasMessageContaining("unknown function");
        assertThatThrownBy(() -> Parser.parse("SELECT x FROM y GROUP BY 1h", NOW)).hasMessageContaining("needs an aggregate");
        assertThatThrownBy(() -> Parser.parse("SELECT avg(x) FROM y WHERE time > now() - 7q", NOW)).hasMessageContaining("unknown time unit");
        assertThatThrownBy(() -> Parser.parse("FORECAST x FROM y NEXT 1h SEASON 90m", NOW)).hasMessageContaining("whole number");
    }
}
