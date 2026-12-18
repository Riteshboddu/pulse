package dev.pulse.storage;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * A Bloom filter answers "is this key possibly in the file?" with no false negatives and a
 * tunable rate of false positives, using about 10 bits per key for a 1% error rate.
 *
 * <p>How it works: a bit array of m bits and k hash functions. Adding a key sets k bits.
 * Checking a key looks at the same k bits: if any is 0 the key was never added (certain);
 * if all are 1 it was probably added (some other keys may have set those bits).
 *
 * <p>Sizing (standard formulas, n keys, target false-positive rate p):
 * <pre>
 *   m = -n · ln(p) / (ln 2)²      bits
 *   k = (m / n) · ln 2            hash functions
 * </pre>
 * We use one 64-bit hash split into two 32-bit halves h1, h2 and derive the i-th hash as
 * h1 + i·h2 ("double hashing", Kirsch and Mitzenmacher 2006). This behaves like k independent
 * hashes for this purpose and costs one hash computation instead of k.
 *
 * <p>In Pulse each SSTable has a filter over its series keys. A query for {@code zone_42|orders}
 * skips every file whose filter says "definitely not here" without reading it.
 */
public final class BloomFilter {
    private final long[] bits;
    private final int numBits;
    private final int numHashes;

    private BloomFilter(long[] bits, int numBits, int numHashes) {
        this.bits = bits;
        this.numBits = numBits;
        this.numHashes = numHashes;
    }

    public static BloomFilter create(int expectedKeys, double falsePositiveRate) {
        int n = Math.max(1, expectedKeys);
        int m = (int) Math.ceil(-n * Math.log(falsePositiveRate) / (Math.log(2) * Math.log(2)));
        m = Math.max(64, m);
        int k = Math.max(1, (int) Math.round((double) m / n * Math.log(2)));
        return new BloomFilter(new long[(m + 63) / 64], m, k);
    }

    public void add(String key) {
        long h = hash64(key);
        int h1 = (int) h, h2 = (int) (h >>> 32);
        for (int i = 0; i < numHashes; i++) {
            int bit = Math.floorMod(h1 + i * h2, numBits);
            bits[bit >>> 6] |= 1L << (bit & 63);
        }
    }

    public boolean mightContain(String key) {
        long h = hash64(key);
        int h1 = (int) h, h2 = (int) (h >>> 32);
        for (int i = 0; i < numHashes; i++) {
            int bit = Math.floorMod(h1 + i * h2, numBits);
            if ((bits[bit >>> 6] & (1L << (bit & 63))) == 0) return false;
        }
        return true;
    }

    public int numBits() { return numBits; }
    public int numHashes() { return numHashes; }

    /** FNV-1a 64-bit followed by a finalizer mix (from MurmurHash3) to spread the bits. */
    static long hash64(String key) {
        long h = 0xcbf29ce484222325L;
        for (byte b : key.getBytes(StandardCharsets.UTF_8)) {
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

    public byte[] toBytes() {
        ByteBuffer buf = ByteBuffer.allocate(8 + bits.length * 8);
        buf.putInt(numBits).putInt(numHashes);
        for (long w : bits) buf.putLong(w);
        return buf.array();
    }

    public static BloomFilter fromBytes(ByteBuffer buf) {
        int m = buf.getInt();
        int k = buf.getInt();
        long[] words = new long[(m + 63) / 64];
        for (int i = 0; i < words.length; i++) words[i] = buf.getLong();
        return new BloomFilter(words, m, k);
    }
}
