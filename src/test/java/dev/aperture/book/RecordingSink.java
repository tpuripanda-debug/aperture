package dev.aperture.book;

import java.util.ArrayList;
import java.util.List;

/**
 * Test-only sink that copies every event into a list. It allocates freely, which is exactly
 * why it must never be used in an allocation or throughput measurement: it exists so
 * correctness tests can assert on the exact event stream.
 */
public final class RecordingSink implements EventSink {

    /** An immutable copy of one event. */
    public record Rec(byte type, long orderId, long counterOrderId, int account, int counterAccount,
                      byte side, int price, long qty, long seq, byte reason, boolean priorityRetained) {}

    public final List<Rec> events = new ArrayList<>();

    public List<Rec> ofType(byte type) {
        List<Rec> out = new ArrayList<>();
        for (Rec r : events) if (r.type() == type) out.add(r);
        return out;
    }

    public List<Rec> trades() { return ofType(EventType.TRADE); }

    public void clear() { events.clear(); }

    @Override
    public void onAccepted(long orderId, int account, byte side, int price, long qty, long seq) {
        events.add(new Rec(EventType.ACCEPTED, orderId, 0, account, 0, side, price, qty, seq, (byte) 0, false));
    }

    @Override
    public void onRejected(long orderId, int account, byte reason) {
        events.add(new Rec(EventType.REJECTED, orderId, 0, account, 0, (byte) 0, 0, 0, 0, reason, false));
    }

    @Override
    public void onTrade(long makerOrderId, long takerOrderId, int makerAccount, int takerAccount,
                        byte takerSide, int price, long qty, long seq) {
        events.add(new Rec(EventType.TRADE, takerOrderId, makerOrderId, takerAccount, makerAccount,
                takerSide, price, qty, seq, (byte) 0, false));
    }

    @Override
    public void onCanceled(long orderId, int account, byte side, int price, long remainingQty) {
        events.add(new Rec(EventType.CANCELED, orderId, 0, account, 0, side, price, remainingQty, 0, (byte) 0, false));
    }

    @Override
    public void onReplaced(long oldOrderId, long newOrderId, int account, byte side,
                           int newPrice, long newQty, boolean priorityRetained) {
        events.add(new Rec(EventType.REPLACED, newOrderId, oldOrderId, account, 0, side,
                newPrice, newQty, 0, (byte) 0, priorityRetained));
    }
}
