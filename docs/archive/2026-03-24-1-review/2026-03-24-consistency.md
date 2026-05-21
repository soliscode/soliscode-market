# Design Review: Cross-Document Consistency — 2026-03-24

> Reviewer: agents/system-review/consistency-checker.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **MatchingCommand size "~72 bytes" is stale in 6 documents.** `constitution.md` (line 41), ADR 001, ADR 003, ADR 004, `glossary.md`, and `interface-catalog.md` all say "~72 bytes SBE" for `MatchingCommand`. `api-contracts.md` defines the actual layout as **144 bytes** (expanded by Feature 028 audit fields: +8 bytes receiptTimestampNs, +7 bytes padding, +64 bytes clOrdId). `CLAUDE.md` also says "~72 bytes". **Authoritative source:** `api-contracts.md` (144 bytes). Update all references to say "~144 bytes SBE" or "~72 bytes matching-critical fields + ~72 bytes audit enrichment".

2. **Feature 002 `_index.md` AC count says 19; actual is 21.** Two ACs were added (AC-OL-20 and AC-OL-21, covering cancel/replace validation edge cases). The `features/_index.md` also says "19 ACs". **Fix:** Update both index files to 21.

3. **Feature 004 `_index.md` AC count says 139; actual is 153.** The `features/_index.md` correctly says 153. **Fix:** Update `004-pre-trade-checks/_index.md` from 139 to 153.

4. **Feature 007 AC count: `features/_index.md` says 23; actual is 25.** The `007/_index.md` does not state an AC count. ACs AC-ST-24 and AC-ST-25 were added. **Fix:** Update `features/_index.md` from 23 to 25.

5. **Feature 011 `_index.md` AC count says "89 (AC-RFQ-01..88 plus AC-RFQ-54a)"; actual is 102.** The `features/_index.md` correctly says 102. **Fix:** Update `011-rfq-engine/_index.md` to match the features-level index (102 ACs with the full suffix list).

6. **Feature 012 `_index.md` and `features/_index.md` say 15 ACs; actual is 16.** **Fix:** Update both to 16.

7. **Feature 013 `_index.md` says 16, `features/_index.md` says 17; actual is 19.** **Fix:** Update both to 19.

8. **Feature 014 `_index.md` says 16, `features/_index.md` says 17; actual is 19.** **Fix:** Update both to 19.

9. **Feature 015 `_index.md` says 8 ACs; `features/_index.md` says 10; actual is 10.** **Fix:** Update `015-audit-ha/_index.md` from 8 to 10.

10. **`system/_index.md` says "NFRs (N-01..N-10)"; constitution.md defines N-01 through N-11.** N-11 (Sequencer failover) was added. **Fix:** Update to "N-01..N-11".

11. **`system/_index.md` says "ADRs 001-012"; `decisions/_index.md` lists 001-013.** ADR 013 (event-log-relay) exists. **Fix:** Update `system/_index.md` to "ADRs 001-013".

12. **`framework-patterns.md` line 3 links to `../../design/system/` which does not exist.** The correct path is `../../system-design/system/`. **Fix:** Update the broken link.

13. **Architecture.md `§3.17` RFQ data flow uses `RfqCommand(OPEN)` and `RfqCommand(QUOTE_RECEIVED)`.** The canonical command type names in `domain-model.md` §4 are `NEW_RFQ` and `SUBMIT_QUOTE` respectively. `OPEN` is an RfqSession state, not a command type. **Authoritative source:** `domain-model.md`. **Fix:** Update the architecture.md diagram labels to use `NEW_RFQ` and `SUBMIT_QUOTE`.

---

## Counts Verified

| Feature | `_index.md` count | `features/_index.md` count | Actual count | Match? |
|---------|-------------------|---------------------------|--------------|--------|
| 001-clob-matching-engine | 30 | 30 | 30 | Yes |
| 002-order-lifecycle | 19 | 19 | 21 | No |
| 003-ioc-fok-orders | 25 | 25 | 25 | Yes |
| 004-pre-trade-checks | 139 | 153 | 153 | Partial (feature _index stale) |
| 005-fix-session | 20 | 20 | 20 | Yes |
| 006-market-data | 57 | 57 | 57 | Yes |
| 007-stop-order-trigger | (not stated) | 23 | 25 | No |
| 008-cancel-on-disconnect | (not stated) | 11 | 11 | Yes |
| 009-persistence | 44 | 44 | 44 | Yes |
| 010-observability | (not stated) | 9 | 9 | Yes |
| 011-rfq-engine | 89 | 102 | 102 | Partial (feature _index stale) |
| 012-matching-ha | 15 | 15 | 16 | No |
| 013-marketdata-ha | 16 | 17 | 19 | No |
| 014-session-ha | 16 | 17 | 19 | No |
| 015-audit-ha | 8 | 10 | 10 | Partial (feature _index stale) |
| 016-market-phases-auctions | 42 | 42 | 42 | Yes |

---

## Inconsistencies Found

### MatchingCommand Size

- **File A** (`constitution.md`, ADR 001, ADR 003, ADR 004, `glossary.md`, `interface-catalog.md`, `CLAUDE.md`): "~72 bytes SBE"
- **File B** (`api-contracts.md`): 144 bytes total (detailed field layout)
- **Resolution:** `api-contracts.md` is authoritative. The ~72 bytes figure predates Feature 028 audit enrichment fields. Update all other references.

### RfqCommand Type Names in Architecture Diagrams

- **File A** (`architecture.md` `§3.17`): Uses `RfqCommand(OPEN)`, `RfqCommand(QUOTE_RECEIVED)`, `RfqCommand(HIT_LIFT)`
- **File B** (`domain-model.md` `§4`): Canonical names are `NEW_RFQ`, `SUBMIT_QUOTE`, `ACCEPT_QUOTE`
- **Resolution:** `domain-model.md` is authoritative. The architecture diagrams should use the canonical command type names. Note: `HIT_LIFT` also appears in `api-contracts.md` TextCodec section and config descriptions — these are operational/display names but should be reconciled with the canonical domain names or noted as aliases.

---

## Broken References

1. **`framework-patterns.md` line 3** links to `../../design/system/` — directory does not exist. Should be `../../system-design/system/`.

---

## Stale Index Files

1. **`docs/system-design/system/_index.md`**: Says "NFRs (N-01..N-10)" — should be N-01..N-11. Says "ADRs 001-012" — should be 001-013.

2. **`docs/system-design/features/002-order-lifecycle/_index.md`**: Says "19 acceptance criteria" — should be 21.

3. **`docs/system-design/features/004-pre-trade-checks/_index.md`**: Says "139 acceptance criteria" — should be 153.

4. **`docs/system-design/features/011-rfq-engine/_index.md`**: Says "89 acceptance criteria (AC-RFQ-01..88 plus AC-RFQ-54a)" — should be "102 acceptance criteria (AC-RFQ-01..88 plus AC-RFQ-13a, 13b, 29a, 29b, 54a, 55a, 55b, 89..95)".

5. **`docs/system-design/features/012-matching-ha/_index.md`**: Says "15 acceptance criteria" — should be 16.

6. **`docs/system-design/features/013-marketdata-ha/_index.md`**: Says "16 acceptance criteria" — should be 19.

7. **`docs/system-design/features/014-session-ha/_index.md`**: Says "16 acceptance criteria" — should be 19.

8. **`docs/system-design/features/015-audit-ha/_index.md`**: Says "8 acceptance criteria" — should be 10.

9. **`docs/system-design/features/_index.md`**: Feature 002 says "19 ACs" (should be 21); Feature 007 says "23 ACs" (should be 25); Feature 012 says "15 ACs" (should be 16); Feature 013 says "17 ACs" (should be 19); Feature 014 says "17 ACs" (should be 19).

---

## Items Verified as Consistent

- **Module names**: `market-api`, `market-session`, `market-matching`, `market-rfq`, `market-sequencer`, `market-transport`, `market-marketdata`, `market-audit`, `market-app` are consistent across `CLAUDE.md`, `build-and-test.md`, ADRs, and component overviews. No obsolete names (`market-engine`) found in active documents.

- **FIX version**: All active documents consistently specify FIX 4.4. FIX 4.2 is mentioned only for historical contrast in ExecType mapping explanations. No document incorrectly assigns FIX 4.2 to any active message.

- **Order states**: The domain model state machine (New, PartiallyFilled, Filled, Cancelled, Rejected) is consistent with Feature 002 requirements and the ExecType values in api-contracts.md. The matching-layer internal status (working/filled/cancelled) is correctly documented as a separate concept.

- **RFQ session states**: OPEN, QUOTES_PRESENTED, NEGOTIATING, EXECUTED, EXPIRED, CANCELLED are consistent across `domain-model.md`, `011-rfq-engine/requirements.md`, and `components/rfq/overview.md`.

- **Per-dealer quote states**: ACTIVE_INDICATIVE, ACTIVE_TRADEABLE, COUNTERED, PASSED, WITHDRAWN, QUOTE_EXPIRED are consistent across domain model and RFQ requirements.

- **`tradingMode` values**: ORDER, RFQ, BOTH with default ORDER are consistent across `domain-model.md`, architecture config `§5.5`, `011-rfq-engine/requirements.md`, and `components/rfq/overview.md`.

- **Layer isolation**: `market-session`, `market-matching`, and `market-rfq` depend only on `market-api` consistently across `CLAUDE.md`, `build-and-test.md`, and ADR 001. `market-sequencer`'s exception (depends on `market-api` + `market-transport`) is consistently documented.

- **ADR files vs `decisions/_index.md`**: All 13 ADR files (001-013) present on disk match the entries in `decisions/_index.md`. No missing or extra files.

- **Component names**: All components listed in component overview files appear in `components/_index.md`. Java class names in component overviews match those in `java-conventions.md`. No component is listed in two different component folders.

- **Config key consistency**: `market.rfq.fix-port`, `market.rfq.quote-type.require-dealer-specification`, `market.matching.cancel-replace-priority`, and `market.market-data.depth` are spelled consistently across their defining feature design files and the architecture config schema.

- **`OrderCancelReject` (35=9) vs `ExecutionReport` (35=8)**: Correctly distinguished in all documents; no confusion found.
