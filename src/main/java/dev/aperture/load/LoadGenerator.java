package dev.aperture.load;

import dev.aperture.book.EventSink;
import dev.aperture.book.OrderBook;
import dev.aperture.book.Side;
import org.HdrHistogram.Histogram;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * End-to-end load harness: pushes a realistic order flow through a single book and reports
 * throughput and a full latency distribution from {@link Histogram}.
 *
 * <p>It runs two separate passes on purpose.
 *
 * <ul>
 *   <li><b>Throughput pass.</b> No per-operation instrumentation at all, so the number is
 *       the engine's, not the engine plus two clock reads.</li>
 *   <li><b>Latency pass.</b> {@code System.nanoTime()} either side of every operation and
 *       the delta recorded into an HdrHistogram. This is the honest way to get p99.9, and
 *       it is also unavoidably inflated by the clock itself, so the harness measures the
 *       cost of a bare back-to-back {@code nanoTime()} pair first and prints it next to the
 *       percentiles. Read the latency numbers as "engine plus roughly that much timer".</li>
 * </ul>
 *
 * <p>Usage: {@code LoadGenerator [ops] [warmupOps] [preloadResting] [outputPropsFile]}
 */
public final class LoadGenerator {

    private static final int MAX_TICKS = 1 << 20;
    private static final int ACCOUNTS = 64;

    public static void main(String[] args) throws IOException {
        int ops = args.length > 0 ? Integer.parseInt(args[0]) : 5_000_000;
        int warmupOps = args.length > 1 ? Integer.parseInt(args[1]) : 5_000_000;
        int preload = args.length > 2 ? Integer.parseInt(args[2]) : 1_000_000;
        Path out = args.length > 3 ? Path.of(args[3]) : null;

        PrintStream o = System.out;
        o.printf("Aperture load generator%n");
        o.printf("  jvm            : %s %s%n", System.getProperty("java.vm.name"), System.getProperty("java.version"));
        o.printf("  os / arch      : %s %s%n", System.getProperty("os.name"), System.getProperty("os.arch"));
        o.printf("  ops (measured) : %,d%n", ops);
        o.printf("  ops (warmup)   : %,d%n", warmupOps);
        o.printf("  preloaded rests: %,d%n", preload);

        int maxOrders = Math.max(4_000_000, preload * 2);
        OrderBook book = new OrderBook(MAX_TICKS, maxOrders, ACCOUNTS, EventSink.NOOP);

        int flowSize = 1 << 20;
        OrderFlow flow = OrderFlow.generate(flowSize, new OrderFlow.Config()
                .accountCount(ACCOUNTS)
                // Market orders are excluded from the timed mix on purpose. A market order
                // is unbounded by definition, so over a long run it would eat through the
                // preloaded depth and leave an empty book, changing what is being measured.
                // The bounded block sweeps in the mix exercise the same multi-level match
                // path, and market orders are covered by the correctness tests instead.
                .marketPercent(0));
        FlowDriver driver = new FlowDriver(book, flow);

        long preloadedIdBase = preloadDeepBook(book, preload);
        o.printf("  book after preload: bestBid=%d bestAsk=%d open=%,d%n",
                book.bestBid(), book.bestAsk(), book.openOrders());

        // --- warmup -------------------------------------------------------------------
        long warmed = 0;
        while (warmed < warmupOps) warmed += driver.applyAll();
        o.printf("  warmup done, open orders now %,d%n", book.openOrders());

        // --- throughput pass ----------------------------------------------------------
        long done = 0;
        long t0 = System.nanoTime();
        while (done < ops) done += driver.applyAll();
        long t1 = System.nanoTime();
        double seconds = (t1 - t0) / 1e9;
        double throughput = done / seconds;
        o.printf("%n== throughput ==%n");
        o.printf("  %,d ops in %.3f s = %,.0f ops/sec%n", done, seconds, throughput);
        o.printf("  open orders after run: %,d (capacity %,d)%n", book.openOrders(), maxOrders);

        // --- clock overhead -----------------------------------------------------------
        long clockNanos = measureClockOverhead();
        o.printf("%n== timer floor ==%n");
        o.printf("  back-to-back System.nanoTime() pair: ~%d ns (subtract this from the p50 below)%n", clockNanos);

        // --- latency pass -------------------------------------------------------------
        Histogram all = new Histogram(1, 10_000_000L, 3);
        Histogram matches = new Histogram(1, 10_000_000L, 3);
        int latencyOps = Math.min(ops, 5_000_000);
        long recorded = 0;
        while (recorded < latencyOps) {
            long before = book.tradeCount();
            long base = driver.epoch() * (flow.maxOrderId + 1);
            for (int i = 0; i < flow.size && recorded < latencyOps; i++, recorded++) {
                long s = System.nanoTime();
                applyTimed(book, flow, i, base);
                long e = System.nanoTime();
                long d = e - s;
                if (d < 1) d = 1;
                all.recordValue(d);
                if (book.tradeCount() != before) {
                    matches.recordValue(d);
                    before = book.tradeCount();
                }
            }
            driver.nextEpoch();
        }

        o.printf("%n== latency, all operations (ns, includes timer) ==%n");
        printPercentiles(o, all);
        o.printf("%n== latency, operations that produced at least one fill (ns, includes timer) ==%n");
        printPercentiles(o, matches);

        o.printf("%n  final: bestBid=%d bestAsk=%d open=%,d trades=%,d%n",
                book.bestBid(), book.bestAsk(), book.openOrders(), book.tradeCount());
        if (preloadedIdBase > 0 && book.openOrders() >= maxOrders) {
            o.printf("  WARNING: book hit slot capacity; throughput above is not meaningful%n");
        }

        if (out != null) {
            StringBuilder sb = new StringBuilder();
            sb.append("ops=").append(done).append('\n');
            sb.append("seconds=").append(String.format("%.6f", seconds)).append('\n');
            sb.append("throughput_ops_per_sec=").append(String.format("%.0f", throughput)).append('\n');
            sb.append("clock_overhead_ns=").append(clockNanos).append('\n');
            sb.append("preloaded_resting=").append(preload).append('\n');
            sb.append("open_orders_end=").append(book.openOrders()).append('\n');
            sb.append("trades=").append(book.tradeCount()).append('\n');
            appendHistogram(sb, "all", all);
            appendHistogram(sb, "fills", matches);
            Files.writeString(out, sb.toString(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            o.printf("%n  wrote %s%n", out.toAbsolutePath());
        }
    }

    private static void applyTimed(OrderBook book, OrderFlow flow, int i, long base) {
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

    /**
     * Fills the book with resting depth far from where the flow trades, so the engine is
     * carrying a realistic million-order inventory while it matches. This is what makes the
     * throughput figure a claim about a large book rather than an empty one.
     */
    private static long preloadDeepBook(OrderBook book, int count) {
        if (count <= 0) return 0;
        long id = 1_000_000_000_000L;
        int mid = 1 << 19;
        int perSide = count / 2;
        // spread the depth over a wide band starting well away from the traded band
        int gap = 1024;
        for (int i = 0; i < perSide; i++) {
            int px = mid - gap - (i % 100_000);
            if (px < 1) px = 1;
            book.submitLimit(id++, i % ACCOUNTS, Side.BUY, px, 10);
        }
        for (int i = 0; i < perSide; i++) {
            int px = mid + gap + (i % 100_000);
            if (px >= book.maxTicks()) px = book.maxTicks() - 1;
            book.submitLimit(id++, i % ACCOUNTS, Side.SELL, px, 10);
        }
        return id;
    }

    private static long measureClockOverhead() {
        long best = Long.MAX_VALUE;
        for (int round = 0; round < 5; round++) {
            long t0 = System.nanoTime();
            final int n = 1_000_000;
            long acc = 0;
            for (int i = 0; i < n; i++) {
                long a = System.nanoTime();
                long b = System.nanoTime();
                acc += b - a;
            }
            long t1 = System.nanoTime();
            if (acc == Long.MIN_VALUE) System.out.print("");
            long per = (t1 - t0) / n;
            if (per < best) best = per;
        }
        return best;
    }

    private static void printPercentiles(PrintStream o, Histogram h) {
        if (h.getTotalCount() == 0) {
            o.println("  (no samples)");
            return;
        }
        o.printf("  count %,d%n", h.getTotalCount());
        o.printf("  p50   %,d ns%n", h.getValueAtPercentile(50.0));
        o.printf("  p90   %,d ns%n", h.getValueAtPercentile(90.0));
        o.printf("  p99   %,d ns%n", h.getValueAtPercentile(99.0));
        o.printf("  p99.9 %,d ns%n", h.getValueAtPercentile(99.9));
        o.printf("  p99.99 %,d ns%n", h.getValueAtPercentile(99.99));
        o.printf("  max   %,d ns%n", h.getMaxValue());
        o.printf("  mean  %.1f ns%n", h.getMean());
    }

    private static void appendHistogram(StringBuilder sb, String prefix, Histogram h) {
        if (h.getTotalCount() == 0) return;
        sb.append(prefix).append("_count=").append(h.getTotalCount()).append('\n');
        sb.append(prefix).append("_p50_ns=").append(h.getValueAtPercentile(50.0)).append('\n');
        sb.append(prefix).append("_p90_ns=").append(h.getValueAtPercentile(90.0)).append('\n');
        sb.append(prefix).append("_p99_ns=").append(h.getValueAtPercentile(99.0)).append('\n');
        sb.append(prefix).append("_p999_ns=").append(h.getValueAtPercentile(99.9)).append('\n');
        sb.append(prefix).append("_p9999_ns=").append(h.getValueAtPercentile(99.99)).append('\n');
        sb.append(prefix).append("_max_ns=").append(h.getMaxValue()).append('\n');
        sb.append(prefix).append("_mean_ns=").append(String.format("%.1f", h.getMean())).append('\n');
    }

    private LoadGenerator() {}
}
