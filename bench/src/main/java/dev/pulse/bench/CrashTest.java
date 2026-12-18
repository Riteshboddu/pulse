package dev.pulse.bench;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Durability test: start a real node process, write to it from several threads, kill it with
 * SIGKILL at a random moment, restart it, and check that EVERY acknowledged point is there.
 * Repeat N times on the same data directory.
 *
 * <pre>
 *   ./gradlew :bench:crash                         100 crashes (builds the node jar first)
 *   ./gradlew :bench:crash -Pargs="--iterations 20 --min-ms 200 --max-ms 1500"
 * </pre>
 *
 * The node runs with a 1 MB memtable so crashes also land in the middle of flushes and
 * compactions, not just WAL appends.
 *
 * How "lost" is counted exactly: each writer thread owns one series and never reuses a
 * timestamp. Acknowledged batches form contiguous timestamp intervals; a failed or
 * unanswered batch is never inside an acknowledged interval. So for each interval [a, b),
 * {@code count(v) WHERE time >= a AND time < b} must be exactly b − a.
 *
 * Honest limit: SIGKILL kills the process, not the machine. Data the OS had accepted but not
 * yet written to the disk survives a process kill. The fsync path is what protects against
 * power loss, and this test cannot prove that; see docs/measuring.md.
 */
public final class CrashTest {

    public static void main(String[] args) throws Exception {
        Args a = new Args(args);
        int iterations = a.integer("iterations", 100);
        int writers = a.integer("writers", 4);
        int batch = a.integer("batch", 50);
        int pauseMs = a.integer("pause-ms", 10);
        int minMs = a.integer("min-ms", 300), maxMs = a.integer("max-ms", 3000);
        int port = a.integer("port", 7990);
        Path dir = Path.of(a.str("dir", "build/crash-test"));
        String jar = a.str("jar", System.getProperty("pulse.jar", "pulse-server/build/libs/pulse-node.jar"));
        String url = "http://localhost:" + port;
        long seed = a.lng("seed", 42);

        StorageBench.deleteTreeIfExists(dir);
        Files.createDirectories(dir);
        PulseHttp http = new PulseHttp();
        Random rnd = new Random(seed);
        long baseTs = 1_767_225_600_000L;
        long[] next = new long[writers];
        List<List<long[]>> acked = new ArrayList<>();     // per writer: merged acknowledged intervals
        for (int w = 0; w < writers; w++) acked.add(new ArrayList<>());
        Stats recovery = new Stats();
        long totalAcked = 0, lost = 0;
        int tornTails = 0;

        System.out.printf("Crash test: %d iterations, %d writers, kill -9 after %d..%d ms, node jar %s%n", iterations, writers, minMs, maxMs, jar);
        for (int it = 1; it <= iterations; it++) {
            Path log = dir.resolve("node.log");
            long launched = System.nanoTime();
            Process node = new ProcessBuilder("java", "-Xmx512m", "-jar", jar, "--node-id", "crash", "--port", String.valueOf(port),
                    "--data-dir", dir.resolve("data").toString(), "--peers", "", "--memtable-mb", "1", "--fsync", "always")
                    .redirectErrorStream(true).redirectOutput(log.toFile()).start();
            while (!http.healthy(url)) {
                if (!node.isAlive()) throw new IllegalStateException("node exited during startup, see " + log + ":\n" + Files.readString(log));
                Thread.sleep(20);
            }
            recovery.add((System.nanoTime() - launched) / 1e6);
            String out = Files.readString(log);
            if (out.contains("torn tails ignored") && !out.contains("(0 torn tails ignored)")) tornTails++;

            // Check everything acknowledged so far survived the previous crash.
            long[] newAcked = {0};
            lost += verify(http, url, acked, it == iterations);

            AtomicBoolean stop = new AtomicBoolean();
            List<Thread> threads = new ArrayList<>();
            for (int w = 0; w < writers; w++) {
                final int wid = w;
                threads.add(Thread.ofPlatform().start(() -> {
                    while (!stop.get()) {
                        long from = baseTs + next[wid];
                        StringBuilder sb = new StringBuilder();
                        for (int k = 0; k < batch; k++) sb.append("crash_").append(wid).append(" v=").append(k).append(' ').append(from + k).append('\n');
                        next[wid] += batch;
                        int status;
                        try { status = http.write(url, sb.toString()); } catch (Exception e) { status = -1; }
                        if (status == 204) {
                            List<long[]> iv = acked.get(wid);
                            synchronized (iv) {
                                long[] lastIv = iv.isEmpty() ? null : iv.get(iv.size() - 1);
                                if (lastIv != null && lastIv[1] == from) lastIv[1] = from + batch;
                                else iv.add(new long[]{from, from + batch});
                            }
                            synchronized (newAcked) { newAcked[0] += batch; }
                        } else {
                            return;                                  // the node is gone; this thread is done
                        }
                        try { Thread.sleep(pauseMs); } catch (InterruptedException e) { return; }
                    }
                }));
            }
            Thread.sleep(minMs + rnd.nextInt(Math.max(1, maxMs - minMs)));
            node.destroyForcibly();                                  // SIGKILL: no shutdown hook, no close()
            node.waitFor();
            stop.set(true);
            for (Thread t : threads) t.join();
            totalAcked += newAcked[0];
            if (it % 10 == 0 || it == iterations) {
                System.out.printf("  after %3d crashes: %,d points acknowledged, %d lost so far, startup p50 %.0f ms%n",
                        it, totalAcked, lost, recovery.percentile(50));
            }
        }
        // Final restart and a full check of every interval ever acknowledged.
        Process node = new ProcessBuilder("java", "-Xmx512m", "-jar", jar, "--node-id", "crash", "--port", String.valueOf(port),
                "--data-dir", dir.resolve("data").toString(), "--peers", "", "--fsync", "always")
                .redirectErrorStream(true).redirectOutput(dir.resolve("node.log").toFile()).start();
        try {
            while (!http.healthy(url)) Thread.sleep(20);
            lost = verify(http, url, acked, true);
        } finally {
            node.destroy();
            node.waitFor();
        }
        System.out.printf("%nResult: %d kill -9 crashes, %,d acknowledged points, %d lost. Restarts that found a torn WAL tail: %d. "
                + "Startup to healthy (JVM start + recovery): p50 %.0f ms, p99 %.0f ms%n",
                iterations, totalAcked, lost, tornTails, recovery.percentile(50), recovery.percentile(99));
        Results.append("crash.csv", "iterations,acked_points,lost,torn_tail_restarts,startup_p50_ms,startup_p99_ms",
                iterations + "," + totalAcked + "," + lost + "," + tornTails + "," + recovery.percentile(50) + "," + recovery.percentile(99));
        if (lost > 0) System.exit(1);
    }

    /** Counts acknowledged points that are missing. Checks only the newest interval per writer unless {@code all}. */
    private static long verify(PulseHttp http, String url, List<List<long[]>> acked, boolean all) throws Exception {
        long missing = 0;
        for (int w = 0; w < acked.size(); w++) {
            List<long[]> iv = acked.get(w);
            List<long[]> toCheck;
            synchronized (iv) {
                toCheck = all ? new ArrayList<>(iv) : iv.isEmpty() ? List.of() : List.of(iv.get(iv.size() - 1).clone());
            }
            for (long[] r : toCheck) {
                JsonNode res = http.query(url, "SELECT count(v) FROM crash_" + w + " WHERE time >= " + r[0] + " AND time < " + r[1],
                        Duration.ofSeconds(60));
                long have = res.get("series").isEmpty() ? 0 : res.get("series").get(0).get("rows").get(0).get(1).asLong();
                if (have != r[1] - r[0]) {
                    System.out.printf("  LOST: crash_%d [%d, %d): expected %d points, found %d%n", w, r[0], r[1], r[1] - r[0], have);
                    missing += Math.max(0, (r[1] - r[0]) - have);
                }
            }
        }
        return missing;
    }
}
