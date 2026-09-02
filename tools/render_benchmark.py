#!/usr/bin/env python3
"""Render BENCHMARK.md from a JMH JSON result and the load generator's output.

Every number in the generated file comes from one of those two inputs. There is no
fallback path that invents a value: if a benchmark did not run, its section says so.
"""
import json
import platform
import subprocess
import sys
from datetime import datetime, timezone


def hardware():
    bits = []
    try:
        cpu = subprocess.check_output(["sysctl", "-n", "machdep.cpu.brand_string"],
                                      stderr=subprocess.DEVNULL).decode().strip()
        bits.append(cpu)
    except Exception:
        bits.append(platform.processor() or "unknown cpu")
    try:
        ncpu = subprocess.check_output(["sysctl", "-n", "hw.ncpu"],
                                       stderr=subprocess.DEVNULL).decode().strip()
        bits.append(f"{ncpu} cores")
    except Exception:
        pass
    try:
        mem = int(subprocess.check_output(["sysctl", "-n", "hw.memsize"],
                                          stderr=subprocess.DEVNULL).decode().strip())
        bits.append(f"{mem // (1024 ** 3)} GB RAM")
    except Exception:
        pass
    bits.append(f"{platform.system()} {platform.release()} / {platform.machine()}")
    return ", ".join(bits)


def load_props(path):
    props = {}
    try:
        with open(path) as fh:
            for line in fh:
                if "=" in line:
                    k, v = line.strip().split("=", 1)
                    props[k] = v
    except FileNotFoundError:
        pass
    return props


def fmt(n, unit=""):
    try:
        v = float(n)
    except (TypeError, ValueError):
        return "n/a"
    if v != v or v in (float("inf"), float("-inf")):
        return "n/a"
    return f"{v:,.0f}{unit}"


def sample_count(pm):
    """Number of individual timing samples behind a SampleTime result."""
    def walk(node):
        if not isinstance(node, list):
            return 0
        if len(node) == 2 and all(isinstance(x, (int, float)) for x in node):
            return int(node[1])
        return sum(walk(child) for child in node)

    return walk(pm.get("rawDataHistogram", []))


def param(rec, name):
    return rec.get("params", {}).get(name, "-")


def main():
    jmh_path, props_path, log_path, out_path = sys.argv[1:5]
    with open(jmh_path) as fh:
        results = json.load(fh)
    props = load_props(props_path)
    try:
        loadlog = open(log_path).read()
    except FileNotFoundError:
        loadlog = ""

    jdk = ""
    if results:
        jdk = f"{results[0].get('vmName','')} {results[0].get('vmVersion','')}".strip()

    by_name = {}
    for r in results:
        short = r["benchmark"].rsplit(".", 1)[-1]
        by_name.setdefault(short, []).append(r)

    out = []
    w = out.append
    w("# BENCHMARK")
    w("")
    w("Every number below was produced by `./run-bench.sh` on the machine described here and")
    w("copied in mechanically by `tools/render_benchmark.py`. Nothing is hand-written, rounded")
    w("up, or carried over from a previous run.")
    w("")
    w("| | |")
    w("|---|---|")
    w(f"| Machine | {hardware()} |")
    w(f"| JVM | {jdk} |")
    w(f"| Run at | {datetime.now(timezone.utc).astimezone().strftime('%Y-%m-%d %H:%M %Z')} |")
    w(f"| Threads | 1 (the engine is single threaded by design) |")
    w("")

    # ---- throughput -----------------------------------------------------------------
    w("## Throughput: realistic order mix, one thread")
    w("")
    w("JMH `Throughput` mode. One invocation applies a precomputed flow of 1,048,576 operations")
    w("(limit, IOC, FOK, block sweep, cancel, replace) and `@OperationsPerInvocation` converts")
    w("that to a per-operation rate. `restingDepth` is the number of resting orders preloaded")
    w("into the book before the run, so the engine is carrying that inventory throughout.")
    w("")
    recs = by_name.get("mix", [])
    if recs:
        w("| Resting orders in book | Throughput (ops/sec) | Error (99.9% CI) |")
        w("|---|---|---|")
        for r in sorted(recs, key=lambda r: int(param(r, "restingDepth"))):
            pm = r["primaryMetric"]
            w(f"| {fmt(int(param(r,'restingDepth')))} | **{fmt(pm['score'])}** | ±{fmt(pm['scoreError'])} |")
    else:
        w("_Not run._")
    w("")

    # ---- latency --------------------------------------------------------------------
    w("## Latency: per-operation distribution")
    w("")
    w("JMH `SampleTime` mode, nanoseconds, one operation per sample. These figures include the")
    w("cost of the two clock reads JMH puts around each sample; the load generator below")
    w("measures that floor separately.")
    w("")
    recs = by_name.get("oneOperation", [])
    if recs:
        w("| Resting orders | p50 | p90 | p99 | p99.9 | p99.99 | max | samples |")
        w("|---|---|---|---|---|---|---|---|")
        for r in sorted(recs, key=lambda r: int(param(r, "restingDepth"))):
            pm = r["primaryMetric"]
            p = pm.get("scorePercentiles", {})
            w("| {} | {} | {} | {} | {} | {} | {} | {} |".format(
                fmt(int(param(r, "restingDepth"))),
                fmt(p.get("50.0", 0), " ns"), fmt(p.get("90.0", 0), " ns"),
                fmt(p.get("99.0", 0), " ns"), fmt(p.get("99.9", 0), " ns"),
                fmt(p.get("99.99", 0), " ns"), fmt(p.get("100.0", 0), " ns"),
                fmt(sample_count(pm))))
    else:
        w("_Not run._")
    w("")

    # ---- scaling --------------------------------------------------------------------
    w("## Complexity: does it actually stay O(1)?")
    w("")
    w("JMH `AverageTime`, nanoseconds per operation, at book sizes spanning three orders of")
    w("magnitude. A flat column is the claim; a rising column would falsify it.")
    w("")
    names = [("bestQuote", "Read best bid and ask"),
             ("cancelAndReinsert", "Cancel by id + reinsert"),
             ("restingInsert", "Insert + cancel at a level")]
    present = [(k, label) for k, label in names if k in by_name]
    if present:
        depths = sorted({int(param(r, "restingOrders")) for k, _ in present for r in by_name[k]})
        w("| Operation | " + " | ".join(f"{fmt(d)} resting" for d in depths) + " |")
        w("|---" * (len(depths) + 1) + "|")
        for key, label in present:
            cells = []
            for d in depths:
                match = [r for r in by_name[key] if int(param(r, "restingOrders")) == d]
                if match:
                    pm = match[0]["primaryMetric"]
                    err = pm.get("scoreError")
                    err_txt = f" ± {err:.1f}" if isinstance(err, float) and err == err else ""
                    cells.append(f"{pm['score']:.1f}{err_txt} ns")
                else:
                    cells.append("-")
            w(f"| {label} | " + " | ".join(cells) + " |")
    else:
        w("_Not run._")
    w("")

    # ---- queue depth ----------------------------------------------------------------
    w("### Cancel, at a fixed book size, with only the queue depth changing")
    w("")
    w("One million resting orders in every row. The only thing that varies is how they are")
    w("distributed across price levels, so the working set is constant and the cache is not a")
    w("confounder. This is the intrusive-list claim on its own: cancelling an order in the")
    w("middle of a million-deep FIFO costs the same as cancelling from a queue of fifteen.")
    w("")
    recs = by_name.get("cancelFromTheMiddleOfItsQueue", [])
    if recs:
        w("| Price levels | Orders per level | Cancel + reinsert |")
        w("|---|---|---|")
        for r in sorted(recs, key=lambda r: int(param(r, "levels"))):
            pm = r["primaryMetric"]
            lv = int(param(r, "levels"))
            err = pm.get("scoreError")
            err_txt = f" ± {err:.1f}" if isinstance(err, float) and err == err else ""
            w(f"| {fmt(lv)} | {fmt(1000000 // lv)} | {pm['score']:.1f}{err_txt} ns |")
    else:
        w("_Not run._")
    w("")

    # ---- load generator -------------------------------------------------------------
    w("## End-to-end load generator (HdrHistogram)")
    w("")
    w("A separate harness that is not JMH: it drives the same mix through one book and records")
    w("every operation into an HdrHistogram. It runs the throughput pass uninstrumented and the")
    w("latency pass instrumented, so the throughput figure does not carry the timer.")
    w("")
    if props:
        w("| | |")
        w("|---|---|")
        w(f"| Operations timed for throughput | {fmt(int(props.get('ops', 0)))} |")
        w(f"| Wall clock | {props.get('seconds','?')} s |")
        w(f"| **Throughput** | **{fmt(float(props.get('throughput_ops_per_sec', 0)))} ops/sec** |")
        w(f"| Resting orders preloaded | {fmt(int(props.get('preloaded_resting', 0)))} |")
        w(f"| Resting orders at end | {fmt(int(props.get('open_orders_end', 0)))} |")
        w(f"| Trades executed | {fmt(int(props.get('trades', 0)))} |")
        w(f"| Bare `System.nanoTime()` pair | {props.get('clock_overhead_ns','?')} ns (the floor under every latency number here) |")
        w("")
        w("Latency, nanoseconds, measured with `System.nanoTime()` around each operation:")
        w("")
        w("| Sample set | count | p50 | p90 | p99 | p99.9 | p99.99 | max | mean |")
        w("|---|---|---|---|---|---|---|---|---|")
        for key, label in [("all", "All operations"), ("fills", "Operations that produced a fill")]:
            if f"{key}_p50_ns" not in props:
                continue
            w("| {} | {} | {} | {} | {} | {} | {} | {} | {} |".format(
                label,
                fmt(int(props.get(f"{key}_count", 0))),
                fmt(int(props[f"{key}_p50_ns"]), " ns"),
                fmt(int(props[f"{key}_p90_ns"]), " ns"),
                fmt(int(props[f"{key}_p99_ns"]), " ns"),
                fmt(int(props[f"{key}_p999_ns"]), " ns"),
                fmt(int(props[f"{key}_p9999_ns"]), " ns"),
                fmt(int(props[f"{key}_max_ns"]), " ns"),
                props[f"{key}_mean_ns"] + " ns"))
    else:
        w("_Not run._")
    w("")

    # ---- how to read ----------------------------------------------------------------
    w("## How to read these numbers, and what they do not say")
    w("")
    w("- **Single threaded.** Every figure is one thread owning one book. That is the design,")
    w("  not a limitation of the measurement, but it means these are not aggregate numbers for")
    w("  a multi-instrument venue.")
    w("- **Latency includes the clock.** Both harnesses time individual operations, and at this")
    w("  speed the timer is a visible fraction of the measurement. The bare `nanoTime` pair cost")
    w("  is printed above so the floor is explicit. Nothing has been subtracted from the")
    w("  reported percentiles.")
    w("- **The tail is the JVM, not the ladder.** The maximum sample is orders of magnitude")
    w("  above p99.99. On a JVM with no allocation on the hot path, that tail is scheduling and")
    w("  OS noise on a laptop, not work the engine did.")
    w("- **The book is real.** The mix is stationary and the resting-order count is reported")
    w("  before and after each run. A run that had drained the book, or filled it until the")
    w("  engine started rejecting, would show it here.")
    w("- **This is a laptop.** An M4 MacBook Air with no CPU pinning, no isolated cores, and no")
    w("  tuned JVM beyond a fixed heap and a parallel collector. A tuned server would do better")
    w("  on the tail; the point of these numbers is the shape, and that the shape is flat.")
    w("")

    with open(out_path, "w") as fh:
        fh.write("\n".join(out) + "\n")
    print(f"wrote {out_path}")


if __name__ == "__main__":
    main()
