package dev.pulse.query;

import dev.pulse.storage.Point;
import dev.pulse.storage.StorageEngine;
import dev.pulse.storage.StorageOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class QueryExecutorTest {
    static final long H = 3_600_000L;

    @TempDir Path dir;

    @Test
    void groupsIntoAlignedBuckets() throws Exception {
        try (StorageEngine e = StorageEngine.open(dir, StorageOptions.defaults())) {
            List<Point> pts = new ArrayList<>();
            for (int m = 0; m < 180; m++) pts.add(new Point("zone_1", "orders", m * 60_000L, m < 60 ? 1 : 2)); // 3 hours
            e.write(pts);
            QueryExecutor ex = new QueryExecutor(e);
            SeriesResult r = ex.select((Query.Select) Parser.parse("SELECT sum(orders) FROM zone_1 GROUP BY 1h", 0), "zone_1");
            assertThat(r.rows()).extracting(SeriesResult.Row::time).containsExactly(0L, H, 2 * H);
            assertThat(r.rows()).extracting(SeriesResult.Row::value).containsExactly(60.0, 120.0, 120.0);
            assertThat(r.scannedPoints()).isEqualTo(180);

            SeriesResult p = ex.select((Query.Select) Parser.parse("SELECT p50(orders) FROM zone_1 WHERE time >= 3000000", 0), "zone_1");
            assertThat(p.rows().get(0).value()).isEqualTo(2.0);
            assertThat(ex.matchingSeries("zone_*", "orders")).containsExactly("zone_1");
        }
    }

    @Test
    void forecastsASeasonalSeries() throws Exception {
        try (StorageEngine e = StorageEngine.open(dir, StorageOptions.defaults())) {
            List<Point> pts = new ArrayList<>();
            for (int h = 0; h < 24 * 21; h++) {        // 3 weeks hourly: a clean daily cycle
                pts.add(new Point("zone_1", "orders", h * H, 10 + 5 * Math.sin(2 * Math.PI * h / 24)));
            }
            e.write(pts);
            Query.Forecast q = (Query.Forecast) Parser.parse(
                    "FORECAST avg(orders) FROM zone_1 NEXT 24h STEP 1h SEASON 1d TRAINING 14d", 24 * 21 * H);
            ForecastResult r = new QueryExecutor(e).forecast(q, "zone_1");
            assertThat(r.error()).isNull();
            assertThat(r.forecast()).hasSize(24);
            for (int i = 0; i < 24; i++) {
                double expected = 10 + 5 * Math.sin(2 * Math.PI * (24 * 21 + i) / 24);
                assertThat(r.forecast().get(i).value()).isCloseTo(expected, within(0.5));
            }
        }
    }

    @Test
    void regularizeFillsGaps() {
        List<dev.pulse.storage.Sample> s = List.of(new dev.pulse.storage.Sample(10, 4), new dev.pulse.storage.Sample(35, 6));
        double[] sum = QueryExecutor.regularize(s, new Aggregation(Aggregation.Fn.SUM, 0), 0, 10, 5);
        assertThat(sum).containsExactly(0, 4, 0, 6, 0);
        double[] avg = QueryExecutor.regularize(s, new Aggregation(Aggregation.Fn.AVG, 0), 0, 10, 5);
        assertThat(avg).containsExactly(4, 4, 4, 6, 6);
    }
}
