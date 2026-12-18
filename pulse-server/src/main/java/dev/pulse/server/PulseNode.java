package dev.pulse.server;

import dev.pulse.server.cluster.HashRing;
import dev.pulse.server.cluster.HintStore;
import dev.pulse.server.cluster.Membership;
import dev.pulse.server.cluster.PeerClient;
import dev.pulse.storage.StorageEngine;
import dev.pulse.storage.StorageOptions;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Starts one Pulse node: storage engine, hint store, failure detector, coordinator, HTTP API.
 *
 * <pre>
 *   java -jar pulse-node.jar --node-id pulse-1 --port 7001 \
 *        --peers pulse-1=http://localhost:7001,pulse-2=http://localhost:7002,pulse-3=http://localhost:7003
 * </pre>
 */
public final class PulseNode implements AutoCloseable {
    private final LocalNode local;
    private final Membership membership;
    private final Coordinator coordinator;
    private final HttpApi api;
    private final ScheduledExecutorService hintTimer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "pulse-hint-replay");
        t.setDaemon(true);
        return t;
    });

    public PulseNode(NodeConfig cfg) throws Exception {
        StorageOptions opts = StorageOptions.defaults().withSyncMode(cfg.syncMode()).withMemtableBytes(cfg.memtableBytes());
        StorageEngine engine = StorageEngine.open(cfg.dataDir().resolve("storage"), opts);
        HintStore hints = new HintStore(cfg.dataDir().resolve("hints"));
        local = new LocalNode(engine, hints, cfg.forecastThreads());

        PeerClient peers = new PeerClient();
        Map<String, String> others = new LinkedHashMap<>(cfg.nodes());
        others.remove(cfg.nodeId());
        membership = new Membership(cfg.nodeId(), others, peers, 2);
        Metrics metrics = new Metrics();
        HashRing ring = new HashRing(cfg.nodes().keySet(), cfg.vnodes());
        coordinator = new Coordinator(cfg.nodeId(), cfg.nodes(), ring, cfg.replication(), membership, peers, local,
                cfg.readAllReplicas(), metrics);
        api = new HttpApi(cfg, coordinator, local, membership, metrics);

        membership.onUp(id -> hintTimer.execute(coordinator::replayHints));   // replay as soon as a peer is back
        membership.start(1000);
        hintTimer.scheduleWithFixedDelay(coordinator::replayHints, 2, 2, TimeUnit.SECONDS);
        api.start();
        System.out.printf("pulse node %s listening on :%d, data in %s, cluster %s, rf=%d, fsync=%s%n",
                cfg.nodeId(), cfg.port(), cfg.dataDir().toAbsolutePath(), cfg.nodes().keySet(),
                coordinator.replicationFactor(), cfg.syncMode());
        if (engine.stats().recoveredRecords() > 0) {
            System.out.printf("recovered %d WAL records (%d torn tails ignored)%n",
                    engine.stats().recoveredRecords(), engine.stats().tornTails());
        }
    }

    /** For tests: this node's own storage. */
    LocalNode local() {
        return local;
    }

    @Override
    public void close() throws Exception {
        api.stop();
        hintTimer.shutdownNow();
        membership.close();
        coordinator.close();
        local.close();
    }

    public static void main(String[] args) throws Exception {
        PulseNode node = new PulseNode(NodeConfig.load(args));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                node.close();
            } catch (Exception e) {
                System.err.println("shutdown: " + e);
            }
        }));
    }
}
