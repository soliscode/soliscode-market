# Decision 024 — Defer QuickFIX/J → Artio migration pending T-0037 profiling

**Status: SUPERSEDED 2026-05-21 by [ADR 032 — Artio migration](032-artio-migration.md), and RETIRED 2026-06-04 with the close of T-0124 — the QuickFIX/J dependency is removed from all POMs, there are zero `quickfix` references in any `market-*/src`, and no `quickfixj` jars remain in the build. Migration executed via T-0129 (session-layer Spring flip + QFJ coexistence-shim retirement), T-0131 (production zero-`import quickfix` across the five session-layer modules), and T-0124 (dependency + final-artifact removal) — see the *Migration closure (2026-05-28)* section at the end of this file for the executed-state record.**

This ADR is preserved as historical record. The "deferred" decision held from 2026-05-11 through 2026-05-21; the HA-topology re-open trigger (originally promoted to a first-class trigger on 2026-05-12) fired on 2026-05-21 with a committed warm-standby requirement, and the latency tail anchor in `performance-targets.md §4.5` (binary-venue 50–200 µs p99) reinforced the case. See the "Update — 2026-05-21" section at the end of this file and ADR 032 for the migration plan.

The "Defer" decision below documents the reasoning that held during T-0037's findings (latency disproven on QFJ); the analysis of what Artio gives us, what it doesn't solve, and the HA-topology axis all remain accurate and carry forward into ADR 032's planning. Treat this ADR as the **why-we-migrate** record; ADR 032 is the **how-we-migrate** record.


## Decision

The venue's FIX engine is QuickFIX/J (QFJ). Real Logic's [Artio](https://github.com/real-logic/artio) is the obvious alternative: same vendor as Aeron and SBE, single-threaded library model over Aeron transport, allocation-free codecs. A migration has been proposed (informally) on the strength of T-0037's latency-tail symptoms.

This ADR **defers** that migration. The default remains QFJ until one of three re-open triggers fires:

1. **Latency** — T-0037 profiling demonstrates that QFJ-specific causes (thread-per-session context switches, `Session.send` lock contention) are the dominant residual contributor to the p95/p99 tail after the orthogonal causes (Nagle, JIT warmup, Feature 026 coalescing-window timer, Chronicle Queue back-pressure, OS scheduler / CPU affinity) have been investigated and addressed, **and** the latency targets (`p50 ≤ 1 ms, p95 < 3 ms, p99 < 5 ms`) remain unmet on QFJ.

2. **Operational scale** — sustained throughput beyond ~10 000 orders/sec or session counts beyond ~1 000 where QFJ's thread-per-session model becomes a scaling wall.

3. **HA topology** — a committed availability requirement that QFJ cannot meet cleanly: warm-standby failover with no participant reconnect, sub-second failover RTO, or active-active session-layer operation across data centres. QFJ's `FileStore` is single-writer and its `Application` callback model has no session-handoff protocol; the codebase's current "cold restart with log replay" pattern (Feature 014) is the best QFJ can do. Artio's Library/Engine split plus Aeron Archive enables warm standby as a documented topology; Aeron Cluster enables true hot-standby with quorum-replicated session state. See the "HA-topology axis" subsection below.

Until one of those triggers fires, planned features (T-0066 TrailingStop, T-0067 Discretionary, T-0068 OCO, T-0069 Bracket, T-0018 RFS, etc.) continue to land on QFJ.

## Context

### What Artio gives us that QFJ doesn't

1. **Single-threaded library + Aeron transport** instead of QFJ's thread-per-session over Mina. Removes context-switch jitter and the `Session.send` synchronisation lock. *This is the only Artio advantage that directly addresses T-0037.*
2. **Allocation-free FIX codecs** generated from a FIX XML dictionary. Already true for the matching path via SBE; the FIX wire path would also benefit.
3. **Aeron Archive replay** for FIX session recovery (vs. QFJ's `FileStore`). Not currently a need — the codebase uses `MemoryStoreFactory`.
4. **Stack coherence.** Aeron + SBE + Artio is one toolchain. Topology B/C already runs Aeron for matching-layer transport, so adding Artio aligns the FIX layer.

### What Artio does NOT solve

Of the seven hypothesised T-0037 contributors:
- **QFJ context switches** — Artio fixes this.
- **`Session.send` lock contention** — Artio removes this lock by design.
- **TCP NoDelay / Nagle** — orthogonal.
- **JIT compilation tail** — orthogonal.
- **Feature 026 coalescing-window timer** — orthogonal (Feature 026 lives in the matching/MD path).
- **Chronicle Queue tailer back-pressure** — orthogonal.
- **OS scheduler / CPU affinity** — orthogonal.

**Five of seven causes are independent of the FIX engine.** Investigating them first costs days; an Artio migration costs months.

### HA-topology axis

The Artio advantages relevant to **deployment topology** (added 2026-05-12 after the ADR-025 analysis):

| Capability | QFJ + `FileStore` (current) | Artio + Aeron Archive | Artio + Aeron Cluster |
|------------|------------------------------|------------------------|------------------------|
| Cold-restart RTO | seconds (Feature 014 estimate) | sub-second | sub-second |
| Warm-standby failover | **not safely possible** | seconds (Library handoff, no participant reconnect) | sub-second (leader election) |
| Survives single-node failure during failover | requires restart | requires restart of standby pair | yes |
| Participant-visible window on planned deploy | TCP reconnect every time | typically zero | zero |
| Operational complexity | low (one JVM + files) | medium (Aeron MD + Archive process) | high (3+ node quorum) |

QFJ structurally precludes a clean warm-standby topology for three reasons:

1. **`FileStore` is single-writer.** Two JVMs can't safely share the per-session seq-num store; file locking is per-process, NFS-shared file storage produces corruption or silently-wrong locking semantics.
2. **`Application` callback model has no session-handoff protocol.** There is no `application.release(sessionId) → application.acquire(sessionId)` pattern in QFJ; failover means TCP disconnect + reconnect.
3. **Seq-num reconciliation on takeover is brittle.** Without a shared replicated log, the standby's seq-num view diverges from the active's; recovery requires `ResetOnLogon=Y` (forcing every participant to clear state).

   > **Superseded 2026-10-21 by [ADR 043](043-order-entry-session-replication.md) (T-0269)** for the
   > orchestrated topologies on the matching cluster: the active session process journals its
   > sessions to its cold spare (sent messages, sequence numbers, order contexts), the spare's Artio
   > engine logs them through follower sessions, and a failover no longer needs `ResetOnLogon=Y`:
   > participants log on without a reset, their numbers continue, and reports are recovered from the
   > cluster's output stream (`PossResend=Y`, the same `ExecID`).
   >
   > **Changed again 2026-12-03 by [ADR 056](056-gateways-read-state-back.md) (T-0513):** ADR 043's
   > journal and the spare's replay are removed. On a matching cluster a session's numbers do not
   > continue across the loss or restart of its gateway: its next Logon must ask for the reset
   > (`ResetSeqNumFlag=Y`, `MsgSeqNum` 1), and the venue then sends again the reports that the
   > session may lack, from an aggregation replica, with their original `ExecID` and
   > `PossResend=Y`. So a reset is needed again, and no report is lost with it.

Practical effect: today's "cold restart with log replay" pattern (`OrderContextLogWriter` replay + matching event-log catch-up, documented in Feature 014 SL-01..SL-15) is the best HA story QFJ supports. Hot-warm with QFJ is "shared NFS plus accept occasional corruption" or "accept `ResetOnLogon` on every failover" — neither ships to production.

Artio's primitives are designed for warm/hot standby:
- **Aeron Archive** replaces `FileStore`; designed for multi-consumer access and supports replication.
- **Library / Engine split** has a session-handoff protocol — `Library.release(session)` then `Library.acquire(session)` on the standby, no TCP reconnect.
- **Aeron Cluster** integration gives quorum-replicated session state for true hot-standby with no single point of failure.

ADR 025 documents the current single-process session-layer topology and the scale-out path. **If the scale-out path's "session-affinity LB + cross-process kill-switch propagation" path (~2–4 weeks of work) is not enough — i.e., the venue commits to a no-participant-reconnect-on-deploy or sub-second-RTO availability SLA — the right answer is to re-open this ADR and migrate to Artio rather than to engineer that capability on top of QFJ.** None of the other paths (shared NFS, JDBC `MessageStore`, custom replication) get to the topology cleanly.

This is a **distinct** axis from the latency trigger (#1) and the scale trigger (#2) above. The latency case was disproven by T-0037 (deferral strengthened). The scale case can plausibly be addressed without migration up to high rates. **The HA-topology case has no QFJ-only alternative** — that's why it's now a first-class re-open trigger.

### Surface inventory (snapshot at decision time)

- **187 files** import `quickfix.*` across `market-app`, `market-session`, `market-admin`, `market-marketdata`, `market-test-support`, `market-system-tests`. ≈ 40–45 k LoC affected.
- Four `Application`/acceptor implementations: `MarketAcceptor` (OE), `MarketDataFIXAcceptor` (MD), `DropCopyFIXAcceptor` (DC), `AdminFIXHandler` (Admin). Each binds its own TCP port.
- Seven outbound message builders, dominated by `ExecutionReportBuilder`.
- ~660 inbound tag-access call sites, all primitive (`getString`/`getInt`/`getChar`/`getDouble`/`getDecimal`).
- 84 system tests depend on `FixTestClient` (QFJ-`SocketInitiator`-based).
- No `.cfg`/`.ini` files — `SessionSettings` is built programmatically. Persistence is in-memory.

### Realistic migration cost

Big-bang on a branch, single engineer full-time: **~5–6 calendar months**. Two engineers cuts ~25–30%. Breakdown:

| Workstream | Weeks |
|-----------|-------|
| Aeron Media Driver wiring + four Artio engines + dynamic session provider | 2–3 |
| FIX dictionary codegen + custom-tag dictionary | 1 |
| Rewrite four `Application` implementations + message routing | 2–3 |
| Rewrite seven message builders | 1–2 |
| Rewrite ~660 tag-access sites (mechanical, but easy to introduce bugs) | 2 |
| Rewrite `FixTestClient` / `MarketDataTestClient` | 1–2 |
| Verify 84 system tests; chase regressions | 3–4 |
| Performance benchmarking + tuning to realise the latency win | 2 |
| Operational tooling (session inspection, admin commands) | 1–2 |
| Buffer for unknowns | 4 |
| **Total** | **~19–25 weeks** |

## Consequences

### For planned feature work

Features that add FIX-engine surface — TrailingStop (T-0066), Discretionary (T-0067), OCO (T-0068), Bracket (T-0069), RFS (T-0018), and any 35=E `NewOrderList` work — proceed on QFJ. The cost of writing them on QFJ and later porting is bounded: each new feature adds tens of QFJ call sites at most, and the porting is mechanical.

### For T-0037 work

T-0037 should be the next investigation: **profile under JFR before doing anything else**. Specifically:

1. Capture a 10 s JFR with the existing `SustainedThroughputIT` reproducer.
2. Inspect thread-state timeline around the slow orders (`arrivalTimeNs - sendTimeNs > p95`).
3. Capture the compile log (`-XX:+PrintCompilation`) to confirm warmup is sufficient.
4. Audit Nagle (`socket.tcp-no-delay`), Feature 026 flush-interval, Chronicle Queue rotation.

Outcomes:
- If most of the tail is non-QFJ (Nagle, JIT, coalescing), fix in place. Re-measure. The latency target may be met without migration.
- If the dominant residual is QFJ-shaped (cross-thread `LockSupport.park`/`unpark`, `Session.send` monitor contention), re-open this ADR with concrete evidence.

### For operators

No operational change. The venue continues to expose QFJ-based OE / MD / DC / Admin acceptors with the current configuration model.

### For developers

A consistent message in the codebase: **don't write QFJ-specific tricks that would block a future Artio port.** Specifically:
- Avoid relying on `Message.toString()` for debugging in non-test code.
- Avoid leaning on the QFJ `Field` typed-getter overloads if a primitive getter works.
- Keep the `quickfix.*` imports concentrated in the seven builders and four acceptors. The matching layer and `market-api` modules are already annotation- and engine-free; preserve that.

## Rationale

### Why defer rather than commit

The motivation for migration — latency tail — is not yet validated. T-0037's current data point is `p50=1.00 / p95=13.37 / p99=33.08`. Five of the seven hypothesised causes are not QFJ's fault. Doing the cheap investigation first is asymmetric:
- **If profiling reveals non-QFJ causes**: avoid a 6-month migration. Win.
- **If profiling fingers QFJ**: lose ~2 weeks of profiling time before starting the migration. Negligible loss against a 6-month project.

### Why big-bang, not gradual

The "abstraction layer" path — a `FixEngine` SPI that wraps both QFJ and Artio — usually fails one of two ways. Either (a) the abstraction is fat enough to hide both engines' quirks, in which case it papers over Artio's allocation-free codecs (defeating the migration's point), or (b) the abstraction is thin, in which case "migrating" means rewriting code on both sides of the SPI and the SPI is permanent dead weight afterwards.

Strategic substitution ("only migrate OE and MD; leave QFJ for Admin / DC") trades a clear-cut migration for permanent dual-engine operation. The Admin surface is small (one `MessageCracker`); migrating it alongside the others is essentially free relative to the rest of the work. Don't end up with two engines forever to save two weeks now.

### Why these specific re-open triggers

- **`p99 ≤ 5 ms` on QFJ + JFR fingers QFJ-shape**: the migration's primary justification (latency) holds.
- **>10 000 ord/s sustained or >1 000 sessions**: thread-per-session becomes a CPU wall — Artio's single-threaded library is the right tool.

If neither triggers, the cost of running QFJ is bounded and acceptable.

## Related

- T-0037 — latency-tail investigation. **Next step after this ADR.**
- ADR 002 — matching concurrency. The matching layer's allocation-free hot path is independent of the FIX engine; this ADR doesn't touch it.
- ADR 004 — transport and codec. SBE/JCTools/Aeron are already in the stack; adding Artio is incremental from the toolchain perspective, but expensive at the call-site level.

## Update — 2026-05-11 — T-0037 findings

T-0037 landed five-tap per-stage instrumentation (`com.soliscode.market.api.LatencyTaps`) and ran `SustainedThroughputIT` at varying rates. **The dominant cause of the original wide tail was JIT compilation, not QFJ.** Summary:

| Run | Cold p99 | Warm p99 | Cold t5→t6 p99 | Warm t5→t6 p99 |
|-----|----------|----------|---------------|----------------|
| 100/s × 5s | 2.13 ms | 0.98 ms | 1.0 ms | 345 µs |
| 200/s × 2s | 17.48 ms | **0.96 ms** | 11.7 ms | **353 µs** |
| 500/s × 1s | 14.06 ms | **0.88 ms** | 10.6 ms | **322 µs** |

A 5-second warmup phase at 200/s before the measured window collapses the entire latency profile. Every stage drops to single-digit microseconds. **The QFJ wire path is fast** (~150–250 µs per direction post-warmup); the 10 ms cliff at 200/s+ cold was a late C2 compile firing inside the measurement window.

Auxiliary findings:

- TCP_NODELAY explicitly set on both ends — no measurable change (QFJ default was already on).
- `SessionResponsePoller` uses `Thread.onSpinWait()` — not a 10 ms-quantum source.
- The matching layer (`t3→t4` ≈ 15 µs p50, 60 µs p99) is well-tuned; the FIXTranslator (~30 µs p50 warm) is moderate but not the bottleneck.

**Effect on the re-open triggers.** The data **strengthens the deferral**. Of the seven hypothesised T-0037 contributors:

- **JIT compilation tail** — confirmed dominant. Resolved by extending warmup. Now default in `SustainedThroughputIT`.
- All other six contributors — empirically *not* the dominant cause at the rates tested (100/s–500/s).

Trigger (1) "`p99 ≤ 5 ms` unmet on QFJ + JFR fingers QFJ-shape" is **not fired** — p99 is sub-millisecond with warmup at 5× the original test rate, well under the 5 ms target. Trigger (2) "operational scale" (>10 000 ord/s sustained or >1 000 sessions) is unchanged. The migration remains deferred; planned QFJ features continue to land. The bar to re-open the *latency* trigger is now harder to clear (p99 must blow past 5 ms warm, which we couldn't reproduce at 500/s).

`SustainedThroughputIT` updates landed alongside T-0037:
- 5-second warmup phase before measurement (off-able via `-Dmarket.perf.warmup-seconds=0`).
- `P99_THRESHOLD_MS` tightened from 500 ms → 5 ms.
- Five-tap instrumentation via `LatencyTaps` (opt-in via `-Dmarket.perf.latency-taps=true`).

## Update — 2026-05-12 — HA-topology axis added

ADR 025 documented the single-process session-layer topology and the scale-out path. While characterising the session-layer HA model (warm-standby alternatives to today's "cold restart with log replay"), the analysis surfaced an Artio advantage that the original ADR-024 underweighted: **QFJ structurally precludes a clean warm-standby topology** (single-writer `FileStore`, no session-handoff protocol on `Application`, brittle seq-num reconciliation on takeover). Artio's Library/Engine split + Aeron Archive enables warm standby as a documented topology; Aeron Cluster enables hot-standby.

The "HA topology" trigger has been promoted to a first-class third re-open trigger (#3 above) and explained in detail in the "HA-topology axis" subsection in Context. This is **distinct** from the latency and scale triggers:

- The latency case was empirically disproven by T-0037 (deferral strengthened).
- The scale case can plausibly be addressed without migration up to high rates (vertical scaling, session-affinity LB per ADR 025).
- **The HA-topology case has no QFJ-only alternative.** If the venue commits to no-participant-reconnect-on-deploy or sub-second failover RTO, the right answer is to re-open this ADR and migrate, rather than engineer warm-standby capability on top of QFJ.

No current planned task or committed SLA fires this trigger today. Recording the linkage so the next person who picks up the HA question doesn't have to re-derive the analysis.

## Update — 2026-05-21 — Migration activated; this ADR superseded

The HA-topology re-open trigger fired. The latency anchor in `performance-targets.md §4.5` (binary-venue 50–200 µs p99) was concurrently identified as out of reach on QFJ — the dominant residual cost is `Session.send → Message.toString → checksum → socket write` plus per-send `SessionID` allocation, all QFJ-internal. T-0115 (writer-thread shave on QFJ) was filed as a fallback but is now deprioritised pending T-0121's Artio-path validation.

The migration plan lives in [ADR 032 — Artio migration](032-artio-migration.md). Six tasks filed on 2026-05-21:

- **T-0119** (Planned) — ADR + design (this ADR amendment + ADR 032 + `docs/system-design/system/artio-migration.md` + tech-design folder).
- **T-0120** (Blocked on T-0119) — Aeron Media Driver + Artio engine infrastructure scaffolding.
- **T-0121** (Blocked on T-0120) — Market-data layer migration + perf validation. Phase 1 closes here.
- **T-0122** (Blocked on T-0121) — Phase 1 cleanup; retire dead QFJ MD code.
- **T-0123** (Blocked on T-0121 + T-0122) — Session layer migration (OE + Admin + DropCopy together). Phase 2 closes here; HA-topology smoke test is the closure gate.
- **T-0124** (Blocked on T-0123) — Drop QFJ dependency from `pom.xml`; this ADR formally retired.

**Refreshed surface inventory (2026-05-21):**

- **215 files** import `quickfix.*` (up from 187 at the original decision time — feature work landed under the deferred status). ≈ 53 k LoC affected.
- Per-module: `market-system-tests` 109, `market-session` 49, `market-marketdata` 21, `market-perf-tests` 13, `market-test-support` 10, `market-container-tests` 5, `market-admin` 5, `market-api` 2, `market-app` 1.
- 7 outbound message builders unchanged (`ExecutionReportBuilder`, `TradeCaptureReportBuilder`, `OrderMassCancelReportBuilder`, `OrderMassActionReportBuilder`, `NewOrderSingleBuilder`, `OrderCancelRequestBuilder`, `OrderCancelReplaceRequestBuilder`).
- **115 system tests** depend on `FixTestClient` (up from 84 — system-test surface grew).
- **293 inbound tag-access call sites** (refreshed count via primitive `.getString/.getInt/.getChar/.getDouble/.getDecimal/.getUtcTimeStamp` walk over `quickfix.Message`-shaped expressions; the original 660 estimate was inclusive of all FIX-context getters).

The 19–25-week migration estimate in §"Realistic migration cost" remains the working budget. The growth in surface (187→215 files, 84→115 system tests) doesn't materially shift the estimate — the bulk of the work is in the four `Application` rewrites and the FixTestClient rewire, both bounded constants.

**No code changes in this update.** ADR 032 + the supporting design docs are the deliverable; implementation follows in T-0120 onward.

## Update — 2026-05-22 — Path 1 (proceed Phase 2) confirmed empirically; QFJ formally abandoned

T-0125 captured Topology A perf for both engines (Artio 8 ms p99 vs QFJ 3 ms p99 snapshot-rtt) and flagged that Topology A is not production. T-0126 picked up the production-shape measurement on Topology B-Relay (Chronicle Queue) and Topology C (Aeron IPC) for Artio, applied four user-supplied Artio tuning tips during execution, and produced the empirical record below.

**Decision: PROCEED with Phase 2. QFJ is abandoned as the venue's FIX engine.**

This is path 1 of the three T-0126 sub-scope C options (proceed Phase 2 / pause / rollback T-0121). The rollback path is closed; the QFJ MD code retired by T-0121 Wave 4b is not coming back.

### Empirical record — Artio on production-shape topologies

T-0126 sub-scope B Artio numbers, single run on dev hardware, **post-tuning**:

| Topology | snapshot-rtt p99 | subscribe-to-first p99 | push (BookChanged→35=X) p99 |
|---|---|---|---|
| A (reference) | ~8 ms (pre-tuning, from T-0125) | — | — |
| B-Relay (Chronicle) | **3.767 ms** | 2.547 ms | 3.128 ms |
| C (Aeron IPC) | **3.906 ms** | 6.884 ms | 8.393 ms |

Both relay-shape topologies beat the Topology A reference. Topology B-Relay and Topology C are within the same band (~4 ms p99 snapshot-rtt).

The pre-tuning Topology C measurement was 22.173 ms p99 snapshot-rtt; applying `MessageValidationStrategy.none()` on the Artio engine plus the byte[]/int/int encoder swap closed 82% of that gap. The pre-tuning Aeron-vs-Chronicle "gap" was Artio per-message validation, not Aeron channel cost.

### Rationale for path 1

1. **Production targets Topology B/C, not Topology A.** Topology A is the only place QFJ was empirically faster (T-0125: QFJ 3 ms vs Artio 8 ms snapshot-rtt p99). That advantage doesn't translate to production. On the production-shape topologies, post-tuning Artio meets the venue's `p99 < 5 ms` target.
2. **Better tunability.** The −82% Topology C improvement from two configuration changes demonstrates a tuning surface QFJ doesn't have at the codec layer (QFJ's `Session.send` allocates per-call and there's no documented strategy to suppress it). Future perf headroom is greater on Artio.
3. **HA-topology requirement.** Original ADR-024 path-3 trigger: warm-standby + sub-second RTO has no QFJ-only solution. Artio's Library/Engine split + Aeron Archive (T-0123) + Aeron Cluster (longer-term) supplies it.
4. **Stack coherence.** Aeron + SBE + Artio is one toolchain. T-0123's session-layer migration completes that.

### Path 1 implications

- **T-0122** (Phase 1 cleanup: retire dead QFJ MD code) promoted Blocked → Planned. Next-up after T-0126 closure.
- **T-0123** (Migrate session layer — OE + Admin + DropCopy together) promoted Blocked → Planned. HA-topology smoke test is the closure gate. Acceptance criteria carry the post-tuning latency expectations (p99 ≤ 5 ms on Topology B-Relay snapshot-rtt; Topology C within 2× of B-Relay).
- **T-0124** (Drop QFJ dependency + retire this ADR) stays Blocked on T-0123. After T-0124 closes, the `quickfix.*` import count goes from 215 → 0 and this ADR is formally retired (not just superseded).
- **T-0115** (QFJ writer-thread shave) is no longer a fallback. Closed/cancelled as part of T-0126 closure or in the next reconcile pass.

### Conscious limitations of this decision

- **No QFJ relay-shape measurement.** T-0126's original acceptance criterion included "QFJ-B + QFJ-C latency + throughput numbers captured on a sibling branch off `122def2^` with the 279 + 270 spec-compliance fixes cherry-picked." That work was **descoped during T-0126 sub-scope C** based on the strategic-decision reasoning above: production targets relay-shape; Artio meets the targets on relay-shape; HA forces Artio regardless of relay-shape QFJ numbers. Measuring QFJ relay-shape would have confirmed a foregone conclusion. The QFJ-A reference numbers from T-0125 are retained in `perf-report.md` as historical.
- **Rollback path is closed.** T-0121 Wave 4b deleted the QFJ MD acceptor, writer, sink, and `PreEncodedRaw*` family. Recovering them from git would be archaeology + retest, not a config flip. The decision is committed.
- **In-flight regressions exposed during T-0126 are fixed.** T-0121 Wave 4b shipped two pre-existing master breakages (`matchingEventBroker` bean override, missing Artio MD configs in `MarketDataRelayApplication.@Import`) that broke both relay-shape system tests on master. Both fixed in T-0126's branch (commits `206de5c` + `9dff63a`) before any perf number was captured. These regressions should have been caught by T-0121's gates; the "all three topologies" perf-test policy now documented in `build-and-test.md §9` is the durable fix so the next perf-driven decision can't miss the same path.

Following sections (HA-topology axis, scope analysis, etc.) carry forward into ADR 032's planning unchanged.

---

## Migration closure (2026-05-28)

The "why-we-migrate" reasoning above and the "how-we-migrate" plan in ADR 032 have been executed for the order-entry / session layer. This section is the executed-state record this ADR's status line points at.

### Executed work

**T-0129 — session-layer Spring flip + QFJ coexistence-shim retirement** (merged to master in commit `f5c1bc6` on 2026-05-27).
- Spring flip of the OE / DropCopy / RFQ session layer from QuickFIX/J to Artio (slice 4a → 4c, branch `T-0129-slice-4-spring-flip`).
- DropCopy session-identity rework: separate-engine `Session.id()` collision resolved + retain-through-reconnect lifecycle (`DropCopySessionState` → mutable holder; `DropCopyDispatcher` keyed on composite key; `DropCopyConsumerThread` peek-then-poll). TopologyA DropCopy stably 6/6.
- Full retirement of the OE-layer QFJ coexistence shim across two cleanup commits: deleted the orphaned QFJ acceptor cluster (`MarketAcceptor`, `SessionHandler`, `OrderEntryFIXAcceptor`, `DropCopyFIXAcceptor`, `SecurityStatus{Broadcaster,RequestHandler}`, `ForceLogoutIoFilter`, `RfqResponsePoller`, `SessionResponsePoller`, `MembershipAcceptorSessionProvider`, `TradeCaptureReportBuilder`, `OrderMassCancelReportBuilder`) and migrated the three still-wired data-layer beans (`FIXTranslator` → `ArtioFixTranslator`, `ExecutionReportBuilder` → `ArtioExecutionReportBuilder`, `KillSwitchNotifier` removed as vestigial).
- System-test full-suite at the project default (`forkCount=2 reuseForks=true`): **452/481 (94 %)** passing. The 29 residual failures all pass in true isolation — irreducible test-time contention from concurrent Artio stacks across cached Spring contexts. Structural levers measured and exhausted (forkCount sweep, `spring.test.context.cache.maxSize`, SHARED MediaDriver, PollIdle parking). Documented as accepted; the production code is correct.

**T-0131 — production zero-`import quickfix`** (branch `T-0131-zero-qfj-admin-artio`, ongoing — three commits this section covers).
- `market-session/src/main`: removed the dead `CancelOnDisconnectHandler.onDisconnect(int, SessionID)` overload (the Artio acceptor uses the `(int, sender, target)` overload); deleted the orphaned `dialect/QfjMdRequestView` adapter.
- `market-admin/src/main`: discovered the QFJ admin-FIX path was already orphaned at the Spring-bean level (no `@Bean` for `AdminApplication`/`AdminFIXAcceptor`/`AdminFIXHandler` anywhere in production); deleted the cluster + the two tests that exercised it. `ArtioAdminHandler` (26 / 26) remains as the per-session handler.
- Result: **`import quickfix` count in `market-{app,session,admin}/src/main` = 0**. The clean `mvn install` reactor build is green across all 18 modules with 0 Checkstyle violations and ErrorProne + NullAway clean.

### Residual `quickfix.*` (intentionally retained)

- **Test harness** — `market-test-support` 12 + `market-system-tests` 109 files on the QFJ `FixTestClient` / `MarketDataTestClient`. These are QFJ *clients* driving the Artio *server* over the wire; the cross-implementation coverage they provide is valuable in its own right. Migration to Artio-native test clients is tracked under T-0131's harness sub-acceptance.
- **Artio admin acceptor-engine wiring** — `ArtioAdminHandler` is built and tested but not yet bound to an Artio admin `FixEngine`/`FixLibrary`. The QFJ admin acceptor was never wired in production either, so there is no regression; the work is a follow-on inside T-0131 once an admin FIX deployment is committed.
- **`quickfix` Maven dependency** — stays on `market-session`, `market-admin`, `market-test-support` until the items above clear and until **T-0124** (the dedicated dependency-removal task) runs.

### Migration verdict against the three re-open triggers from this ADR

1. **Latency** — production targets relay-shape (Topology B / C). Post-tuning Artio meets `p99 < 5 ms` on both relay-shape topologies (3.767 ms B-Relay, 3.906 ms C — measurements in this ADR's appendix). T-0131's perf-gate run against the T-0037 QFJ baseline is the closing artefact.
2. **Operational scale** — not the binding trigger today; the Library/Engine split and Aeron transport remove the thread-per-session wall and the `Session.send` lock contention that would have hit at scale.
3. **HA topology** — the trigger that fired. The Artio Library/Engine split + Aeron Archive (T-0123 line) is what enables warm-standby with sub-second RTO; the T-0130 HA-topology smoke test is the closure artefact for that axis.

The ADR is closed for the **session layer**. The MD-layer QFJ surface (the test-client MD path and the `QfjMd*` dialect class deleted in T-0131) was always a separate track and isn't governed by this ADR.
