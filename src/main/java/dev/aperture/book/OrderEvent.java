package dev.aperture.book;

/**
 * A mutable flyweight describing one engine event. Instances are owned by an
 * {@link EventPool} and reused; never hold a reference to one past the point where
 * the pool can hand it out again. Copy the fields you need instead.
 */
public final class OrderEvent {

    public byte type;
    public long orderId;          // for TRADE: the taker
    public long counterOrderId;   // for TRADE: the maker; else 0
    public int  account;          // for TRADE: the taker's account
    public int  counterAccount;   // for TRADE: the maker's account
    public byte side;             // for TRADE: the taker's side
    public int  price;
    public long qty;
    public long seq;
    public byte reason;
    public boolean priorityRetained;

    public void reset() {
        type = 0;
        orderId = 0;
        counterOrderId = 0;
        account = 0;
        counterAccount = 0;
        side = 0;
        price = 0;
        qty = 0;
        seq = 0;
        reason = 0;
        priorityRetained = false;
    }

    public void copyFrom(OrderEvent o) {
        this.type = o.type;
        this.orderId = o.orderId;
        this.counterOrderId = o.counterOrderId;
        this.account = o.account;
        this.counterAccount = o.counterAccount;
        this.side = o.side;
        this.price = o.price;
        this.qty = o.qty;
        this.seq = o.seq;
        this.reason = o.reason;
        this.priorityRetained = o.priorityRetained;
    }

    @Override
    public String toString() {
        return EventType.name(type) + "{order=" + orderId
                + (type == EventType.TRADE ? ", maker=" + counterOrderId : "")
                + ", px=" + price + ", qty=" + qty + ", seq=" + seq + "}";
    }
}
