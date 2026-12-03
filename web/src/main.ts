import { OrderBook, BUY, SELL, LIMIT, MARKET, GTC, IOC, FOK, REJECT, NONE, type EventSink } from "./engine";

// Interactive book: ticks are cents, so tick 10000 is $100.00.
const MAX_TICKS = 20_000, MID = 10_000, ACCTS = 6;
const $ = <T extends HTMLElement = HTMLElement>(id: string) => document.getElementById(id) as T;
const px = (t: number) => (t / 100).toFixed(2);
const SIDE = ["BUY", "SELL"];

type LogRow = { kind: string; text: string };
const log: LogRow[] = [];
let opCount = 0;

const sink: EventSink = {
  onAccepted: (id, a, s, p, q, seq) => push("acc", `#${id} accepted  ${SIDE[s]} ${q} @ ${p === MAX_TICKS - 1 || p === 0 ? "MKT" : px(p)}  acct ${a}  seq ${seq}`),
  onRejected: (id, _a, r) => push("rej", `#${id} rejected  ${REJECT[r]}`),
  onTrade: (m, t, ma, ta, s, p, q, seq) => push("trd", `trade ${seq}: ${q} @ ${px(p)}  maker #${m} (acct ${ma})  taker #${t} (acct ${ta}, ${SIDE[s]})`),
  onCanceled: (id, _a, s, p, q) => push("cxl", `#${id} canceled  ${SIDE[s]} ${q} left @ ${px(p)}`),
  onReplaced: (o, n, _a, _s, p, q, keep) => push("rep", `#${o} replaced by #${n}  ${q} @ ${px(p)}  ${keep ? "priority kept" : "priority lost, re-queued"}`),
};
function push(kind: string, text: string) { log.unshift({ kind, text }); if (log.length > 60) log.pop(); }

const book = new OrderBook(MAX_TICKS, 50_000, ACCTS, sink);
let nextId = 1;
let selectedPrice: number | null = null;

function seedBook() {
  const saved = book.sink;
  book.sink = { onAccepted() {}, onRejected() {}, onTrade() {}, onCanceled() {}, onReplaced() {} };
  let a = 7;
  const r = () => { a = (a * 1103515245 + 12345) & 0x7fffffff; return a / 0x7fffffff; };
  for (let i = 0; i < 80; i++) {
    const side = i % 2 ? SELL : BUY;
    const off = 1 + Math.floor(r() * 12) * 5;
    book.submitLimit(nextId++, i % ACCTS, side, side === BUY ? MID - off : MID + off, 10 * (1 + Math.floor(r() * 20)));
  }
  book.sink = saved;
}

function render() {
  const d = book.depth(10);
  $("bb").textContent = book.bestBid === NONE ? "-" : px(book.bestBid);
  $("ba").textContent = book.bestAsk === NONE ? "-" : px(book.bestAsk);
  $("spr").textContent = book.bestBid === NONE || book.bestAsk === NONE ? "-" : px(book.bestAsk - book.bestBid);
  $("open").textContent = book.openOrders.toLocaleString();
  $("trades").textContent = book.tradeCount.toLocaleString();

  const maxQ = Math.max(1, ...d.bids.map((l) => l.qty), ...d.asks.map((l) => l.qty));
  const row = (l: { price: number; qty: number; orders: number }, side: "bid" | "ask") =>
    `<tr class="lvl ${side}${selectedPrice === l.price ? " sel" : ""}" data-price="${l.price}">
      <td class="p">${px(l.price)}</td><td>${l.qty.toLocaleString()}</td><td class="muted">${l.orders}</td>
      <td class="barcell"><i style="width:${(l.qty / maxQ) * 100}%"></i></td></tr>`;
  $("asks").innerHTML = d.asks.slice().reverse().map((l) => row(l, "ask")).join("") || `<tr><td colspan="4" class="muted">no asks</td></tr>`;
  $("bids").innerHTML = d.bids.map((l) => row(l, "bid")).join("") || `<tr><td colspan="4" class="muted">no bids</td></tr>`;
  document.querySelectorAll<HTMLTableRowElement>("tr.lvl").forEach((tr) => tr.addEventListener("click", () => { selectedPrice = +tr.dataset.price!; render(); }));

  if (selectedPrice !== null) {
    const qd = book.queueAt(selectedPrice, 12);
    $("queue").innerHTML = qd.length
      ? `<div class="muted small">FIFO at ${px(selectedPrice)}, front first. Click an order to cancel it in O(1).</div>` +
        qd.map((o, i) => `<button class="qo" data-id="${o.id}"><span>${i + 1}.</span> #${o.id}  ${o.qty} sh  acct ${o.account}</button>`).join("")
      : `<div class="muted small">Level ${px(selectedPrice)} is empty.</div>`;
    document.querySelectorAll<HTMLButtonElement>("button.qo").forEach((b) => b.addEventListener("click", () => act(() => book.cancel(+b.dataset.id!))));
  } else {
    $("queue").innerHTML = `<div class="muted small">Click a price level to inspect its queue.</div>`;
  }

  $("log").innerHTML = log.map((l) => `<div class="ev ${l.kind}">${l.text}</div>`).join("");

  const cash = book.accounts.totalCash(), shares = book.accounts.totalShares();
  let inv = "ok";
  try { book.checkInvariants(); } catch (e) { inv = (e as Error).message; }
  $("inv").innerHTML = `<span class="${inv === "ok" ? "good" : "bad"}">${inv === "ok" ? "all invariants hold" : inv}</span>
    <span class="muted"> after ${opCount} operations. Net cash across accounts: ${(cash / 100).toFixed(2)}, net shares: ${shares} (both must stay 0).</span>`;
}

function act(fn: () => void) { fn(); opCount++; render(); }

function submitFromForm() {
  const side = +($<HTMLSelectElement>("f-side").value);
  const type = +($<HTMLSelectElement>("f-type").value);
  const tif = +($<HTMLSelectElement>("f-tif").value);
  const price = Math.round(parseFloat($<HTMLInputElement>("f-price").value) * 100);
  const qty = parseInt($<HTMLInputElement>("f-qty").value, 10);
  const acct = +($<HTMLSelectElement>("f-acct").value);
  act(() => book.submit(nextId++, acct, side, type, tif, price, qty));
}

$("f-submit").addEventListener("click", submitFromForm);
$("f-type").addEventListener("change", () => { $<HTMLInputElement>("f-price").disabled = $<HTMLSelectElement>("f-type").value === String(MARKET); });
$("f-reset").addEventListener("click", () => { book.reset(); log.length = 0; opCount = 0; selectedPrice = null; seedBook(); render(); });

// Preset scenarios that show one property each.
$("s-sweep").addEventListener("click", () => act(() => book.submit(nextId++, 0, BUY, MARKET, IOC, 0, 600)));
$("s-fok").addEventListener("click", () => act(() => book.submit(nextId++, 1, SELL, LIMIT, FOK, MID - 30, 1_000_000)));
$("s-ioc").addEventListener("click", () => act(() => book.submit(nextId++, 2, BUY, LIMIT, IOC, book.bestAsk === NONE ? MID : book.bestAsk, 100_000)));
$("s-prio").addEventListener("click", () => {
  const p = book.bestBid === NONE ? MID - 1 : book.bestBid;
  const a = nextId++, b = nextId++;
  act(() => { book.submitLimit(a, 3, BUY, p, 50); book.submitLimit(b, 4, BUY, p, 50); });
  selectedPrice = p; render();
});

// Benchmark, in a worker.
$("b-run").addEventListener("click", () => {
  const resting = +($<HTMLSelectElement>("b-rest").value);
  const ops = 1_000_000;
  $<HTMLButtonElement>("b-run").disabled = true;
  $("b-out").innerHTML = `<div class="muted">Starting...</div>`;
  const w = new Worker(new URL("./bench.worker.js", import.meta.url), { type: "module" });
  w.onmessage = (e) => {
    const m = e.data;
    if (m.type === "progress") { $("b-out").innerHTML = `<div class="muted">${m.text}</div>`; return; }
    $<HTMLButtonElement>("b-run").disabled = false;
    w.terminate();
    const ns = (x: number) => x.toFixed(0) + " ns";
    $("b-out").innerHTML = `
      <div class="kpis">
        <div class="kpi"><div class="k">Throughput</div><div class="v">${Math.round(m.opsPerSec).toLocaleString()}</div><div class="muted small">ops/sec, one thread</div></div>
        <div class="kpi"><div class="k">Per-op p50</div><div class="v">${ns(m.batchP50)}</div><div class="muted small">over 1,000-op batches</div></div>
        <div class="kpi"><div class="k">Per-op p99</div><div class="v">${ns(m.batchP99)}</div><div class="muted small">over 1,000-op batches</div></div>
        <div class="kpi"><div class="k">Cancel by id</div><div class="v">${ns(m.cancelNs)}</div><div class="muted small">avg of ${m.cancelSamples.toLocaleString()}</div></div>
      </div>
      <table><tbody>
        <tr><td>Resting orders: before / after</td><td>${m.resting.toLocaleString()} / ${m.restingAfter.toLocaleString()}</td></tr>
        <tr><td>Operations run</td><td>${m.ops.toLocaleString()} in ${(m.elapsedMs / 1000).toFixed(2)} s</td></tr>
        <tr><td>Mix: limit / IOC / FOK / sweep / cancel / replace</td><td>${m.counts.map((c: number) => c.toLocaleString()).join(" / ")}</td></tr>
        <tr><td>Trades produced</td><td>${m.trades.toLocaleString()}</td></tr>
        <tr><td>Cash and shares conserved</td><td class="${m.conserved ? "good" : "bad"}">${m.conserved ? "yes" : "NO"}</td></tr>
        <tr><td>Timer resolution in this browser</td><td>${m.timerResUs < 1 ? m.timerResUs.toFixed(2) : m.timerResUs.toFixed(0)} us${m.isolated ? " (cross-origin isolated)" : " (coarsened: latency rows are quantized to ~" + ns((m.timerResUs * 1000) / 1000) + ")"}</td></tr>
        <tr><td>Full invariant audit after the run</td><td class="${m.invariantError ? "bad" : "good"}">${m.invariantError ?? "passed"}</td></tr>
      </tbody></table>
      <div class="muted small" style="margin-top:10px">This is the TypeScript port running in your browser's JIT. The Java engine's JMH numbers on the JVM (about 20M ops/sec, 208 ns p99, cancel about 160 ns flat to 1M deep) are in the repo's BENCHMARK.md.</div>`;
  };
  w.postMessage({ resting, ops, seed: 42 });
});

seedBook();
render();
