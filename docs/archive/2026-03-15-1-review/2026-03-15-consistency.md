# Consistency Checker Review — 2026-03-15

## Overall Verdict: APPROVED WITH CONDITIONS

**Summary:** The documentation corpus is architecturally coherent. No finding invalidates the fundamental design. However, **five BLOCKING findings** must be resolved before implementation begins: two introduce technical correctness risks (wrong module for command-log ownership, wrong state count for pre-trade validation), two create wire-format mismatches (SBE schema missing `displayQty`, conflicting MatchingCommand size claim), and one produces two different config keys with two different defaults for the same RFQ pool parameter. Eleven HIGH-severity findings and numerous MEDIUM/LOW items should also be addressed to keep the documentation trustworthy as a single source of truth for implementors.

---

## Findings

### CC-01
**Severity:** BLOCKING
**Source 1:** `docs/system-design/components/matching-layer/domain-model.md` line 107
**Source 2:** `docs/system-design/system/decisions/010-sequencer.md`
**Description:** `matching-layer/domain-model.md` states: *"Every `MatchingCommand` carries a monotonic sequence number assigned by the **session layer**."* ADR-010 is explicit that the sequencer — not the session layer — is the sole entity that assigns sequence numbers and writes to the command log. An implementor reading the component domain model would put sequence-assignment logic in `market-session` rather than `market-sequencer`, violating ADR-010 and the allocation-free hot-path constraint.
**Resolution:** Replace "assigned by the session layer" with "assigned by the sequencer" in `matching-layer/domain-model.md`. Add a cross-reference to ADR-010.

---

### CC-02
**Severity:** BLOCKING
**Source 1:** `docs/tech-design/reference/build-and-test.md` §2
**Source 2:** `docs/tech-design/reference/java-conventions.md`; `docs/system-design/system/decisions/010-sequencer.md`
**Description:** `build-and-test.md` §2 states that `CommandLogWriter` and `CommandLogReplayer` live in `market-matching`. The correct names per `java-conventions.md` are `SequencerLogWriter` (in `market-sequencer`) and `SequencerLogReplayer` (in `market-matching`). ADR-010 explicitly prohibits `market-matching` from writing to the command log. An implementor following `build-and-test.md` would (a) use the wrong class names, (b) place the log-writer in the wrong module, and (c) violate the sequencer-as-sole-writer invariant.
**Resolution:** Update `build-and-test.md` §2 to use `SequencerLogWriter` (in `market-sequencer`) and `SequencerLogReplayer` (in `market-matching`).

---

### CC-03
**Severity:** BLOCKING
**Source 1:** `docs/system-design/features/004-pre-trade-checks/design.md`
**Source 2:** `docs/system-design/system/domain-model.md`; `docs/system-design/features/016-market-phases-auctions/requirements.md`
**Description:** Feature 004's design derivation note lists only six `InstrumentStateStore` states: CONTINUOUS, PRE_OPEN, HALTED, SUSPENDED, CLOSING_AUCTION, CLOSED. The authoritative model (domain-model.md and Feature 016) defines ten states: the four additional states are OPENING_AUCTION, INTRADAY_AUCTION, PRE_CLOSE, and POST_CLOSE. A `PreTradeValidator` built to the six-state derivation note will produce undefined behaviour (likely accepting all order types) when the instrument is in any of the four missing states.
**Resolution:** Update Feature 004 design.md derivation note to reference the full 10-state model and specify which pre-trade rules apply to OPENING_AUCTION, INTRADAY_AUCTION, PRE_CLOSE, and POST_CLOSE.

---

### CC-04
**Severity:** BLOCKING
**Source 1:** `docs/tech-design/reference/framework-patterns.md` (SBE schema example)
**Source 2:** `docs/system-design/system/api-contracts.md` §2 (MatchingCommand table)
**Description:** The `MatchingCommand` SBE schema in `framework-patterns.md` defines fields id 1–12 with no `displayQuantity` field, producing a 64-byte layout. `api-contracts.md` §2 includes `displayQuantity` (8 bytes) and `minimumQuantity` (8 bytes), with 7 bytes padding, for a total of 72 bytes. Feature 023 Rule ICE-9 also requires the `displayQty` field. The schema example is the template from which the SBE codec is generated; if generated from the `framework-patterns.md` schema, iceberg orders cannot be encoded and the message size will be wrong.
**Resolution:** Add `displayQuantity` (id 13, int64) to the SBE schema example in `framework-patterns.md` and verify the total byte count matches the 72-byte canonical layout in `api-contracts.md`.

---

### CC-05
**Severity:** BLOCKING
**Source 1:** `docs/system-design/system/architecture.md`; `docs/system-design/components/rfq/overview.md`; `docs/tech-design/reference/java-conventions.md` (§ market-rfq table)
**Source 2:** `docs/tech-design/reference/java-conventions.md` (Allocation Appendix); `docs/system-design/features/011-rfq-engine/design.md`
**Description:** Two different config keys name the RFQ processor pool, with conflicting defaults:

| Document | Key | Default |
|----------|-----|---------|
| `architecture.md`, `rfq/overview.md`, `java-conventions.md` (§ table) | `market.rfq.max-concurrent-rfqs` | 1024 |
| `java-conventions.md` (Allocation Appendix), `feature 011 design.md` | `market.rfq.processor-pool-size` | 64 |

A 16× difference in default pool size and two different property names will cause either a startup failure (unknown key) or silent misconfiguration depending on which key the `@ConfigurationProperties` binding uses.
**Resolution:** Standardize on one key (recommend `market.rfq.max-concurrent-rfqs`) and one default value across all five locations. Update Feature 011 design.md JDBC seed data accordingly.

---

### CC-06
**Severity:** HIGH
**Source 1:** `docs/system-design/system/constitution.md` §4.5
**Source 2:** `docs/system-design/system/decisions/001-transport-codec.md`
**Description:** Constitution §4.5 says: *"A future risk layer would insert between session and **sequencer** as a Transport interceptor."* ADR-001 says: *"A future risk layer would insert between session and **matching** as a Transport interceptor."* The insertion point differs by one layer. The constitution is the governing document; ADR-001 appears to contain a stale description.
**Resolution:** Update ADR-001 to say "between session and sequencer" to match the constitution.

---

### CC-07
**Severity:** HIGH
**Source 1:** `docs/system-design/system/domain-model.md` (RfqEvent type list)
**Source 2:** `docs/system-design/system/api-contracts.md` §2 (RfqEvent wire codes)
**Description:** Domain-model.md lists seven RfqEvent types: DEALER_INVITED, QUOTE_STATUS_UPDATE, QUOTE_REJECTED, QUOTES_PRESENTED, TRADE_EXECUTED, RFQ_EXPIRED, RFQ_CANCELLED. `api-contracts.md` lists six wire codes with different names: 1=QuoteRequestBroadcast, 2=QuoteStatusUpdate, 3=QuotePresented, 4=TradeExecuted, 5=RfqCancelled, 6=QuoteExpired. Discrepancies: (a) domain-model has DEALER_INVITED; api-contracts has QuoteRequestBroadcast (different name, wire code 1); (b) domain-model has QUOTE_REJECTED (no wire code); (c) domain-model has QUOTES_PRESENTED; api-contracts has QuotePresented (abbreviated name); (d) domain-model has RFQ_EXPIRED; api-contracts has QuoteExpired (different name); (e) count mismatch (7 vs 6). The wire codes in api-contracts.md are authoritative for the SBE codec; the domain-model names drive code symbols.
**Resolution:** Reconcile both documents to agree on the set of event types and their canonical names. Decide whether QUOTE_REJECTED has a wire code; if so add it; if not, remove it from domain-model.md.

---

### CC-08
**Severity:** HIGH
**Source 1:** `docs/system-design/system/domain-model.md` (RfqSession state machine)
**Source 2:** `docs/system-design/features/011-rfq-engine/requirements.md` Rule RF-LC
**Description:** domain-model.md's RfqSession state machine does not include the `NEGOTIATING → QUOTES_PRESENTED` transition. Feature 011 Rule RF-LC explicitly shows this transition ("dealer updates quote") as the mechanism by which a dealer's counter-quote response during negotiation causes the RFQ to return to QUOTES_PRESENTED. Without this transition, the state machine in domain-model.md is incomplete.
**Resolution:** Add `NEGOTIATING → QUOTES_PRESENTED : dealer updates quote` to the RfqSession state diagram in domain-model.md.

---

### CC-09
**Severity:** HIGH
**Source 1:** `docs/system-design/system/api-contracts.md` §5 (OrdRejReason table, line 223)
**Source 2:** `docs/system-design/features/004-pre-trade-checks/requirements.md` Rule D-1
**Description:** Feature 004 Rule D-1 (Duplicate ClOrdID rejection) specifies `OrdRejReason=6, Text="Duplicate ClOrdID"`. The authoritative error-code table in `api-contracts.md` §5 lists OrdRejReason values 0, 1, 2, 3, 4, 5, 11, and 99. Value 6 is absent. The api-contracts.md table also has a comment stating that duplicate ClOrdID rejection uses `OrdRejReason=0 (BrokerExchangeOption)` as the catch-all. The discrepancy means the rejection code documented in Feature 004 contradicts the wire contract.
**Resolution:** Either (a) add OrdRejReason=6 to the api-contracts.md error code table with appropriate description, or (b) update Feature 004 Rule D-1 to use `OrdRejReason=0` consistent with api-contracts.md. Option (b) is simpler given that OrdRejReason=6 has no standard FIX 4.4 meaning for duplicate ClOrdID.

---

### CC-10
**Severity:** HIGH
**Source 1:** `docs/system-design/features/005-fix-session/requirements.md` (Configuration table)
**Source 2:** `docs/tech-design/reference/build-and-test.md` (Topology A YAML example); `docs/tech-design/reference/framework-patterns.md` (Flyway schema); `docs/system-design/system/architecture.md` (session config schema)
**Description:** Feature 005 Configuration table uses `market.sessions[].server-comp-id` and `market.sessions[].client-comp-id`. Feature 005 design.md also uses these keys. However: `build-and-test.md` Topology A YAML uses `sender-comp-id` and `target-comp-id`; `framework-patterns.md` Flyway schema uses `sender_comp_id`/`target_comp_id` (SQL column names, consistent with sender/target); `architecture.md` session config schema uses `sender-comp-id`/`target-comp-id`; Feature 027 YAML example uses `sender-comp-id`/`target-comp-id`. Feature 017 YAML example uses `server-comp-id`/`client-comp-id`. Two distinct naming conventions exist in parallel for the same fields.
**Resolution:** Standardize on one naming convention. Given that `sender-comp-id`/`target-comp-id` appears in architecture.md (authoritative config schema), build-and-test.md, and Feature 027, and maps cleanly to FIX `SenderCompID`/`TargetCompID`, adopt these names everywhere. Update Feature 005 requirements.md, design.md, Feature 017 YAML examples, and the `tech-design/modules/market-session.md` config table.

---

### CC-11
**Severity:** HIGH
**Source 1:** `docs/system-design/features/007-stop-order-trigger/requirements.md` (Configuration table)
**Source 2:** `docs/system-design/features/001-clob-matching-engine/requirements.md`; `docs/tech-design/reference/java-conventions.md`
**Description:** Feature 007 Configuration table uses `market.matching.order-pool-size`. Feature 001 and `java-conventions.md` consistently use `market.matching.order-state-pool-size` for the same pool. These cannot both be correct; they name the same pre-allocated `OrderState` object pool.
**Resolution:** Update Feature 007 to use `market.matching.order-state-pool-size`.

---

### CC-12
**Severity:** HIGH
**Source 1:** `docs/system-design/features/009-persistence/requirements.md` (Configuration table, `market.topology`)
**Source 2:** `docs/tech-design/reference/framework-patterns.md` §8
**Description:** Feature 009 Configuration table lists `market.topology` valid values as `single-process`, `multi-process-single-machine`, `multi-machine` (kebab-case strings). `framework-patterns.md` §8 shows the Spring Boot binding uses `SINGLE_PROCESS`, `MULTI_PROCESS_LOCAL`, `MULTI_MACHINE` (UPPER_SNAKE_CASE enum values). The actual `@ConfigurationProperties`-bound enum will not match a kebab-case string at runtime — Spring Boot will fail to bind or silently fall through to a default.
**Resolution:** Update Feature 009 (and any other feature using `market.topology` value literals) to use the UPPER_SNAKE_CASE enum values consistent with `framework-patterns.md` §8.

---

### CC-13
**Severity:** HIGH
**Source 1:** `docs/system-design/features/009-persistence/requirements.md` (Configuration table, `market.session.reference-price.store-type`)
**Source 2:** `docs/tech-design/reference/framework-patterns.md` §8
**Description:** Feature 009 lists valid values for `market.session.reference-price.store-type` as `FILE` and `JDBC`. `framework-patterns.md` §8 valid-values table shows `NONE`, `FILE`, `JDBC`. The `NONE` value (disables reference-price persistence) is documented in framework-patterns.md but absent from Feature 009. An operator reading Feature 009 has no way to discover how to disable this feature.
**Resolution:** Add `NONE` to the valid values for `market.session.reference-price.store-type` in Feature 009.

---

### CC-14
**Severity:** HIGH
**Source 1:** `docs/system-design/features/020-kill-switch/requirements.md` Rules KS-3, KS-4
**Source 2:** `docs/system-design/system/api-contracts.md` §2 (MatchingCommand command type table)
**Description:** Feature 020 introduces three new MatchingCommand types: `KILL_SWITCH_SESSION` (value unspecified), `KILL_SWITCH_FIRM`, and `KILL_SWITCH_ACCOUNT`. The canonical MatchingCommand type table in `api-contracts.md` §2 lists only four types: 1=NewOrder, 2=Cancel, 3=CancelReplace, 4=CancelAll. The three kill-switch types are not assigned wire values in api-contracts.md, making SBE codec generation for these command types impossible without implicit knowledge from Feature 020.
**Resolution:** Add KILL_SWITCH_SESSION (5), KILL_SWITCH_FIRM (6), and KILL_SWITCH_ACCOUNT (7) to the MatchingCommand type table in `api-contracts.md` §2.

---

### CC-15
**Severity:** HIGH
**Source 1:** `docs/system-design/features/023-iceberg-orders/requirements.md` Rule ICE-9
**Source 2:** `docs/system-design/system/api-contracts.md` §2 (MatchingCommand table, total size)
**Description:** Feature 023 Rule ICE-9 states: *"The `MatchingCommand` size increases from 48 bytes to 56 bytes to accommodate the `displayQty` field."* However, `api-contracts.md` §2 already shows the canonical MatchingCommand as 72 bytes (including both `displayQty` and `minQty` with 7-byte padding). The 48→56 byte progression in Feature 023 is inconsistent with the already-final 72-byte layout, suggesting the feature was written before the canonical size was established.
**Resolution:** Update Feature 023 Rule ICE-9 to reference the canonical 72-byte layout defined in `api-contracts.md` §2 rather than providing a standalone size calculation.

---

### CC-16
**Severity:** HIGH
**Source 1:** `docs/system-design/features/004-pre-trade-checks/requirements.md` Rule R-1F
**Source 2:** `docs/tech-design/reference/framework-patterns.md` (Flyway schema, `market_firm_config` table)
**Description:** Feature 004 Rule R-1F references `market.participants[<firmId>].max-orders-per-second` as a per-firm rate limit config path (a Spring property hierarchy). `framework-patterns.md` Flyway schema shows `market_firm_config` as a database table with `config_key='max-orders-per-second'` (a JDBC/database lookup). These are fundamentally different configuration mechanisms: one is a startup YAML property, the other is a live database row. Feature 027 (which supersedes Rule R-1) uses firm-level token buckets configured via `FirmRegistry`. The approach and key structure need unification.
**Resolution:** Since Feature 027 supersedes Feature 004 Rule R-1, update Feature 004's description of R-1F to note that it is superseded by Feature 027. The active design should reference the `FirmRegistry`/JDBC approach from `framework-patterns.md`.

---

### CC-17
**Severity:** MEDIUM
**Source 1:** `docs/system-design/system/domain-model.md` (MatchingCommand entity detail)
**Source 2:** `docs/system-design/system/api-contracts.md` §2 (MatchingCommand wire table)
**Description:** The `MatchingCommand` detail section in `domain-model.md` lists fields: commandType, sessionId, instrumentId, orderId, side, orderType, price, stopPrice, quantity, account. The canonical wire table in `api-contracts.md` §2 includes two additional fields: `displayQuantity` and `minimumQuantity` (plus `firmId`). The domain-model entity is incomplete and will mislead implementors studying domain model alone.
**Resolution:** Update the MatchingCommand entity in `domain-model.md` to include all fields present in the api-contracts.md wire table.

---

### CC-18
**Severity:** MEDIUM
**Source 1:** `docs/tech-design/reference/framework-patterns.md` (Micrometer setup, lines 407 and 425)
**Source 2:** Same file
**Description:** Within `framework-patterns.md` §7, the Prometheus and StatsD `@ConditionalOnProperty` annotations use `name = "market.metrics.export.type"` (singular), but line 425 refers to `market.metrics.export.types` (plural) with a list-membership condition. The Feature 010 Configuration table uses `market.metrics.prometheus.enabled` and `market.metrics.statsd.enabled` (separate boolean flags), which differs from both the singular and plural `export.type(s)` key names. Three incompatible config mechanisms appear for the same functionality in one document.
**Resolution:** Standardize on the boolean flags from Feature 010 (`market.metrics.prometheus.enabled`, `market.metrics.statsd.enabled`) throughout `framework-patterns.md` §7.

---

### CC-19
**Severity:** MEDIUM
**Source 1:** `docs/system-design/components/session-layer/overview.md`
**Source 2:** `docs/system-design/system/api-contracts.md`
**Description:** `session-layer/overview.md` references "api-contracts.md §7 for SBE-to-FIX translation tables." `api-contracts.md` has only five sections (§1 Wire Format Overview, §2 Message Definitions, §3 FIX Messages, §4 Field Definitions, §5 Error Codes). There is no §7. The referenced section does not exist.
**Resolution:** Update `session-layer/overview.md` to reference the correct section (likely §3 or §4) or remove the section number reference.

---

### CC-20
**Severity:** MEDIUM
**Source 1:** `docs/system-design/features/004-pre-trade-checks/requirements.md` (validation steps, post-Feature 020 and 027)
**Source 2:** `docs/system-design/features/020-kill-switch/requirements.md` Rule KS-8; `docs/system-design/features/027-rate-limiting/requirements.md` Rule RL-10
**Description:** Feature 020 adds a kill-switch check at "step 0" (before all other pre-trade checks). Feature 027 places rate limiting at "step 11" (superseding Feature 004 Rule R-1). The base Feature 004 validation order was written without these features and does not reflect the superseding steps. An implementor must mentally reconcile three documents to reconstruct the complete validation order.
**Resolution:** Add a "Validation Order (consolidated)" section to Feature 004 that incorporates step 0 (kill-switch, from Feature 020) and notes that step 11 is superseded by Feature 027's weight-based token bucket.

---

### CC-21
**Severity:** MEDIUM
**Source 1:** `docs/system-design/features/011-rfq-engine/requirements.md` Rule RF-FIX
**Source 2:** `docs/system-design/system/api-contracts.md` §2 (TextCodec note)
**Description:** Feature 011 Rule RF-FIX describes the RFQ port using FIX 4.4 messages (QuoteRequest, Quote, etc.). `api-contracts.md` §1 states explicitly: *"RfqCommand and RfqEvent are not supported by TextCodec — the RFQ engine uses SbeCodec in Topology B/C and direct object references in Topology A."* This is consistent. However, `api-contracts.md` §2 does not include wire table definitions for `RfqCommand` or `RfqEvent` message types (unlike `MatchingCommand` and `MatchingEvent` which have full field tables). This is a documentation gap rather than a contradiction, but leaves the internal RFQ wire format undocumented at the authoritative level.
**Resolution:** Add `RfqCommand` and `RfqEvent` wire tables to `api-contracts.md` §2, analogous to the MatchingCommand and MatchingEvent tables.

---

### CC-22
**Severity:** MEDIUM
**Source 1:** `docs/tech-design/reference/java-conventions.md`; `docs/tech-design/reference/build-and-test.md`; `docs/tech-design/reference/framework-patterns.md`
**Source 2:** `docs/system-design/system/domain-model.md`
**Description:** All three `docs/tech-design/reference/` files contain broken relative paths in their headers. `java-conventions.md` line 3: `../../design/system/domain-model.md`. `build-and-test.md` §2 footnote: `../../design/system/decisions/010-sequencer.md`. `framework-patterns.md` line 3: `../../design/system/`. The correct path from `docs/tech-design/reference/` is `../../system-design/system/`. The directory `docs/design/` does not exist; these are dead links.
**Resolution:** Replace `../../design/system/` with `../../system-design/system/` in all three files.

---

### CC-23
**Severity:** MEDIUM
**Source 1:** `docs/system-design/features/002-order-lifecycle/design.md` line 30
**Source 2:** `docs/system-design/system/constitution.md`; `docs/system-design/system/api-contracts.md`
**Description:** Feature 002 design.md states: *"This spec is derived directly from FIX Protocol 4.2 conventions."* The system is FIX 4.4 throughout — the constitution, all feature requirements, `api-contracts.md`, and Feature 011 all specify FIX 4.4. While `api-contracts.md` documents the ExecType numeric difference between FIX 4.2 and 4.4, the derivation note should not reference FIX 4.2 as the source protocol.
**Resolution:** Update the Feature 002 design.md derivation note to reference FIX 4.4.

---

### CC-24
**Severity:** MEDIUM
**Source 1:** `docs/system-design/features/023-iceberg-orders/requirements.md` Rule ICE-1
**Source 2:** `docs/system-design/system/api-contracts.md` §3 (FIX field definitions)
**Description:** Feature 023 Rule ICE-1 states: *"`displayQty` is specified via FIX tag 1138 (`DisplayQty`) or tag 210 (`MaxFloor`). If neither is present, the order is a regular order."* Rule ICE-8 adds: "If both are present, tag 1138 takes precedence." `api-contracts.md` §4 (Field Definitions) does not mention dual-tag support for iceberg display quantity. An implementor reading only `api-contracts.md` would implement only one of the two tags.
**Resolution:** Add a note to `api-contracts.md` §4 that `NewOrderSingle` accepts both tag 210 and tag 1138 for iceberg display quantity, with tag 1138 taking precedence when both are present.

---

### CC-25
**Severity:** LOW
**Source 1:** `CLAUDE.md` (planned module table)
**Source 2:** `docs/tech-design/reference/build-and-test.md`; `docs/system-design/features/021-operator-admin-api/requirements.md`
**Description:** `CLAUDE.md`'s planned module structure table omits `market-admin`. Feature 021 requirements.md and `build-and-test.md` both document `market-admin` as a first-class module (runs as separate process, depends on `market-api` and `market-transport`). The `CLAUDE.md` table is the primary quick-reference for developers onboarding to the project.
**Resolution:** Add `market-admin` to the module table in `CLAUDE.md`.

---

### CC-26
**Severity:** LOW
**Source 1:** `CLAUDE.md` (build/run commands)
**Source 2:** `docs/tech-design/reference/build-and-test.md`; `docs/tech-design/reference/java-conventions.md`
**Description:** `CLAUDE.md` run command specifies `com.soliscode.Main` as the main class. `build-and-test.md` and `java-conventions.md` both specify `com.soliscode.MarketApplication` (the `@SpringBootApplication`-annotated class). `com.soliscode.Main` does not appear in any tech-design document.
**Resolution:** Update `CLAUDE.md` run command to use `com.soliscode.MarketApplication`.

---

### CC-27
**Severity:** LOW
**Source 1:** `docs/system-design/features/009-persistence/requirements.md` Rules P-03 and P-06
**Source 2:** Same file
**Description:** Rule P-03 states: *"replay begins at max(snapshot position, watermark position) + 1"* — implying either the snapshot or the watermark could determine the replay start. Rule P-06 states: *"replays commands from the sequencer log starting at the snapshot's recorded sequencer position"* — referencing only the snapshot position. These rules are not clearly contradictory (P-03 may be describing a recovery edge case while P-06 describes the normal path), but the relationship is unstated and could confuse implementors.
**Resolution:** Add a clarifying note to P-03 or P-06 explaining when the watermark position supersedes the snapshot position (e.g., when the snapshot is stale and the watermark has advanced further).

---

### CC-28
**Severity:** LOW
**Source 1:** `docs/system-design/features/_index.md`
**Source 2:** All feature `requirements.md` files reviewed
**Description:** Multiple counts in `features/_index.md` are stale:
- Feature 001: listed as "21 ACs"; actual count is 27 (AC-CLOB-01..27)
- Feature 004: listed as "25-step pipeline; 100 ACs"; actual is 29 steps, 139 ACs
- Feature 006: rule range listed as "D-01..D-05"; actual is D-01..D-20
- Feature 007: rule range listed as "F-08..F-09"; actual is F-08..F-15
- Feature 009: rule range listed as "P-01..P-10"; actual is P-01..P-17
**Resolution:** Update `features/_index.md` with the correct AC counts and rule ranges for the affected features.

---

### CC-29
**Severity:** LOW
**Source 1:** `docs/system-design/system/_index.md`
**Source 2:** `docs/system-design/system/architecture.md`
**Description:** `system/_index.md` describes `architecture.md` as containing "T-01..T-13" requirements and "eight data-flow diagrams." `architecture.md` defines T-01 through T-15 (two additional: T-14 Sequencer sole writer, T-15 warm-standby HA) and contains 17 numbered sub-sections in §3 (3.1 through 3.17 including 3.3a).
**Resolution:** Update `system/_index.md` to reflect T-01..T-15 and 17 data-flow diagrams.

---

### CC-30
**Severity:** LOW
**Source 1:** Multiple `_index.md` files
**Source 2:** Their corresponding `requirements.md` files
**Description:** Additional stale counts in component/feature index files:
- `003-ioc-fok-orders/_index.md`: "FOK Rules 1–5; AC-FOK-01..14" — actual is FOK Rules 1–8, AC-FOK-01..15
- `005-fix-session/_index.md`: "S-01..S-04" — actual is S-01..S-05 (Rule S-05 Sequence Number Reset added)
- `004-pre-trade-checks/_index.md`: "derivation Q&A (18 rows)" — actual count is 17 rows
- `docs/tech-design/_index.md`: does not mention top-level files: `concurrency.md`, `serialization.md`, `interface-catalog.md`, `traceability.md`
**Resolution:** Update the affected `_index.md` files to match the current counts.

---

## Verified Consistent

The following cross-document pairs were checked and found to be consistent:

| Topic | Documents checked | Status |
|-------|------------------|--------|
| `MatchingCommand.orderType` SBE values (0=Limit..5=StopLimit) | `api-contracts.md`, `java-conventions.md` | Consistent |
| `MatchingEvent.execType` SBE values (0=New..6=Expired) | `api-contracts.md`, `java-conventions.md` | Consistent |
| TradingState enum (10 values: CLOSED..SUSPENDED) | `domain-model.md`, `feature 016`, `feature 021` | Consistent |
| FIX version for all ports (FIX 4.4) | constitution, `api-contracts.md`, `feature 005`, `feature 011` | Consistent |
| `tradingMode` values (ORDER, RFQ, BOTH) | constitution, `domain-model.md`, `feature 011` | Consistent |
| Layer isolation (session/matching/rfq depend only on market-api) | constitution §4, all feature layer assignments | Consistent |
| Sequencer Chronicle Queue as sole durable command source | ADR-010, `feature 009`, `feature 012`, `feature 014` | Consistent |
| Stop order states (RESTING, TRIGGERED_PENDING, REMOVED) | `matching-layer/domain-model.md`, `feature 007`, `feature 012` | Consistent |
| etcd lease management in Topology B/C, InMemoryLeaseManager in Topology A | ADR-011, `feature 012`, `feature 013` | Consistent |
| `cancel-on-disconnect` default = true | `feature 008`, `feature 005` config table | Consistent |
| Kill switch checked before all other pre-trade checks (step 0) | `feature 020` Rule KS-8, `feature 027` Rule RL-10 | Consistent |
| MinQty ignored during auction uncrossing | `feature 024` Rule MQ-12, `feature 016` | Consistent |
| RFQ and CLOB fills isolated (separate venue type in LastTradePriceCache) | `feature 011` Rule RF-TM, `feature 007` | Consistent |
| All 12 ADRs listed in `decisions/_index.md` exist as files | `decisions/_index.md`, filesystem | Consistent |
| `market.matching.min-fill-qty.enabled` config key | `feature 024` throughout | Internally consistent |
| AdminCommand type enum values 1–26 | `feature 021` Rule AD-9 | Internally consistent (no external conflict) |
| FIX tag 110 (MinQty) maps to `MatchingCommand.minQty` | `feature 024`, `api-contracts.md` | Consistent |

---

## Summary of Findings by Severity

| Severity | Count | Finding IDs |
|----------|-------|-------------|
| BLOCKING | 5 | CC-01, CC-02, CC-03, CC-04, CC-05 |
| HIGH | 11 | CC-06 through CC-16 |
| MEDIUM | 8 | CC-17 through CC-24 |
| LOW | 6 | CC-25 through CC-30 |
| **Total** | **30** | |
