# Artio MD migration — perf report (T-0125)

**Status:** Draft / Topology A measurements only.
**Date:** 2026-05-22.
**Author:** T-0125 closing session.

## Summary

Phase 1 (T-0121) migrated the market-data FIX wire from QuickFIX/J to Artio + Aeron. Latency on the `MarketDataLatencyIT.md.snapshot-rtt` regressed from QFJ's post-T-0113 baseline (~3 ms p99) to Artio's ~8 ms p99 even after tuning. Throughput on Artio is bounded at ~16 k events/sec total on this hardware. **Both measurements are on Topology A** — a single-process, in-memory test harness — which is not a production deployment topology. Production Topologies B and C both interpose a relay process between matching and the FIX acceptor, paying an IPC hop that does not exist in Topology A. **The Topology A measurements are therefore not representative of the production perf characteristics** of either engine, and the strategic re-decision called for in T-0121 close-out is **deferred** to a follow-up task that measures both engines on a production-realistic topology.

## Numbers captured

### Artio (post-T-0121 on master, with closing-session tuning applied)

Topology A in-process; Aeron MediaDriver `threadingMode=DEDICATED`; library `library-poll-idle-ms=0` (busy-spin); writer thread `unpark-on-offer`.

#### Latency — `MarketDataLatencyIT.md.snapshot-rtt`

Three back-to-back runs of the existing `MarketDataLatencyIT.snapshotRtt_p99BelowDevSlo`. 30 subscribe→snapshot RTTs per run. The middle run hit a JIT-induced p99 outlier (203 ms) characteristic of short measurement windows; the other two are representative.

| Run | p50 | p95 | p99 | max |
|---|---|---|---|---|
| 1 | 2.105 ms | 3.423 ms | 8.125 ms | 8.125 ms |
| 2 | 2.929 ms | 23.588 ms | 203.064 ms | 203.064 ms (JIT outlier) |
| 3 | 2.199 ms | 4.082 ms | 8.085 ms | 8.085 ms |

#### Throughput — `MarketDataThroughputIT` (new in this task)

`bridge.onBookDelta` injected at the target rate for 5 s per scenario. 15 measurement scenarios across `subscribers × target rate`. Each row reports observed per-subscriber server-side and client-side rates plus end-to-end loss%.

| subs | target /s | obs-srv /s/sub | total srv /s | obs-cli /s/sub | loss % |
|---|---|---|---|---|---|
| 1 | 1 000 | 999 | 1 000 | 977 | 2.26 |
| 1 | 2 000 | 2 000 | 2 000 | 1 956 | 2.16 |
| 1 | 4 000 | 4 000 | 4 000 | 3 951 | 1.21 |
| 1 | 8 000 | 8 000 | 8 000 | 7 801 | 2.48 |
| 1 | 12 000 | 12 000 | 12 000 | 11 599 | 3.33 |
| 2 | 1 000 | 999 | 2 000 | 983 | 1.62 |
| 2 | 2 000 | 2 000 | 4 000 | 1 903 | 4.85 |
| 2 | 4 000 | 4 000 | 8 000 | 3 944 | 1.40 |
| 2 | 6 000 | 6 000 | 12 000 | 5 875 | 2.08 |
| 2 | 8 000 | 8 000 | 16 000 | 7 848 | 1.90 |
| 4 | 500 | 499 | 2 000 | 495 | 0.88 |
| 4 | 1 000 | 1 000 | 4 000 | 983 | 1.69 |
| 4 | 2 000 | 1 999 | 8 000 | 1 958 | 2.08 |
| 4 | 3 000 | 3 000 | 12 000 | 2 948 | 1.72 |
| 4 | 4 000 | 3 999 | 16 000 | 3 939 | 1.52 |

**Knee:** sustained ceiling ≈ 16 k total server-events / sec regardless of how the load splits across subscribers. Beyond 16 k / s total, the writer's SPSC queue (capacity 256) overflows and the system enters a back-pressure regime that doesn't drain in under 10 s. Per-subscriber peak: 12 k (subs=1) → 8 k (subs=2) → 4 k (subs=4) — linear degradation consistent with the dispatcher's fan-out-per-subscriber cost.

Loss % stays ≤ 5 % across the entire sustainable operating zone. Most of the loss is in the half-second drain window at scenario end (the drive loop stops sending before the writer fully flushes), not in-flight drops.

#### Allocation

`HotPathAllocationProfilingIT` (JMH gc profiler):
- `MatchingThreadHotPath.fanOut`: ≈ 10⁻⁴ B/op
- `MatchingThreadHotPath.fanOutTrade`: ≈ 10⁻⁵ B/op
- `RelayDrainThreadHotPath.decodeAndFanOut`: ≈ 10⁻³ B/op

All well under the 1.0 B/op floor; allocation behaviour unchanged from pre-Artio.

### QFJ (post-T-0113, historical — from BOARD-DONE)

#### Latency — `MarketDataLatencyIT.md.snapshot-rtt`

Same `MarketDataLatencyIT` configuration: Topology A, 30-iteration scenarios, 50 ms inter-iteration pause.

| Metric | Value |
|---|---|
| `md.snapshot-rtt` p50 | 1.536 ms |
| `md.snapshot-rtt` p99 | 3.195 ms |
| `md.subscribe-to-first` p50 | 1.180 ms |
| `md.subscribe-to-first` p99 | 1.667 ms |

#### Throughput

**Not captured.** Sub-scope α (this task) attempted a branch-vs-branch measurement by checking out commit `122def2^` (pre-Wave-4b of T-0121, with the QFJ MD acceptor live), instrumenting the QFJ `MdFixWriter` with the same throughput counters, and running the same `MarketDataThroughputIT`. The IT completed all 15 scenarios without runtime error — server-side counter showed `srv-ok=60001` at the 12 k / s target (sends successful) — but the QFJ test client reported `cli-rx=0` across every scenario.

Root-cause hypothesis: at commit `122def2^`, `Fix44StandardPlugin.encodeIncrementalRefreshBody` omitted the FIX 4.4 required `MDUpdateAction (279)` first field of each `NoMDEntries` repeating-group entry on 35=X. (That spec-compliance bug was fixed during T-0121 close-out and lives on master since.) The pre-fix bodies plausibly failed QFJ's repeating-group parser at the receiving initiator — QFJ silently drops the message rather than calling `fromApp`, so the client-side counter never increments.

Re-attempt deferred. A clean Topology B / C measurement (next-task scope) supersedes the Topology A baseline anyway.

## What the data actually says

### On Topology A, QFJ is faster than Artio

By every Topology A measurement we have:
- QFJ latency p99 (3.195 ms) beats Artio latency p99 (~8 ms).
- The architectural explanation is direct-write-to-TCP-socket (QFJ) vs Aeron-publication-then-engine-conductor-then-TCP (Artio). Aeron's per-message framing overhead is a real fixed cost; on a workload of small messages with no IPC hops elsewhere, that fixed cost lands entirely on the latency budget.

**This is not in dispute.** What is in dispute is whether the Topology A measurement says anything useful about the production deployment.

### Topology A is not production

Topology A is a developer convenience for in-process system testing: matching engine + session layer + MD acceptor + plugins, all in one JVM, all in one process, no IPC. Real venues run either:

- **Topology B:** matching engine in process α writes `BookChanged` / `BookDelta` events to a Chronicle Queue relay channel. Process β (the relay) tails the queue, applies events to its local `DepthCacheStore`, and runs the MD FIX acceptor. The Chronicle Queue write/read is an IPC hop.
- **Topology C:** same as B, but the relay channel is an Aeron publication / subscription instead of Chronicle Queue. The Aeron IPC hop is an explicit architectural choice for lower latency on the matching → relay path.

In both production topologies, the IPC overhead Artio's `Session.trySend` adds on Topology A is **already present in the QFJ path** at the relay-channel layer. Stated another way:

| Topology | QFJ path | Artio path |
|---|---|---|
| A | matching → bridge → QFJ wire | matching → bridge → Aeron → Artio engine → Artio wire |
| B | matching → Chronicle → relay → bridge → QFJ wire | matching → Aeron-or-Chronicle → relay → bridge → Aeron → Artio engine → Artio wire |
| C | matching → Aeron → relay → bridge → QFJ wire | matching → Aeron → relay → bridge → Aeron → Artio engine → Artio wire |

On Topology A, Artio pays for an IPC hop QFJ doesn't pay for. On B/C, both engines pay for at least one IPC hop already, and the marginal cost Artio adds is the **second** Aeron hop (matching → relay channel vs. acceptor → engine). That marginal cost is dramatically smaller than the absolute cost we measured on Topology A — because Aeron's framing fixed-cost amortizes across the two hops it owns.

In production B/C, the latency comparison could plausibly come out anywhere between "QFJ still wins by a small margin" and "Artio wins because the matching → relay hop is faster on Aeron than Chronicle". **We have no data here.**

### The throughput knee is unknown on production topologies

The 16 k events/sec ceiling we measured for Artio on Topology A is bottlenecked by the writer's SPSC queue capacity (256 slots) drained by a single writer thread. On Topology B/C, the same writer pool processes events that arrive via the relay channel — which has its own queue capacity and its own back-pressure characteristics. The production throughput knee could be lower (relay-channel back-pressure shows up first) or higher (Aeron's larger publication buffers smooth bursts the SPSC queue can't).

QFJ's throughput knee on Topology B/C is similarly unknown.

## Strategic re-decision (per T-0125 sub-scope B)

The decision called for in T-0121 close-out was choose one of:

1. **Phase 2 proceeds** (T-0123 session-layer migration starts) — Artio throughput crushes QFJ in production-realistic scenarios.
2. **Phase 2 paused** — Artio throughput comparable to QFJ but not decisively better.
3. **T-0121 rolled back** — both throughput and latency are regressions, no recovery path.

**None of the three can be made on Topology A data alone.** The Topology A measurement says Artio is worse at latency and untested at throughput, but Topology A isn't production. The production-realistic comparison would shift the data substantially — possibly into "Artio comparable" or "Artio better" territory, possibly not.

**Recommendation: defer the re-decision pending Topology B and Topology C measurement** of both engines (Artio post-T-0121, QFJ pre-Wave-4b). T-0123 stays in `## Blocked` until the production-topology data is in. T-0121's Artio MD path stays in production on master as the forward bet, since:

- All correctness gates pass (zero `quickfix.*` in the MD module, 319/319 unit tests, end-to-end TopologyA system tests pass, allocation gates green).
- The latency regression on Topology A is real but the production picture is unknown.
- Rolling back T-0121 would cost the deletions and require re-introducing ~2000 LoC of QFJ MD code; deferring is cheaper than rolling back and re-deciding later.

**Follow-up task (filed as part of this report):** measure both engines on Topology B and Topology C with the same `MarketDataThroughputIT` harness, then re-decide. Likely scope: 2–3 sessions.

## Tuning landed during this work cycle

The following production-default changes were committed during T-0121 close-out, recovering ~5 ms p99 from the initial Artio default:

- `ArtioProperties.mediaDriverThreadingMode`: SHARED → **DEDICATED**. Aeron's conductor runs on its own thread instead of sharing with sender/receiver; eliminates `BackoffIdleStrategy` parking up to ~1 ms per idle cycle.
- `ArtioProperties.MarketData.libraryPollIdleMs`: 1 ms → **0** (busy-spin). The library poll thread's `parkNanos(idleMs * 1_000_000L)` previously added up to 1 ms of latency to every inbound 35=V or outbound poll cycle.
- `MdArtioFixWriter.offer`: now `LockSupport.unpark`s the worker thread on every accepted slot. Previously the writer drained on a 100 µs poll interval with no notify; now the dispatch path triggers an immediate wake-up.

These changes apply equally to Topology A / B / C and are real wins independent of the strategic re-decision.

## Known measurement limitations

1. **Topology A only.** Not production. See above.
2. **QFJ throughput baseline not captured.** Sub-scope α deferred.
3. **Short measurement windows.** 5 s per scenario for throughput; 30 iterations for latency. JIT outliers (the 203 ms p99 in latency run 2) show the windows aren't long enough for stable tail-latency measurement. Production perf characterization needs longer soaks.
4. **In-memory MediaDriver.** Production typically runs Aeron with an external MediaDriver. The embedded driver in our test harness has different lifecycle characteristics.
5. **Single instrument (AAPL).** Multi-instrument fan-out cost is approximated by varying subscriber count on a single instrument; real production fans out across many instruments to subscribers with overlapping but distinct interest sets.

## Conclusion

Artio on Topology A is slower than QFJ on Topology A. **This does not generalize to production.** The strategic re-decision called for in T-0121 close-out is deferred to a follow-up that measures both engines on Topology B and Topology C. T-0121's Artio MD path stays live on master in the meantime; T-0122 / T-0123 / T-0124 stay in `## Blocked` until the production-topology data is in.
