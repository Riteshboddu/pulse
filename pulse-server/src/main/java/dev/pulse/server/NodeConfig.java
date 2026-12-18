package dev.pulse.server;

import dev.pulse.storage.WriteAheadLog;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Node settings, read from environment variables (Docker-friendly) with command-line
 * overrides ({@code --port 7001}). Every setting has a default so one node runs with no setup.
 *
 * <pre>
 *   PULSE_NODE_ID           pulse-1
 *   PULSE_PORT              7001
 *   PULSE_DATA_DIR          ./data/&lt;node id&gt;
 *   PULSE_PEERS             pulse-1=http://pulse-1:7001,pulse-2=http://pulse-2:7002,...  (empty = single node)
 *   PULSE_REPLICATION       2        copies of every write
 *   PULSE_VNODES            64       virtual nodes per node on the hash ring
 *   PULSE_FSYNC             always   or none (faster, loses the last writes on power failure)
 *   PULSE_READ_MODE         all      ask every live replica and keep the most complete answer; "one" = first replica
 *   PULSE_FORECAST_THREADS  number of CPU cores
 *   PULSE_MEMTABLE_MB       8
 * </pre>
 */
public record NodeConfig(String nodeId, int port, Path dataDir, Map<String, String> nodes, int replication,
                         int vnodes, WriteAheadLog.SyncMode syncMode, boolean readAllReplicas,
                         int forecastThreads, long memtableBytes) {

    public static NodeConfig load(String[] args) {
        Map<String, String> s = new HashMap<>(System.getenv());
        for (int i = 0; i + 1 < args.length; i += 2) {
            if (!args[i].startsWith("--")) throw new IllegalArgumentException("expected --option value, got " + args[i]);
            s.put("PULSE_" + args[i].substring(2).toUpperCase().replace('-', '_'), args[i + 1]);
        }
        String id = s.getOrDefault("PULSE_NODE_ID", "pulse-1");
        int port = Integer.parseInt(s.getOrDefault("PULSE_PORT", "7001"));
        Map<String, String> nodes = new LinkedHashMap<>();
        String peers = s.getOrDefault("PULSE_PEERS", "");
        for (String p : peers.split(",")) {
            if (p.isBlank()) continue;
            String[] kv = p.trim().split("=", 2);
            nodes.put(kv[0], kv[1].replaceAll("/$", ""));
        }
        nodes.putIfAbsent(id, "http://localhost:" + port);
        return new NodeConfig(id, port,
                Path.of(s.getOrDefault("PULSE_DATA_DIR", "data/" + id)),
                nodes,
                Integer.parseInt(s.getOrDefault("PULSE_REPLICATION", "2")),
                Integer.parseInt(s.getOrDefault("PULSE_VNODES", "64")),
                s.getOrDefault("PULSE_FSYNC", "always").equalsIgnoreCase("none") ? WriteAheadLog.SyncMode.NONE : WriteAheadLog.SyncMode.ALWAYS,
                !s.getOrDefault("PULSE_READ_MODE", "all").equalsIgnoreCase("one"),
                Integer.parseInt(s.getOrDefault("PULSE_FORECAST_THREADS", String.valueOf(Runtime.getRuntime().availableProcessors()))),
                Long.parseLong(s.getOrDefault("PULSE_MEMTABLE_MB", "8")) << 20);
    }
}
