package dev.aperture.journal;

import dev.aperture.book.CompositeEventSink;
import dev.aperture.book.EventSink;
import dev.aperture.book.OrderBook;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;

/**
 * An {@link OrderBook} with write-ahead journalling wrapped around its command surface.
 *
 * <p>The ordering rule is: <b>record the command, then apply it</b>. The journal therefore
 * always contains at least as much as the book has done, never less. If the process dies
 * between the record and the apply, replay redoes a command the live book never finished,
 * which converges to the same state; if the rule were reversed, the book could do work no
 * record exists for, and that state is unrecoverable.
 *
 * <p>Trades are appended by {@link JournalingSink} from inside the match, so a command
 * record is immediately followed in the file by the fills it caused.
 */
public final class JournaledEngine implements Closeable {

    private final OrderBook book;
    private final Journal journal;

    public JournaledEngine(int maxTicks, int maxOrders, int accountCount, Path journalPath, EventSink downstream)
            throws IOException {
        this.journal = new Journal(journalPath);
        EventSink journaling = new JournalingSink(journal);
        EventSink sink = downstream == null ? journaling : new CompositeEventSink(journaling, downstream);
        this.book = new OrderBook(maxTicks, maxOrders, accountCount, sink);
    }

    public OrderBook book() {
        return book;
    }

    public Journal journal() {
        return journal;
    }

    public long submit(long orderId, int account, byte side, byte orderType, byte tif, int price, long qty)
            throws IOException {
        journal.appendSubmit(orderId, account, side, orderType, tif, price, qty);
        return book.submit(orderId, account, side, orderType, tif, price, qty);
    }

    public boolean cancel(long orderId) throws IOException {
        journal.appendCancel(orderId);
        return book.cancel(orderId);
    }

    public boolean replace(long orderId, long newOrderId, int newPrice, long newQty) throws IOException {
        journal.appendReplace(orderId, newOrderId, newPrice, newQty);
        return book.replace(orderId, newOrderId, newPrice, newQty);
    }

    public void sync() throws IOException {
        journal.sync();
    }

    @Override
    public void close() throws IOException {
        journal.close();
    }
}
