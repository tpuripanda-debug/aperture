package dev.aperture.journal;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Forward cursor over a journal file. The file is memory-mapped and fields are read with
 * absolute gets, so iterating costs no allocation and no copying.
 *
 * <p>A trailing partial record, which is what a crash mid-write leaves behind, is simply
 * not counted: {@link #recordCount()} is computed by integer division, so the torn tail is
 * invisible to the replayer. Everything the reader hands back is a record the writer
 * finished.
 */
public final class JournalReader implements Closeable {

    private final FileChannel channel;
    private final MappedByteBuffer map;
    private final long recordCount;
    private long index = -1;
    private int base;

    public JournalReader(Path path) throws IOException {
        this.channel = FileChannel.open(path, StandardOpenOption.READ);
        long size = channel.size();
        if (size < RecordFormat.HEADER_SIZE) {
            throw new IOException("journal too short to contain a header: " + path);
        }
        this.map = channel.map(FileChannel.MapMode.READ_ONLY, 0, size);
        map.order(ByteOrder.BIG_ENDIAN);
        int magic = map.getInt(0);
        if (magic != RecordFormat.MAGIC) {
            throw new IOException("bad journal magic 0x" + Integer.toHexString(magic) + " in " + path);
        }
        int version = map.getInt(4);
        if (version != RecordFormat.VERSION) {
            throw new IOException("unsupported journal version " + version);
        }
        int recordSize = map.getInt(8);
        if (recordSize != RecordFormat.RECORD_SIZE) {
            throw new IOException("unexpected record size " + recordSize);
        }
        this.recordCount = (size - RecordFormat.HEADER_SIZE) / RecordFormat.RECORD_SIZE;
    }

    /** Complete records in the file; a torn tail is excluded. */
    public long recordCount() {
        return recordCount;
    }

    /** Advances to the next record. Returns false at end of file. */
    public boolean next() {
        if (index + 1 >= recordCount) return false;
        index++;
        base = (int) (RecordFormat.HEADER_SIZE + index * RecordFormat.RECORD_SIZE);
        return true;
    }

    public long position() { return index; }

    public byte type()        { return map.get(base + RecordFormat.OFF_TYPE); }
    public byte side()        { return map.get(base + RecordFormat.OFF_SIDE); }
    public byte orderType()   { return map.get(base + RecordFormat.OFF_ORDER_TYPE); }
    public byte timeInForce() { return map.get(base + RecordFormat.OFF_TIF); }
    public int  accountA()    { return map.getInt(base + RecordFormat.OFF_ACCOUNT_A); }
    public int  priceA()      { return map.getInt(base + RecordFormat.OFF_PRICE_A); }
    public int  accountB()    { return map.getInt(base + RecordFormat.OFF_ACCOUNT_B); }
    public long qtyA()        { return map.getLong(base + RecordFormat.OFF_QTY_A); }
    public long qtyB()        { return map.getLong(base + RecordFormat.OFF_QTY_B); }
    public long orderIdA()    { return map.getLong(base + RecordFormat.OFF_ORDER_ID_A); }
    public long orderIdB()    { return map.getLong(base + RecordFormat.OFF_ORDER_ID_B); }

    // Named views for TRADE records, so replay-verification code reads like what it means.
    public int  makerAccount()  { return accountA(); }
    public int  takerAccount()  { return accountB(); }
    public int  tradePrice()    { return priceA(); }
    public long tradeQty()      { return qtyA(); }
    public long tradeSeq()      { return qtyB(); }
    public long makerOrderId()  { return orderIdA(); }
    public long takerOrderId()  { return orderIdB(); }

    // Named views for REPLACE records.
    public int  newPrice()   { return accountB(); }
    public long newQty()     { return qtyB(); }
    public long newOrderId() { return orderIdB(); }

    /** Copies the current record's 48 bytes into {@code dst}. Used by the byte-equality test. */
    public void copyRecord(ByteBuffer dst) {
        for (int i = 0; i < RecordFormat.RECORD_SIZE; i++) dst.put(map.get(base + i));
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
