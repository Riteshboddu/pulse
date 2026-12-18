package dev.pulse.bridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The link between RouteForge and Pulse.
 *
 * <pre>
 *   RouteForge order-service ──orders.created──► [bridge] ──writes──► Pulse cluster
 *                                                   │  every minute: FORECAST sum(orders) FROM zone_* NEXT 2h STEP 15m ...
 *   RouteForge dispatch (future) ◄──demand.forecast─┘  + GET :7100/forecast
 * </pre>
 *
 * Delivery guarantee: the bridge writes a poll's worth of orders to Pulse and only THEN
 * commits the Kafka offsets. A crash in between means the events are read again, and
 * {@link OrderPoints} makes the re-write land on the same keys. At-least-once delivery plus
 * idempotent writes gives the same result as exactly-once.
 *
 * Settings (environment): KAFKA_BOOTSTRAP, PULSE_URLS (comma separated), BRIDGE_PORT,
 * FORECAST_EVERY_S, FORECAST_QUERY, BACKFILL_DAYS (demo only, see {@link SyntheticHistory}).
 */
public final class DemandBridge {
    static final String ORDERS_TOPIC = "orders.created";        // RouteForge's Topics.ORDERS_CREATED
    static final String FORECAST_TOPIC = "demand.forecast";

    private final PulseClient pulse;
    private final String bootstrap;
    private final String forecastQuery;
    private final int backfillDays;
    private final Set<String> seenZones = ConcurrentHashMap.newKeySet();
    private volatile ObjectNode latest = PulseClient.JSON.createObjectNode().put("status", "no forecast yet");
    private KafkaProducer<String, String> producer;

    DemandBridge() {
        this.bootstrap = env("KAFKA_BOOTSTRAP", "localhost:9092");
        this.pulse = new PulseClient(Arrays.asList(env("PULSE_URLS", "http://localhost:7001").split(",")));
        this.forecastQuery = env("FORECAST_QUERY", "FORECAST sum(orders) FROM zone_* NEXT 2h STEP 15m SEASON 1d TRAINING 7d");
        this.backfillDays = Integer.parseInt(env("BACKFILL_DAYS", "0"));
    }

    public static void main(String[] args) throws Exception {
        DemandBridge b = new DemandBridge();
        b.createForecastTopic();
        b.producer = new KafkaProducer<>(producerProps(b.bootstrap));
        b.startHttp(Integer.parseInt(env("BRIDGE_PORT", "7100")));
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
        long every = Long.parseLong(env("FORECAST_EVERY_S", "60"));
        timer.scheduleWithFixedDelay(b::forecastSafely, 10, every, TimeUnit.SECONDS);
        b.consume();
    }

    // ------------------------------------------------------------------ orders -> Pulse

    private void consume() {
        Properties p = new Properties();
        p.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        p.put(ConsumerConfig.GROUP_ID_CONFIG, "pulse-bridge");
        p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");          // commit only after Pulse has the data
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        p.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        p.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(p)) {
            consumer.subscribe(List.of(ORDERS_TOPIC));
            System.out.println("bridge: consuming " + ORDERS_TOPIC + " from " + bootstrap);
            while (true) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofSeconds(1));
                if (records.isEmpty()) continue;
                StringBuilder lines = new StringBuilder();
                for (ConsumerRecord<String, String> rec : records) {
                    try {
                        JsonNode ev = PulseClient.JSON.readTree(rec.value());
                        OrderPoints.OrderPoint pt = OrderPoints.fromEvent(ev);
                        lines.append(pt.line()).append('\n');
                        String zone = ev.get("zone").asText();
                        if (seenZones.add(zone) && backfillDays > 0) backfill(zone);
                    } catch (Exception e) {
                        System.err.println("bridge: skipping malformed event at offset " + rec.offset() + ": " + e.getMessage());
                    }
                }
                writeWithRetry(lines.toString());
                consumer.commitSync();
            }
        }
    }

    /** Pulse down? Keep retrying with backoff; offsets stay uncommitted, so nothing is lost meanwhile. */
    private void writeWithRetry(String lines) {
        long backoff = 200;
        while (true) {
            try {
                pulse.write(lines);
                return;
            } catch (IOException e) {
                System.err.println("bridge: Pulse write failed (" + e.getMessage() + "), retrying in " + backoff + " ms");
                try { Thread.sleep(backoff); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }
                backoff = Math.min(10_000, backoff * 2);
            }
        }
    }

    private void backfill(String zone) {
        try {
            String series = OrderPoints.seriesFor(zone);
            JsonNode existing = pulse.query("SELECT count(orders) FROM " + series + " WHERE time < now() - 1h");
            if (!existing.get("series").isEmpty()) return;                // already has history (e.g. after a restart)
            System.out.printf("bridge: WARNING backfilling %d days of SYNTHETIC demo history for %s (BACKFILL_DAYS)%n", backfillDays, series);
            String lines = SyntheticHistory.generate(zone, backfillDays, System.currentTimeMillis() - 3_600_000L);
            int chunk = 20_000;
            String[] all = lines.split("\n");
            for (int i = 0; i < all.length; i += chunk) {
                writeWithRetry(String.join("\n", Arrays.copyOfRange(all, i, Math.min(all.length, i + chunk))));
            }
        } catch (IOException e) {
            System.err.println("bridge: backfill for " + zone + " failed: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ Pulse -> forecasts

    private void forecastSafely() {
        try {
            forecast();
        } catch (Exception e) {
            System.err.println("bridge: forecast failed: " + e.getMessage());
        }
    }

    private void forecast() throws IOException {
        JsonNode res = pulse.query(forecastQuery);
        ObjectNode summary = PulseClient.JSON.createObjectNode();
        summary.put("generated_at", Instant.now().toString());
        summary.put("query", forecastQuery);
        summary.put("pulse_took_ms", res.get("took_ms").asDouble());
        summary.set("nodes", res.get("nodes"));
        ArrayNode zones = summary.putArray("zones");
        int published = 0;
        for (JsonNode s : res.get("series")) {
            String zone = s.get("series").asText().substring("zone_".length());
            ObjectNode z = zones.addObject();
            z.put("zone", zone);
            if (s.has("error")) {
                z.put("error", s.get("error").asText());
                continue;
            }
            ArrayNode f = z.putArray("forecast");
            for (JsonNode row : s.get("forecast")) {
                f.addObject().put("time", Instant.ofEpochMilli(row.get(0).asLong()).toString())
                        .put("orders", Math.max(0, Math.round(row.get(1).asDouble() * 10) / 10.0));   // demand can't be negative
            }
            z.put("model", s.get("model").asText());
            if (!s.get("fit_rmse").isNull()) z.put("fit_rmse", s.get("fit_rmse").asDouble());
            producer.send(new ProducerRecord<>(FORECAST_TOPIC, zone, z.toString()));
            published++;
        }
        summary.put("zones_forecast", published);
        latest = summary;
        System.out.printf("bridge: published %d zone forecasts to %s (%d zones without enough history)%n",
                published, FORECAST_TOPIC, zones.size() - published);
    }

    // ------------------------------------------------------------------ plumbing

    private void createForecastTopic() {
        Properties p = new Properties();
        p.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        try (Admin admin = Admin.create(p)) {
            if (!admin.listTopics().names().get(10, TimeUnit.SECONDS).contains(FORECAST_TOPIC)) {
                admin.createTopics(List.of(new NewTopic(FORECAST_TOPIC, 3, (short) 1))).all().get(10, TimeUnit.SECONDS);
                System.out.println("bridge: created topic " + FORECAST_TOPIC);
            }
        } catch (Exception e) {
            System.err.println("bridge: could not create " + FORECAST_TOPIC + " (" + e.getMessage() + "); continuing");
        }
    }

    private static Properties producerProps(String bootstrap) {
        Properties p = new Properties();
        p.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        p.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        p.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        p.put(ProducerConfig.ACKS_CONFIG, "all");
        return p;
    }

    private void startHttp(int port) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/forecast", ex -> {
            byte[] body = latest.toPrettyString().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(body); }
        });
        server.createContext("/health", ex -> { ex.sendResponseHeaders(200, -1); ex.close(); });
        server.start();
        System.out.println("bridge: GET http://localhost:" + port + "/forecast");
    }

    private static String env(String k, String def) {
        String v = System.getenv(k);
        return v == null || v.isBlank() ? def : v;
    }
}
