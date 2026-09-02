package dev.aperture.bench;

import dev.aperture.book.EventSink;
import dev.aperture.book.OrderBook;
import dev.aperture.load.OrderFlow;
import org.openjdk.jmh.annotations.*;

import java.util.concurrent.TimeUnit;

/**
 * Per-operation latency distribution on the same realistic mix, sampled by JMH.
 *
 * <p>{@link Mode#SampleTime} times individual invocations, which is the only JMH mode that
 * can report a p99 at all. It also adds two clock reads per sample to an operation that
 * costs a few hundred nanoseconds, so the absolute numbers here carry the timer with them.
 * They are reported as measured, unadjusted; the load generator prints the bare
 * {@code nanoTime} pair cost separately so the floor is visible.
 */
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
@Fork(value = 1, jvmArgsAppend = {"-Xms4g", "-Xmx4g", "-XX:+UseParallelGC"})
@Warmup(iterations = 3, time = 3, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 3, timeUnit = TimeUnit.SECONDS)
public class MixLatencyBenchmark {

    private static final int FLOW_SIZE = 1 << 20;
    private static final int MAX_TICKS = 1 << 20;
    private static final int MAX_ORDERS = 4_000_000;
    private static final int ACCOUNTS = 64;

    @Param({"0", "1000000"})
    public int restingDepth;

    private OrderBook book;
    private OrderFlow flow;
    private long stride;
    private long epoch;
    private int index;

    @Setup(Level.Trial)
    public void setup() {
        book = new OrderBook(MAX_TICKS, MAX_ORDERS, ACCOUNTS, EventSink.NOOP);
        flow = OrderFlow.generate(FLOW_SIZE, new OrderFlow.Config()
                .accountCount(ACCOUNTS)
                // Market orders are excluded from the timed mix on purpose. A market order
                // is unbounded by definition, so over a long run it would eat through the
                // preloaded depth and leave an empty book, changing what is being measured.
                // The bounded block sweeps in the mix exercise the same multi-level match
                // path, and market orders are covered by the correctness tests instead.
                .marketPercent(0));
        stride = flow.maxOrderId + 1;
        MixThroughputBenchmark.preload(book, restingDepth);
    }

    @TearDown(Level.Trial)
    public void teardown() {
        System.out.printf("%n  [teardown] restingDepth=%d openOrders=%,d trades=%,d%n",
                restingDepth, book.openOrders(), book.tradeCount());
    }

    @Benchmark
    public void oneOperation() {
        int i = index;
        if (i == flow.size) {
            i = 0;
            epoch++;
        }
        index = i + 1;
        long base = epoch * stride;
        switch (flow.op[i]) {
            case OrderFlow.OP_SUBMIT:
                book.submit(base + flow.orderId[i], flow.account[i], flow.side[i],
                        flow.orderType[i], flow.tif[i], flow.price[i], flow.qty[i]);
                break;
            case OrderFlow.OP_CANCEL:
                book.cancel(base + flow.targetId[i]);
                break;
            default:
                book.replace(base + flow.targetId[i], base + flow.orderId[i], flow.price[i], flow.qty[i]);
                break;
        }
    }
}
