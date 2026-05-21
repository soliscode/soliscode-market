# Design Review: Synthesis — 2026-03-14

> Synthesised from: 2026-03-14-matching.md, 2026-03-14-rfq.md, 2026-03-14-fix.md, 2026-03-14-pretrade.md, 2026-03-14-consistency.md, 2026-03-14-latency.md, 2026-03-14-persistence.md, 2026-03-14-architecture.md, 2026-03-14-marketdata.md, 2026-03-14-completeness.md

## Synthesis Report — 2026-03-14

Reviews synthesised: 2026-03-14-matching.md, 2026-03-14-rfq.md, 2026-03-14-fix.md, 2026-03-14-pretrade.md, 2026-03-14-consistency.md, 2026-03-14-latency.md, 2026-03-14-persistence.md, 2026-03-14-architecture.md, 2026-03-14-marketdata.md, 2026-03-14-completeness.md

Reviewers: 10 | Blocking issues: 4 (all from completeness) | Conditions: 82 across all reviews | Clusters identified: 9 | Compound risks: 5

---

## Overall Review Status: APPROVED WITH CONDITIONS

No individual review is BLOCKED (the completeness reviewer's four blocking items are scoped to specific features not yet in tech-design rather than to the design itself). No compound risk assessed below rises to BLOCKING level when treated in isolation. The core features (001–016) and the primary infrastructure (persistence, session, market data, RFQ) are ready for tech-design entry once Tier 1 items are addressed.

---

## Tier 1 — Act Before Implementation

### [T1-1] Feature 020 (Kill Switch) is entirely absent but is a dependency blocker

**Reviewers:** completeness

**Root cause:** Feature 020 README claims completion but neither `requirements.md` nor `design.md` exists. Features 021 (Operator Admin API) and 027 (Rate Limiting) each declare Feature 020 as a dependency in their dependency tables.

**Symptoms:**
- completeness: "No `requirements.md` or `design.md` files exist in `docs/system-design/features/020-kill-switch/`." (Blocking condition 3)
- completeness: Feature 021 and 027 both blocked by 020 (conditions 3, 6)
- pre-trade: Gap 3 recommends pointing operators to Feature 020's kill switch as the mitigation for authorisation-revocation risk (the referenced feature does not yet exist)

**Recommended action:** Create `features/020-kill-switch/requirements.md` and `features/020-kill-switch/design.md`. Minimum content: the kill-switch command interface (session-level cancel-all, instrument halt, firm-level suspend), the admin API invocation path, and the interaction with Feature 021 and 027. Update the master `_index.md` status.

---

### [T1-2] Sequencer SequenceNumberStore / log-tail consistency creates a true data-loss gap

**Reviewers:** persistence, architecture

**Root cause:** The sequencer can persist sequence number N to `SequenceNumberStore` and then crash before the Chronicle Queue append completes. On restart, resume-from-N+1 skips seqNo N permanently — a command the client received no rejection for is never applied to the matching layer.

**Symptoms:**
- persistence Condition 1 / Gap 1: "A command was accepted by the sequencer (client received no rejection) but was never applied by the matching layer. Data loss."
- architecture Condition 12: "The fsync policy — whether each `SequencedCommand` is fsynced before the matching layer can read it — is not documented in the sequencer overview, the ADRs, or the architecture." (The undocumented fsync policy makes the severity of this gap unknown.)

**Recommended action:** (a) On sequencer startup, derive the effective last-assigned sequence number from `max(SequenceNumberStore value, Chronicle Queue log tail position)` and document this as the authoritative restart rule in both P-12 and ADR 010. (b) Add an explicit design decision in the sequencer overview and architecture stating the fsync policy: whether page-cache writes are accepted for the command log (and the RPO consequence) or whether per-entry fsync is required. Until the fsync decision is documented, the RPO for a machine crash is undefined.

---

### [T1-3] SessionEventLogWatermark failure-mode omission enables duplicate ExecutionReports

**Reviewers:** persistence, fix

**Root cause:** The watermark governing session-layer event replay has no specified failure-mode policy on write failure. A silent failure causes the watermark to fall behind; on restart, already-delivered fills are re-processed and duplicate ExecutionReports reach FIX clients.

**Symptoms:**
- persistence Condition 2 / Gap 2: "If the watermark write fails silently, recovery will re-process already-delivered fills and potentially issue duplicate `ExecutionReports` to FIX clients — violating correctness."
- persistence Gap 2: "P-17 / Rule P-17b guards against duplicate MatchingEvents on the SPSC hot path during failover, but that guard relies on `lastProcessedEventSeqNo` being initialised correctly from the watermark. If the watermark is stale, the dedup guard will not discard events that were already processed."
- fix Gap 7: Documents that `PossDupFlag=Y` replayed messages could incorrectly re-execute business logic (ClOrdID uniqueness rejection) if the session layer's replay position is wrong — an independent symptom of the same watermark-staleness root cause.

**Recommended action:** Add `SessionEventLogWatermark` append failure to the Feature 009 failure-mode table with policy `FATAL + terminate session process`. Document the physical storage format, file path, and update frequency. Cross-reference in Feature 005 (FIX session) PossDupFlag handling note to confirm that a stale watermark makes the dedup guard unreliable.

---

### [T1-4] `pool-exhaustion-policy` value `ALLOCATE` in architecture.md contradicts allocation-free mandate

**Reviewers:** consistency, latency, architecture

**Root cause:** `architecture.md §5.2` documents `ALLOCATE` as a valid value for `market.matching.pool-exhaustion-policy`. This value appears nowhere else in the design and directly contradicts the allocation-free hot-path mandate (constitution §3 N-03).

**Symptoms:**
- consistency Condition 5 / I-1: "`architecture.md §5.2` values listed as `REJECT` or `ALLOCATE`; all other files list `REJECT` or `THROW`."
- latency (multiple sections): Confirms allocation-free matching thread as a non-negotiable design contract.
- architecture (layer isolation): The design contract is stated in the constitution as an architectural law; a config value that silently violates it must not be documented.

**Recommended action:** Correct `architecture.md §5.2` to read `REJECT` or `THROW`. Add a note: "`ALLOCATE` is not a valid value — heap fallback on pool exhaustion is prohibited on the matching thread (constitution §3 N-03)."

---

### [T1-5] Missing Features 002 and 003 configuration sections block tech-design entry

**Reviewers:** completeness, latency (inbound queue), fix (error codes)

**Root cause:** Feature 002 (Order Lifecycle) and Feature 003 (IOC/FOK Orders) each have a `Configuration` section marked "Not yet documented." These features have config surfaces that affect `OrderContextStore` sizing, IOC/FOK collar interaction, and SMP interaction, all of which must be specified before implementation begins.

**Symptoms:**
- completeness Condition 1: "Add a `Configuration` section to Feature 002 `requirements.md`."
- completeness Condition 2: "Add a `Configuration` section to Feature 003 `requirements.md`. IOC/FOK interaction with collar, SMP, and session limits has config surface that is unspecified."
- fix Gap 3: "No complete mapping from each pre-trade validation rule to the specific `OrdRejReason` value and `Text` field content." Some of these codes are Feature 002/003 surface.

**Recommended action:** Add `Configuration` sections to Feature 002 and Feature 003 `requirements.md`. For 002: `OrderContextStore` max-entries, cleanup policy (GTC purge horizon, session-close purge). For 003: IOC/FOK interaction with `REJECT_IF_EMPTY`, collar-mode, and per-session limits.

---

### [T1-6] RFQ module definition is incomplete: WEIGHTED strategy has no config, W-3+AUTO_BEST is contradictory, and RfqProcessor pooling is undocumented

**Reviewers:** rfq, latency, architecture

**Root cause:** Three independent gaps in the RFQ module definition each prevent a portion of the module from being implemented correctly, and together indicate the RFQ feature spec is not fully resolved for Topology B/C deployments.

**Symptoms:**
- rfq Condition 2: "W-3 + AUTO_BEST combination is undefined. The requester's `QuoteResponse` simultaneously closes the window and triggers auto-execution — contradictory." (Config validation error at startup is the fix.)
- rfq Condition 3: "WEIGHTED `QuoteSelectionStrategy` has no weight configuration schema. A venue that configures `strategy=WEIGHTED` has no way to express the weights."
- latency R-2: "NFR N-10 requires `RfqProcessor` instances to be 'pooled and reset between RFQ sessions' in Topology B/C. The design documents `RfqRegistry` as removing entries on terminal state but does not describe the pool mechanism, pool size, or reset protocol."
- architecture Condition 5 (N-06): The matching-layer test seam is undocumented; by extension, the RFQ engine's test seam also lacks documentation.

**Recommended action:** (a) Add startup config validation rejecting `default-type=REQUESTER_CLOSE` combined with `execution-mode=AUTO_BEST`. (b) Add config keys for WEIGHTED strategy weights. (c) Add a design note to Feature 011 documenting the `RfqProcessor` pool mechanism, pool size, reset semantics, and exhaustion policy.

---

### [T1-7] GC collector and JVM warm-up procedure are undocumented, making N-01 unverifiable

**Reviewers:** architecture, latency

**Root cause:** NFR N-01 (≤1ms round-trip) depends on a low-pause GC collector and JIT warm-up at steady state. Neither requirement is documented anywhere in the build-and-test or framework-patterns references.

**Symptoms:**
- architecture Condition 14: "The architecture, constitution, and dependency documents do not specify the GC collector."
- architecture Condition 15: "No warm-up procedure is documented in the build-and-test reference or the operational setup."
- latency R-1: "Add a single 'allocation contract' section stating which allocations occur on the matching thread (none), on the session thread (QFJ parsing, ExecutionReport construction), and the GC strategy required (ZGC or Shenandoah must be selected)."
- latency Allocation Risk 1: "ZGC (or Shenandoah) must be selected to keep pause impact under 1 ms. A future option of replacing QFJ parsing with a zero-allocation FIX codec should be noted as a v2 path."
- latency R-7: Inbound queue overflow behaviour (reject vs. spin-wait) not documented — if a session thread spin-waits on a full queue, it blocks QFJ's callback thread and creates unbounded stall.

**Recommended action:** (a) Add a "Recommended JVM flags" section to `build-and-test.md`: `-XX:+UseZGC -XX:+ZGenerational`, `-Xms`=`-Xmx`, GC logging. (b) Add a warm-up procedure section. (c) Add an allocation contract section to `java-conventions.md`. (d) Explicitly document that a full inbound queue causes session thread to emit `ExecType=Rejected` — never spin-waits.

---

### [T1-8] SBE execType value inconsistency between api-contracts.md and java-conventions.md

**Reviewers:** architecture, consistency

**Root cause:** The `MatchingEvent` execType value for Rejected appears as `8` in the `api-contracts.md` ExecType mapping table and as `4` in the `java-conventions.md` SBE appendix. These are the two normative sources for the wire format; both cannot be correct.

**Symptoms:**
- architecture Condition 7 / Recommendation 7: "The SBE appendix in java-conventions uses `execType` values 0–6 (4=Rejected). The api-contracts ExecType mapping table uses `8` for Rejected."
- consistency BR-1: Checked and found consistent for the Cancelled value (3) — confirming the discrepancy is specifically on Rejected, not Cancelled, making it a genuine cross-document conflict.

**Recommended action:** Designate `java-conventions.md` appendix as the normative SBE value source. Audit `api-contracts.md` ExecType mapping table and correct the Rejected entry to match. Cross-check that the SBE schema file (when generated) will produce the value matching `java-conventions.md`.

---

### [T1-9] Feature 024 (Minimum Quantity Orders) missing design.md blocks tech-design entry

**Reviewers:** completeness

**Root cause:** Feature 024 has complete, production-quality requirements (24 ACs) but no `design.md`. It also declares a dependency on Feature 023 (Iceberg), which reciprocates. Without the design, the MinQty×Iceberg interaction and the data structure impact on `OrderEntry` cannot be confirmed.

**Symptoms:**
- completeness Condition 4: "BLOCKING for tech-design start on Feature 024: `requirements.md` is complete, but there is no `design.md`."
- completeness table: "Conditional — missing design.md"

**Recommended action:** Produce `features/024-minimum-quantity-orders/design.md` covering: interaction with iceberg display-quantity, interaction with CLOB sweep (MinQty re-check per fill or at submission only), `OrderEntry` field additions, and allocation impact.

---

## Tier 2 — Resolve Before Feature Complete

### [T2-1] RFQ state machine has two under-specified transitions (all-pass eager close and negotiation Counter when disabled)

**Reviewers:** rfq, fix

**Root cause:** Two RFQ state machine paths produce undefined or contradictory behaviour at runtime.

- rfq Condition 1: All-invited-dealers-pass before window fires — RFQ waits the full timer rather than transitioning to EXPIRED immediately. Undocumented design choice.
- rfq Condition 6 / Gap 4: `allow-negotiation=false` + inbound `QuoteRespType=2 (Counter)` from `QUOTES_PRESENTED` — no explicit rejection rule.

**Recommended action:** (a) Add a sub-rule to RF-LC: if all invited dealers reach a terminal per-dealer state (PASSED, WITHDRAWN, QUOTE_EXPIRED) before the window fires, advance immediately to EXPIRED. (b) Add a rule: "If `allow-negotiation=false`, a `QuoteResponse` with `QuoteRespType=2 (Counter)` in any state is rejected with `BusinessMessageReject (35=j), BusinessRejectReason=4`."

---

### [T2-2] FIX wire errors: wrong message type for quote-level rejections and wrong reason code for late quote

**Reviewers:** fix, rfq

**Root cause:** Three locations in Feature 011 design.md use `QuoteRequestReject (35=AG)` to reject a dealer's `Quote` message — the wrong message type (35=AG is a response to a `QuoteRequest`, not a `Quote`). One of these also uses `QuoteReqRejReason=3` (QuoteRequestExceedsLimit) where `4` (TooLateToEnter) is correct.

**Symptoms:**
- fix Errors 2, 3, 4 / Conditions 7, 8, 9: EV3 flowchart label, error handling table rows, AC-RFQ-07 all specify `QuoteRequestReject (35=AG)` for quote-level dealer rejections.
- rfq Condition 7 (QuoteRejectReason): Classifies RestrictedTradeable without any condition enforcement — should be explicitly noted as out of scope.

**Recommended action:** (a) Correct EV3 label to `QuoteStatusReport (35=AI, QuoteStatus=5)`. (b) Correct the error handling table rows for late/wrong-state Quote submissions to use `QuoteStatusReport (35=AI, QuoteStatus=5)` or `BusinessMessageReject (35=j)`. (c) Change AC-RFQ-07 `QuoteReqRejReason` from 3 to 4. (d) Add a `QuoteRejectReason` (tag 300) mapping table for `QuoteStatus=5` rejection scenarios.

---

### [T2-3] Persistence recovery gaps: standby log-trimming guard, snapshot buffer overflow, and recovery timeout

**Reviewers:** persistence, architecture

**Root cause:** Three persistence edge cases lack specified failure modes that could cause silent data loss or undefined runtime behaviour during recovery.

- persistence Condition 3 / Gap 3: No explicit guard ensuring segments not yet consumed by standby are protected from deletion.
- persistence Condition 6 / Gap 4: Snapshot buffer overflow has no documented failure mode (UnsafeBuffer overrun could produce memory corruption).
- persistence Condition 5 / Gap 5 / architecture Condition 13: No `recovery-timeout-seconds` config key; no RTO breakdown documented.

**Recommended action:** (a) Add to Feature 009 and Feature 012: "The two-day log retention floor is the explicit standby protection guard; it is chosen to exceed the maximum expected standby recovery time." (b) Add bounds check before each SBE write in Phase 1; document FATAL + exit on overflow; add startup validation. (c) Add `market.persistence.recovery-timeout-seconds` to the Feature 009 configuration table with documented default and on-timeout behaviour. Add an RTO breakdown table to Feature 012.

---

### [T2-4] Pre-trade gaps: dealer-side RFQ risk limits and per-firm message rate limiting have no explicit in/out-of-scope decision

**Reviewers:** pre-trade, rfq

**Root cause:** Two pre-trade control surfaces that affect regulatory compliance (MiFID II RTS 6 Articles 18(1) and 18(3)) have no rule covering them and no documented scope decision.

- pre-trade Condition 1 / Gap 1: No notional cap or position check on the dealer at quote-submission time. A dealer can submit a quote for a quantity breaching their own limits.
- pre-trade Condition 6 / Gap 2: Per-firm message rate limit absent. A firm with N sessions submits at N × per-session rate.

**Recommended action:** For each gap, choose one of: (a) add the rule (RF-N-1D / RF-N-3D for dealer limits; `max-firm-orders-per-second` for firm rate), or (b) add an explicit Derivation Note stating the gap is an accepted v1 scope limitation with the regulatory consequence noted.

---

### [T2-5] Market data subscription completeness gaps: HALTED instrument behaviour, subscription limits, and api-contracts omissions

**Reviewers:** marketdata, fix, consistency

**Root cause:** Several market data subscription behaviours are unspecified, and two FIX message types used in the market data flow are absent from `api-contracts.md`.

- marketdata Condition 5 / Gap 5: HALTED/SUSPENDED instrument subscription behaviour unspecified.
- marketdata Condition 6 / Gap 6: No subscriber notification on phase transitions when TRADING_STATUS not in field groups.
- marketdata Condition 7 / Gap 7: `MarketDataRequestReject (35=Y)` absent from `api-contracts.md` outbound table.
- consistency Condition 11: RFQ messages (35=AI QuoteStatusReport, 35=AG QuoteRequestReject) absent from `api-contracts.md` FIX Protocol Messages table.
- marketdata Condition 4 / Gap 4: No subscription count limits or per-request symbol count limits.

**Recommended action:** (a) Document in Feature 006 subscription lifecycle that HALTED/SUSPENDED instruments accept subscriptions and return the frozen DepthCache. (b) Add an explicit edge case for TRADING_STATUS not configured. (c) Add `MarketDataRequestReject (35=Y)` and its key fields to `api-contracts.md` outbound table. (d) Add a separate RFQ FIX messages section to `api-contracts.md`. (e) Add `market.market-data.max-subscriptions-per-session` and `market.market-data.max-symbols-per-request` config keys.

---

### [T2-6] FIX session gaps: OrdStatus=5 omission on Replaced reports and HeartBtInt echo behaviour

**Reviewers:** fix, matching

**Root cause:** Two FIX protocol conformance gaps will fail interoperability testing with strict FIX 4.4 validators or well-implemented client OMS systems.

- fix Condition 1 / Error 1: `OrdStatus=5 (Replaced)` not used. `ExecType=5` with `OrdStatus=0` or `1` will cause well-implemented clients to misidentify the replace confirmation.
- fix Condition 10: Under `CLIENT_WINS` heartbeat negotiation, the value echoed in the acceptor's Logon response is unspecified. The FIX standard requires the acceptor to echo the negotiated value.

**Recommended action:** (a) Either adopt `OrdStatus=5` on Replaced reports or document the deviation explicitly with a FIX conformance note for client certification. (b) Document that under `CLIENT_WINS`, the acceptor's Logon response echoes the client's `HeartBtInt` in tag 108; under `SERVER_WINS`, the server-configured value is echoed.

---

### [T2-7] Stop fan-out at a single trigger level is unbounded (distinct from the cascade depth limit)

**Reviewers:** latency, matching

**Root cause:** The documented `stop-cascade-depth-limit` (default 8) bounds recursive re-triggering depth but does not bound the fan-out: the number of stop orders simultaneously triggered at a single price level by one sweep. With 50 stops at the same trigger price, all 50 re-submit before the depth limit applies.

**Symptoms:**
- latency Unbounded Work Risk 3: "Add `market.matching.stop-trigger-fan-out-limit` separate from the recursive depth limit."
- matching Condition 5 (stop trigger sequencing): Stop orders at the same price level are well-ordered (price-then-FIFO), but the total fan-out count per `checkTriggers` call is uncapped.

**Recommended action:** Add a note to Feature 007 requirements explicitly distinguishing cascade depth (bounded to `stop-cascade-depth-limit`) from fan-out at a single level (currently unbounded in v1). Document whether this is an accepted limitation or add `market.matching.stop-trigger-fan-out-limit`.

---

### [T2-8] Market data I/O thread signal/memory-barrier protocol is unspecified, risking partially-written slot reads

**Reviewers:** marketdata

**Root cause:** The market-data thread copies encoded bytes into subscriber pending slots, then signals I/O threads. The protocol ensuring all copies complete before the signal — and that I/O threads observe the happens-before — is not specified, creating a potential data race.

**Symptoms:**
- marketdata Condition 8 / Gap 8: "A missing memory barrier or premature unpark could allow an I/O thread to read a partially-written slot. This is the only issue in this review that could produce incorrect output."

**Recommended action:** Document explicitly in Feature 006 design.md: (a) all slot copies complete before the signal is sent, (b) the signal uses a `volatile` write or `AtomicInteger.set()` after all copies (establishing happens-before), (c) I/O threads read the signal via `volatile` read before accessing slots.

---

### [T2-9] MATCHING: Four specification gaps in Rule 4, Rule 5, Rule 8, and Rule 9 need explicit text additions

**Reviewers:** matching

**Root cause:** Four conditions identified by the matching reviewer involve correct design intent that is documented in the wrong location (Edge Cases section rather than the rule body), making rules ambiguous for implementers who read only the rule table.

- matching Condition 1: SMP termination and collar-breach not listed in Rule 4 IOC-1 termination conditions.
- matching Condition 2: Cancel/replace with identical price/qty not in Rule 5 body.
- matching Condition 6: Held market order priority over resting limit orders stated only in Edge Cases, not Rule 8.
- matching Gap 6: `reference=BEST_OPPOSITE` cold-start fallback (book empty) not documented.

**Recommended action:** Promote each Edge Cases statement to the relevant rule body as an explicit sub-bullet or AC, as described in the matching reviewer's conditions 1, 2, 6, and Gap 6.

---

## Tier 3 — Documentation Gaps

| # | Area | Reviewer(s) | Gap | Recommended Fix |
|---|------|-------------|-----|-----------------|
| 1 | matching | matching | Condition 3: cancel/replace moving resting order to immediately marketable territory is in Edge Cases only — needs AC-CLOB-27 | Add AC covering cancel/replace that makes resting order marketable |
| 2 | matching | matching | Condition 4: FOK dry-run AC missing for REJECT_IF_EMPTY + non-empty book | Add AC: REJECT_IF_EMPTY + non-empty book → dry-run runs normally |
| 3 | matching | matching | Condition 5: ExecType=New trigger-report ownership discrepancy between requirements text and design diagram | Add explicit sequencing note to Feature 007 design |
| 4 | matching | matching | Condition 7: FOK with same-account order partially filled before FOK submission — leavesQty at dry-run time not stated | Add note to FOK-6 that leavesQty at dry-run time is authoritative |
| 5 | matching | matching | Gap 1: Collar-breach single-report rule documented for IOC only; plain market order path not stated | Add single-Cancelled rule to Feature 001 Rule 9 |
| 6 | matching | matching | Gap 2: REJECT_IF_EMPTY applies only to market orders; IOC limit order with no crossable liquidity follows New→Cancelled path | Add note to IOC-2 and Rule R8 |
| 7 | matching | matching | Gap 4: Cascade ordering for multi-level stop cascades implied but not stated | Add explicit cascade ordering note to Feature 007 design |
| 8 | matching | matching | Gap 5: StopPx vs LimitPx column naming in cancel/replace table is ambiguous | Rename columns to distinguish trigger price from limit price |
| 9 | matching | matching | Contradiction 2: Feature 002 Rule 3 does not document OrdType change on stop trigger | Add footnote to Feature 002 Rule 3 trigger row |
| 10 | rfq | rfq | Condition 4: ValidUntilTime == windowCloseTime ordering (QUOTE_EXPIRED_EARLY vs window-close precedence) | Document that window-close takes precedence; no QUOTE_EXPIRED_EARLY emitted for exact-match expiry |
| 11 | rfq | rfq | Condition 5: OPEN → EXECUTED path in AUTO_BEST mode — QUOTES_PRESENTED is entered and immediately exited | Add note to TE-2: state is not stable in AUTO_BEST mode |
| 12 | rfq | rfq | Condition 7: QuoteType=2 (RestrictedTradeable) treated as fully ACTIVE_TRADEABLE — no condition enforcement | Add explicit in-scope note |
| 13 | rfq | rfq | Condition 8: Duplicate QuoteRequest from same requester for same instrument — no explicit rejection rule | Add rejection rule citing ActiveRfqSet per-requester-per-instrument tracking |
| 14 | rfq | rfq | Real-world mismatch 2: ValidUntilTime not confirmed as echoed in QuoteStatusReport to requester | Confirm tag 62 echoed in QuoteStatusReport (Rule QP-2) |
| 15 | rfq | rfq | Real-world mismatch 3: done-away QuoteStatus=7 (Expired) misleads dealer risk systems | Consider QuoteStatus=6 (RemovedFromMarket) for done-elsewhere; add derivation note |
| 16 | rfq | rfq | Risk 1: AUTO_BEST + allow-negotiation=true mutual exclusion not enforced | Add startup config validation error |
| 17 | rfq | rfq | Risk 2: Selection timer on re-entry from NEGOTIATING to QUOTES_PRESENTED — reset or continue unspecified | Document reset behaviour |
| 18 | rfq | rfq | Risk 3: min-dealer-count > instrument allowlist size silently degrades to timer | Add startup warning |
| 19 | rfq | rfq | Risk 5: require-dealer-specification=false + default=INDICATIVE + AUTO_BEST = permanent expiry | Add startup config warning |
| 20 | fix | fix | Condition 2: OrderID "never exposed directly" wording is contradictory — correct to "opaque decimal string" | Reword api-contracts.md |
| 21 | fix | fix | Condition 3: "FIX 4.4 replaced ExecType=1 and =2" overstates the change — both still exist in 4.4 | Correct note to state this system uses ExecType=F for fills |
| 22 | fix | fix | Condition 4: OrdRejReason=0 labelled "Broker option" instead of canonical BrokerExchangeOption | Harmonise to FIX canonical name throughout |
| 23 | fix | fix | Condition 5: TradeCaptureReport correction path (TransType=1/2) must echo original TradeReportID | Add note to api-contracts.md |
| 24 | fix | fix | Condition 6: HandlInst rejection uses OrdRejReason=0 — OrdRejReason=11 is more descriptive | Consider using OrdRejReason=11 (UnsupportedOrderCharacteristic) |
| 25 | fix | fix | Condition 11: OrigClOrdID (tag 41) must be absent on stop-trigger ExecType=New report | Add explicit note to api-contracts.md |
| 26 | fix | fix | Gap 1: Heartbeat timeout miss threshold and disconnection threshold not documented | Add note delegating to QuickFIX/J standard behaviour |
| 27 | fix | fix | Gap 2: ResendRequest gap-fill timeout not documented | Document QuickFIX/J default or add configurable timeout |
| 28 | fix | fix | Gap 3: Complete mapping from each pre-trade rule to OrdRejReason value and Text | Add rule-to-FIX-code mapping table to Feature 004 requirements |
| 29 | fix | fix | Gap 4: Structurally valid NewOrderSingle with unsupported OrdType value — response not documented | Add rule: ExecType=Rejected, OrdRejReason=11 |
| 30 | fix | fix | Gap 5: RfqEvent(QUOTE_REJECTED) to FIX message translation unspecified in api-contracts | Document QUOTE_REJECTED maps to QuoteStatusReport (35=AI, QuoteStatus=5) |
| 31 | fix | fix | Gap 6: CoD and stop orders in StopList — not explicitly confirmed in CoD requirements | Add statement to Feature 008: stop-list orders included in sessionId→orderId index |
| 32 | pre-trade | pre-trade | Condition 2: Race window between quote window close and session-layer notification not documented as accepted design decision | Add derivation note confirming accepted race and no state leak |
| 33 | pre-trade | pre-trade | Condition 3: WT-1 + SMP configuration dependency not cross-referenced in requirements.md | Add requirements note under WT-1 with startup validation warning |
| 34 | pre-trade | pre-trade | Condition 4: Single-venue NBBO proxy not documented as conscious design decision | Add Derivation Note to design.md for SS-2 |
| 35 | pre-trade | pre-trade | Condition 5: N-3 stop-trigger gap has no operator guidance pointing to Feature 007 mitigation | Add line to Known Limitations table |
| 36 | pre-trade | pre-trade | Risk 4: P-3 (price band) and P-AGG-1 (aggressiveness) can produce overlapping rejections for the same order | Add note that both can fire for the same order with different texts |
| 37 | pre-trade | pre-trade | Risk 5: A-1 bypass rationale incorrect for same-instrument scenario | Correct rationale to cover same-instrument stop trigger case |
| 38 | pre-trade | pre-trade | Gap 3: Authorization revocation — no operator workflow documented for purging resting orders | Add note to A-2 pointing to Feature 020 kill switch |
| 39 | pre-trade | pre-trade | Gap 4: R-1 uses OrdRejReason=0 for rate limiting — should be noted explicitly to prevent implementors choosing BusinessMessageReject | Add note to R-1 |
| 40 | consistency | consistency | Condition 1: Feature 001 _index.md AC count stale (21 → 26) | Update _index.md |
| 41 | consistency | consistency | Condition 2: Feature 004 _index.md component count stale (14 → 16) | Update _index.md |
| 42 | consistency | consistency | Condition 3: Feature 011 _index.md derivation row count stale (16 → 20) | Update _index.md |
| 43 | consistency | consistency | Condition 4: Feature 011 _index.md component count (12 → 13); QuoteTypeEnforcer absent from rfq/overview.md | Update both |
| 44 | consistency | consistency | Condition 6: system/_index.md NFR range stale (N-01..N-09 → N-01..N-10) | Update _index.md |
| 45 | consistency | consistency | Condition 7: Feature 001 _index.md derivation row count stale (8 → 12) | Update _index.md |
| 46 | consistency | consistency | Condition 8: Feature 004 _index.md AC count stale (100 → 128) | Update _index.md |
| 47 | consistency | consistency | Condition 9: Feature 011 _index.md AC count stale (58 → 86) | Update _index.md |
| 48 | consistency | consistency | Condition 10: Feature 011 design.md JDBC seed missing 3 config keys | Add INSERT statements for min-dealer-count, selection-timeout-seconds, negotiation-timeout-seconds |
| 49 | consistency | consistency | I-3: rfq/overview.md QuoteCollector description says Q-S-1..Q-S-4; requirements has Q-S-1..Q-S-6 | Update overview.md |
| 50 | consistency | consistency | SI-2: Feature 007 _index.md says design.md "not yet written" but it exists | Update _index.md |
| 51 | consistency | consistency | Feature 013 uses `market.marketdata.*` prefix; Feature 006 uses `market.market-data.*` | Normalise to one prefix |
| 52 | latency | latency | Condition 1: BookChanged emission cost on deep-book fills not documented as known cost | Document in Feature 006 design.md |
| 53 | latency | latency | Condition 2: Inbound command queue capacity not documented as a config parameter | Add market.transport.inbound-queue-capacity with burst-sizing guidance |
| 54 | latency | latency | Condition 3: ClOrdID string allocation (new String per lookup vs. reuse) undocumented | Document string reuse for both pre-trade check and map entry |
| 55 | latency | latency | Condition 4: RFQ timer thread max batch size per wake cycle undocumented | Document drain-all-expired semantics and confirm acceptable for RFQ path |
| 56 | latency | latency | Condition 5: PreTradeValidator dispatch megamorphic risk — concrete vs. interface not documented | Document each check is a concrete method call |
| 57 | latency | latency | Allocation Risk 3: HashMap<Long, OrderContext> boxes Long keys on session thread | Replace with LongHashMap<OrderContext> (Agrona) |
| 58 | latency | latency | Allocation Risk 5: RfqProcessor allocation per RFQ — N-10 pool mechanism undocumented | Document pool mechanism (see T1-6 above) |
| 59 | latency | latency | R-6: System.nanoTime() vs. currentTimeMillis() usage for timer comparisons undocumented | Add note to java-conventions.md or framework-patterns.md |
| 60 | persistence | persistence | Gap 6: Architecture §3.7 "if log incomplete, store starts partial" contradicts P-08 "partial recovery not acceptable" | Resolve: align architecture note with P-08 FATAL policy |
| 61 | persistence | persistence | Prose step 1 in recovery orchestration omits watermark check (diagram is correct, prose incomplete) | Correct Feature 009 design.md prose recovery step 1 |
| 62 | persistence | persistence | Rule numbering in Feature 009 (P-17 appears before P-16 in document) | Reorder rules to match numerical sequence |
| 63 | persistence | persistence | snapshot-buffer-bytes and snapshot-max-consecutive-skips present in prose but absent from configuration table | Add both to Feature 009 configuration table |
| 64 | persistence | persistence | SessionEventLogWatermark persistence location not a documented configuration key | Add market.persistence.session-event-watermark-path to configuration table |
| 65 | architecture | architecture | Condition 1: RFQ Timer thread shutdown ordering relative to RFQ Command Consumer not in §3.14 | Add RFQ Timer → RFQ Consumer ordering to graceful shutdown sequence |
| 66 | architecture | architecture | Condition 2: Sequencer shutdown hook (drain MpscArrayQueue before closing Chronicle Queue) not documented | Document in sequencer overview |
| 67 | architecture | architecture | Condition 3: Snapshot protocol matching-thread invariant (no writes to buffer after snapshotReady=true) stated only implicitly | Make invariant explicit in §3.8 |
| 68 | architecture | architecture | Condition 4: No sequence diagram for OrderCancelReplaceRequest end-to-end flow | Add data flow diagram to §3 |
| 69 | architecture | architecture | Condition 6: OrdRejReason for REJECT_IF_EMPTY market order rejection not in api-contracts error codes table | Add to api-contracts §4 |
| 70 | architecture | architecture | Condition 9: market.metrics.latency-window-size absent from architecture §5.9 | Add to config schema |
| 71 | architecture | architecture | Condition 9: CLAUDE.md references market.persistence.directory; actual schema uses per-log-type keys | Update CLAUDE.md |
| 72 | architecture | architecture | Condition 10: Sequencer Chronicle Queue append failure not in sequencer overview | Add FATAL + exit note to sequencer overview |
| 73 | architecture | architecture | Condition 11: Simple FIX reconnect with CoD=false not explicitly documented as a data flow | Add short note cross-referencing §3.12 crash recovery |
| 74 | architecture | architecture | Condition 12: Sequencer etcd lease key absent from config schema §5.8 | Add sequencer lease key alongside matching and RFQ lease keys |
| 75 | architecture | architecture | Condition 16: No per-stage latency budget | Add indicative latency budget table mapping each stage to an order-of-magnitude estimate |
| 76 | architecture | architecture | Matching-layer wait strategy (busy-spin vs. yield vs. park) not named | Document explicitly in §4 threading model |
| 77 | architecture | architecture | GtdExpiryMonitor allocation-free cancel command construction not stated | Add note confirming pre-allocated encode buffer used |
| 78 | marketdata | marketdata | Condition 1: IOC/FOK not explicitly listed as BookChanged triggers | Add IOC/FOK rows to trigger table |
| 79 | marketdata | marketdata | Condition 2: SMP CANCEL_RESTING not explicitly listed as BookChanged trigger | Add SMP cancel-resting row to trigger table |
| 80 | marketdata | marketdata | Condition 3: Heartbeat for idle instruments — no decision documented | Document as "not supported in v1" or add config key with default 0 |
| 81 | marketdata | marketdata | Feature 006 config table missing market.market-data.port | Add to Feature 006 config table |
| 82 | marketdata | marketdata | Sink retention period has no documented config key | Add market.market-data.sink.retention-days or document as database-managed |
| 83 | completeness | completeness | Master features/_index.md missing features 017–029 | Update index to include all 29 features |
| 84 | completeness | completeness | Features 012–015 have no _index.md files | Create _index.md for each |
| 85 | completeness | completeness | Feature 007 rule numbering continues from archive doc (F-08..F-15) rather than starting F-01 | Renumber or add header note |
| 86 | completeness | completeness | Feature 027 declares supersession of Feature 004 Rule R-1; Feature 004 design must acknowledge this | Add note to Feature 004 design |

---

## Cross-Cutting Compound Risks

### [CR-1] Sequencer fsync policy unknown + SequenceNumberStore/log-tail gap = undefined RPO with potential data loss

**Contributing issues:** T1-2 (sequencer log-tail consistency), T1-7 (fsync policy undocumented, architecture Condition 12)

**Combined risk:** T1-2 identifies a crash scenario where seqNo N is accepted but never applied. The severity depends entirely on whether the log append is fsynced before the client receives an acknowledgement. If page-cache writes are used (which the latency reviewer implies is likely given the N-01 constraint), the write-ahead guarantee is weaker than assumed by P-12. The two gaps together mean neither the failure mode nor the correctness boundary of the command log is fully defined.

**Assessment:** HIGH. Neither issue individually confirms data loss will occur in practice, but the combination means the system's durability boundary is undefined at design time.

---

### [CR-2] SessionEventLogWatermark failure mode undefined + PossDupFlag bypass not documented = duplicate ExecutionReports under replay

**Contributing issues:** T1-3 (watermark failure mode), fix Gap 7 (PossDupFlag bypass on replayed messages)

**Combined risk:** A stale watermark causes session-layer replay to re-process already-delivered fills. Those re-processed fills emit ExecutionReports with previously-used ExecIDs. The FIX Gap 7 gap means the ClOrdID uniqueness check (D-1) may incorrectly reject replayed orders rather than allowing them to pass through. The two failures interact in opposite ways: one causes duplicate reports, the other silently drops them. Together they create a correctness failure mode with unpredictable direction depending on implementation choices.

**Assessment:** HIGH. Each gap individually is a condition; together they create a replay correctness failure that will surface at the first unplanned session restart.

---

### [CR-3] RFQ W-3+AUTO_BEST contradictory config + no startup validation = silent execution against requester intent

**Contributing issues:** T1-6 (W-3 + AUTO_BEST undefined), rfq Risk 1 (AUTO_BEST + allow-negotiation=true mutual exclusion not enforced)

**Combined risk:** Two independently contradictory RFQ config combinations — W-3+AUTO_BEST and AUTO_BEST+allow-negotiation=true — have no startup validation. An operator who misconfigures both simultaneously could produce an engine that executes at window close regardless of requester intent and simultaneously allows negotiation that can never complete. The combined state is undefined.

**Assessment:** MEDIUM. Affects only the RFQ module and only misconfigured deployments. No correctness impact on the CLOB path.

---

### [CR-4] Stop fan-out unbounded + CancelAll O(R) matching-thread work = matching-thread latency spike during high-activity disconnects

**Contributing issues:** T2-7 (stop fan-out unbounded), latency Unbounded Work Risk 2 (CancelAll is O(resting-orders)), architecture Condition 13 (RTO breakdown absent)

**Combined risk:** If a heavily-connected session with many resting stop orders disconnects (triggering CoD CancelAll) at the same time as a price move triggers a large fan-out of stop orders, the matching thread faces both O(R) cancel work and O(k) stop fan-out in the same cycle. With no documented cap on either, the combined work could spike matching-thread latency by several milliseconds — violating N-01 for all other instruments sharing the same matching thread pool.

**Assessment:** MEDIUM. The individual bounds (max-resting-orders config, max-price-levels config) provide partial coverage, but their interaction is undocumented.

---

### [CR-5] Market data I/O signal race + IOC/FOK BookChanged trigger gap = stale depth cache delivered to subscribers after aggressive fills

**Contributing issues:** T2-8 (I/O thread memory barrier underspecified), marketdata Condition 1 (IOC/FOK not listed as BookChanged triggers)

**Combined risk:** If an implementer skips BookChanged emission for IOC/FOK fills (gap 1) and, independently, the I/O thread reads a partially-written pending slot (gap 8), a subscriber could receive either no update or a corrupted update after a large IOC sweep removes multiple resting orders. The subscriber's DepthCache would diverge from the actual book state.

**Assessment:** MEDIUM. The two failures are independent; either alone produces a stale or corrupt snapshot. Together they eliminate two independent defence layers that would normally prevent stale depth reaching subscribers.

---

## Coverage Blind Spots

### 1. Audit Layer (Feature 015 / market-audit)

No reviewer's checklist explicitly covered the audit layer's write correctness, the `AuditEventLogWatermark` advance protocol, or the interaction between the audit layer and trade record correctness (duplicate detection, sequencing). The architecture reviewer confirmed audit layer HA at high level. A dedicated audit-correctness reviewer would be warranted before the audit layer enters tech-design.

### 2. Feature 016 (Market Phases and Auctions) crossing conditions

Feature 016 was confirmed ready by the completeness reviewer but none of the specialist reviewers (matching, FIX, pre-trade) examined how auction uncrossing interacts with the CLOB matching algorithm, how the transition from OPENING_AUCTION to CONTINUOUS handles resting orders, or how FIX execution reports are sequenced during uncrossing. The matching reviewer confirmed stop orders and IOC/FOK but not auction-mode fills. A targeted review of Feature 016 auction crossing mechanics is warranted.

### 3. Features 017–029 (new features not in core review scope)

The completeness reviewer covered maturity status. No specialist reviewer (FIX, latency, pre-trade) examined Feature 017 (Drop Copy), Feature 023 (Iceberg), or Feature 027 (Rate Limiting) in depth. These features are marked ready for tech-design but have not been independently validated for protocol correctness (FIX), latency impact (iceberg's two-pass algorithm and pool implications), or interaction with Feature 020 (kill switch, which is undesigned).

### 4. Admin API and operational tooling (Feature 021)

Feature 021 (Operator Admin API) is marked ready (conditioned on Feature 020). No reviewer examined the admin API's security model (authentication, authorisation, audit of admin actions), its interaction with the FIX session layer during a live operator intervention, or whether admin commands are sequenced through the command log. These are non-trivial operational concerns that a security or operations-readiness reviewer should address.

### 5. Iceberg-specific order book representation (Feature 023)

The completeness reviewer confirmed Feature 023 is ready. The latency reviewer did not examine iceberg's DISPLAY_FIRST two-pass implementation for allocation-free compliance. The matching reviewer did not validate iceberg priority rules at the CLOB level. A targeted review is warranted before tech-design.

---

## Individual Review Summary

| Reviewer | Status | Blocking | Conditions | Notes |
|----------|--------|----------|------------|-------|
| matching | APPROVED WITH CONDITIONS | 0 | 7 | No blocking issues; 7 conditions plus 6 gaps and 3 contradictions (minor). Core CLOB algorithm thoroughly validated. |
| rfq | APPROVED WITH CONDITIONS | 0 | 8 | State machine coverage good; 8 conditions, 5 workflow gaps, 5 config interaction risks. Two conditions (W-3+AUTO_BEST, WEIGHTED config) are T1. |
| fix | APPROVED WITH CONDITIONS | 0 | 11 | 4 errors in diagram/table labels, 7 protocol-level conditions, 7 gaps. EV3 label and QuoteReqRejReason errors will produce wire-level mistakes if implemented from diagrams. |
| pretrade | APPROVED WITH CONDITIONS | 0 | 6 | Substantially complete; 6 conditions, 4 interaction risks, 4 gaps. Two conditions require scope decisions (dealer risk, firm rate). |
| consistency | APPROVED WITH CONDITIONS | 0 | 11 | All conditions are stale index counts or minor doc inconsistencies. One genuine functional inconsistency: pool-exhaustion-policy ALLOCATE value (T1-4). |
| latency | APPROVED WITH CONDITIONS | 0 | 5 | Hot-path allocation-free design confirmed correct. 5 conditions, 3 unbounded-work risks, 7 design recommendations. RfqProcessor pooling gap is T1. |
| persistence | APPROVED WITH CONDITIONS | 0 | 7 | Well-specified overall. 7 conditions covering durability boundary (T1-2, T1-3) and recovery correctness. 6 cross-feature observations, 4 config table gaps. |
| architecture | APPROVED WITH CONDITIONS | 0 | 16 | Layer isolation confirmed. 16 conditions spanning threading, HA, latency, and config schema. GC collector and latency budget are Tier 1. |
| marketdata | APPROVED WITH CONDITIONS | 0 | 8 | Buffer pool and coalescing well-specified. 8 conditions; memory-barrier gap (Condition 8) is the only issue that could produce incorrect subscriber output. |
| completeness | APPROVED WITH CONDITIONS | 4 | 2 | 4 blocking conditions (020, 024, 002, 003 config). 17 features not yet designed (stubs). Master index missing 17 features. Core features 001–016 confirmed structurally complete. |
