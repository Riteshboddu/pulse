package dev.pulse.bench;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

/** Appends one CSV line per measurement to bench/results/, with date and machine, so runs are never retyped by hand. */
final class Results {
    private static final java.util.Set<String> ANNOUNCED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private Results() {}

    static void append(String file, String header, String line) {
        try {
            Path p = Path.of("bench/results", file);
            Files.createDirectories(p.getParent());
            if (!Files.exists(p)) Files.writeString(p, "date,host,cores," + header + "\n");
            String host;
            try { host = InetAddress.getLocalHost().getHostName(); } catch (Exception e) { host = "unknown"; }
            Files.writeString(p, Instant.now() + "," + host + "," + Runtime.getRuntime().availableProcessors() + "," + line + "\n",
                    StandardOpenOption.APPEND);
            if (ANNOUNCED.add(file)) System.out.println("  (results appended to " + p + ")");
        } catch (IOException e) {
            System.err.println("could not write results: " + e);
        }
    }
}
