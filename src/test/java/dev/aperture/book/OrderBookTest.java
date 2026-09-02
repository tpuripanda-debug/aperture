package dev.aperture.book;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class OrderBookTest {

    private static final int TICKS = 4096;
    private static final int SLOTS = 4096;
    private static final int ACCOUNTS = 8;

    private RecordingSink sink;
    private OrderBook book;

    @BeforeEach
    void setUp() {
        sink = new RecordingSink();
        book = new OrderBook(TICKS, SLOTS, ACCOUNTS, sink);
    }

    // ---------------------------------------------------------------- resting and top of book

    @Test
    @DisplayName("a non-crossing limit order rests and moves top of book")
    void restingOrderMovesTopOfBook() {
        assertEquals(OrderBook.NONE, book.bestBid());
        assertEquals(OrderBook.NONE, book.bestAsk());

        assertEquals(10, book.submitLimit(1, 0, Side.BUY, 100, 10));
        assertEquals(100, book.bestBid());
        assertEquals(OrderBook.NONE, book.bestAsk());

        book.submitLimit(2, 0, Side.BUY, 101, 5);
        assertEquals(101, book.bestBid(), "a better bid must take the top");

        book.submitLimit(3, 0, Side.BUY, 99, 5);
        assertEquals(101, book.bestBid(), "a worse bid must not take the top");

        book.submitLimit(4, 1, Side.SELL, 105, 7);
        assertEquals(105, book.bestAsk());
        assertEquals(4, book.spread());
        book.checkInvariants();
    }

    @Test
    @DisplayName("best quote falls through to the next occupied level when one empties")
    void bestQuoteFallsThrough() {
        book.submitLimit(1, 0, Side.BUY, 100, 10);
        book.submitLimit(2, 0, Side.BUY, 50, 10);
        book.submitLimit(3, 0, Side.BUY, 4000, 10);
        assertEquals(4000, book.bestBid());
        book.cancel(3);
        assertEquals(100, book.bestBid(), "must skip 3900 empty ticks in one step");
        book.cancel(1);
        assertEquals(50, book.bestBid());
        book.cancel(2);
        assertEquals(OrderBook.NONE, book.bestBid());
        book.checkInvariants();
    }

    // ---------------------------------------------------------------- price-time priority

    @Test
    @DisplayName("earlier order at the same price fills first")
    void timePriorityAtSamePrice() {
        book.submitLimit(1, 0, Side.SELL, 100, 5);
        book.submitLimit(2, 0, Side.SELL, 100, 5);
        book.submitLimit(3, 0, Side.SELL, 100, 5);
        sink.clear();

        book.submitLimit(9, 1, Side.BUY, 100, 12);

        List<RecordingSink.Rec> trades = sink.trades();
        assertEquals(3, trades.size());
        assertEquals(1, trades.get(0).counterOrderId());
        assertEquals(5, trades.get(0).qty());
        assertEquals(2, trades.get(1).counterOrderId());
        assertEquals(5, trades.get(1).qty());
        assertEquals(3, trades.get(2).counterOrderId());
        assertEquals(2, trades.get(2).qty(), "the last maker is only partially filled");
        assertEquals(3, book.remainingQty(3));
        book.checkInvariants();
    }

    @Test
    @DisplayName("better price beats earlier time")
    void pricePriorityBeatsTime() {
        book.submitLimit(1, 0, Side.SELL, 101, 5);   // earlier, worse
        book.submitLimit(2, 0, Side.SELL, 100, 5);   // later, better
        sink.clear();

        book.submitLimit(9, 1, Side.BUY, 101, 10);

        List<RecordingSink.Rec> trades = sink.trades();
        assertEquals(2, trades.size());
        assertEquals(2, trades.get(0).counterOrderId(), "the better ask trades first");
        assertEquals(100, trades.get(0).price());
        assertEquals(1, trades.get(1).counterOrderId());
        assertEquals(101, trades.get(1).price());
        book.checkInvariants();
    }

    @Test
    @DisplayName("a trade prints at the resting order's price, not the aggressor's")
    void tradePrintsAtMakerPrice() {
        book.submitLimit(1, 0, Side.SELL, 100, 10);
        sink.clear();
        book.submitLimit(2, 1, Side.BUY, 120, 10);
        assertEquals(1, sink.trades().size());
        assertEquals(100, sink.trades().get(0).price(),
                "the buyer offered 120 but the resting ask sets the price");
    }

    @Test
    @DisplayName("the book never ends up crossed")
    void bookNeverCrosses() {
        book.submitLimit(1, 0, Side.SELL, 100, 10);
        book.submitLimit(2, 1, Side.BUY, 105, 25);
        // 10 traded, 15 rests at 105 with no asks left
        assertEquals(105, book.bestBid());
        assertEquals(OrderBook.NONE, book.bestAsk());
        assertEquals(15, book.remainingQty(2));
        book.checkInvariants();
    }

    // ---------------------------------------------------------------- order types

    @Test
    @DisplayName("IOC fills what it can and cancels the rest without resting")
    void iocCancelsRemainder() {
        book.submitLimit(1, 0, Side.SELL, 100, 4);
        sink.clear();
        long left = book.submit(2, 1, Side.BUY, OrderType.LIMIT, TimeInForce.IOC, 100, 10);
        assertEquals(6, left);
        assertFalse(book.contains(2));
        assertEquals(OrderBook.NONE, book.bestBid());
        assertEquals(1, sink.ofType(EventType.CANCELED).size());
        assertEquals(6, sink.ofType(EventType.CANCELED).get(0).qty());
    }

    @Test
    @DisplayName("FOK that cannot fill completely leaves the book untouched")
    void fokAllOrNothing() {
        book.submitLimit(1, 0, Side.SELL, 100, 4);
        byte[] before = book.snapshotState();
        sink.clear();

        long left = book.submit(2, 1, Side.BUY, OrderType.LIMIT, TimeInForce.FOK, 100, 10);

        assertEquals(10, left, "nothing filled");
        assertArrayEquals(before, book.snapshotState(), "state must be bit-for-bit unchanged");
        assertEquals(1, sink.ofType(EventType.REJECTED).size());
        assertEquals(RejectReason.FOK_NOT_FILLABLE, sink.ofType(EventType.REJECTED).get(0).reason());
        assertEquals(0, sink.trades().size());
    }

    @Test
    @DisplayName("FOK that can fill completely does")
    void fokFills() {
        book.submitLimit(1, 0, Side.SELL, 100, 4);
        book.submitLimit(2, 0, Side.SELL, 101, 8);
        long left = book.submit(3, 1, Side.BUY, OrderType.LIMIT, TimeInForce.FOK, 101, 10);
        assertEquals(0, left);
        assertEquals(2, book.tradeCount());
        assertEquals(2, book.remainingQty(2));
        book.checkInvariants();
    }

    @Test
    @DisplayName("a market order sweeps the book and never rests")
    void marketOrderSweeps() {
        book.submitLimit(1, 0, Side.SELL, 100, 5);
        book.submitLimit(2, 0, Side.SELL, 102, 5);
        book.submitLimit(3, 0, Side.SELL, 900, 5);
        long left = book.submitMarket(9, 1, Side.BUY, 12);
        assertEquals(0, left);
        assertEquals(3, book.tradeCount());
        assertEquals(3, book.remainingQty(3));
        assertFalse(book.contains(9));
        book.checkInvariants();
    }

    @Test
    @DisplayName("a market order against an empty book is fully cancelled")
    void marketOrderOnEmptyBook() {
        long left = book.submitMarket(1, 0, Side.BUY, 10);
        assertEquals(10, left);
        assertEquals(0, book.tradeCount());
        assertEquals(0, book.openOrders());
    }

    // ---------------------------------------------------------------- cancel

    @Test
    @DisplayName("cancel removes exactly one order and leaves the queue intact")
    void cancelRemovesExactlyOne() {
        book.submitLimit(1, 0, Side.BUY, 100, 10);
        book.submitLimit(2, 0, Side.BUY, 100, 20);
        book.submitLimit(3, 0, Side.BUY, 100, 30);
        assertEquals(60, book.qtyAt(Side.BUY, 100));

        assertTrue(book.cancel(2), "cancelling from the middle of the FIFO");
        assertEquals(40, book.qtyAt(Side.BUY, 100));
        assertEquals(2, book.orderCountAt(Side.BUY, 100));
        assertTrue(book.contains(1));
        assertFalse(book.contains(2));
        assertTrue(book.contains(3));
        assertEquals(1, book.orderIdAt(100, 0));
        assertEquals(3, book.orderIdAt(100, 1));
        book.checkInvariants();
    }

    @Test
    @DisplayName("cancelling an unknown or already cancelled order is rejected, not fatal")
    void cancelUnknown() {
        book.submitLimit(1, 0, Side.BUY, 100, 10);
        assertTrue(book.cancel(1));
        sink.clear();
        assertFalse(book.cancel(1));
        assertFalse(book.cancel(777));
        assertEquals(2, sink.ofType(EventType.REJECTED).size());
        assertEquals(RejectReason.UNKNOWN_ORDER_ID, sink.ofType(EventType.REJECTED).get(0).reason());
    }

    @Test
    @DisplayName("a filled order is gone from the id map")
    void filledOrderIsRemovedFromMap() {
        book.submitLimit(1, 0, Side.SELL, 100, 10);
        book.submitLimit(2, 1, Side.BUY, 100, 10);
        assertFalse(book.contains(1));
        assertFalse(book.contains(2));
        assertEquals(0, book.openOrders());
        assertFalse(book.cancel(1));
    }

    // ---------------------------------------------------------------- replace

    @Test
    @DisplayName("reducing size at the same price keeps queue priority")
    void replaceDownKeepsPriority() {
        book.submitLimit(1, 0, Side.BUY, 100, 10);
        book.submitLimit(2, 0, Side.BUY, 100, 10);
        assertTrue(book.replace(1, 11, 100, 4));
        assertEquals(11, book.orderIdAt(100, 0), "still at the front");
        assertEquals(4, book.remainingQty(11));
        assertEquals(14, book.qtyAt(Side.BUY, 100));
        assertFalse(book.contains(1));
        assertTrue(sink.ofType(EventType.REPLACED).get(0).priorityRetained());
        book.checkInvariants();
    }

    @Test
    @DisplayName("increasing size loses queue priority")
    void replaceUpLosesPriority() {
        book.submitLimit(1, 0, Side.BUY, 100, 10);
        book.submitLimit(2, 0, Side.BUY, 100, 10);
        assertTrue(book.replace(1, 11, 100, 25));
        assertEquals(2, book.orderIdAt(100, 0), "the untouched order is now first");
        assertEquals(11, book.orderIdAt(100, 1));
        assertEquals(35, book.qtyAt(Side.BUY, 100));
        assertFalse(sink.ofType(EventType.REPLACED).get(0).priorityRetained());
        book.checkInvariants();
    }

    @Test
    @DisplayName("a replace to a crossing price trades immediately")
    void replaceIntoACross() {
        book.submitLimit(1, 0, Side.SELL, 100, 10);
        book.submitLimit(2, 1, Side.BUY, 90, 10);
        sink.clear();
        assertTrue(book.replace(2, 3, 100, 10));
        assertEquals(1, sink.trades().size());
        assertEquals(0, book.openOrders());
        book.checkInvariants();
    }

    @Test
    @DisplayName("replacing an unknown order is rejected")
    void replaceUnknown() {
        assertFalse(book.replace(5, 6, 100, 10));
        assertEquals(RejectReason.UNKNOWN_ORDER_ID, sink.ofType(EventType.REJECTED).get(0).reason());
    }

    // ---------------------------------------------------------------- validation

    @Test
    @DisplayName("bad input is rejected rather than corrupting the book")
    void rejections() {
        assertEquals(0, book.submitLimit(1, 0, Side.BUY, 100, 0));
        assertEquals(RejectReason.INVALID_QUANTITY, lastReject());

        book.submitLimit(2, 0, Side.BUY, TICKS + 5, 10);
        assertEquals(RejectReason.PRICE_OUT_OF_RANGE, lastReject());

        book.submitLimit(3, 99, Side.BUY, 100, 10);
        assertEquals(RejectReason.UNKNOWN_ACCOUNT, lastReject());

        book.submitLimit(4, 0, Side.BUY, 100, 10);
        book.submitLimit(4, 0, Side.BUY, 100, 10);
        assertEquals(RejectReason.DUPLICATE_ORDER_ID, lastReject());

        assertEquals(1, book.openOrders());
        book.checkInvariants();
    }

    @Test
    @DisplayName("the engine rejects rather than overruns when slots are exhausted")
    void capacityExhaustion() {
        OrderBook small = new OrderBook(TICKS, 4, ACCOUNTS, sink);
        for (int i = 1; i <= 4; i++) small.submitLimit(i, 0, Side.BUY, 100 + i, 1);
        assertEquals(4, small.openOrders());
        sink.clear();
        small.submitLimit(5, 0, Side.BUY, 90, 1);
        assertEquals(RejectReason.BOOK_CAPACITY_FULL, lastReject());
        assertEquals(4, small.openOrders());
        small.checkInvariants();
    }

    // ---------------------------------------------------------------- conservation

    @Test
    @DisplayName("cash and shares are conserved across a trade")
    void conservationAcrossOneTrade() {
        book.accounts().endowAll(1_000_000, 1_000);
        long cash0 = book.accounts().totalCash();
        long shares0 = book.accounts().totalShares();

        book.submitLimit(1, 3, Side.SELL, 100, 10);
        book.submitLimit(2, 5, Side.BUY, 100, 10);

        assertEquals(cash0, book.accounts().totalCash());
        assertEquals(shares0, book.accounts().totalShares());
        assertEquals(1_000_000 - 1000, book.accounts().cash(5));
        assertEquals(1_000_000 + 1000, book.accounts().cash(3));
        assertEquals(1_010, book.accounts().shares(5));
        assertEquals(990, book.accounts().shares(3));
    }

    // ---------------------------------------------------------------- scale

    @Test
    @DisplayName("a million resting orders behave, and cancel still finds them")
    void millionRestingOrders() {
        OrderBook big = new OrderBook(1 << 20, 1_100_000, 4, EventSink.NOOP);
        final int n = 1_000_000;
        for (int i = 0; i < n; i++) {
            big.submitLimit(i + 1, i & 3, Side.BUY, 1000 + (i % 5000), 10);
        }
        assertEquals(n, big.openOrders());
        assertEquals(5999, big.bestBid());

        // cancel a scattering of them, including deep inside long queues
        for (int i = 0; i < n; i += 999) {
            assertTrue(big.cancel(i + 1), "cancel by id must find order " + (i + 1));
        }
        assertEquals(n - ((n + 998) / 999), big.openOrders());
        big.checkInvariants();
    }

    private byte lastReject() {
        List<RecordingSink.Rec> r = sink.ofType(EventType.REJECTED);
        return r.get(r.size() - 1).reason();
    }
}
