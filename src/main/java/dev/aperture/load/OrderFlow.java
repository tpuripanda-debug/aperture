package dev.aperture.load;

import dev.aperture.book.OrderType;
import dev.aperture.book.Side;
import dev.aperture.book.TimeInForce;

/**
 * A deterministic synthetic order flow, materialised up front into primitive arrays.
 *
 * <p>Two decisions here matter for the honesty of the numbers this project reports.
 *
 * <p><b>The flow is precomputed, not generated inline.</b> If the generator ran inside the
 * timed region, its own PRNG and branching would be inside every measurement, and the
 * reported figure would be "engine plus generator" while claiming to be the engine. Filling
 * arrays in setup and indexing them in the benchmark leaves array loads as the only
 * overhead, which is the smallest honest floor available without lying about it.
 *
 * <p><b>The flow is stationary.</b> Prices are drawn in a band around a mid that random
 * walks, so roughly half of new orders cross and consume resting liquidity while the rest
 * add it, and a fraction of orders are cancelled. Without that balance, a long run either
 * drains the book, and then measures an empty-book fast path, or fills it until the engine
 * runs out of slots and starts rejecting, and then measures a validation branch. Either
 * would produce a large number that means nothing.
 *
 * <p>Order ids in the arrays are relative and start at 1; a driver replaying the array more
 * than once adds an epoch offset so ids stay unique, which is why {@link #targetId} holds a
 * relative id too.
 */
public final class OrderFlow {

    public static final byte OP_SUBMIT  = 0;
    public static final byte OP_CANCEL  = 1;
    public static final byte OP_REPLACE = 2;

    public final int size;
    public final byte[] op;
    public final long[] orderId;
    public final long[] targetId;   // for CANCEL / REPLACE: the relative id being acted on
    public final int[] account;
    public final byte[] side;
    public final byte[] orderType;
    public final byte[] tif;
    public final int[] price;
    public final long[] qty;

    /** The highest relative order id used; a driver's epoch stride must exceed this. */
    public final long maxOrderId;

    private OrderFlow(int size) {
        this.size = size;
        this.op = new byte[size];
        this.orderId = new long[size];
        this.targetId = new long[size];
        this.account = new int[size];
        this.side = new byte[size];
        this.orderType = new byte[size];
        this.tif = new byte[size];
        this.price = new int[size];
        this.qty = new long[size];
        this.maxOrderId = size + 1L;
    }

    /** Tuning knobs for {@link #generate}. */
    public static final class Config {
        /** Centre of the ladder band the flow trades around. */
        public int midTick = 1 << 19;
        /** Half-width of the price band, in ticks. Larger means fewer crossings. */
        public int bandTicks = 8;
        /** How far the mid is allowed to wander from its start. */
        public int midDrift = 64;
        /** Percent of ops that are cancels of an earlier order in the same run. */
        public int cancelPercent = 12;
        /** Percent of ops that are replaces of an earlier order. */
        public int replacePercent = 4;
        /** Percent of submits that are marketable IOC rather than plain limits. */
        public int iocPercent = 6;
        /** Percent of submits that are market orders. */
        public int marketPercent = 2;
        /** Percent of submits that are fill-or-kill. */
        public int fokPercent = 2;
        public int maxQty = 100;
        /**
         * Percent of submits that are block-sized sweeps: a large immediate-or-cancel order
         * with a wide but bounded limit price.
         *
         * <p>These are what make the mix stationary. Without them, resting inventory that
         * drifts to the edge of the traded band is never reached again and the book grows
         * without bound, so a long throughput run silently becomes a measurement of an
         * ever-deeper book. With a true market order instead, the sweep would reach the far
         * end of the ladder and clear the deep preloaded depth as well, leaving an empty
         * book, which is the opposite lie. A bounded limit clears the traded band and stops.
         */
        public int sweepPercent = 1;
        /** How far beyond the band a sweep reaches. */
        public int sweepReachTicks = 40;
        /** Quantity multiplier for a sweep. */
        public int sweepQtyMultiplier = 16;
        /** Number of recent order ids a cancel or replace can target. */
        public int targetRingBits = 12;
        public int accountCount = 64;
        public long seed = 0x5DEECE66DL;

        public Config midTick(int v)        { this.midTick = v; return this; }
        public Config bandTicks(int v)      { this.bandTicks = v; return this; }
        public Config cancelPercent(int v)  { this.cancelPercent = v; return this; }
        public Config replacePercent(int v) { this.replacePercent = v; return this; }
        public Config accountCount(int v)   { this.accountCount = v; return this; }
        public Config seed(long v)          { this.seed = v; return this; }
        public Config sweepQtyMultiplier(int v) { this.sweepQtyMultiplier = v; return this; }
        public Config sweepPercent(int v)   { this.sweepPercent = v; return this; }
        public Config marketPercent(int v)  { this.marketPercent = v; return this; }
        public Config iocPercent(int v)     { this.iocPercent = v; return this; }
        public Config fokPercent(int v)     { this.fokPercent = v; return this; }
        public Config sweepReachTicks(int v) { this.sweepReachTicks = v; return this; }
        public Config targetRingBits(int v) { this.targetRingBits = v; return this; }
    }

    /** Builds {@code size} operations. Deterministic in {@code cfg.seed}. */
    public static OrderFlow generate(int size, Config cfg) {
        OrderFlow f = new OrderFlow(size);
        long s = cfg.seed == 0 ? 1 : cfg.seed;
        int mid = cfg.midTick;
        final int lowMid = cfg.midTick - cfg.midDrift;
        final int highMid = cfg.midTick + cfg.midDrift;
        final int band = cfg.bandTicks;
        final int span = 2 * band + 1;

        long nextId = 1;
        // A ring of ids that were plausibly resting, so cancels and replaces mostly hit
        // something. Some will already have traded, which is realistic: real cancels race
        // real fills, and an engine that is only ever asked to cancel live orders is not
        // being measured on the path it actually runs.
        final int ringSize = 1 << cfg.targetRingBits;
        long[] ring = new long[ringSize];
        int ringPos = 0;
        int ringFill = 0;

        for (int i = 0; i < size; i++) {
            s = xorshift(s);
            int roll = (int) ((s >>> 17) % 100);

            if (roll < cfg.cancelPercent && ringFill > 0) {
                s = xorshift(s);
                f.op[i] = OP_CANCEL;
                f.targetId[i] = ring[(int) ((s >>> 13) % ringFill)];
                f.orderId[i] = 0;
                continue;
            }
            if (roll < cfg.cancelPercent + cfg.replacePercent && ringFill > 0) {
                s = xorshift(s);
                long target = ring[(int) ((s >>> 13) % ringFill)];
                s = xorshift(s);
                f.op[i] = OP_REPLACE;
                f.targetId[i] = target;
                f.orderId[i] = nextId++;
                f.qty[i] = 1 + ((s >>> 21) % cfg.maxQty);
                s = xorshift(s);
                f.price[i] = mid - band + (int) ((s >>> 19) % span);
                ring[ringPos] = f.orderId[i];
                ringPos = (ringPos + 1) & (ringSize - 1);
                if (ringFill < ringSize) ringFill++;
                continue;
            }

            s = xorshift(s);
            byte sd = ((s >>> 23) & 1L) == 0 ? Side.BUY : Side.SELL;
            s = xorshift(s);
            int px = mid - band + (int) ((s >>> 19) % span);
            s = xorshift(s);
            long q = 1 + ((s >>> 21) % cfg.maxQty);
            s = xorshift(s);
            int typeRoll = (int) ((s >>> 25) % 100);

            byte ot = OrderType.LIMIT;
            byte tf = TimeInForce.GTC;
            if (typeRoll < cfg.sweepPercent) {
                tf = TimeInForce.IOC;
                q *= cfg.sweepQtyMultiplier;
                px = sd == Side.BUY ? mid + cfg.sweepReachTicks : mid - cfg.sweepReachTicks;
            } else if (typeRoll < cfg.sweepPercent + cfg.marketPercent) {
                ot = OrderType.MARKET;
                tf = TimeInForce.IOC;
            } else if (typeRoll < cfg.sweepPercent + cfg.marketPercent + cfg.iocPercent) {
                tf = TimeInForce.IOC;
            } else if (typeRoll < cfg.sweepPercent + cfg.marketPercent + cfg.iocPercent + cfg.fokPercent) {
                tf = TimeInForce.FOK;
            }

            f.op[i] = OP_SUBMIT;
            f.orderId[i] = nextId++;
            f.side[i] = sd;
            f.orderType[i] = ot;
            f.tif[i] = tf;
            f.price[i] = px;
            f.qty[i] = q;
            s = xorshift(s);
            f.account[i] = (int) ((s >>> 27) % cfg.accountCount);

            if (tf == TimeInForce.GTC && ot == OrderType.LIMIT) {
                ring[ringPos] = f.orderId[i];
                ringPos = (ringPos + 1) & (ringSize - 1);
                if (ringFill < ringSize) ringFill++;
            }

            // Random walk the mid, bounded, so the traded band stays inside the ladder.
            s = xorshift(s);
            if (((s >>> 31) & 63L) == 0) {
                mid += ((s >>> 37) & 1L) == 0 ? 1 : -1;
                if (mid < lowMid) mid = lowMid;
                if (mid > highMid) mid = highMid;
            }
        }
        return f;
    }

    private static long xorshift(long x) {
        x ^= x << 13;
        x ^= x >>> 7;
        x ^= x << 17;
        return x;
    }
}
