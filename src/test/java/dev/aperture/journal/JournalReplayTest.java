package dev.aperture.journal;

import dev.aperture.book.EventSink;
import dev.aperture.book.EventType;
import dev.aperture.book.OrderBook;
import dev.aperture.book.OrderType;
import dev.aperture.book.RecordingSink;
import dev.aperture.book.Side;
import dev.aperture.book.TimeInForce;
import dev.aperture.load.OrderFlow;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class JournalReplayTest {

    private static final int TICKS = 1 << 16;
    private static final int SLOTS = 200_000;
    private static final int ACCOUNTS = 16;

    @Test
    @DisplayName("a replayed book is byte-identical to the live one")
    void replayIsByteIdentical(@TempDir Path dir) throws IOException {
        Path jp = dir.resolve("aperture.journal");
        byte[] liveState;
        long liveTrades;

        OrderFlow flow = OrderFlow.generate(60_000,
                new OrderFlow.Config().accountCount(ACCOUNTS).midTick(TICKS / 2).seed(0xC0FFEEL));

        try (JournaledEngine engine = new JournaledEngine(TICKS, SLOTS, ACCOUNTS, jp, null)) {
            engine.book().accounts().endowAll(10_000_000L, 5_000L);
            drive(engine, flow);
            engine.sync();
            engine.book().checkInvariants();
            liveState = engine.book().snapshotState();
            liveTrades = engine.book().tradeCount();
        }

        assertTrue(liveTrades > 1000, "the scenario must actually trade; got " + liveTrades);
        assertTrue(Files.size(jp) > RecordFormat.HEADER_SIZE);

        OrderBook rebuilt = new OrderBook(TICKS, SLOTS, ACCOUNTS, EventSink.NOOP);
        rebuilt.accounts().endowAll(10_000_000L, 5_000L);
        JournalReplayer.ReplayResult result = JournalReplayer.replay(jp, rebuilt, null);

        rebuilt.checkInvariants();
        assertEquals(liveTrades, result.tradesReplayed, "replay must regenerate every trade");
        assertEquals(result.tradesInJournal, result.tradesReplayed,
                "the journalled trade count and the replayed trade count must agree");
        assertArrayEquals(liveState, rebuilt.snapshotState(),
                "replayed state differs from live state");
    }

    @Test
    @DisplayName("the replayed trade stream matches the journalled one field for field")
    void replayedTradesMatchJournalledTrades(@TempDir Path dir) throws IOException {
        Path jp = dir.resolve("trades.journal");
        OrderFlow flow = OrderFlow.generate(20_000,
                new OrderFlow.Config().accountCount(ACCOUNTS).midTick(TICKS / 2).seed(99L));

        try (JournaledEngine engine = new JournaledEngine(TICKS, SLOTS, ACCOUNTS, jp, null)) {
            drive(engine, flow);
            engine.sync();
        }

        List<long[]> journalled = new ArrayList<>();
        try (JournalReader r = new JournalReader(jp)) {
            while (r.next()) {
                if (r.type() == RecordFormat.TYPE_TRADE) {
                    journalled.add(new long[]{r.makerOrderId(), r.takerOrderId(), r.makerAccount(),
                            r.takerAccount(), r.side(), r.tradePrice(), r.tradeQty(), r.tradeSeq()});
                }
            }
        }
        assertFalse(journalled.isEmpty());

        RecordingSink replaySink = new RecordingSink();
        OrderBook rebuilt = new OrderBook(TICKS, SLOTS, ACCOUNTS, EventSink.NOOP);
        JournalReplayer.replay(jp, rebuilt, replaySink);

        List<RecordingSink.Rec> replayed = replaySink.ofType(EventType.TRADE);
        assertEquals(journalled.size(), replayed.size());
        for (int i = 0; i < journalled.size(); i++) {
            long[] j = journalled.get(i);
            RecordingSink.Rec t = replayed.get(i);
            assertEquals(j[0], t.counterOrderId(), "maker order id at trade " + i);
            assertEquals(j[1], t.orderId(), "taker order id at trade " + i);
            assertEquals(j[2], t.counterAccount(), "maker account at trade " + i);
            assertEquals(j[3], t.account(), "taker account at trade " + i);
            assertEquals(j[4], t.side(), "taker side at trade " + i);
            assertEquals(j[5], t.price(), "price at trade " + i);
            assertEquals(j[6], t.qty(), "quantity at trade " + i);
            assertEquals(j[7], t.seq(), "trade sequence at trade " + i);
        }
    }

    @Test
    @DisplayName("replay is repeatable: two replays of one journal agree exactly")
    void replayIsRepeatable(@TempDir Path dir) throws IOException {
        Path jp = dir.resolve("repeat.journal");
        OrderFlow flow = OrderFlow.generate(15_000,
                new OrderFlow.Config().accountCount(ACCOUNTS).midTick(TICKS / 2).seed(5L));
        try (JournaledEngine engine = new JournaledEngine(TICKS, SLOTS, ACCOUNTS, jp, null)) {
            drive(engine, flow);
            engine.sync();
        }
        byte[] a = JournalReplayer.replay(jp, TICKS, SLOTS, ACCOUNTS).book.snapshotState();
        byte[] b = JournalReplayer.replay(jp, TICKS, SLOTS, ACCOUNTS).book.snapshotState();
        assertArrayEquals(a, b);
    }

    @Test
    @DisplayName("a torn tail from a crash mid-write is discarded, and everything before it survives")
    void tornTailIsIgnored(@TempDir Path dir) throws IOException {
        Path jp = dir.resolve("torn.journal");
        OrderFlow flow = OrderFlow.generate(5_000,
                new OrderFlow.Config().accountCount(ACCOUNTS).midTick(TICKS / 2).seed(11L));
        try (JournaledEngine engine = new JournaledEngine(TICKS, SLOTS, ACCOUNTS, jp, null)) {
            drive(engine, flow);
            engine.sync();
        }

        long recordsBefore;
        try (JournalReader r = new JournalReader(jp)) {
            recordsBefore = r.recordCount();
        }
        byte[] intact = JournalReplayer.replay(jp, TICKS, SLOTS, ACCOUNTS).book.snapshotState();

        // Simulate the process dying part way through writing the next record.
        try (RandomAccessFile raf = new RandomAccessFile(jp.toFile(), "rw")) {
            raf.setLength(raf.length() + 17);
        }

        try (JournalReader r = new JournalReader(jp)) {
            assertEquals(recordsBefore, r.recordCount(), "the partial record must not be counted");
        }
        assertArrayEquals(intact, JournalReplayer.replay(jp, TICKS, SLOTS, ACCOUNTS).book.snapshotState(),
                "a torn tail must not change the recovered state");
    }

    @Test
    @DisplayName("a truncated or corrupt header is refused rather than silently replayed")
    void badHeaderIsRefused(@TempDir Path dir) throws IOException {
        Path bad = dir.resolve("bad.journal");
        Files.write(bad, new byte[]{1, 2, 3});
        assertThrows(IOException.class, () -> new JournalReader(bad));

        Path wrongMagic = dir.resolve("magic.journal");
        Files.write(wrongMagic, new byte[RecordFormat.HEADER_SIZE]);
        assertThrows(IOException.class, () -> new JournalReader(wrongMagic));
    }

    @Test
    @DisplayName("every inbound command type survives a round trip through the file")
    void allCommandTypesRoundTrip(@TempDir Path dir) throws IOException {
        Path jp = dir.resolve("types.journal");
        try (JournaledEngine e = new JournaledEngine(TICKS, SLOTS, ACCOUNTS, jp, null)) {
            e.submit(1, 2, Side.SELL, OrderType.LIMIT, TimeInForce.GTC, 500, 50);
            e.submit(2, 3, Side.BUY, OrderType.LIMIT, TimeInForce.IOC, 400, 10);
            e.submit(3, 4, Side.BUY, OrderType.MARKET, TimeInForce.IOC, 0, 20);
            e.submit(4, 5, Side.BUY, OrderType.LIMIT, TimeInForce.FOK, 500, 10);
            e.replace(1, 11, 501, 5);
            e.cancel(11);
            e.sync();
        }

        try (JournalReader r = new JournalReader(jp)) {
            assertTrue(r.next());
            assertEquals(RecordFormat.TYPE_SUBMIT, r.type());
            assertEquals(1, r.orderIdA());
            assertEquals(2, r.accountA());
            assertEquals(Side.SELL, r.side());
            assertEquals(OrderType.LIMIT, r.orderType());
            assertEquals(TimeInForce.GTC, r.timeInForce());
            assertEquals(500, r.priceA());
            assertEquals(50, r.qtyA());
        }

        OrderBook live = new OrderBook(TICKS, SLOTS, ACCOUNTS, EventSink.NOOP);
        live.submit(1, 2, Side.SELL, OrderType.LIMIT, TimeInForce.GTC, 500, 50);
        live.submit(2, 3, Side.BUY, OrderType.LIMIT, TimeInForce.IOC, 400, 10);
        live.submit(3, 4, Side.BUY, OrderType.MARKET, TimeInForce.IOC, 0, 20);
        live.submit(4, 5, Side.BUY, OrderType.LIMIT, TimeInForce.FOK, 500, 10);
        live.replace(1, 11, 501, 5);
        live.cancel(11);

        assertArrayEquals(live.snapshotState(),
                JournalReplayer.replay(jp, TICKS, SLOTS, ACCOUNTS).book.snapshotState());
    }

    private static void drive(JournaledEngine engine, OrderFlow flow) throws IOException {
        for (int i = 0; i < flow.size; i++) {
            switch (flow.op[i]) {
                case OrderFlow.OP_SUBMIT -> engine.submit(flow.orderId[i], flow.account[i], flow.side[i],
                        flow.orderType[i], flow.tif[i], flow.price[i], flow.qty[i]);
                case OrderFlow.OP_CANCEL -> engine.cancel(flow.targetId[i]);
                default -> engine.replace(flow.targetId[i], flow.orderId[i], flow.price[i], flow.qty[i]);
            }
        }
    }
}
