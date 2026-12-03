// Differential property test for the TypeScript port, in the spirit of
// src/test/java/dev/aperture/property/BookProperties.java: drive the real
// book and a deliberately naive reference book with the same random
// commands, and require identical trades and identical depth after every
// step, plus the book's own invariant audit and cash/share conservation.
// Run: node --test (after esbuild bundles it) via `npm test`.

import { test } from "node:test";
import assert from "node:assert/strict";
import { OrderBook, TickSet, BUY, SELL, LIMIT, MARKET, GTC, IOC, FOK, type EventSink } from "../src/engine";

// ---- naive reference: sorted arrays of orders, O(n) everything -----------
interface RefOrder { id: number; acct: number; side: number; price: number; qty: number; seq: number }
class RefBook {
  orders: RefOrder[] = [];
  seq = 1;
  trades: string[] = [];
  constructor(readonly maxTicks: number) {}
  private fillable(side: number, limit: number) {
    return this.orders.filter((o) => o.side !== side && (side === BUY ? o.price <= limit : o.price >= limit)).reduce((a, o) => a + o.qty, 0);
  }
  submit(id: number, acct: number, side: number, type: number, tif: number, price: number, qty: number) {
    if (qty <= 0 || this.orders.some((o) => o.id === id)) return;
    let limit = price;
    if (type === MARKET) { limit = side === BUY ? this.maxTicks - 1 : 0; if (tif === GTC) tif = IOC; }
    else if (price < 0 || price >= this.maxTicks) return;
    if (tif === FOK && this.fillable(side, limit) < qty) return;
    const seq = this.seq++;
    let remaining = qty;
    for (;;) {
      if (remaining === 0) break;
      const opp = this.orders.filter((o) => o.side !== side && (side === BUY ? o.price <= limit : o.price >= limit));
      if (!opp.length) break;
      opp.sort((a, b) => (side === BUY ? a.price - b.price : b.price - a.price) || a.seq - b.seq);
      const m = opp[0];
      const t = Math.min(m.qty, remaining);
      m.qty -= t; remaining -= t;
      this.trades.push(`${m.id}>${id}@${m.price}x${t}`);
      if (m.qty === 0) this.orders = this.orders.filter((o) => o !== m);
    }
    if (remaining > 0 && type === LIMIT && tif === GTC) this.orders.push({ id, acct, side, price: limit, qty: remaining, seq });
  }
  cancel(id: number) { this.orders = this.orders.filter((o) => o.id !== id); }
  replace(id: number, newId: number, newPrice: number, newQty: number) {
    const o = this.orders.find((x) => x.id === id);
    if (!o || newQty <= 0 || newPrice < 0 || newPrice >= this.maxTicks) return;
    if (newId !== id && this.orders.some((x) => x.id === newId)) return;
    if (newPrice === o.price && newQty <= o.qty) { o.qty = newQty; o.id = newId; return; }
    this.cancel(id);
    this.submit(newId, o.acct, o.side, LIMIT, GTC, newPrice, newQty);
  }
  depth(side: number) {
    const m = new Map<number, number>();
    for (const o of this.orders) if (o.side === side) m.set(o.price, (m.get(o.price) ?? 0) + o.qty);
    return [...m.entries()].sort((a, b) => (side === BUY ? b[0] - a[0] : a[0] - b[0])).map(([p, q]) => `${p}:${q}`).join(",");
  }
}

function rng(seed: number) {
  let a = seed >>> 0;
  return () => { a = (a + 0x6d2b79f5) | 0; let t = Math.imul(a ^ (a >>> 15), 1 | a); t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t; return ((t ^ (t >>> 14)) >>> 0) / 4294967296; };
}

test("TickSet next/prevSetBit agree with a linear scan", () => {
  const r = rng(1);
  for (const cap of [1, 31, 32, 33, 1023, 1024, 1025, 40_000]) {
    const ts = new TickSet(cap);
    const ref = new Uint8Array(cap);
    for (let step = 0; step < 3000; step++) {
      const i = Math.floor(r() * cap);
      if (r() < 0.55) { ts.set(i); ref[i] = 1; } else { ts.clear(i); ref[i] = 0; }
      const q = Math.floor(r() * cap);
      let n = -1; for (let k = q; k < cap; k++) if (ref[k]) { n = k; break; }
      let p = -1; for (let k = q; k >= 0; k--) if (ref[k]) { p = k; break; }
      assert.equal(ts.nextSetBit(q), n, `next cap=${cap} q=${q}`);
      assert.equal(ts.prevSetBit(q), p, `prev cap=${cap} q=${q}`);
    }
  }
});

test("price-time priority: earlier order at the same price fills first", () => {
  const trades: string[] = [];
  const sink: EventSink = { onAccepted() {}, onRejected() {}, onCanceled() {}, onReplaced() {}, onTrade: (m, t, _ma, _ta, _s, p, q) => trades.push(`${m}>${t}@${p}x${q}`) };
  const b = new OrderBook(1000, 100, 4, sink);
  b.submitLimit(1, 0, SELL, 101, 10);
  b.submitLimit(2, 1, SELL, 100, 5);
  b.submitLimit(3, 2, SELL, 100, 5);
  b.submit(4, 3, BUY, LIMIT, GTC, 101, 12);
  assert.deepEqual(trades, ["2>4@100x5", "3>4@100x5", "1>4@101x2"]);
  assert.equal(b.bestAsk, 101);
  b.checkInvariants();
});

test("differential: 200k random ops match the naive reference book exactly", () => {
  const MAX_TICKS = 400, ACCTS = 8;
  const r = rng(42);
  const realTrades: string[] = [];
  const sink: EventSink = { onAccepted() {}, onRejected() {}, onCanceled() {}, onReplaced() {}, onTrade: (m, t, _ma, _ta, _s, p, q) => realTrades.push(`${m}>${t}@${p}x${q}`) };
  const book = new OrderBook(MAX_TICKS, 20_000, ACCTS, sink);
  const ref = new RefBook(MAX_TICKS);
  const cash0 = book.accounts.totalCash(), shares0 = book.accounts.totalShares();
  let nextId = 1;
  let maxResting = 0, depthChecks = 0;
  const live: number[] = [];

  for (let step = 0; step < 200_000; step++) {
    const x = r();
    if (x < 0.65 || live.length === 0) {
      const side = r() < 0.5 ? BUY : SELL;
      const type = r() < 0.08 ? MARKET : LIMIT;
      const tif = r() < 0.75 ? GTC : r() < 0.6 ? IOC : FOK;
      // mostly passive orders that build depth, some aggressive ones that cross
      const aggressive = r() < 0.18;
      const off = aggressive ? -Math.floor(r() * 6) : 1 + Math.floor(r() * 20);
      const price = side === BUY ? 200 - off : 200 + off;
      const qty = 1 + Math.floor(r() * 50);
      const acct = Math.floor(r() * ACCTS);
      const id = nextId++;
      book.submit(id, acct, side, type, tif, price, qty);
      ref.submit(id, acct, side, type, tif, price, qty);
      if (book.contains(id)) live.push(id);
    } else if (x < 0.85) {
      const id = live.splice(Math.floor(r() * live.length), 1)[0];
      book.cancel(id); ref.cancel(id);
    } else {
      const i = Math.floor(r() * live.length);
      const id = live[i], newId = r() < 0.5 ? id : nextId++;
      const keep = r() < 0.5;
      const refSide = ref.orders.find((o) => o.id === id)?.side ?? BUY;
      const newPrice = refSide === BUY ? 200 - 1 - Math.floor(r() * 20) : 200 + 1 + Math.floor(r() * 20);
      const newQty = 1 + Math.floor(r() * 50);
      const refOrder = ref.orders.find((o) => o.id === id);
      const price = keep && refOrder ? refOrder.price : newPrice;
      const qty = keep && refOrder ? Math.max(1, Math.floor(refOrder.qty / 2)) : newQty;
      book.replace(id, newId, price, qty); ref.replace(id, newId, price, qty);
      live.splice(i, 1);
      if (book.contains(newId)) live.push(newId);
    }
    for (let j = live.length - 1; j >= 0; j--) if (!book.contains(live[j])) live.splice(j, 1);

    maxResting = Math.max(maxResting, book.openOrders);
    if (step % 997 === 0) {
      depthChecks++;
      book.checkInvariants();
      const d = book.depth(1000);
      assert.equal(d.bids.map((l) => `${l.price}:${l.qty}`).join(","), ref.depth(BUY), `bids diverged at step ${step}`);
      assert.equal(d.asks.map((l) => `${l.price}:${l.qty}`).join(","), ref.depth(SELL), `asks diverged at step ${step}`);
    }
  }
  assert.deepEqual(realTrades, ref.trades);
  assert.equal(book.accounts.totalCash(), cash0, "cash conserved");
  assert.equal(book.accounts.totalShares(), shares0, "shares conserved");
  book.checkInvariants();
  assert.ok(realTrades.length > 10_000, `exercised matching (${realTrades.length} trades)`);
  assert.ok(maxResting > 500, `book stayed deep (max resting ${maxResting})`);
  console.log(`differential: ${realTrades.length} trades, max resting ${maxResting}, final resting ${book.openOrders}, ${depthChecks} full depth comparisons`);
});
