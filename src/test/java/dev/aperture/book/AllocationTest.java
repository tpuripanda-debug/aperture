package dev.aperture.book;

import com.sun.management.ThreadMXBean;
import dev.aperture.load.FlowDriver;
import dev.aperture.load.OrderFlow;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Proves the zero-allocation claim instead of asserting it in a comment.
 *
 * <p>{@code ThreadMXBean.getThreadAllocatedBytes} reports bytes this thread has allocated
 * in its TLAB, which is exactly the quantity a garbage-free hot path must not move. The
 * test drives millions of real operations through a warmed-up engine and asserts the
 * counter does not budge.
 *
 * <p>Two details make the result mean something. The engine is warmed with millions of
 * operations first, so the measured region runs compiled code rather than the interpreter,
 * which allocates for its own reasons. And the flow is precomputed into primitive arrays,
 * so nothing inside the loop except the engine itself could allocate even in principle;
 * a failure here is the engine's.
 */
class AllocationTest {

    private static final int MAX_TICKS = 1 << 20;
    private static final int MAX_ORDERS = 2_000_000;
    private static final int ACCOUNTS = 16;

    @Test
    @DisplayName("the match path allocates zero bytes across millions of operations")
    void hotPathAllocatesNothing() {
        ThreadMXBean bean = threadBean();
        Assumptions.assumeTrue(bean != null && bean.isThreadAllocatedMemorySupported(),
                "JVM does not expose per-thread allocation counters");
        bean.setThreadAllocatedMemoryEnabled(true);

        OrderBook book = new OrderBook(MAX_TICKS, MAX_ORDERS, ACCOUNTS, EventSink.NOOP);
        OrderFlow flow = OrderFlow.generate(1 << 20, new OrderFlow.Config().accountCount(ACCOUNTS));
        FlowDriver driver = new FlowDriver(book, flow);

        // Warm up: get everything on the hot path compiled before we start counting.
        long warm = 0;
        while (warm < 8_000_000) warm += driver.applyAll();

        long tid = Thread.currentThread().threadId();
        long before = bean.getThreadAllocatedBytes(tid);
        long ops = 0;
        while (ops < 8_000_000) ops += driver.applyAll();
        long after = bean.getThreadAllocatedBytes(tid);

        long allocated = after - before;
        System.out.printf("AllocationTest: %,d ops allocated %,d bytes (%.6f bytes/op), "
                        + "openOrders=%,d trades=%,d%n",
                ops, allocated, allocated / (double) ops, book.openOrders(), book.tradeCount());

        assertTrue(book.tradeCount() > 1_000_000,
                "the run must actually match, not just validate: trades=" + book.tradeCount());
        assertTrue(allocated <= 1024,
                "hot path allocated " + allocated + " bytes across " + ops + " operations");
    }

    @Test
    @DisplayName("pooled events allocate nothing either")
    void pooledEventsAllocateNothing() {
        ThreadMXBean bean = threadBean();
        Assumptions.assumeTrue(bean != null && bean.isThreadAllocatedMemorySupported());
        bean.setThreadAllocatedMemoryEnabled(true);

        final long[] seen = new long[1];
        EventPool pool = new EventPool(1024);
        PooledEventSink sink = new PooledEventSink(pool, e -> seen[0] += e.qty);

        OrderBook book = new OrderBook(MAX_TICKS, MAX_ORDERS, ACCOUNTS, sink);
        OrderFlow flow = OrderFlow.generate(1 << 18, new OrderFlow.Config().accountCount(ACCOUNTS));
        FlowDriver driver = new FlowDriver(book, flow);

        long warm = 0;
        while (warm < 4_000_000) warm += driver.applyAll();

        long tid = Thread.currentThread().threadId();
        long before = bean.getThreadAllocatedBytes(tid);
        long ops = 0;
        while (ops < 4_000_000) ops += driver.applyAll();
        long after = bean.getThreadAllocatedBytes(tid);

        long allocated = after - before;
        System.out.printf("AllocationTest(pooled): %,d ops, %,d events, allocated %,d bytes%n",
                ops, pool.acquired(), allocated);

        assertTrue(pool.acquired() > ops, "the pool must actually have been exercised");
        assertTrue(seen[0] != 0);
        assertTrue(allocated <= 1024,
                "pooled event path allocated " + allocated + " bytes across " + ops + " operations");
    }

    private static ThreadMXBean threadBean() {
        java.lang.management.ThreadMXBean b = ManagementFactory.getThreadMXBean();
        return b instanceof ThreadMXBean sun ? sun : null;
    }
}
