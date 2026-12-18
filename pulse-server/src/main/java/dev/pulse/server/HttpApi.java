package dev.pulse.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import dev.pulse.query.QueryException;
import dev.pulse.server.cluster.Membership;
import dev.pulse.server.cluster.NotEnoughReplicasException;
import dev.pulse.storage.EngineStats;
import dev.pulse.storage.Point;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * The HTTP API, on the JDK's built-in server. Every request runs on its own virtual thread
 * (Java 21), so a request that waits on a peer costs almost nothing, and fan-out requests
 * cannot exhaust a thread pool and deadlock two nodes waiting on each other.
 *
 * <pre>
 * Public
 *   POST /write            line protocol body             204, 400 bad input, 503 not enough replicas
 *   GET  /query?q=...      or POST /query with the text   JSON
 *   GET  /cluster          ring, membership, pending hints
 *   GET  /metrics          Prometheus text
 *   GET  /health           200 if the engine is healthy
 *   GET  /                 small query console
 * Between nodes
 *   POST /internal/write[?hint_for=node]
 *   POST /internal/query   {"query", "now", "series": [...]}
 *   GET  /internal/series?pattern=zone_*
 * </pre>
 */
public final class HttpApi {
    private final NodeConfig cfg;
    private final Coordinator coordinator;
    private final LocalNode local;
    private final Membership membership;
    private final Metrics metrics;
    private HttpServer server;

    public HttpApi(NodeConfig cfg, Coordinator coordinator, LocalNode local, Membership membership, Metrics metrics) {
        this.cfg = cfg;
        this.coordinator = coordinator;
        this.local = local;
        this.membership = membership;
        this.metrics = metrics;
    }

    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(cfg.port()), 1024);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        route("/write", this::write);
        route("/query", this::query);
        route("/cluster", this::cluster);
        route("/metrics", this::metrics);
        route("/health", ex -> send(ex, 200, "text/plain", "ok"));
        route("/internal/write", this::internalWrite);
        route("/internal/query", this::internalQuery);
        route("/internal/series", this::internalSeries);
        route("/", this::console);
        server.start();
    }

    public void stop() {
        if (server != null) server.stop(0);
    }

    private interface Handler { void handle(HttpExchange ex) throws Exception; }

    /** Wraps a handler with error-to-status mapping. */
    private void route(String path, Handler h) {
        server.createContext(path, (HttpHandler) ex -> {
            try {
                h.handle(ex);
            } catch (QueryException | IllegalArgumentException e) {
                error(ex, 400, e.getMessage());
            } catch (NotEnoughReplicasException e) {
                error(ex, 503, e.getMessage());
            } catch (Exception e) {
                metrics.inc("http_errors_total", 1);
                error(ex, 500, e.getClass().getSimpleName() + ": " + e.getMessage());
            } finally {
                ex.close();
            }
        });
    }

    // ------------------------------------------------------------------ public

    private void write(HttpExchange ex) throws Exception {
        requireMethod(ex, "POST");
        long t0 = System.nanoTime();
        List<Point> points = LineProtocol.parse(body(ex), System.currentTimeMillis());
        coordinator.write(points);
        metrics.inc("write_requests_total", 1);
        metrics.inc("write_points_total", points.size());
        metrics.observeMs("write", (System.nanoTime() - t0) / 1e6);
        send(ex, 204, null, null);
    }

    private void query(HttpExchange ex) throws Exception {
        String q = ex.getRequestMethod().equals("POST") ? body(ex) : params(ex).get("q");
        if (q == null || q.isBlank()) throw new IllegalArgumentException("missing query: use /query?q=... or POST the text");
        ObjectNode res = coordinator.query(q);
        metrics.inc("queries_total", 1);
        send(ex, 200, "application/json", res.toString());
    }

    private void cluster(HttpExchange ex) throws Exception {
        ObjectNode o = Json.object();
        o.put("node", cfg.nodeId());
        o.put("replication_factor", coordinator.replicationFactor());
        o.put("vnodes_per_node", cfg.vnodes());
        ObjectNode m = o.putObject("membership");
        membership.view().forEach(m::put);
        ObjectNode hints = o.putObject("pending_hint_bytes");
        for (String n : cfg.nodes().keySet()) if (!n.equals(cfg.nodeId())) hints.put(n, local.hints().pendingBytes(n));
        // Example placement, handy for demos: which nodes own a few series names.
        ObjectNode ex2 = o.putObject("example_placement");
        for (String s : List.of("zone_tdr1q", "zone_tdr1w", "zone_tdr1y", "cpu.host1")) {
            ArrayNode a = ex2.putArray(s);
            coordinator.ring().replicas(s, coordinator.replicationFactor()).forEach(a::add);
        }
        EngineStats st = local.engine().stats();
        o.set("storage", Json.MAPPER.valueToTree(st));
        send(ex, 200, "application/json", o.toPrettyString());
    }

    private void metrics(HttpExchange ex) throws Exception {
        EngineStats s = local.engine().stats();
        Map<String, Number> g = new LinkedHashMap<>();
        g.put("memtable_points", s.memtablePoints());
        g.put("memtable_bytes", s.memtableBytes());
        g.put("sstables", s.sstables());
        g.put("sstable_bytes", s.sstableBytes());
        g.put("sstable_points", s.sstablePoints());
        g.put("wal_bytes", s.walBytes());
        g.put("wal_syncs_total", s.walSyncs());
        g.put("flushes_total", s.flushes());
        g.put("compactions_total", s.compactions());
        g.put("blocks_read_total", s.blocksRead());
        g.put("bloom_skips_total", s.bloomSkips());
        g.put("hints_stored_total", local.hints().storedCount());
        g.put("hints_replayed_total", local.hints().replayedCount());
        send(ex, 200, "text/plain; version=0.0.4", metrics.render(g));
    }

    private void console(HttpExchange ex) throws Exception {
        if (!ex.getRequestURI().getPath().equals("/")) {
            error(ex, 404, "not found");
            return;
        }
        try (InputStream in = HttpApi.class.getResourceAsStream("/static/index.html")) {
            send(ex, 200, "text/html; charset=utf-8", new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    // ------------------------------------------------------------------ internal

    private void internalWrite(HttpExchange ex) throws Exception {
        requireMethod(ex, "POST");
        List<Point> points = LineProtocol.parse(body(ex), System.currentTimeMillis());
        local.applyWrite(LineProtocol.toEntries(points), params(ex).get("hint_for"));
        metrics.inc(params(ex).containsKey("hint_for") ? "hints_received_points_total" : "replica_points_total", points.size());
        send(ex, 204, null, null);
    }

    private void internalQuery(HttpExchange ex) throws Exception {
        requireMethod(ex, "POST");
        JsonNode req = Json.MAPPER.readTree(body(ex));
        List<String> series = new ArrayList<>();
        req.get("series").forEach(n -> series.add(n.asText()));
        ObjectNode res = coordinator.runLocal(req.get("query").asText(), req.get("now").asLong(), series);
        send(ex, 200, "application/json", res.toString());
    }

    private void internalSeries(HttpExchange ex) throws Exception {
        String pattern = params(ex).getOrDefault("pattern", "*");
        send(ex, 200, "application/json", Json.MAPPER.writeValueAsString(local.keysMatching(pattern)));
    }

    // ------------------------------------------------------------------ helpers

    private static void requireMethod(HttpExchange ex, String m) {
        if (!ex.getRequestMethod().equals(m)) throw new IllegalArgumentException("use " + m);
    }

    private static String body(HttpExchange ex) throws IOException {
        return new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static Map<String, String> params(HttpExchange ex) {
        Map<String, String> out = new HashMap<>();
        String raw = ex.getRequestURI().getRawQuery();
        if (raw == null) return out;
        for (String kv : raw.split("&")) {
            int eq = kv.indexOf('=');
            if (eq > 0) out.put(URLDecoder.decode(kv.substring(0, eq), StandardCharsets.UTF_8),
                    URLDecoder.decode(kv.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return out;
    }

    private static void error(HttpExchange ex, int status, String msg) throws IOException {
        ObjectNode o = Json.object();
        o.put("error", msg == null ? "unknown error" : msg);
        send(ex, status, "application/json", o.toString());
    }

    private static void send(HttpExchange ex, int status, String type, String body) throws IOException {
        if (body == null) {
            ex.sendResponseHeaders(status, -1);
            return;
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
