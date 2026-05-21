# Design Review: Synthesis — 2026-03-17

> Synthesised from: 2026-03-17-matching.md, 2026-03-17-fix.md, 2026-03-17-rfq.md, 2026-03-17-consistency.md, 2026-03-17-pretrade.md, 2026-03-17-latency.md, 2026-03-17-architecture.md, 2026-03-17-persistence.md, 2026-03-17-marketdata.md, 2026-03-17-completeness.md

## Synthesis Report — 2026-03-17

Reviews synthesised: Matching Algorithm, FIX Standard, RFQ Workflow, Cross-Document Consistency, Pre-Trade Validation, Low-Latency Design, System Architecture, Persistence and Recovery, Market Data Pipeline, Feature Completeness
Reviewers: 10 | Blocking issues: 3 | Conditions: 59 | Clusters identified: 6 | Compound risks: 4

---

## Overall Review Status: APPROVED WITH CONDITIONS

All 10 reviewers returned APPROVED WITH CONDITIONS; none returned BLOCKED. However, three blocking actions must be resolved before any implementation starts:

1. The `MatchingCommand` wire format has conflicting size claims across features 023, 024, and `api-contracts.md`. Features 001, 007, 009, and 012 all depend on the canonical layout; implementation cannot begin until a single authoritative table exists.
2. Feature 016 (Market Phases) and Feature 008 (Cancel-on-Disconnect) contradict each other on whether `CancelAll` during an auction uncross is rejected or deferred. This is a foundational correctness question for a production exchange.
3. The sequencer's HA fencing invariant — verifying the etcd lease before each `appender.writeDocument()` call — is undocumented. A paused former-primary can write duplicate sequence numbers after the new primary has taken over, which would corrupt the command log.

All other conditions are graded into Tier 2 (correctness conditions per feature) and Tier 3 (documentation gaps) below.

---

## Tier 1 — Act Before Implementation

**[T1-1] MatchingCommand canonical wire format missing**
- Reviewers: Completeness (RQ-01, DQ-02), Architecture (allocation contract), Latency (allocation contract)
- Root cause: Features 023 and 024 each added fields to `MatchingCommand` relative to different assumed base sizes (48 bytes), while `api-contracts.md` defines the current layout as 72 bytes; no single authoritative table covers all additions.
- Symptoms:
  - Feature 023 design states "48 → 56 bytes" for `displayQty` addition.
  - Feature 024 design appends `minQty` "after existing fields" with no byte offset anchor.
  - `api-contracts.md` defines the base as 72 bytes.
  - Features 001, 007, 009, 012 all depend on the wire format; any implementation will diverge without a canonical source.
- Recommended action: Add a single definitive `MatchingCommand` field table to `api-contracts.md` listing every field, byte offset, and size — incorporating `displayQty` (Feature 023) and `minQty` (Feature 024) additions. Remove all per-feature size arithmetic and replace with cross-references to the canonical table.

---

**[T1-2] CancelAll during auction freeze — requirements contradict design**
- Reviewers: Completeness (DQ-03, CG-01), Pre-Trade (Condition 1)
- Root cause: Feature 016 Rule PH-11 compatibility table shows Cancel=Rejected during OPENING_AUCTION and CLOSING_AUCTION; Feature 016 design states CancelAll is queued and processed after uncrossing completes; these two statements are irreconcilable without an explicit exception rule.
- Symptoms:
  - Cancel-on-Disconnect can fire at any time, including during an uncross; the design defers CancelAll but the requirements reject all cancels.
  - An operator cannot predict whether a participant disconnect during an uncross will result in an immediate rejection, a deferred cancel, or a silent miss.
  - Pre-trade reviewer flagged: no mechanism exists to preserve participant cancel intent if the book is frozen.
- Recommended action: Decide one of: (a) CancelAll is a system-level exemption from the auction freeze and is always deferred until after uncrossing — add an explicit exemption row to Rule PH-11 and specify the deferred queue mechanism; or (b) CancelAll is also rejected during freeze and CoD during an uncross results in cancellation at close of auction — document the deferred mechanism in Feature 008. Update both Rule PH-11 and the Feature 008/016 designs to agree.

---

**[T1-3] Sequencer HA fencing invariant not documented — duplicate sequence number risk**
- Reviewers: Architecture (NFR N-10 gap), Persistence (standby guard gaps)
- Root cause: The architecture documents etcd lease-based leader election but does not specify that the sequencer must verify its lease before each `appender.writeDocument()` call; a paused former-primary process can resume writing after the new primary has advanced, producing duplicate sequence numbers.
- Symptoms:
  - Architecture review NFR N-10: "Sequencer does not verify its lease before each `appender.writeDocument()` call."
  - No config key `market.sequencer.lease-check-on-write` exists.
  - A paused GC or OS scheduling pause on the former primary is sufficient to trigger this scenario.
  - The matching layer passive standby relies on the command log being monotonic; duplicates would corrupt replay.
- Recommended action: Add the per-write lease check as an explicit invariant to `sequencer/overview.md` and ADR 010: "Before each `appender.writeDocument()` call, the sequencer must verify that its fencing token still matches the current etcd lease token; if not, it must abort and exit." Add config key `market.sequencer.lease-check-on-write` (default `true`) to the config schema.

---

## Tier 2 — Resolve Before Feature Complete

**[T2-1] RFQ state diagrams missing multiple reachable transitions**
- Reviewers: RFQ (Conditions 1–4, 7; Gaps 1–2)
- Root cause: Multiple state transitions specified in requirements text and rules are absent from both the `domain-model.md` state diagram and the `requirements.md` mermaid diagram, creating a gap between what is specified and what an implementer would build from the diagrams alone.
- Symptoms:
  - `OPEN → EXECUTED` arc missing from both diagrams for AUTO_BEST mode and W-3 + HIT_LIFT paths.
  - `OPEN → EXPIRED` eager-expiry arc (all dealers terminal before timer) absent from `domain-model.md` transition table.
  - `QUOTES_PRESENTED → EXPIRED` arc for selection timer (Rule TE-8) absent from both diagrams.
  - `QUOTES_PRESENTED → EXPIRED` when last ACTIVE_TRADEABLE quote is withdrawn mid-session underdefined.
  - W-3 HIT_LIFT implicit `OPEN → EXECUTED` transition not shown or specified as a rule.
- Recommended action: Update both state diagrams in `domain-model.md` and `requirements.md` to add: `OPEN --> EXECUTED : AUTO_BEST + window close`, `OPEN --> EXECUTED : W-3 + HIT_LIFT`, `OPEN --> EXPIRED : all dealers terminal`, `QUOTES_PRESENTED --> EXPIRED : selection timer (TE-8)`, and `QUOTES_PRESENTED --> EXPIRED : last ACTIVE_TRADEABLE withdrawn`. Add corresponding rows to the domain-model transition table.

---

**[T2-2] Sequencer HA — RFQ engine command log location unspecified**
- Reviewers: Architecture (HA Assessment — RFQ Engine gap)
- Root cause: The architecture does not state whether the RFQ engine has its own Chronicle Queue command log (requiring its own sequencer and etcd lease) or shares the matching sequencer log (requiring documented command interleaving protocol).
- Symptoms:
  - ADR 009 and ADR 010 address the matching sequencer but are silent on the RFQ sequencer.
  - Feature 011 design describes the RFQ processor as "schema-agnostic" but does not specify log ownership.
  - Without this, Topology B/C HA for the RFQ engine cannot be designed or implemented.
- Recommended action: Add an explicit statement to ADR 009 specifying whether the RFQ engine uses a shared or independent command log. If independent, specify the sequencer module, lease identity, and Chronicle Queue directory config key. If shared, document the command type discrimination mechanism in the log format and confirm `RfqCommand.venueType` field is present in the SBE schema.

---

**[T2-3] SC-07 Cancel-on-Disconnect 1-second SLA is unachievable with FIX heartbeats**
- Reviewers: Architecture (NFR/SC gap)
- Root cause: QuickFIX/J heartbeat-based TCP drop detection has a minimum detection latency of `HeartBtInt` seconds (typically 10–30 s); the 1 s CoD SLA in SC-07 cannot be met without an out-of-band keepalive mechanism.
- Symptoms:
  - No TCP keepalive (`SO_KEEPALIVE`, `tcp_keepalive_time`) configuration is specified.
  - SC-07 is a published success criterion; claiming 1 s without a mechanism is a certification risk.
- Recommended action: Either revise SC-07 to "≤ `HeartBtInt` + 5 s" (realistic bound), or add explicit TCP keepalive configuration (`SO_KEEPALIVE`, `tcp_keepalive_time=1`) to `build-and-test.md` §6 and document it as the out-of-band detection mechanism that achieves sub-second disconnect detection independently of FIX heartbeats.

---

**[T2-4] Recovery — IOC/FOK crash mid-sweep produces duplicate event log entries**
- Reviewers: Persistence (Condition 4, Gap 3)
- Root cause: If the matching process crashes during an IOC/FOK sweep — after appending partial fill events to the event log but before advancing the watermark — replay re-executes the sweep and re-appends the same fill events; the event log contains duplicates that the audit consumer will process twice.
- Symptoms:
  - P-17 (session layer `eventSeqNo` dedup) protects the live outbound path but not the event log itself.
  - No documented per-fill dedup mechanism in the audit consumer.
  - The correctness of post-crash audit records is undefined for this scenario.
- Recommended action: Document one of: (a) the matching layer skips event log appends for commands with `seqNo <= last-applied` during replay — preventing duplicate log entries (preferred); or (b) the event log is append-only and the audit consumer must apply its own `eventSeqNo`-based dedup guard, specifying how the audit consumer obtains the dedup window boundary.

---

**[T2-5] Recovery — GTD expiry at crash time has no feature-level rule or AC**
- Reviewers: Persistence (Gap 4)
- Root cause: The architecture document notes "orders whose `expireAt` has already passed are expired immediately on recovery" but neither Feature 009 nor Feature 014 captures this as a rule or acceptance criterion; an implementer reading only the feature documents will miss it.
- Symptoms:
  - No AC in Feature 009 or Feature 014 covering GTD expiry during recovery.
  - An expired GTD order could survive recovery as a resting order and fill against a new counterparty — a silent correctness defect.
- Recommended action: Add a rule and at least one AC to Feature 009 (or Feature 014): "During recovery, after snapshot load and command log replay and before the Logon gate opens, `GtdExpiryMonitor` must cancel all GTD orders whose `expireAt` has elapsed. Cancellation events must be appended to the event log and processed by the session layer before Logon is permitted."

---

**[T2-6] Session layer recovery ordering constraint absent from Feature 009**
- Reviewers: Persistence (Condition 3, Cross-Feature Inconsistency 1), Architecture (threading lifecycle)
- Root cause: Feature 014 (AC-SL-17) specifies that event log catch-up must not begin until the matching layer emits its `RECOVERED` signal, but Feature 009's recovery orchestration section describes session layer recovery steps with no mention of this constraint.
- Symptoms:
  - A developer reading Feature 009 alone will implement a session layer that begins catch-up before the matching layer has completed replay, permanently missing in-flight fills.
  - The constraint only appears in Feature 014, making it invisible to the Feature 009 implementer.
- Recommended action: Add a cross-reference note in Feature 009's session-layer recovery subsection: "Session layer event log catch-up must not begin until `RecoveryHealthIndicator` reports `RECOVERED` on the matching layer (see Feature 014 AC-SL-17)."

---

**[T2-7] FIX port routing for RFQ messages incorrectly labels order entry port**
- Reviewers: FIX (Condition 2, Condition 6)
- Root cause: `api-contracts.md` inbound table routes `QuoteRequest`, `Quote`, `QuoteResponse`, and `QuoteCancel` to "Port A (order entry / RFQ)", contradicting Feature 011 Rule RF-FIX, ADR 009, and the version-overview reference.
- Symptoms:
  - Outbound table also routes `QuoteStatusReport` and `QuoteRequestReject` to Port A.
  - `QuoteStatusReport` outbound description incorrectly includes "trade execution confirmation" — per Feature 011 Rule TE-1, trade execution uses `ExecutionReport (35=8, ExecType=Trade)`.
  - Implementers will wire RFQ handlers into the order-entry acceptor, causing port and session isolation violations.
- Recommended action: Correct all RFQ message port annotations in `api-contracts.md` to "B-RFQ (RFQ port, default 9879)". Fix the `QuoteStatusReport` description to: "Quote submission confirmation; rejection notifications; RFQ lifecycle state notifications." Add cross-port rejection rules: order-entry port rejects `QuoteRequest` with `BusinessMessageReject (35=j, BusinessRejectReason=3)`; RFQ port rejects `NewOrderSingle` identically.

---

**[T2-8] market-admin HA fencing not documented for Topology B/C**
- Reviewers: Architecture (Condition 3)
- Root cause: `market-admin` is embedded in `market-app` but no failover or lease model is described for the admin port in Topology B/C; a passive standby must not accept admin commands while passive.
- Symptoms:
  - Admin commands sent to a passive standby could alter configuration state (e.g., halt an instrument) without being applied to the active primary.
  - No config key, lease gate, or `isHeld()` check is documented for the admin port.
- Recommended action: Document the fencing mechanism for the admin port in the `market-admin` component overview: admin commands must be gated by the same etcd lease held by the matching layer; a passive standby must reject admin commands with an appropriate error response.

---

**[T2-9] Stop-trigger fan-out is unbounded — no per-trigger-price cap**
- Reviewers: Latency (Condition 1, Unbounded Work Risk U-1), Matching (Condition 7)
- Root cause: The cascade depth limit (default 8) bounds recursive re-triggering but not fan-out; if N stop orders share the same trigger price, all N are submitted inline on the matching thread before the next inbound command is dequeued; N is unbounded in v1.
- Symptoms:
  - For N=500 stops at one price level, the matching thread is occupied for O(500 × sweep_work) before returning to the inbound queue.
  - No operator configuration guide warns of stop-order density as a latency risk.
  - Combined with `BookChanged` depth traversal (Unbounded Risk U-2), a concentrated stop position can spike matching-thread latency by orders of magnitude.
- Recommended action: Add `market.matching.stop-trigger-fan-out-limit` as a first-class configuration key to Feature 007 with a stated default (suggested: 50). Document that stops beyond the cap within one trigger call are deferred using the same mechanism as cascade deferral. Add a worst-case latency note to the operator configuration guide.

---

**[T2-10] `OrdRejReason=5` incorrectly scoped in api-contracts.md**
- Reviewers: FIX (Condition 1)
- Root cause: `api-contracts.md` error table lists `OrdRejReason=5 (Unknown order)` in a context implying it can appear on a `NewOrderSingle` reject; FIX 4.4 reserves this code for cancel/cancel-replace requests referencing unknown orders only.
- Symptoms:
  - A strict FIX 4.4 client will flag this as a protocol violation on a NOS reject.
- Recommended action: Clarify in `api-contracts.md` that `OrdRejReason=5` is only emitted in response to `OrderCancelRequest` and `OrderCancelReplaceRequest`. `ExecType=Rejected` on a `NewOrderSingle` must never carry `OrdRejReason=5`.

---

**[T2-11] `QuoteRejectReason` (tag 300) values incomplete in api-contracts.md**
- Reviewers: FIX (Condition 3)
- Root cause: `api-contracts.md` documents only value `4=TooLateToEnter` for tag 300; Feature 011 actively uses values 5, 6, and 9 but the field table labels them "future extensions."
- Symptoms:
  - Implementers reading `api-contracts.md` will not emit the required reject reason values.
  - Client certification tests against the published field table will fail.
- Recommended action: Update the `QuoteRejectReason` field definition to enumerate all four current values (4, 5, 6, 9) as active, removing the "future extension" label.

---

**[T2-12] `OrderContextStore` compaction strategy has no config key or default**
- Reviewers: Architecture (Condition 4)
- Root cause: Feature 009 Rule P-16 documents two compaction strategies (Option A: market-close; Option B: periodic for 24/7 markets) but does not define a config key for operator selection or specify a default.
- Symptoms:
  - 24/7 market operators cannot configure Option B without undocumented parameters.
  - `MarketConfigValidator` cannot enforce a valid selection.
- Recommended action: Define config key `market.session.context-log-compaction-strategy` with enum values `MARKET_CLOSE` (default) and `PERIODIC`. Add it to the config schema table (§5) and to `MarketConfigValidator`.

---

**[T2-13] Drop-copy port config key absent from config schema**
- Reviewers: Architecture (Condition 5)
- Root cause: `api-contracts.md` specifies port C for `TradeCaptureReport (AE)` but no config key for the drop-copy port appears in the architecture config schema (§5).
- Recommended action: Add `market.drop-copy.port` to the config schema table (§5) with a documented default value.

---

**[T2-14] `recovery-timeout-seconds` scope is ambiguous**
- Reviewers: Architecture (Condition 7)
- Root cause: The config key is documented but it is unclear whether it governs only matching-layer snapshot+replay, or also `OrderContextStore` rebuild, event log catch-up, and RFQ engine replay.
- Recommended action: Document the scope explicitly. If it is a single global timeout, enumerate all phases it covers. If phases need independent timeouts, define per-phase keys.

---

**[T2-15] Aeron version not pinned in dependency table**
- Reviewers: Architecture (Condition 8)
- Root cause: Aeron appears in Topology C transport but no version is pinned in `dependency-management.md` or the Maven BOM; client and media driver versions must match exactly.
- Recommended action: Pin a specific Aeron version in `dependency-management.md` and the Maven BOM. Add a note that the media driver jar must be deployed at the identical version.

---

**[T2-16] Feature 013 HA design references `35=X` (incremental refresh) with no backing specification**
- Reviewers: Market Data (Condition 1), Completeness (RQ-04)
- Root cause: Feature 013 design sequence diagrams include `MarketDataIncrementalRefresh (35=X)` in post-reconnect flows; Feature 006 specifies only `35=W`; Feature 026 (Incremental Market Data) has no requirements or design.
- Symptoms:
  - Subscribers reading the HA reconnect flow will expect `35=X` updates they will never receive.
  - Feature 013 is marked "Needs Work" in the readiness table as a result.
- Recommended action: Remove `35=X` references from Feature 013 sequence diagrams and restrict post-reconnect flows to `35=W` snapshot-only behaviour. Add a note: "Incremental refresh (35=X) is deferred to Feature 026."

---

**[T2-17] `DepthCache` staleness on pool exhaustion not captured in requirements**
- Reviewers: Market Data (Condition 2)
- Root cause: When the `BookChanged` buffer pool is exhausted, `DepthCache` is not updated; a subscriber who re-subscribes during an exhaustion window receives a stale snapshot with no indication. Rule D-04 makes no qualification for the exhaustion case.
- Recommended action: Add a caveat to Rule D-04 (or a new rule) explicitly stating that `DepthCache` reflects the last successfully delivered `BookChanged` event, not necessarily the current book state, during pool exhaustion periods. Add an acceptance criterion.

---

**[T2-18] `TRADING_STATUS` field group omission silently suppresses halt notifications**
- Reviewers: Market Data (Condition 3)
- Root cause: Without `TRADING_STATUS` in the configured field groups, phase-change events produce no market data notification; all subscribers continue receiving depth-of-book snapshots with no halt flag, potentially misleading them into believing the market is still active.
- Recommended action: Add an operator guidance rule or startup validation warning: if `TRADING_STATUS` is not in configured field groups, emit a WARN at startup stating that instrument halt notifications will not be broadcast to market data subscribers.

---

**[T2-19] Pre-trade pool sizing uses per-session cap, not aggregate across sessions**
- Reviewers: Pre-Trade (Interaction Risk IR-4)
- Root cause: `market.matching.order-state-pool-size` defaults to `max-resting-orders` (a per-session limit); with N sessions each holding M orders on the same instrument, the pool can be exhausted during normal operation.
- Recommended action: Document that `order-state-pool-size` must be configured as `(number of sessions) × max-resting-orders` per instrument. Add a startup warning in `MarketConfigValidator` if pool size is below an estimate of the aggregate.

---

**[T2-20] Shutdown race: `SnapshotScheduler` Spring `@Scheduled` bean vs. manual drain sequence**
- Reviewers: Architecture (Threading Model Gap 2)
- Root cause: Spring's executor shutdown may race with the manual drain sequence in `market-app`'s shutdown hook; an in-progress snapshot at shutdown time can be interrupted before flushing, causing the next startup to replay from an older snapshot.
- Recommended action: Add an explicit `SnapshotScheduler.awaitCurrentSnapshot()` call to the drain sequence in `market-app` before the event log is closed.

---

**[T2-21] `audit-log-retention-days` minimum constraint missing from config schema**
- Reviewers: Architecture (Condition 6)
- Root cause: `framework-patterns.md` documents a 2-day minimum but the constraint is absent from config schema §5.8 and `MarketConfigValidator`.
- Recommended action: Add `audit-log-retention-days` to config schema §5.8 with `minimum: 2`. Add the lower-bound check to `MarketConfigValidator`.

---

**[T2-22] `WatermarkStore` write failure policy and file path config key not documented**
- Reviewers: Persistence (Condition 1, Gap 1, Configuration Gaps)
- Root cause: Every other durable file has an explicit fsync choice and failure policy; `WatermarkStore` has neither, and its path has no config key. A stale watermark causes P-02 replay but the degraded mode is invisible to operators.
- Recommended action: Add a write failure policy statement (recommend: no-fsync, P-02 backstop), an fsync choice statement, and config key `market.persistence.matching-watermark-path` with a documented default.

---

**[T2-23] `BookChanged` log path for Topology B absent from configuration tables**
- Reviewers: Market Data (Configuration Gap 4), Persistence (Configuration Gaps)
- Root cause: `market.market-data.book-changed-log-dir` appears only in Feature 013 design text, not in any configuration table. This is a required Topology B parameter with no documented default.
- Recommended action: Add `market.market-data.book-changed-log-dir` to both the Feature 006 and Feature 013 configuration tables with a documented default.

---

**[T2-24] Log4j2 async queue full policy not documented for matching-thread-adjacent appenders**
- Reviewers: Architecture (Low Latency Risk 3)
- Root cause: If the audit appender is on the matching thread's logging path and the Log4j2 async ring buffer fills, the default `asyncQueueFullPolicy` will block the matching thread, violating latency NFRs.
- Recommended action: Add to `framework-patterns.md`: "All Log4j2 appenders on any path that can be called from the matching thread must be configured with `asyncQueueFullPolicy=Discard`."

---

**[T2-25] `RfqRegistry` (`LongHashMap`) not confirmed as pre-sized to `max-concurrent-rfqs`**
- Reviewers: Latency (Allocation Risk 4)
- Root cause: `LongHashMap<RfqProcessor>` may rehash if initial capacity is below `max-concurrent-rfqs`, violating the NFR N-10 allocation-free requirement for Topology B/C.
- Recommended action: Add a sentence to Feature 011 design.md confirming that `RfqRegistry` is constructed with initial capacity equal to `market.rfq.max-concurrent-rfqs`.

---

## Tier 3 — Documentation Gaps

| # | Area | Reviewer(s) | Gap | Recommended Fix |
|---|------|-------------|-----|-----------------|
| DG-01 | Matching | Matching | HOLD + COLLAR: fill price when resting held market order matches arriving limit not spelled out as symmetric Rule R3 | Add one sentence to Edge Cases: fill price is arriving limit's limit price; no collar check on that fill |
| DG-02 | Matching | Matching | HOLD mode FIFO: two held market orders waiting for same arriving limit — FIFO governs which fills first, not explicitly confirmed | Confirm in requirements: FIFO ring-buffer ordering governs; both cannot fill same arriving limit if insufficient qty |
| DG-03 | Matching | Matching | COLLAR + REJECT_IF_EMPTY: book non-empty but collar excludes all resting orders — REJECT_IF_EMPTY does not fire, but only implicitly documented | Add sentence to Rule R8: non-empty-but-collar-excluded books produce ExecType=Cancelled via Rule R9, not REJECT_IF_EMPTY |
| DG-04 | Matching | Matching | COLLAR + REJECT_IF_EMPTY cold start: intra-matching-layer precedence between the two checks when both active and book empty not stated | State REJECT_IF_EMPTY evaluated before collar reference check |
| DG-05 | Matching | Matching | Stop + REJECT_IF_EMPTY: triggered stop-market with empty book emits ExecType=Cancelled (not Rejected) because trigger-New already emitted — not documented | Add rule to Feature 007 |
| DG-06 | Matching | Matching | SMP CANCEL_RESTING ExecType=Cancelled for resting order: uses standard orderId → OrderContext lookup path — not stated | State in Rule R6 or IOC-4 |
| DG-07 | Matching | Matching | Price-level cap cancel/replace to an existing level: cap check trivially passes — not explicitly stated | Add: "If destination price is an existing level, no new level is created and the cap check passes trivially" |
| DG-08 | Matching | Matching | FOK dry-run failure always emits ExecType=Cancelled (never Rejected) — protocol reference ambiguity could cause developer second-guessing | Add explicit note to Rule FOK-2 |
| DG-09 | Matching | FIX, Matching | Dual ExecType=New stop trigger: client handling expectation and OrdType field change as distinguishing signal not in api-contracts.md | Add client integration guidance to `api-contracts.md` |
| DG-10 | Matching | Matching | PRESERVE_ON_DECREASE_ONLY: preservation applies only to qty decreases, never to price field changes — not explicitly stated | Add explicit statement to PRESERVE_ON_DECREASE_ONLY description |
| DG-11 | Matching | Matching | Deferred stop may rest indefinitely if trigger level never re-crossed — should be documented as by-design | Add statement; note operational visibility via getDeferredStopCount() metric |
| DG-12 | FIX | FIX | Heartbeat miss threshold (TestRequest send count, disconnect threshold) not numerically specified | Document QFJ session timeout parameters operators may tune |
| DG-13 | FIX | FIX | PossDupFlag=Y replay: D-1 ClOrdID dedup check should be bypassed — not documented | State that D-1 is skipped when PossDupFlag=Y |
| DG-14 | FIX | FIX | orderId 48-bit counter overflow guard not documented | Document guard behavior at counter exhaustion |
| DG-15 | FIX | FIX | OrderContextStore accessed only from single session-layer consumer thread — thread-safety invariant not stated | State single-thread access invariant explicitly |
| DG-16 | FIX | FIX | CoD gate interaction: PendingCancelAll (order-entry) and PendingWithdrawAll (RFQ) for same participant on both ports — no interaction confirmed | Confirm no interaction or document gate dependency |
| DG-17 | FIX | FIX | Stop trigger report routing after session reconnect (CoD=false scenario) not specified | Document: same routing as fill reports — via ResendRequest on reconnect |
| DG-18 | FIX | FIX | api-contracts.md does not explicitly state both ports use FIX 4.4 (checklist preamble says "FIX 4.2") | Add explicit statement in api-contracts.md §1 |
| DG-19 | RFQ | RFQ | NEGOTIATING + COVER: behavior when requester sends COVER while in NEGOTIATING state undefined | Add rule: reject COVER while NEGOTIATING with BusinessMessageReject |
| DG-20 | RFQ | RFQ | Per-dealer COUNTERED → ACTIVE_TRADEABLE transition not in per-dealer state table | Add to domain model Quote States table |
| DG-21 | RFQ | RFQ | NEGOTIATING timer expiry: whichever timer fires first should cancel the other — not stated | Add note to Rule NEG step 6 |
| DG-22 | RFQ | RFQ | ValidUntilTime == windowCloseTime tie-break: window close must cancel per-quote timer before snapshot — stated in prose but not as implementation invariant | Add invariant: "On window close, QuoteWindowManager cancels all per-quote expiry timers before invoking QuoteCollector.snapshotActiveQuotes()" |
| DG-23 | RFQ | RFQ | Requester-PASS (TE-6) should emit RFQ_CANCELLED not RFQ_EXPIRED | State explicitly in Rule TE-6 |
| DG-24 | RFQ | RFQ | WEIGHTED strategy has no per-instrument override | Document limitation or add per-instrument weight config keys |
| DG-25 | RFQ | RFQ | Duplicate QuoteRequest from same requester+instrument while one is active: no rule | Add Rule RF-D-2: concurrent RFQ limit per requester+instrument (configurable, default 1) |
| DG-26 | RFQ | RFQ | done-away-notification=false default diverges from industry standard (Bloomberg TSOX, Tradeweb default to done-away=on) | Document divergence; consider default=true for production venues |
| DG-27 | RFQ | RFQ | quote-type.default=INDICATIVE + execution-mode=AUTO_BEST is soft WARN; all RFQs silently expire if warning missed | Upgrade to startup validation error or add monitoring metric |
| DG-28 | RFQ | RFQ | W-4 (FIRST_RESPONSE) configured globally but QuoteRequest targets multiple dealers: behavior undefined | Add per-command validation preventing W-4 on multi-dealer RFQs |
| DG-29 | RFQ | RFQ | done-away-notification=true + anonymization=ANONYMOUS: AnonymizationFilter must apply to DONE_AWAY outbound messages — interaction undocumented | Document explicitly |
| DG-30 | RFQ | RFQ | selection-timeout-seconds > negotiation-timeout-seconds constraint not documented | Add operator note |
| DG-31 | RFQ | RFQ | COUNTER against ACTIVE_INDICATIVE quote: accept or reject — undefined | Add rule: reject with QuoteStatusReport, Text="Cannot counter an indicative quote" |
| DG-32 | RFQ | RFQ | Dealer re-quote after QUOTE_EXPIRED: whether dealer can re-submit for same RFQ while window OPEN not stated | Add clarification to Rule Q-S-6 |
| DG-33 | RFQ | RFQ | Requester disconnect from EXECUTED state: trade already committed, RfqTradeReporter must emit regardless — not stated | Add note to Rule DC-1 |
| DG-34 | RFQ | RFQ | Dealer QuoteCancel during QUOTES_PRESENTED: permitted; if last ACTIVE_TRADEABLE withdrawn, RFQ moves to EXPIRED | Add to Rule Q-S-3 |
| DG-35 | RFQ | RFQ | No QuoteStatusReport(Active) acknowledgement to requester on QuoteRequest submission — non-standard | Add QuoteStatusReport(QuoteStatus=16 Active) to requester immediately after NEW_RFQ processed |
| DG-36 | Consistency | Consistency | features/_index.md: Feature 003 AC count states 24, actual is 25 | Update to 25 ACs |
| DG-37 | Consistency | Consistency | features/_index.md: Feature 006 AC range states AC-MD-01..52, highest is AC-MD-53 | Update range to AC-MD-01..53 |
| DG-38 | Consistency | Consistency | features/_index.md and 011-rfq-engine/_index.md: Feature 011 AC count states 86, actual is 87 | Update both files to 87 ACs / AC-RFQ-01..87 |
| DG-39 | Consistency | Consistency | components/rfq/_index.md: states 11-component breakdown; overview.md lists 12 | Update to 12-component breakdown |
| DG-40 | Consistency | Consistency | decisions/005-persistence-recovery.md references "Topology B, C, and D" — Topology D does not exist | Change to "Topology B and C" |
| DG-41 | Consistency | Consistency | decisions/006-observability.md references "build-and-test.md §3b" — section does not exist | Change to "build-and-test.md §2 (Module Graph)" |
| DG-42 | Pre-Trade | Pre-Trade | SS-1 SELL_SHORT_EXEMPT audit path: what is logged, where, and in what format not specified | Specify log record content, destination, and retention policy |
| DG-43 | Pre-Trade | Pre-Trade | WT-1 in-flight order race: matching-layer SMP cancellation reason not surfaced as wash-trade event — possible MiFID II Article 48 gap | Clarify whether SMP cancellation reason is visible to client in execution report |
| DG-44 | Pre-Trade | Pre-Trade | N-2F fill-notification update path conditionality not stated | State all fill-notification paths are only wired when corresponding feature is configured |
| DG-45 | Pre-Trade | Pre-Trade | Iceberg refill bypasses pre-trade checks — not documented | Document that iceberg refill is an internal matching-layer event that bypasses pre-trade |
| DG-46 | Pre-Trade | Pre-Trade | GTD far-future ExpireDate: no max-gtd-days guard; entries sit in GtdExpiryMonitor indefinitely | Add optional market.pre-trade.max-gtd-days config; document Topology A restart caveat |
| DG-47 | Pre-Trade | Pre-Trade | C-1 stop-limit price relationship on C/R: should explicitly cover the case where only one price component changes | Clarify in CR-1 |
| DG-48 | Pre-Trade | Pre-Trade | I-1 (TradingState) applicability to Quote and QuoteResponse for in-progress RFQ not specified | Document policy: I-1 applies to new Quote submissions after halt, or existing sessions run to completion |
| DG-49 | Latency | Latency | Feature 006 depth traversal description references TreeMap APIs — actual data structure is SortedLongKeyMap | Update Feature 006 "Publish Path step 2" to reference SortedLongKeyMap iteration |
| DG-50 | Latency | Latency | latencySampleRate default not documented; no config key defined; risk of N=1 in production | Add market.metrics.latency-sample-rate to Feature 010 with default (e.g., 1000); note N=1 prohibited in production |
| DG-51 | Latency | Latency | PositionStore/DailyVolumeStore synchronized contention: future migration target to LongAdder sharding not noted | Add brief note |
| DG-52 | Latency | Latency | FOK dry-run traversal worst case not documented | Add note to Feature 003 design.md: O(levels × orders-per-level), bounded by max-price-levels-per-instrument |
| DG-53 | Latency | Latency | ClobMatchingEngine monomorphism as deployment constraint not stated | Add: only one MatchingEngine implementation may be loaded per InstrumentProcessor JVM |
| DG-54 | Architecture | Architecture | Two data flows missing: reference price cold-start (§3.18) and OrderContextStore two-phase rebuild (§3.19) | Add as §3.18 and §3.19 in architecture.md |
| DG-55 | Architecture | Architecture | FIX session reset policy (ResetOnLogon) for failover scenario not documented | Document in session layer component overview |
| DG-56 | Architecture | Architecture | Thread affinity pinning (isolcpus, taskset/AffinityLock) not documented as Topology B/C deployment requirement | Add to build-and-test.md §6 |
| DG-57 | Architecture | Architecture | OrderState byte footprint not documented; required for heap sizing formula | Document in java-conventions.md |
| DG-58 | Architecture | Architecture | Chronicle Queue fsync mode (OS page cache vs. msync) not specified | Document with durability semantics |
| DG-59 | Architecture | Architecture | BookChanged pool queue type not confirmed as SpscArrayQueue; market-data broadcast non-blocking write policy undocumented | Confirm queue type; document drop-on-full policy |
| DG-60 | Architecture | Architecture | Matching layer HA: maximum lag between active and passive standby not bounded or documented | Add worst-case catch-up time to RTO breakdown |
| DG-61 | Architecture | Architecture | Market-data HA: snapshot-on-failover (full 35=W to all subscribers before resuming) not documented as HA invariant | Add as explicit HA invariant |
| DG-62 | Architecture | Architecture | audit-log-retention-days minimum=2 not in config schema §5.8 or MarketConfigValidator | Add to §5.8 with minimum: 2 |
| DG-63 | Persistence | Persistence | Standby watermark guard: two-day floor is sole guard against segment deletion for offline standby — not documented as explicit accepted risk | Document as risk register entry (R-007) or add standby watermark tracking per P-07a pattern |
| DG-64 | Market Data | Market Data | MDEntryType=B (TradeVolume) is a non-standard FIX 4.4 extension; not disclosed as a deviation | Document as FIX 4.4 deviation in api-contracts.md with "must be disclosed during FIX client certification" note |
| DG-65 | Market Data | Market Data | I/O thread crash handling not specified: no rule covers I/O thread restart or subscriber notification | Add rule and AC covering I/O thread crash behavior |
| DG-66 | Market Data | Market Data | Coalescing counter (AC-MD-13) semantics ambiguous: per-overwrite or per-EAGAIN? | Clarify in AC-MD-13 that counter increments once per slot overwrite event |
| DG-67 | Market Data | Market Data | market.market-data.relay.count has no enforcement semantics and no metric references it | Remove or specify the metric/alert that uses it |
| DG-68 | Market Data | Market Data | Relay subscriber assignment described as "round-robin" but algorithm is "fewest current subscribers" (least-loaded) | Correct naming in Rule D-09, AC-MD-17, and relay design section |
| DG-69 | Market Data | Market Data | Aeron stream URI and buffer size for Topology C BookChanged delivery not in any configuration table | Add market.market-data.aeron.* parameters to Feature 013 configuration table |
| DG-70 | Market Data | Market Data | BookChanged buffer size formula in component overview omits ORDER_COUNT variant; api-contracts.md is authoritative | Update component overview to include both variants |
| DG-71 | Completeness | Completeness | Five feature _index.md files (005, 006, 008, 009, 010) falsely claim design.md "not yet written" | Correct the design-complete flag in each |
| DG-72 | Completeness | Completeness | Feature 020 design.md states ACs AC-KS-01..24 (24); requirements.md defines AC-KS-01..26 (26) | Update design.md count from 24 to 26 |
| DG-73 | Completeness | Completeness | Feature 011 missing AC for AUTO_BEST + REQUESTER_CLOSE startup rejection (CG-05) | Add AC covering this startup validation |
| DG-74 | Completeness | Completeness | Feature 009 missing AC for planned handoff watermark continuity (CG-04) | Add AC: standby watermark position matches primary's last written watermark |
| DG-75 | Completeness | Completeness | Feature 023 DISPLAY_FIRST multi-level sweep: behavior when aggressive order moves to second price level while first level has pending refills not specified | Add one sentence covering this edge case |

---

## Cross-Cutting Compound Risks

**[CR-1] Sequencer duplicate-sequence + IOC/FOK crash + audit consumer no dedup = corrupt audit trail**
- Contributing issues: T1-3, T2-4, DG-63
- Combined risk: If the sequencer writes a duplicate sequence number (T1-3) and the matching layer re-processes the affected command, the partial fill events from the first run plus the complete fill events from replay produce a doubly-counted audit record. T2-4 establishes that mid-crash IOC/FOK commands already produce duplicate event log entries within a single instance; the sequencer fencing gap means this can also occur across primary/standby failover. The audit consumer has no documented dedup mechanism for either case. The combined effect is a silent trade-report inflation that could trigger regulatory reporting violations.
- Assessment: BLOCKING — T1-3 and T2-4 must both be resolved before Topology B/C persistence implementation begins.

---

**[CR-2] Stop fan-out (T2-9) + BookChanged depth traversal + market-data pool exhaustion = compounding matching-thread stall during market stress**
- Contributing issues: T2-9 (stop fan-out unbounded), Latency Unbounded Risk U-2 (BookChanged depth traversal), Market Data Condition 2 (DepthCache staleness on pool exhaustion)
- Combined risk: A sweep crossing a price level with N=500 stop orders triggers all 500 re-submissions. Each triggered fill emits a `BookChanged` event with full depth traversal. If the `BookChanged` pool exhausts during this burst, `DepthCache` becomes stale and subscribers receive stale snapshots with no indication. These three effects co-occur exactly during market stress events — large stop clusters, fast markets — when accuracy and low latency matter most.
- Assessment: HIGH — T2-9 (fan-out cap) addresses the root cause; resolving it mitigates the cascade. T2-17 (DepthCache staleness AC) and the depth cap advisory should be addressed in concert.

---

**[CR-3] CancelAll auction freeze contradiction (T1-2) + CoD detection SLA gap (T2-3) = undefined behavior on participant disconnect during uncross**
- Contributing issues: T1-2, T2-3
- Combined risk: If a participant disconnects during an auction uncross, two unresolved questions collide: (1) whether CancelAll is deferred or rejected (T1-2), and (2) whether disconnect is detected within 1 second or within `HeartBtInt` + 5 s (T2-3). If detection is slow and CancelAll is rejected (one interpretation of T1-2), the participant's orders survive the uncross and execute without the participant's knowledge. If CancelAll is deferred, the deferred queue depth during a large uncross is unbounded. Either outcome can be a regulatory problem.
- Assessment: HIGH — T1-2 must be resolved first; T2-3 (SC-07 revision) should be resolved concurrently.

---

**[CR-4] MatchingCommand wire format conflict (T1-1) + iceberg refill pre-trade bypass = undefined field handling at refill time**
- Contributing issues: T1-1, DG-45
- Combined risk: Features 023 and 024 each add fields to `MatchingCommand` (T1-1); iceberg refill bypasses pre-trade (DG-45). If the wire format is not canonicalized before implementation, the synthetic `MatchingCommand` constructed for a refill — from pool-resident `OrderState` — may use stale or incorrect field offsets for `displayQty` and `minQty`. The pre-trade bypass means there is no second validation opportunity. The defect would be silent: the refill executes with wrong field values at the correct offset.
- Assessment: HIGH — no correctness bug until Features 023/024 are implemented, but T1-1 must be resolved first regardless.

---

## Coverage Blind Spots

The following areas were not deeply reviewed by any of the 10 reviewers and may carry undetected risks:

- **Feature 016 auction uncrossing algorithm**: The equilibrium price calculation, allocation rules, and tied-price handling for the opening/closing auction uncross were not validated for correctness against standard exchange conventions.
- **Feature 017 TradeCaptureReport sequencing**: DQ-06 asserts aggressive fill always precedes passive fill in the event stream; this assumption was not independently validated against the multi-level sweep event ordering.
- **Feature 021 Operator Admin API authorization model**: Authentication, authorization, and audit of admin commands were not reviewed.
- **Features 018, 022, 025, 026, 028, 029 (undesigned stubs)**: No review possible; known-incomplete.
- **Java Memory Model correctness of `volatile boolean snapshotReady`**: The single-writer/single-reader JMM guarantee for snapshot phase transition was accepted by the persistence reviewer but not independently verified against happens-before rules.
- **Aeron configuration for Topology C `BookChanged` delivery**: Config gaps noted (T2-15, DG-69) but the Aeron stream topology, publication channel, and buffer sizing were not reviewed.
- **CAT/NMS reporting completeness**: Pre-trade reviewer raised whether pre-trade rejections are in the nanosecond audit trail and whether CAT NMS reporting for rejected orders is in scope; neither question was resolved in any review.
- **Short-sell locate record real-time injection**: Pre-trade reviewer raised that short-sell locates are typically intraday records, not static config; whether a real-time injection mechanism exists via Feature 021 Admin API was not confirmed.
- **QuickFIX/J version drift risk**: Architecture reviewer flagged that `market-session` declares QuickFIX/J as a compile-scope dependency; a QFJ breaking API change would break `market-session` despite it being annotation-free. Not modelled in the dependency policy.
- **`ACTIVE_INDICATIVE → ACTIVE_TRADEABLE` mid-session per-dealer transition**: RFQ reviewer identified this as missing from the per-dealer state table; no reviewer validated the full semantics of indicative-to-tradeable upgrade mid-window.

---

## Individual Review Summary

| Reviewer | Status | Blocking | Conditions | Notes |
|----------|--------|----------|------------|-------|
| Matching Algorithm | APPROVED WITH CONDITIONS | 0 | 7 | All conditions are documentation clarifications; no correctness contradictions found; 4 gaps identified |
| FIX Standard | APPROVED WITH CONDITIONS | 0 | 7 | Port routing error (Condition 2) and OrdRejReason=5 misuse (Condition 1) are highest priority; all FIX message type codes verified correct |
| RFQ Workflow | APPROVED WITH CONDITIONS | 0 | 12 | Highest condition count; multiple missing state diagram arcs affect all implementers; 6 workflow gaps; 8 configuration interaction risks |
| Cross-Document Consistency | APPROVED WITH CONDITIONS | 0 | 6 | All conditions are index/count corrections and broken references; core terminology and module names verified consistent |
| Pre-Trade Validation | APPROVED WITH CONDITIONS | 0 | 5 | No blocking issues; 8 gaps; 6 interaction risks; 6 scope questions for regulatory completeness |
| Low-Latency Design | APPROVED WITH CONDITIONS | 0 | 5 | Allocation-free hot path verified correct; stop fan-out (U-1) is operationally significant; latency sample rate gap is an implementer trap |
| System Architecture | APPROVED WITH CONDITIONS | 0 | 8 | Sequencer fencing (NFR N-10) is the most critical gap in the entire design; 2 threading lifecycle gaps; 6 HA gaps |
| Persistence and Recovery | APPROVED WITH CONDITIONS | 0 | 4 | Core persistence model well-specified; IOC/FOK crash dedup and GTD recovery must be documented before implementation |
| Market Data Pipeline | APPROVED WITH CONDITIONS | 0 | 3 | Buffer lifecycle and DepthCache ownership thoroughly specified; `35=X` HA reference and `MDEntryType=B` FIX deviation are the key findings |
| Feature Completeness | APPROVED WITH CONDITIONS | 0 | 5 conditions + 3 blocking actions | MatchingCommand size conflict and Feature 016 cancel contradiction are blocking for affected features; core features 001–017 are design-complete |
