# BOARD

Next task ID: T-0140
Reconcile history: see [BOARD-CHANGELOG.md](BOARD-CHANGELOG.md)

Outstanding tasks for the market trading platform. Each task is one heading block — column membership (Planned / In Progress / Blocked / Done) is determined by which `##` heading a task appears under, not by a status field.

**Tooling one-liners**

```bash
# All tasks touching a component
grep -B2 "C-MATCH" BOARD.md | grep "^### T-"

# What is blocked and on whom
awk '/^## Blocked/,/^## Done/' BOARD.md | grep -E "^### T-|blocked-by:"

# Critical-path work in flight
awk '/^## In Progress/,/^## Blocked/' BOARD.md | grep -E "^### T-|tags:"
```

Completed feature history is in git log and [`docs/tech-design/features/`](docs/tech-design/features/).

---

## In Progress

---

### T-0139 System-test parallelism + Artio/Aeron harness session/driver lifecycle hardening

id: T-0139
feature: none (cross-cutting test infrastructure)
component: C-TEST
tags: test-infra, system-tests, artio, aeron, flakiness, parallelism, split-from-t-0129
blocked-by: []
created: 2026-06-04
updated: 2026-06-04

**Origin.** Split from T-0129 on 2026-06-04. T-0129's production migration is complete and the system tests are **100% green per-class in isolation**, but no automated *full-suite* fork config is reliably green — each hits a distinct Artio/Aeron harness lifecycle wall (evidence from the 2026-06-04 runs):

- `forkCount=2 reuseForks=true` (current default): ~70 failures — within-JVM Artio MD session leak across cached-context bucket transitions (`DUPLICATE_SESSION` on shared CompID `ARTIOCMDCLIENT1`) + CPU-contention timing (`AssertionError` / `Timed out`, events past the 20s window from ~10 accumulated poller-spinning contexts/fork).
- `forkCount=2 reuseForks=false` + rerun: 22 errors — `DUPLICATE_SESSION` recurs as a *cross-fork* collision (two concurrent fresh-JVM TopologyC classes share CompID `ARTIOCMDCLIENT1`).
- `forkCount=1 reuseForks=false`: **hangs for hours** — MediaDriver liveness race when relaunching the embedded driver per sequential JVM (exactly the failure mode the T-0053 comment in `market-system-tests/pom.xml` documents).

Prior partial fixes already landed (do not redo): T-0047/T-0053 shared-bundle + MediaDriver-per-JVM, T-0063 per-fork port sub-ranges, PollIdle park strategy, and (T-0129, commit `8012d5c`) `ArtioMarketDataTestClient` clean-logout-await + transient-logon retry (fixes the `Disconnected`-race and the leak under moderate load).

**Progress 2026-06-04 (branch `T-0139-member-id-lease-pool`, off master `9828d00`). Pool workstream DONE + proven at full-suite scale; contention tail remains.** Commits: `e4d8c16` (pool core), `9a30b40` (TopologyC MD wired), `7ec3f71` (monotonic pivot + harness fresh-CompID retry + OE wired), `ea6e495` (generalized to all base classes via shared helper).
- **`MemberIdLeasePool`** (`market-test-support/.../test/MemberIdLeasePool.java`) — **monotonic-unique per fork** (off `surefire.forkNumber`), OE/MD/DC role sub-streams. Pivoted from recycle+cooldown to monotonic after validation showed recycling still produced residual `DUPLICATE_SESSION` (a recycled CompID's prior engine/Aeron session lingers across shared-MediaDriver context reboots). Runtime registration removes any need for a bounded set, so never reusing makes same-CompID collisions structurally impossible. `release()` is a no-op. Unit-tested 4/4 (`MemberIdLeasePoolTest`).
- **`PooledArtioClientSupport`** (new) — shared `startMdClient` / `startOeClient` / `registerOeSession`. **Harness-level retry with a FRESH leased CompID** (12 attempts, 400ms backoff) on transient logon failure; the clients do a single internal attempt (`ArtioMarketDataTestClient.setMaxStartAttempts(1)`). A same-CompID retry after a "Disconnected before session active" first attempt collides with its own half-created engine session — hence fresh-CompID retry. **OE** CompIDs are registered at runtime via `MembershipService.addSession` (firm 1, re-applied per context incarnation); **MD** needs no registration (the relay MD engine runs `MessageValidationStrategy.none()` + no auth strategy → accepts any CompID).
- **All four base classes wired** through the helper: `TopologyASystemTest` (MARKET), `IncrementalTopologyASystemTest` (IMARKET), `TopologyBSystemTest` (TBMARKET), `TopologyCRelaySystemTest` (CMARKET). Each `@BeforeEach` threads the `ConfigurableApplicationContext` for OE registration.
- **Full-suite measurement (default `fc2 reuseForks=true`): 484 tests, 75 → 20 failing.** The entire session-collision class is **eliminated**: `DUPLICATE_SESSION` 50→**0**, `Disconnected before session active` 7→**0**, client IOOB 2→**0**. The residual **20 are the CPU-contention timing tail** (12 `AssertionError` + 4–8 `Timed out waiting for ExecReport`/window) — independent of CompIDs.

**Remaining (next session):** (1) **Contention fix — Direction A** (the 20 timing failures): reduce accumulated poller CPU under `reuseForks=true` — cap the Spring test-context cache and/or park idle pollers in non-active cached contexts. *Tune carefully:* a naive `spring.test.context.cache.maxSize=3` previously *added* failures via eviction churn (T-0129 finding), so prefer idle-poller suppression. (2) **Bounded `rerunFailingTestsCount`** backstop for any residual flaky timing. (3) **`additional*`/`fresh*` ad-hoc client helpers** still use explicit YAML CompIDs (they pass today; pool them for cross-fork robustness — lower priority). (4) **Doc** the supported CI invocation + execution model in `docs/tech-design`. (5) Full-suite re-run to reliably-green, then close T-0139.

**Design — agreed 2026-06-04 (discussion before start).** Keep the fast warm-fork model (`reuseForks=true`); fix the two failure classes as follows.

*(1) Member-ID lease pool — kills the `DUPLICATE_SESSION` / `Disconnected` class (~57/75).* Root cause: tests reuse a fixed CompID (`ARTIOCMDCLIENT1` etc.) so a re-logon races the prior, not-yet-reaped session — both within a JVM (cached-context bucket transition) and across concurrent forks. Build a harness mechanism that **leases unique member CompIDs from a bounded, pre-registered pool**:
- **Per-fork partition** — each fork owns a disjoint ID sub-range keyed off `surefire.forkNumber` (reuse the T-0063 port-sub-range mechanism); no cross-process coordinator needed. Pool sized per fork (≥ peak concurrent live sessions/fork + headroom for `additional*Client`s; ~16/fork start).
- **Role-split** — distinct OE (ORDER_ENTRY) and MD (MARKET_DATA) sub-pools; a test typically holds one of each.
- **Bounded + recycled** (the venue accepts only a registered set, so unbounded unique IDs are not an option). **V1: register the pool CompIDs in the topology YAMLs** — topology-agnostic sender naming (e.g. `POOLOE-f{fork}-{nn}` / `POOLMD-f{fork}-{nn}`) added to every `application-topology-*.yml` against that profile's target + role. (V2, later: expand the admin service with **member CRUD** so tests register/deregister members dynamically and the YAML registration goes away.)
- **Lease lifecycle** — acquire per **test class** (`@BeforeAll`); **auto-return** on `@AfterAll` via a JUnit extension / `AutoCloseable` handle (never a manual return — a failing test must not leak its ID). **Return = clean-logout-await** (already in `ArtioMarketDataTestClient.stop()`, T-0129) **+ a short cooldown timer** before the ID re-enters circulation, so a recycled ID's prior session is fully closed first. The T-0129 transient-logon retry stays as a backstop.

*(2) CPU-contention timing tail — kills the `AssertionError`/`Timed out` class (~15/75).* Under `reuseForks=true` each fork accumulates ~10 cached Spring contexts, each spinning matching/outbound/MD/book-change/RFQ poller threads → oversubscribes the CPUs → events miss the 20 s window. Fix by **reducing accumulated poller CPU**: cap the Spring test-context cache and/or shut down (park hard) idle pollers in non-active cached contexts. Tune carefully — a naive `spring.test.context.cache.maxSize=3` previously *added* failures via eviction churn (T-0129 finding); prefer idle-poller suppression over aggressive eviction.

**Scope**

- Member-ID lease-pool harness (per-fork partition, role-split, JUnit-extension auto-return, clean-close + cooldown); wire `TopologyA/B/CRelaySystemTest` client creation through it.
- Register the V1 pool CompIDs across the ~15 `application-topology-*.yml` profiles (OE + MD, per-fork sub-ranges).
- Contention fix under `reuseForks=true` (idle-poller suppression / bounded context cache), measured against the eviction-churn pitfall.
- Re-measure the full suite; document the supported CI invocation + execution model in `docs/tech-design`.
- (Explicitly deferred to a V2 follow-up: admin-service member CRUD for dynamic pool registration.)

**Acceptance**

- [ ] Member-ID lease pool implemented (per-fork partition, role-split, auto-return on teardown, clean-close + cooldown before reuse); all system-test client creation goes through it.
- [ ] V1 pool CompIDs registered across the topology YAML profiles.
- [ ] `DUPLICATE_SESSION` / `Disconnected before session active` eliminated at the default `reuseForks=true` fork config.
- [ ] CPU-contention timing failures (`AssertionError` / `Timed out` past the await window) eliminated or reduced to a bounded flaky-rerun under `reuseForks=true`.
- [ ] A documented full-suite invocation runs reliably green (at most a bounded `rerunFailingTestsCount`); supported execution model written up in tech-design.
- [ ] No multi-hour hangs. Full reactor `mvn install` + `mvn test` green.

**Estimate**

Medium-large; deep test-infra work (the product is correct — this is purely harness lifecycle under parallelism).

**Related**

- T-0129 (delivered the migration + the per-class-green suite + the partial MD-client fix this task builds on).
- T-0053 / T-0047 / T-0063 (prior parallelism work, documented in `market-system-tests/pom.xml`).

---

---

### T-0018 RFS (Request for Stream) market model — design and feature definition

id: T-0018
feature: none (new feature, number TBD in design)
component: C-RFQ, C-SESSION, C-APP
tags: rfs, design, fx, structured-products
blocked-by: []
created: 2026-04-29
updated: 2026-04-29

The platform currently supports two execution models: CLOB (continuous limit order book) and RFQ (discrete request-for-quote with a timed dealer window). Neither fits markets that operate on a **Request for Stream (RFS)** model — such as FX spot, FX forwards, structured options, and certain fixed-income instruments — where a requester establishes a live streaming relationship with one or more liquidity providers and may execute against continuously refreshed prices at any time during the stream's lifetime.

RFS is fundamentally different from the existing RFQ in ways that affect every layer:
- **RFQ**: one request → dealers submit a single quote each within a timed window → requester picks one → stream ends
- **RFS**: one request → invited dealers continuously stream refreshed bid/offer prices → requester may hit at any moment → stream persists until expiry, cancellation, or full fill

This task requires requirements discovery and full design work before any implementation. The scope of the design phase includes determining which specific market types are in scope, the FIX protocol sequences that model the workflow, what new engine and infrastructure components are required, and how they integrate with existing layers.

**Market types to scope in design**

- **FX spot / forwards**: bilateral streaming prices from one or more banks for a given notional and currency pair; requester hits the best available rate; covers both competitive (multi-LP) and single-LP modes
- **Structured options**: requester describes a payoff (potentially multi-leg); dealers stream indicative and/or firm prices; execution triggers an OTC trade record
- **Other candidates** (to be assessed in requirements): interest rate swaps, credit derivatives, FX NDFs, commodity swaps

The design must determine which market types share enough mechanics to be served by a common RFS engine vs. which require distinct engine variants.

**Key differences from existing RFQ that must be resolved in design**

| Dimension | Existing RFQ | RFS |
|-----------|-------------|-----|
| Quote lifecycle | Single quote per dealer per request | Continuous stream of refreshed quotes |
| Window model | Timed window; quotes collected, then presented | No window; quotes available immediately and updated on each refresh |
| Execution timing | Requester chooses after window closes | Requester may hit at any time; race with LP quote refresh |
| Quote staleness | N/A (quotes live until window closes) | Stale quotes (not refreshed within TTL) must be marked untradeable |
| Partial execution | Not supported in current design | LP may stream against partial remaining notional |
| Instrument definition | Static instrument ID from config | FX/structured markets often use dynamically-specified instruments (currency pair + tenor + strike); not in `InstrumentRegistry` |
| Participant role | Requester vs. Dealer (FIX port B for RFQ) | Same roles, but LP/dealer connectivity model differs (high-frequency refresh rate) |
| Market data | Quote prices are private to requester | Mid/reference prices may be published; streaming quotes are never public |

**FIX protocol design questions**

FIX 4.4 has partial RFS support. The design must choose and specify the complete message sequence:

- `QuoteRequest (35=R)` with `SubscriptionReqType=1` (Snapshot+Updates) is the natural request message but its interaction with the existing `QuoteRequest` RFQ path must be clearly separated — `SubscriptionReqType` vs. a new `TradingMode` on the instrument, or a separate port
- `Quote (35=S)` streaming from dealer to venue and venue to requester — refresh cadence, TTL, and `QuoteCondition` fields for firm vs. indicative
- Execution: hitting a streaming quote may use `QuoteResponse (35=AJ)` with `QuoteRespType=1 (Hit/Lift)` or `NewOrderSingle (35=D)` referencing a `QuoteID`; the choice affects fill confirmation semantics
- LP quote rejection / cover check: if an LP's quote has moved between the hit and its processing, the LP may reject; the venue must handle the "deal blown" case and notify the requester
- Stream termination: `QuoteCancel (35=Z)` from requester; expiry; LP withdrawal

**Engine design questions**

- Should `RfsEngine` be a new engine within `market-rfq`, an extension of `RfqEngine`, or a separate `market-rfs` module? The existing `RfqProcessor` pool pattern (fixed-size pool, one processor per active RFQ) may apply but the per-stream state machine is substantially different.
- For structured options with dynamically-defined payoffs, the instrument identity is not a static ID — it is the payoff description itself. The `InstrumentRegistry` and routing layer must accommodate ad-hoc instrument specs or the engine must handle them specially.
- Quote refresh at FX rates (tens of updates per second per LP, thousands of active streams) creates throughput demands that the current RFQ message path (sequenced through the command log) may not satisfy. The design must decide whether RFS quote updates are sequenced and durable or handled in a separate lower-latency path, and what the HA implications are.
- LP connectivity: LPs streaming at high frequency may need a dedicated FIX port or a different transport (e.g., a dedicated LP feed port separate from the requester-facing port) to avoid HOL blocking between slow requesters and fast-refreshing LPs.

**Integration questions**

- How does an RFS trade price interact with `LastTradePriceCache` and CLOB stop-order triggers? (The existing RFQ already isolates its fills — Rule RF-TM. RFS should follow the same principle.)
- Does an RFS stream for an instrument that also has a CLOB book share the same `InstrumentProcessor`, or is the RFS engine fully decoupled from the CLOB engine?
- Admin API: stream inspection, LP quote monitoring, force-cancel stream, LP suspension.
- Drop copy: RFS fills must appear in the drop-copy feed.
- Audit trail: streaming quote events and execution records must be auditable.

**Design deliverables**

- `docs/system-design/features/NNN-rfs-engine/requirements.md` — market types in scope, participant roles, stream lifecycle state machine, FIX message sequence, quote staleness model, execution semantics (optimistic vs. deterministic fill), partial-fill behaviour, HA requirements, acceptance criteria
- `docs/system-design/features/NNN-rfs-engine/design.md` — engine architecture, LP quote routing, stream registry, quote TTL management, execution path, cover-check handling, dynamic instrument support, market-data isolation, integration with session/admin/drop-copy/audit layers
- `docs/tech-design/features/NNN-rfs-engine.md` — Java class design: `RfsEngine` or `RfsProcessor` pool, `StreamRegistry`, `LpQuoteStore`, changes to `SessionDispatcher` and FIX acceptor wiring, new FIX message handlers, `InstrumentRegistry` extension for ad-hoc payoffs, config schema

- [ ] Produce requirements.md: determine in-scope market types; specify stream lifecycle state machine; select and document FIX message sequence; define quote staleness, partial-fill, and cover-check semantics; enumerate all acceptance criteria
- [ ] Produce design.md: engine architecture choice (new module vs. extend market-rfq); LP connectivity model; dynamic instrument handling; quote throughput and HA strategy; integration contracts with all affected layers
- [ ] Produce tech design: Java class design, module boundaries, config schema, FIX handler additions
- [ ] Design review: confirm FIX message sequence is unambiguous and separable from existing RFQ path
- [ ] Design review: confirm quote-refresh throughput approach meets low-latency requirements without compromising sequencer durability guarantees

---

### T-0017 Sparse instrument universe — on-demand engine pool and distributed assignment

id: T-0017
feature: none
component: C-MATCH, C-SESSION, C-APP
tags: scalability, design
blocked-by: []
created: 2026-04-29
updated: 2026-04-29

The current design eagerly creates one `InstrumentProcessor` (and one pinned matching thread) per configured instrument at startup. Thread count grows linearly with instrument count (`N_instruments + constant overhead`), and all book/pool state is pre-allocated regardless of trading activity. This is untenable for markets with large instrument universes (thousands to tens of thousands of listings) where only a small fraction trade at any given time.

This task requires new system and tech design before any implementation. All acceptance criteria below are design deliverables.

**Problem statement**

- Startup with 10 000 instruments is impractical: thread-per-instrument creates scheduling pressure and exhausts stack memory.
- Memory for pre-allocated order book data structures (order pool, stop list, delta buffers, depth cache entries) is wasted on idle instruments.
- Static routing (`instrumentId % shardCount` or explicit `shard-id` in config) is fixed at boot and cannot adapt as instruments activate/deactivate.
- Multi-process deployments (Topology D/E with multiple matching engine processes) need a coordination protocol to ensure an instrument is handled by exactly one process at a time, and that the session layer routes orders to the right process.

**Proposed model (to be validated by design)**

1. **Warm engine pool**: a fixed-size pool of fully-initialised but unassigned `InstrumentProcessor` instances — order book allocated, thread started, in a blocking-wait state. Pool size is a deployment parameter (`market.matching.engine-pool-size`). First-order arrival for an idle instrument claims a slot from the pool; if the pool is exhausted, the incoming order is queued or rejected per configured overflow policy.

2. **Assignment registry**: a durable, consistent store mapping `instrumentId → (matchingProcessId, processorSlot)`. In single-process deployments (Topology A/B) this is in-memory with snapshot persistence. In multi-process deployments (Topology C+) this requires a distributed store (etcd, or a purpose-built leader-coordinated registry) to prevent two processes from simultaneously claiming the same instrument.

3. **Claim protocol**: when a process receives an order for an unassigned instrument it attempts a compare-and-swap claim in the assignment registry. If the claim succeeds it dequeues a warm engine, binds the instrument to it, and resumes order processing. If another process won the race the order is forwarded (or the session layer's routing table is updated to redirect future orders).

4. **Routing table propagation**: the session/order-entry layer maintains a routing table keyed on `instrumentId`. When an assignment is created or migrated, the change is broadcast (via `AdminBroadcastChannel` or a dedicated instrument-routing channel) so all session-layer instances update their routing without restart.

5. **Idle eviction**: an instrument that has received no orders for a configurable quiet period (`market.matching.engine-idle-evict-seconds`) is considered inactive. Its engine snapshots state (open orders, stop list), releases the warm-pool slot back, and the assignment registry entry is cleared. If open orders exist, eviction is deferred until the book is empty (or an explicit drain-and-evict admin command is issued).

6. **Pool overflow**: when the pool is exhausted and a new instrument activates, the configured overflow policy applies: `REJECT` (return FIX `BusinessMessageReject` to the submitter), `QUEUE` (hold the order until a slot frees), or `EVICT_OLDEST_IDLE` (forcibly evict the longest-idle active engine, snapshot its state, and claim its slot).

**Key design questions to resolve**

- What constitutes "warm" state, and what is the minimum initialisation cost to bind an instrument to a warm engine (vs. cold-start)?
- How does the assignment registry behave across process restarts — does a restarting process reclaim its previous assignments, or does it start fresh?
- How is the routing table kept consistent between session-layer instances during the claim race window?
- Does idle eviction interact with stop-order triggers or GTD expiry that may arrive after the instrument is considered idle?
- What are the SLA implications of the first-order latency when claiming from a warm pool vs. the current eager-allocation path?

**Design scope**

- `docs/system-design/features/NNN-sparse-instruments/requirements.md` — domain model, capacity model, failure modes, acceptance criteria
- `docs/system-design/features/NNN-sparse-instruments/design.md` — assignment registry contract, claim protocol, routing propagation, eviction lifecycle state machine, overflow policies
- `docs/tech-design/features/NNN-sparse-instruments.md` — Java class design: `EnginePool`, `InstrumentAssignmentRegistry`, `AssignmentClaim`, changes to `MdSbeInstrumentRouter`, `SessionDispatcher`, `AdminBroadcastChannel` usage, config schema additions

Implementation is a follow-on task, blocked on completed and reviewed design documents.

- [ ] Produce `requirements.md`: capacity model, failure modes, acceptance criteria, topology matrix (A/B/C/D)
- [ ] Produce `design.md`: assignment registry contract, claim protocol (CAS semantics), routing propagation mechanism, eviction state machine, overflow policies
- [ ] Produce tech design: `EnginePool`, `InstrumentAssignmentRegistry`, `AssignmentClaim` Java class designs; changes to `MdSbeInstrumentRouter` and `SessionDispatcher`; config schema (`engine-pool-size`, `engine-idle-evict-seconds`, overflow policy)
- [ ] Design review: confirm the claim protocol is race-free under concurrent first-order arrival from multiple session-layer instances
- [ ] Design review: confirm eviction is safe in the presence of in-flight commands already sequenced but not yet applied

---

## Planned

---

### T-0137 Session-layer warm-standby Path-B — Aeron Archive replication + Library/Engine virtual-IP handoff (zero participant reconnect)

id: T-0137
feature: none (cross-cutting infrastructure)
component: C-SESSION, C-APP
tags: artio, fix-engine, ha-topology, warm-standby, aeron-archive, virtual-ip, zero-reconnect, path-b, adr-032, split-from-t-0130
blocked-by: []
created: 2026-06-03
updated: 2026-06-03

**Origin.** Split off from T-0130 on 2026-06-03 by user direction. T-0130 delivers the *smoke-test + RTO measurement* on the existing Topology-C HA infrastructure (matching warm-standby via etcd lease + session fast-restart). This task captures the **full Path-B session-layer warm-standby** described in ADR 032 Q3 / ADR 024's HA-topology axis — the architecturally richer "zero participant reconnect" design that T-0130's pragmatic path does not build. File it Planned; promote/schedule after T-0130 establishes the empirical RTO baseline (T-0130's numbers tell us how much Path-B actually buys over fast-restart, and whether the sub-second bar already holds without it).

**Design intent (ADR 032 Q3 "Path B", ADR 024 HA-topology axis).**

- The active node runs the Artio `FixEngine`; the standby runs an Artio `FixLibrary` client that consumes session state (FIX inbound/outbound sequence numbers, participant connection metadata, pending outbound buffers) via **Aeron Archive replication**, staying warm continuously.
- On failover: `Library.release(session)` on the old primary → `Library.acquire(session)` on the standby, resuming under the **same FIX session identities and sequence numbers**, with an **OS-level virtual-IP failover** (keepalived / cloud LB) moving the OE/DC/Admin listening sockets so the participant TCP connection is preserved — **zero application-level participant reconnect**.

**Open design questions (flagged in docs as deferred to T-0130; carry here).** These must be resolved (likely a tech-design pass / ADR addendum) before/within this build:

1. **Aeron Archive deployment topology** — co-located with sequencer vs. remote vs. replicated; retention/rotation policy; recovery from Archive corruption. (`session-coexistence-shim.md` deferred Archive setup here; T-0121's in-memory persistence is the current placeholder.)
2. **Library/Engine session-state contract** — exactly what session metadata Archive replicates and how `Library.acquire()` re-hydrates an `Engine.Session` (seq numbers, participant IP, pending outbound buffers, TRIGGERED_PENDING stop state).
3. **Virtual-IP failover mechanism** — integration with keepalived / cloud LB; DNS TTL implications; reconcile the apparent contradiction between ADR 032's "zero reconnect" and Architecture §3.9 Phase-2's "participants reconnect to same IP" (clarify whether the guarantee is zero *application-level* reconnect with TCP preserved).
4. **`intSessionId` continuity across failover** — the standby must resume the venue-internal `intSessionId` allocator past the primary's high-water (durable counter), else matching-layer orderId collisions; today this is reset-to-1 on restart and re-seeded from `OrderContextStore.maxOrderIdCounter()`.
5. **Split-brain / leader election** — lease-check-on-write for the Artio Engine; GC-pause tuning for the session layer (Architecture §3.9 Phase-2 residual-risk note).

**Scope**

- Resolve the open design questions above (tech-design + ADR 032 addendum).
- Build the standby session-layer subsystem: warm Aeron Archive subscriber, durable session-identity / `intSessionId` continuity, the `Library.release`/`acquire` promotion path, and the virtual-IP socket-takeover integration point.
- Extend `SessionLayerWarmStandbyRtoIT` (or add a sibling) to assert **zero participant reconnect** (FIX sequence-number continuity across the kill, same TCP session) — the property T-0130's fast-restart path cannot meet.
- Update the HA design docs with the Path-B operational picture (T-0130 documents the fast-restart picture).

**Acceptance**

- [ ] Open design questions 1–5 resolved in a tech-design doc + ADR 032 addendum.
- [ ] Standby consumes FIX session state via Aeron Archive and stays warm (lag metric exposed).
- [ ] Promotion via `Library.release`/`acquire` resumes the same FIX session identities + sequence numbers.
- [ ] Virtual-IP socket-takeover integration point implemented (or stubbed with a documented operational runbook if the LB layer is out-of-process).
- [ ] A test asserts zero application-level participant reconnect (sequence-number continuity across a primary kill).
- [ ] Full reactor `mvn install` + `mvn test` green across all 18 modules.

**Estimate**

Large / multi-session. Partially-undesigned; the design pass is a prerequisite.

**Related**

- T-0130 (delivers the pragmatic RTO smoke test on existing HA infra; establishes the empirical baseline this task improves on).
- T-0123 (umbrella) / ADR 032 Q3 / ADR 024 HA-topology axis.
- Feature 012 (matching warm-standby — the proven lease-driven pattern to mirror).
- Feature 014 (session HA — documents why session layer currently fast-restarts rather than warm-stands-by).

---

### T-0138 Make Topology C deployable as a real process/container (codec collision + runtime config + revive container RTO test)

id: T-0138
feature: none (cross-cutting infrastructure)
component: C-APP, C-TEST
tags: deployment, topology-c, spring-profiles, bean-collision, container, docker, ha, split-from-t-0130
blocked-by: []
created: 2026-06-03
updated: 2026-06-03

**Origin.** Split off from T-0130 on 2026-06-03. While building T-0130's RTO test on the container harness, the app's **standalone/containerised deployment was found to be non-functional in every topology** — it only ever runs inside the Maven test JVM (which supplies the JVM flags *and* `spring.main.allow-bean-definition-overriding=true`). T-0130 fixed five harness/deployment bit-rot issues (see its branch `T-0130-ha-warm-standby-rto`: static-init order, stale etcd tag `v3.5`→`v3.5.17`, nondeterministic `findFatJar`, missing Agrona/Aeron `--add-opens` JVM flags in the image entrypoint, and `MARKET_TOPOLOGY=ROLE_DRIVEN` so `SPRING_PROFILES_ACTIVE` is honoured without injecting `topology-a`). What remains is a genuine **production-config** problem plus runtime-config wiring, captured here.

**Known blockers (from T-0130 investigation, with evidence).**

1. **`codec` bean collision in `topology-c-primary`.** `SessionTransportConfiguration` (`@Profile session-active`) and `MatchingTransportConfiguration` (`@Profile matching-primary`) both define a `Codec<MatchingCommand,MatchingEvent>` bean named `codec`. In a *combined* session+matching process (topology-c-primary; also topology-a) they collide, and the production jar runs with `allow-bean-definition-overriding=false`, so context refresh fails: `APPLICATION FAILED TO START — bean 'codec' ... already defined`. Masked in-JVM because `@SpringBootTest` enables overriding. Curiously topology-a (which also runs both) reached instantiation in the diagnostic — investigate the exact difference (profile set, conditional, or a third codec provider) and resolve so combined-process topologies boot with overriding disabled (e.g. gate one codec bean, or introduce a shared transport config).
2. **Runtime config for the container.** The bare container app fails `MarketConfigValidator` ("Configuration validation failed") because the built-in `application.yml` has no instruments/ports for a valid standalone run. Provide a deployable Topology-C config (instruments, ports, lease) — likely a container-config YAML mounted/baked into the image, mirroring what the system-test profiles supply in-JVM.
3. **Revive `SessionLayerWarmStandbyRtoIT`.** The container-based real-SIGKILL RTO test already written on `T-0130-ha-warm-standby-rto` (`@Disabled` pending this task) — un-disable and get it genuinely green once Topology C boots in a container: real kill → standby promote → `FixTestClient.reconnect` to the promoted standby's OE port → bounded RTO across clean/mid-batch/snapshot kills.

**Scope**

- Resolve the `codec` collision so combined-process topologies (topology-a, topology-c-primary) boot the production jar with overriding disabled.
- Supply a valid deployable Topology-C runtime config to the container image.
- Audit for any further bean collisions / missing config across topology-a, -b, -c standalone boots (the diagnostic only walked far enough to find the first failure each time).
- Un-`@Disabled` and green `SessionLayerWarmStandbyRtoIT` (container, Docker-gated) and the repaired `CrashAndPromoteContainerTest`.
- Consider an actual production `Dockerfile`/launch script carrying the runtime JVM flags (today only the test harness builds an image).

**Acceptance**

- [ ] The production jar boots standalone (`java … -jar`) in topology-a and topology-c-primary with `allow-bean-definition-overriding=false` (no bean collisions).
- [ ] A container running `topology-c-primary` reaches health `recovery=UP` (valid runtime config).
- [ ] `SessionLayerWarmStandbyRtoIT` (Docker-gated) passes: real SIGKILL → promote → reconnect → bounded RTO across the scenario set; `CrashAndPromoteContainerTest` passes.
- [ ] `mvn verify -pl market-container-tests -Dskip.container.tests=false` green; full reactor `mvn install` + `mvn test` green.

**Estimate**

Medium–large; open-ended until the codec collision and any sibling collisions are fully resolved.

**Related**

- T-0130 (delivered the in-JVM RTO measurement + the harness/deployment bit-rot fixes; wrote the `@Disabled` container test this task revives).
- T-0137 (Path-B warm-standby — the zero-reconnect handoff; a separate axis).
- Feature 012 / Feature 014 / ADR 032.

---


### T-0114 BrokerPathBenchmark — full broker → bridge → MdFixWriterPool JMH coverage

id: T-0114
feature: F-038 (FIX Market Data Plugins)
component: C-MARKETDATA, C-TEST
tags: market-data, performance, jmh, perf-regression, post-t-0110-cleanup
blocked-by: []
created: 2026-05-20
updated: 2026-05-20

**Origin.** T-0112 shipped `BrokerPathBenchmark` measuring `broker → DepthCacheUpdater + BridgeLikeListener` at 22.81 ns/op. The "BridgeLikeListener" is a stand-in that mirrors the bridge's cache lookup + symbol read but stops short of the real `MdFixAcceptorBridge` + `MdFixEventDispatcher` + `MdFixWriterPool.drainPending()` invocation. T-0112's BOARD-DONE entry notes the reason: mockito is test-scope, JMH's annotation processor only runs on `src/main/java`, so a benchmark in main code cannot easily stand up a real `MdFixPluginRegistry`. The full path is regression-covered today only by `MarketDataLatencyIT` (Spring context, real QFJ sockets) — which mixes in Spring boot time, QFJ session overhead, and inter-iteration parks. A targeted JMH benchmark would give a much cleaner per-event number for the full broker → wire-ready path.

**Scope**

- Build a non-mockito test fixture for `MdFixPluginRegistry` in `market-marketdata/src/main/java` (e.g. a `TestMdFixPluginRegistry` static helper or a builder) that wires `Fix44StandardPlugin` + the minimal `DictionaryMerger` / `AdminEventQueue` / `AdminEventWriterThread` / `RegistryConfig` set the real registry needs. This is non-trivial — the registry's `start()` requires real merged dictionaries; tests today take the mockito shortcut to bypass.
- Or: move the JMH `@Benchmark @State` class into `market-perf-tests/src/test/java/...` and re-wire the JMH annotation processor for the testCompile phase so `META-INF/BenchmarkList` lands in `target/test-classes`. (Earlier exploration in T-0112 showed this needed maven-compiler-plugin annotation-processor config changes — feasible but invasive.)
- Either way, the new benchmark exercises `broker.onBookDelta` → `DepthCacheUpdater` + real `MdFixAcceptorBridge.onBookDelta` → `MdFixEventDispatcher.dispatchIncrementalRefresh` → `MdFixWriterPool.writerFor(session).drainPending()` (sink is a discarding `MdFixMessageSink`).
- Target both BookDelta and BookChanged paths.

**Acceptance**

- [ ] New `FullBrokerPathBenchmark` (or extension of existing `BrokerPathBenchmark`) reports ns/op for the full primary-side hot path through the writer pool drain, exclusive of socket I/O.
- [ ] Runs under `mvn -pl market-perf-tests verify -Dskip.perf.tests=false -Dit.test=...`.
- [ ] Static-analysis gates green.
- [ ] No regression on existing perf ITs (`BrokerPathLatencyIT`, `HotPathAllocationProfilingIT`, `MarketDataLatencyIT`).

**Out of scope**

- Tightening the latency itself — that's T-0115.

**Related**

- T-0112 (Done 2026-05-20): introduced the stub `BridgeLikeListener` benchmark; called this out as a coverage gap.
- T-0115: tighter writer-thread perf work; benefits from this benchmark to measure progress.

---

### T-0100 F-037 Phase 3 — SBE MD multi-format (TCP fallback + REST control plane + sharded channels)

id: T-0100
feature: F-037 (SBE Market Data Feed)
component: C-MARKETDATA, C-TEST
tags: market-data, sbe, tcp, rest, sharded, plugin-spi, feature-037, phase-3
blocked-by: []
created: 2026-05-17
updated: 2026-05-18

**Origin.** Phase 3 of F-037. Lands the multi-format / multi-transport story the plugin SPI was designed for. Required for deployments that can't use multicast (cloud environments without IGMP) and for third-party plugin ergonomics (a reference REST control plane + a reference sharded-channel plugin demonstrate the SPI for external authors).

**Scope (Phase 3 multi-format)**

- **TCP fallback plugin** (in-tree, second SBE plugin): emits the same SBE bytes as the multicast default, framed with a 4-byte length prefix, on TCP-per-subscriber. Reuses `SbeDefaultPlugin`'s encoder; differs only in `MdSbeChannelBinding` (TCP listener instead of Aeron publication). `market.md-sbe.tcp-fallback.{enabled,port}` configuration.
- **REST control plane plugin** (in-tree, second control-plane implementation): POST `/md-sbe/subscribe` with auth token + instrument list; reply includes multicast group / TCP port info. Reuses Spring's existing REST stack.
- **Reference sharded-channel plugin** (in-tree, demonstrates sharded routing for third-party authors): emits each instrument-ID range on a distinct Aeron channel. Used in `SbeMdShardedIT` to validate the SPI's instrument-routing flexibility.
- **Reference test-plugin module** (`market-marketdata-test-plugin/`): a deliberately-trivial plugin (e.g., `formatId="testplugin"`, schemaVersion=1, emits a single message type) that ships in a separate jar to validate `ServiceLoader` discovery + plugin isolation (Rule PLG-6).
- **Third-party plugin authoring guide**: `docs/system-design/features/037-sbe-market-data-feed/third-party-plugin-guide.md` walks an external author through implementing `MdSbeFormatPlugin`, packaging the jar, registering via `META-INF/services/`.

**Acceptance criteria** (cross-referenced in `requirements.md`):

- [ ] AC-14: TCP fallback plugin emits the same SBE bytes as the multicast plugin, framed with a 4-byte length prefix.
- [ ] AC-15: REST control plane plugin accepts POST with subscribe details; replies with multicast group / port info.
- [ ] Reference sharded-channel plugin emits on per-instrument-range Aeron channels; subscribers receive only their range.
- [ ] Test-plugin module is discoverable via `ServiceLoader` and runs alongside the in-tree default; an integration test validates both plugins fire on the same matching event.
- [ ] Third-party plugin authoring guide published; cross-referenced from `_index.md`.

**Unblock (2026-05-18).** T-0099 closed — all of Phase 2 (A/B, snapshot refresh, TCP retransmission) is the prerequisite. T-0100 is now runnable.

**Related**

- T-0098, T-0099 (Phase 1 + 2 prerequisites — both Done).
- F-037 design + requirements: `docs/system-design/features/037-sbe-market-data-feed/`.

---

### T-0074 Measure dev-hardware SLOs — RFQ (§4.6)

id: T-0074
feature: F-011 (RFQ)
component: C-RFQ, C-SESSION, C-TEST
tags: performance, slo, latency, measurement, rfq
blocked-by: []
created: 2026-05-12
updated: 2026-05-12

Capture dev-hardware measurements for the RFQ SLIs in `performance-targets.md` §4.6. RFQ has a different latency shape than CLOB — window-bounded, dealer-response-dominated. Update §9.

**SLIs in scope**

- §4.6 QuoteRequest → QuoteRequestAck
- §4.6 Window-close compliance tolerance
- §4.6 Dealer Quote → requester view
- §4.6 Quote selection (`35=AJ`) → TradeCaptureReport

**Approach**

- New `RfqLatencyIT` with one requester client + N=3 dealer clients.
- Captures the four SLIs via timestamped messages (the existing `rfqIdToQuoteReqId` tracking in `FIXTranslator` is the natural correlation point; reuse it).
- Run 20 RFQ cycles after warmup; aggregate latencies.

**Acceptance criteria**

- [ ] `RfqLatencyIT` runs cleanly.
- [ ] All §4.6 dev SLOs met.
- [ ] `performance-targets.md §9` updated.
- [ ] Window-close compliance verified (no overshoot beyond the configured tolerance).

**Origin:** dev-hardware measurement campaign against `performance-targets.md` SLOs.

---

### T-0075 Measure dev-hardware SLOs — drop-copy (§4.7)

id: T-0075
feature: F-017 (drop-copy)
component: C-SESSION, C-AUDIT, C-TEST
tags: performance, slo, latency, measurement, drop-copy
blocked-by: []
created: 2026-05-12
updated: 2026-05-12

Capture dev-hardware measurement for the drop-copy fan-out SLI in `performance-targets.md` §4.7. Single SLI but worth its own task because the test scenario is distinct (cross-session same-firm). Update §9.

**SLI in scope**

- §4.7 Trade fan-out latency (primary `35=8 ER (Trade)` → corresponding firm DC session `35=AE TradeCaptureReport`)

**Approach**

- New `DropCopyFanOutLatencyIT`:
  - Logs in two sessions for the same firm — one as ORDER_ENTRY, one as DROP_COPY.
  - Submits 100 crossing orders to generate fills.
  - For each fill, records `t_oe_er_arrival` (OE session `fromApp(35=8 Trade)`) and `t_dc_tcr_arrival` (DC session `fromApp(35=AE)`). Delta is the fan-out latency.
- Run 500 fills after warmup; aggregate p50 / p99.

**Acceptance criteria**

- [ ] `DropCopyFanOutLatencyIT` runs cleanly.
- [ ] §4.7 dev SLO met.
- [ ] `performance-targets.md §9` updated.

**Origin:** dev-hardware measurement campaign against `performance-targets.md` SLOs.

---

### T-0076 Measure dev-hardware SLOs — failover and recovery RTO (§4.9)

id: T-0076
feature: F-012, F-013, F-014, F-015 (HA features)
component: C-SESSION, C-MATCH, C-MARKETDATA, C-AUDIT, C-TEST
tags: performance, slo, rto, measurement, ha, failover
blocked-by: []
created: 2026-05-12
updated: 2026-05-12

Capture dev-hardware RTO measurements for the failover and recovery SLIs in `performance-targets.md` §4.9. These exercise Topology B/C container-test infrastructure. Update §9.

**SLIs in scope**

- §4.9 Planned session-layer rolling deploy
- §4.9 Unplanned session-layer crash
- §4.9 Unplanned matching-layer failover (etcd lease loss)
- §4.9 Unplanned market-data failover
- §4.9 Audit catch-up after outage
- §4.9 End-to-end RTO (matching layer crash)

**Approach**

- Extend `market-container-tests` to emit structured RTO timings for each failover scenario. Key events: lease loss, standby promote, recovery-replay complete, FIX acceptor open, first command processed.
- New `FailoverRtoIT` runs each scenario in sequence (with venue cooldown between), captures the six timings, validates against the §4.9 dev SLOs.
- Submit a small steady load (50/s) during failover so the test can verify "first order from any participant processes normally" as the end-of-RTO definition.

**Acceptance criteria**

- [ ] Each scenario runs cleanly in container tests.
- [ ] All §4.9 dev SLOs met.
- [ ] `performance-targets.md §9` updated; the RTO formula in `architecture.md §3.7.6` validated against the measurements.
- [ ] Any unmet RTO logged with a breakdown of the dominant phase (lease detection, replay, FIX reopen, first-order processing).

**Origin:** dev-hardware measurement campaign against `performance-targets.md` SLOs. Largest measurement task — failover scenarios are time-expensive.

---

### T-0077 Measure dev-hardware SLOs — throughput (§5)

id: T-0077
feature: none
component: C-MATCH, C-SESSION, C-TEST
tags: performance, slo, throughput, measurement
blocked-by: []
created: 2026-05-12
updated: 2026-05-12

Capture dev-hardware throughput measurements for the SLIs in `performance-targets.md` §5. Largely reuses the existing JMH `BenchmarkHarness` (per `benchmark-spec.md`) plus a few new scenarios for per-session and aggregate limits. Update §9.

**SLIs in scope**

- §5 Per-instrument matched orders/sec (SC-10) — already implemented in `BenchmarkHarness`
- §5 Per-session inbound orders/sec — new scenario
- §5 Aggregate inbound orders/sec (across all sessions, all instruments) — new scenario
- §5 Concurrent active sessions — capacity probe, not a benchmark
- §5 Concurrent live orders — capacity probe
- §5 Incremental MD subscribers per instrument — capacity probe

**Approach**

- Run existing `BenchmarkHarness` SC-10 scenario; capture matched-orders/sec p50 number.
- Add a per-session throughput scenario: one session submits orders as fast as the inbound queue accepts; measure sustained accepted-rate over 30 s.
- Add an aggregate-throughput scenario: N=10 sessions × 10 instruments; sustained rate over 60 s.
- Capacity probes (sessions, live orders, MD subscribers): scripted ramps that find the breakeven point where p99 latency exceeds the §4.3 SLO. Stop at that point and record the count.

**Acceptance criteria**

- [ ] Each scenario run cleanly with stable numbers (CV < 10% across 3 runs).
- [ ] All §5 dev SLOs met.
- [ ] `performance-targets.md §9` updated.
- [ ] Capacity probe results recorded as "max sustainable on the measured environment".

**Origin:** dev-hardware measurement campaign against `performance-targets.md` SLOs.

---

### T-0026 Short-sale marking and Reg-SHO uptick rule

id: T-0026
feature: none
component: C-SESSION, C-MATCH
tags: regulatory, short-sale, fix, pre-trade
blocked-by: []
created: 2026-05-02
updated: 2026-05-02

`FIXTranslator` currently rejects any `Side` (tag 54) other than `1=Buy` or `2=Sell`. US equity venues require `Side=5 (SellShort)` and `Side=6 (SellShortExempt)` and must enforce the Reg SHO short-sale price test (Rule 201 — alternative uptick: short sales not permitted at or below the NBB once a 10% trigger has fired).

**Scope**
- Translator: accept Side=5 and Side=6; carry through `MatchingCommand` audit-enrichment fields.
- `OrderContext` / `MutableOrderContext`: persist short-sale flag (audit + drop-copy require it).
- `PreTradeValidator`: short-sale price-test gate. Inputs: per-instrument trigger state (`shortSaleRestricted: bool`, set when close-to-close drop ≥ 10%), reference NBB. Reject limit short sales priced ≤ NBB; reject market short sales when restricted.
- New per-instrument flag in `SecurityStatus` broadcast (35=f, tag 326 SecurityTradingStatus = `23 ShortSellRestriction`) so participants see when restriction is active.
- Trigger lifecycle: trigger fires at the moment a transaction prints ≥10% below previous close; restriction lasts the rest of the day plus the next session.

**Design questions**
- Where does the trigger evaluator live — `market-matching` (closest to last-trade-price) or a new `market-regulation` cross-cutting component?
- How does the restriction propagate across topologies B/C? Reuse `AdminBroadcastChannel` or a dedicated regulation channel?
- Does the restriction apply to RFQ/RFS short sales too, or only CLOB?

- [ ] Requirements + design under `docs/system-design/features/NNN-short-sale-regulation/`
- [ ] Tech design: `ShortSaleRestrictionRegistry`, trigger evaluator, validator gate
- [ ] `FIXTranslator` accepts Side=5/6; round-trips on `ExecutionReport` and `TradeCaptureReport`
- [ ] Validator gate: limit short ≤ NBB rejected when restricted; tested with synthetic NBB feed
- [ ] `SecurityStatus` (35=f) emits restriction state per instrument
- [ ] System test: trigger fires after 10% drop; subsequent short rejected; non-short on same instrument unaffected

**T-0035 cross-link (2026-05-21):** closing T-0026 unblocks LULD emission via T-0035's already-shipped plumbing. The plugin SPI (`int` 326 + `haltReason`), the `SessionTradingStateCache` transition listener, the `SecurityStatusBroadcaster`, and the feature-catalog gate `featureSet.supports(MarketDataFeature.LULD_STATUS)` are all in place; when T-0026's NBB reference data lands, LULD transitions fan through unchanged. No additional T-0035 work needed.

---

### T-0027 Self-Match Prevention and wash-trade controls

id: T-0027
feature: none
component: C-MATCH, C-SESSION
tags: regulatory, smp, wash-trade, pre-trade
blocked-by: []
created: 2026-05-02
updated: 2026-05-02

The matching engine has no concept of self-match prevention. Two orders from the same firm (or same SMP key) that would otherwise cross must be prevented from trading against each other. CME, ICE, Nasdaq, and most equities venues require this; it is also a regulatory expectation under MiFID II / FINRA wash-trade rules.

**Scope**
- New FIX tags on inbound `35=D` and `35=G`: `SelfMatchPreventionID` (tag 7928) and `SelfMatchPreventionInstruction` (tag 8000 / 2362 — venues differ; design must pick).
- Three SMP actions are standard:
  - **Cancel Newest (CN)**: incoming aggressor is cancelled; resting order untouched.
  - **Cancel Oldest (CO)**: resting order is cancelled, removed from book; aggressor proceeds against the next price level.
  - **Cancel Both / Decrement-And-Cancel (DC)**: both sides have their qty decremented by the smaller; remainder behaviour configurable.
- `OrderBook` lookup must check SMP key on the contra side before each match; default key is firmId, but participants can override per-order.
- Wash-trade post-trade detection (looser than SMP — covers cases where SMP wasn't requested): identify pairs where same legal entity is both sides via `TradeCaptureReport` audit pass; flag for compliance.

**Design questions**
- Storage of SMP key on `MatchingCommand`: 8-byte field on the SBE message, or look up by firmId on the matching side from `OrderContextStore`?
- Allocation cost of SMP-cancel ExecutionReports — must remain on the hot path with no allocation per check (most checks miss).
- Cross-instrument wash detection: out of scope for SMP (which is per-book) but in scope for compliance reporting?

- [ ] Requirements + design + ADR for SMP semantics (which actions supported, default, key composition)
- [ ] SBE schema: add `smpKey` and `smpAction` to `MatchingCommand`; codegen
- [ ] `OrderBook` match loop: check SMP key against contra side; emit cancellation per configured action
- [ ] `FIXTranslator`: accept tags 7928 + 2362 on 35=D/35=G
- [ ] `ExecutionReport` carries SMP-cancel reason (tag 378 ExecRestatementReason or tag 58 Text)
- [ ] System test: same firm crossing — verify all three actions (CN, CO, DC) yield correct fills/cancels
- [ ] Compliance pass: post-trade wash-trade detector flagging same-LEI both sides
- [ ] Feature 034 catalog gating in matching engine: `InstrumentProcessor` consults `featureSet.supports(PreTradeFeature.SELF_MATCH_PREVENTION)` and `featureSet.supports(PreTradeFeature.WASH_TRADE_PREVENTION)` before invoking the corresponding step. v1 caches each as a `final boolean` set at `InstrumentProcessor` construction (catalog is restart-only). Disabled = silent skip per Rule R-06; no participant-visible reject. *Carried over from T-0038 deferred work.*
- [ ] Flip `PreTradeFeature.SELF_MATCH_PREVENTION` and `PreTradeFeature.WASH_TRADE_PREVENTION` from `Unimplemented("T-0027")` to `Implemented` once the matching-engine wiring lands; add both values to `application-features-full.yml`.

---

### T-0066 TrailingStop order type (`OrdType=6`)

id: T-0066
feature: none
component: C-MATCH, C-SESSION
tags: order-types, stop, trailing, fix
blocked-by: []
created: 2026-05-11
updated: 2026-05-11

`OrdType=6 (Stop Stop Loss / TrailingStop)` with `PegOffsetValue` (tag 211) and optionally `PegOffsetType` (tag 836). The stop trigger price tracks favourable market motion: for a sell stop, the trigger ratchets up as last-trade rises and stays put as it falls; mirror for buy. Once the unfavourable side moves through the trail, the stop triggers like a normal stop order.

**Open design questions** (an ADR is required before code):
- Re-evaluation cadence: every print (matches industry norm; cheap when batched) or every BBO change?
- Where does the trail offset live — `StopEntry` or a parallel `TrailingStopEntry`?
- Interaction with stop cascades (T-0007) — a triggered trail can fire another trail.

**Acceptance criteria**

- [ ] ADR: trail re-evaluation policy (per-fill vs per-BBO).
- [ ] `StopList`/`StopEntry` extended with `trailOffset` and `trailReferencePrice` fields.
- [ ] Per-fill listener (already used by F-022 fill audit) updates trail prices and re-tests trigger conditions.
- [ ] `FIXTranslator` parses `OrdType=6 + tag 211`; rejects without 211.
- [ ] `OrderTypeFeature.TRAILING_STOP` flipped to `Implemented`.
- [ ] Unit tests: trail ratchets correctly; triggers when unfavourable move passes the trail; correctly cascades to a regular stop on trigger.

**Origin:** carved out of T-0030.

---

### T-0067 Discretionary order type (tags 388 / 389)

id: T-0067
feature: none
component: C-MATCH, C-SESSION
tags: order-types, discretionary, fix
blocked-by: []
created: 2026-05-11
updated: 2026-05-11

A `DISCRETIONARY` order carries a visible limit price plus a hidden discretion offset (`DiscretionaryInstructions` 388, `DiscretionaryPrice` 389). The order may fill at any price within `[limit, limit ± discretionOffset]`, but only the limit shows in market data. The matching engine evaluates a wider acceptable-price range during sweep without changing how the order rests in the book.

**Open design questions** (ADR required):
- Does the discretion show on a fill-pair print, or is the fill price reported at the discretion price with the limit still resting at its original price?
- SMP / iceberg / AON interactions — discretion can change which orders match; does that change SMP key resolution?

**Acceptance criteria**

- [ ] ADR: visibility semantics + book-invariant statement (resting price = limit, discretion is private state).
- [ ] `MutableMatchingCommand` / SBE schema field for discretion offset (re-use a padding hole).
- [ ] `ClobMatchingEngine.sweepOppositeBook` allows fills against contra orders whose price is within `[limit, limit ± discretion]`.
- [ ] Resting-side: a contra aggressor that prices within a discretionary order's discretion range matches at the discretion's edge (canonical industry behaviour).
- [ ] `OrderTypeFeature.DISCRETIONARY` flipped to `Implemented`.
- [ ] Unit + system tests for the four combinations of {aggressor, resting} × {discretionary, non-discretionary}.

**Origin:** carved out of T-0030.

---

### T-0068 OneCancelsOther (`NewOrderList 35=E`) — design-first

id: T-0068
feature: F-? (new feature folder to be created in design phase)
component: C-SESSION
tags: order-types, oco, list-orders, fix
blocked-by: []
created: 2026-05-11
updated: 2026-05-11

OCO is the smallest member of the `35=E NewOrderList` family — a list of two child orders linked by `ListID` (66); when one fills, the other cancels. The work introduces a whole new FIX message family to this codebase (parser, list-state machine, `ListStatus 35=N`, `ListStatusRequest 35=M`) and is the prerequisite for `Bracket` (T-0069).

**Design-first prerequisite** (per planning decision 2026-05-11): full requirements + design doc under `docs/system-design/features/NNN-list-orders/{requirements,design}.md` before any code. The design must cover at minimum: the 35=E parser surface, `ListExecutionInst (433)` semantics, the list-state machine (in-flight / one-filled / both-cancelled), cross-leg cancel orchestration on fill, and `ListStatus / ListStatusRequest` response model.

**Acceptance criteria**

- [ ] Requirements doc under `docs/system-design/features/NNN-list-orders/requirements.md` (covers OCO and Bracket).
- [ ] Design doc with the list-state machine, cross-leg orchestration, and FIX message sequence diagrams.
- [ ] Implementation: `35=E NewOrderList` parser; session-layer `OrderListStore`; on first child fill, dispatch Cancel for the sibling; emit `ListStatus 35=N` per state transition.
- [ ] `35=M ListStatusRequest` query support.
- [ ] `OrderTypeFeature.OCO` flipped to `Implemented`.
- [ ] Unit + system tests: two-leg OCO fills the first → second cancels; both fill rejected as race condition; both-leg cancel by participant.

**Origin:** carved out of T-0030. Largest piece; lands later in the T-0030 split sequence.

---

### T-0069 Bracket order (entry + OCO stop / take-profit)

id: T-0069
feature: F-? (shares the list-orders feature doc from T-0068)
component: C-SESSION
tags: order-types, bracket, list-orders, fix
blocked-by: [T-0068]
created: 2026-05-11
updated: 2026-05-11

Three-leg generalisation of OCO: an entry order (typically a limit), a protective stop, and a take-profit limit. The stop/take-profit pair forms an OCO that activates only after the entry fills. Implemented as an extension of the T-0068 list-state machine — same `35=E` message, three legs with `ListExecutionInst` discriminating the parent.

**Acceptance criteria**

- [ ] Design doc extension under `docs/system-design/features/NNN-list-orders/` covering the Bracket variant.
- [ ] Parent-fill triggers the OCO activation transition; sibling-fill on the OCO pair cancels the other child as in T-0068.
- [ ] `OrderTypeFeature.BRACKET` flipped to `Implemented`.
- [ ] Unit + system tests: entry fills → stop and take-profit become live; take-profit fills → stop cancelled; participant cancel of any leg before entry fill cancels the whole list.

**Origin:** carved out of T-0030.

---

### T-0070 Pegged-to-Primary (`PegPriceType=1`) — deferred until external SIP feed

id: T-0070
feature: none
component: C-SESSION, C-MATCH, C-MARKETDATA
tags: order-types, pegging, sip, deferred
blocked-by: []
created: 2026-05-11
updated: 2026-05-11

Pegs the order to the same-side BBO of the primary listing venue. Requires an external SIP (or vendor consolidated-tape) feed into the session/matching layers; that feed is **not currently part of the platform** and there is no funded effort to add one. This task is recorded as Planned so the catalog has a stable task ID to reference, but no work should be picked up here until the SIP-feed prerequisite is settled.

`PegTypeFeature.BID_ASK` remains `Unimplemented("T-0070")` while this task is dormant.

**Origin:** carved out of T-0030; explicitly out of scope per the original T-0030 BOARD entry ("spec stub only").

---

### T-0031 Cross orders (35=s) and multi-leg orders (35=AB)

id: T-0031
feature: none
component: C-SESSION, C-MATCH
tags: fix, block-trade, multi-leg
blocked-by: []
created: 2026-05-02
updated: 2026-05-02

Two complementary features that bring institutional / derivatives workflow to the venue:

**Cross orders (`NewOrderCross`, 35=s)**
A single member submits both sides of a trade for a pre-negotiated block. `CrossType` (tag 549) specifies behaviour:
- `1 = CrossAON`: both sides fill in full or both reject
- `2 = CrossIOC`: residual cancels
- `3 = CrossOneSide`: one side rests
- `4 = CrossSamePrice`: must execute at a single price, possibly subject to price-improvement window

Crosses have separate clearing and audit treatment — both sides are written as a single `TradeCaptureReport` with two `NoSides` entries already supported by `TradeCaptureReportBuilder`.

**Multi-leg orders (`NewOrderMultileg`, 35=AB)**
Used for option spreads, calendar spreads, futures spreads. Each leg has its own instrument, side, ratio (`LegRatioQty` tag 623). The strategy itself is an "instrument" in `SecurityDefinition` (35=c) — venues either:
- treat the spread as a single orderable book (separate `InstrumentProcessor` per spread) and leg out into the legs at fill time, or
- decompose into multiple linked single-leg orders that must fill atomically

**Design questions**
- Cross orders interact with price-band: a cross at a price far from market should be flagged or rejected — venues differ on policy
- Multi-leg "spread book" model: a calendar spread `BRN-Mar26 / BRN-Apr26` is a separate book; fills decompose into two single-leg trades. Where does the decomposition live?
- Multi-leg market-data: spread book has its own BBO; do we publish it on the existing `MarketDataFIXAcceptor` or a separate channel?
- `SecurityDefinitionRequest` (35=c) and `SecurityList` (35=y) become required for runtime spread instrument creation

- [ ] Requirements + design under `docs/system-design/features/NNN-cross-and-multileg/`
- [ ] Cross handler: 35=s parser; CrossType behaviour; both-sides single-trade emission
- [ ] Multi-leg: spread `Instrument` definition; new `MultilegProcessor` or generalised processor; leg-decomposition at fill
- [ ] `SecurityDefinitionRequest`/`SecurityDefinition` (35=c/d) for runtime spread creation
- [ ] System tests per cross type and at least one option-spread strategy

---

### T-0032 MassQuote and quote-management messages for market makers

id: T-0032
feature: F-011 (RFQ extension)
component: C-RFQ, C-SESSION
tags: fix, market-making, quote-management
blocked-by: []
created: 2026-05-02
updated: 2026-05-02

Beyond the per-RFQ workflow (already supported), market makers expect to submit two-sided quotes for many instruments in a single message and to receive structured acknowledgement.

**Scope**
- **MassQuote (35=i)** with `NoQuoteSets` and `NoQuoteEntries` repeating groups — one message can carry hundreds of instrument quotes; supersedes prior quotes from same `QuoteEntryID`.
- **QuoteAck (35=N) / QuoteStatusReport (35=AI)** — granular per-quote acceptance/rejection; rejected entries do not invalidate accepted ones in the same message.
- **QuoteStatusRequest (35=a)** — query state of an outstanding quote.
- **QuoteCancel (35=Z)** scope extension: cancel-all-quotes-for-session, cancel-by-quote-set, etc. (`QuoteCancelType` tag 298).

This is distinct from RFS streaming (T-0018): MassQuote is event-driven (refresh on demand) rather than a continuous stream.

**Design questions**
- MassQuote throughput: a market maker may refresh 1,000+ quotes per second; sequencer durability cost vs. ephemeral-quote model
- Storage: are mass quotes durable across reconnect? Most venues say no — quotes are tied to the session
- Interaction with CLOB: does a mass quote rest in the CLOB book like a limit order, or is it in a separate quote-only book the matching engine queries on incoming aggressive orders?

- [ ] Requirements + design — particularly the CLOB-integration model
- [ ] MassQuote translator + per-entry validator
- [ ] `QuoteStore` (per-session) with replace-on-quote-id semantics
- [ ] QuoteAck emission with per-entry status
- [ ] System test: 100-instrument mass quote → execute against one entry → remaining unaffected

---

### T-0033 Post-trade allocation, confirmation, and multi-leg trade capture

id: T-0033
feature: none
component: C-SESSION, C-AUDIT
tags: fix, post-trade, allocation, clearing
blocked-by: []
created: 2026-05-02
updated: 2026-05-02

Drop copy currently emits `TradeCaptureReport` (35=AE) per fill, but post-trade workflows (give-up, allocation to sub-accounts, clearing-firm assignment) are not modelled.

**Scope**
- **AllocationInstruction (35=J)** — submitted by the executing broker after a fill to break a block trade across multiple sub-accounts. Includes `NoAllocs` repeating group with `AllocAccount`, `AllocQty`, `AllocPrice`.
- **AllocationReport (35=AS)** — venue's response with status per allocation
- **AllocationInstructionAck (35=P)** — alternate ack flow
- **Confirmation (35=AK)** — final post-trade confirmation per allocation, including settlement instructions
- **ConfirmationAck (35=AU)** — counterparty ack

**TradeCaptureReport multi-leg extension**
- `NoLegs` (tag 555) repeating group on 35=AE — required for the multi-leg work in T-0031 and for option-spread fills

**Design questions**
- Where does allocation state live — extend `market-audit`, or a new `market-clearing` module?
- Allocation can occur intra-day or end-of-day — does the venue accept retroactive allocations after EOD?
- Settlement instructions: which subset of `SettlInstructions` (35=T) to support?

- [ ] Requirements + design + ADR
- [ ] 35=J/35=AS/35=AK message parsers and builders
- [ ] `AllocationStore` keyed by ExecID with status state machine
- [ ] Multi-leg `NoLegs` group on 35=AE
- [ ] System tests covering allocation submit → ack → confirmation cycle

---

### T-0034 Session-layer hardening — password expiry, TLS, FIXT.1.1, explicit gap recovery

id: T-0034
feature: none
component: C-SESSION
tags: fix, security, session-layer
blocked-by: []
created: 2026-05-02
updated: 2026-05-02

Session-level features that real venues require but are either delegated to QFJ defaults or absent.

**Scope**
- **Password expiry / change**: tags `553 NewPassword`, `554 Password`, `925 NewPasswordLength`. On Logon (35=A), if password is expired, reject with a specific tag-58 reason and require change. Member can change password by sending `NewPassword` on next Logon. Hash storage is required — current `PasswordAuthenticator` may already do this; verify and extend.
- **FIX/TLS**: enable TLS-wrapped sockets on the order-entry, market-data, and admin acceptors. EncryptMethod (tag 98) negotiation on Logon. Cipher suite policy.
- **FIXT.1.1 version negotiation**: many venues now require FIXT.1.1 + FIX 4.4 application-layer (tag 1128 `ApplVerID`). Allows clients to upgrade application versions without changing transport.
- **Explicit PossDup/PossResend handling**: the codebase relies entirely on QFJ FileStore for gap recovery. For circuit-breaker restart (where the file store may be wiped) a venue-level recovery story is needed: respond to ResendRequest (35=2) with explicit GapFill (35=4) for messages we cannot replay.
- **Multi-session per firm**: today supported per CompId; ensure mass-cancel and risk aggregation aggregate cleanly across multiple concurrent sessions for the same firm.

**Design questions**
- TLS: terminate at the application or in front (HAProxy/Envoy)? Latency cost vs. operational simplicity
- Password storage: BCrypt? Argon2? What rotation policy?
- ApplVerID: how do we want to evolve schema in future — is there a path to FIX 5.0 SP2 we should preserve?

- [ ] Requirements + design + ADR (likely two ADRs — security/TLS and session-layer)
- [ ] Password expiry on `PasswordAuthenticator`; force-change flow on Logon
- [ ] TLS-enabled QFJ acceptors; cert handling
- [ ] FIXT.1.1 negotiation
- [ ] Custom ResendRequest handler for unrecoverable gaps
- [ ] System tests for each concern

---

## Blocked

---

### T-0092 F-036 orchestrator system tests — matching-side migration impls + remaining topology / RTO / chaos coverage

id: T-0092
feature: F-036
component: C-MATCH, C-APP, C-TEST
tags: orchestrator, system-tests, migration, failover-rto, topology-c, topology-d, rolling-deploy, chaos, aeron, cross-host-transport, f036-systest
blocked-by: [T-0091]
created: 2026-05-14
updated: 2026-05-14

Completes orchestrator system-test coverage after T-0091's smoke proves the spawn harness works. Lands the matching-side hooks needed for live-migration tests, the cross-host (Aeron) variants of the cross-process transports landed for Topology B in T-0091, and the higher-scenario system tests across topologies, failover RTO, rolling deploy, and chaos scenarios.

**Why blocked on T-0091**: every test below depends on the coordinator entry point + agent + manifest spawn machinery that T-0091 lands, plus the role-per-JVM transport pattern (matching channel + admin broadcast over Chronicle Queue) that Phase B/C of T-0091 establishes. T-0092 extends that pattern to cross-host topologies.

**In scope**

1. **`market-matching` migration hooks** — real implementations of the two `market-api` interfaces:
   - `BookSnapshotProvider` — snapshot a live `OrderBook`'s open orders + stop list under a quiesce point; emit the snapshot via the orchestrator's migration channel
   - `InstrumentEventStream` — tap the per-instrument outbound queue so the standby can subscribe and catch up live events during `CATCH_UP` / `SYNC` phases
   - Both must integrate without violating the allocation-free hot-path constraint — snapshot/event emission happens off the matching thread
2. **Cross-host (Aeron) variants of the per-role cross-process transports landed in T-0091** — for Topology C / D the on-host filesystem of Chronicle Queue is not available; each cross-process transport needs an Aeron-backed sibling impl following the existing `MarketDataRelayAeronConfiguration` pattern. Specifically:
   - **Matching channel over Aeron**: `MatchingTransportConfiguration` gains a third `type` value (`AERON`) producing an Aeron-backed `Transport<MatchingCommand, MatchingEvent>`. `SessionTransportConfiguration` likewise. The session JVM publishes commands over an Aeron publication, the matching JVM subscribes; events flow in reverse. Bean wiring shape unchanged — only the impl chosen via `market.transport.matching-channel.type=AERON`.
   - **Admin broadcast over Aeron**: same pattern — `AdminBroadcastConfiguration` (landing in T-0091's Phase C) gains an `AERON` mode. The admin-active JVM publishes admin commands; session/matching/market-data role JVMs subscribe to apply them locally. Aeron MDC for fan-out.
   - **`ManifestHostResolver` plumbing**: per-host launch commands receive `-Dmarket.transport.*.type=AERON` + Aeron channel URI (e.g. `aeron:udp?endpoint=...`) rather than `chronicle-path`. Per-shard channel allocation derived from manifest host inventory.
3. **Topology C system test** — two simulated hosts (separate port ranges, separate Aeron channel URIs), full orchestrator-driven deploy with the AERON-mode transports, FIX order round-trip
4. **Topology D system test** — three simulated hosts, exercises the cold-spare session bind path landed in Phase 7 (T-0089); validates `market.session.mode = COLD_SPARE` + `SessionColdSpareController` watching the binding key (the `market-session` impl of that spec is a precondition — track it as a sibling task if not yet landed)
5. **`RollingDeploySystemTest`** — drives a rolling deploy of the matching role under a continuous order-submission driver; asserts zero rejected orders end-to-end
6. **`FailoverRtoSystemTest`** — kills the matching primary mid-flight; measures wall-clock RTO from kill → standby accepting first new seq-num; ties into T-0076's RTO SLO
7. **`MigrationDuringTradingSystemTest`** — migrates an instrument from one matching process to another while a driver submits at ~200 orders/sec; asserts zero lost orders, monotonic seq-nums, no duplicate fills
8. **`ChaosScenariosNightlyTest`** — the multi-host failure scenarios from F-036 requirements.md ("Multi-host failure scenarios" section); nightly schedule (excluded from default `mvn test`)

**Acceptance criteria**

- [ ] `market-matching` exposes `BookSnapshotProvider` + `InstrumentEventStream` impls; allocation-free hot-path constraint verified by JCStress/manual review (no per-event heap allocations on the matching thread)
- [ ] Matching channel `AERON` transport mode wired in `MatchingTransportConfiguration` + `SessionTransportConfiguration`; bean-wiring contract identical to `CHRONICLE`/`IN_PROCESS`, swap is a config-property change
- [ ] Admin broadcast `AERON` mode wired (same pattern, mirrors `MarketDataRelayAeronConfiguration` reference impl)
- [ ] `ManifestHostResolver` synthesizes per-role launch commands with Aeron channel URIs for Topology C+; matching+session+admin agree on the URI for the same shard/deployment
- [ ] `TopologyCSystemTest` passes end-to-end (real Aeron MDC between two simulated hosts)
- [ ] `TopologyDSystemTest` passes end-to-end (precondition: `market.session.mode = COLD_SPARE` + `SessionColdSpareController` landed in `market-session`; open a sibling task if not)
- [ ] `RollingDeploySystemTest` passes with zero rejected orders measured at the FIX wire
- [ ] `FailoverRtoSystemTest` measures + asserts RTO under the SLO from T-0076
- [ ] `MigrationDuringTradingSystemTest` passes at 200 orders/sec; per-instrument invariants (monotonic seq, no dup fills, no lost orders) verified
- [ ] `ChaosScenariosNightlyTest` lands as `@Tag("nightly")` and is excluded from default surefire run

**Out of scope** (open as separate tasks if/when needed):
- mTLS auth between CLI/coordinator/agent
- Realistic dashboard JSON for B/C/D/E + Loki forwarding (operational artefacts, not test coverage)
- Operational runbooks
- Network-partition simulations under emulated jitter / link loss (needs IT infrastructure beyond per-fork process spawning)

**Relates to:** T-0091 (blocker — coordinator entry point + Topology B smoke), T-0089 (Topology D session bind path), T-0076 (failover RTO SLO), T-0017 (sparse instrument universe — distinct workstream, not blocking)

**Origin:** session 2026-05-14 — follow-on to T-0091 capturing the remaining F-036 system-test surface in one task; can be sliced into per-test tasks if execution prefers smaller chunks.

---

### T-0078 Measure production-hardware SLOs — deferred until production hardware is available

id: T-0078
feature: none
component: C-MATCH, C-SESSION, C-MARKETDATA, C-RFQ, C-AUDIT, C-ADMIN, C-TEST
tags: performance, slo, latency, measurement, production-hardware, deferred
blocked-by: []
created: 2026-05-12
updated: 2026-05-12

Run every dev-hardware measurement from T-0071..T-0077 against a production-class environment per `benchmark-spec.md` (x86-64 ≥ 4 dedicated cores, DDR4-3200, NVMe SSD, Linux ≥ 5.15, `tcp_nodelay`, CPU affinity / `isolcpus` / `nohz_full`, kernel tuned for low-jitter, 10 GbE or better, ZGC + `AlwaysPreTouch`). Populate the production-hardware columns in `performance-targets.md §9` and validate the production-tier SLOs.

**Why this task is in Blocked rather than Planned**

No production-class hardware is currently available to the project. The dev-hardware measurements (T-0071..T-0077) characterise what `SustainedThroughputIT` and CI runs measure; they do **not** validate the production-tier SLOs in `performance-targets.md`. Closing that gap requires a real, kernel-tuned Linux host.

**Implicit dependency** — this task isn't blocked on any other task; it's blocked on the **availability of production hardware**. Listed under Blocked rather than Planned to make that distinction explicit. When hardware becomes available, move to Planned and pick up after T-0071..T-0077 have characterised the dev baseline (so the prod numbers are interpretable as a delta from a known dev environment).

**Acceptance criteria**

- [ ] Production environment provisioned and documented (kernel version, CPU affinity, GC config, network setup).
- [ ] Each of T-0071..T-0077's measurement scenarios re-run on the production environment.
- [ ] `performance-targets.md §9` table populated with production-hardware numbers alongside the existing dev-hardware numbers.
- [ ] Any production SLO not met logged with a one-line root-cause analysis (most likely candidates: NUMA effects under load, network-card driver tuning, Aeron Media Driver placement in Topology B/C).
- [ ] Production-hardware multiplier vs. dev (the "5–10×" claim in §2) validated or revised in `performance-targets.md §2`.

**Origin:** dev-hardware measurement campaign against `performance-targets.md` SLOs (T-0071..T-0077) characterises only one of the two hardware baselines documented in the doc. This task closes the other half when the prerequisite hardware exists.

---

## Done

Completed tasks are archived in [`BOARD-DONE.md`](BOARD-DONE.md). When a task in `## In Progress` is completed, **append** the block at the top of `BOARD-DONE.md`'s `## Done` section (so the newest completion is first), tick its acceptance criteria, and remove it from this file.

The split keeps the active board (Planned / In Progress / Blocked) at a manageable length; the historical record lives alongside.

