package dev.aperture.journal;

import dev.aperture.book.EventSink;
import dev.aperture.book.OrderBook;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Rebuilds book state by replaying the inbound commands in a journal.
 *
 * <p>Recovery is deterministic because the engine is: it is single-threaded, it holds no
 * clock, no random source and no floating point, and every decision it makes is a function
 * of the command sequence alone. So replaying the same commands into a book with the same
 * geometry must produce the same state, down to the byte encoding from
 * {@link OrderBook#snapshotState()}, and the same trade stream in the same order.
 *
 * <p>TRADE records are skipped rather than applied. They are output, not input; replay
 * regenerates them, which is what lets {@link ReplayResult#tradesReplayed} be compared
 * against the trades that were journalled the first time round.
 */
public final class JournalReplayer {

    /** What a replay produced. */
    public static final class ReplayResult {
        public final OrderBook book;
        public final long commandsApplied;
        public final long tradesInJournal;
        public final long tradesReplayed;

        ReplayResult(OrderBook book, long commandsApplied, long tradesInJournal, long tradesReplayed) {
            this.book = book;
            this.commandsApplied = commandsApplied;
            this.tradesInJournal = tradesInJournal;
            this.tradesReplayed = tradesReplayed;
        }

        @Override
        public String toString() {
            return "ReplayResult{commands=" + commandsApplied + ", journalledTrades=" + tradesInJournal
                    + ", replayedTrades=" + tradesReplayed + "}";
        }
    }

    private JournalReplayer() {}

    /** Replays into a fresh book with the given geometry. */
    public static ReplayResult replay(Path journalPath, int maxTicks, int maxOrders, int accountCount)
            throws IOException {
        return replay(journalPath, new OrderBook(maxTicks, maxOrders, accountCount, EventSink.NOOP), null);
    }

    /**
     * Replays into {@code book}, optionally teeing the regenerated events to {@code observer}.
     * The book's own sink is restored before returning.
     */
    public static ReplayResult replay(Path journalPath, OrderBook book, EventSink observer) throws IOException {
        EventSink original = book.sink();
        if (observer != null) book.setSink(observer);
        long commands = 0;
        long journalledTrades = 0;
        try (JournalReader r = new JournalReader(journalPath)) {
            while (r.next()) {
                switch (r.type()) {
                    case RecordFormat.TYPE_SUBMIT:
                        book.submit(r.orderIdA(), r.accountA(), r.side(), r.orderType(),
                                r.timeInForce(), r.priceA(), r.qtyA());
                        commands++;
                        break;
                    case RecordFormat.TYPE_CANCEL:
                        book.cancel(r.orderIdA());
                        commands++;
                        break;
                    case RecordFormat.TYPE_REPLACE:
                        book.replace(r.orderIdA(), r.newOrderId(), r.newPrice(), r.newQty());
                        commands++;
                        break;
                    case RecordFormat.TYPE_TRADE:
                        journalledTrades++;
                        break;
                    default:
                        throw new IOException("unknown record type " + r.type() + " at record " + r.position());
                }
            }
        } finally {
            book.setSink(original);
        }
        return new ReplayResult(book, commands, journalledTrades, book.tradeCount());
    }
}
