package dev.aperture.load;

import dev.aperture.book.OrderBook;

/**
 * Applies a precomputed {@link OrderFlow} to an {@link OrderBook}.
 *
 * <p>Ids are offset by {@code epoch * stride} so the same flow array can be replayed many
 * times against a live book without colliding with ids it already used, which would turn
 * every submit into a duplicate-id rejection and quietly measure the wrong thing.
 *
 * <p>The driver allocates nothing.
 */
public final class FlowDriver {

    private final OrderBook book;
    private final OrderFlow flow;
    private final long stride;
    private long epoch;

    public FlowDriver(OrderBook book, OrderFlow flow) {
        this.book = book;
        this.flow = flow;
        this.stride = flow.maxOrderId + 1;
    }

    public long epoch() {
        return epoch;
    }

    /** Applies operation {@code i} of the current epoch. */
    public void applyOne(int i) {
        long base = epoch * stride;
        apply(i, base);
    }

    /** Applies the whole flow once and advances the epoch. Returns the operation count. */
    public int applyAll() {
        long base = epoch * stride;
        final int n = flow.size;
        for (int i = 0; i < n; i++) apply(i, base);
        epoch++;
        return n;
    }

    /** Applies operations {@code [from, to)} of the current epoch. */
    public void applyRange(int from, int to) {
        long base = epoch * stride;
        for (int i = from; i < to; i++) apply(i, base);
    }

    public void nextEpoch() {
        epoch++;
    }

    private void apply(int i, long base) {
        switch (flow.op[i]) {
            case OrderFlow.OP_SUBMIT:
                book.submit(base + flow.orderId[i], flow.account[i], flow.side[i],
                        flow.orderType[i], flow.tif[i], flow.price[i], flow.qty[i]);
                break;
            case OrderFlow.OP_CANCEL:
                book.cancel(base + flow.targetId[i]);
                break;
            default:
                book.replace(base + flow.targetId[i], base + flow.orderId[i],
                        flow.price[i], flow.qty[i]);
                break;
        }
    }
}
