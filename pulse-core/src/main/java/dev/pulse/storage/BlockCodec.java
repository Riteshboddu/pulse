package dev.pulse.storage;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * Compresses one block of (timestamp, value) pairs, all from the same series key.
 *
 * <p>Two ideas from Facebook's Gorilla paper (VLDB 2015), simplified to whole bytes so the
 * code stays readable:
 *
 * <p><b>Timestamps: delta-of-delta.</b> Points usually arrive at a steady interval, e.g. every
 * 60 000 ms. The first timestamp is stored in full, then the first gap, then for each later
 * point only the change in the gap. A perfectly regular series stores 0 for every point,
 * which is a single byte as a varint.
 * <pre>
 *   ts:     1000  61000  121000  181000  241500
 *   delta:        60000   60000   60000   60500
 *   dod:                      0       0     500      → stored as zigzag varints
 * </pre>
 *
 * <p><b>Values: XOR with the previous value.</b> Consecutive values of a metric are often equal
 * or close, so their 64-bit patterns share most bits. XOR leaves only the differing bits;
 * we store how many trailing zero bits it has (1 byte) and the remaining bits as a varint.
 * An unchanged value costs 1 byte; small integer counts usually cost 2 to 3.
 *
 * <p>Result: a regular series of small counts takes roughly 3 to 4 bytes per point instead of
 * 16. The storage benchmark measures the real number on your data.
 */
public final class BlockCodec {
    private BlockCodec() {}

    public static byte[] encode(long[] ts, double[] values, int n) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(n * 4 + 16);
        VarInts.writeVarLong(out, n);
        if (n == 0) return out.toByteArray();
        VarInts.writeLong(out, ts[0]);
        long prevBits = Double.doubleToRawLongBits(values[0]);
        VarInts.writeLong(out, prevBits);
        long prevDelta = 0;
        for (int i = 1; i < n; i++) {
            long delta = ts[i] - ts[i - 1];
            VarInts.writeVarLong(out, VarInts.zigZag(delta - prevDelta));
            prevDelta = delta;

            long bits = Double.doubleToRawLongBits(values[i]);
            long xor = bits ^ prevBits;
            if (xor == 0) {
                out.write(64);                          // "same as before"
            } else {
                int tz = Long.numberOfTrailingZeros(xor);
                out.write(tz);
                VarInts.writeVarLong(out, xor >>> tz);
            }
            prevBits = bits;
        }
        return out.toByteArray();
    }

    /** Decodes a block into the given arrays (sized by {@link #count}). */
    public static int decode(ByteBuffer in, long[] ts, double[] values) {
        int n = (int) VarInts.readVarLong(in);
        if (n == 0) return 0;
        ts[0] = in.getLong();
        long prevBits = in.getLong();
        values[0] = Double.longBitsToDouble(prevBits);
        long prevDelta = 0;
        for (int i = 1; i < n; i++) {
            long delta = prevDelta + VarInts.unZigZag(VarInts.readVarLong(in));
            ts[i] = ts[i - 1] + delta;
            prevDelta = delta;

            int tz = in.get() & 0xff;
            long bits = tz == 64 ? prevBits : prevBits ^ (VarInts.readVarLong(in) << tz);
            values[i] = Double.longBitsToDouble(bits);
            prevBits = bits;
        }
        return n;
    }

    public static int count(ByteBuffer in) {
        return (int) VarInts.readVarLong(in.duplicate());
    }
}
