package dev.pulse.server.cluster;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;

/**
 * Consistent hashing: decides which nodes store a series.
 *
 * <p>Hash every node onto a circle of 2^64 positions, many times each ("virtual nodes"). Hash
 * the series name onto the same circle and walk clockwise: the first node you meet is the
 * primary owner, the next DIFFERENT node holds the second copy, and so on.
 *
 * <pre>
 *            pulse-1#7
 *        ·              ·  pulse-3#2
 *   pulse-2#4    zone_42 ●──► walk clockwise: pulse-3 (primary), then pulse-1 (replica)
 *        ·              ·
 *            pulse-1#19
 * </pre>
 *
 * <p>Why not {@code hash(series) % N}? Adding a fourth node would change the owner of about
 * 3/4 of all series and force them all to move. With consistent hashing only about 1/4 move:
 * the ranges the new node takes over. Virtual nodes (64 per node here) spread each node's
 * share evenly and, when a node dies, spread its load over ALL survivors instead of one
 * neighbour.
 *
 * <p>Cost: lookup is O(log V) with a sorted map of V = nodes × vnodes positions.
 * Immutable after construction, so it is safe to share between threads.
 */
public final class HashRing {
    private final NavigableMap<Long, String> ring = new TreeMap<>();
    private final Set<String> nodes;

    public HashRing(Collection<String> nodeIds, int virtualNodes) {
        this.nodes = new LinkedHashSet<>(nodeIds);
        for (String id : nodeIds) {
            for (int v = 0; v < virtualNodes; v++) ring.put(hash(id + "#" + v), id);
        }
    }

    /**
     * All nodes in the order this series prefers them: the first {@code replicationFactor}
     * are its replicas, the rest are fallbacks used for hinted handoff when a replica is down.
     */
    public List<String> preferenceList(String series) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        long h = hash(series);
        for (Map.Entry<Long, String> e : ring.tailMap(h, true).entrySet()) {
            out.add(e.getValue());
            if (out.size() == nodes.size()) return new ArrayList<>(out);
        }
        for (Map.Entry<Long, String> e : ring.headMap(h, false).entrySet()) {   // wrap around the circle
            out.add(e.getValue());
            if (out.size() == nodes.size()) break;
        }
        return new ArrayList<>(out);
    }

    public List<String> replicas(String series, int replicationFactor) {
        List<String> pref = preferenceList(series);
        return pref.subList(0, Math.min(replicationFactor, pref.size()));
    }

    public Set<String> nodes() {
        return nodes;
    }

    /** 64-bit FNV-1a with a final mix, so similar names ("pulse-1#1", "pulse-1#2") land far apart. */
    static long hash(String s) {
        long h = 0xcbf29ce484222325L;
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            h ^= (b & 0xff);
            h *= 0x100000001b3L;
        }
        h ^= h >>> 33;
        h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33;
        h *= 0xc4ceb9fe1a85ec53L;
        h ^= h >>> 33;
        return h;
    }
}
