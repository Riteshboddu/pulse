package dev.pulse.storage;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

class BlockCodecTest {

    @Test
    void roundTripsIrregularData() {
        Random r = new Random(1);
        int n = 1000;
        long[] ts = new long[n];
        double[] v = new double[n];
        long t = 1_700_000_000_000L;
        for (int i = 0; i < n; i++) {
            t += 1 + r.nextInt(100_000);
            ts[i] = t;
            v[i] = r.nextGaussian() * 1e6;
        }
        long[] ts2 = new long[n];
        double[] v2 = new double[n];
        int got = BlockCodec.decode(ByteBuffer.wrap(BlockCodec.encode(ts, v, n)), ts2, v2);
        assertThat(got).isEqualTo(n);
        assertThat(ts2).containsExactly(ts);
        assertThat(v2).containsExactly(v);
    }

    @Test
    void regularCountsCompressWell() {
        int n = 1000;
        long[] ts = new long[n];
        double[] v = new double[n];
        Random r = new Random(2);
        for (int i = 0; i < n; i++) {
            ts[i] = 1_700_000_000_000L + i * 60_000L;   // one point per minute
            v[i] = r.nextInt(20);                       // small integer counts
        }
        byte[] enc = BlockCodec.encode(ts, v, n);
        assertThat((double) enc.length / n).isLessThan(5.0);   // vs 16 bytes raw
    }
}
