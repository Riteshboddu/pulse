package dev.pulse.server;

import com.fasterxml.jackson.databind.JsonNode;
import dev.pulse.server.cluster.HashRing;
import dev.pulse.storage.SeriesKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Starts a real 3-node cluster inside the test JVM (three HTTP servers on free ports, three
 * data directories) and checks the distributed behaviour end to end, including a node failure.
 */
class ClusterIntegrationTest {
    static final long H = 3_600_000L;

    @TempDir Path dir;
    final HttpClient http = HttpClient.newHttpClient();
    final PulseNode[] nodes = new PulseNode[3];
    int[] ports;
    String peers;

    @AfterEach
    void stop() throws Exception {
        for (PulseNode n : nodes) if (n != null) n.close();
    }

    private PulseNode start(int i) throws Exception {
        return new PulseNode(NodeConfig.load(new String[]{
                "--node-id", "pulse-" + (i + 1), "--port", String.valueOf(ports[i]),
                "--data-dir", dir.resolve("n" + (i + 1)).toString(), "--peers", peers,
                "--forecast-threads", "2"}));
    }

    private void startCluster() throws Exception {
        ports = new int[3];
        for (int i = 0; i < 3; i++) try (ServerSocket s = new ServerSocket(0)) { ports[i] = s.getLocalPort(); }
        peers = "pulse-1=http://localhost:" + ports[0] + ",pulse-2=http://localhost:" + ports[1] + ",pulse-3=http://localhost:" + ports[2];
        for (int i = 0; i < 3; i++) nodes[i] = start(i);
    }

    private int post(int node, String path, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + ports[node] + path))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private JsonNode query(int node, String q) throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + ports[node]
                + "/query?q=" + URLEncoder.encode(q, StandardCharsets.UTF_8))).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return Json.MAPPER.readTree(r.body());
    }

    /** 20 zones x 14 days of hourly order counts with a daily cycle. */
    private static String history(int fromHour, int toHour) {
        StringBuilder sb = new StringBuilder();
        for (int z = 0; z < 20; z++) {
            for (int h = fromHour; h < toHour; h++) {
                long count = Math.round(10 + z + 5 * Math.sin(2 * Math.PI * h / 24));
                sb.append("zone_").append(z).append(" orders=").append(count).append(' ').append(h * H).append('\n');
            }
        }
        return sb.toString();
    }

    @Test
    void replicatesQueriesForecastsAndSurvivesANodeFailure() throws Exception {
        startCluster();
        assertThat(post(0, "/write", history(0, 24 * 7))).isEqualTo(204);

        // Every series is stored on exactly its 2 ring replicas.
        HashRing ring = new HashRing(List.of("pulse-1", "pulse-2", "pulse-3"), 64);
        for (int z = 0; z < 20; z++) {
            List<String> replicas = ring.replicas("zone_" + z, 2);
            for (int i = 0; i < 3; i++) {
                boolean has = nodes[i].local().engine().keys().contains(SeriesKey.of("zone_" + z, "orders"));
                assertThat(has).as("zone_%d on pulse-%d", z, i + 1).isEqualTo(replicas.contains("pulse-" + (i + 1)));
            }
        }

        // Any node can answer a scatter-gather query over all series.
        JsonNode sel = query(1, "SELECT count(orders) FROM zone_*");
        assertThat(sel.get("series")).hasSize(20);
        for (JsonNode s : sel.get("series")) assertThat(s.get("rows").get(0).get(1).asInt()).isEqualTo(24 * 7);

        // Kill pulse-3. Writes must still get 2 copies (via hinted handoff) and reads must still be complete.
        nodes[2].close();
        nodes[2] = null;
        assertThat(post(0, "/write", history(24 * 7, 24 * 14))).isEqualTo(204);
        JsonNode during = query(0, "SELECT count(orders) FROM zone_*");
        assertThat(during.get("series")).hasSize(20);
        for (JsonNode s : during.get("series")) assertThat(s.get("rows").get(0).get(1).asInt()).isEqualTo(24 * 14);

        // Forecasts are fitted on the shards in parallel and merged.
        JsonNode fc = query(1, "FORECAST sum(orders) FROM zone_* NEXT 24h STEP 1h SEASON 1d TRAINING 14d AS OF " + 24 * 14 * H);
        assertThat(fc.get("series")).hasSize(20);
        assertThat(fc.get("total").get("series_forecast").asInt()).isEqualTo(20);
        assertThat(fc.get("nodes").size()).isEqualTo(2);
        double expectedTotalAtMidnight = 0;
        for (int z = 0; z < 20; z++) expectedTotalAtMidnight += 10 + z;
        assertThat(fc.get("total").get("forecast").get(0).get(1).asDouble()).isBetween(expectedTotalAtMidnight - 5, expectedTotalAtMidnight + 5);

        // Bring pulse-3 back: hints are replayed and it catches up on every series it owns.
        nodes[2] = start(2);
        long deadline = System.currentTimeMillis() + 20_000;
        boolean caughtUp = false;
        while (!caughtUp && System.currentTimeMillis() < deadline) {
            Thread.sleep(500);
            caughtUp = true;
            for (int z = 0; z < 20; z++) {
                if (!ring.replicas("zone_" + z, 2).contains("pulse-3")) continue;
                int n = nodes[2].local().engine().scan(SeriesKey.of("zone_" + z, "orders"), 0, Long.MAX_VALUE).size();
                if (n != 24 * 14) caughtUp = false;
            }
        }
        assertThat(caughtUp).as("pulse-3 received its hinted writes").isTrue();
    }

    @Test
    void rejectsWritesWhenTwoOfThreeNodesAreDown() throws Exception {
        startCluster();
        nodes[1].close(); nodes[1] = null;
        nodes[2].close(); nodes[2] = null;
        assertThat(post(0, "/write", "zone_1 orders=1 1000\n")).isEqualTo(503);
        assertThat(post(0, "/write", "not a valid line")).isEqualTo(400);
    }

    @Test
    void ringMovesFewSeriesWhenANodeIsAdded() {
        HashRing three = new HashRing(List.of("a", "b", "c"), 64);
        HashRing four = new HashRing(List.of("a", "b", "c", "d"), 64);
        int moved = 0, n = 10_000;
        int[] load = new int[3];
        List<String> ids = List.of("a", "b", "c");
        for (int i = 0; i < n; i++) {
            String s = "series_" + i;
            String before = three.preferenceList(s).get(0);
            if (!before.equals(four.preferenceList(s).get(0))) moved++;
            load[ids.indexOf(before)]++;
        }
        assertThat((double) moved / n).isBetween(0.15, 0.35);          // ideal: 1/4 move, not 3/4 as with hash % N
        for (int l : load) assertThat((double) l / n).isBetween(0.25, 0.42);   // roughly even thirds
        List<String> all = new ArrayList<>(three.preferenceList("x"));
        assertThat(all).containsExactlyInAnyOrder("a", "b", "c");
    }
}
