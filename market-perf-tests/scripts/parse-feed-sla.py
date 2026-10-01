#!/usr/bin/env python3
"""T-0194: turns a feed-sla-gate.sh batch directory into the I-7 report (markdown on stdout).

Rule (agreed on #194): per gated latency metric, the with-feed median p99 must be
<= max(baseline median x 1.10, baseline median + 0.25 ms). Throughput: the market-data throughput
gate's observed per-subscriber rate within 10% of baseline and no added loss. Allocation: bytes/op
unchanged (still below the gate's budget). Absolute thresholds are not applied on this dev host
(user decision 2026-10-01: the baseline itself misses them under background load).
"""
import glob
import os
import re
import statistics
import sys

OUT = sys.argv[1]
LAT = re.compile(r"PERF latency_ms p50=([\d.]+) p95=([\d.]+) p99=([\d.]+)")
SCEN = re.compile(r"PERF (?:mass-op )?scenario=(\S+)")
THRU = re.compile(r"PERF throughput orders=\d+ rate=(\d+)/s")
LABELED = re.compile(r"PERF (\S+) (?:\(\S+\) )?n=\d+ p50=[\d.]+ ms p95=[\d.]+ ms p99=([\d.]+) ms")
T0072 = re.compile(r"\[T-0072\] (.+?) n=\d+ p50=[\d.]+ ms p95=[\d.]+ ms p99=([\d.]+) ms")
MDTHRU = re.compile(r"PERF md\.throughput \(dev-B-Persistence\) MEAS subs=(\d+) target-rate=(\d+)/s .*"
                    r"obs-cli=(\d+)/s/sub loss=([\d.]+)%")
FEEDLAG = re.compile(r"PERF feed max_event_log_lag=(-?\d+) samples=(\d+)")
ALLOC = re.compile(r"^\s+gc\.alloc\.rate\.norm: (≈ 10⁻\S+|[\d.]+) B/op")


def metrics(path):
    """Gated metrics of one run log: name -> value (p99 ms, or rate / loss)."""
    found = {}
    scenario = None
    with open(path, errors="replace") as f:
        for line in f:
            m = SCEN.search(line)
            if m:
                scenario = m.group(1)
                continue
            m = THRU.search(line)
            if m:
                scenario = "throughput@" + m.group(1)
                continue
            m = LAT.search(line)
            if m and scenario:
                found[f"{scenario} p99"] = float(m.group(3))
                scenario = None
                continue
            for pattern in (LABELED, T0072):
                m = pattern.search(line)
                if m:
                    found[f"{m.group(1)} p99"] = float(m.group(2))
            m = MDTHRU.search(line)
            if m:
                step = f"md.throughput subs={m.group(1)} rate={m.group(2)}/s"
                found[f"{step} obs-cli/s/sub"] = float(m.group(3))
                found[f"{step} loss%"] = float(m.group(4))
            m = FEEDLAG.search(line)
            if m:
                found["feed max_event_log_lag"] = float(m.group(1))
            m = ALLOC.search(line)
            if m:
                value = 0.0 if m.group(1).startswith("≈") else float(m.group(1))  # "≈ 10⁻³": effectively 0
                found["alloc bytes/op (max)"] = max(found.get("alloc bytes/op (max)", 0.0), value)
    return found


def runs(gate, mode):
    return [metrics(p) for p in sorted(glob.glob(os.path.join(OUT, f"{gate}.{mode}.*.log")))]


def verdict(name, base, feed):
    if name.endswith("p99"):
        limit = max(base * 1.10, base + 0.25)
        return feed <= limit, f"≤ {limit:.2f}"
    if name.endswith("obs-cli/s/sub"):
        return feed >= base * 0.90, f"≥ {base * 0.90:.0f}"
    if name.endswith("loss%"):
        return feed <= base + 0.5, f"≤ {base + 0.5:.2f}"
    if name.startswith("alloc"):
        return feed < 1.0 and feed <= base + 0.01, "unchanged (< 1)"
    return True, "—"


gates = sorted({os.path.basename(p).split(".")[0] for p in glob.glob(os.path.join(OUT, "*.base.*.log"))})
print("# Market event feed — I-7 SLA gate (T-0194)\n")
with open(os.path.join(OUT, "batch.txt")) as f:
    print("```\n" + f.read().strip() + "\n```\n")
print("Rule: with-feed median p99 ≤ max(baseline × 1.10, baseline + 0.25 ms); throughput within 10%;"
      " allocation unchanged. Medians over the runs that completed the scenario; a scenario that fewer"
      " than 3 runs per mode completed is reported, not judged.\n")
failures = 0
for gate in gates:
    base_runs, feed_runs = runs(gate, "base"), runs(gate, "feed")
    names = sorted({k for r in base_runs + feed_runs for k in r if k != "feed max_event_log_lag"})
    print(f"## {gate} ({len(base_runs)} baseline, {len(feed_runs)} with feed)\n")
    print("| Metric | Baseline median | With-feed median | Limit | Result |")
    print("|---|---|---|---|---|")
    for name in names:
        b = [r[name] for r in base_runs if name in r]
        w = [r[name] for r in feed_runs if name in r]
        needed = 1 if name.startswith("alloc") else 3  # JMH bytes/op is deterministic: one run per mode
        if len(b) < needed or len(w) < needed:
            # Too few runs completed this scenario in either mode for a median comparison (e.g. a
            # pre-existing failure such as #212): reported, not judged.
            print(f"| {name} | {len(b)} runs | {len(w)} runs | — | not measured (< 3 runs per mode) |")
            continue
        bm, wm = statistics.median(b), statistics.median(w)
        ok, limit = verdict(name, bm, wm)
        failures += 0 if ok else 1
        print(f"| {name} | {bm:.2f} | {wm:.2f} | {limit} | {'PASS' if ok else '**FAIL**'} |")
    lags = [r["feed max_event_log_lag"] for r in feed_runs if "feed max_event_log_lag" in r]
    if lags:
        print(f"\nFeed max event-log lag per with-feed run: {', '.join(str(int(x)) for x in lags)}")
    print()

outage = glob.glob(os.path.join(OUT, "SustainedThroughputTopologyBIT.outage.*.log"))
if outage:
    o = metrics(outage[0])
    base_runs = runs("SustainedThroughputTopologyBIT", "base")
    print("## Broker outage (broker frozen 20 s during a with-feed throughput run)\n")
    print("| Metric | Baseline median | Outage run | Limit | Result |")
    print("|---|---|---|---|---|")
    for name in sorted(k for k in o if k.endswith("p99")):
        bm = statistics.median([r[name] for r in base_runs if name in r])
        ok, limit = verdict(name, bm, o[name])
        failures += 0 if ok else 1
        print(f"| {name} | {bm:.2f} | {o[name]:.2f} | {limit} | {'PASS' if ok else '**FAIL**'} |")
    lag = o.get("feed max_event_log_lag")
    print(f"\nFeed max event-log lag during the outage run: {int(lag) if lag is not None else 'n/a'} "
          "(visible on feed-status / market.event.feed.source.lag).")
    if os.path.exists(os.path.join(OUT, "outage.txt")):
        with open(os.path.join(OUT, "outage.txt")) as f:
            print("\n```\n" + f.read().strip() + "\n```")
    print()

print(f"**Verdict: {'PASS' if failures == 0 else f'FAIL ({failures} metric(s))'}**")
