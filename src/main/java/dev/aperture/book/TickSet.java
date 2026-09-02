package dev.aperture.book;

/**
 * A three-level hierarchical bit set over the price ladder, used to answer
 * "which is the highest occupied bid tick / lowest occupied ask tick" in a
 * bounded number of word probes rather than by scanning the ladder.
 *
 * <p>Layout, for a ladder of {@code n} ticks:
 * <pre>
 *   L0: n/64   words -- one bit per tick    (tick t occupied)
 *   L1: n/4096 words -- one bit per L0 word (that L0 word is non-zero)
 *   L2: n/2^18 words -- one bit per L1 word (that L1 word is non-zero)
 * </pre>
 * For the default 1,048,576-tick ladder that is 16384 / 256 / 4 words. A
 * {@link #nextSetBit} or {@link #prevSetBit} touches at most three summary words
 * plus a bounded scan of L2 (4 words at the default size), so top-of-book lookup
 * is constant-time with respect to the number of resting orders and to how far
 * the price has to travel across empty ladder.
 *
 * <p>All operations are allocation-free.
 */
public final class TickSet {

    private static final int WORD_BITS = 64;

    private final int capacity;
    private final long[] l0;
    private final long[] l1;
    private final long[] l2;

    public TickSet(int capacity) {
        if (capacity <= 0) throw new IllegalArgumentException("capacity must be positive");
        this.capacity = capacity;
        int w0 = (capacity + 63) >>> 6;
        int w1 = (w0 + 63) >>> 6;
        int w2 = (w1 + 63) >>> 6;
        this.l0 = new long[w0];
        this.l1 = new long[w1];
        this.l2 = new long[w2];
    }

    public int capacity() {
        return capacity;
    }

    public void set(int i) {
        int w0 = i >>> 6;
        l0[w0] |= 1L << i;              // Java masks the shift by 63 for us
        int w1 = w0 >>> 6;
        l1[w1] |= 1L << w0;
        l2[w1 >>> 6] |= 1L << w1;
    }

    public void clear(int i) {
        int w0 = i >>> 6;
        long v0 = l0[w0] & ~(1L << i);
        l0[w0] = v0;
        if (v0 != 0L) return;
        int w1 = w0 >>> 6;
        long v1 = l1[w1] & ~(1L << w0);
        l1[w1] = v1;
        if (v1 != 0L) return;
        int w2 = w1 >>> 6;
        l2[w2] &= ~(1L << w1);
    }

    public boolean get(int i) {
        return (l0[i >>> 6] & (1L << i)) != 0L;
    }

    public void clearAll() {
        java.util.Arrays.fill(l0, 0L);
        java.util.Arrays.fill(l1, 0L);
        java.util.Arrays.fill(l2, 0L);
    }

    public boolean isEmpty() {
        for (int i = 0; i < l2.length; i++) if (l2[i] != 0L) return false;
        return true;
    }

    /** Lowest set bit at index {@code >= from}, or -1. */
    public int nextSetBit(int from) {
        if (from < 0) from = 0;
        if (from >= capacity) return -1;

        int w0 = from >>> 6;
        long word = l0[w0] & (-1L << from);
        if (word != 0L) return (w0 << 6) + Long.numberOfTrailingZeros(word);

        int w1 = w0 >>> 6;
        int b1 = (w0 & 63) + 1;
        if (b1 < 64) {
            long s1 = l1[w1] & (-1L << b1);
            if (s1 != 0L) {
                int nw0 = (w1 << 6) + Long.numberOfTrailingZeros(s1);
                return (nw0 << 6) + Long.numberOfTrailingZeros(l0[nw0]);
            }
        }

        int w2 = w1 >>> 6;
        int b2 = (w1 & 63) + 1;
        if (b2 < 64) {
            long s2 = l2[w2] & (-1L << b2);
            if (s2 != 0L) {
                int nw1 = (w2 << 6) + Long.numberOfTrailingZeros(s2);
                int nw0 = (nw1 << 6) + Long.numberOfTrailingZeros(l1[nw1]);
                return (nw0 << 6) + Long.numberOfTrailingZeros(l0[nw0]);
            }
        }

        for (int k = w2 + 1; k < l2.length; k++) {
            long s2 = l2[k];
            if (s2 != 0L) {
                int nw1 = (k << 6) + Long.numberOfTrailingZeros(s2);
                int nw0 = (nw1 << 6) + Long.numberOfTrailingZeros(l1[nw1]);
                return (nw0 << 6) + Long.numberOfTrailingZeros(l0[nw0]);
            }
        }
        return -1;
    }

    /** Highest set bit at index {@code <= from}, or -1. */
    public int prevSetBit(int from) {
        if (from >= capacity) from = capacity - 1;
        if (from < 0) return -1;

        int w0 = from >>> 6;
        long word = l0[w0] & maskUpTo(from & 63);
        if (word != 0L) return (w0 << 6) + 63 - Long.numberOfLeadingZeros(word);

        int w1 = w0 >>> 6;
        int b1 = (w0 & 63) - 1;
        if (b1 >= 0) {
            long s1 = l1[w1] & maskUpTo(b1);
            if (s1 != 0L) {
                int pw0 = (w1 << 6) + 63 - Long.numberOfLeadingZeros(s1);
                return (pw0 << 6) + 63 - Long.numberOfLeadingZeros(l0[pw0]);
            }
        }

        int w2 = w1 >>> 6;
        int b2 = (w1 & 63) - 1;
        if (b2 >= 0) {
            long s2 = l2[w2] & maskUpTo(b2);
            if (s2 != 0L) {
                int pw1 = (w2 << 6) + 63 - Long.numberOfLeadingZeros(s2);
                int pw0 = (pw1 << 6) + 63 - Long.numberOfLeadingZeros(l1[pw1]);
                return (pw0 << 6) + 63 - Long.numberOfLeadingZeros(l0[pw0]);
            }
        }

        for (int k = w2 - 1; k >= 0; k--) {
            long s2 = l2[k];
            if (s2 != 0L) {
                int pw1 = (k << 6) + 63 - Long.numberOfLeadingZeros(s2);
                int pw0 = (pw1 << 6) + 63 - Long.numberOfLeadingZeros(l1[pw1]);
                return (pw0 << 6) + 63 - Long.numberOfLeadingZeros(l0[pw0]);
            }
        }
        return -1;
    }

    /** Mask with bits 0..b inclusive set. {@code b} must be in [0,63]. */
    private static long maskUpTo(int b) {
        return b == 63 ? -1L : (1L << (b + 1)) - 1L;
    }
}
