package dev.aperture.book;

/**
 * Fixed-capacity open-addressing {@code long -> int} hash map with linear probing
 * and backward-shift deletion. This is the orderId to order-slot index that makes
 * cancel-by-id O(1).
 *
 * <p>Design notes that matter for the hot path:
 * <ul>
 *   <li>Two parallel primitive arrays, so a probe is one {@code long[]} load and,
 *       on a hit, one {@code int[]} load. No {@code Map.Entry} objects, no boxing.</li>
 *   <li>Capacity is fixed at construction and sized from the engine's order-slot
 *       capacity, so the map can never rehash. There is no growth path to allocate on.</li>
 *   <li>Deletion uses fastutil-style backward shifting rather than tombstones, so a
 *       long-running book that churns millions of orders does not degrade into a
 *       linear scan over dead slots.</li>
 *   <li>Key 0 is the empty sentinel; order id 0 is therefore not a legal order id.</li>
 * </ul>
 */
public final class LongIntOpenMap {

    /** Returned by {@link #get(long)} when the key is absent. */
    public static final int NOT_FOUND = -1;

    private static final long EMPTY_KEY = 0L;

    private final long[] keys;
    private final int[] values;
    private final int mask;
    private int size;

    /**
     * @param maxEntries the most entries that will ever be live; the table is sized
     *                   to hold them at a 0.5 load factor and never grows.
     */
    public LongIntOpenMap(int maxEntries) {
        if (maxEntries <= 0) throw new IllegalArgumentException("maxEntries must be positive");
        int cap = Integer.highestOneBit(Math.max(4, maxEntries) * 2 - 1) * 2;
        this.keys = new long[cap];
        this.values = new int[cap];
        this.mask = cap - 1;
    }

    public int size() {
        return size;
    }

    public int capacity() {
        return keys.length;
    }

    /** Murmur3 64-bit finalizer: sequential order ids must not cluster. */
    private static long mix(long z) {
        z ^= z >>> 33;
        z *= 0xff51afd7ed558ccdL;
        z ^= z >>> 33;
        z *= 0xc4ceb9fe1a85ec53L;
        z ^= z >>> 33;
        return z;
    }

    public int get(long key) {
        if (key == EMPTY_KEY) throw new IllegalArgumentException("key 0 is reserved");
        int pos = (int) mix(key) & mask;
        long curr;
        while ((curr = keys[pos]) != EMPTY_KEY) {
            if (curr == key) return values[pos];
            pos = (pos + 1) & mask;
        }
        return NOT_FOUND;
    }

    public boolean containsKey(long key) {
        return get(key) != NOT_FOUND;
    }

    /**
     * Inserts, or overwrites an existing key.
     *
     * @return the previous value, or {@link #NOT_FOUND}
     */
    public int put(long key, int value) {
        if (key == EMPTY_KEY) throw new IllegalArgumentException("key 0 is reserved");
        if (value < 0) throw new IllegalArgumentException("value must be non-negative");
        int pos = (int) mix(key) & mask;
        long curr;
        while ((curr = keys[pos]) != EMPTY_KEY) {
            if (curr == key) {
                int old = values[pos];
                values[pos] = value;
                return old;
            }
            pos = (pos + 1) & mask;
        }
        if (size == keys.length) throw new IllegalStateException("map is full");
        keys[pos] = key;
        values[pos] = value;
        size++;
        return NOT_FOUND;
    }

    /**
     * Removes a key.
     *
     * @return the removed value, or {@link #NOT_FOUND}
     */
    public int remove(long key) {
        if (key == EMPTY_KEY) throw new IllegalArgumentException("key 0 is reserved");
        int pos = (int) mix(key) & mask;
        long curr;
        while ((curr = keys[pos]) != EMPTY_KEY) {
            if (curr == key) {
                int old = values[pos];
                shiftKeys(pos);
                size--;
                return old;
            }
            pos = (pos + 1) & mask;
        }
        return NOT_FOUND;
    }

    public void clear() {
        java.util.Arrays.fill(keys, EMPTY_KEY);
        size = 0;
    }

    /**
     * Backward-shift deletion. Walks forward from the hole, moving any key whose
     * ideal slot is at or before the hole back into it, so every remaining key stays
     * reachable by an uninterrupted probe from its ideal slot.
     */
    private void shiftKeys(int pos) {
        int last, slot;
        long curr;
        while (true) {
            pos = ((last = pos) + 1) & mask;
            while (true) {
                if ((curr = keys[pos]) == EMPTY_KEY) {
                    keys[last] = EMPTY_KEY;
                    return;
                }
                slot = (int) mix(curr) & mask;
                if (last <= pos ? (last >= slot || slot > pos) : (last >= slot && slot > pos)) break;
                pos = (pos + 1) & mask;
            }
            keys[last] = curr;
            values[last] = values[pos];
        }
    }
}
