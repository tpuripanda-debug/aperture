package dev.aperture.book;

/**
 * Fans one event stream out to a fixed array of sinks. The array is built once, so
 * the fan-out itself allocates nothing; iteration is over a plain {@code EventSink[]}
 * rather than a collection so there is no iterator on the match path.
 */
public final class CompositeEventSink implements EventSink {

    private final EventSink[] sinks;

    public CompositeEventSink(EventSink... sinks) {
        this.sinks = sinks.clone();
    }

    @Override
    public void onAccepted(long orderId, int account, byte side, int price, long qty, long seq) {
        for (int i = 0; i < sinks.length; i++) sinks[i].onAccepted(orderId, account, side, price, qty, seq);
    }

    @Override
    public void onRejected(long orderId, int account, byte reason) {
        for (int i = 0; i < sinks.length; i++) sinks[i].onRejected(orderId, account, reason);
    }

    @Override
    public void onTrade(long makerOrderId, long takerOrderId, int makerAccount, int takerAccount,
                        byte takerSide, int price, long qty, long seq) {
        for (int i = 0; i < sinks.length; i++) {
            sinks[i].onTrade(makerOrderId, takerOrderId, makerAccount, takerAccount, takerSide, price, qty, seq);
        }
    }

    @Override
    public void onCanceled(long orderId, int account, byte side, int price, long remainingQty) {
        for (int i = 0; i < sinks.length; i++) sinks[i].onCanceled(orderId, account, side, price, remainingQty);
    }

    @Override
    public void onReplaced(long oldOrderId, long newOrderId, int account, byte side,
                           int newPrice, long newQty, boolean priorityRetained) {
        for (int i = 0; i < sinks.length; i++) {
            sinks[i].onReplaced(oldOrderId, newOrderId, account, side, newPrice, newQty, priorityRetained);
        }
    }
}
