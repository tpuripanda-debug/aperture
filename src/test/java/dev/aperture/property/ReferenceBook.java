package dev.aperture.property;

import dev.aperture.book.OrderType;
import dev.aperture.book.Side;
import dev.aperture.book.TimeInForce;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;

/**
 * A deliberately naive, obviously correct order book, written the way a textbook would:
 * a sorted map of price to a FIFO queue, plain objects, no cleverness.
 *
 * <p>It exists to be the oracle. The fast engine's whole design, the tick-indexed ladder,
 * the intrusive lists, the slot map, the bitmap cursors, is an optimisation of exactly this
 * behaviour, and an optimisation is only worth anything if you can show it did not change
 * the answer. The property tests run random operation sequences through both and compare
 * the trade stream and the resting book, so a difference in fairness or in fill order shows
 * up as a concrete failing sequence rather than as a hunch.
 *
 * <p>Price-time priority lives in two lines here: {@code TreeMap} ordering picks the best
 * price, and {@code ArrayDeque} FIFO picks the earliest order at it.
 */
public final class ReferenceBook {

    public static final class Ord {
        public final long id;
        public final int account;
        public final byte side;
        public final int price;
        public long qty;
        public final long seq;

        Ord(long id, int account, byte side, int price, long qty, long seq) {
            this.id = id; this.account = account; this.side = side;
            this.price = price; this.qty = qty; this.seq = seq;
        }
    }

    /** One fill, in the order it happened. */
    public record Trade(long makerId, long takerId, int makerAccount, int takerAccount,
                        byte takerSide, int price, long qty) {}

    private final int maxTicks;
    private final TreeMap<Integer, ArrayDeque<Ord>> bids = new TreeMap<>(Comparator.reverseOrder());
    private final TreeMap<Integer, ArrayDeque<Ord>> asks = new TreeMap<>();
    private final java.util.HashMap<Long, Ord> byId = new java.util.HashMap<>();
    private final List<Trade> trades = new ArrayList<>();
    private long nextSeq = 1;

    public ReferenceBook(int maxTicks) {
        this.maxTicks = maxTicks;
    }

    public List<Trade> trades() { return trades; }

    public boolean contains(long id) { return byId.containsKey(id); }

    public int openOrders() { return byId.size(); }

    public Integer bestBid() { return bids.isEmpty() ? null : bids.firstKey(); }

    public Integer bestAsk() { return asks.isEmpty() ? null : asks.firstKey(); }

    /** The resting book, flattened in ladder order then queue order. */
    public List<Ord> resting() {
        List<Ord> out = new ArrayList<>();
        for (ArrayDeque<Ord> q : bids.values()) out.addAll(q);
        for (ArrayDeque<Ord> q : asks.values()) out.addAll(q);
        return out;
    }

    public long submit(long id, int account, byte side, byte type, byte tif, int price, long qty) {
        if (qty <= 0) return qty;
        if (byId.containsKey(id)) return qty;
        int limit;
        if (type == OrderType.MARKET) {
            limit = side == Side.BUY ? maxTicks - 1 : 0;
            if (tif == TimeInForce.GTC) tif = TimeInForce.IOC;
        } else {
            if (price < 0 || price >= maxTicks) return qty;
            limit = price;
        }
        if (tif == TimeInForce.FOK && fillable(side, limit, qty) < qty) return qty;

        long seq = nextSeq++;
        long remaining = match(id, account, side, limit, qty);
        if (remaining > 0 && type == OrderType.LIMIT && tif == TimeInForce.GTC) {
            TreeMap<Integer, ArrayDeque<Ord>> book = side == Side.BUY ? bids : asks;
            Ord o = new Ord(id, account, side, limit, remaining, seq);
            book.computeIfAbsent(limit, k -> new ArrayDeque<>()).addLast(o);
            byId.put(id, o);
        }
        return remaining;
    }

    public boolean cancel(long id) {
        Ord o = byId.remove(id);
        if (o == null) return false;
        TreeMap<Integer, ArrayDeque<Ord>> book = o.side == Side.BUY ? bids : asks;
        ArrayDeque<Ord> q = book.get(o.price);
        q.remove(o);
        if (q.isEmpty()) book.remove(o.price);
        return true;
    }

    public boolean replace(long id, long newId, int newPrice, long newQty) {
        Ord o = byId.get(id);
        if (o == null) return false;
        if (newQty <= 0) return false;
        if (newPrice < 0 || newPrice >= maxTicks) return false;
        if (newId != id && byId.containsKey(newId)) return false;

        if (newPrice == o.price && newQty <= o.qty) {
            o.qty = newQty;
            if (newId != id) {
                TreeMap<Integer, ArrayDeque<Ord>> book = o.side == Side.BUY ? bids : asks;
                ArrayDeque<Ord> q = book.get(o.price);
                Ord replacement = new Ord(newId, o.account, o.side, o.price, newQty, o.seq);
                ArrayDeque<Ord> rebuilt = new ArrayDeque<>(q.size());
                for (Ord x : q) rebuilt.addLast(x == o ? replacement : x);
                book.put(o.price, rebuilt);
                byId.remove(id);
                byId.put(newId, replacement);
            }
            return true;
        }
        int account = o.account;
        byte side = o.side;
        cancel(id);
        submit(newId, account, side, OrderType.LIMIT, TimeInForce.GTC, newPrice, newQty);
        return true;
    }

    private long fillable(byte side, int limit, long need) {
        long total = 0;
        if (side == Side.BUY) {
            for (var e : asks.entrySet()) {
                if (e.getKey() > limit || total >= need) break;
                for (Ord o : e.getValue()) total += o.qty;
            }
        } else {
            for (var e : bids.entrySet()) {
                if (e.getKey() < limit || total >= need) break;
                for (Ord o : e.getValue()) total += o.qty;
            }
        }
        return total;
    }

    private long match(long takerId, int takerAccount, byte side, int limit, long remaining) {
        TreeMap<Integer, ArrayDeque<Ord>> opposite = side == Side.BUY ? asks : bids;
        while (remaining > 0 && !opposite.isEmpty()) {
            int px = opposite.firstKey();
            if (side == Side.BUY ? px > limit : px < limit) break;
            ArrayDeque<Ord> q = opposite.get(px);
            while (remaining > 0 && !q.isEmpty()) {
                Ord maker = q.peekFirst();
                long traded = Math.min(maker.qty, remaining);
                remaining -= traded;
                maker.qty -= traded;
                trades.add(new Trade(maker.id, takerId, maker.account, takerAccount, side, px, traded));
                if (maker.qty == 0) {
                    q.pollFirst();
                    byId.remove(maker.id);
                }
            }
            if (q.isEmpty()) opposite.remove(px);
        }
        return remaining;
    }
}
