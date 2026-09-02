package dev.aperture.book;

/**
 * A single-instrument, single-threaded, price-time priority central limit order book.
 *
 * <h2>Layout</h2>
 *
 * <p><b>The ladder.</b> Prices are integer ticks in {@code [0, maxTicks)} and the ladder
 * is three parallel arrays indexed directly by tick: {@code levelHead}, {@code levelTail}
 * and {@code levelQty}. Finding the price level for a limit order is an array index, not a
 * tree descent and not a hash. That is the whole reason a ladder is used instead of the
 * textbook {@code TreeMap<Price, Deque<Order>>}: the textbook version costs a
 * {@code O(log n)} comparison chain of pointer-chasing cache misses per order, and
 * allocates a deque the first time any price is touched.
 *
 * <p><b>The queue at each level.</b> Orders live in preallocated slots. The FIFO at a
 * price is an intrusive doubly-linked list threaded through {@code slotNext} and
 * {@code slotPrev}, which are {@code int[]} indexed by slot. Intrusive means the link
 * fields belong to the order itself rather than to node objects the list allocates, so
 * appending an order writes two ints and unlinking one writes two ints. Because the list
 * is doubly linked and the slot map gives the slot directly, cancelling an order in the
 * middle of a million-deep queue is O(1); it never walks the queue.
 *
 * <p><b>Top of book.</b> {@code bestBid} and {@code bestAsk} are cursors, so reading top of
 * book is a field load. They are maintained on every mutation. Inserting a better price
 * is a compare-and-set. When the best level empties, the next best is found through
 * {@link TickSet}, a three-level hierarchical bitmap over the ladder, in a bounded
 * handful of word probes rather than by scanning the empty ticks in between. So best
 * bid/ask is O(1), not O(1) amortised over a scan.
 *
 * <p><b>Cancel by id.</b> {@link LongIntOpenMap} maps order id to slot with open
 * addressing and backward-shift deletion, so cancel is one hash probe plus the O(1)
 * unlink, independent of how many orders rest.
 *
 * <h2>Allocation</h2>
 *
 * <p>Every array is allocated once in the constructor. {@link #submit}, {@link #cancel}
 * and {@link #replace} allocate nothing: no boxing, no iterators, no
 * {@code java.util} collections, no event objects (the {@link EventSink} contract is
 * primitives only, and consumers that want objects take them from an {@link EventPool}).
 * This is asserted, not assumed; see {@code AllocationTest}.
 *
 * <h2>Threading</h2>
 *
 * <p>Not thread safe, by design. A matching engine is a serialisation point; correctness
 * comes from a single thread owning the book, and throughput comes from that thread never
 * touching a lock, an atomic or a volatile.
 */
public final class OrderBook {

    /** No such price / no such slot. */
    public static final int NONE = -1;
    private static final int NIL = -1;

    private final int maxTicks;
    private final int maxOrders;

    // ---- price ladder, indexed by tick -------------------------------------------------
    private final int[] levelHead;
    private final int[] levelTail;
    private final long[] levelQty;
    private final TickSet bidTicks;
    private final TickSet askTicks;
    private int bestBid = NONE;
    private int bestAsk = NONE;

    // ---- order slots, struct-of-arrays -------------------------------------------------
    private final long[] slotOrderId;
    private final long[] slotQty;
    private final long[] slotSeq;
    private final int[] slotAccount;
    private final int[] slotPrice;
    private final int[] slotNext;
    private final int[] slotPrev;
    private final byte[] slotSide;
    private int freeHead;
    private int openOrders;

    private final LongIntOpenMap idToSlot;
    private final Accounts accounts;
    private EventSink sink;

    private long nextOrderSeq = 1;
    private long nextTradeSeq = 1;

    public OrderBook(int maxTicks, int maxOrders, int accountCount, EventSink sink) {
        if (maxTicks <= 0) throw new IllegalArgumentException("maxTicks must be positive");
        if (maxOrders <= 0) throw new IllegalArgumentException("maxOrders must be positive");
        this.maxTicks = maxTicks;
        this.maxOrders = maxOrders;
        this.sink = sink == null ? EventSink.NOOP : sink;

        this.levelHead = new int[maxTicks];
        this.levelTail = new int[maxTicks];
        this.levelQty = new long[maxTicks];
        java.util.Arrays.fill(levelHead, NIL);
        java.util.Arrays.fill(levelTail, NIL);
        this.bidTicks = new TickSet(maxTicks);
        this.askTicks = new TickSet(maxTicks);

        this.slotOrderId = new long[maxOrders];
        this.slotQty = new long[maxOrders];
        this.slotSeq = new long[maxOrders];
        this.slotAccount = new int[maxOrders];
        this.slotPrice = new int[maxOrders];
        this.slotNext = new int[maxOrders];
        this.slotPrev = new int[maxOrders];
        this.slotSide = new byte[maxOrders];

        this.idToSlot = new LongIntOpenMap(maxOrders);
        this.accounts = new Accounts(accountCount);
        buildFreeList();
    }

    private void buildFreeList() {
        for (int i = 0; i < maxOrders - 1; i++) slotNext[i] = i + 1;
        slotNext[maxOrders - 1] = NIL;
        freeHead = 0;
        openOrders = 0;
    }

    public void setSink(EventSink sink) {
        this.sink = sink == null ? EventSink.NOOP : sink;
    }

    public EventSink sink() {
        return sink;
    }

    public Accounts accounts() {
        return accounts;
    }

    public int maxTicks() {
        return maxTicks;
    }

    public int maxOrders() {
        return maxOrders;
    }

    // =====================================================================================
    // Commands
    // =====================================================================================

    /**
     * Submits a new order and matches it against the book.
     *
     * @param price ignored for {@link OrderType#MARKET}
     * @return the quantity that did not trade (0 if fully filled; for a rejected order,
     *         the full quantity)
     */
    public long submit(long orderId, int account, byte side, byte type, byte tif, int price, long qty) {
        if (qty <= 0) {
            sink.onRejected(orderId, account, RejectReason.INVALID_QUANTITY);
            return qty;
        }
        if (account < 0 || account >= accounts.count()) {
            sink.onRejected(orderId, account, RejectReason.UNKNOWN_ACCOUNT);
            return qty;
        }
        int limitPrice;
        if (type == OrderType.MARKET) {
            // A market order is a limit order that will pay any price on the ladder, and
            // never rests: unmatched remainder is cancelled.
            limitPrice = side == Side.BUY ? maxTicks - 1 : 0;
            if (tif == TimeInForce.GTC) tif = TimeInForce.IOC;
        } else {
            if (price < 0 || price >= maxTicks) {
                sink.onRejected(orderId, account, RejectReason.PRICE_OUT_OF_RANGE);
                return qty;
            }
            limitPrice = price;
        }
        if (idToSlot.containsKey(orderId)) {
            sink.onRejected(orderId, account, RejectReason.DUPLICATE_ORDER_ID);
            return qty;
        }
        if (tif == TimeInForce.FOK && fillableQty(side, limitPrice, qty) < qty) {
            sink.onRejected(orderId, account, RejectReason.FOK_NOT_FILLABLE);
            return qty;
        }

        long seq = nextOrderSeq++;
        sink.onAccepted(orderId, account, side, limitPrice, qty, seq);

        long remaining = side == Side.BUY
                ? matchBuy(orderId, account, limitPrice, qty)
                : matchSell(orderId, account, limitPrice, qty);

        if (remaining == 0) return 0;

        if (type == OrderType.MARKET || tif == TimeInForce.IOC || tif == TimeInForce.FOK) {
            // FOK reaching here would be a bug in fillableQty; IOC and MARKET cancel the rest.
            sink.onCanceled(orderId, account, side, limitPrice, remaining);
            return remaining;
        }
        if (freeHead == NIL) {
            sink.onRejected(orderId, account, RejectReason.BOOK_CAPACITY_FULL);
            return remaining;
        }
        rest(orderId, account, side, limitPrice, remaining, seq);
        return remaining;
    }

    /** Convenience: a plain resting limit order. */
    public long submitLimit(long orderId, int account, byte side, int price, long qty) {
        return submit(orderId, account, side, OrderType.LIMIT, TimeInForce.GTC, price, qty);
    }

    /** Convenience: a market order. */
    public long submitMarket(long orderId, int account, byte side, long qty) {
        return submit(orderId, account, side, OrderType.MARKET, TimeInForce.IOC, 0, qty);
    }

    /**
     * Cancels a resting order. O(1): one hash probe for the slot, then an intrusive unlink.
     *
     * @return true if an order was removed
     */
    public boolean cancel(long orderId) {
        int slot = idToSlot.remove(orderId);
        if (slot == LongIntOpenMap.NOT_FOUND) {
            sink.onRejected(orderId, 0, RejectReason.UNKNOWN_ORDER_ID);
            return false;
        }
        int price = slotPrice[slot];
        byte side = slotSide[slot];
        int account = slotAccount[slot];
        long remaining = slotQty[slot];
        unlink(slot);
        freeSlot(slot);
        openOrders--;
        sink.onCanceled(orderId, account, side, price, remaining);
        return true;
    }

    /**
     * Cancel/replace.
     *
     * <p>Priority is retained only when the price is unchanged and the quantity is not
     * increased, which is the standard exchange rule: you may give up size for free, but
     * asking for more size, or a better price, puts you at the back of the new queue. A
     * priority-losing replace is a cancel followed by a fresh submit, so it can trade
     * immediately if the new price crosses.
     *
     * @return true if the original order existed and was replaced
     */
    public boolean replace(long orderId, long newOrderId, int newPrice, long newQty) {
        int slot = idToSlot.get(orderId);
        if (slot == LongIntOpenMap.NOT_FOUND) {
            sink.onRejected(orderId, 0, RejectReason.UNKNOWN_ORDER_ID);
            return false;
        }
        int account = slotAccount[slot];
        byte side = slotSide[slot];
        if (newQty <= 0) {
            sink.onRejected(newOrderId, account, RejectReason.INVALID_QUANTITY);
            return false;
        }
        if (newPrice < 0 || newPrice >= maxTicks) {
            sink.onRejected(newOrderId, account, RejectReason.PRICE_OUT_OF_RANGE);
            return false;
        }
        if (newOrderId != orderId && idToSlot.containsKey(newOrderId)) {
            sink.onRejected(newOrderId, account, RejectReason.DUPLICATE_ORDER_ID);
            return false;
        }

        int price = slotPrice[slot];
        long remaining = slotQty[slot];

        if (newPrice == price && newQty <= remaining) {
            levelQty[price] -= (remaining - newQty);
            slotQty[slot] = newQty;
            if (newOrderId != orderId) {
                idToSlot.remove(orderId);
                idToSlot.put(newOrderId, slot);
                slotOrderId[slot] = newOrderId;
            }
            sink.onReplaced(orderId, newOrderId, account, side, newPrice, newQty, true);
            return true;
        }

        idToSlot.remove(orderId);
        unlink(slot);
        freeSlot(slot);
        openOrders--;
        sink.onReplaced(orderId, newOrderId, account, side, newPrice, newQty, false);
        submit(newOrderId, account, side, OrderType.LIMIT, TimeInForce.GTC, newPrice, newQty);
        return true;
    }

    // =====================================================================================
    // Matching
    // =====================================================================================

    private long matchBuy(long takerId, int takerAccount, int limitPrice, long remaining) {
        while (remaining > 0) {
            int px = bestAsk;
            if (px == NONE || px > limitPrice) break;
            int slot = levelHead[px];
            while (slot != NIL && remaining > 0) {
                long avail = slotQty[slot];
                long traded = avail <= remaining ? avail : remaining;
                remaining -= traded;
                slotQty[slot] = avail - traded;
                levelQty[px] -= traded;
                accounts.settle(takerAccount, slotAccount[slot], px, traded);
                sink.onTrade(slotOrderId[slot], takerId, slotAccount[slot], takerAccount,
                        Side.BUY, px, traded, nextTradeSeq++);
                if (traded == avail) {
                    int next = slotNext[slot];
                    idToSlot.remove(slotOrderId[slot]);
                    freeSlot(slot);
                    openOrders--;
                    slot = next;
                }
            }
            levelHead[px] = slot;
            if (slot == NIL) {
                levelTail[px] = NIL;
                askTicks.clear(px);
                bestAsk = askTicks.nextSetBit(px + 1);
            } else {
                slotPrev[slot] = NIL;
            }
        }
        return remaining;
    }

    private long matchSell(long takerId, int takerAccount, int limitPrice, long remaining) {
        while (remaining > 0) {
            int px = bestBid;
            if (px == NONE || px < limitPrice) break;
            int slot = levelHead[px];
            while (slot != NIL && remaining > 0) {
                long avail = slotQty[slot];
                long traded = avail <= remaining ? avail : remaining;
                remaining -= traded;
                slotQty[slot] = avail - traded;
                levelQty[px] -= traded;
                accounts.settle(slotAccount[slot], takerAccount, px, traded);
                sink.onTrade(slotOrderId[slot], takerId, slotAccount[slot], takerAccount,
                        Side.SELL, px, traded, nextTradeSeq++);
                if (traded == avail) {
                    int next = slotNext[slot];
                    idToSlot.remove(slotOrderId[slot]);
                    freeSlot(slot);
                    openOrders--;
                    slot = next;
                }
            }
            levelHead[px] = slot;
            if (slot == NIL) {
                levelTail[px] = NIL;
                bidTicks.clear(px);
                bestBid = bidTicks.prevSetBit(px - 1);
            } else {
                slotPrev[slot] = NIL;
            }
        }
        return remaining;
    }

    /**
     * How much of {@code need} could trade right now at or better than {@code limitPrice}.
     * Uses the per-level aggregate, so it walks price levels, not orders, and stops as soon
     * as it has seen enough. This is the FOK gate: it runs before any mutation, so a
     * non-fillable FOK leaves the book untouched.
     */
    public long fillableQty(byte side, int limitPrice, long need) {
        long total = 0;
        if (side == Side.BUY) {
            int px = bestAsk;
            while (px != NONE && px <= limitPrice && total < need) {
                total += levelQty[px];
                px = askTicks.nextSetBit(px + 1);
            }
        } else {
            int px = bestBid;
            while (px != NONE && px >= limitPrice && total < need) {
                total += levelQty[px];
                px = bidTicks.prevSetBit(px - 1);
            }
        }
        return total;
    }

    // =====================================================================================
    // Ladder maintenance
    // =====================================================================================

    private void rest(long orderId, int account, byte side, int price, long qty, long seq) {
        int slot = allocSlot();
        slotOrderId[slot] = orderId;
        slotAccount[slot] = account;
        slotSide[slot] = side;
        slotPrice[slot] = price;
        slotQty[slot] = qty;
        slotSeq[slot] = seq;
        slotNext[slot] = NIL;

        int tail = levelTail[price];
        if (tail == NIL) {
            slotPrev[slot] = NIL;
            levelHead[price] = slot;
            levelTail[price] = slot;
            if (side == Side.BUY) {
                bidTicks.set(price);
                if (bestBid == NONE || price > bestBid) bestBid = price;
            } else {
                askTicks.set(price);
                if (bestAsk == NONE || price < bestAsk) bestAsk = price;
            }
        } else {
            slotPrev[slot] = tail;
            slotNext[tail] = slot;
            levelTail[price] = slot;
        }
        levelQty[price] += qty;
        idToSlot.put(orderId, slot);
        openOrders++;
    }

    /** Intrusive unlink. Two int writes, plus best-price repair only if the level emptied. */
    private void unlink(int slot) {
        int price = slotPrice[slot];
        int prev = slotPrev[slot];
        int next = slotNext[slot];
        if (prev == NIL) levelHead[price] = next; else slotNext[prev] = next;
        if (next == NIL) levelTail[price] = prev; else slotPrev[next] = prev;
        levelQty[price] -= slotQty[slot];
        if (levelHead[price] == NIL) {
            if (slotSide[slot] == Side.BUY) {
                bidTicks.clear(price);
                if (price == bestBid) bestBid = bidTicks.prevSetBit(price - 1);
            } else {
                askTicks.clear(price);
                if (price == bestAsk) bestAsk = askTicks.nextSetBit(price + 1);
            }
        }
    }

    private int allocSlot() {
        int slot = freeHead;
        freeHead = slotNext[slot];
        return slot;
    }

    private void freeSlot(int slot) {
        slotQty[slot] = 0;
        slotOrderId[slot] = 0;
        slotNext[slot] = freeHead;
        freeHead = slot;
    }

    // =====================================================================================
    // Queries
    // =====================================================================================

    public int bestBid() { return bestBid; }

    public int bestAsk() { return bestAsk; }

    public int spread() {
        return (bestBid == NONE || bestAsk == NONE) ? NONE : bestAsk - bestBid;
    }

    public long qtyAt(byte side, int price) {
        if (price < 0 || price >= maxTicks) return 0;
        if (levelHead[price] == NIL) return 0;
        return slotSide[levelHead[price]] == side ? levelQty[price] : 0;
    }

    public int orderCountAt(byte side, int price) {
        if (price < 0 || price >= maxTicks) return 0;
        int slot = levelHead[price];
        if (slot == NIL || slotSide[slot] != side) return 0;
        int n = 0;
        while (slot != NIL) { n++; slot = slotNext[slot]; }
        return n;
    }

    public int openOrders() { return openOrders; }

    public boolean contains(long orderId) { return idToSlot.containsKey(orderId); }

    public long remainingQty(long orderId) {
        int slot = idToSlot.get(orderId);
        return slot == LongIntOpenMap.NOT_FOUND ? 0 : slotQty[slot];
    }

    public int priceOf(long orderId) {
        int slot = idToSlot.get(orderId);
        return slot == LongIntOpenMap.NOT_FOUND ? NONE : slotPrice[slot];
    }

    public byte sideOf(long orderId) {
        int slot = idToSlot.get(orderId);
        if (slot == LongIntOpenMap.NOT_FOUND) throw new IllegalArgumentException("no such order " + orderId);
        return slotSide[slot];
    }

    public long arrivalSeqOf(long orderId) {
        int slot = idToSlot.get(orderId);
        return slot == LongIntOpenMap.NOT_FOUND ? 0 : slotSeq[slot];
    }

    public long tradeCount() { return nextTradeSeq - 1; }

    public long acceptedCount() { return nextOrderSeq - 1; }

    /** Order id at position {@code index} in the FIFO at a price, or 0. For tests. */
    public long orderIdAt(int price, int index) {
        int slot = levelHead[price];
        while (slot != NIL && index-- > 0) slot = slotNext[slot];
        return slot == NIL ? 0 : slotOrderId[slot];
    }

    /** Wipes the book back to its constructed state without reallocating anything. */
    public void reset() {
        java.util.Arrays.fill(levelHead, NIL);
        java.util.Arrays.fill(levelTail, NIL);
        java.util.Arrays.fill(levelQty, 0L);
        bidTicks.clearAll();
        askTicks.clearAll();
        bestBid = NONE;
        bestAsk = NONE;
        idToSlot.clear();
        accounts.reset();
        nextOrderSeq = 1;
        nextTradeSeq = 1;
        buildFreeList();
    }

    // =====================================================================================
    // State snapshot
    // =====================================================================================

    /**
     * A canonical byte encoding of everything that defines the book's state: top of book,
     * counters, every resting order in ladder order and queue order, and the full account
     * ledger. Slot indices and free-list shape are deliberately excluded, because they are
     * allocator bookkeeping rather than state.
     *
     * <p>This is what makes "recovery is deterministic" a testable claim rather than a
     * hopeful one: replay the journal into a fresh book, snapshot both, compare the arrays.
     * Anything that differs, differs byte for byte and points at the field that drifted.
     */
    public byte[] snapshotState() {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(1 << 16);
        try (java.io.DataOutputStream out = new java.io.DataOutputStream(bos)) {
            out.writeInt(bestBid);
            out.writeInt(bestAsk);
            out.writeInt(openOrders);
            out.writeLong(nextOrderSeq);
            out.writeLong(nextTradeSeq);

            out.writeByte(Side.BUY);
            for (int px = bidTicks.prevSetBit(maxTicks - 1); px != NONE; px = bidTicks.prevSetBit(px - 1)) {
                writeLevel(out, px);
            }
            out.writeInt(NONE);

            out.writeByte(Side.SELL);
            for (int px = askTicks.nextSetBit(0); px != NONE; px = askTicks.nextSetBit(px + 1)) {
                writeLevel(out, px);
            }
            out.writeInt(NONE);

            out.writeInt(accounts.count());
            for (int a = 0; a < accounts.count(); a++) {
                out.writeLong(accounts.cash(a));
                out.writeLong(accounts.shares(a));
            }
        } catch (java.io.IOException e) {
            throw new AssertionError("ByteArrayOutputStream cannot fail", e);
        }
        return bos.toByteArray();
    }

    private void writeLevel(java.io.DataOutputStream out, int px) throws java.io.IOException {
        out.writeInt(px);
        out.writeLong(levelQty[px]);
        for (int slot = levelHead[px]; slot != NIL; slot = slotNext[slot]) {
            out.writeLong(slotOrderId[slot]);
            out.writeInt(slotAccount[slot]);
            out.writeLong(slotQty[slot]);
            out.writeLong(slotSeq[slot]);
        }
        out.writeLong(0L); // end-of-queue marker; order id 0 is illegal
    }

    /** Human-readable top-of-book depth, for debugging. Allocates; never call it on the hot path. */
    public String depthString(int levels) {
        StringBuilder sb = new StringBuilder();
        sb.append("bid                 ask\n");
        int b = bestBid, a = bestAsk;
        for (int i = 0; i < levels; i++) {
            String bs = b == NONE ? "" : levelQty[b] + " @ " + b;
            String as = a == NONE ? "" : a + " @ " + levelQty[a];
            sb.append(String.format("%18s | %-18s%n", bs, as));
            if (b != NONE) b = bidTicks.prevSetBit(b - 1);
            if (a != NONE) a = askTicks.nextSetBit(a + 1);
            if (b == NONE && a == NONE) break;
        }
        return sb.toString();
    }

    /**
     * Full internal consistency audit. Deliberately O(book): it is a test and debugging
     * tool, not something the engine calls.
     *
     * @throws IllegalStateException on the first inconsistency found
     */
    public void checkInvariants() {
        if (bestBid != NONE && bestAsk != NONE && bestBid >= bestAsk) {
            throw new IllegalStateException("crossed book: bid " + bestBid + " >= ask " + bestAsk);
        }
        int counted = 0;
        for (int px = 0; px < maxTicks; px++) {
            int head = levelHead[px];
            if (head == NIL) {
                if (levelTail[px] != NIL) throw new IllegalStateException("tail without head at " + px);
                if (levelQty[px] != 0) throw new IllegalStateException("qty on empty level " + px);
                if (bidTicks.get(px) || askTicks.get(px)) throw new IllegalStateException("bit set on empty level " + px);
                continue;
            }
            byte side = slotSide[head];
            if (side == Side.BUY) {
                if (!bidTicks.get(px)) throw new IllegalStateException("missing bid bit at " + px);
                if (px > bestBid) throw new IllegalStateException("bid level " + px + " above bestBid " + bestBid);
            } else {
                if (!askTicks.get(px)) throw new IllegalStateException("missing ask bit at " + px);
                if (px < bestAsk) throw new IllegalStateException("ask level " + px + " below bestAsk " + bestAsk);
            }
            long sum = 0;
            int prev = NIL;
            long lastSeq = 0;
            for (int slot = head; slot != NIL; slot = slotNext[slot]) {
                if (slotPrev[slot] != prev) throw new IllegalStateException("broken prev link at slot " + slot);
                if (slotPrice[slot] != px) throw new IllegalStateException("slot " + slot + " on wrong level");
                if (slotSide[slot] != side) throw new IllegalStateException("mixed sides at level " + px);
                if (slotQty[slot] <= 0) throw new IllegalStateException("non-positive resting qty at slot " + slot);
                if (slotSeq[slot] <= lastSeq) throw new IllegalStateException("FIFO out of arrival order at level " + px);
                if (idToSlot.get(slotOrderId[slot]) != slot) throw new IllegalStateException("slot map desync for order " + slotOrderId[slot]);
                lastSeq = slotSeq[slot];
                sum += slotQty[slot];
                prev = slot;
                counted++;
            }
            if (levelTail[px] != prev) throw new IllegalStateException("bad tail at level " + px);
            if (levelQty[px] != sum) throw new IllegalStateException("level qty drift at " + px + ": " + levelQty[px] + " vs " + sum);
        }
        if (counted != openOrders) throw new IllegalStateException("openOrders " + openOrders + " but counted " + counted);
        if (idToSlot.size() != openOrders) throw new IllegalStateException("slot map size " + idToSlot.size() + " but openOrders " + openOrders);
        if (bestBid != NONE && levelHead[bestBid] == NIL) throw new IllegalStateException("bestBid points at empty level");
        if (bestAsk != NONE && levelHead[bestAsk] == NIL) throw new IllegalStateException("bestAsk points at empty level");
    }
}
