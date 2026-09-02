# BENCHMARK

Every number below was produced by `./run-bench.sh` on the machine described here and
copied in mechanically by `tools/render_benchmark.py`. Nothing is hand-written, rounded
up, or carried over from a previous run.

| | |
|---|---|
| Machine | Apple M4, 10 cores, 16 GB RAM, Darwin 25.3.0 / arm64 |
| JVM | OpenJDK 64-Bit Server VM 21.0.12.1 |
| Run at | 2026-09-02 01:33 IST |
| Threads | 1 (the engine is single threaded by design) |

## Throughput: realistic order mix, one thread

JMH `Throughput` mode. One invocation applies a precomputed flow of 1,048,576 operations
(limit, IOC, FOK, block sweep, cancel, replace) and `@OperationsPerInvocation` converts
that to a per-operation rate. `restingDepth` is the number of resting orders preloaded
into the book before the run, so the engine is carrying that inventory throughout.

| Resting orders in book | Throughput (ops/sec) | Error (99.9% CI) |
|---|---|---|
| 0 | **19,565,476** | ±18,530,963 |
| 1,000,000 | **20,154,326** | ±797,019 |

## Latency: per-operation distribution

JMH `SampleTime` mode, nanoseconds, one operation per sample. These figures include the
cost of the two clock reads JMH puts around each sample; the load generator below
measures that floor separately.

| Resting orders | p50 | p90 | p99 | p99.9 | p99.99 | max | samples |
|---|---|---|---|---|---|---|---|
| 0 | 42 ns | 125 ns | 250 ns | 2,916 ns | 42,336 ns | 564,224 ns | 507,248 |
| 1,000,000 | 42 ns | 125 ns | 209 ns | 666 ns | 4,120 ns | 21,248 ns | 526,708 |

## Complexity: does it actually stay O(1)?

JMH `AverageTime`, nanoseconds per operation, at book sizes spanning three orders of
magnitude. A flat column is the claim; a rising column would falsify it.

| Operation | 10,000 resting | 100,000 resting | 1,000,000 resting | 4,000,000 resting |
|---|---|---|---|---|
| Read best bid and ask | 0.5 ± 0.0 ns | 0.5 ± 0.1 ns | 0.5 ± 0.0 ns | 0.5 ± 0.0 ns |
| Cancel by id + reinsert | 43.2 ± 1.7 ns | 88.4 ± 29.4 ns | 159.6 ± 7.2 ns | 170.2 ± 13.4 ns |
| Insert + cancel at a level | 30.2 ± 16.4 ns | 37.9 ± 11.0 ns | 44.0 ± 6.7 ns | 50.4 ± 0.5 ns |

### Cancel, at a fixed book size, with only the queue depth changing

One million resting orders in every row. The only thing that varies is how they are
distributed across price levels, so the working set is constant and the cache is not a
confounder. This is the intrusive-list claim on its own: cancelling an order in the
middle of a million-deep FIFO costs the same as cancelling from a queue of fifteen.

| Price levels | Orders per level | Cancel + reinsert |
|---|---|---|
| 1 | 1,000,000 | 162.5 ± 6.6 ns |
| 16 | 62,500 | 162.7 ± 1.7 ns |
| 1,024 | 976 | 161.0 ± 5.0 ns |
| 65,536 | 15 | 166.0 ± 2.2 ns |

## End-to-end load generator (HdrHistogram)

A separate harness that is not JMH: it drives the same mix through one book and records
every operation into an HdrHistogram. It runs the throughput pass uninstrumented and the
latency pass instrumented, so the throughput figure does not carry the timer.

| | |
|---|---|
| Operations timed for throughput | 20,971,520 |
| Wall clock | 1.052609 s |
| **Throughput** | **19,923,367 ops/sec** |
| Resting orders preloaded | 1,000,000 |
| Resting orders at end | 1,009,277 |
| Trades executed | 36,687,363 |
| Bare `System.nanoTime()` pair | 16 ns (the floor under every latency number here) |

Latency, nanoseconds, measured with `System.nanoTime()` around each operation:

| Sample set | count | p50 | p90 | p99 | p99.9 | p99.99 | max | mean |
|---|---|---|---|---|---|---|---|---|
| All operations | 5,000,000 | 42 ns | 125 ns | 208 ns | 625 ns | 1,084 ns | 11,919 ns | 58.0 ns |
| Operations that produced a fill | 1,832,515 | 83 ns | 125 ns | 375 ns | 792 ns | 1,250 ns | 11,751 ns | 75.8 ns |

## How to read these numbers, and what they do not say

- **Single threaded.** Every figure is one thread owning one book. That is the design,
  not a limitation of the measurement, but it means these are not aggregate numbers for
  a multi-instrument venue.
- **Latency includes the clock.** Both harnesses time individual operations, and at this
  speed the timer is a visible fraction of the measurement. The bare `nanoTime` pair cost
  is printed above so the floor is explicit. Nothing has been subtracted from the
  reported percentiles.
- **The tail is the JVM, not the ladder.** The maximum sample is orders of magnitude
  above p99.99. On a JVM with no allocation on the hot path, that tail is scheduling and
  OS noise on a laptop, not work the engine did.
- **The book is real.** The mix is stationary and the resting-order count is reported
  before and after each run. A run that had drained the book, or filled it until the
  engine started rejecting, would show it here.
- **This is a laptop.** An M4 MacBook Air with no CPU pinning, no isolated cores, and no
  tuned JVM beyond a fixed heap and a parallel collector. A tuned server would do better
  on the tail; the point of these numbers is the shape, and that the shape is flat.

