package dev.aperture.journal;

import dev.aperture.book.EventSink;

/**
 * Writes the outbound trade stream to the journal. Non-trade events are not journalled:
 * accepts, cancels and rejects are deterministic consequences of the inbound commands,
 * which are already on disk, so recording them would only add bytes that recovery ignores.
 * Trades are recorded because they are the thing an exchange must be able to prove, and
 * because they give replay an oracle to be checked against.
 *
 * <p>IO errors are wrapped in an unchecked exception on purpose. A matching engine that
 * cannot journal a trade it has already printed is in an unrecoverable state, and the only
 * correct behaviour is to stop, loudly, rather than keep matching into a hole in the record.
 */
public final class JournalingSink implements EventSink {

    /** Thrown when the journal cannot record a trade that has already happened. */
    public static final class JournalFailure extends RuntimeException {
        public JournalFailure(Throwable cause) { super("journal write failed", cause); }
    }

    private final Journal journal;

    public JournalingSink(Journal journal) {
        this.journal = journal;
    }

    @Override public void onAccepted(long orderId, int account, byte side, int price, long qty, long seq) {}

    @Override public void onRejected(long orderId, int account, byte reason) {}

    @Override
    public void onTrade(long makerOrderId, long takerOrderId, int makerAccount, int takerAccount,
                        byte takerSide, int price, long qty, long seq) {
        try {
            journal.appendTrade(makerOrderId, takerOrderId, makerAccount, takerAccount, takerSide, price, qty, seq);
        } catch (java.io.IOException e) {
            throw new JournalFailure(e);
        }
    }

    @Override public void onCanceled(long orderId, int account, byte side, int price, long remainingQty) {}

    @Override public void onReplaced(long oldOrderId, long newOrderId, int account, byte side,
                                     int newPrice, long newQty, boolean priorityRetained) {}
}
