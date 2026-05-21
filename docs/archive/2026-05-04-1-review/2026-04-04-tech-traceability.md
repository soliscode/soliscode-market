# Tech Review: System-to-Tech Traceability — 2026-04-04

> Reviewer: .ai/agents/tech-review/traceability-reviewer.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. [Domain Enums, `TimeInForce`] — The `TimeInForce` Java enum is confirmed present in `market-api.md` source listing (`TimeInForce.java`) and referenced in `market-session.md`, but it is **not listed in `java-conventions.md` §2 class table** for `market-api`. Recommended action: add `TimeInForce` to the `market-api` row in `java-conventions.md` §2.

2. [Domain Enums, `TradingMode` and `ParticipantRole`] — `TradingMode` is confirmed present in `market-api.md` source listing (`TradingMode.java`) and the type consumption table, and `RfqSide.java` / `RfqStage.java` / `RfqSessionState.java` are present, but `ParticipantRole` does not appear anywhere in the tech design. Recommended action: add `ParticipantRole` enum to `market-api` (it controls RFQ dealer routing via `DealerRouter`). `TradingMode` can be closed from T-4 as resolved.

3. [Serialization, `MatchingCommand` size] — `api-contracts.md` designates **144 bytes** as the canonical `MatchingCommand` size (72 bytes matching-critical + 72 bytes audit enrichment: `receiptTimestampNs`, `clOrdId`). `serialization.md` still describes `MatchingCommand` at **72 bytes** and references "72 bytes" in its codec narrative, data-flow table, and design rationale section. Recommended action: update `serialization.md` §1.2, §4.1 data-flow table, and §8 design rationale to reflect 144 bytes; update the SBE schema block to add `receiptTimestampNs` (8 bytes) and `clOrdId` (64 bytes) fields.

4. [Serialization, `MatchingEvent` size] — Similarly, `api-contracts.md` defines `MatchingEvent` at **136 bytes** (adding `receiptTimestampNs`, `executionTimestampNs`, `clOrdId` from Feature 028). `serialization.md` shows `MatchingEvent` at **52 bytes**. Same root cause as condition 3. Recommended action: update `serialization.md` §1.2 `MatchingEvent` schema to 136 bytes with the three new fields.

5. [Domain Entities, `BustCorrectionEvent`] — `api-contracts.md` defines `BustCorrectionEvent` as a first-class outbound message type (168 bytes, event type 4, distinct from `MatchingEvent`). Covered by Feature 022 tech design but `traceability.md` §3.2 Outbound Messages table does not list it. Recommended action: add `BustCorrectionEvent` as a row to `traceability.md` §3.2.

6. [Tech Feature Designs — Features 018, 022, 025, 026, 028, 029] — Internal `synthesis.md` and `traceability.md` both flag these as having no tech design. **However, all six feature tech designs do exist.** The synthesis and traceability documents are stale. Recommended action: update `traceability.md` §4 and `synthesis.md` to mark all six as "Complete."

7. [Tech Module — `market-eod`] — Feature 029 defines a new `market-eod` Maven module with classes `EodController`, `EodProcessor`, `ContinuousSettlementJob`, `SettlementPositionAccumulator`, etc. This module does **not appear** in `build-and-test.md` module graph, and `java-conventions.md` §2 has no `market-eod` section. Recommended action: add `market-eod` to the module dependency graph and class reference table.

8. [API Contracts, `MatchingCommand.commandType=9`] — Feature 029 adds `commandType=9 (EodCut)`. The authoritative `api-contracts.md` command type table only lists values 1-8. Recommended action: add `commandType=9 = EodCut` to `api-contracts.md`.

9. [Domain Entities in `java-conventions.md`] — Features 022, 025, 028, 029 add classes to `market-api`, `market-matching`, etc. that are absent from `java-conventions.md` §2 (`FillRecordStore`, `BustCorrectionEvent`, `PegType`, `DormantPegList`, `NanosecondClock`, etc.). Recommended action: propagate new class definitions from all six feature designs into `java-conventions.md` §2.

10. [NFR N-11, Sequencer Failover] — N-11 does not appear in `traceability.md` Quality Requirements table (covers only N-01 through N-10). Recommended action: add N-11 row referencing `SequencerProcessor`, `SequenceNumberStore`, `EtcdLeaseManager`, Feature 012.

---

## Coverage Matrix

| Category | Total Items | Covered | Partial | Missing |
|----------|------------|---------|---------|---------|
| Domain entities | 21 | 20 | 1 | 0 |
| Domain enums | 11 | 8 | 2 | 1 |
| State machines | 3 | 3 | 0 | 0 |
| Inbound messages | 13 | 13 | 0 | 0 |
| Outbound messages | 11 | 10 | 1 | 0 |
| Features | 29 | 23 | 6 | 0 |
| Building blocks | 6 | 6 | 0 | 0 |
| NFRs | 11 | 10 | 0 | 1 |
| Success criteria | 17 | 17 | 0 | 0 |

---

## Gap Inventory

| # | System Source | Expected Tech Location | Status | Recommended Action |
|---|--------------|----------------------|--------|--------------------|
| G-01 | `domain-model.md` §5 — `TimeInForce` enum | `market-api`, `java-conventions.md` §2 | Partial — enum class exists but absent from class table | Add to `java-conventions.md` §2 market-api table |
| G-02 | `domain-model.md` §5 — `ParticipantRole` enum (REQUESTER, DEALER, BOTH) | `market-rfq`, `java-conventions.md` §2 | Missing — no `ParticipantRole` Java type in any tech design | Define in `market-api`; document in `java-conventions.md` §2 |
| G-03 | `domain-model.md` §5 — `TradingMode` enum | `market-api`, `java-conventions.md` §2 | Partial — confirmed in `market-api.md` source listing; absent from class table | Add to `java-conventions.md` §2 market-api table |
| G-04 | `api-contracts.md` §MatchingCommand — 144-byte layout | `serialization.md` §1.2 | Partial — `serialization.md` still shows 72-byte schema | Update SBE schema, data-flow table, and narrative to 144 bytes |
| G-05 | `api-contracts.md` §MatchingEvent — 136-byte layout | `serialization.md` §1.2 | Partial — `serialization.md` shows 52-byte schema | Update `MatchingEvent` schema to 136 bytes; add audit fields |
| G-06 | `api-contracts.md` §BustCorrectionEvent — 168-byte message | `traceability.md` §3.2 | Partial — Feature 022 tech design covers it; traceability table omits it | Add row to `traceability.md` §3.2 |
| G-07 | `api-contracts.md` §MatchingCommand `commandType=9 (EodCut)` | `api-contracts.md` command type table | Missing from command type enumeration | Add `commandType=9 = EodCut` |
| G-08 | `constitution.md` §3 NFR N-11 | `traceability.md` §1 | Missing from quality requirements table | Add N-11 row |
| G-09 | Features 018, 022, 025, 026, 028, 029 — tech designs exist | `traceability.md` §4, `synthesis.md` | Stale — shown as incomplete but all six are design-complete | Mark as "Complete" |
| G-10 | Feature 029 — `market-eod` module | `build-and-test.md` §2, `java-conventions.md` §2 | Missing — module defined in Feature 029 but absent from graphs | Add `market-eod` to both |
| G-11 | Features 018, 022, 025, 026, 028, 029 new classes | `java-conventions.md` §2 | Partial — numerous classes absent from reference table | Propagate new class definitions |

---

## Phantom Elements

| Tech Element | Assessment |
|-------------|-----------|
| `market-sink-questdb`, `market-sink-timescaledb`, `market-sink-influxdb` | Internal detail — optional persistence sinks. Grounded in N-09, Feature 010, Feature 006. |
| `market-metrics-prometheus`, `market-metrics-statsd` | Internal detail — optional metrics backends. Grounded in N-09 and Feature 010. |
| `market-test-support`, `market-system-tests` | Test-scope only. Grounded in N-06 (testability NFR). |
| `SequencerAdminCommandHandler` | Grounded in Feature 021 admin command routing through sequencer. |
| `StandbyLagMonitor`, `MatchingHaMetrics` | Grounded in Feature 012 and N-11. |
| `AdminFIXHandler`, `AdminFIXAcceptor` | Grounded in Feature 021 FIX admin interface. |
| `SelectionTimeoutMonitor`, `NegotiationTimeoutMonitor` | Grounded in Feature 011 timer management. |
| `PasswordAuthenticator`, `CertificateCompIdValidator`, `AuthFailureThrottler` | Grounded in Feature 005 Rules S-07/S-08/S-09. |
| `BookDelta`, `BookDeltaBufferPool`, `DeltaEncoder` | Grounded in Feature 026. |
| `DormantPegList`, `DormantEntry`, `DormantEntryPool` | Grounded in Feature 025. |

No phantom elements are scope additions or require system-level justification.

---

## Design-Level Recommendations

1. **Update `serialization.md` for Feature 028 schema changes** (G-04, G-05): Highest-impact gap. An engineer reading `serialization.md` will allocate 72-byte buffers for `MatchingCommand` and 52-byte buffers for `MatchingEvent`, both of which are now wrong.

2. **Refresh `traceability.md` and `synthesis.md`** (G-06, G-08, G-09): Single editorial pass to add `BustCorrectionEvent`, N-11, and mark six features as "Complete."

3. **Propagate Feature 029 `market-eod` module** (G-07, G-10): Update `api-contracts.md` (commandType=9), `build-and-test.md` (module graph), and `java-conventions.md` (class table).

4. **Propagate new classes from Features 018, 022, 025, 026, 028 into `java-conventions.md` §2** (G-11): Close the lookup gap across `market-api`, `market-session`, `market-matching`, `market-transport`, and `market-audit`.

5. **Resolve `ParticipantRole` enum definition** (G-02): Only domain enum with no Java type at all. Define in `market-api`.
