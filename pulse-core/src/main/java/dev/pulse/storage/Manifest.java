package dev.pulse.storage;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * The list of live SSTable files: the single source of truth for "what is in the database".
 *
 * <p>Flush and compaction create new files and make old ones obsolete. If we crashed between
 * those steps without a manifest, startup could not tell a finished file from a leftover. So
 * the change is published by rewriting this small text file atomically (write a temp file,
 * fsync, rename over the old one). Files on disk but not in the manifest are garbage and are
 * deleted at startup.
 *
 * <p>Tables are listed newest first. Age order matters: when two files hold the same
 * (key, timestamp), the newer file's value wins.
 * <pre>
 *   next-seq 42
 *   sst 41
 *   sst 37
 * </pre>
 */
public final class Manifest {
    public static final String FILE = "MANIFEST";

    private Manifest() {}

    public record State(long nextSeq, List<Long> tables) {}

    public static State read(Path dir) throws IOException {
        Path p = dir.resolve(FILE);
        if (!Files.exists(p)) return new State(1, List.of());
        long next = 1;
        List<Long> tables = new ArrayList<>();
        for (String line : Files.readAllLines(p)) {
            String[] parts = line.trim().split(" ");
            if (parts.length != 2) continue;
            if (parts[0].equals("next-seq")) next = Long.parseLong(parts[1]);
            else if (parts[0].equals("sst")) tables.add(Long.parseLong(parts[1]));
        }
        return new State(next, tables);
    }

    public static void write(Path dir, long nextSeq, List<Long> tables) throws IOException {
        StringBuilder sb = new StringBuilder("next-seq ").append(nextSeq).append('\n');
        for (long t : tables) sb.append("sst ").append(t).append('\n');
        Path tmp = dir.resolve(FILE + ".tmp");
        Files.writeString(tmp, sb.toString());
        try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
            ch.force(true);
        }
        Files.move(tmp, dir.resolve(FILE), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        SSTableWriter.fsyncDirectory(dir);
    }

    public static String sstName(long seq) {
        return String.format("sst-%08d.sst", seq);
    }

    public static String walName(long seq) {
        return String.format("wal-%08d.log", seq);
    }
}
