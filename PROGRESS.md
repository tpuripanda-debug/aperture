# PROGRESS

## Done

- [x] Price ladder: three parallel arrays indexed by tick, intrusive doubly-linked FIFO per level
- [x] `TickSet`, three-level hierarchical bitmap, O(1) next/prev occupied tick
- [x] `LongIntOpenMap`, open-addressed order-id to slot map with backward-shift deletion
- [x] Order types: LIMIT, MARKET, IOC, FOK, CANCEL, REPLACE, with reject reasons
- [x] Zero-allocation hot path, asserted by `AllocationTest` (thread allocation bytes)
- [x] Primitives-only `EventSink`, `EventPool` for consumers that want objects
- [x] Append-only binary journal: writer, reader, replayer, `JournaledEngine`
- [x] Replay-equivalence test (a replayed book is identical in state to the live one)
- [x] jqwik properties: price-time fairness, share/cash conservation, no crossed book, cancel removes exactly one
- [x] JMH suite: mix throughput, sample-time latency, ladder scaling, queue depth
- [x] Independent HdrHistogram load generator, so two harnesses cross-check each other
- [x] `run-bench.sh` one command; `tools/render_benchmark.py` writes BENCHMARK.md mechanically
- [x] 46 tests green on `mvn test`
- [x] README with the design rationale and the measured numbers

## Not done, deliberately out of scope

- [ ] Multi-instrument sharding (one book per thread is the intended shape, not built)
- [ ] FIX / SBE gateway in front of the engine
- [ ] Pre-trade risk checks and position limits
- [ ] Snapshot plus journal truncation (replay starts from the head of the journal today)
- [ ] Auction / opening-cross matching, self-trade prevention

## Environment note

Java 21 is required. `run-bench.sh` picks up `JAVA_HOME` or a Homebrew `openjdk@21` on its
own. The default `java` on this machine is 17, so export `JAVA_HOME` before `mvn test`.
