# Aperture

**Live demo:** https://tpuripanda-aperture.vercel.app runs a TypeScript port of the book (same ladder, intrusive queues and hierarchical bitmap) with order entry, queue inspection and a 1M-op benchmark. The port is checked against a naive reference book on 200,000 random operations in `web/test/`.

A single-instrument, single-threaded, price-time priority central limit order book and
matching engine in Java 21, built to be fast for reasons you can point at in the code
rather than fast by accident.

Everything claimed below is measured by `./run-bench.sh` and written into
[BENCHMARK.md](BENCHMARK.md) mechanically. No number in this repository was typed by hand.

## Headline numbers

Apple M4, 16 GB, OpenJDK 21, one thread, a book carrying 1,000,000 resting orders:

| | |
|---|---|
| Throughput | **20,154,326 ops/sec** (JMH), 19,923,367 ops/sec (independent HdrHistogram harness) |
| Latency p50 | 42 ns |
| Latency p99 | **208 ns** |
| Latency p99.9 | 625 ns |
| Read best bid/ask | 0.5 ns, flat from 10k to 4M resting orders |
| Cancel by id | ~160 ns, flat whether the queue at that price is 15 deep or 1,000,000 deep |

The mix is limit, IOC, FOK, block sweep, cancel and replace, and the resting-order count is
reported before and after every run so a book that had quietly drained would be visible.

## Design, and why each choice is there

**The ladder is arrays, not a tree.** Prices are integer ticks and the book is three
parallel arrays indexed directly by tick (`levelHead`, `levelTail`, `levelQty`). Finding a
price level is an array index. The textbook `TreeMap<Price, Deque<Order>>` costs an
O(log n) chain of pointer-chasing cache misses per order and allocates a deque the first
time any price is touched.

**The queue at each price is an intrusive doubly-linked list.** Orders live in preallocated
slots; the FIFO links are `int[] slotNext` / `slotPrev` indexed by slot. Intrusive means the
link fields belong to the order rather than to node objects a list allocates, so appending
writes two ints and unlinking writes two ints. Cancelling an order from the middle of a
million-deep queue never walks the queue.

**Top of book is a cursor, not a search.** `bestBid` and `bestAsk` are fields maintained on
every mutation. When the best level empties, the next best comes from `TickSet`, a
three-level hierarchical bitmap over the ladder, in a bounded handful of word probes rather
than a scan across empty ticks. So best bid/ask is O(1), not O(1) amortised over a scan.

**Cancel by id is a hash probe plus an unlink.** `LongIntOpenMap` maps order id to slot with
open addressing and backward-shift deletion. No `HashMap<Long, Order>`, so no boxing and no
node allocation.

**Nothing allocates on the hot path.** Every array is allocated once in the constructor.
`submit`, `cancel` and `replace` allocate nothing: no boxing, no iterators, no `java.util`
collections, no event objects. The `EventSink` contract is primitives only; consumers that
want objects take them from an `EventPool`. This is asserted rather than assumed, see
`AllocationTest`, which measures thread allocation bytes across millions of operations.

**Not thread safe, deliberately.** A matching engine is a serialisation point. Correctness
comes from one thread owning the book; throughput comes from that thread never touching a
lock, an atomic or a volatile.

## Correctness

`mvn test` runs 46 tests, all green:

| Suite | What it holds down |
|---|---|
| `OrderBookTest` (22) | LIMIT / MARKET / IOC / FOK / CANCEL / REPLACE semantics, partial fills, rejects |
| `BookProperties` (7, jqwik) | Price-time fairness, share and cash conservation, book never crossed, cancel removes exactly one order, over 400 randomised op sequences each |
| `JournalReplayTest` (6) | A book rebuilt by replaying the append-only journal is identical in state to the live one |
| `AllocationTest` (2) | Zero bytes allocated on the match path |
| `TickSetTest` (4), `LongIntOpenMapTest` (5) | The two data structures the whole design rests on |

The property tests are the interesting ones. Fairness and conservation are invariants that
must hold over *any* sequence of operations, so they are stated as properties and checked
against randomised flows plus edge cases, rather than against a handful of examples someone
thought of.

## Running it

Java 21 is required (the build targets release 21).

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
mvn test                 # 46 tests, a few seconds
./run-bench.sh           # full JMH suite + load generator, ~8 minutes, rewrites BENCHMARK.md
./run-bench.sh --quick   # shortened iterations, for checking the harness works
```

`run-bench.sh` finds a Java 21 in `JAVA_HOME` or a Homebrew `openjdk@21` on its own.

## Layout

```
src/main/java/dev/aperture/
  book/      OrderBook, TickSet, LongIntOpenMap, EventSink/EventPool, Accounts
  journal/   append-only journal: writer, reader, replayer, JournaledEngine
  load/      HdrHistogram load generator and order-flow model
  bench/     JMH benchmarks: throughput, latency, ladder scaling, queue depth
tools/render_benchmark.py   turns raw JMH/loadgen output into BENCHMARK.md
```

## What these numbers do not say

- Single threaded, one book. These are not aggregate figures for a multi-instrument venue.
- Latency includes the timer. The bare `System.nanoTime()` pair costs ~16 ns and nothing has
  been subtracted from the reported percentiles.
- The far tail (max ~12 us against a p99.99 of ~1 us) is JVM and OS scheduling noise on a
  laptop, not work the engine did. A tuned server with pinned cores would do better there.
- No FIX gateway, no risk checks, no multi-instrument sharding. This is the book itself.
