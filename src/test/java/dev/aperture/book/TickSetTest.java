package dev.aperture.book;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Random;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

class TickSetTest {

    @Test
    @DisplayName("set, get and clear round trip across level boundaries")
    void basics() {
        TickSet s = new TickSet(1 << 20);
        assertTrue(s.isEmpty());
        int[] probes = {0, 1, 63, 64, 65, 4095, 4096, 4097, 262143, 262144, (1 << 20) - 1};
        for (int p : probes) {
            s.set(p);
            assertTrue(s.get(p), "bit " + p);
            assertEquals(p, s.nextSetBit(p));
            assertEquals(p, s.prevSetBit(p));
        }
        assertFalse(s.isEmpty());
        for (int p : probes) {
            s.clear(p);
            assertFalse(s.get(p), "bit " + p + " after clear");
        }
        assertTrue(s.isEmpty());
        assertEquals(-1, s.nextSetBit(0));
        assertEquals(-1, s.prevSetBit((1 << 20) - 1));
    }

    @Test
    @DisplayName("nextSetBit and prevSetBit match a TreeSet oracle over random churn")
    void matchesOracle() {
        final int cap = 1 << 20;
        TickSet s = new TickSet(cap);
        TreeSet<Integer> oracle = new TreeSet<>();
        Random rnd = new Random(42);

        for (int round = 0; round < 40_000; round++) {
            int v = rnd.nextInt(cap);
            if (rnd.nextBoolean()) {
                s.set(v);
                oracle.add(v);
            } else {
                s.clear(v);
                oracle.remove(v);
            }
            if ((round & 255) == 0) {
                for (int probe = 0; probe < 8; probe++) {
                    int q = rnd.nextInt(cap);
                    Integer up = oracle.ceiling(q);
                    Integer down = oracle.floor(q);
                    assertEquals(up == null ? -1 : up, s.nextSetBit(q), "nextSetBit(" + q + ")");
                    assertEquals(down == null ? -1 : down, s.prevSetBit(q), "prevSetBit(" + q + ")");
                }
            }
        }
        assertEquals(oracle.isEmpty(), s.isEmpty());
    }

    @Test
    @DisplayName("a single distant bit is found without scanning")
    void sparseLookup() {
        TickSet s = new TickSet(1 << 20);
        s.set((1 << 20) - 1);
        assertEquals((1 << 20) - 1, s.nextSetBit(0));
        assertEquals(-1, s.nextSetBit((1 << 20)));
        s.clear((1 << 20) - 1);
        s.set(0);
        assertEquals(0, s.prevSetBit((1 << 20) - 1));
    }

    @Test
    @DisplayName("out of range probes are clamped, not crashes")
    void boundaries() {
        TickSet s = new TickSet(1000);
        s.set(999);
        assertEquals(999, s.prevSetBit(5000));
        assertEquals(-1, s.nextSetBit(1000));
        assertEquals(-1, s.prevSetBit(-1));
        assertEquals(999, s.nextSetBit(-5));
    }
}
