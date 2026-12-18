package dev.pulse.server.cluster;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Failure detector: which peers are up right now?
 *
 * <p>Every second each node pings every peer's /health. A peer is marked DOWN after
 * {@code failuresToDown} missed pings in a row (or immediately when a real request to it
 * fails), and UP again after one successful ping. Ping-based detection cannot tell "dead" from
 * "slow" or "network partition"; it only says "I can't reach it now". That is fine here
 * because a wrong guess is safe: writes go to a substitute node with a hint, and reads go to
 * the other replica.
 *
 * <p>Production systems use gossip (Cassandra) or a coordination service (ZooKeeper, etcd) so
 * that nodes agree on membership; here each node keeps its own view, which is simpler and
 * enough for 3 nodes.
 */
public final class Membership implements AutoCloseable {
    public enum State { UP, DOWN }

    private final String self;
    private final Map<String, String> peerUrls;            // node id -> base URL (excluding self)
    private final PeerClient client;
    private final int failuresToDown;
    private final Map<String, State> states = new ConcurrentHashMap<>();
    private final Map<String, Integer> misses = new ConcurrentHashMap<>();
    private final Map<String, Long> lastChange = new ConcurrentHashMap<>();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "pulse-membership");
        t.setDaemon(true);
        return t;
    });
    private volatile Consumer<String> onUp = id -> {};

    public Membership(String self, Map<String, String> peerUrls, PeerClient client, int failuresToDown) {
        this.self = self;
        this.peerUrls = peerUrls;
        this.client = client;
        this.failuresToDown = failuresToDown;
        for (String id : peerUrls.keySet()) states.put(id, State.UP);   // optimistic start; first failed ping corrects it
    }

    public void start(long intervalMs) {
        timer.scheduleWithFixedDelay(this::pingAll, 0, intervalMs, TimeUnit.MILLISECONDS);
    }

    /** Called when a peer comes back, so its hints can be replayed straight away. */
    public void onUp(Consumer<String> callback) {
        this.onUp = callback;
    }

    private void pingAll() {
        for (String id : peerUrls.keySet()) {
            boolean ok = client.health(peerUrls.get(id));
            if (ok) {
                misses.put(id, 0);
                if (states.put(id, State.UP) == State.DOWN) {
                    lastChange.put(id, System.currentTimeMillis());
                    onUp.accept(id);
                }
            } else if (misses.merge(id, 1, Integer::sum) >= failuresToDown) {
                markDown(id);
            }
        }
    }

    public boolean isUp(String id) {
        return id.equals(self) || states.getOrDefault(id, State.DOWN) == State.UP;
    }

    /** A request to this peer just failed: stop sending to it until a ping succeeds. */
    public void markDown(String id) {
        if (id.equals(self)) return;
        if (states.put(id, State.DOWN) == State.UP) lastChange.put(id, System.currentTimeMillis());
    }

    public Map<String, String> view() {
        Map<String, String> out = new LinkedHashMap<>();
        out.put(self, "UP (self)");
        for (String id : peerUrls.keySet()) out.put(id, states.get(id).name());
        return out;
    }

    @Override
    public void close() {
        timer.shutdownNow();
    }
}
