package dev.aperture.book;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class LongIntOpenMapTest {

    @Test
    @DisplayName("put, get, overwrite and remove")
    void basics() {
        LongIntOpenMap m = new LongIntOpenMap(64);
        assertEquals(LongIntOpenMap.NOT_FOUND, m.get(7));
        assertEquals(LongIntOpenMap.NOT_FOUND, m.put(7, 3));
        assertEquals(3, m.get(7));
        assertEquals(3, m.put(7, 9), "put returns the previous value");
        assertEquals(9, m.get(7));
        assertEquals(1, m.size());
        assertEquals(9, m.remove(7));
        assertEquals(0, m.size());
        assertEquals(LongIntOpenMap.NOT_FOUND, m.get(7));
        assertEquals(LongIntOpenMap.NOT_FOUND, m.remove(7));
    }

    @Test
    @DisplayName("key 0 is rejected because it is the empty sentinel")
    void zeroKeyRejected() {
        LongIntOpenMap m = new LongIntOpenMap(8);
        assertThrows(IllegalArgumentException.class, () -> m.put(0, 1));
        assertThrows(IllegalArgumentException.class, () -> m.get(0));
        assertThrows(IllegalArgumentException.class, () -> m.remove(0));
    }

    @Test
    @DisplayName("backward-shift deletion keeps every surviving key reachable")
    void heavyChurnAgainstOracle() {
        final int cap = 1 << 14;
        LongIntOpenMap m = new LongIntOpenMap(cap);
        Map<Long, Integer> oracle = new HashMap<>();
        Random rnd = new Random(7);

        for (int i = 0; i < 400_000; i++) {
            long k = 1 + rnd.nextInt(cap * 4);
            if (rnd.nextInt(100) < 55 && oracle.size() < cap - 1) {
                int v = rnd.nextInt(1 << 20);
                Integer prev = oracle.put(k, v);
                int got = m.put(k, v);
                assertEquals(prev == null ? LongIntOpenMap.NOT_FOUND : prev, got);
            } else {
                Integer prev = oracle.remove(k);
                int got = m.remove(k);
                assertEquals(prev == null ? LongIntOpenMap.NOT_FOUND : prev, got);
            }
            assertEquals(oracle.size(), m.size());
        }
        for (Map.Entry<Long, Integer> e : oracle.entrySet()) {
            assertEquals(e.getValue().intValue(), m.get(e.getKey()), "key " + e.getKey());
        }
    }

    @Test
    @DisplayName("sequential keys, which are what real order ids look like, do not degrade")
    void sequentialKeys() {
        int n = 100_000;
        LongIntOpenMap m = new LongIntOpenMap(n);
        for (int i = 1; i <= n; i++) m.put(i, i);
        for (int i = 1; i <= n; i++) assertEquals(i, m.get(i));
        for (int i = 1; i <= n; i += 2) assertEquals(i, m.remove(i));
        for (int i = 1; i <= n; i++) {
            assertEquals(i % 2 == 0 ? i : LongIntOpenMap.NOT_FOUND, m.get(i));
        }
    }

    @Test
    @DisplayName("clear empties the table without reallocating it")
    void clear() {
        LongIntOpenMap m = new LongIntOpenMap(32);
        int cap = m.capacity();
        for (int i = 1; i <= 20; i++) m.put(i, i);
        m.clear();
        assertEquals(0, m.size());
        assertEquals(cap, m.capacity());
        for (int i = 1; i <= 20; i++) assertEquals(LongIntOpenMap.NOT_FOUND, m.get(i));
    }
}
