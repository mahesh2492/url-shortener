package org.urlshortener;

public final class Base62Encoder {
    private static final String ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    private static final int BASE = 62;
    private static final int HALF_BITS = 31;
    private static final long HALF_MASK = (1L << HALF_BITS) - 1L;
    private static final long FULL_MASK = (1L << (HALF_BITS * 2)) - 1L;
    private static final long[] ROUND_KEYS = {0x2545F491L, 0x4F6CDD1DL, 0x5DEECE66L};

    private Base62Encoder() {}

    public static String encode(long id) {
        if (id < 0) {
            throw new IllegalArgumentException("ID must be non-negative");
        }
        long scrambled = scramble(id);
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

    static long scramble(long id) {
        long highBit = id & ~FULL_MASK; // Preserve bit 62 untouched so range stays [0, Long.MAX_VALUE]
        long left = (id >>> HALF_BITS) & HALF_MASK;
        long right = id & HALF_MASK;

        for (long key : ROUND_KEYS) {
            long nextLeft = right;
            long nextRight = left ^ roundFunction(right, key);
            left = nextLeft;
            right = nextRight;
        }
        return highBit | (left << HALF_BITS) | right;
    }

    static long unscramble(long scrambled) {
        long highBit = scrambled & ~FULL_MASK;
        long left = (scrambled >>> HALF_BITS) & HALF_MASK;
        long right = scrambled & HALF_MASK;

        for (int i = ROUND_KEYS.length - 1; i >= 0; i--) {
            long prevRight = left;
            long prevLeft = right ^ roundFunction(prevRight, ROUND_KEYS[i]);
            left = prevLeft;
            right = prevRight;
        }
        return highBit | (left << HALF_BITS) | right;
    }

    private static long roundFunction(long half, long key) {
        long mixed = ((half ^ key) * 0x45d9f3bL);
        mixed ^= (mixed >>> 16);
        return mixed & HALF_MASK;
    }
}