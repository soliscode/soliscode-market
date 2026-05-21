# Design Review: Synthesis — 2026-03-24

> Synthesised from: docs/reviews/2026-03-24-matching.md, docs/reviews/2026-03-24-fix.md, docs/reviews/2026-03-24-rfq.md, docs/reviews/2026-03-24-pretrade.md, docs/reviews/2026-03-24-consistency.md, docs/reviews/2026-03-24-latency.md, docs/reviews/2026-03-24-persistence.md, docs/reviews/2026-03-24-architecture.md, docs/reviews/2026-03-24-marketdata.md, docs/reviews/2026-03-24-completeness.md, docs/reviews/2026-03-24-auction.md, docs/reviews/2026-03-24-tradebust.md, docs/reviews/2026-03-24-eod.md, docs/reviews/2026-03-24-security.md, docs/reviews/2026-03-24-runbook.md

## Synthesis Report — 2026-03-24

Reviews synthesised: `docs/reviews/2026-03-24-matching.md`, `docs/reviews/2026-03-24-fix.md`, `docs/reviews/2026-03-24-rfq.md`, `docs/reviews/2026-03-24-pretrade.md`, `docs/reviews/2026-03-24-consistency.md`, `docs/reviews/2026-03-24-latency.md`, `docs/reviews/2026-03-24-persistence.md`, `docs/reviews/2026-03-24-architecture.md`, `docs/reviews/2026-03-24-marketdata.md`, `docs/reviews/2026-03-24-completeness.md`, `docs/reviews/2026-03-24-auction.md`, `docs/reviews/2026-03-24-tradebust.md`, `docs/reviews/2026-03-24-eod.md`, `docs/reviews/2026-03-24-security.md`, `docs/reviews/2026-03-24-runbook.md`

Reviewers: 15 | Blocking issues: 3 | Conditions: 84 | Clusters identified: 18 | Compound risks: 5

---

## Overall Review Status: BLOCKED

The security reviewer identified three blocking issues (no TLS on FIX ports, CompID-only authentication enabling spoofing, and unauthenticated admin REST API). Until these are resolved or explicit operational mitigations are committed as deployment requirements, the design cannot proceed to production implementation.

---

### Tier 1 — Act Before Implementation

**[T1-1] Transport and authentication security baseline is absent**
- Reviewers: Security (blocking issues 1, 2, 3), Runbook (condition 7 — NTP/clock), Architecture (condition 3 — Topology C inter-process trust)
- Root cause: The design explicitly defers all transport-layer security and authentication to post-v1, leaving FIX ports, admin REST, and inter-process channels on plain TCP with no credentials.
- Symptoms:
  - No TLS on ports A, B, or C — cleartext order flow, CompID harvesting possible
  - No FIX Password (tag 554) — any party knowing a CompID can impersonate a participant
  - Admin REST API has zero authentication; kill-switch and halt endpoints are exposed if bind-address is misconfigured
  - Admin FIX interface has same CompID-only auth as order-entry
  - Topology C inter-process AdminTransport is plaintext across machines
  - Drop copy (port C) confidentiality is unprotected, a MiFID II Article 26 concern
- Recommended action: Promote TLS and authentication from Non-Requirements to v1 requirements. At minimum: (a) specify TLS 1.2+ on all FIX acceptor ports, (b) require FIX Password (tag 554) verified server-side, (c) require HTTP Basic Auth (bcrypt-hashed) on the admin REST port, (d) document network isolation as a deployment requirement for Topology C internal channels. Update `security.md` accordingly.

**[T1-2] GTC lifetime contradiction blocks EOD processing correctness**
- Reviewers: EOD (condition 1 / blocking contradiction), Consistency (implicitly — domain model is the authoritative source)
- Root cause: `domain-model.md` defines GTC as "Cancelled at market close (same as Day in this market)" but the EOD design (Rule EOD-3) only cancels Day and past-expiry GTD orders, implying GTC survives EOD.
- Symptoms:
  - If GTC = Day, `CancelAll(Day)` must cancel GTC orders, contradicting EOD design silence
  - If GTC survives EOD, the domain model definition is incorrect
  - GTC carry-over, re-validation at next-day PRE_OPEN, and persistence across business days are all unspecified
- Recommended action: Update `domain-model.md` TimeInForce table to state GTC lifetime correctly (carries over to next business day). Document carry-over semantics: time priority preserved, GTC stop orders survive EOD, GTC validated against new-day price limits at PRE_OPEN. Add a rule to Feature 029 for next-day open sequencing.

**[T1-3] MatchingCommand size "~72 bytes" is stale across 7 documents**
- Reviewers: Consistency (condition 1), Market Data (condition 4), Latency (implicitly)
- Root cause: Feature 028 audit enrichment expanded MatchingCommand to 144 bytes; the original ~72 byte figure was never updated in upstream documents.
- Symptoms:
  - `constitution.md`, ADR 001, ADR 003, ADR 004, `glossary.md`, `interface-catalog.md`, and `CLAUDE.md` all say "~72 bytes"
  - Feature 023 ICE-32 says command grows from 48 to 56 bytes — also stale
  - `api-contracts.md` (144 bytes) is authoritative
- Recommended action: Update all references to state "~144 bytes SBE" or "~72 bytes matching-critical fields + ~72 bytes audit enrichment." Update Feature 023 ICE-32 to match.

**[T1-4] IOC/FOK mid-sweep crash recovery semantics unspecified**
- Reviewers: Persistence (condition 1 — highest-risk gap)
- Root cause: The RECOVERY_FENCE mechanism identifies orphan events but does not specify whether an IOC/FOK command is re-executed from scratch or resumed from partially-consumed state on replay.
- Symptoms:
  - Partial fill events may have been appended pre-crash; remainder-cancel was not
  - Idempotency guard (P-02) operates at command level, not sub-command fill level
  - Replay contract for the mid-sweep case is absent
- Recommended action: Add rule P-19e specifying that on replay of an IOC/FOK command whose pre-crash partial events are bounded by the RECOVERY_FENCE, the entire sweep is re-executed from the snapshot state, and the book state at replay start is guaranteed clean because the watermark was not advanced.

**[T1-5] Peg order reprice producing a marketable price has no matching sweep mechanism**
- Reviewers: Matching (condition 6, gap 2, contradiction 1), Architecture (implicitly — crossed-book invariant)
- Root cause: The reprice algorithm does `book.remove()` then `book.insert()` without invoking a matching sweep, but the edge case documentation says crossed state is "resolved by the standard matching sweep." The crossed-book invariant (Rule R10) fires after `submit()` returns, not after reprice.
- Symptoms:
  - A peg order repriced to a crossing price creates a persistent crossed book until the next external operation
  - The invariant check does not cover reprice-induced crossings
  - Midpoint peg with zero spread triggers dormancy by the edge case text but not by Rule PEG-6's dormancy conditions
- Recommended action: Extend the reprice algorithm to include a post-reprice crossed-book detection step; if best bid >= best ask after all reprice passes, invoke a synthetic matching sweep. Extend the crossed-book invariant check to fire after reprice completion. Add zero-spread to MID_PEG dormancy conditions in Rule PEG-6.

**[T1-6] SequenceNumberStore fsync cost dominates the 1 ms latency budget**
- Reviewers: Persistence (condition 5), Latency (implicitly — latency budget table omits this)
- Root cause: P-12 mandates `FileChannel.force(true)` per append on the sequencer thread. At 50-200 us per fsync, this alone consumes 5-20% of the 1 ms N-01 budget per command.
- Symptoms:
  - The design's latency budget table shows "Chronicle Queue append: 1-5 us" but omits SequenceNumberStore fsync
  - At 10,000 commands/second, this is 10,000 fsyncs/second on the sequencer hot path
- Recommended action: Either (a) document that SequenceNumberStore writes are batched/async and not on the per-command critical path, (b) change P-12 to specify a batched write strategy, or (c) justify why the fsync is acceptable given N-01. The current text ("written via `FileChannel.force(true)` after each update") is unambiguous and problematic.

**[T1-7] BookDelta wire format missing from api-contracts.md**
- Reviewers: Architecture (condition 13)
- Root cause: Feature 026 (Incremental Market Data) is referenced from architecture section 3.6a but the `BookDelta` event wire format (level deltas: ADD/MODIFY/DELETE) has no field table in api-contracts.md.
- Symptoms:
  - Any implementer working on Feature 026 has no wire format contract
  - The `BookDelta` type code `0x01` is assigned but the payload is undefined
- Recommended action: Add a `BookDelta` event section to `api-contracts.md` with full field layout, level delta encoding, and `RptSeq` field documentation.

**[T1-8] BustCorrectionEvent wire format missing from api-contracts.md**
- Reviewers: Trade Bust (gap 4)
- Root cause: `design.md` for Feature 022 refers extensively to `BustCorrectionEvent` as the matching-to-session event, but this event type is not in the `MatchingEvent` SBE layout. The existing layout covers executionType values 0-6 only; H (TradeCancel) and G (TradeCorrect) are not mapped.
- Symptoms:
  - Implementation cannot proceed without a wire format for bust/correction events
  - ExecType=H and G are not in the SBE-to-FIX mapping table
- Recommended action: Add `BustCorrectionEvent` to `api-contracts.md` with discriminator, both-side order identities, adjusted fields, fillId, operation type, originalExecId, and heldPendingResume flag. Add ExecType H/G to the SBE mapping table.

**[T1-9] Standby event log write path and Topology C relay server are unspecified**
- Reviewers: Persistence (conditions 3, 4)
- Root cause: Neither the persistence nor HA requirements state whether the standby writes to the event log during standby operation. On promotion, event log continuity is assumed but not proven. In Topology C, P-18 says both primary and standby run the relay sharing "the same local Chronicle Queue files," but on separate machines they cannot share filesystem access.
- Symptoms:
  - Gap in event log between old primary's last entry and new primary's first entry is possible
  - Standby relay server in Topology C may be a no-op or impossible without shared filesystem
- Recommended action: Explicitly state whether standby writes to the event log, document event log continuity contract on promotion, and clarify Topology C relay server behavior (no-op until promotion, or requires shared filesystem).

**[T1-10] RFQ FIX message type contradictions between requirements.md, design.md, api-contracts.md, and acceptance criteria**
- Reviewers: FIX (conditions 1, 2), RFQ (conditions 7, 8)
- Root cause: Multiple documents use incorrect FIX message types and status codes for RFQ notifications; documents contradict each other.
- Symptoms:
  - Done-away: `QuoteStatus=7 (Expired)` used, but 7 means Expired not done-away; dealers will misclassify. design.md says `QuoteResponse DONE_AWAY`, requirements.md says `QuoteStatusReport`. AC-RFQ-36 says `QuoteResponse DONE_AWAY`, contradicting Rule TE-5.
  - Counter relay: `api-contracts.md` says `QuoteStatusReport (35=AI, QuoteStatus=15)`, but 15 is `CanceledDueToCrossMarket`. design.md EV11 correctly uses `QuoteResponse (35=AJ, RespType=2)`. Rule NEG-3 says `QuoteStatus=15 (Active)` which is factually wrong.
  - `BusinessRejectReason=4 (ApplicationNotAvailable)` used for invalid state transition; should be 0 (Other).
- Recommended action: Reconcile all three documents. For done-away: use `QuoteStatus=17 (Canceled)` with `Text="Done Away"` or route via `QuoteResponse (35=AJ, RespType=5)`. For counter relay: adopt `QuoteResponse (35=AJ, QuoteRespType=2)` consistently. Fix QuoteStatus=15 to QuoteStatus=16 in NEG-3. Fix BusinessRejectReason=4 to 0. Update AC-RFQ-36 to match Rule TE-5.

---

### Tier 2 — Resolve Before Feature Complete

**[T2-1] FOK dry-run does not simulate iceberg refills — undocumented behavioral consequence**
- Reviewers: Matching (condition 4, gap 1)
- Root cause: A FOK dry-run counts only displayed iceberg quantities. A FOK that would be fillable through iceberg refills is rejected.
- Recommended action: Document explicitly in Features 003 and 023 that this is an accepted trade-off.

**[T2-2] Trade bust time-priority contradiction between requirements.md and design.md**
- Reviewers: Trade Bust (condition 1, gap 1)
- Root cause: requirements.md Rule TB-4 says "re-entered at its original price and time priority"; design.md says "Time priority is reset to the current time." Direct contradiction.
- Recommended action: Correct requirements.md to state "new time priority equal to re-entry timestamp."

**[T2-3] Trade bust accumulator rollback incomplete (OpenOrderTracker, FirmPositionStore, FirmDailyVolumeStore)**
- Reviewers: Trade Bust (conditions 2, gaps 2, 3)
- Root cause: Rule TB-12 adjusts PositionStore and DailyVolumeStore but omits OpenOrderTracker, FirmPositionStore, and FirmDailyVolumeStore.
- Recommended action: Extend Rule TB-12 to cover all five accumulators.

**[T2-4] RFQ zero-dealer and W-3 premature HIT_LIFT edge cases unhandled**
- Reviewers: RFQ (conditions 1, 2, gaps 1, 2)
- Root cause: Zero-dealer RFQ enters OPEN with no mechanism to exit until window timer. W-3 HIT_LIFT before any quotes exists is undefined.
- Recommended action: Reject zero-dealer RFQ immediately with QuoteRequestReject. Add sub-rule rejecting W-3 HIT_LIFT/COUNTER with zero active quotes.

**[T2-5] RFQ COUNTERED dealer cleanup on EXECUTED path incomplete**
- Reviewers: RFQ (condition 4, gap 3)
- Root cause: Rule TC applies only to EXPIRED and CANCELLED. When RFQ executes via HIT_LIFT against a different dealer while one is COUNTERED, cleanup is described only in NEG-7 without specifying QuoteStatus value or terminal state.
- Recommended action: Extend Rule TC to cover EXECUTED transitions, specifying QuoteStatus=7 (Expired) and terminal per-dealer state.

**[T2-6] Session layer RECOVERY_FENCE handling has no acceptance criterion**
- Reviewers: Persistence (condition 2)
- Root cause: P-19c covers audit consumer; no corresponding AC exists for ExecutionReportBuilder handling RECOVERY_FENCE during catch-up.
- Recommended action: Add AC-P-19f for EventLogCatchUpReader.

**[T2-7] Auction IEP publication not confirmed in or out of scope**
- Reviewers: Auction (condition 1, gap 1), Market Data (gap 3)
- Root cause: No indicative equilibrium price is published during auction accumulation. Neither Feature 016 nor Feature 006 explicitly states this is deferred.
- Recommended action: Add explicit statement to Feature 016: "IEP publication is not in scope for v1."

**[T2-8] Stop trigger sequencing relative to CONTINUOUS transition in auctions**
- Reviewers: Auction (condition 2, risk 1)
- Root cause: Whether checkTriggers() fires before or after the state transition to CONTINUOUS is stated in design.md but not codified in the requirements rules.
- Recommended action: Move the sequencing into a numbered rule step in PH-3.

**[T2-9] EOD settlement file is position-level only; clearing file scope boundary undocumented**
- Reviewers: EOD (condition 2, gap 2)
- Root cause: Settlement file contains no trade-level records. The design claims "settlement file for clearing submission" but produces only net positions.
- Recommended action: Explicitly label it as a net position summary file. Document that trade-level clearing uses drop copy (Feature 017) in v1.

**[T2-10] EOD Day-order cancellation FIX delivery not confirmed**
- Reviewers: EOD (condition 3, gap 3)
- Root cause: The design shows CancelledEvents going to the event log but does not confirm the session layer delivers ExecutionReport(ExecType=Cancelled) to connected participants for CancelAll(Day).
- Recommended action: Add explicit statement to Rule EOD-3.

**[T2-11] EOD stop orders with Day TIF and TRIGGERED_PENDING stops not addressed**
- Reviewers: EOD (gaps 4, 5)
- Root cause: CancelAll(Day) says "resting orders" which is ambiguous — stop list orders with TIF=Day may be excluded. TRIGGERED_PENDING stops with TIF=Day at EOD are unaddressed.
- Recommended action: Amend Rule EOD-3 to explicitly cover stop list orders and TRIGGERED_PENDING state.

**[T2-12] AuctionResult fill list must be pre-allocated for N-03 compliance**
- Reviewers: Auction (risk 2)
- Root cause: The AuctionResult.fills list is described as a "list of fills" with no pooling mechanism specified. If it allocates on the heap, it violates N-03.
- Recommended action: Specify in the tech design that AuctionResult uses the same pooled event buffer pattern as continuous matching.

**[T2-13] Pre-trade OTR counting ambiguities (cancel/replace, IOC zero-fill, session reconnect)**
- Reviewers: Pre-Trade (conditions 3, 4)
- Root cause: Whether cancel/replace counts as one or two OTR events, whether zero-fill IOC inflates OTR, and whether the OTR buffer resets on reconnect are all undocumented.
- Recommended action: Add derivation notes addressing each case with regulatory basis.

**[T2-14] RFQ negotiation timer and selection timer simultaneous fire priority unspecified**
- Reviewers: RFQ (config risk 5)
- Root cause: Both timers can reach FIRED_PENDING simultaneously; no priority rule exists.
- Recommended action: Add priority rule: selection timer (EXPIRED) takes precedence over negotiation timer (reversion).

**[T2-15] Market data relay DepthCache description contradicts across three locations**
- Reviewers: Market Data (condition 5, inconsistency 3)
- Root cause: Two statements say relays do not maintain a DepthCache; one says they do (for subscription snapshots via dump). The latter is correct.
- Recommended action: Revise design.md and AC-MD-18 to state relays maintain a read-only local DepthCache copy.

**[T2-16] DailyVolumeStore reset atomicity gap at EOD**
- Reviewers: EOD (condition 4, gap 6)
- Root cause: During the reset sweep, orders see a mix of zero and non-zero values. Per-record locking is implied but not confirmed for reset.
- Recommended action: Document per-record locking during reset and the bounded inconsistency window.

**[T2-17] Command log retention has no standby watermark guard**
- Reviewers: Persistence (condition 7)
- Root cause: Event log has a guard (P-07a) preventing deletion of segments the audit consumer has not processed. Command log has only a two-day floor with no check that the standby has consumed the segment.
- Recommended action: Add sub-rule P-07b or acknowledge as accepted risk.

**[T2-18] Topology B/C startup ordering undocumented**
- Reviewers: Architecture (condition 17), Runbook (operational gap)
- Root cause: No startup ordering document states whether sequencer must be available before session layer opens FIX acceptor. The retry/buffering policy for sequencer unavailability is undefined.
- Recommended action: Add startup ordering section to architecture section 3.7.

---

### Tier 3 — Documentation Gaps

| # | Area | Reviewer(s) | Gap | Recommended Fix |
|---|------|-------------|-----|-----------------|
| D-01 | Matching | Matching | Aggressive-side fill event fields not fully specified (Rule R7) | Add field table for aggressive-side fill event |
| D-02 | Matching | Matching | Rule R9 / IOC-3 cross-reference missing for collar+IOC single cancellation | Add cross-reference in Rule R9 |
| D-03 | Matching | Matching | SMP on triggered stop re-entry not in main rules section | Add Rule F-16 or paragraph in F-08 |
| D-04 | Matching | Matching | Cancel/replace of resting stop orders documented only in ACs, not main rules | Add Rule F-16 or extend F-08 |
| D-05 | Matching | Matching | Two held market orders on opposite sides edge case undocumented | Add edge case to Rule R8 |
| D-06 | Matching | Matching | MARKET_PEG with NO_OFFSET default produces permanently dormant orders | Add startup validation WARN |
| D-07 | FIX | FIX | Gap-fill unresolvable timeout not documented | Document effective timeout in Feature 005 |
| D-08 | FIX | FIX | Drop copy port C FIX version (4.4) not explicitly stated | Add FIX 4.4 label to port C description |
| D-09 | FIX | FIX | Drop copy rate-limit exemption not stated | Clarify R-1/R-2 do not apply to drop copy |
| D-10 | FIX | FIX | QuoteStatusRequest (35=a) not in cross-port rejection list | Add 35=a to BusinessMessageReject list for order-entry port |
| D-11 | FIX | FIX | OrdStatus=5 (Replaced) deviation needs FIX certification disclosure | Low priority; design is clear |
| D-12 | RFQ | RFQ | Non-COUNTERED dealer quote update during NEGOTIATING not addressed | Add clarifying sentence to Rule Q-S-2 |
| D-13 | RFQ | RFQ | COVER then HIT_LIFT of same dealer's quote — execution eligibility undocumented | Add note to TE-7 |
| D-14 | RFQ | RFQ | Dealer authorization revocation between invitation and quote submission | State RF-4 re-validated at submission time |
| D-15 | RFQ | RFQ | Selection timer reset on re-entry from NEGOTIATING with only reverted quote | Confirm timer reset applies regardless |
| D-16 | RFQ | RFQ | All-INDICATIVE expiry Text field canonical form undocumented | Document canonical Text for zero-TRADEABLE window close |
| D-17 | RFQ | RFQ | `quantity-matching` config key missing from JDBC seed data and YAML schema | Add to both |
| D-18 | Pre-Trade | Pre-Trade | Account kill switch known control gap not documented for compliance | Add explicit operator note |
| D-19 | Pre-Trade | Pre-Trade | Authorization revocation does not cancel resting orders; operational requirement understated | Require admin API CancelAll or document gap |
| D-20 | Pre-Trade | Pre-Trade | N-3 mislabeled as "fat-finger absolute notional cap" in CR-1 note | Correct to N-1 |
| D-21 | Pre-Trade | Pre-Trade | WT-1 startup WARN when sessions lack firm-id | Add startup WARN |
| D-22 | Pre-Trade | Pre-Trade | N-1 notional cap ineffective at cold start with no collar — no startup WARN | Add MarketConfigValidator WARN |
| D-23 | Pre-Trade | Pre-Trade | N-4 daily volume market order notional computation undefined | Add fallback chain note |
| D-24 | Pre-Trade | Pre-Trade | A-2 participant identity tag not stated in rule text | Add "SenderCompID (tag 49)" to Rule A-2 |
| D-25 | Pre-Trade | Pre-Trade | R-1F `firm-orders-per-second=0` means disabled — not in Feature 027 | Align documentation |
| D-26 | Consistency | Consistency | RfqCommand type names in architecture diagrams use non-canonical names | Update to NEW_RFQ, SUBMIT_QUOTE |
| D-27 | Consistency | Consistency | Broken link in framework-patterns.md line 3 | Fix path to `../../system-design/system/` |
| D-28 | Consistency | Consistency | 8 stale AC count entries across feature and system index files | Update all counts |
| D-29 | Consistency | Consistency | system/_index.md NFR range and ADR range stale | Update to N-01..N-11 and ADRs 001-013 |
| D-30 | Latency | Latency | RFQ timer thread needs max batch size cap | Add `market.rfq.timer-batch-size` config |
| D-31 | Latency | Latency | BookChanged emitted for fills at levels deeper than configured depth | Add depth-change guard or explicitly reject |
| D-32 | Latency | Latency | CancelAll worst-case latency estimate missing from Feature 008 | Add estimate |
| D-33 | Latency | Latency | Buffer ownership transfer protocol for inbound MatchingCommand undocumented | Add ownership note |
| D-34 | Latency | Latency | Object2LongHashMap remediation has no committed milestone | Add target milestone |
| D-35 | Latency | Latency | PreTradeValidator megamorphism risk not documented | Add mitigation note |
| D-36 | Persistence | Persistence | Recovery timeout cross-layer WARN missing for RFQ engine | Add MarketConfigValidator rule |
| D-37 | Persistence | Persistence | Crash during recovery — safety via P-02 idempotency not stated | Add edge case confirmation |
| D-38 | Persistence | Persistence | TRIGGERED_PENDING stops survive standby crash via log replay — not stated | Add statement |
| D-39 | Persistence | Persistence | GTD expiry step missing from recovery orchestration sequence diagram | Add step |
| D-40 | Persistence | Persistence | P-03 watermark write failure policy vs promotion-time FATAL not cross-referenced | Add cross-reference |
| D-41 | Persistence | Persistence | `command-watermark-path` default may not be accessible in Topology C | Change default or add note |
| D-42 | Persistence | Persistence | Deprecated alias `recovery-timeout-seconds` handling not stated | Document fallback behavior |
| D-43 | Persistence | Persistence | `event-log-relay.host` referenced in P-18 but not in config table | Add row or remove reference |
| D-44 | Architecture | Architecture | `market-admin` missing from CLAUDE.md module table | Add row |
| D-45 | Architecture | Architecture | `market-admin` isolation exception not in constitution or ADR-001 | Add note |
| D-46 | Architecture | Architecture | `market-session` Chronicle Queue dependency not in dependency table | Add entry |
| D-47 | Architecture | Architecture | Consolidated topology deployment matrix missing | Add one-row-per-topology table |
| D-48 | Architecture | Architecture | Topology A sequencer config keys not annotated as no-ops | Add annotations |
| D-49 | Architecture | Architecture | RFQ process placement in Topology B/C not stated | Add to architecture section 2 |
| D-50 | Architecture | Architecture | Agrona counter single-writer invariant not at architecture level | Add note to section 4 |
| D-51 | Architecture | Architecture | Thread count ceiling/formula not documented | Add subsection |
| D-52 | Architecture | Architecture | Admin command wire format completeness unverified | Confirm api-contracts.md has complete AdminCommand table |
| D-53 | Architecture | Architecture | SC-11 benchmark methodology not linked from architecture | Add cross-reference |
| D-54 | Architecture | Architecture | SC-13 ClOrdID dedup has no architecture-level trace | Add reference |
| D-55 | Architecture | Architecture | SC-16 max dealers per RFQ not an architectural constraint | Add domain-level rule |
| D-56 | Architecture | Architecture | RfqEvent type 1 naming: QuoteRequestBroadcast vs DEALER_INVITED | Align names |
| D-57 | Architecture | Architecture | Kill switch config keys absent from config schema | Document or state runtime-only |
| D-58 | Architecture | Architecture | Audit config keys absent from config schema | Add market.audit.* block |
| D-59 | Architecture | Architecture | Session-layer in-flight commands during sequencer outage fate undocumented | Add note to section 3.9a |
| D-60 | Market Data | Market Data | Rule D-20/D-21 numbering inversion | Renumber |
| D-61 | Market Data | Market Data | Overview cross-reference MDA-17 should be MDA-18 | Fix reference |
| D-62 | Market Data | Market Data | Buffer size per-field breakdown in overview.md inconsistent with api-contracts | Align breakdown |
| D-63 | Market Data | Market Data | Heartbeat interval for market data FIX acceptor not in config table | Add config key |
| D-64 | Market Data | Market Data | Coalescing applicability to non-depth events undocumented | Add note to Rule D-08 |
| D-65 | Market Data | Market Data | No max buffer hold time for pool leak detection | Add recommended alert |
| D-66 | Market Data | Market Data | Relay LAST_TRADE accuracy before first DUMP_END | Document limitation |
| D-67 | Market Data | Market Data | Market-wide halt produces no system-level notification | Document as explicit limitation |
| D-68 | Completeness | Completeness | Feature 018 broken dependency link to 009-session-recovery | Fix to 009-persistence |
| D-69 | Completeness | Completeness | 4 stale README.md files (Features 022, 025, 026, 028) | Update or remove |
| D-70 | Auction | Auction | PRE_CLOSE to HALTED missing from Mermaid diagram | Add edge |
| D-71 | Auction | Auction | INTRADAY_AUCTION not split into collection/uncrossing in PH-11 table | Split row |
| D-72 | Auction | Auction | Timer/manual command collision priority undocumented | Add note to Rule PH-5 |
| D-73 | Auction | Auction | Iceberg refill during POST_CLOSE TRADE_AT_LAST not addressed | Add edge case |
| D-74 | Auction | Auction | Auction cold-start reference price fallback (no prior close, no trades) | State fall-through to higher-price |
| D-75 | Auction | Auction | TradingState to FIX SecurityTradingStatus (tag 326) mapping table missing | Add mapping table |
| D-76 | Trade Bust | Trade Bust | Auction-fill bust atomicity — partial reversal consequence undocumented | Add edge case |
| D-77 | Trade Bust | Trade Bust | No configurable bust time window — intentional but not stated as policy | Add explicit statement |
| D-78 | Trade Bust | Trade Bust | Bilateral consent absent — unilateral bust is intentional but not stated | Add explicit scope note |
| D-79 | Trade Bust | Trade Bust | Correction chain ExecRefID source ambiguous | Add sentence to Rule TB-8 |
| D-80 | Trade Bust | Trade Bust | Bust crossing midnight DailyVolumeStore behavior — edge case needs expansion | Expand edge case |
| D-81 | Trade Bust | Trade Bust | FIX 4.4 ExecTransType absence not explicitly noted | Add note to Rule TB-2 |
| D-82 | EOD | EOD | CancelAll(Day) recovery check log type ambiguous (command vs event) | Clarify command log |
| D-83 | EOD | EOD | Settlement file has no record count trailer or checksum | Add integrity verification |
| D-84 | EOD | EOD | Network filesystem atomic rename caveat undocumented | Add deployment note |
| D-85 | EOD | EOD | Next-day open sequence not documented in Feature 029 | Add section |
| D-86 | EOD | EOD | Empty business day file scope (per-shard vs per-instrument) unclear | Clarify |
| D-87 | Security | Security | Logon/Logout audit entries missing source IP | Add structured audit entry spec |
| D-88 | Security | Security | Secrets management section is a single sentence | Expand with env-var/vault guidance |
| D-89 | Security | Security | Audit log tamper-evidence relies on software append-only, not cryptographic | Add operational controls |
| D-90 | Security | Security | MiFID II RTS 25 NTP/PTP sync requirement not stated | Add deployment requirement |
| D-91 | Security | Security | MiFID II RTS 10 five-year retention not specified | Add retention requirement |
| D-92 | Security | Security | MiFID II Article 26 participant identifiers (LEI) not documented | Note as out-of-scope or in-scope |
| D-93 | Security | Security | TLS handshake rate limit not documented | Add connection-rate limit guidance |
| D-94 | Security | Security | Max concurrent sessions not bounded | Add acceptor-level limit |
| D-95 | Runbook | Runbook | Startup SLA undocumented | Add target time |
| D-96 | Runbook | Runbook | No alert thresholds for any metric | Add recommended thresholds table |
| D-97 | Runbook | Runbook | No escalation path documented | Add operational runbook stub |
| D-98 | Runbook | Runbook | GC pause alert threshold missing | Add threshold per topology |
| D-99 | Runbook | Runbook | KillSwitch post-restart checklist step missing | Add to operational procedures |
| D-100 | Runbook | Runbook | No runbook for corrupt Chronicle Queue snapshot | Add procedure |
| D-101 | Runbook | Runbook | `reporting-interval-ms` vs `reporting-interval-seconds` config key conflict | Resolve: canonical key is seconds |
| D-102 | Runbook | Runbook | `prometheus.enabled`/`statsd.enabled` vs `export.types` config conflict | Reconcile approaches |
| D-103 | Runbook | Runbook | 10 config keys present in feature docs but absent from central schema | Add to architecture section 5 |
| D-104 | Runbook | Runbook | Active FIX session count gauge missing | Add metric |
| D-105 | Runbook | Runbook | Per-rule rejection breakdown metric missing | Add rejCode label |
| D-106 | Runbook | Runbook | Stop-list aggregate depth metric missing | Add metric |
| D-107 | Runbook | Runbook | Matching standby lag metric not in catalogue | Add with alert threshold |
| D-108 | Runbook | Runbook | Various operational procedures missing (participant provisioning, rolling restart, disk full, DB failure) | Add runbook sections |

---

### Cross-Cutting Compound Risks

**[CR-1] Unencrypted transport + CompID-only auth + unauthenticated admin API = full system compromise vector**
- Contributing issues: T1-1 (security blocking issues 1, 2, 3)
- Combined risk: An attacker on the network can observe valid CompIDs, impersonate any participant, submit orders, and then use the admin API (if exposed) to issue kill switches or halt instruments. Each issue alone is serious; together they constitute a complete compromise of a regulated trading venue from a single network position.
- Assessment: BLOCKING

**[CR-2] SequenceNumberStore fsync cost + stop cascade worst case = potential 1 ms SLA breach**
- Contributing issues: T1-6 (fsync per command), Latency condition 4 (BookChanged on deep fills), Matching (stop cascade 400 submit() calls)
- Combined risk: Under worst-case stop cascade (400 submits at ~5 us/call = 2 ms) combined with per-command fsync overhead (50-200 us * N), the sequencer could compound the matching thread's burst latency with its own I/O stall. If the sequencer queues while processing the cascade's commands, backpressure propagates.
- Assessment: HIGH

**[CR-3] IOC/FOK crash recovery gap + session RECOVERY_FENCE gap = potential duplicate fills after crash**
- Contributing issues: T1-4 (IOC/FOK mid-sweep crash recovery), T2-6 (session layer RECOVERY_FENCE AC missing)
- Combined risk: If a crash occurs mid-IOC sweep and the session layer's RECOVERY_FENCE handling is not specified, the session layer may deliver orphan partial-fill ExecutionReports from the pre-crash run AND the replayed full sweep's fill reports, producing duplicate fill notifications to the client.
- Assessment: HIGH

**[CR-4] GTC lifetime contradiction + EOD stop order gap + next-day open sequence gap = undefined state after EOD**
- Contributing issues: T1-2 (GTC contradiction), T2-11 (Day TIF stops at EOD), EOD gap 8 (next-day open sequence)
- Combined risk: If GTC is intended to carry over but the domain model says it equals Day, the CancelAll(Day) scope is ambiguous. Combined with stop-list Day-TIF orders potentially being missed and no documented next-day open validation, the system could enter the next trading day with an undefined set of resting orders and stops.
- Assessment: HIGH

**[CR-5] RFQ done-away QuoteStatus=7 + counter QuoteStatus=15 = dealer OMS integration failure**
- Contributing issues: T1-10 (done-away and counter FIX codes), FIX sequencing risk 1 and 2
- Combined risk: Dealers receiving QuoteStatus=7 for done-away will conflate it with normal expiry (wrong counter incremented). Dealers receiving QuoteStatus=15 for counter will interpret it as a cross-market cancellation and never respond, causing the RFQ to stall in NEGOTIATING until the negotiation timer fires. Together, dealers cannot correctly participate in the RFQ workflow.
- Assessment: HIGH

---

### Coverage Blind Spots

1. **Performance benchmarking methodology** — No reviewer assessed the benchmark design, warm-up methodology, or order-type mix for SC-10/SC-11 throughput verification. The architecture reviewer noted the gap (condition 10) but did not evaluate the benchmark itself. Consider extending the latency reviewer or adding a benchmark reviewer.

2. **Deployment and infrastructure** — No reviewer assessed container orchestration, resource sizing, network topology, or infrastructure-as-code requirements. The runbook reviewer identified operational gaps but did not evaluate deployment architecture. A deployment/infrastructure reviewer may be warranted for Topology B/C.

3. **FIX certification process** ✓ *addressed* — The FIX reviewer verified protocol correctness but no reviewer assessed the FIX certification test plan, the OrdStatus=5 deviation disclosure document, or the counterparty onboarding guide. These are operational artifacts that should exist before go-live. **Resolution:** all three are documented as explicit v1 limitations in `docs/system-design/features/005-fix-session/requirements.md` (v1 Limitations section), with v2 deliverable descriptions. They are out of scope for v1 and will not cause a review gap because their absence is now declared rather than silent.

4. **Feature 010 (Observability) design quality** ✓ *addressed* — The runbook reviewer assessed the observability doc's operational completeness, but no reviewer assessed the observability design itself (metric naming conventions, tag cardinality, Micrometer binder correctness, Prometheus scrape impact). **Resolution:** two reviewers created — `agents/system-review/observability-reviewer.md` (naming conventions, tag cardinality, catalogue completeness, alert rules) and `agents/tech-review/observability-reviewer.md` (Micrometer binder correctness, Prometheus scrape safety, `MetricsReporter` delta/supplier semantics, Log4j2 configuration, `CountersManager` sizing).

5. **Feature 021 (Operator Admin API) design completeness** ✓ *addressed* — The architecture reviewer noted the admin command wire format gap (condition 9) and the security reviewer assessed admin API auth, but no reviewer performed a dedicated admin API design review (command set completeness, idempotency, error handling, rate limiting of admin commands). **Resolution:** two general-purpose API reviewers created — `agents/system-review/api-design-reviewer.md` (completeness, idempotency, error taxonomy, concurrency semantics, cross-interface consistency, rate limiting, audit trail) and `agents/tech-review/api-implementation-reviewer.md` (HTTP status codes, request validation, response schema, transport thread safety, HA fencing, routing correctness, audit log). Both are parameterised for reuse on any API feature; Feature 021 is the primary target.

6. **Cross-topology integration testing strategy** ✓ *addressed* — No reviewer assessed how the three topologies (A, B, C) are tested in CI/CD, whether topology-specific integration tests exist, or how topology switching is validated. **Resolution:** NFR N-11 (Topology Coverage) and SC-18–SC-20 added to `docs/system-design/system/quality-requirements.md`, making the per-topology test obligations explicit. `agents/tech-review/test-coverage-reviewer.md` extended with §8 (Topology Coverage Strategy) covering: Topology A as the CI/CD fast path, Topology B multi-process integration test infrastructure, Topology C smoke test (or accepted v1 limitation), topology-switching validation (SC-20), and test topology tagging/categorisation scheme.

---

### Individual Review Summary

| Reviewer | Status | Blocking | Conditions | Notes |
|----------|--------|----------|------------|-------|
| Matching | APPROVED WITH CONDITIONS | 0 | 8 | Thorough; FOK/iceberg and peg/reprice are the key gaps |
| FIX | APPROVED WITH CONDITIONS | 0 | 8 | QuoteStatus codes and done-away/counter message types are the critical issues |
| RFQ | APPROVED WITH CONDITIONS | 0 | 10 | Zero-dealer, W-3 premature HIT_LIFT, and done-away contradictions across docs |
| Pre-Trade | APPROVED WITH CONDITIONS | 0 | 7 | OTR counting, account kill switch, and authorization revocation gaps |
| Consistency | APPROVED WITH CONDITIONS | 0 | 13 | MatchingCommand 72-vs-144 byte stale references; 8 stale AC counts |
| Latency | APPROVED WITH CONDITIONS | 0 | 4 | RFQ timer batch size, BookChanged depth guard, CancelAll estimate |
| Persistence | APPROVED WITH CONDITIONS | 0 | 7 | IOC/FOK crash recovery is highest-risk gap; standby event log and Topology C relay |
| Architecture | APPROVED WITH CONDITIONS | 0 | 18 | BookDelta wire format, topology matrix, startup ordering, config gaps |
| Market Data | APPROVED WITH CONDITIONS | 0 | 7 | Relay DepthCache contradiction; buffer field breakdown inconsistency |
| Completeness | APPROVED WITH CONDITIONS | 0 | 6 | All 28 features complete; 4 stale READMEs, 1 broken link |
| Auction | APPROVED WITH CONDITIONS | 0 | 6 | IEP out-of-scope note, stop trigger sequencing, tag 326 mapping |
| Trade Bust | APPROVED WITH CONDITIONS | 0 | 6 | Time-priority contradiction, missing accumulators, BustCorrectionEvent wire format |
| EOD | APPROVED WITH CONDITIONS | 0 | 5 | GTC contradiction (blocking in substance), settlement file scope, stop TIF |
| Security | BLOCKED | 3 | 6 | No TLS, no auth, no admin auth — blocking for regulated venue |
| Runbook | APPROVED WITH CONDITIONS | 0 | 8 | No alert thresholds, no escalation, config key conflicts, missing procedures |
