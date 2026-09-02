package dev.aperture.bench;

import dev.aperture.book.EventSink;
import dev.aperture.book.OrderBook;
import dev.aperture.book.Side;
import dev.aperture.load.FlowDriver;
import dev.aperture.load.OrderFlow;
import org.openjdk.jmh.annotations.*;

import java.util.concurrent.TimeUnit;

/**
 * Sustained throughput on a realistic order mix, with a deep book underneath.
 *
 * <p>One invocation applies the whole precomputed flow, and {@link OperationsPerInvocation}
 * converts that into a per-operation figure, so the reported number is orders per second the
 * engine can actually absorb rather than a per-call microbenchmark extrapolated.
 *
 * <p>The book is preloaded with resting depth and the flow is stationary, so the engine is
 * doing this work while carrying real inventory. {@code openOrdersAtEnd} is printed in
 * teardown: if it had run away to the slot capacity, the engine would have spent the run
 * rejecting orders on a cheap validation branch, and the number would be worthless. Checking
 * it is the difference between a benchmark and a number.
 */
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@State(Scope.Thread)
@Fork(value = 1, jvmArgsAppend = {"-Xms4g", "-Xmx4g", "-XX:+UseParallelGC"})
@Warmup(iterations = 3, time = 3, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 3, timeUnit = TimeUnit.SECONDS)
@OperationsPerInvocation(MixThroughputBenchmark.FLOW_SIZE)
public class MixThroughputBenchmark {

    public static final int FLOW_SIZE = 1 << 20;
    private static final int MAX_TICKS = 1 << 20;
    private static final int MAX_ORDERS = 4_000_000;
    private static final int ACCOUNTS = 64;

    /** Resting orders preloaded before the run, away from the traded band. */
    @Param({"0", "1000000"})
    public int restingDepth;

    private OrderBook book;
    private FlowDriver driver;

    @Setup(Level.Trial)
    public void setup() {
        book = new OrderBook(MAX_TICKS, MAX_ORDERS, ACCOUNTS, EventSink.NOOP);
        OrderFlow flow = OrderFlow.generate(FLOW_SIZE, new OrderFlow.Config()
                .accountCount(ACCOUNTS)
                // Market orders are excluded from the timed mix on purpose. A market order
                // is unbounded by definition, so over a long run it would eat through the
                // preloaded depth and leave an empty book, changing what is being measured.
                // The bounded block sweeps in the mix exercise the same multi-level match
                // path, and market orders are covered by the correctness tests instead.
                .marketPercent(0));
        driver = new FlowDriver(book, flow);
        preload(book, restingDepth);
    }

    @TearDown(Level.Trial)
    public void teardown() {
        System.out.printf("%n  [teardown] restingDepth=%d openOrders=%,d trades=%,d bestBid=%d bestAsk=%d%n",
                restingDepth, book.openOrders(), book.tradeCount(), book.bestBid(), book.bestAsk());
        if (book.openOrders() > MAX_ORDERS - FLOW_SIZE) {
            System.out.println("  [teardown] WARNING: book approached slot capacity; result is not trustworthy");
        }
    }

    @Benchmark
    public int mix() {
        return driver.applyAll();
    }

    static void preload(OrderBook book, int count) {
        if (count <= 0) return;
        long id = 1_000_000_000_000L;
        int mid = 1 << 19;
        int gap = 1024;
        int perSide = count / 2;
        for (int i = 0; i < perSide; i++) {
            int px = Math.max(1, mid - gap - (i % 100_000));
            book.submitLimit(id++, i % ACCOUNTS, Side.BUY, px, 10);
        }
        for (int i = 0; i < perSide; i++) {
            int px = Math.min(book.maxTicks() - 1, mid + gap + (i % 100_000));
            book.submitLimit(id++, i % ACCOUNTS, Side.SELL, px, 10);
        }
    }
}
