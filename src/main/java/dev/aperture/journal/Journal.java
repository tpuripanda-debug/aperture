package dev.aperture.journal;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Append-only binary journal writer.
 *
 * <p>Writes go into a single preallocated direct {@link ByteBuffer} and are flushed to the
 * channel when it fills. There is no per-record object, no serialiser, and no allocation:
 * a record is eleven absolute {@code put} calls into a buffer whose position is known.
 *
 * <p>Append-only is not a stylistic choice. A journal you only ever append to has no
 * update-in-place window in which a crash can leave a half-modified record, so the only
 * damage a crash can do is a torn tail, which the reader detects by length and discards.
 * Everything before it is, by construction, exactly what the engine saw.
 */
public final class Journal implements Closeable {

    private final FileChannel channel;
    private final ByteBuffer buf;
    private long recordsWritten;

    public Journal(Path path) throws IOException {
        this(path, 1 << 20);
    }

    public Journal(Path path, int bufferBytes) throws IOException {
        int cap = Math.max(RecordFormat.RECORD_SIZE * 16, bufferBytes);
        cap -= cap % RecordFormat.RECORD_SIZE;
        this.channel = FileChannel.open(path,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
        this.buf = ByteBuffer.allocateDirect(cap).order(ByteOrder.BIG_ENDIAN);

        ByteBuffer header = ByteBuffer.allocate(RecordFormat.HEADER_SIZE).order(ByteOrder.BIG_ENDIAN);
        header.putInt(RecordFormat.MAGIC).putInt(RecordFormat.VERSION)
              .putInt(RecordFormat.RECORD_SIZE).putInt(0);
        header.flip();
        while (header.hasRemaining()) channel.write(header);
    }

    public long recordsWritten() {
        return recordsWritten;
    }

    private int begin() throws IOException {
        if (buf.remaining() < RecordFormat.RECORD_SIZE) flush();
        int base = buf.position();
        buf.position(base + RecordFormat.RECORD_SIZE);
        recordsWritten++;
        return base;
    }

    public void appendSubmit(long orderId, int account, byte side, byte orderType, byte tif,
                             int price, long qty) throws IOException {
        int b = begin();
        buf.put(b + RecordFormat.OFF_TYPE, RecordFormat.TYPE_SUBMIT);
        buf.put(b + RecordFormat.OFF_SIDE, side);
        buf.put(b + RecordFormat.OFF_ORDER_TYPE, orderType);
        buf.put(b + RecordFormat.OFF_TIF, tif);
        buf.putInt(b + RecordFormat.OFF_ACCOUNT_A, account);
        buf.putInt(b + RecordFormat.OFF_PRICE_A, price);
        buf.putInt(b + RecordFormat.OFF_ACCOUNT_B, 0);
        buf.putLong(b + RecordFormat.OFF_QTY_A, qty);
        buf.putLong(b + RecordFormat.OFF_QTY_B, 0L);
        buf.putLong(b + RecordFormat.OFF_ORDER_ID_A, orderId);
        buf.putLong(b + RecordFormat.OFF_ORDER_ID_B, 0L);
    }

    public void appendCancel(long orderId) throws IOException {
        int b = begin();
        buf.put(b + RecordFormat.OFF_TYPE, RecordFormat.TYPE_CANCEL);
        buf.put(b + RecordFormat.OFF_SIDE, (byte) 0);
        buf.put(b + RecordFormat.OFF_ORDER_TYPE, (byte) 0);
        buf.put(b + RecordFormat.OFF_TIF, (byte) 0);
        buf.putInt(b + RecordFormat.OFF_ACCOUNT_A, 0);
        buf.putInt(b + RecordFormat.OFF_PRICE_A, 0);
        buf.putInt(b + RecordFormat.OFF_ACCOUNT_B, 0);
        buf.putLong(b + RecordFormat.OFF_QTY_A, 0L);
        buf.putLong(b + RecordFormat.OFF_QTY_B, 0L);
        buf.putLong(b + RecordFormat.OFF_ORDER_ID_A, orderId);
        buf.putLong(b + RecordFormat.OFF_ORDER_ID_B, 0L);
    }

    public void appendReplace(long orderId, long newOrderId, int newPrice, long newQty) throws IOException {
        int b = begin();
        buf.put(b + RecordFormat.OFF_TYPE, RecordFormat.TYPE_REPLACE);
        buf.put(b + RecordFormat.OFF_SIDE, (byte) 0);
        buf.put(b + RecordFormat.OFF_ORDER_TYPE, (byte) 0);
        buf.put(b + RecordFormat.OFF_TIF, (byte) 0);
        buf.putInt(b + RecordFormat.OFF_ACCOUNT_A, 0);
        buf.putInt(b + RecordFormat.OFF_PRICE_A, 0);
        buf.putInt(b + RecordFormat.OFF_ACCOUNT_B, newPrice);
        buf.putLong(b + RecordFormat.OFF_QTY_A, 0L);
        buf.putLong(b + RecordFormat.OFF_QTY_B, newQty);
        buf.putLong(b + RecordFormat.OFF_ORDER_ID_A, orderId);
        buf.putLong(b + RecordFormat.OFF_ORDER_ID_B, newOrderId);
    }

    public void appendTrade(long makerOrderId, long takerOrderId, int makerAccount, int takerAccount,
                            byte takerSide, int price, long qty, long seq) throws IOException {
        int b = begin();
        buf.put(b + RecordFormat.OFF_TYPE, RecordFormat.TYPE_TRADE);
        buf.put(b + RecordFormat.OFF_SIDE, takerSide);
        buf.put(b + RecordFormat.OFF_ORDER_TYPE, (byte) 0);
        buf.put(b + RecordFormat.OFF_TIF, (byte) 0);
        buf.putInt(b + RecordFormat.OFF_ACCOUNT_A, makerAccount);
        buf.putInt(b + RecordFormat.OFF_PRICE_A, price);
        buf.putInt(b + RecordFormat.OFF_ACCOUNT_B, takerAccount);
        buf.putLong(b + RecordFormat.OFF_QTY_A, qty);
        buf.putLong(b + RecordFormat.OFF_QTY_B, seq);
        buf.putLong(b + RecordFormat.OFF_ORDER_ID_A, makerOrderId);
        buf.putLong(b + RecordFormat.OFF_ORDER_ID_B, takerOrderId);
    }

    /** Pushes buffered records to the OS. Does not force to the platter; see {@link #sync()}. */
    public void flush() throws IOException {
        buf.flip();
        while (buf.hasRemaining()) channel.write(buf);
        buf.clear();
    }

    /** Flush plus {@code fdatasync}. Durable, and slow enough that you choose when to pay for it. */
    public void sync() throws IOException {
        flush();
        channel.force(false);
    }

    @Override
    public void close() throws IOException {
        try {
            flush();
        } finally {
            channel.close();
        }
    }
}
