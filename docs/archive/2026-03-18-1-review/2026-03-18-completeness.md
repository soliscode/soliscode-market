# Design Review: Feature Completeness — 2026-03-18

> Reviewer: agents/system-review/feature-completeness-reviewer.md

## Review Status: APPROVED WITH CONDITIONS

The feature set is substantially complete and ready to begin `/tech-design` for Features 001–017 and 020–024 and 027. Eight features are blocked at the Stub level and must be addressed before tech-design attempts them. Several minor documentation quality issues require remediation across otherwise-approved features.

## Conditions

| # | Condition | Affected Features |
|---|-----------|-------------------|
| C-01 | Feature 018 (Pre-Trade Risk Limits) has no requirements.md or design.md. It is referenced as the "risk limits insertion point" in Feature 004's design but the rules are unwritten. Tech-design for Feature 018 is blocked. | 018 |
| C-02 | Feature 022 (Trade Bust/Correction) has no requirements.md or design.md. It is referenced in Feature 017 drop-copy (amended execution reports). Tech-design for Feature 022 is blocked. | 022 |
| C-03 | Feature 025 (Peg Orders) has no requirements.md or design.md. Pre-trade validation stubs (P-PEG-1..4) exist in Feature 004 but the FIX encoding, matching-layer re-evaluation protocol, and MatchingCommand extension are undefined. Tech-design for Feature 025 is blocked. | 025 |
| C-04 | Feature 026 (Incremental Market Data) has no requirements.md or design.md. Feature 013 design explicitly defers incremental refresh (35=X) to Feature 026; nothing further is specified. Tech-design for Feature 026 is blocked. | 026 |
| C-05 | Feature 028 (Order Audit Trail) has no requirements.md or design.md beyond a README stub. The CAT/MiFID II RTS 25 timestamp and field requirements are unspecified. Tech-design for Feature 028 is blocked. | 028 |
| C-06 | Feature 029 (End-of-Day Processing) has no requirements.md or design.md beyond a README stub. Trigger modes and settlement modes are described at a high level but no rules, ACs, or design exist. Tech-design for Feature 029 is blocked. | 029 |
| C-07 | AC count discrepancies between _index.md and actual requirements files. These must be corrected so the _index accurately reflects the implemented specifications. | 001, 006, 007, 013, 015 |
| C-08 | Feature 021 design.md states "All acceptance criteria are defined in requirements.md (AC-AD-01 through AC-AD-28)" but requirements.md goes to AC-AD-30 (including AC-AD-29 and AC-AD-30 for HA fencing). The design.md reference is stale and must be updated. | 021 |

---

## Maturity Summary

| Feature | Title | Maturity | Files Present |
|---------|-------|----------|---------------|
| 001 | CLOB Matching Engine | Complete | requirements.md, design.md |
| 002 | Order Lifecycle | Complete | requirements.md, design.md |
| 003 | IOC/FOK Orders | Complete | requirements.md, design.md |
| 004 | Pre-Trade Checks | Complete | requirements.md, design.md |
| 005 | FIX Session | Complete | requirements.md, design.md |
| 006 | Market Data | Complete | requirements.md, design.md |
| 007 | Stop Order Trigger | Complete | requirements.md, design.md |
| 008 | Cancel-on-Disconnect | Complete | requirements.md, design.md |
| 009 | Persistence | Complete | requirements.md, design.md |
| 010 | Observability | Complete | requirements.md, design.md |
| 011 | RFQ Engine | Complete | requirements.md, design.md |
| 012 | Matching HA | Complete | requirements.md, design.md |
| 013 | Market Data HA | Complete | requirements.md, design.md |
| 014 | Session HA | Complete | requirements.md, design.md |
| 015 | Audit HA | Complete | requirements.md, design.md |
| 016 | Market Phases/Auctions | Complete | requirements.md, design.md |
| 017 | Drop Copy | Complete | README.md, requirements.md, design.md |
| 018 | Pre-Trade Risk Limits | Stub | README.md only |
| 019 | Fat-Finger Protection | Subsumed | README.md only (intentional — subsumed by F004 Rule N-1) |
| 020 | Kill Switch | Complete | requirements.md, design.md |
| 021 | Operator Admin API | Complete | requirements.md, design.md |
| 022 | Trade Bust/Correction | Stub | README.md only |
| 023 | Iceberg Orders | Complete | requirements.md, design.md |
| 024 | Minimum Quantity Orders | Complete | requirements.md, design.md |
| 025 | Peg Orders | Stub | README.md only |
| 026 | Incremental Market Data | Stub | README.md only |
| 027 | Rate Limiting | Complete | requirements.md, design.md |
| 028 | Order Audit Trail | Stub | README.md only |
| 029 | End-of-Day Processing | Stub | README.md only |

**Complete: 21** | **Stub: 7** | **Subsumed: 1**

---

## AC Count Discrepancies (Condition C-07)

| Feature | _index.md states | Actual count in requirements.md | Delta |
|---------|-----------------|-------------------------------|-------|
| 001 | 27 ACs | 30 (AC-CLOB-01..30) | +3 |
| 006 | 56 ACs | 57 (AC-MD-01..57) | +1 |
| 007 | 20 ACs | 22 (AC-ST-01..22) | +2 |
| 013 | 16 ACs | 17 (AC-MDA-01..17) | +1 |
| 015 | 8 ACs | 10 (AC-AU-01..10) | +2 |

_index.md undercounts in all five cases. The requirements files are authoritative; the index must be updated.

---

## Requirements Quality

### Features 001–003 (CLOB, Order Lifecycle, IOC/FOK): HIGH
All three have complete numbered rule sets, testable ACs with unit/integration classification, edge case sections, dependency tables, and configuration tables. Feature 001 has 30 ACs covering the full matching surface including SMP, price collar, pool management, and book invariants. Feature 003 correctly handles the stop-IOC/FOK rejection interaction with Feature 005.

### Feature 004 (Pre-Trade Checks): HIGH
A 29-step validation pipeline with rules P-1..P-PEG-4, Q-1..Q-5, T-1..T-4, TM-1, I-1..I-2, A-1..A-2, D-1, R-1..R-2, and RFQ rules — 139 ACs per _index. The file is the largest in the system (estimated 400+ lines). Rule R-1 is explicitly marked as superseded by Feature 027, which is clean. Pre-trade validation stubs for Feature 025 peg orders (P-PEG-1..4) are present but note that FIX encoding details are deferred to Feature 025's requirements.

### Feature 005 (FIX Session): HIGH
20 ACs covering Logon gating, HeartBtInt negotiation (SERVER_WINS/CLIENT_WINS), sequence reset policies (CONTINUE/RESET_ON_LOGON/HONOR_RESET_FLAG), double-logon collision (FORCE_LOGOUT_OLD/REJECT_NEW), cross-port rejection, ClOrdID dedup with PossDupFlag bypass, and CoD-fill gap-fill. Edge cases include 48-bit orderId counter exhaustion guard and single-writer invariant. Well specified.

### Feature 006 (Market Data): HIGH
21 rules (D-01..D-21) covering depth levels, subscription types, rate limiting, time-series sink, incremental relay (Topology C), and message throttling. 57 ACs. Rule D-21 explicitly defers incremental refresh (35=X) to Feature 026, which is appropriate.

### Feature 007 (Stop Orders): HIGH
15 rules covering trigger conditions (last-trade price), stop-limit/stop-market conversion, TRIGGERED_PENDING state, cascade trigger handling, and SMP on re-entry. 22 ACs (not 20 as indexed). Collar exemption for triggered stops is documented. Edge cases cover gap-fill of trigger reports during session disconnect.

### Feature 008 (Cancel-on-Disconnect): HIGH
10 ACs. Clear CancelAll dispatch protocol, PendingCancelAll registry pattern, Logon gating against pending CancelAll, and fill-routing for CoD=false sessions. Well-bounded scope.

### Feature 009 (Persistence): HIGH
20 rules (P-01..P-20) covering Chronicle Queue fsync policy, segment sizing, snapshot two-phase split, RECOVERY_FENCE sentinel, OrderContext log format/compaction, Topology C EventLogRelayServer, and event dedup on SPSC. Recovery orchestration steps and ordering rationale are clearly stated.

### Feature 010 (Observability): HIGH
9 ACs. Full metric catalogue with type annotations, off-heap counter rationale, structured JSON log format, and async log appender config. Concise but complete.

### Feature 011 (RFQ Engine): HIGH
Requirements cover all four window strategies (W-1..W-4), quote states (per-dealer), quote type enforcement (QT-1..QT-2), quote presentation and ranking (QP-1..QP-3), execution modes (TE-1..TE-8), quantity matching (TE-4), negotiation (optional single-round), cancel/disconnect handling, and config-level startup FATAL combinations. 87 ACs. Very thorough.

### Feature 012 (Matching HA): HIGH
4 rules with 11 rolling-update sub-rules. 15 ACs. RTO breakdown table is explicit and quantified (approx. 12 seconds with defaults). TRIGGERED_PENDING idempotency mechanism is well-specified.

### Feature 013 (Market Data HA): HIGH
16 rules (MDA-01..16) with 17 ACs. DepthCache freshness guarantee is well-argued. Topology B and C diverge cleanly.

### Feature 014 (Session HA): HIGH
15 rules (SL-01..15) with 16-17 ACs. 7-step crash recovery sequence is precise and includes the critical ordering constraint (wait for matching RECOVERED signal before event-log catch-up).

### Feature 015 (Audit HA): HIGH
10 ACs (not 8 as indexed). Transactional watermark update is the key correctness property and is well-specified.

### Feature 016 (Market Phases/Auctions): HIGH
11 rules (PH-1..PH-11 plus AU-1..AU-5 plus CB-1..CB-2) covering a 10-state machine, pluggable auction strategies, circuit breaker with cooldown. 42 ACs. Dependency on Feature 004 Rule I-2 supersession is explicit.

### Feature 017 (Drop Copy): HIGH
20 rules (DC-1..DC-20). 16 ACs. DropCopyAcceptor, DropCopyDispatcher, per-session SPSC queue, and threading model are specified.

### Feature 020 (Kill Switch): HIGH
14 rules (KS-1..KS-14). 26 ACs. Two-step block-then-cancel protocol, RFQ cancellation interaction, and PreTradeValidator step 0 integration are all specified.

### Feature 021 (Operator Admin API): HIGH
14 rules (AD-1..AD-15). 30 ACs (AC-AD-01..AC-AD-30). FIX and REST mappings are complete. Minor issue: design.md still references "AC-AD-01 through AC-AD-28" — stale after AD-15 was added (Condition C-08).

### Features 023–024 (Iceberg, MinQty): HIGH
Both have wire format tables, component interaction sections, allocation impact analyses, and edge case treatment. MatchingCommand extension is documented per feature.

### Feature 027 (Rate Limiting): HIGH
WeightedTokenBucket pseudocode, FirmTokenBucket concurrency model, session bucket refund on firm rejection, OTR circular-buffer slot algorithm. All in market-session per layer isolation.

---

## Design Quality

### Features 001–011: HIGH
All have clear scope/out-of-scope boundaries, derivation note tables, pseudocode/data flow sequences, and named components per module. Layer isolation is respected throughout.

### Feature 012–015 (HA designs): HIGH
All four follow the same architectural pattern (lease, heartbeat, watcher, fencing token) and are mutually consistent.

### Feature 016 (Market Phases/Auctions): HIGH
New components (AuctionManager, AuctionStrategy, CircuitBreakerMonitor, PostCloseManager, ClosingPriceStore) are identified, placed in correct modules, and interactions with existing features are specified.

### Feature 017 (Drop Copy): HIGH
Threading model, component structure, and reconnect replay are all clear.

### Feature 020–021 (Kill Switch, Admin API): HIGH
Feature 021 correctly introduces a new `market-admin` module with appropriate dependency scope. Feature 020 two-step block-then-cancel protocol is well-specified.

### Features 023–024 (Iceberg, MinQty): HIGH
Both have allocation analysis and wire format documentation. Note: MatchingCommand grows from 48 bytes to 56 (Feature 023) and further by 8 bytes (Feature 024); final combined layout must be produced during tech-design.

### Feature 027 (Rate Limiting): HIGH
All algorithms are specified with pseudocode and concurrency notes.

---

## Coverage Gaps

1. **Feature 018 is referenced but unwritten.** Feature 004 design identifies a "risk limits insertion point" and Feature 021 requirements mention pre-trade risk limits. No rules or ACs exist.

2. **Feature 022 is referenced but unwritten.** Feature 017 (Drop Copy) mentions "amended execution reports" for busted trades. Feature 028 (Order Audit Trail) will need to record bust events.

3. **Feature 025 (Peg Orders) has partial content in Feature 004** (P-PEG-1..4) but no matching-layer design. The re-evaluation-on-book-change protocol is architecturally significant — peg orders require the matching layer to act on every BookChanged event, a new pattern not present in the current InstrumentProcessor design.

4. **Feature 026 (Incremental Market Data) is explicitly deferred** by Features 013 and 006. When designed, it will modify the market data layer's buffer pool design.

5. **Feature 028 (Order Audit Trail) builds on Feature 015** but is undesigned. CAT and MiFID II RTS 25 requirements for pre-execution timestamps and amendment records are unspecified.

6. **Feature 029 (End-of-Day Processing) interacts with Features 016 and 009** but has no rules or design.

7. **MatchingCommand final wire format not consolidated.** Feature 023 increases MatchingCommand from 48 to 56 bytes; Feature 024 adds a further 8 bytes (+minQty). The tech-design phase must produce a single canonical MatchingCommand SBE schema from both contributions.

8. **Feature 021 has no AC for planned handoff initiation gate.** AC-AD-19 (system health query) is the closest but does not cover the gate-and-reject behavior tied to lag threshold checks from Features 012 and 013.

---

## Inter-Feature Dependency Map

```
001 (CLOB) ←── 002, 003, 007, 016, 023, 024
004 (Pre-Trade) ←── 001, 002, 003, 005, 007, 011, 016, 018*, 023, 024, 025*, 027
004 supersedes R-1 → 027 (Rate Limiting replaces Rule R-1)
005 (FIX Session) ←── 004, 006, 008, 009, 023
006 (Market Data) ←── 001, 005; deferred → 026*
007 (Stop Triggers) ←── 001, 002, 016
008 (CoD) ←── 005, 011, 016
009 (Persistence) ←── 001, 002, 005, 012, 013, 014, 015
011 (RFQ) ←── 004, 005, 006, 008, 012*
012 (Matching HA) ←── 001, 002, 007, 009
013 (Market Data HA) ←── 006, 009, 012
014 (Session HA) ←── 005, 009
015 (Audit HA) ←── 009
016 (Phases/Auctions) ←── 001, 004, 006, 007, 008; triggers → 029*
017 (Drop Copy) ←── 002, 005, 022*
018* (Risk Limits) ←── 004
019 → subsumed by 004 Rule N-1
020 (Kill Switch) ←── 001, 004, 005, 008, 011
021 (Admin API) ←── 016, 020, 027; uses 012+013 (planned handoff gate)
022* (Trade Bust) ←── 002, 017
023 (Iceberg) ←── 001, 002, 004, 005, 006, 007, 009, 016, 024
024 (MinQty) ←── 001, 004, 016, 023
025* (Peg Orders) ←── 001, 004, 006
026* (Incremental MD) ←── 006, 013
027 (Rate Limiting) ←── 004, 010, 020
028* (Audit Trail) ←── 015, 022*
029* (EOD) ←── 009, 016
```

*Stub — dependency cannot be verified at this time.

---

## Readiness Table

| Feature | Level | Readiness | Blocking Gaps |
|---------|-------|-----------|---------------|
| 001 | Complete | Ready | AC count in _index needs correction (+3) |
| 002 | Complete | Ready | |
| 003 | Complete | Ready | |
| 004 | Complete | Ready | F027 supersedes Rule R-1; design.md should note this |
| 005 | Complete | Ready | |
| 006 | Complete | Ready | AC count in _index needs correction (+1) |
| 007 | Complete | Ready | AC count in _index needs correction (+2) |
| 008 | Complete | Ready | |
| 009 | Complete | Ready | |
| 010 | Complete | Ready | |
| 011 | Complete | Ready | |
| 012 | Complete | Ready | |
| 013 | Complete | Ready | AC count in _index needs correction (+1) |
| 014 | Complete | Ready | |
| 015 | Complete | Ready | AC count in _index needs correction (+2) |
| 016 | Complete | Ready | |
| 017 | Complete | Ready | |
| 018 | Stub | Not Ready | No requirements or design |
| 019 | Subsumed | N/A | |
| 020 | Complete | Ready | |
| 021 | Complete | Ready | design.md AC range reference stale (should read AC-AD-01..30) |
| 022 | Stub | Not Ready | No requirements or design |
| 023 | Complete | Ready | MatchingCommand wire format must be coordinated with Feature 024 |
| 024 | Complete | Ready | MatchingCommand wire format must be coordinated with Feature 023 |
| 025 | Stub | Not Ready | No requirements or design |
| 026 | Stub | Not Ready | No requirements or design |
| 027 | Complete | Ready | |
| 028 | Stub | Not Ready | No requirements or design |
| 029 | Stub | Not Ready | No requirements or design |

**Ready for tech-design: 21 features** (001–017, 020–021, 023–024, 027)
**Blocked: 7 features** (018, 022, 025, 026, 028, 029)
**Not applicable: 1** (019, subsumed)
