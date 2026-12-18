package dev.pulse.storage;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BloomFilterTest {

    @Test
    void neverForgetsAKeyAndHasAboutOnePercentFalsePositives() {
        BloomFilter f = BloomFilter.create(10_000, 0.01);
        for (int i = 0; i < 10_000; i++) f.add("zone_" + i + "|orders");
        for (int i = 0; i < 10_000; i++) assertThat(f.mightContain("zone_" + i + "|orders")).isTrue();

        int falsePositives = 0;
        for (int i = 10_000; i < 110_000; i++) if (f.mightContain("zone_" + i + "|orders")) falsePositives++;
        double rate = falsePositives / 100_000.0;
        assertThat(rate).isLessThan(0.02);          // designed for 1%; allow some slack
        assertThat(f.numHashes()).isEqualTo(7);     // k = (m/n) ln 2 ≈ 9.59 × 0.693
    }

    @Test
    void survivesSerialization() {
        BloomFilter f = BloomFilter.create(100, 0.01);
        f.add("a|b");
        BloomFilter g = BloomFilter.fromBytes(java.nio.ByteBuffer.wrap(f.toBytes()));
        assertThat(g.mightContain("a|b")).isTrue();
        assertThat(g.numBits()).isEqualTo(f.numBits());
    }
}
