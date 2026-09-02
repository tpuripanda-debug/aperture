#!/usr/bin/env bash
#
# One command: build, run the JMH suite and the HdrHistogram load generator, and write the
# measured numbers into BENCHMARK.md. Nothing in that file is typed by hand.
#
# Usage:
#   ./run-bench.sh              full run (about 8 minutes on an M4)
#   ./run-bench.sh --quick      shortened iterations, for checking the harness works
#
set -euo pipefail

cd "$(dirname "$0")"

RESULTS_DIR="target/bench"
JMH_JSON="$RESULTS_DIR/jmh-result.json"
JMH_LOG="$RESULTS_DIR/jmh.log"
LOAD_PROPS="$RESULTS_DIR/loadgen.properties"
LOAD_LOG="$RESULTS_DIR/loadgen.log"

QUICK=0
if [[ "${1:-}" == "--quick" ]]; then QUICK=1; fi

# Java 21 is required. Prefer JAVA_HOME, then a Homebrew openjdk@21, then whatever is on PATH.
if [[ -z "${JAVA_HOME:-}" ]]; then
  for candidate in /opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home \
                   /usr/local/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home; do
    if [[ -x "$candidate/bin/java" ]]; then export JAVA_HOME="$candidate"; break; fi
  done
fi
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"

echo "==> java: $("$JAVA" -version 2>&1 | head -1)"
"$JAVA" -version 2>&1 | grep -q '"2[1-9]' || {
  echo "ERROR: Java 21 or newer is required. Set JAVA_HOME." >&2; exit 1; }

mkdir -p "$RESULTS_DIR"

echo "==> building"
mvn -B -q clean package -DskipTests
mkdir -p "$RESULTS_DIR"

if [[ $QUICK -eq 1 ]]; then
  JMH_ARGS=(-wi 1 -i 1 -r 1s -w 1s -f 1)
  LOAD_ARGS=(3000000 3000000 200000)
else
  JMH_ARGS=()
  LOAD_ARGS=(20000000 20000000 1000000)
fi

echo "==> JMH suite (throughput, sampled latency, complexity scaling)"
"$JAVA" -jar target/benchmarks.jar \
  -rf json -rff "$JMH_JSON" \
  ${JMH_ARGS[@]+"${JMH_ARGS[@]}"} 2>&1 | tee "$JMH_LOG"

echo "==> HdrHistogram end-to-end load generator"
"$JAVA" -Xms6g -Xmx6g -XX:+UseParallelGC \
  -cp target/classes:"$(ls ~/.m2/repository/org/hdrhistogram/HdrHistogram/*/HdrHistogram-*.jar | head -1)" \
  dev.aperture.load.LoadGenerator "${LOAD_ARGS[@]}" "$LOAD_PROPS" 2>&1 | tee "$LOAD_LOG"

echo "==> rendering BENCHMARK.md"
python3 tools/render_benchmark.py "$JMH_JSON" "$LOAD_PROPS" "$LOAD_LOG" BENCHMARK.md

echo
echo "Done. Measured numbers are in BENCHMARK.md"
