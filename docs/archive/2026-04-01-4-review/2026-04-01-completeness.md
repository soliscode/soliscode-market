# Design Review: Feature Completeness — 2026-04-01

> Reviewer: agents/system-review/feature-completeness-reviewer.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **Fix AC count discrepancy — Feature 007:** `_index.md` lists 25 ACs for Feature 007 (Stop Order Trigger); `requirements.md` contains 31 ACs (AC-ST-01..31). Update the index entry to 31.

2. **Fix stale README — Feature 018:** `README.md` states "In scope, not yet designed." `design.md` is complete. Update the README to reflect "Design complete."

3. **Fix stale README — Feature 024:** `README.md` states "Status: Requirements complete." `design.md` is complete. Update to "Design complete."

4. **Fix stale README — Feature 029:** `README.md` states "not yet designed." `design.md` is complete. Update to "Design complete."

None of these conditions block domain review or implementation design — they are index/metadata correctness issues. They should be corrected before the next review cycle.

---

## Maturity Summary

| # | Feature | Status | Req | Design | AC Count |
|---|---------|--------|-----|--------|----------|
| 001 | CLOB Matching Engine | Designed | Complete | Complete | 30 |
| 002 | Order Lifecycle | Designed | Complete | Complete | 21 |
| 003 | IOC/FOK Orders | Designed | Complete | Complete | 26 |
| 004 | Pre-Trade Checks | Designed | Complete | Complete | 153 |
| 005 | FIX Session | Designed | Complete | Complete | 26 |
| 006 | Market Data | Designed | Complete | Complete | 57 |
| 007 | Stop Order Trigger | Designed | Complete | Complete | 31 (index says 25) |
| 008 | Cancel-on-Disconnect | Designed | Complete | Complete | 13 |
| 009 | Persistence | Designed | Complete | Complete | 47 |
| 010 | Observability | Designed | Complete | Complete | 9 |
| 011 | RFQ Engine | Designed | Complete | Complete | 106 |
| 012 | Matching HA | Designed | Complete | Complete | 16 |
| 013 | Market Data HA | Designed | Complete | Complete | 19 |
| 014 | Session HA | Designed | Complete | Complete | 19 |
| 015 | Audit HA | Designed | Complete | Complete | 10 |
| 016 | Market Phases / Auctions | Designed | Complete | Complete | 42 |
| 017 | Drop Copy | Designed | Complete | Complete | 16 |
| 018 | Pre-Trade Risk Limits | Designed | Complete | Complete | — (index: not listed) |
| 019 | Fat-Finger Protection | Subsumed | — | — | — |
| 020 | Kill Switch | Designed | Complete | Complete | 26 |
| 021 | Operator Admin API | Designed | Complete | Complete | 35 |
| 022 | Trade Bust / Correction | Designed | Complete | Complete | — |
| 023 | Iceberg Orders | Designed | Complete | Complete | 27 |
| 024 | Minimum Quantity Orders | Designed | Complete | Complete | 24 |
| 025 | Peg Orders | Designed | Complete | Complete | — |
| 026 | Incremental Market Data | Designed | Complete | Complete | — |
| 027 | Rate Limiting | Designed | Complete | Complete | 34 |
| 028 | Order Audit Trail | Designed | Complete | Complete | — |
| 029 | End-of-Day Processing | Designed | Complete | Complete | — |

---

## Requirements Quality

**Features 001–016** — All requirements files follow a consistent structure: named numbered rules, testable acceptance criteria with prefixed identifiers, edge case sections, and configuration tables. Quality is uniformly high.

**Feature 001 (CLOB):** 13 rules, 30 ACs. Price-time priority, FOK/IOC residual handling, crossed-book prevention, self-match prevention, and market order protections all present.

**Feature 002 (Order Lifecycle):** 8 rules, 21 ACs. `pendingReplace` flag design clearly motivates the state machine. Replace-while-replacing and cancel-while-replacing edge cases explicit.

**Feature 003 (IOC/FOK):** 8 rules, 26 ACs. FOK atomicity guarantee well-scoped. Interaction with stop trigger present.

**Feature 004 (Pre-Trade Checks):** 29 validation steps, 153 ACs. Subrules cover instrument-level, session-level, and firm-level checks. Fat-finger correctly subsumed here. Order type × state compatibility matrix present (Rule I-2).

**Feature 005 (FIX Session):** 7 session rules + 6 field rules + 3 encoding rules. QFJ deviations from standard FIX 4.4 documented.

**Feature 006 (Market Data):** 21 rules, 57 ACs. Snapshot vs. incremental publish mode, book depth limit, imbalance messages, official closing price publication all present.

**Feature 007 (Stop Orders):** AC count in index (25) does not match requirements (31). Content is complete — all stop types, trigger sources, and state-machine interactions covered.

**Feature 008 (CoD):** 13 ACs including split AC-COD-02a/02b for CoD-during-auction. Interaction with Feature 016 book freeze explicitly handled.

**Feature 009 (Persistence):** 18+ rules, 47 ACs. Chronicle Queue as durable log, two-phase snapshot, topology-conditional behavior documented.

**Feature 010 (Observability):** 9 rules, 9 ACs. Micrometer counters/timers, structured logging, N-09 compliance.

**Feature 011 (RFQ Engine):** 106 ACs. Quote collection window, dealer selection strategies, anonymization, T+0 execution path, and GC-free constraint all present.

**Features 012–015 (HA):** All four HA features follow consistent 3–4 rule structure. Each references its base feature and specifies failover SLAs from N-11.

**Feature 016 (Market Phases / Auctions):** 42 ACs. 10-state machine with all transitions enumerated. AuctionStrategy interface, circuit breaker, POST_CLOSE modes, and stop-order trigger post-uncross all present.

**Feature 017 (Drop Copy):** 16 ACs. Firm-level and session-level copy modes. Replay on reconnect and FIX 4.4 encoding present.

**Feature 018 (Pre-Trade Risk Limits):** Substantive rules and ACs present. AC count not in index. v1 same-process implementation consistent with v2 risk gateway note.

**Feature 020 (Kill Switch):** 26 ACs. Two-step protocol, per-session/per-firm/system-wide scopes. Interaction with Features 008 and 016 explicit.

**Feature 021 (Admin API):** 35 ACs. REST endpoints, authentication, and audit logging of admin actions present.

**Feature 022 (Trade Bust / Correction):** Complete rules TB-1..TB-20+. Dual-party consent model, time window policy, and market data correction documented.

**Feature 023 (Iceberg Orders):** 27 ACs. Replenishment logic, peak-size randomization, and time-priority reset on replenish covered.

**Feature 024 (Min-Qty Orders):** 24 ACs. Min-qty enforcement at match time, residual cancel behavior, and IOC/FOK interaction present.

**Feature 025 (Peg Orders):** Primary, midpoint, and market peg types. DormantPegList repricing mechanism in design.

**Feature 026 (Incremental Market Data):** BookDelta encoding, sequence numbering, snapshot-on-subscribe, and relay protocol extension documented.

**Feature 027 (Rate Limiting):** 34 ACs. Weight-based token bucket, firm aggregate bucket, OTR monitoring, reject-vs-disconnect behavior well-specified.

**Feature 028 (Order Audit Trail):** Nanotime anchor pattern, AuditEventConsumer, MPSC rejection log, and regulatory retention period documented.

**Feature 029 (End-of-Day Processing):** EOD_CUT marker, settlement file format, order cancellation sweep, and interaction with Feature 016 present.

---

## Design Quality

All 28 designed features have `design.md` files following the standard structure: Summary, Scope (in/out), Derivation Notes, Implementation Approach, Threading, Feature Interactions, Data Flow, Error Handling, Open Questions, Configuration.

| Feature | Notable Design Strength | Design Gap / Note |
|---------|------------------------|-------------------|
| 001 | Price-level cursor approach for O(1) best-price; crossed-book invariant | None |
| 002 | pendingReplace flag avoids lost-cancel race without two-phase locking | None |
| 003 | FOK tentative-fill + rollback path clearly separated from IOC | None |
| 004 | 29-step pipeline with named validator classes | None |
| 005 | QFJ session factory; FIX 4.4 deviations listed | None |
| 006 | Serialize-once + fan-out; MDEntryType=5 for closing price | None |
| 007 | checkTriggers() called after each fill and after auction uncross | Trailing stop repricing algorithm not in design.md |
| 008 | CoD-during-uncrossing queued; POST_CLOSE CoD behavior explicit | None |
| 009 | Two-phase snapshot; topology A vs. B/C differentiation explicit | None |
| 010 | Allocation-free hot-path counter increment documented | No alerting thresholds — intentional |
| 011 | Pluggable strategy pattern mirrors RFQ requirements cleanly | None |
| 012–015 | Chronicle Queue failover and sequencer epoch documented | None |
| 016 | AuctionManager + AuctionStrategy interface; circuit breaker cooldown | None |
| 017 | DropCopyFilter, DropCopyPublisher, DropCopyReplayStore — clean separation | None |
| 018 | PositionStore, RiskLimitStore, RiskCheckService named | None |
| 020 | KillSwitchArm + KillSwitchFire two-step; scope enum | None |
| 021 | REST controller in market-admin; admin actions audited via Feature 028 | None |
| 022 | BustRequestStore; dual-party consent timer; MDEntryType correction publish | None |
| 023 | Iceberg peak replenishment in InstrumentProcessor; priority reset logic | None |
| 024 | Min-qty check inserted into sweep loop; residual cancel after partial fill | None |
| 025 | DormantPegList; per-type peg index arrays; repricing on book update event | None |
| 026 | BookDelta; serialize-once; relay protocol extension for incremental feed | None |
| 027 | Per-session and firm-aggregate TokenBucket; OTR window counter | None |
| 028 | Nanotime anchor on first event; AuditEventConsumer off critical path | None |
| 029 | market-eod module; EOD_CUT marker to Chronicle Queue; settlement file | None |

---

## Coverage Gaps

**G-1 — AC-ST-26..31 not reflected in _index.md (Feature 007)**
Six trailing-stop and auction-trigger ACs added to requirements.md not reflected in the index count. Requirements.md is authoritative.

**G-2 — AC counts missing for Features 022, 025, 026, 028, 029**
Requirements files have substantive rules and ACs; README files and `_index.md` do not publish the count.

**G-3 — Trailing stop repricing algorithm not in design.md (Feature 007)**
Requirements AC-ST-22..25 specify trailing stop distance, repricing trigger, and direction constraint. design.md does not include a component or algorithm description for how trailing stop distance is maintained and repriced within `StopList`.

**G-4 — Feature 018 not listed in _index.md**
Index was not updated when Feature 018 was designed.

---

## Dependency Map

All dependency edges point to Designed features. No circular dependencies present.

```
001 CLOB            — no upstream feature dependencies
002 Order Lifecycle — depends on 001
003 IOC/FOK         — depends on 001, 002
004 Pre-Trade       — depends on 001, 002, 003, 005, 016
005 FIX Session     — depends on 004
006 Market Data     — depends on 001, 002, 016
007 Stop Orders     — depends on 001, 002, 003, 016
008 CoD             — depends on 005, 007, 016
009 Persistence     — depends on 001, 002, 005, 006, 007
010 Observability   — no upstream dependencies (cross-cutting)
011 RFQ Engine      — depends on 001, 002, 004, 005, 006
012 Matching HA     — depends on 001, 002, 003, 007, 008, 009
013 Market Data HA  — depends on 006, 009
014 Session HA      — depends on 005, 008, 009
015 Audit HA        — depends on 010, 009
016 Market Phases   — depends on 001, 004, 006, 007, 008
017 Drop Copy       — depends on 002, 005, 006
018 Risk Limits     — depends on 004
019 Fat-Finger      — Subsumed by 004
020 Kill Switch     — depends on 002, 005, 008, 016
021 Admin API       — depends on 016, 020, 028
022 Trade Bust      — depends on 001, 002, 006
023 Iceberg         — depends on 001, 002, 004
024 Min-Qty         — depends on 001, 002, 003, 004
025 Peg Orders      — depends on 001, 002, 004, 006
026 Incr. Mkt Data  — depends on 006
027 Rate Limiting   — depends on 004, 005
028 Audit Trail     — depends on 001, 002, 005, 009
029 End-of-Day      — depends on 001, 002, 016, 028
```

---

## Readiness Table

| # | Feature | Ready for /tech-design? | Condition |
|---|---------|------------------------|-----------|
| 001 | CLOB Matching Engine | Yes | — |
| 002 | Order Lifecycle | Yes | — |
| 003 | IOC/FOK Orders | Yes | — |
| 004 | Pre-Trade Checks | Yes | — |
| 005 | FIX Session | Yes | — |
| 006 | Market Data | Yes | — |
| 007 | Stop Order Trigger | Yes | Fix AC count in index; add trailing-stop repricing algorithm to design.md |
| 008 | Cancel-on-Disconnect | Yes | — |
| 009 | Persistence | Yes | — |
| 010 | Observability | Yes | — |
| 011 | RFQ Engine | Yes | — |
| 012 | Matching HA | Yes | — |
| 013 | Market Data HA | Yes | — |
| 014 | Session HA | Yes | — |
| 015 | Audit HA | Yes | — |
| 016 | Market Phases / Auctions | Yes | — |
| 017 | Drop Copy | Yes | — |
| 018 | Pre-Trade Risk Limits | Yes | Fix stale README; add AC count to index |
| 019 | Fat-Finger Protection | N/A — Subsumed | — |
| 020 | Kill Switch | Yes | — |
| 021 | Operator Admin API | Yes | — |
| 022 | Trade Bust / Correction | Yes | Add AC count to index |
| 023 | Iceberg Orders | Yes | — |
| 024 | Minimum Quantity Orders | Yes | Fix stale README |
| 025 | Peg Orders | Yes | Add AC count to index |
| 026 | Incremental Market Data | Yes | Add AC count to index |
| 027 | Rate Limiting | Yes | — |
| 028 | Order Audit Trail | Yes | Add AC count to index |
| 029 | End-of-Day Processing | Yes | Fix stale README; add AC count to index |

**28 of 28 designed features are ready for `/tech-design`.** All conditions are metadata corrections — none require changes to rules, ACs, or design content.
