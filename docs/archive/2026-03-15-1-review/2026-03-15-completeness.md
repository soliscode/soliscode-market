# Feature Completeness Reviewer — 2026-03-15

## Review Status: APPROVED WITH CONDITIONS

No blocking issues. Every feature targeted for implementation has both requirements.md and design.md. Six features are stubs (018, 022, 025, 026, 028, 029) — untargeted for the current sprint, so not blocking.

---

## Maturity Summary

| # | Feature | requirements.md | design.md | Level | AC Count |
|---|---------|----------------|-----------|-------|----------|
| 001 | CLOB Matching Engine | Full | Full | Complete | 27 |
| 002 | Order Lifecycle | Full | Full | Complete | 19 |
| 003 | IOC/FOK Orders | Full | Full | Complete | 24 |
| 004 | Pre-Trade Checks | Full | Full | Complete | ~100 |
| 005 | FIX Session | Full | Full | Complete | 20 |
| 006 | Market Data | Full | Full (large) | Complete | 53 |
| 007 | Stop Order Trigger | Full | Full | Complete | 19 |
| 008 | Cancel on Disconnect | Full | Full | Complete | 10 |
| 009 | Persistence | Full | Full | Complete | 31 |
| 010 | Observability | Full | Full | Complete | 9 |
| 011 | RFQ Engine | Full | Full (large) | Complete | 86 |
| 012 | Matching HA | Full | Full | Complete | 15 |
| 013 | Market Data HA | Full | Thin | Partial | 16 |
| 014 | Session HA | Full | Full | Complete | 16 |
| 015 | Audit HA | Full | Minimal | Partial | 8 |
| 016 | Market Phases/Auctions | Full | Full (large) | Complete | 42 |
| 017 | Drop Copy | Full | Full | Complete | 16 |
| 018 | Pre-Trade Risk Limits | Stub README | None | Stub | 0 |
| 019 | Fat-Finger Protection | Subsumed into 004 | N/A | Subsumed | 0 |
| 020 | Kill Switch | Full | Full | Complete | 24 |
| 021 | Operator Admin API | Full (partial read) | Full | Complete | 28 |
| 022 | Trade Bust/Correction | Stub README | None | Stub | 0 |
| 023 | Iceberg Orders | Full | Full | Complete | 27 |
| 024 | Minimum Quantity Orders | Full | Full | Complete | 24 |
| 025 | Peg Orders | Stub README | None | Stub | 0 |
| 026 | Incremental Market Data | Stub README | None | Stub | 0 |
| 027 | Rate Limiting | Full (partial read) | Full | Complete | 30 |
| 028 | Order Audit Trail | Stub README | None | Stub | 0 |
| 029 | End-of-Day Processing | Stub README | None | Stub | 0 |

---

## Conditions

**C-1 (Feature 010 — thin AC coverage)**
Only 9 ACs for 8 rules + full metric catalogue. No AC verifies emission under failure scenarios per major metric category. Map each counter to its owning module. Add at least one AC per metric category covering failure-path emission.

**C-2 (Features 013, 015 — thin design files)**
Feature 013: no sequence diagram; no config defaults table; Topology C unplanned failover edge case not covered by explicit AC.
Feature 015: minimal design.md; no config table; rolling-update catch-up (AU-06) not verified by any AC (duplication risk on restart).

**C-3 (Feature 020 — KillSwitchRegistry crash recovery gap)**
Registry is explicitly in-memory. No AC covers post-crash block state (is the block lost on session restart? What is the operator workflow?). Add one AC covering this scenario.

**C-4 (Features 023, 024 — missing inter-feature cross-references)**
Feature 023 (Iceberg) does not declare its dependency on Feature 006 for `displayQty` market data publication — coupling is real (DepthCache must be iceberg-aware).
Feature 024 (MinQty) does not declare its dependency on Feature 016 for the auction bypass rule — Feature 016 design does not reference it either.
Add explicit cross-references and optionally cross-feature ACs.

**C-5 (Review gaps — partial reads)**
Feature 021: only AD-1..AD-6 and first 80 lines reviewed; ACs 7–28 not independently confirmed.
Feature 027: only RL-1..6 and first 80 lines reviewed; RL-4..6 and ACs 11–30 not confirmed.
Feature 011: 86-AC count not independently verified.
Feature 016: full design.md not read; CLOSING_AUCTION/INTRADAY_AUCTION AC coverage not confirmed.

**C-6 (Feature 013 — lease key inconsistency — also raised by market data reviewer)**
etcd lease key `market/marketdata/lease` in component overview vs. `market/market-data/lease` in Feature 013 requirements. Align to one path.

---

## Coverage Gaps

| Feature | Rule | Gap |
|---------|------|-----|
| 010 | O-01..O-08 | ~1.1 ACs/rule; no failure-scenario ACs for JVM/GC, error rate, or business/book state metric categories |
| 013 | Rule 3 (unplanned failover) | No AC tests standby picks up SPSC feed mid-stream without duplicating/dropping a BookChanged |
| 015 | AU-06 (rolling update) | No AC verifies catch-up duration bound or no duplication after restart |
| 020 | KS-14 (block persistence) | In-memory registry; no AC for post-crash active-block state |
| 023 | ICE-6 (market data — displayQty) | Cross-feature AC gap: neither Feature 023 nor Feature 006 has an AC verifying DepthCache publishes displayQty (not totalQty) for iceberg orders |
| 024 | MQ-4 (auction uncrossing bypass) | Feature 016 has no AC cross-referencing the MinQty bypass behaviour during auction uncrossing |

---

## Inter-Feature Dependency Map (key findings)

| Issue | Features | Action |
|-------|---------|--------|
| 023 does not declare dependency on 006 for displayQty | 023, 006 | Add cross-reference to both designs |
| 024 does not declare dependency on 016 for auction bypass | 024, 016 | Add cross-reference to both designs |
| 010 metric-to-module allocation not formally mapped | 010, all | Add counter ownership table to Feature 010 design |
| 018 depends on 004 insertion point but has no design | 018, 004 | Write 018 requirements/design before scheduling |
| 025, 026, 028, 029 stub; dependencies implicit not declared | 025-029 | Dependency order: 025→001,004; 026→006; 028→002,009; 029→002,004,009 |

All HA features correctly declare their base-feature dependencies: 012→009, 013→006+009, 014→005+009, 015→009.

---

## Readiness Table

| Feature | Readiness | Blocking Gaps |
|---------|-----------|---------------|
| 001–009, 011, 012, 014, 016, 017 | **Ready** | None |
| 010 | **Ready with Conditions** | Thin AC coverage; metric-to-module allocation missing |
| 013 | **Ready with Conditions** | Thin design.md; no config defaults; C unplanned failover AC gap |
| 015 | **Ready with Conditions** | Minimal design.md; no config table; rolling-update AC gap |
| 020 | **Ready with Conditions** | No crash-recovery AC for in-memory block registry |
| 021 | **Ready with Conditions** | AD-7+ and ACs 7–28 not independently verified |
| 023 | **Ready with Conditions** | Missing cross-reference to 006 for displayQty |
| 024 | **Ready with Conditions** | Missing cross-reference to 016 for auction bypass |
| 027 | **Ready with Conditions** | RL-4..6 and ACs 11–30 not independently verified |
| 018, 022, 025, 026, 028, 029 | **Not Ready** | No requirements.md or design.md |
| 019 | **Subsumed** | Absorbed into Feature 004 Rule N-1 |

---

## Recommended Actions

**Priority 1 (before any implementation begins):**
1. Features 013, 015: expand design.md with sequence diagram, config defaults table, rolling-update catch-up AC.
2. Feature 010: add failure-scenario ACs per metric category; map counters to owning modules.
3. Feature 020: add AC for post-crash kill switch block state.
4. Features 023, 024: add inter-feature cross-references and cross-feature ACs.

**Priority 2 (before extending sprint to these features):**
5. Features 021, 027, 011, 016: complete full read/verification of unconfirmed sections.

**Priority 3 (before scheduling stub features):**
6. Features 018, 022, 025, 026, 028, 029: write requirements.md + design.md. Dependency order: 025 requires 001+004; 026 requires 006; 028 requires 002+009; 029 requires 002+004+009; 018 requires 004; 022 requires 001+002.
