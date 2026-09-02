package dev.aperture.bench;

import dev.aperture.book.EventSink;
import dev.aperture.book.OrderBook;
import dev.aperture.book.Side;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;

import java.util.concurrent.TimeUnit;

/**
 * The intrusive-list proof, isolated from every other variable.
 *
 * <p>{@link LadderScalingBenchmark} varies the total size of the book, which changes the
 * working set and therefore the cache behaviour, so it cannot on its own separate "the
 * algorithm is constant time" from "the memory got further away". This benchmark holds the
 * book at exactly one million resting orders and varies only how they are distributed:
 * spread over 65,536 price levels the queues are about fifteen orders deep, and packed onto
 * a single level the queue is a million deep.
 *
 * <p>The order cancelled each time is the one in the middle of its queue. A book that
 * stored each level as a list it had to search, which is what a naive implementation does,
 * would show this column growing by four orders of magnitude. If cancel really is a hash
 * probe plus a two-pointer unlink, the column is flat.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
@Fork(value = 1, jvmArgsAppend = {"-Xms4g", "-Xmx4g", "-XX:+UseParallelGC"})
@Warmup(iterations = 3, time = 2, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 2, timeUnit = TimeUnit.SECONDS)
public class QueueDepthBenchmark {

    private static final int MAX_TICKS = 1 << 20;
    private static final int RESTING = 1_000_000;
    private static final int ACCOUNTS = 4;

    /** Price levels the million resting orders are spread across. Fewer levels, deeper FIFOs. */
    @Param({"1", "16", "1024", "65536"})
    public int levels;

    private OrderBook book;
    private long[] liveIds;
    private int[] livePrices;
    private int cursor;
    private long nextId;

    @Setup(Level.Trial)
    public void setup() {
        book = new OrderBook(MAX_TICKS, RESTING + 1_000_000, ACCOUNTS, EventSink.NOOP);
        liveIds = new long[RESTING];
        livePrices = new int[RESTING];
        int top = (1 << 19);
        nextId = 1;
        for (int i = 0; i < RESTING; i++) {
            int px = top - (i % levels);
            long id = nextId++;
            book.submitLimit(id, i & (ACCOUNTS - 1), Side.BUY, px, 10);
            liveIds[i] = id;
            livePrices[i] = px;
        }
        if (book.openOrders() != RESTING) {
            throw new IllegalStateException("preload failed: " + book.openOrders());
        }
        cursor = liveIds.length / 2;
    }

    @TearDown(Level.Trial)
    public void teardown() {
        System.out.printf("%n  [teardown] levels=%d queueDepth=%,d openOrders=%,d%n",
                levels, RESTING / levels, book.openOrders());
    }

    @Benchmark
    public void cancelFromTheMiddleOfItsQueue(Blackhole bh) {
        int i = cursor;
        int next = i + 7919;
        cursor = next >= liveIds.length ? next - liveIds.length : next;
        bh.consume(book.cancel(liveIds[i]));
        long fresh = nextId++;
        book.submitLimit(fresh, 0, Side.BUY, livePrices[i], 10);
        liveIds[i] = fresh;
    }
}
