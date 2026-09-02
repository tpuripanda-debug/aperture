package dev.aperture.property;

import dev.aperture.book.EventType;
import dev.aperture.book.OrderBook;
import dev.aperture.book.OrderType;
import dev.aperture.book.RecordingSink;
import dev.aperture.book.Side;
import dev.aperture.book.TimeInForce;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.Size;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The properties that must hold for <em>any</em> sequence of operations, not just the ones
 * someone thought to write a unit test for.
 *
 * <p>Each property drives the same random sequence through the fast engine and through
 * {@link ReferenceBook}, and asserts the things an exchange is actually judged on:
 * fairness, conservation, and a book that never crosses. A counterexample is a concrete
 * operation list jqwik has already shrunk to its minimum, so a failure arrives as a
 * reproduction rather than a mystery.
 */
class BookProperties {

    private static final int TICKS = 512;
    private static final int SLOTS = 4096;
    private static final int ACCOUNTS = 6;
    private static final long START_CASH = 1_000_000_000L;
    private static final long START_SHARES = 1_000_000L;

    /** One generated operation. Fields are small on purpose so orders actually meet. */
    record Op(int kind, int price, long qty, int account, int sideBit, int tifPick, int selector) {}

    @Provide
    Arbitrary<Op> operations() {
        return Combinators.combine(
                Arbitraries.integers().between(0, 9),      // kind, weighted below
                Arbitraries.integers().between(240, 270),  // price band, so orders cross often
                Arbitraries.longs().between(1L, 40L),      // quantity
                Arbitraries.integers().between(0, ACCOUNTS - 1),
                Arbitraries.integers().between(0, 1),
                Arbitraries.integers().between(0, 2),
                Arbitraries.integers().between(0, 1023)
        ).as(Op::new);
    }

    @Provide
    Arbitrary<List<Op>> opSequences() {
        return operations().list().ofMinSize(1).ofMaxSize(250);
    }

    // ------------------------------------------------------------------ fairness

    @Property(tries = 300)
    void priceTimePriorityMatchesTheReferenceBook(@ForAll("opSequences") List<Op> ops) {
        Harness h = new Harness();
        h.runAll(ops);

        List<RecordingSink.Rec> fast = h.sink.ofType(EventType.TRADE);
        List<ReferenceBook.Trade> ref = h.reference.trades();

        assertEquals(ref.size(), fast.size(), "different number of fills than the reference book");
        for (int i = 0; i < ref.size(); i++) {
            ReferenceBook.Trade r = ref.get(i);
            RecordingSink.Rec f = fast.get(i);
            assertEquals(r.makerId(), f.counterOrderId(), "fill " + i + ": wrong resting order filled");
            assertEquals(r.takerId(), f.orderId(), "fill " + i + ": wrong aggressor");
            assertEquals(r.price(), f.price(), "fill " + i + ": wrong price");
            assertEquals(r.qty(), f.qty(), "fill " + i + ": wrong quantity");
            assertEquals(r.makerAccount(), f.counterAccount(), "fill " + i + ": wrong maker account");
            assertEquals(r.takerAccount(), f.account(), "fill " + i + ": wrong taker account");
        }
    }

    @Property(tries = 300)
    void restingBookMatchesTheReferenceBook(@ForAll("opSequences") List<Op> ops) {
        Harness h = new Harness();
        h.runAll(ops);

        assertEquals(h.reference.openOrders(), h.book.openOrders(), "different number of resting orders");
        Integer refBid = h.reference.bestBid();
        Integer refAsk = h.reference.bestAsk();
        assertEquals(refBid == null ? OrderBook.NONE : refBid, h.book.bestBid(), "best bid");
        assertEquals(refAsk == null ? OrderBook.NONE : refAsk, h.book.bestAsk(), "best ask");

        for (ReferenceBook.Ord o : h.reference.resting()) {
            assertTrue(h.book.contains(o.id), "order " + o.id + " rests in the reference but not the engine");
            assertEquals(o.qty, h.book.remainingQty(o.id), "remaining quantity of order " + o.id);
            assertEquals(o.price, h.book.priceOf(o.id), "price of order " + o.id);
            assertEquals(o.side, h.book.sideOf(o.id), "side of order " + o.id);
        }
    }

    @Property(tries = 200)
    void earlierOrderAtAPriceAlwaysFillsFirst(@ForAll("opSequences") List<Op> ops) {
        Harness h = new Harness();
        h.runAll(ops);

        // For every price level, the arrival sequence numbers of the orders still queued
        // must be strictly increasing from the front. Anything else means a later order
        // jumped the queue, or an earlier one was skipped over while it could still fill.
        for (int px = 0; px < TICKS; px++) {
            for (byte side : new byte[]{Side.BUY, Side.SELL}) {
                long lastSeq = -1;
                for (int i = 0; ; i++) {
                    long id = h.book.orderIdAt(px, i);
                    if (id == 0) break;
                    if (h.book.sideOf(id) != side) break;
                    long seq = h.book.arrivalSeqOf(id);
                    assertTrue(seq > lastSeq,
                            "queue at " + px + " is out of arrival order at position " + i);
                    lastSeq = seq;
                }
            }
        }
    }

    // ------------------------------------------------------------------ conservation

    @Property(tries = 400)
    void cashAndSharesAreConserved(@ForAll("opSequences") List<Op> ops) {
        Harness h = new Harness();
        long cash0 = h.book.accounts().totalCash();
        long shares0 = h.book.accounts().totalShares();

        h.runAll(ops);

        assertEquals(cash0, h.book.accounts().totalCash(),
                "cash was created or destroyed over " + ops.size() + " operations");
        assertEquals(shares0, h.book.accounts().totalShares(),
                "shares were created or destroyed over " + ops.size() + " operations");
    }

    @Property(tries = 300)
    void everyTradeIsAnExactTransfer(@ForAll("opSequences") List<Op> ops) {
        Harness h = new Harness();
        h.runAll(ops);

        // Rebuild the ledger from the trade stream alone. If the engine's own accounting
        // and its published events ever disagreed, one of the two would be lying.
        long[] cash = new long[ACCOUNTS];
        long[] shares = new long[ACCOUNTS];
        for (RecordingSink.Rec t : h.sink.ofType(EventType.TRADE)) {
            int buyer = t.side() == Side.BUY ? t.account() : t.counterAccount();
            int seller = t.side() == Side.BUY ? t.counterAccount() : t.account();
            long notional = (long) t.price() * t.qty();
            cash[buyer] -= notional;
            cash[seller] += notional;
            shares[buyer] += t.qty();
            shares[seller] -= t.qty();
        }
        for (int a = 0; a < ACCOUNTS; a++) {
            assertEquals(START_CASH + cash[a], h.book.accounts().cash(a), "cash of account " + a);
            assertEquals(START_SHARES + shares[a], h.book.accounts().shares(a), "shares of account " + a);
        }
    }

    // ------------------------------------------------------------------ structure

    @Property(tries = 400)
    void theBookIsNeverCrossedAndStaysConsistent(@ForAll("opSequences") List<Op> ops) {
        Harness h = new Harness();
        for (Op op : ops) {
            h.run(op);
            int bid = h.book.bestBid();
            int ask = h.book.bestAsk();
            if (bid != OrderBook.NONE && ask != OrderBook.NONE) {
                assertTrue(bid < ask, "crossed book: bid " + bid + " >= ask " + ask);
            }
            h.book.checkInvariants();
        }
    }

    @Property(tries = 400)
    void cancelRemovesExactlyOneOrder(@ForAll("opSequences") List<Op> ops) {
        Harness h = new Harness();
        h.runAll(ops);

        List<Long> live = new ArrayList<>();
        for (ReferenceBook.Ord o : h.reference.resting()) live.add(o.id);
        if (live.isEmpty()) return;

        for (long id : live) {
            int before = h.book.openOrders();
            Set<Long> othersBefore = new HashSet<>(live);
            othersBefore.remove(id);

            assertTrue(h.book.cancel(id), "cancel of a resting order must succeed");
            assertEquals(before - 1, h.book.openOrders(), "cancel changed the count by more than one");
            assertFalse(h.book.contains(id));
            for (long other : othersBefore) {
                if (h.reference.contains(other)) {
                    assertTrue(h.book.contains(other), "cancelling " + id + " also removed " + other);
                }
            }
            h.reference.cancel(id);
            h.book.checkInvariants();

            assertFalse(h.book.cancel(id), "a second cancel of the same id must not remove anything");
            assertEquals(before - 1, h.book.openOrders());
        }
        assertEquals(0, h.book.openOrders());
    }

    // ------------------------------------------------------------------ harness

    private static final class Harness {
        final RecordingSink sink = new RecordingSink();
        final OrderBook book = new OrderBook(TICKS, SLOTS, ACCOUNTS, sink);
        final ReferenceBook reference = new ReferenceBook(TICKS);
        final List<Long> issued = new ArrayList<>();
        long nextId = 1;

        Harness() {
            book.accounts().endowAll(START_CASH, START_SHARES);
        }

        void runAll(List<Op> ops) {
            for (Op op : ops) run(op);
        }

        void run(Op op) {
            // Weighted so the mix looks like real flow: mostly limits, some aggressive
            // types, a steady trickle of cancels and replaces.
            if (op.kind() <= 4) {
                submit(op, OrderType.LIMIT, TimeInForce.GTC);
            } else if (op.kind() == 5) {
                submit(op, OrderType.LIMIT, tif(op));
            } else if (op.kind() == 6) {
                submit(op, OrderType.MARKET, TimeInForce.IOC);
            } else if (op.kind() == 7 && !issued.isEmpty()) {
                long target = issued.get(op.selector() % issued.size());
                book.cancel(target);
                reference.cancel(target);
            } else if (op.kind() == 8 && !issued.isEmpty()) {
                long target = issued.get(op.selector() % issued.size());
                long newId = nextId++;
                issued.add(newId);
                book.replace(target, newId, op.price(), op.qty());
                reference.replace(target, newId, op.price(), op.qty());
            } else {
                submit(op, OrderType.LIMIT, TimeInForce.GTC);
            }
        }

        private void submit(Op op, byte type, byte tif) {
            long id = nextId++;
            issued.add(id);
            byte side = op.sideBit() == 0 ? Side.BUY : Side.SELL;
            book.submit(id, op.account(), side, type, tif, op.price(), op.qty());
            reference.submit(id, op.account(), side, type, tif, op.price(), op.qty());
        }

        private static byte tif(Op op) {
            return switch (op.tifPick()) {
                case 0 -> TimeInForce.GTC;
                case 1 -> TimeInForce.IOC;
                default -> TimeInForce.FOK;
            };
        }
    }
}
