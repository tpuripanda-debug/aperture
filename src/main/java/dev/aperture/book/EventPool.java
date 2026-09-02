package dev.aperture.book;

/**
 * A fixed ring of preallocated {@link OrderEvent} flyweights.
 *
 * <p>The engine itself publishes primitives, but any consumer that wants to work
 * with event objects would otherwise allocate one per fill, which at a million
 * orders a second is the single largest source of garbage in the system. The pool
 * removes that: {@link #acquire()} hands back the next slot in the ring, already
 * constructed, and the caller overwrites it. Nothing is ever allocated after
 * construction and nothing is ever freed.
 *
 * <p>The ring is deliberately not reference-counted. A pooled event is valid only
 * until it is handed out again, {@code capacity} acquisitions later. This is a
 * publish-and-consume-immediately contract, which is exactly how the engine's
 * downstream sinks use it.
 */
public final class EventPool {

    private final OrderEvent[] ring;
    private final int mask;
    private long cursor;

    public EventPool(int capacity) {
        int cap = Integer.highestOneBit(Math.max(2, capacity) * 2 - 1);
        this.ring = new OrderEvent[cap];
        for (int i = 0; i < cap; i++) ring[i] = new OrderEvent();
        this.mask = cap - 1;
    }

    public int capacity() {
        return ring.length;
    }

    /** The next reusable event. Allocation-free. */
    public OrderEvent acquire() {
        OrderEvent e = ring[(int) (cursor++) & mask];
        e.reset();
        return e;
    }

    /** Total acquisitions since construction; useful as a "how many events" counter. */
    public long acquired() {
        return cursor;
    }
}
