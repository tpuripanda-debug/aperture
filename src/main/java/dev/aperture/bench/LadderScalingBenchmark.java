package dev.aperture.bench;

import dev.aperture.book.EventSink;
import dev.aperture.book.OrderBook;
import dev.aperture.book.Side;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;

import java.util.concurrent.TimeUnit;

/**
 * The complexity proof.
 *
 * <p>Big-O claims are cheap to write and easy to get wrong, so this benchmark measures the
 * three operations the design claims are constant-time at book sizes spanning three orders
 * of magnitude, from ten thousand resting orders to four million. If the claim is true the
 * per-operation time is flat across {@code restingOrders}; if the structure were really a
 * tree, or cancel really walked a queue, the line would bend and the numbers in
 * BENCHMARK.md would show it.
 *
 * <ul>
 *   <li>{@link #bestQuote} reads top of book: two cursor field loads.</li>
 *   <li>{@link #cancelAndReinsert} cancels a resting order chosen so it is deep inside a
 *       long FIFO, then puts a fresh one back, keeping the book size fixed. One hash probe,
 *       one intrusive unlink, one tail append.</li>
 *   <li>{@link #restingInsert} adds and removes at the tail of a level.</li>
 * </ul>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
@Fork(value = 1, jvmArgsAppend = {"-Xms6g", "-Xmx6g", "-XX:+UseParallelGC"})
@Warmup(iterations = 3, time = 2, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 2, timeUnit = TimeUnit.SECONDS)
public class LadderScalingBenchmark {

    private static final int MAX_TICKS = 1 << 20;
    private static final int ACCOUNTS = 8;

    @Param({"10000", "100000", "1000000", "4000000"})
    public int restingOrders;

    /** Ticks the resting orders are spread across. Fewer ticks means deeper FIFOs. */
    @Param({"64"})
    public int levels;

    private OrderBook book;
    private long[] liveIds;
    private int[] livePrices;
    private int cursor;
    private long nextId;

    @Setup(Level.Trial)
    public void setup() {
        int capacity = restingOrders + 1_000_000;
        book = new OrderBook(MAX_TICKS, capacity, ACCOUNTS, EventSink.NOOP);
        liveIds = new long[restingOrders];
        livePrices = new int[restingOrders];
        int base = (1 << 19) - levels - 1; // all bids, all below the (empty) ask side
        nextId = 1;
        for (int i = 0; i < restingOrders; i++) {
            int px = base - (i % levels);
            long id = nextId++;
            book.submitLimit(id, i % ACCOUNTS, Side.BUY, px, 10);
            liveIds[i] = id;
            livePrices[i] = px;
        }
        if (book.openOrders() != restingOrders) {
            throw new IllegalStateException("preload failed: " + book.openOrders() + " of " + restingOrders);
        }
        // Step through the live set with a stride coprime to its size, so successive cancels
        // hit unrelated positions and unrelated cache lines instead of marching linearly.
        cursor = 0;
    }

    @TearDown(Level.Trial)
    public void teardown() {
        System.out.printf("%n  [teardown] resting=%,d openOrders=%,d bestBid=%d%n",
                restingOrders, book.openOrders(), book.bestBid());
    }

    @Benchmark
    public int bestQuote() {
        return book.bestBid() ^ book.bestAsk();
    }

    @Benchmark
    public void cancelAndReinsert(Blackhole bh) {
        int i = cursor;
        cursor = i + 7919 >= liveIds.length ? (i + 7919) - liveIds.length : i + 7919;
        long id = liveIds[i];
        int px = livePrices[i];
        bh.consume(book.cancel(id));
        long fresh = nextId++;
        book.submitLimit(fresh, 0, Side.BUY, px, 10);
        liveIds[i] = fresh;
    }

    @Benchmark
    public void restingInsert(Blackhole bh) {
        long id = nextId++;
        int px = livePrices[0];
        bh.consume(book.submitLimit(id, 0, Side.BUY, px, 10));
        bh.consume(book.cancel(id));
    }
}
