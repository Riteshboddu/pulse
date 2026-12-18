package dev.pulse.storage;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Variable-length integer encoding (the same scheme as Protocol Buffers and LevelDB).
 *
 * <p>Each byte carries 7 bits of the number; the top bit says "more bytes follow". Small
 * numbers take 1 byte instead of 8. Time series are full of small numbers (the gap between
 * two timestamps, or the change in that gap), so this is where most of the compression comes
 * from.
 *
 * <p>ZigZag maps signed to unsigned so that small negative numbers stay small:
 * 0→0, -1→1, 1→2, -2→3 ... Without it, -1 would be a 10-byte varint.
 */
public final class VarInts {
    private VarInts() {}

    public static void writeVarLong(ByteArrayOutputStream out, long v) {
        while ((v & ~0x7FL) != 0) {
            out.write((int) ((v & 0x7F) | 0x80));
            v >>>= 7;
        }
        out.write((int) v);
    }

    public static long readVarLong(ByteBuffer in) {
        long result = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            byte b = in.get();
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return result;
        }
        throw new IllegalStateException("malformed varint");
    }

    public static long zigZag(long v) {
        return (v << 1) ^ (v >> 63);
    }

    public static long unZigZag(long v) {
        return (v >>> 1) ^ -(v & 1);
    }

    public static void writeString(ByteArrayOutputStream out, String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        writeVarLong(out, bytes.length);
        out.writeBytes(bytes);
    }

    public static String readString(ByteBuffer in) {
        int len = (int) readVarLong(in);
        byte[] bytes = new byte[len];
        in.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    public static void writeLong(ByteArrayOutputStream out, long v) {
        for (int i = 7; i >= 0; i--) out.write((int) (v >>> (i * 8)));
    }
}
