package org.urlshortener;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

public final class Base62Encoder {
    private static final String ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    private static final int BASE = 62;

    // 40-bit domain (2 x 20-bit halves) -> ~1.1 trillion IDs encoded as 6-7 chars
    static final int SMALL_HALF_BITS = 20;
    static final long SMALL_HALF_MASK = (1L << SMALL_HALF_BITS) - 1L;
    static final long SMALL_DOMAIN_LIMIT = 1L << (SMALL_HALF_BITS * 2);

    // Fallback 62-bit domain (2 x 31-bit halves) with cycle-walking above 2^40
    private static final int LARGE_HALF_BITS = 31;
    private static final long LARGE_HALF_MASK = (1L << LARGE_HALF_BITS) - 1L;
    private static final long LARGE_FULL_MASK = (1L << (LARGE_HALF_BITS * 2)) - 1L;

    private static final long MAX_ID = 1L << (LARGE_HALF_BITS * 2); // 2^62 (~4.6 quintillion)

    private static final int ROUNDS = 4;

    private Base62Encoder() {}

    public static long[] deriveRoundKeys(String secret) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("Secret key must not be null or blank");
        }
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            byte[] hash = sha256.digest(secret.getBytes(StandardCharsets.UTF_8));
            ByteBuffer buf = ByteBuffer.wrap(hash);
            long[] keys = new long[ROUNDS];
            for (int i = 0; i < ROUNDS; i++) {
                keys[i] = buf.getLong();
            }
            return keys;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static String encode(long id, long[] roundKeys) {
        if (id < 0 || id >= MAX_ID ) {
            throw new IllegalArgumentException("ID must be in range [0, 2^62)");
        }
        long scrambled = scramble(id, roundKeys);
        if (scrambled == 0) {
            return "0";
        }
        StringBuilder sb = new StringBuilder(11);
        while (scrambled > 0) {
            int rem = (int) (scrambled % BASE);
            sb.append(ALPHABET.charAt(rem));
            scrambled /= BASE;
        }
        return sb.reverse().toString();
    }

    static String encode(long id, String secretKey) {
        return encode(id, deriveRoundKeys(secretKey));
    }

    static long scramble(long id, long[] roundKeys) {
        if (id < SMALL_DOMAIN_LIMIT) {
            return feistel(id, SMALL_HALF_BITS, SMALL_HALF_MASK, roundKeys, true);
        }
        long highBit = id & ~LARGE_FULL_MASK;
        long v = id & LARGE_FULL_MASK;
        do {
            v = feistel(v, LARGE_HALF_BITS, LARGE_HALF_MASK, roundKeys, true);
        } while (v < SMALL_DOMAIN_LIMIT);
        return highBit | v;
    }

    static long unscramble(long scrambled, long[] roundKeys) {
        if (scrambled < SMALL_DOMAIN_LIMIT) {
            return feistel(scrambled, SMALL_HALF_BITS, SMALL_HALF_MASK, roundKeys, false);
        }
        long highBit = scrambled & ~LARGE_FULL_MASK;
        long v = scrambled & LARGE_FULL_MASK;
        do {
            v = feistel(v, LARGE_HALF_BITS, LARGE_HALF_MASK, roundKeys, false);
        } while (v < SMALL_DOMAIN_LIMIT);
        return highBit | v;
    }

    private static long feistel(long value, int halfBits, long halfMask, long[] roundKeys, boolean forward) {
        long left = (value >>> halfBits) & halfMask;
        long right = value & halfMask;

        if (forward) {
            for (long key : roundKeys) {
                long nextLeft = right;
                long nextRight = left ^ roundFunction(right, key, halfMask);
                left = nextLeft;
                right = nextRight;
            }
        } else {
            for (int i = roundKeys.length - 1; i >= 0; i--) {
                long prevRight = left;
                long prevLeft = right ^ roundFunction(prevRight, roundKeys[i], halfMask);
                left = prevLeft;
                right = prevRight;
            }
        }
        return (left << halfBits) | right;
    }

    private static long roundFunction(long half, long key, long mask) {
        long mixed = ((half ^ key) * 0x9E3779B97F4A7C15L);
        mixed ^= (mixed >>> 23);
        mixed *= 0xBF58476D1CE4E5B9L;
        mixed ^= (mixed >>> 27);
        return mixed & mask;
    }
}