package dev.aperture.book;

/**
 * Where the engine publishes what happened. Every callback takes primitives only:
 * no event object crosses this boundary, so a sink that does not want objects
 * (the journal, a counter, a benchmark black hole) allocates nothing.
 *
 * <p>Sinks that do want objects can pool them; see {@link EventPool} and
 * {@link PooledEventSink}.
 */
public interface EventSink {

    void onAccepted(long orderId, int account, byte side, int price, long qty, long seq);

    void onRejected(long orderId, int account, byte reason);

    /**
     * A fill. The trade always prints at the resting (maker) order's price, which is
     * what price-time priority means economically: the passive side set the price.
     */
    void onTrade(long makerOrderId, long takerOrderId, int makerAccount, int takerAccount,
                 byte takerSide, int price, long qty, long seq);

    void onCanceled(long orderId, int account, byte side, int price, long remainingQty);

    void onReplaced(long oldOrderId, long newOrderId, int account, byte side,
                    int newPrice, long newQty, boolean priorityRetained);

    /** A sink that drops everything. */
    EventSink NOOP = new EventSink() {
        @Override public void onAccepted(long o, int a, byte s, int p, long q, long sq) {}
        @Override public void onRejected(long o, int a, byte r) {}
        @Override public void onTrade(long m, long t, int ma, int ta, byte s, int p, long q, long sq) {}
        @Override public void onCanceled(long o, int a, byte s, int p, long q) {}
        @Override public void onReplaced(long oo, long no, int a, byte s, int p, long q, boolean pr) {}
    };
}
