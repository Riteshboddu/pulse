package dev.pulse.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class WriteAheadLogTest {

    @TempDir Path dir;

    private Path writeThreeRecords() throws Exception {
        Path p = dir.resolve("wal.log");
        try (WriteAheadLog wal = WriteAheadLog.open(p, WriteAheadLog.SyncMode.ALWAYS)) {
            for (int i = 0; i < 3; i++) {
                long pos = wal.append(WriteAheadLog.encode(List.of(new Entry("s|f", i, i * 1.5))));
                wal.sync(pos);
            }
        }
        return p;
    }

    @Test
    void replaysEveryRecord() throws Exception {
        List<Entry> got = new ArrayList<>();
        WriteAheadLog.ReplayResult r = WriteAheadLog.replay(writeThreeRecords(), b -> got.addAll(WriteAheadLog.decode(b)));
        assertThat(r.records()).isEqualTo(3);
        assertThat(r.tornTail()).isFalse();
        assertThat(got).extracting(Entry::value).containsExactly(0.0, 1.5, 3.0);
    }

    @Test
    void stopsAtATornWrite() throws Exception {
        Path p = writeThreeRecords();
        long size = Files.size(p);
        try (RandomAccessFile f = new RandomAccessFile(p.toFile(), "rw")) {
            f.setLength(size - 3);                         // the crash cut the last record short
        }
        List<Entry> got = new ArrayList<>();
        WriteAheadLog.ReplayResult r = WriteAheadLog.replay(p, b -> got.addAll(WriteAheadLog.decode(b)));
        assertThat(r.records()).isEqualTo(2);
        assertThat(r.tornTail()).isTrue();
    }

    @Test
    void stopsAtACorruptRecord() throws Exception {
        Path p = writeThreeRecords();
        try (RandomAccessFile f = new RandomAccessFile(p.toFile(), "rw")) {
            f.seek(Files.size(p) - 1);
            f.write(0x7f);                                  // flip bits inside the last payload
        }
        WriteAheadLog.ReplayResult r = WriteAheadLog.replay(p, b -> {});
        assertThat(r.records()).isEqualTo(2);
        assertThat(r.tornTail()).isTrue();
    }
}
