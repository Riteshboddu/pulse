package dev.pulse.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class StorageEngineTest {

    @TempDir Path dir;

    private static StorageOptions small() {
        // Tiny memtable so a few thousand points produce several flushes and compactions.
        return StorageOptions.defaults().withMemtableBytes(64 * 1024).withBlockSize(64);
    }

    private static List<Point> points(String series, int from, int to, double offset) {
        List<Point> out = new ArrayList<>();
        for (int i = from; i < to; i++) out.add(new Point(series, "v", i * 1000L, i + offset));
        return out;
    }

    @Test
    void readsBackFromMemtableAndSSTables() throws Exception {
        try (StorageEngine e = StorageEngine.open(dir, small())) {
            for (int i = 0; i < 20; i++) e.write(points("a", i * 500, (i + 1) * 500, 0));
            e.write(points("b", 0, 100, 0));
            e.flush();
            assertThat(e.stats().flushes()).isGreaterThan(1);
            List<Sample> s = e.scan("a|v", 1000 * 1000L, 1010 * 1000L);
            assertThat(s).extracting(Sample::value).containsExactly(1000.0, 1001.0, 1002.0, 1003.0, 1004.0,
                    1005.0, 1006.0, 1007.0, 1008.0, 1009.0);
            assertThat(e.scan("a|v", 0, Long.MAX_VALUE)).hasSize(10_000);
            assertThat(e.scan("missing|v", 0, Long.MAX_VALUE)).isEmpty();
            assertThat(e.keys()).containsExactlyInAnyOrder("a|v", "b|v");
        }
    }

    @Test
    void newestWriteWinsAcrossMemtableFilesAndCompaction() throws Exception {
        try (StorageEngine e = StorageEngine.open(dir, small())) {
            e.write(points("a", 0, 1000, 0));
            e.flush();
            e.write(points("a", 500, 600, 0.5));            // overwrite 100 points in a newer file
            e.flush();
            e.write(points("a", 550, 560, 0.75));           // and 10 again, still in the memtable
            List<Sample> s = e.scan("a|v", 0, Long.MAX_VALUE);
            assertThat(s).hasSize(1000);
            assertThat(s.get(499).value()).isEqualTo(499.0);
            assertThat(s.get(500).value()).isEqualTo(500.5);
            assertThat(s.get(555).value()).isEqualTo(555.75);
            e.compactAll();
            assertThat(e.stats().sstables()).isEqualTo(1);
            List<Sample> after = e.scan("a|v", 0, Long.MAX_VALUE);
            assertThat(after).hasSize(1000);
            assertThat(after.get(500).value()).isEqualTo(500.5);
            assertThat(after.get(555).value()).isEqualTo(555.75);
        }
    }

    @Test
    void backgroundCompactionKeepsTheFileCountBounded() throws Exception {
        try (StorageEngine e = StorageEngine.open(dir, small())) {
            for (int i = 0; i < 200; i++) e.write(points("s" + (i % 7), i * 200, (i + 1) * 200, 0));
            e.flush();
            assertThat(e.stats().compactions()).isGreaterThan(0);
            assertThat(e.stats().sstables()).isLessThan(e.stats().flushes() > 0 ? (int) e.stats().flushes() : 1);
            long total = 0;
            for (int s = 0; s < 7; s++) total += e.scan("s" + s + "|v", 0, Long.MAX_VALUE).size();
            assertThat(total).isEqualTo(40_000);
        }
    }

    @Test
    void recoversEveryAcknowledgedWriteAfterACrash() throws Exception {
        StorageEngine crashed = StorageEngine.open(dir, small());
        for (int i = 0; i < 30; i++) crashed.write(points("a", i * 100, (i + 1) * 100, 0));
        // "Crash": abandon the engine without close(). Its memtable is lost; the WAL is not.
        try (StorageEngine e = StorageEngine.open(dir, small())) {
            assertThat(e.scan("a|v", 0, Long.MAX_VALUE)).hasSize(3000);
        }
    }

    @Test
    void ignoresUnpublishedFilesLeftByACrash() throws Exception {
        try (StorageEngine e = StorageEngine.open(dir, small())) {
            e.write(points("a", 0, 100, 0));
            e.flush();
        }
        Files.writeString(dir.resolve(Manifest.sstName(999)), "half-written garbage");
        Files.writeString(dir.resolve("sst-00001000.sst.tmp"), "garbage");
        try (StorageEngine e = StorageEngine.open(dir, small())) {
            assertThat(e.scan("a|v", 0, Long.MAX_VALUE)).hasSize(100);
        }
        try (Stream<Path> files = Files.list(dir)) {
            assertThat(files.map(p -> p.getFileName().toString()))
                    .noneMatch(n -> n.endsWith(".tmp") || n.equals(Manifest.sstName(999)));
        }
    }

    @Test
    void bloomFilterSkipsFilesWithoutTheKey() throws Exception {
        try (StorageEngine e = StorageEngine.open(dir, small().withCompaction(false))) {
            for (int f = 0; f < 5; f++) {
                e.write(points("only_in_file_" + f, 0, 50, 0));
                e.flush();
            }
            e.scan("only_in_file_3|v", 0, Long.MAX_VALUE);
            assertThat(e.stats().bloomSkips()).isGreaterThanOrEqualTo(3);   // 4 other files, ~1% false positives
        }
    }
}
