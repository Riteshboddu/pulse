package dev.pulse.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.pulse.query.ForecastResult;
import dev.pulse.query.Parser;
import dev.pulse.query.Query;
import dev.pulse.query.SeriesResult;
import dev.pulse.server.cluster.HashRing;
import dev.pulse.server.cluster.Membership;
import dev.pulse.server.cluster.NotEnoughReplicasException;
import dev.pulse.server.cluster.PeerClient;
import dev.pulse.storage.Entry;
import dev.pulse.storage.Point;
import dev.pulse.storage.SeriesKey;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * The distributed part of Pulse. Every node runs a coordinator, so a client can send any
 * request to any node (no single leader to fail).
 *
 * <h2>Writes: replicate to 2 nodes before acknowledging</h2>
 * <ol>
 *   <li>Group points by series; the ring gives each series its preference list, e.g.
 *       [pulse-3, pulse-1, pulse-2]. The first {@code rf} = 2 are the replicas.</li>
 *   <li>Send each replica its points in parallel (one request per node, not per point).</li>
 *   <li>If a replica is down (or its request fails), send its points to the next node in the
 *       preference list instead, tagged "hint for pulse-3" (hinted handoff).</li>
 *   <li>Acknowledge only when every series has 2 copies on 2 different nodes, each in that node's
 *       fsynced WAL. If that is impossible (2 of 3 nodes down), answer 503: the client retries,
 *       which is safe because writes are idempotent upserts.</li>
 * </ol>
 *
 * <h2>Reads: scatter-gather</h2>
 * For a wildcard such as {@code zone_*}, ask every live node which matching series it holds.
 * Then send each node one request listing the series it should answer for, in parallel
 * ("scatter"), and merge the answers ("gather"). A series is complete on a single node, so no
 * partial aggregates need combining. In read mode "all", both replicas answer and the answer
 * that scanned more points wins: after an outage, the replica that missed writes is the one
 * with fewer points. FORECAST uses one replica per series, so the fitting work is split across
 * the cluster: that is the "predictions on a distributed system" part.
 */
public final class Coordinator implements AutoCloseable {
    private final String self;
    private final Map<String, String> urls;     // every node id -> base URL, including self
    private final HashRing ring;
    private final int rf;
    private final Membership membership;
    private final PeerClient peers;
    private final LocalNode local;
    private final boolean readAllReplicas;
    private final Metrics metrics;
    private final ExecutorService fanout = Executors.newVirtualThreadPerTaskExecutor();

    public Coordinator(String self, Map<String, String> urls, HashRing ring, int rf, Membership membership,
                       PeerClient peers, LocalNode local, boolean readAllReplicas, Metrics metrics) {
        this.self = self;
        this.urls = urls;
        this.ring = ring;
        this.rf = Math.min(rf, urls.size());
        this.membership = membership;
        this.peers = peers;
        this.local = local;
        this.readAllReplicas = readAllReplicas;
        this.metrics = metrics;
    }

    // ================================================================== writes

    private record Slot(String series, String replica) {}          // "series S needs a copy for replica R"
    private record Dest(String node, String hintFor) {}

    /** Returns the number of points stored (each on {@code rf} nodes). */
    public int write(List<Point> points) throws IOException {
        Map<String, List<Entry>> bySeries = new LinkedHashMap<>();
        for (Point p : points) {
            bySeries.computeIfAbsent(p.series(), s -> new ArrayList<>()).add(new Entry(p.key(), p.timestamp(), p.value()));
        }
        Map<Slot, String> covered = new HashMap<>();                // slot -> node that durably stored it
        Set<String> failed = new HashSet<>();
        for (int round = 0; round < 3; round++) {
            Map<Dest, List<Entry>> batches = new LinkedHashMap<>();
            Map<Dest, List<Slot>> slotsOf = new HashMap<>();
            for (Map.Entry<String, List<Entry>> e : bySeries.entrySet()) {
                String series = e.getKey();
                List<String> pref = ring.preferenceList(series);
                List<String> replicas = pref.subList(0, rf);
                Set<String> holders = new HashSet<>();
                for (String r : replicas) {
                    String h = covered.get(new Slot(series, r));
                    if (h != null) holders.add(h);
                }
                for (String replica : replicas) {
                    Slot slot = new Slot(series, replica);
                    if (covered.containsKey(slot)) continue;
                    Dest dest = null;
                    if (usable(replica, failed) && !holders.contains(replica)) {
                        dest = new Dest(replica, null);
                    } else {
                        for (String fallback : pref.subList(rf, pref.size())) {      // hinted handoff
                            if (usable(fallback, failed) && !holders.contains(fallback)) {
                                dest = new Dest(fallback, replica);
                                break;
                            }
                        }
                    }
                    if (dest == null) continue;                     // no node left for this copy
                    holders.add(dest.node());
                    batches.computeIfAbsent(dest, d -> new ArrayList<>()).addAll(e.getValue());
                    slotsOf.computeIfAbsent(dest, d -> new ArrayList<>()).add(slot);
                }
            }
            if (batches.isEmpty()) break;
            Map<Dest, Future<?>> sent = new LinkedHashMap<>();
            for (Map.Entry<Dest, List<Entry>> b : batches.entrySet()) {
                sent.put(b.getKey(), fanout.submit(() -> { sendWrite(b.getKey(), b.getValue()); return null; }));
            }
            for (Map.Entry<Dest, Future<?>> s : sent.entrySet()) {
                Dest d = s.getKey();
                try {
                    s.getValue().get();
                    for (Slot slot : slotsOf.get(d)) covered.put(slot, d.node());
                    if (d.hintFor() != null) metrics.inc("hinted_points_total", batches.get(d).size());
                } catch (Exception ex) {
                    failed.add(d.node());
                    membership.markDown(d.node());
                    metrics.inc("replica_write_failures_total", 1);
                }
            }
            if (covered.size() == bySeries.size() * rf) break;
        }
        int needed = bySeries.size() * rf;
        if (covered.size() < needed) {
            metrics.inc("write_unavailable_total", 1);
            throw new NotEnoughReplicasException("stored " + covered.size() + " of " + needed
                    + " required copies; too many nodes are down. Retrying is safe.");
        }
        return points.size();
    }

    private boolean usable(String node, Set<String> failed) {
        return !failed.contains(node) && membership.isUp(node);
    }

    private void sendWrite(Dest d, List<Entry> entries) throws IOException {
        if (d.node().equals(self)) local.applyWrite(entries, d.hintFor());
        else peers.write(urls.get(d.node()), LineProtocol.format(entries), d.hintFor());
    }

    /** Replays hints we hold for peers that are up again. Called periodically and when a peer comes back. */
    public void replayHints() {
        for (String node : urls.keySet()) {
            if (node.equals(self) || !membership.isUp(node) || local.hints().pendingBytes(node) == 0) continue;
            try {
                local.hints().replayTo(node, chunk -> peers.write(urls.get(node), LineProtocol.format(chunk), null));
            } catch (IOException e) {
                membership.markDown(node);                          // try again on the next tick
            }
        }
    }

    // ================================================================== queries

    public ObjectNode query(String text) throws IOException {
        long started = System.nanoTime();
        long now = System.currentTimeMillis();
        Query q = Parser.parse(text, now);
        ObjectNode out = Json.object();
        out.put("query", text);
        switch (q) {
            case Query.ShowSeries s -> show(s, out);
            case Query.Select s -> select(s, text, now, out);
            case Query.Forecast f -> forecast(f, text, now, out);
        }
        double ms = (System.nanoTime() - started) / 1e6;
        out.put("took_ms", Math.round(ms * 100) / 100.0);
        metrics.observeMs("query_" + out.get("type").asText(), ms);
        return out;
    }

    private void show(Query.ShowSeries s, ObjectNode out) {
        Map<String, TreeSet<String>> fields = new TreeMap<>();
        for (String key : discoverKeys(s.seriesPattern())) {
            fields.computeIfAbsent(SeriesKey.series(key), k -> new TreeSet<>()).add(SeriesKey.field(key));
        }
        out.put("type", "show");
        ArrayNode arr = out.putArray("series");
        fields.forEach((series, f) -> {
            ObjectNode o = arr.addObject();
            o.put("series", series);
            ArrayNode fa = o.putArray("fields");
            f.forEach(fa::add);
        });
    }

    private void select(Query.Select q, String text, long now, ObjectNode out) {
        List<String> series = resolveSeries(q.seriesPattern(), q.field());
        Gathered g = scatter(series, text, now, readAllReplicas);
        out.put("type", "select");
        ArrayNode arr = out.putArray("series");
        for (String s : series) {
            SeriesResult best = null;
            for (JsonNode r : g.results.getOrDefault(s, List.of())) {
                SeriesResult sr = Json.seriesResult(r);
                if (best == null || sr.scannedPoints() > best.scannedPoints()) best = sr;   // the more complete replica
            }
            if (best != null && best.scannedPoints() > 0) arr.add(Json.toJson(best));
        }
        g.writeMeta(out);
    }

    private void forecast(Query.Forecast q, String text, long now, ObjectNode out) {
        List<String> series = resolveSeries(q.seriesPattern(), q.field());
        Gathered g = scatter(series, text, now, false);
        out.put("type", "forecast");
        ArrayNode arr = out.putArray("series");
        TreeMap<Long, Double> total = new TreeMap<>();
        int ok = 0;
        for (String s : series) {
            List<JsonNode> rs = g.results.get(s);
            if (rs == null || rs.isEmpty()) continue;
            ForecastResult fr = Json.forecastResult(rs.get(0));
            arr.add(Json.toJson(fr));
            if (fr.error() == null) {
                ok++;
                for (SeriesResult.Row r : fr.forecast()) total.merge(r.time(), r.value(), Double::sum);
            }
        }
        // Point forecasts of an additive model add up, so the coordinator can report a cluster-wide total.
        List<SeriesResult.Row> totalRows = new ArrayList<>();
        total.forEach((t, v) -> totalRows.add(new SeriesResult.Row(t, v)));
        ObjectNode tot = out.putObject("total");
        tot.put("series_forecast", ok);
        tot.set("forecast", Json.rows(totalRows));
        g.writeMeta(out);
    }

    /** Exact name: just that series. Glob: ask every live node what it has. */
    private List<String> resolveSeries(String pattern, String field) {
        if (!pattern.contains("*")) return List.of(pattern);
        TreeSet<String> out = new TreeSet<>();
        for (String key : discoverKeys(pattern)) {
            if (SeriesKey.field(key).equals(field)) out.add(SeriesKey.series(key));
        }
        return new ArrayList<>(out);
    }

    private Set<String> discoverKeys(String pattern) {
        Set<String> keys = new TreeSet<>(local.keysMatching(pattern));
        Map<String, Future<String>> answers = new LinkedHashMap<>();
        for (String node : urls.keySet()) {
            if (node.equals(self) || !membership.isUp(node)) continue;
            answers.put(node, fanout.submit(() -> peers.series(urls.get(node), pattern)));
        }
        answers.forEach((node, f) -> {
            try {
                for (JsonNode k : Json.MAPPER.readTree(f.get())) keys.add(k.asText());
            } catch (Exception e) {
                membership.markDown(node);           // its series also live on another replica
            }
        });
        return keys;
    }

    /** Per-series raw JSON results, plus which nodes did what (for the response and the speedup benchmark). */
    private static final class Gathered {
        final Map<String, List<JsonNode>> results = new HashMap<>();
        final Map<String, ObjectNode> nodes = new TreeMap<>();
        final List<String> errors = new ArrayList<>();

        void writeMeta(ObjectNode out) {
            ObjectNode n = out.putObject("nodes");
            nodes.forEach(n::set);
            if (!errors.isEmpty()) {
                ArrayNode e = out.putArray("errors");
                errors.forEach(e::add);
            }
        }
    }

    /**
     * Sends the query to the nodes that hold each series and collects the answers. If a node
     * fails mid-query it is marked down and its series are retried on the other replica.
     */
    private Gathered scatter(List<String> series, String text, long now, boolean allReplicas) {
        Gathered g = new Gathered();
        Map<String, List<String>> candidates = new LinkedHashMap<>();
        for (String s : series) candidates.put(s, new ArrayList<>(ring.replicas(s, rf)));
        Set<String> pending = new TreeSet<>(series);
        for (int round = 0; round < rf && !pending.isEmpty(); round++) {
            Map<String, List<String>> plan = new TreeMap<>();               // node -> series it should answer
            for (String s : pending) {
                List<String> live = candidates.get(s).stream().filter(membership::isUp).toList();
                if (live.isEmpty()) continue;
                // Spread single-replica work: choose by hash so each node gets ~1/N of the series.
                List<String> chosen = allReplicas ? live : List.of(live.get(Math.floorMod(s.hashCode(), live.size())));
                for (String node : chosen) plan.computeIfAbsent(node, n -> new ArrayList<>()).add(s);
            }
            Map<String, Future<JsonNode>> calls = new LinkedHashMap<>();
            for (Map.Entry<String, List<String>> p : plan.entrySet()) {
                calls.put(p.getKey(), fanout.submit(() -> runOn(p.getKey(), text, now, p.getValue())));
            }
            for (Map.Entry<String, Future<JsonNode>> c : calls.entrySet()) {
                String node = c.getKey();
                try {
                    JsonNode res = c.getValue().get();
                    for (JsonNode r : res.get("results")) {
                        String s = r.get("series").asText();
                        g.results.computeIfAbsent(s, k -> new ArrayList<>()).add(r);
                        pending.remove(s);
                    }
                    ObjectNode info = g.nodes.computeIfAbsent(node, n -> Json.object());
                    info.put("series", plan.get(node).size());
                    info.put("node_ms", res.get("node_ms").asDouble());
                } catch (Exception e) {
                    membership.markDown(node);
                    for (String s : plan.get(node)) candidates.get(s).remove(node);
                    g.errors.add(node + " failed during the query; retried on other replicas");
                }
            }
        }
        for (String s : pending) g.errors.add("no live replica for series " + s);
        return g;
    }

    private JsonNode runOn(String node, String text, long now, List<String> series) throws IOException {
        if (node.equals(self)) return runLocal(text, now, series);
        ObjectNode req = Json.object();
        req.put("query", text);
        req.put("now", now);
        ArrayNode arr = req.putArray("series");
        series.forEach(arr::add);
        Duration timeout = text.strip().toUpperCase().startsWith("FORECAST") ? Duration.ofMinutes(5) : Duration.ofSeconds(30);
        return Json.MAPPER.readTree(peers.query(urls.get(node), req.toString(), timeout));
    }

    /** The node-local half of a query: the handler for /internal/query, also called directly for ourselves. */
    public ObjectNode runLocal(String text, long now, List<String> series) throws IOException {
        long t0 = System.nanoTime();
        Query q = Parser.parse(text, now);
        ObjectNode out = Json.object();
        ArrayNode arr = out.putArray("results");
        switch (q) {
            case Query.Select s -> { for (SeriesResult r : local.select(s, series)) arr.add(Json.toJson(r)); }
            case Query.Forecast f -> { for (ForecastResult r : local.forecast(f, series)) arr.add(Json.toJson(r)); }
            case Query.ShowSeries s -> throw new IllegalArgumentException("SHOW is not a node-local query");
        }
        out.put("node_ms", Math.round((System.nanoTime() - t0) / 1e4) / 100.0);
        return out;
    }

    public HashRing ring() { return ring; }
    public int replicationFactor() { return rf; }

    @Override
    public void close() {
        fanout.shutdownNow();
    }
}
