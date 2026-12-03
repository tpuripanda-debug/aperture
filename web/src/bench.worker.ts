// Benchmark worker: preloads a book with N resting orders, then replays a
// precomputed mixed flow (limit, IOC, FOK, market sweep, cancel, replace)
// and reports throughput. Browser timers are coarse (microseconds at best),
// far coarser than one ~100ns operation, so per-op latency is reported as
// the distribution of per-op cost over batches of 1,000 ops, not per op.
import { OrderBook, BUY, SELL, LIMIT, MARKET, GTC, IOC, FOK } from "./engine";

type Req = { resting: number; ops: number; seed: number };

function rng(seed: number) {
  let a = seed >>> 0;
  return () => { a = (a + 0x6d2b79f5) | 0; let t = Math.imul(a ^ (a >>> 15), 1 | a); t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t; return ((t ^ (t >>> 14)) >>> 0) / 4294967296; };
}

const MAX_TICKS = 1 << 17, MID = 1 << 16, ACCTS = 64;

self.onmessage = (evt: MessageEvent<Req>) => {
  const { resting, ops, seed } = evt.data;
  const post = (m: object) => (self as unknown as Worker).postMessage(m);
  const r = rng(seed);
  const book = new OrderBook(MAX_TICKS, resting + ops + 1024, ACCTS);

  post({ type: "progress", text: `Preloading ${resting.toLocaleString()} resting orders...` });
  let id = 1;
  const t0 = performance.now();
  for (let i = 0; i < resting; i++) {
    const side = i & 1 ? SELL : BUY;
    const off = 1 + Math.floor(r() * 2000);
    book.submitLimit(id++, i % ACCTS, side, side === BUY ? MID - off : MID + off, 1 + Math.floor(r() * 100));
  }
  const preloadMs = performance.now() - t0;
  const cash0 = book.accounts.totalCash(), shares0 = book.accounts.totalShares();

  // Precompute the flow so generating random numbers is not part of the timed loop.
  post({ type: "progress", text: `Precomputing a ${ops.toLocaleString()}-op mixed flow...` });
  const kind = new Uint8Array(ops), price = new Int32Array(ops), qty = new Int32Array(ops), side = new Uint8Array(ops), ref = new Float64Array(ops);
  let counts = [0, 0, 0, 0, 0, 0];
  for (let i = 0; i < ops; i++) {
    const x = r();
    const k = x < 0.5 ? 0 : x < 0.6 ? 1 : x < 0.65 ? 2 : x < 0.67 ? 3 : x < 0.87 ? 4 : 5; // limit, ioc, fok, sweep, cancel, replace
    kind[i] = k; counts[k]++;
    side[i] = r() < 0.5 ? BUY : SELL;
    const aggressive = k === 1 || k === 2 || r() < 0.1;
    const off = aggressive ? -Math.floor(r() * 3) : 1 + Math.floor(r() * 2000);
    price[i] = side[i] === BUY ? MID - off : MID + off;
    qty[i] = 1 + Math.floor(r() * (k === 3 ? 2000 : 100));
    ref[i] = 1 + Math.floor(r() * (resting + i)); // an id that may or may not still rest
  }

  // Measure the timer's real resolution so the page never reports finer
  // latency than the clock can see. Browsers coarsen performance.now()
  // unless the page is cross-origin isolated.
  let res = Infinity;
  for (let i = 0, last = performance.now(); i < 200_000 && res > 0.0005; i++) {
    const now = performance.now();
    if (now > last) { res = Math.min(res, now - last); last = now; }
  }
  const timerResUs = res * 1000;

  post({ type: "progress", text: `Running ${ops.toLocaleString()} operations...` });
  const BATCH = 1000;
  const batchNs: number[] = [];
  const start = performance.now();
  let bt = start;
  for (let i = 0; i < ops; i++) {
    switch (kind[i]) {
      case 0: book.submit(id++, i % ACCTS, side[i], LIMIT, GTC, price[i], qty[i]); break;
      case 1: book.submit(id++, i % ACCTS, side[i], LIMIT, IOC, price[i], qty[i]); break;
      case 2: book.submit(id++, i % ACCTS, side[i], LIMIT, FOK, price[i], qty[i]); break;
      case 3: book.submit(id++, i % ACCTS, side[i], MARKET, IOC, 0, qty[i]); break;
      case 4: book.cancel(ref[i]); break;
      case 5: book.replace(ref[i], ref[i], price[i], qty[i]); break;
    }
    if ((i + 1) % BATCH === 0) { const now = performance.now(); batchNs.push(((now - bt) * 1e6) / BATCH); bt = now; }
  }
  const elapsedMs = performance.now() - start;

  // Cancel cost at this depth: cancel 10,000 known-resting orders.
  const cancelIds: number[] = [];
  for (let probe = 1; probe < id && cancelIds.length < 10_000; probe += 7) if (book.contains(probe)) cancelIds.push(probe);
  const c0 = performance.now();
  for (const cid of cancelIds) book.cancel(cid);
  const cancelNs = cancelIds.length ? ((performance.now() - c0) * 1e6) / cancelIds.length : 0;

  batchNs.sort((a, b) => a - b);
  const q = (p: number) => batchNs[Math.min(batchNs.length - 1, Math.floor(p * batchNs.length))];
  let invariantError: string | null = null;
  try { book.checkInvariants(); } catch (e) { invariantError = (e as Error).message; }

  post({
    type: "done",
    timerResUs, isolated: (self as unknown as { crossOriginIsolated?: boolean }).crossOriginIsolated === true,
    resting, ops, preloadMs, elapsedMs,
    opsPerSec: ops / (elapsedMs / 1000),
    batchP50: q(0.5), batchP99: q(0.99), batchMax: batchNs[batchNs.length - 1],
    cancelNs, cancelSamples: cancelIds.length,
    restingAfter: book.openOrders, trades: book.tradeCount,
    counts,
    conserved: book.accounts.totalCash() === cash0 && book.accounts.totalShares() === shares0,
    invariantError,
  });
};
