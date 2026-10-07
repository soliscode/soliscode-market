#!/usr/bin/env bash
# T-0194 (ADR-037 rule I-7): the market event feed's SLA verification gate, as ONE unattended batch.
#
# For each single-JVM Topology B perf gate: 5 baseline runs and 5 with-feed runs, interleaved
# (B F B F ...), the feed being the real market-event-feed process (EventFeedLoadExtension) publishing
# to a local embedded KRaft broker. Then one with-feed run of the throughput gate with a broker outage
# (the broker JVM frozen for 20 s mid-run), and the allocation gate once per mode (the feed replaying
# the throughput run's logs from the start alongside it). parse-feed-sla.py turns the logs into the
# report and verdict (rule agreed on #194: with-feed median p99 <= max(baseline x 1.10, baseline +
# 0.25 ms); throughput and allocation unchanged).
#
# Usage (repo root, after `mvn -DskipTests -Djacoco.check.skip=true install`):
#   market-perf-tests/scripts/feed-sla-gate.sh [runs-per-mode]      # default 5
set -euo pipefail

RUNS="${1:-5}"
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
OUT="$ROOT/market-perf-tests/target/feed-sla/$(date +%Y%m%d-%H%M%S)"
mkdir -p "$OUT"
BROKER_PORT=19092
GATES=(
  "SustainedThroughputTopologyBIT|-Dmarket.perf.rate=1000"
  "MarketDataLatencyTopologyBIT|"
  "MarketDataThroughputTopologyBIT|"
  "MassOperationsLatencyTopologyBIT|"
  "SessionLifecycleLatencyTopologyBIT|"
  "AdminEventLatencyTopologyBIT|"
)

BROKER_PID=""
start_broker() {
  "$ROOT/admin-ui/e2e/local-kafka.sh" "$BROKER_PORT" > "$OUT/broker.log" 2>&1 &
  BROKER_PID=$!
  for _ in $(seq 1 120); do grep -q "broker ready" "$OUT/broker.log" && return 0; sleep 1; done
  echo "broker did not start; see $OUT/broker.log" >&2; exit 1
}
stop_broker() { pkill -f "$ROOT/admin-ui/e2e/.stack/kafka/broker.jsh" 2>/dev/null || true; wait "$BROKER_PID" 2>/dev/null || true; }
trap stop_broker EXIT

run_gate() { # gate extra-args mode index
  local gate="$1" extra="$2" mode="$3" i="$4" feed=()
  [[ "$mode" == "feed" || "$mode" == "outage" ]] && feed=(-Dmarket.perf.event-feed.bootstrap="localhost:$BROKER_PORT")
  echo "$(date +%T) $gate $mode #$i"
  # shellcheck disable=SC2086
  (cd "$ROOT" && mvn -pl market-perf-tests verify -Dskip.perf.tests=false -Dit.test="$gate" \
      -Dtest=NoSuchTest -Dsurefire.failIfNoSpecifiedTests=false -Djacoco.check.skip=true \
      -Ddependency-check.skip=true $extra ${feed[@]+"${feed[@]}"} > "$OUT/$gate.$mode.$i.log" 2>&1) || true
}

start_broker
echo "feed SLA batch: runs/mode=$RUNS out=$OUT" | tee "$OUT/batch.txt"
sysctl -n machdep.cpu.brand_string hw.ncpu hw.memsize >> "$OUT/batch.txt" 2>/dev/null || true
uptime >> "$OUT/batch.txt"

for spec in "${GATES[@]}"; do
  gate="${spec%%|*}"; extra="${spec#*|}"
  for i in $(seq 1 "$RUNS"); do
    run_gate "$gate" "$extra" base "$i"
    run_gate "$gate" "$extra" feed "$i"
  done
done

# Broker outage during a with-feed throughput run: freeze the broker JVM for 20 s mid-run.
echo "$(date +%T) outage run"
( sleep 35; BROKER_JVM=$(pgrep -f "broker.jsh" | head -1); echo "$(date +%T) freezing broker $BROKER_JVM" >> "$OUT/outage.txt";
  kill -STOP $(pgrep -P "$BROKER_JVM" 2>/dev/null; echo "$BROKER_JVM") 2>/dev/null || true; sleep 20;
  kill -CONT $(pgrep -P "$BROKER_JVM" 2>/dev/null; echo "$BROKER_JVM") 2>/dev/null || true
  echo "$(date +%T) broker resumed" >> "$OUT/outage.txt" ) &
OUTAGE=$!
run_gate SustainedThroughputTopologyBIT "-Dmarket.perf.rate=1000" outage 1
wait "$OUTAGE" # not a bare wait: the broker is a background job too

# Allocation gate, once per mode; the feed replays the latest throughput run's logs alongside it.
run_gate HotPathAllocationProfilingIT "" base 1
TMP="${TMPDIR:-/tmp}"
# The queue directories end in the creation nanos; skip sibling files such as *-orderid-watermark.
latest() { ls -td "$TMP"/"$1"-* | grep -E -- '-[0-9]+$' | head -1; }
CMD=$(latest market-test-ib-commands)
EVT=$(latest market-test-ib-events)
ADM=$(latest market-test-ib-admin-broadcast)
nice -n 10 java -XX:ActiveProcessorCount=2 -Xmx512m --enable-preview --sun-misc-unsafe-memory-access=allow \
  --add-exports java.base/jdk.internal.ref=ALL-UNNAMED --add-opens java.base/jdk.internal.misc=ALL-UNNAMED \
  --add-opens java.base/sun.nio.ch=ALL-UNNAMED --add-opens java.base/java.lang.reflect=ALL-UNNAMED \
  --add-opens java.base/java.lang=ALL-UNNAMED -jar "$ROOT/market-event-feed/target/market-event-feed-1.0-SNAPSHOT-boot.jar" \
  --server.port=0 --market.event-feed.venue-id=REPLAY --market.event-feed.bootstrap-servers="localhost:$BROKER_PORT" \
  --market.event-feed.command-log-path="$CMD" --market.event-feed.event-log-path="$EVT" \
  --market.event-feed.admin-broadcast-path="$ADM" --market.event-feed.checkpoint-file="$OUT/replay.checkpoint" \
  > "$OUT/replay-feed.log" 2>&1 &
REPLAY=$!
run_gate HotPathAllocationProfilingIT "" feed 1
kill "$REPLAY" 2>/dev/null || true

echo "$(date +%T) done" | tee -a "$OUT/batch.txt"
python3 "$HERE/parse-feed-sla.py" "$OUT" | tee "$OUT/report.md"
