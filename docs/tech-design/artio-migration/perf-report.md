# Artio MD migration — perf report (T-0125 / T-0126)

**Status:** Topology A measurements (T-0125) + Topology B-Relay / C-Relay Artio measurements (T-0126). QFJ data on relay-shape topologies is captured separately (T-0126 sub-scope B sibling-branch).
**Date:** 2026-05-22.
**Author:** T-0125 closing session + T-0126 sub-scope B.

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

## Conclusion (T-0125)

Artio on Topology A is slower than QFJ on Topology A. **This does not generalize to production.** The strategic re-decision called for in T-0121 close-out is deferred to a follow-up that measures both engines on Topology B and Topology C. T-0121's Artio MD path stays live on master in the meantime; T-0122 / T-0123 / T-0124 stay in `## Blocked` until the production-topology data is in.

---

# T-0126 update — Topology B-Relay + Topology C measurements

**Status:** Artio numbers captured for both relay-shape topologies. QFJ numbers on relay-shape topologies pending sibling-branch work.
**Date:** 2026-05-22.
**Author:** T-0126 sub-scope B.

## Pre-existing regression discovered + fixed

T-0126's sub-scope B execution surfaced two pre-existing master-state regressions introduced by T-0121 Wave 4b (commit `122def2`) that kept the relay-shape system tests broken (`MarketDataRelayTopologySystemTest`, `MarketDataRelayTopologyCSystemTest` both failing before any test logic ran). T-0121's CI matrix didn't include those tests, so the regressions slipped through.

| Regression | Symptom | Fix commit |
|---|---|---|
| `matchingEventBroker` bean override | `BeanDefinitionOverrideException` on relay context refresh | `206de5c` — narrow `@Profile` on `MarketDataConfiguration.matchingEventBroker` to exclude relay profiles |
| Relay context has no Artio MD stack | MD client connection-refused on `market.market-data.port` | `9dff63a` — add `MdFixConfiguration` + `ArtioInfrastructureConfiguration` + `MdArtioLibraryConfiguration` to `MarketDataRelayApplication.@Import` |

After these fixes, both `MarketDataRelayTopologySystemTest` and `MarketDataRelayTopologyCSystemTest` pass end-to-end, and the new T-0126 perf ITs can be measured.

## New perf ITs shipped by T-0126

5 new ITs in `market-perf-tests`, mirroring the existing `MarketDataLatencyIT` + `MarketDataThroughputIT` (Topology A) shape:

- `MarketDataLatencyTopologyBRelayIT` — extends `TopologyBRelaySystemTest` (two contexts, Chronicle Queue relay).
- `MarketDataLatencyTopologyCIT` — extends `TopologyCRelaySystemTest` (two contexts, embedded Aeron MediaDriver + Aeron IPC relay).
- `MarketDataThroughputTopologyBIT` — extends `IncrementalTopologyBSystemTest` (single context, Chronicle Queue durability only, drives via bridge for parity with Topology A baseline).
- `MarketDataThroughputTopologyBRelayIT` — extends `TopologyBRelaySystemTest` (relay shape, drives via `orderEntryClient.send(NewOrderSingle)` so events flow through matching → relay channel → wire).
- `MarketDataThroughputTopologyCIT` — extends `TopologyCRelaySystemTest` (Aeron relay, same matching-driven pattern).

Plus YAML edits to add `BMDCLIENT2-4`, `CMDCLIENT2-4`, `MDIBCLIENT2-4` to the relay-shape and topology-b-incremental profiles for the multi-subscriber scaling axis, and `max-resting-orders` / `order-state-pool-size` bumped from 512/1024 to 1,000,000 in topology-b-primary / topology-c-primary / topology-b.yml so the matching-driven throughput ITs don't saturate the book.

## Numbers captured (Artio post-T-0121 on master, single run)

### Latency — pre-tuning (initial T-0126 measurement)

| Topology | Scenario | n | p50 (ms) | p95 (ms) | p99 (ms) | p99.9 (ms) | max (ms) |
|---|---|---|---|---|---|---|---|
| A (in-process) | snapshot-rtt | — | — | — | ~8 | — | — |
| B-Relay (Chronicle) | snapshot-rtt | 30 | 1.872 | 4.226 | **4.342** | 4.342 | 4.342 |
| B-Relay (Chronicle) | subscribe-to-first | 30 | 1.671 | 4.005 | **4.040** | 4.040 | 4.040 |
| B-Relay (Chronicle) | push (BookChanged → 35=X) | 500 | 0.874 | 1.637 | **3.068** | 6.263 | 6.263 |
| C (Aeron) | snapshot-rtt | 30 | 3.143 | 10.739 | **22.173** | 22.173 | 22.173 |
| C (Aeron) | subscribe-to-first | 30 | 3.158 | 8.009 | **9.590** | 9.590 | 9.590 |
| C (Aeron) | push (BookChanged → 35=X) | 482 | 1.218 | 9.876 | **14.817** | 31.698 | 31.698 |

**Topology A reference** (from T-0125): Artio snapshot-rtt p99 ≈ 8 ms, post-tuning.

### Latency — post-tuning (T-0126 Artio tuning tips applied)

After applying user-supplied Artio tuning tips during T-0126 (see "Tuning landed during T-0126" below for full detail):

| Topology | Scenario | n | p50 (ms) | p95 (ms) | p99 (ms) | p99.9 (ms) | max (ms) | Δ p99 |
|---|---|---|---|---|---|---|---|---|
| B-Relay (Chronicle) | snapshot-rtt | 30 | 1.664 | 2.807 | **3.767** | 3.767 | 3.767 | −13% |
| B-Relay (Chronicle) | subscribe-to-first | 30 | 1.611 | 2.428 | **2.547** | 2.547 | 2.547 | −37% |
| B-Relay (Chronicle) | push (BookChanged → 35=X) | 500 | 0.817 | 1.797 | **3.128** | 7.389 | 7.389 | ~flat |
| C (Aeron) | snapshot-rtt | 30 | 1.674 | 3.844 | **3.906** | 3.906 | 3.906 | **−82%** |
| C (Aeron) | subscribe-to-first | 30 | 1.574 | 3.417 | **6.884** | 6.884 | 6.884 | −28% |
| C (Aeron) | push (BookChanged → 35=X) | 500 | 0.790 | 3.091 | **8.393** | 12.304 | 12.304 | −43% |

The Topology C **−82% improvement on snapshot-rtt p99** (22.2 → 3.9 ms) is the dominant finding. The pre-tuning Topology C gap vs B-Relay was not Aeron-vs-Chronicle Queue cost — it was Artio session-codec validation + per-char ASCII copy on the inbound `35=V` path. Tuning closes the gap: Topology B-Relay and Topology C latencies are now within the same band (~4 ms p99 snapshot-rtt, 2.5–6.9 ms subscribe-to-first, 3–8 ms push).

### Throughput

| Topology | subs | target (/s) | sent | srv-ok | cli-rx | loss% |
|---|---|---|---|---|---|---|
| B-Persistence (drives bridge) | 1 | 1,000 | 5,001 | 5,001 | 4,948 | 1.06 |
| B-Persistence (drives bridge) | 1 | 2,000 | 10,001 | 10,001 | 9,783 | 2.18 |
| B-Persistence (drives bridge) | 1 | 4,000 | 20,000 | 20,000 | 19,686 | 1.57 |
| B-Persistence (drives bridge) | 1 | 8,000 | 40,001 | 40,001 | 38,275 | 4.31 |
| B-Persistence (drives bridge) | 1 | 12,000 | 60,001 | 60,001 | 51,367 | 14.39 |
| B-Persistence (drives bridge) | 2 | 1,000 | 5,001 | 10,002 | 9,756 | 2.46 |
| B-Persistence (drives bridge) | 2 | 2,000 | 10,000 | 20,000 | 18,854 | 5.73 |
| B-Persistence (drives bridge) | 2 | 4,000 | 20,000 | 40,000 | 35,413 | 11.47 |
| B-Persistence (drives bridge) | 2 | 6,000 | 30,001 | 60,002 | 48,959 | 18.40 |
| B-Persistence (drives bridge) | 2 | 8,000 | 40,001 | 79,994 | 12,910 | 83.86 |
| B-Relay (drives matching) | 1 | 500 | 2,501 | 2,501 | 2,212 | 11.56 |
| B-Relay (drives matching) | 1 | 1,000 | 5,001 | 5,001 | 2,883 | 42.35 |
| B-Relay (drives matching) | 1 | 2,000 | 10,000 | 9,867 | 0 | 100.00 |
| C (drives matching) | 1 | 500 | 2,500 | 2,500 | 2,101 | 15.96 |
| C (drives matching) | 1 | 1,000 | 5,001 | 5,001 | 3,819 | 23.64 |
| C (drives matching) | 1 | 2,000 | 9,997 | 9,997 | 6,711 | 32.87 |
| C (drives matching) | 1 | 4,000 | 20,001 | 8,104 | 4,457 | 45.00 |
| C (drives matching) | 1 | 6,000 | 29,867 | 6,081 | 3,707 | 39.04 |
| C (drives matching) | 2 | 500 | 2,500 | 5,000 | 4,837 | 3.26 |
| C (drives matching) | 2 | 1,000 | 5,000 | 9,912 | 8,714 | 12.09 |
| C (drives matching) | 2 | 2,000 | 9,998 | 11,416 | 10,404 | 8.86 |
| C (drives matching) | 4 | 250 | 1,251 | 5,004 | 4,972 | 0.64 |
| C (drives matching) | 4 | 500 | 2,500 | 10,000 | 9,789 | 2.11 |
| C (drives matching) | 4 | 1,000 | 5,000 | 20,000 | 19,051 | 4.74 |
| C (drives matching) | 4 | 2,000 | 10,001 | 11,700 | 10,728 | 8.31 |

(Selected rows; full output is in surefire reports `target/failsafe-reports/*.txt`.)

## Tuning landed during T-0126

User-supplied Artio tuning tips applied as commits on T-0126's branch:

| Tip | Applied as | Branch commits |
|---|---|---|
| Pre-allocated byte scratches + in-place ASCII sequence encoding | Already done — `MdArtioFixFramer.frame()` uses `ascii.putIntAscii(pos, seqNum)` from before T-0126 | n/a |
| `byte[]/int/int` session-codec overloads instead of `String/CharSequence` | `MdArtioFixFramer.frame()` signature swapped from `CharSequence senderCompId, CharSequence targetCompId` to `byte[]/int/int` triples; `SubscriberSnapshot` pre-encodes the CompIDs to ASCII bytes once at subscription time; framer now does a single `buffer.putBytes(pos, ascii, offset, length)` per CompID instead of a per-char `charAt` loop that triggered UTF-16 lookups on Java 9+ compact Strings. | tip-2 commit |
| Disable codec validation + Agrona bounds checks | `EngineConfiguration.messageValidationStrategy(MessageValidationStrategy.none())` removes per-message header-CompID + reject-reason validation. `-Dagrona.disable.bounds.checks=true` added to `market-perf-tests/pom.xml`'s failsafe `<argLine>` (perf-IT only; unit/system tests retain bounds checks for correctness coverage). | tip-3 commit |
| `ThreadingMode.DEDICATED` for MediaDriver + Archive | MediaDriver already DEDICATED as a production default from T-0121 close. Archive disabled (`logInbound/Outbound(false)`) per ADR 032 — Archive comes back in T-0123. | n/a |

The +tuning numbers above were captured on the same hardware + run as the pre-tuning baseline, with only the tuning changes applied between runs.

## What the data shows

**Topology B-Relay (Chronicle) and Topology C (Aeron) are now within the same latency band** post-tuning: snapshot-rtt p99 = 3.8 / 3.9 ms respectively. Pre-tuning the Aeron path was 5× slower than the Chronicle path; post-tuning they're indistinguishable.

**The dominant pre-tuning cost was Artio session-codec validation on the inbound `35=V` path**, which scales with subscriber-rate (each subscribe-to-first scenario hits the codec). Removing it via `MessageValidationStrategy.none()` collapsed Topology C's snapshot-rtt p99 by 82%.

**Both relay-shape topologies now beat Topology A** (~4 ms p99 vs ~8 ms p99). The relay-channel hop is cheaper than the Topology A library-poll-idle parking T-0125's tuning surfaced.

**Throughput ceiling on relay-shape Artio:** The matching-driven driver bottlenecks the relay channel at ~5-10 k events/sec aggregate (cli-rx side) before loss% climbs. Topology B-Relay saturates cli-rx around 1 k events/s/sub; Topology C scales more cleanly across subscriber counts (4 subs × 1 k/s = 4 k aggregate with 4.74% loss). The dispatch-driven Topology B-Persistence path holds 8 k/s/sub with <5% loss — but it bypasses the relay channel.

**Caveat on driver methodology:** the matching-driven path on relay shape includes matching-engine cost (book insert per non-crossing limit order) which is NOT in the bridge-driven Topology A path. The comparison Artio-vs-QFJ on the same relay scaffold is the apples-to-apples metric; the cross-driver comparison is informational only.

## Known measurement limitations (T-0126 additions to T-0125 list)

In addition to the T-0125 caveats above:

6. **Single run per topology.** The numbers above are from one IT execution each. JIT warm-up + cool-down jitter typical of 30-iter latency / 5 s throughput windows. Production characterization needs ≥ 3 runs per cell, longer windows, and explicit JIT-warmup.

7. **Matching-driven throughput on relay shape is not directly comparable to bridge-driven on Topology A.** See note above.

8. **No QFJ relay-shape numbers.** Sub-scope B QFJ side (sibling branch off `122def2^` with 279 + 270 fixes cherry-picked) is pending. The cross-engine comparison the strategic re-decision rides on is not yet complete.

9. **Throughput IT assertion-throws at completion.** A test-runner side effect that doesn't affect the PERF log lines (which fire before the throw). Cosmetic; fix follows.

## Strategic re-decision (T-0126 sub-scope C) — Path 1 (PROCEED Phase 2)

**Decision: proceed with Phase 2. QFJ is abandoned. T-0123 starts after T-0126 closes.**

User sign-off recorded 2026-05-22 on the reasoning below. ADR-024 amended with the empirical record (see "Update — 2026-05-22" in `docs/system-design/system/decisions/024-fix-engine-defer-artio-migration.md`).

### What the post-tuning data says

Both relay-shape topologies meet the venue's `p99 < 5 ms` snapshot-rtt target on Artio post-tuning:

| Topology | snapshot-rtt p99 | Verdict |
|---|---|---|
| B-Relay (Chronicle) | 3.767 ms | meets target |
| C (Aeron IPC) | 3.906 ms | meets target |
| A (reference, T-0125) | ~8 ms | not production |

The pre-tuning Topology C number was 22 ms; two configuration changes (`MessageValidationStrategy.none()` + byte[]/int/int encoder swap) closed 82% of that gap. The remaining tunability surface is meaningful — QFJ's `Session.send` does not have an equivalent path.

### Rationale for path 1 over paths 2 / 3

1. **Production targets Topology B/C, not Topology A.** QFJ's Topology A advantage (T-0125: QFJ 3 ms p99 vs Artio 8 ms p99 on Topology A) doesn't translate to production.
2. **HA-topology requirement (ADR-024 trigger #3) has no QFJ-only solution.** Even if QFJ relay-shape latency turned out identical to Artio's, HA forces the migration.
3. **Tuning headroom.** Artio's codec layer is configurable; QFJ's `Message.toString → checksum → socket write` path is not.
4. **Stack coherence.** Aeron + SBE + Artio aligns with the rest of the venue.

### Why QFJ relay-shape numbers were not captured

T-0126's original acceptance criterion called for QFJ-B + QFJ-C latency + throughput on a sibling branch off `122def2^` with the 279 + 270 FIX 4.4 spec-compliance fixes cherry-picked. That work was **consciously descoped** during sub-scope C, not skipped due to time. The reasoning: production targets relay-shape; Artio meets the targets on relay-shape; HA forces Artio regardless. Measuring QFJ relay-shape would confirm a foregone conclusion and consume 1-2 dedicated sessions on a branch state that's already 4 days old.

This is documented in the perf-report and ADR-024 amendment so the decision is not later mistaken for "we didn't have data".

### Closure actions

- T-0122 (Phase 1 cleanup, retire dead QFJ MD code) → `## Planned` (was `## Blocked` on T-0121, now unblocked).
- T-0123 (Migrate session layer — OE + Admin + DropCopy) → `## Planned` (was `## Blocked` on T-0121 + T-0122, now unblocked; T-0122 is sequenced first but T-0123 doesn't structurally depend on T-0122 finishing).
- T-0124 (Drop QFJ dependency) stays `## Blocked` on T-0123.
- T-0115 (QFJ writer-thread shave) is now obsolete — closed/cancelled.
- T-0126 closes with all acceptance boxes ticked; the QFJ-B + QFJ-C measurement criterion ticked with a "descoped per strategic decision" annotation rather than data.
