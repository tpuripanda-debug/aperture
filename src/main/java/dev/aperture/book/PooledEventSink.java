package dev.aperture.book;

/**
 * An {@link EventSink} that materialises each engine callback into a pooled
 * {@link OrderEvent} and hands it to a listener, without allocating. Used by tests
 * and by the load generator, which want the object form but must not add GC
 * pressure to the measurement.
 */
public final class PooledEventSink implements EventSink {

    /** Callback for a pooled event. The event is only valid for the duration of the call. */
    public interface Listener {
        void onEvent(OrderEvent event);
    }

    private final EventPool pool;
    private final Listener listener;

    public PooledEventSink(EventPool pool, Listener listener) {
        this.pool = pool;
        this.listener = listener;
    }

    public EventPool pool() {
        return pool;
    }

    @Override
    public void onAccepted(long orderId, int account, byte side, int price, long qty, long seq) {
        OrderEvent e = pool.acquire();
        e.type = EventType.ACCEPTED;
        e.orderId = orderId;
        e.account = account;
        e.side = side;
        e.price = price;
        e.qty = qty;
        e.seq = seq;
        listener.onEvent(e);
    }

    @Override
    public void onRejected(long orderId, int account, byte reason) {
        OrderEvent e = pool.acquire();
        e.type = EventType.REJECTED;
        e.orderId = orderId;
        e.account = account;
        e.reason = reason;
        listener.onEvent(e);
    }

    @Override
    public void onTrade(long makerOrderId, long takerOrderId, int makerAccount, int takerAccount,
                        byte takerSide, int price, long qty, long seq) {
        OrderEvent e = pool.acquire();
        e.type = EventType.TRADE;
        e.orderId = takerOrderId;
        e.counterOrderId = makerOrderId;
        e.account = takerAccount;
        e.counterAccount = makerAccount;
        e.side = takerSide;
        e.price = price;
        e.qty = qty;
        e.seq = seq;
        listener.onEvent(e);
    }

    @Override
    public void onCanceled(long orderId, int account, byte side, int price, long remainingQty) {
        OrderEvent e = pool.acquire();
        e.type = EventType.CANCELED;
        e.orderId = orderId;
        e.account = account;
        e.side = side;
        e.price = price;
        e.qty = remainingQty;
        listener.onEvent(e);
    }

    @Override
    public void onReplaced(long oldOrderId, long newOrderId, int account, byte side,
                           int newPrice, long newQty, boolean priorityRetained) {
        OrderEvent e = pool.acquire();
        e.type = EventType.REPLACED;
        e.orderId = newOrderId;
        e.counterOrderId = oldOrderId;
        e.account = account;
        e.side = side;
        e.price = newPrice;
        e.qty = newQty;
        e.priorityRetained = priorityRetained;
        listener.onEvent(e);
    }
}
