// TypeScript port of src/main/java/dev/aperture/book/{OrderBook,TickSet,Accounts}.java
// for the browser demo. Same data layout and the same algorithms:
//   - the price ladder is parallel typed arrays indexed by tick
//   - the queue at each price is an intrusive doubly-linked list over slot arrays
//   - best bid / ask are cursors, repaired through a 3-level hierarchical bitmap
//   - every array is allocated once; submit / cancel / replace allocate nothing
// Differences forced by the platform: JS has no 64-bit integer type, so the
// bitmap uses 32-bit words (Math.clz32) instead of 64-bit longs, quantities
// are doubles (exact up to 2^53), and order id -> slot is a JS Map instead
// of the hand-written open-addressing LongIntOpenMap.

export const BUY = 0, SELL = 1;
export const LIMIT = 0, MARKET = 1;
export const GTC = 0, IOC = 1, FOK = 2;
export const NONE = -1;
const NIL = -1;

export const REJECT = [
  "NONE", "DUPLICATE_ORDER_ID", "UNKNOWN_ORDER_ID", "PRICE_OUT_OF_RANGE", "INVALID_QUANTITY",
  "BOOK_CAPACITY_FULL", "FOK_NOT_FILLABLE", "NO_LIQUIDITY", "UNKNOWN_ACCOUNT",
] as const;

export interface EventSink {
  onAccepted(orderId: number, account: number, side: number, price: number, qty: number, seq: number): void;
  onRejected(orderId: number, account: number, reason: number): void;
  onTrade(makerId: number, takerId: number, makerAcct: number, takerAcct: number, takerSide: number, price: number, qty: number, seq: number): void;
  onCanceled(orderId: number, account: number, side: number, price: number, remaining: number): void;
  onReplaced(oldId: number, newId: number, account: number, side: number, newPrice: number, newQty: number, priorityRetained: boolean): void;
}

export const NOOP: EventSink = {
  onAccepted() {}, onRejected() {}, onTrade() {}, onCanceled() {}, onReplaced() {},
};

// ---------------------------------------------------------------------------
// TickSet: three-level hierarchical bitmap. nextSetBit / prevSetBit touch a
// bounded handful of words instead of scanning the empty ticks in between.
// ---------------------------------------------------------------------------
const ctz = (x: number) => 31 - Math.clz32(x & -x);
const msb = (x: number) => 31 - Math.clz32(x);
const maskFrom = (b: number) => (b >= 32 ? 0 : (0xffffffff << b) >>> 0);
const maskUpTo = (b: number) => (b >= 31 ? 0xffffffff : ((1 << (b + 1)) - 1) >>> 0);

export class TickSet {
  private l0: Uint32Array;
  private l1: Uint32Array;
  private l2: Uint32Array;
  constructor(readonly capacity: number) {
    const w0 = (capacity + 31) >>> 5, w1 = (w0 + 31) >>> 5, w2 = (w1 + 31) >>> 5;
    this.l0 = new Uint32Array(w0);
    this.l1 = new Uint32Array(w1);
    this.l2 = new Uint32Array(w2);
  }
  set(i: number) {
    const w0 = i >>> 5, w1 = w0 >>> 5;
    this.l0[w0] |= 1 << (i & 31);
    this.l1[w1] |= 1 << (w0 & 31);
    this.l2[w1 >>> 5] |= 1 << (w1 & 31);
  }
  clear(i: number) {
    const w0 = i >>> 5;
    if ((this.l0[w0] &= ~(1 << (i & 31))) !== 0) return;
    const w1 = w0 >>> 5;
    if ((this.l1[w1] &= ~(1 << (w0 & 31))) !== 0) return;
    this.l2[w1 >>> 5] &= ~(1 << (w1 & 31));
  }
  get(i: number) { return (this.l0[i >>> 5] & (1 << (i & 31))) !== 0; }
  clearAll() { this.l0.fill(0); this.l1.fill(0); this.l2.fill(0); }

  nextSetBit(from: number): number {
    if (from < 0) from = 0;
    if (from >= this.capacity) return -1;
    const { l0, l1, l2 } = this;
    const w0 = from >>> 5;
    const word = (l0[w0] & maskFrom(from & 31)) >>> 0;
    if (word) return (w0 << 5) + ctz(word);
    const w1 = w0 >>> 5, b1 = (w0 & 31) + 1;
    if (b1 < 32) {
      const s1 = (l1[w1] & maskFrom(b1)) >>> 0;
      if (s1) { const n0 = (w1 << 5) + ctz(s1); return (n0 << 5) + ctz(l0[n0]); }
    }
    const w2 = w1 >>> 5, b2 = (w1 & 31) + 1;
    if (b2 < 32) {
      const s2 = (l2[w2] & maskFrom(b2)) >>> 0;
      if (s2) { const n1 = (w2 << 5) + ctz(s2); const n0 = (n1 << 5) + ctz(l1[n1]); return (n0 << 5) + ctz(l0[n0]); }
    }
    for (let k = w2 + 1; k < l2.length; k++) {
      if (l2[k]) { const n1 = (k << 5) + ctz(l2[k]); const n0 = (n1 << 5) + ctz(l1[n1]); return (n0 << 5) + ctz(l0[n0]); }
    }
    return -1;
  }

  prevSetBit(from: number): number {
    if (from >= this.capacity) from = this.capacity - 1;
    if (from < 0) return -1;
    const { l0, l1, l2 } = this;
    const w0 = from >>> 5;
    const word = (l0[w0] & maskUpTo(from & 31)) >>> 0;
    if (word) return (w0 << 5) + msb(word);
    const w1 = w0 >>> 5, b1 = (w0 & 31) - 1;
    if (b1 >= 0) {
      const s1 = (l1[w1] & maskUpTo(b1)) >>> 0;
      if (s1) { const p0 = (w1 << 5) + msb(s1); return (p0 << 5) + msb(l0[p0]); }
    }
    const w2 = w1 >>> 5, b2 = (w1 & 31) - 1;
    if (b2 >= 0) {
      const s2 = (l2[w2] & maskUpTo(b2)) >>> 0;
      if (s2) { const p1 = (w2 << 5) + msb(s2); const p0 = (p1 << 5) + msb(l1[p1]); return (p0 << 5) + msb(l0[p0]); }
    }
    for (let k = w2 - 1; k >= 0; k--) {
      if (l2[k]) { const p1 = (k << 5) + msb(l2[k]); const p0 = (p1 << 5) + msb(l1[p1]); return (p0 << 5) + msb(l0[p0]); }
    }
    return -1;
  }
}

// ---------------------------------------------------------------------------
// Accounts: per-account cash and shares, settled on every trade. Total cash
// and total shares across all accounts are conserved by construction.
// ---------------------------------------------------------------------------
export class Accounts {
  readonly cash: Float64Array;
  readonly shares: Float64Array;
  constructor(count: number) { this.cash = new Float64Array(count); this.shares = new Float64Array(count); }
  get count() { return this.cash.length; }
  settle(buyer: number, seller: number, price: number, qty: number) {
    const notional = price * qty;
    this.cash[buyer] -= notional; this.cash[seller] += notional;
    this.shares[buyer] += qty; this.shares[seller] -= qty;
  }
  totalCash() { let t = 0; for (const c of this.cash) t += c; return t; }
  totalShares() { let t = 0; for (const s of this.shares) t += s; return t; }
  reset() { this.cash.fill(0); this.shares.fill(0); }
}

// ---------------------------------------------------------------------------
// OrderBook
// ---------------------------------------------------------------------------
export class OrderBook {
  private levelHead: Int32Array;
  private levelTail: Int32Array;
  private levelQty: Float64Array;
  private bidTicks: TickSet;
  private askTicks: TickSet;
  private _bestBid = NONE;
  private _bestAsk = NONE;

  private slotOrderId: Float64Array;
  private slotQty: Float64Array;
  private slotSeq: Float64Array;
  private slotAccount: Int32Array;
  private slotPrice: Int32Array;
  private slotNext: Int32Array;
  private slotPrev: Int32Array;
  private slotSide: Uint8Array;
  private freeHead = 0;
  private _openOrders = 0;

  private idToSlot = new Map<number, number>();
  readonly accounts: Accounts;
  sink: EventSink;
  private nextOrderSeq = 1;
  private nextTradeSeq = 1;

  constructor(readonly maxTicks: number, readonly maxOrders: number, accountCount: number, sink: EventSink = NOOP) {
    this.sink = sink;
    this.levelHead = new Int32Array(maxTicks).fill(NIL);
    this.levelTail = new Int32Array(maxTicks).fill(NIL);
    this.levelQty = new Float64Array(maxTicks);
    this.bidTicks = new TickSet(maxTicks);
    this.askTicks = new TickSet(maxTicks);
    this.slotOrderId = new Float64Array(maxOrders);
    this.slotQty = new Float64Array(maxOrders);
    this.slotSeq = new Float64Array(maxOrders);
    this.slotAccount = new Int32Array(maxOrders);
    this.slotPrice = new Int32Array(maxOrders);
    this.slotNext = new Int32Array(maxOrders);
    this.slotPrev = new Int32Array(maxOrders);
    this.slotSide = new Uint8Array(maxOrders);
    this.accounts = new Accounts(accountCount);
    this.buildFreeList();
  }

  private buildFreeList() {
    for (let i = 0; i < this.maxOrders - 1; i++) this.slotNext[i] = i + 1;
    this.slotNext[this.maxOrders - 1] = NIL;
    this.freeHead = 0;
    this._openOrders = 0;
  }

  // ---- commands ----------------------------------------------------------
  submit(orderId: number, account: number, side: number, type: number, tif: number, price: number, qty: number): number {
    const sink = this.sink;
    if (qty <= 0) { sink.onRejected(orderId, account, 4); return qty; }
    if (account < 0 || account >= this.accounts.count) { sink.onRejected(orderId, account, 8); return qty; }
    let limitPrice: number;
    if (type === MARKET) {
      limitPrice = side === BUY ? this.maxTicks - 1 : 0;
      if (tif === GTC) tif = IOC;
    } else {
      if (price < 0 || price >= this.maxTicks) { sink.onRejected(orderId, account, 3); return qty; }
      limitPrice = price;
    }
    if (this.idToSlot.has(orderId)) { sink.onRejected(orderId, account, 1); return qty; }
    if (tif === FOK && this.fillableQty(side, limitPrice, qty) < qty) { sink.onRejected(orderId, account, 6); return qty; }

    const seq = this.nextOrderSeq++;
    sink.onAccepted(orderId, account, side, limitPrice, qty, seq);
    const remaining = side === BUY ? this.matchBuy(orderId, account, limitPrice, qty) : this.matchSell(orderId, account, limitPrice, qty);
    if (remaining === 0) return 0;
    if (type === MARKET || tif === IOC || tif === FOK) { sink.onCanceled(orderId, account, side, limitPrice, remaining); return remaining; }
    if (this.freeHead === NIL) { sink.onRejected(orderId, account, 5); return remaining; }
    this.rest(orderId, account, side, limitPrice, remaining, seq);
    return remaining;
  }

  submitLimit(orderId: number, account: number, side: number, price: number, qty: number) {
    return this.submit(orderId, account, side, LIMIT, GTC, price, qty);
  }

  cancel(orderId: number): boolean {
    const slot = this.idToSlot.get(orderId);
    if (slot === undefined) { this.sink.onRejected(orderId, 0, 2); return false; }
    this.idToSlot.delete(orderId);
    const price = this.slotPrice[slot], side = this.slotSide[slot], account = this.slotAccount[slot], remaining = this.slotQty[slot];
    this.unlink(slot);
    this.freeSlot(slot);
    this._openOrders--;
    this.sink.onCanceled(orderId, account, side, price, remaining);
    return true;
  }

  replace(orderId: number, newOrderId: number, newPrice: number, newQty: number): boolean {
    const slot = this.idToSlot.get(orderId);
    if (slot === undefined) { this.sink.onRejected(orderId, 0, 2); return false; }
    const account = this.slotAccount[slot], side = this.slotSide[slot];
    if (newQty <= 0) { this.sink.onRejected(newOrderId, account, 4); return false; }
    if (newPrice < 0 || newPrice >= this.maxTicks) { this.sink.onRejected(newOrderId, account, 3); return false; }
    if (newOrderId !== orderId && this.idToSlot.has(newOrderId)) { this.sink.onRejected(newOrderId, account, 1); return false; }
    const price = this.slotPrice[slot], remaining = this.slotQty[slot];
    if (newPrice === price && newQty <= remaining) {
      this.levelQty[price] -= remaining - newQty;
      this.slotQty[slot] = newQty;
      if (newOrderId !== orderId) {
        this.idToSlot.delete(orderId);
        this.idToSlot.set(newOrderId, slot);
        this.slotOrderId[slot] = newOrderId;
      }
      this.sink.onReplaced(orderId, newOrderId, account, side, newPrice, newQty, true);
      return true;
    }
    this.idToSlot.delete(orderId);
    this.unlink(slot);
    this.freeSlot(slot);
    this._openOrders--;
    this.sink.onReplaced(orderId, newOrderId, account, side, newPrice, newQty, false);
    this.submit(newOrderId, account, side, LIMIT, GTC, newPrice, newQty);
    return true;
  }

  // ---- matching ------------------------------------------------------------
  private matchBuy(takerId: number, takerAcct: number, limitPrice: number, remaining: number): number {
    while (remaining > 0) {
      const px = this._bestAsk;
      if (px === NONE || px > limitPrice) break;
      let slot = this.levelHead[px];
      while (slot !== NIL && remaining > 0) {
        const avail = this.slotQty[slot];
        const traded = avail <= remaining ? avail : remaining;
        remaining -= traded;
        this.slotQty[slot] = avail - traded;
        this.levelQty[px] -= traded;
        this.accounts.settle(takerAcct, this.slotAccount[slot], px, traded);
        this.sink.onTrade(this.slotOrderId[slot], takerId, this.slotAccount[slot], takerAcct, BUY, px, traded, this.nextTradeSeq++);
        if (traded === avail) {
          const next = this.slotNext[slot];
          this.idToSlot.delete(this.slotOrderId[slot]);
          this.freeSlot(slot);
          this._openOrders--;
          slot = next;
        }
      }
      this.levelHead[px] = slot;
      if (slot === NIL) {
        this.levelTail[px] = NIL;
        this.askTicks.clear(px);
        this._bestAsk = this.askTicks.nextSetBit(px + 1);
      } else {
        this.slotPrev[slot] = NIL;
      }
    }
    return remaining;
  }

  private matchSell(takerId: number, takerAcct: number, limitPrice: number, remaining: number): number {
    while (remaining > 0) {
      const px = this._bestBid;
      if (px === NONE || px < limitPrice) break;
      let slot = this.levelHead[px];
      while (slot !== NIL && remaining > 0) {
        const avail = this.slotQty[slot];
        const traded = avail <= remaining ? avail : remaining;
        remaining -= traded;
        this.slotQty[slot] = avail - traded;
        this.levelQty[px] -= traded;
        this.accounts.settle(this.slotAccount[slot], takerAcct, px, traded);
        this.sink.onTrade(this.slotOrderId[slot], takerId, this.slotAccount[slot], takerAcct, SELL, px, traded, this.nextTradeSeq++);
        if (traded === avail) {
          const next = this.slotNext[slot];
          this.idToSlot.delete(this.slotOrderId[slot]);
          this.freeSlot(slot);
          this._openOrders--;
          slot = next;
        }
      }
      this.levelHead[px] = slot;
      if (slot === NIL) {
        this.levelTail[px] = NIL;
        this.bidTicks.clear(px);
        this._bestBid = this.bidTicks.prevSetBit(px - 1);
      } else {
        this.slotPrev[slot] = NIL;
      }
    }
    return remaining;
  }

  fillableQty(side: number, limitPrice: number, need: number): number {
    let total = 0;
    if (side === BUY) {
      for (let px = this._bestAsk; px !== NONE && px <= limitPrice && total < need; px = this.askTicks.nextSetBit(px + 1)) total += this.levelQty[px];
    } else {
      for (let px = this._bestBid; px !== NONE && px >= limitPrice && total < need; px = this.bidTicks.prevSetBit(px - 1)) total += this.levelQty[px];
    }
    return total;
  }

  // ---- ladder maintenance ------------------------------------------------------
  private rest(orderId: number, account: number, side: number, price: number, qty: number, seq: number) {
    const slot = this.freeHead;
    this.freeHead = this.slotNext[slot];
    this.slotOrderId[slot] = orderId;
    this.slotAccount[slot] = account;
    this.slotSide[slot] = side;
    this.slotPrice[slot] = price;
    this.slotQty[slot] = qty;
    this.slotSeq[slot] = seq;
    this.slotNext[slot] = NIL;
    const tail = this.levelTail[price];
    if (tail === NIL) {
      this.slotPrev[slot] = NIL;
      this.levelHead[price] = slot;
      this.levelTail[price] = slot;
      if (side === BUY) {
        this.bidTicks.set(price);
        if (this._bestBid === NONE || price > this._bestBid) this._bestBid = price;
      } else {
        this.askTicks.set(price);
        if (this._bestAsk === NONE || price < this._bestAsk) this._bestAsk = price;
      }
    } else {
      this.slotPrev[slot] = tail;
      this.slotNext[tail] = slot;
      this.levelTail[price] = slot;
    }
    this.levelQty[price] += qty;
    this.idToSlot.set(orderId, slot);
    this._openOrders++;
  }

  private unlink(slot: number) {
    const price = this.slotPrice[slot], prev = this.slotPrev[slot], next = this.slotNext[slot];
    if (prev === NIL) this.levelHead[price] = next; else this.slotNext[prev] = next;
    if (next === NIL) this.levelTail[price] = prev; else this.slotPrev[next] = prev;
    this.levelQty[price] -= this.slotQty[slot];
    if (this.levelHead[price] === NIL) {
      if (this.slotSide[slot] === BUY) {
        this.bidTicks.clear(price);
        if (price === this._bestBid) this._bestBid = this.bidTicks.prevSetBit(price - 1);
      } else {
        this.askTicks.clear(price);
        if (price === this._bestAsk) this._bestAsk = this.askTicks.nextSetBit(price + 1);
      }
    }
  }

  private freeSlot(slot: number) {
    this.slotQty[slot] = 0;
    this.slotOrderId[slot] = 0;
    this.slotNext[slot] = this.freeHead;
    this.freeHead = slot;
  }

  // ---- queries -----------------------------------------------------------------
  get bestBid() { return this._bestBid; }
  get bestAsk() { return this._bestAsk; }
  get openOrders() { return this._openOrders; }
  get tradeCount() { return this.nextTradeSeq - 1; }
  contains(orderId: number) { return this.idToSlot.has(orderId); }

  /** Top `n` levels per side, with order counts. Allocates; UI only, never on the hot path. */
  depth(n: number) {
    const level = (px: number) => {
      let count = 0;
      for (let s = this.levelHead[px]; s !== NIL; s = this.slotNext[s]) count++;
      return { price: px, qty: this.levelQty[px], orders: count };
    };
    const bids = [], asks = [];
    for (let px = this._bestBid, i = 0; px !== NONE && i < n; px = this.bidTicks.prevSetBit(px - 1), i++) bids.push(level(px));
    for (let px = this._bestAsk, i = 0; px !== NONE && i < n; px = this.askTicks.nextSetBit(px + 1), i++) asks.push(level(px));
    return { bids, asks };
  }

  /** FIFO at a price, front first. UI only. */
  queueAt(price: number, limit = 8) {
    const out: { id: number; qty: number; account: number }[] = [];
    for (let s = this.levelHead[price]; s !== NIL && out.length < limit; s = this.slotNext[s]) {
      out.push({ id: this.slotOrderId[s], qty: this.slotQty[s], account: this.slotAccount[s] });
    }
    return out;
  }

  reset() {
    this.levelHead.fill(NIL);
    this.levelTail.fill(NIL);
    this.levelQty.fill(0);
    this.bidTicks.clearAll();
    this.askTicks.clearAll();
    this._bestBid = NONE;
    this._bestAsk = NONE;
    this.idToSlot.clear();
    this.accounts.reset();
    this.nextOrderSeq = 1;
    this.nextTradeSeq = 1;
    this.buildFreeList();
  }

  /** Full O(book) audit, ported from checkInvariants(). Throws on the first inconsistency. */
  checkInvariants() {
    const { levelHead, levelTail, levelQty, slotNext, slotPrev, slotPrice, slotSide, slotQty, slotSeq, slotOrderId } = this;
    if (this._bestBid !== NONE && this._bestAsk !== NONE && this._bestBid >= this._bestAsk) throw new Error(`crossed book: bid ${this._bestBid} >= ask ${this._bestAsk}`);
    let counted = 0;
    for (let px = 0; px < this.maxTicks; px++) {
      const head = levelHead[px];
      if (head === NIL) {
        if (levelTail[px] !== NIL) throw new Error(`tail without head at ${px}`);
        if (levelQty[px] !== 0) throw new Error(`qty on empty level ${px}`);
        if (this.bidTicks.get(px) || this.askTicks.get(px)) throw new Error(`bit set on empty level ${px}`);
        continue;
      }
      const side = slotSide[head];
      if (side === BUY) {
        if (!this.bidTicks.get(px)) throw new Error(`missing bid bit at ${px}`);
        if (px > this._bestBid) throw new Error(`bid level ${px} above bestBid ${this._bestBid}`);
      } else {
        if (!this.askTicks.get(px)) throw new Error(`missing ask bit at ${px}`);
        if (px < this._bestAsk) throw new Error(`ask level ${px} below bestAsk ${this._bestAsk}`);
      }
      let sum = 0, prev = NIL, lastSeq = 0;
      for (let s = head; s !== NIL; s = slotNext[s]) {
        if (slotPrev[s] !== prev) throw new Error(`broken prev link at slot ${s}`);
        if (slotPrice[s] !== px) throw new Error(`slot ${s} on wrong level`);
        if (slotSide[s] !== side) throw new Error(`mixed sides at level ${px}`);
        if (slotQty[s] <= 0) throw new Error(`non-positive resting qty at slot ${s}`);
        if (slotSeq[s] <= lastSeq) throw new Error(`FIFO out of arrival order at level ${px}`);
        if (this.idToSlot.get(slotOrderId[s]) !== s) throw new Error(`slot map desync for order ${slotOrderId[s]}`);
        lastSeq = slotSeq[s]; sum += slotQty[s]; prev = s; counted++;
      }
      if (levelTail[px] !== prev) throw new Error(`bad tail at level ${px}`);
      if (levelQty[px] !== sum) throw new Error(`level qty drift at ${px}`);
    }
    if (counted !== this._openOrders) throw new Error(`openOrders ${this._openOrders} but counted ${counted}`);
    if (this.idToSlot.size !== this._openOrders) throw new Error(`slot map size ${this.idToSlot.size} but openOrders ${this._openOrders}`);
  }
}
