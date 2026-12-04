# Feature 034 — Venue Feature Catalog: Requirements

> See [design.md](design.md) for design decisions and approach.
> See [ADR 017](../../system/decisions/017-feature-catalog.md) for the architectural decisions this feature realises.

---

## 1. Overview

The platform must be configurable to simulate any specific real-world venue (e.g. Nasdaq equities, CME futures, FX RFS-only, crypto spot). Real venues differ on every axis a FIX implementation can vary — supported `MsgType` values, supported `OrdType` values, `TimeInForce` values, `Side` values, peg types, `ExecInst` flags, mass-operation messages, quote-management messages, multi-leg/cross messages, post-trade workflow, market-data variants, pre-trade behaviours (SMP, short-sale, price band), session-layer features, and auxiliary channels (drop-copy, admin).

The **Venue Feature Catalog** is a single declarative configuration block (`market.features`) that enumerates *every* such axis. The platform's defaults express "no feature is on unless declared" — every venue config is a complete, honest description of what the simulator supports.

The catalog supersedes today's scattered `market.rfq.enabled` / `market.drop-copy.enabled` / `market.market-data.incremental.enabled` / `market.admin.enabled` toggles. Those keys remain accepted as deprecation aliases for one release cycle, then are removed.

---

## 2. Categories and Values

The catalog is partitioned into 13 categories. Each category is a `Set<EnumValue>` in config; absence ⇒ feature off.

### 2.1 `order-types`

Order-type values accepted on `NewOrderSingle` (tag 40 / `OrdType`).

| Value | FIX `OrdType` | Status | Notes |
|-------|---------------|--------|-------|
| `MARKET`        | 1 | Implemented | |
| `LIMIT`         | 2 | Implemented | |
| `STOP`          | 3 | Implemented | Stop-on-quote, market on trigger |
| `STOP_LIMIT`    | 4 | Implemented | Requires `STOP` |
| `ICEBERG`       | (limit + tag 110/210) | Implemented | Strictly a *flag on a limit order* — gating an iceberg order requires `LIMIT ∧ ICEBERG` |
| `PEGGED`        | P | Implemented | Pegging behaviour additionally requires one entry from `peg-types` |
| `MOO`           | 5  (Market On Open)  | T-0025 | Auction-related |
| `LOO`           | (limit + TIF=OPG) | T-0025 | Composite — gating requires `LIMIT ∧ TIF.OPG` |
| `MOC`           | (market + TIF=CLO)| T-0025 | Composite — gating requires `MARKET ∧ TIF.CLO` |
| `LOC`           | (limit + TIF=CLO) | T-0025 | Composite — gating requires `LIMIT ∧ TIF.CLO` |
| `TRAILING_STOP` | (StopPxType=trailing) | T-0030 | |
| `DISCRETIONARY` | (DiscretionInst tags) | T-0030 | |
| `OCO`           | (CrossType / linked orders) | T-0030 | Requires `CANCEL` (the resting leg is cancelled when the other fills) |
| `BRACKET`       | (linked orders) | T-0030 | OCO + parent — requires `OCO` |

> **Cancel/replace are not order types.** `OrderCancelRequest (35=F)` and `OrderCancelReplaceRequest (35=G)` are gated by the `mass-operations` and `cross-and-multileg` axes only when they are *batch* variants. Single-order cancel/replace is part of the FIX 4.4 baseline and not separately gated; a venue that enables `LIMIT` is assumed to accept its single-order cancel and cancel/replace.

### 2.2 `time-in-force`

`TimeInForce` (tag 59).

| Value | FIX `TimeInForce` | Status | Notes |
|-------|-------------------|--------|-------|
| `DAY` | 0 | Implemented | |
| `GTC` | 1 | Implemented | Requires `LIMIT` (carries through end-of-day; only meaningful on resting orders) |
| `IOC` | 3 | Implemented | |
| `FOK` | 4 | Implemented | |
| `GTD` | 6 | Implemented | Requires `LIMIT` |
| `OPG` | 2 (At The Opening) | T-0025 | Requires `LIMIT` |
| `CLO` | 7 (At The Close) | T-0025 | Requires `LIMIT ∨ MARKET` |
| `GTX` | 5 (Good Till Crossing) | unimplemented | Reserved for future use |

### 2.3 `sides`

`Side` (tag 54).

| Value | FIX `Side` | Status | Notes |
|-------|------------|--------|-------|
| `BUY`               | 1 | Implemented | |
| `SELL`              | 2 | Implemented | |
| `SELL_SHORT`        | 5 | T-0026 | Marks short sale; engages locate / SSR (Reg-SHO) |
| `SELL_SHORT_EXEMPT` | 6 | T-0026 | Requires `SELL_SHORT` |

### 2.4 `peg-types`

`PegPriceType` (tag 1094) for orders submitted with `OrdType=PEGGED`. Wire-value mapping aligns with FIX 4.4 and the long-standing `FIXTranslator.mapPegPriceType` implementation: only the values in this table are catalog-gated; FIX values that reach the translator outside this set (`1=LastPeg`, `3=OpeningPeg`, `6+`) fall through to the existing legacy mapping which yields `PegType.NONE`.

| Value | FIX `PegPriceType` | Status | Notes |
|-------|--------------------|--------|-------|
| `MIDPOINT` | 2 (Mid-Price Peg) | Implemented | Pegs to midpoint of bid/ask |
| `MARKET`   | 4 (Market Peg)    | Implemented | Pegs to opposite-side best (matches the legacy `MARKET_PEG`) |
| `PRIMARY`  | 5 (Primary Peg)   | Implemented | Pegs to same-side best (matches the legacy `BID_PEG` / `ASK_PEG`) |

**Reserved future values** (declared in the enum, gated by `Unimplemented(taskId)`; FIX wire mapping will be added when T-0030 lands):

| Value | Status | Notes |
|-------|--------|-------|
| `LAST`    | T-0030 | Last-trade peg (FIX `1=LastPeg`); the gate currently lets FIX `1` fall through to legacy `NONE` mapping until T-0030 wires the translation explicitly |
| `BID_ASK` | T-0030 | Reserved for venue-extension peg semantics; no FIX wire value mapped today |

### 2.5 `exec-inst`

Comma-separated flags inside `ExecInst` (tag 18) on `NewOrderSingle`.

| Value | FIX `ExecInst` flag | Status | Notes |
|-------|---------------------|--------|-------|
| `AON`     | G (All Or None)               | T-0028 | |
| `PDI`     | E (Do Not Increase)           | T-0028 | |
| `DNI`     | F (Do Not Reduce)             | T-0028 | |
| `DNR`     | F (Do Not Reduce)             | T-0028 | Synonymous with `DNI` in FIX 4.4 — both map to flag F |
| `SUSPEND` | S (Suspend)                   | T-0028 | |
| `CINB`    | b (CallableInBeg) — venue-specific | T-0028 | Treated as a generic "venue-extension" placeholder |

> Unknown `ExecInst` flags on a `NewOrderSingle` are rejected with `OrdRejReason=11` regardless of the catalog (a flag the codebase does not recognise is always rejected, never silently accepted).

### 2.6 `mass-operations`

Bulk operation messages.

| Value | FIX `MsgType` | Status | Notes |
|-------|----------------|--------|-------|
| `MASS_CANCEL` | q (`OrderMassCancelRequest`)                  | T-0029 | Requires implicit "single-order cancel" capability — i.e. the venue must already accept `OrderCancelRequest`. There is no enum for that since it is part of the FIX baseline; the validator instead checks that the venue is not in a "no-cancel" mode (reserved for future read-only venues). |
| `MASS_STATUS` | AF (`OrderMassStatusRequest`)                 | T-0029 | |
| `MASS_ACTION` | CA (`OrderMassActionRequest` 4.4 SP1+)        | T-0029 | Authorisation-gated — typically venue operator only |

### 2.7 `quote-management`

Quote-driven workflow messages.

| Value | FIX `MsgType` | Status | Notes |
|-------|----------------|--------|-------|
| `RFQ`                  | R (`QuoteRequest`) + S (`Quote`) + AJ (`QuoteResponse`)            | Implemented | Today's `market.rfq.enabled=true` |
| `RFS`                  | R (`QuoteRequest` SubscriptionRequestType=Snapshot+Updates)        | T-0018 | Streaming variant — requires `RFQ` |
| `MASS_QUOTE`           | i (`MassQuote`)                                                    | T-0032 | Requires `RFQ` |
| `QUOTE_STATUS_REQUEST` | a (`QuoteStatusRequest`)                                           | Implemented (T-0303) | Requires `RFQ` |

### 2.8 `cross-and-multileg`

Cross orders and multi-leg instruments.

| Value | FIX `MsgType` | Status | Notes |
|-------|----------------|--------|-------|
| `CROSS`                        | s (`NewOrderCross`)                                | T-0031 | |
| `MULTILEG`                     | AB (`NewOrderMultileg`) + AC (`MultilegOrderCancelReplace`) | T-0031 | Requires `SECURITY_DEFINITION_REQUEST` |
| `SECURITY_DEFINITION_REQUEST`  | c (`SecurityDefinitionRequest`) + d (`SecurityDefinition`) | Implemented for single instruments (T-0294, Feature 041); multileg definitions T-0031 | Multi-leg constructs depend on this |
| `SECURITY_LIST_REQUEST`        | x (`SecurityListRequest`) + y (`SecurityList`) | Implemented (T-0294, Feature 041) | Instrument discovery with MinPriceIncrement (969) |

### 2.9 `post-trade`

Post-execution workflow.

| Value | FIX `MsgType` | Status | Notes |
|-------|----------------|--------|-------|
| `ALLOCATION`               | J (`AllocationInstruction`) + P (`AllocationInstructionAck`) + AS (`AllocationReport`) + AT (`AllocationReportAck`) | Not now: T-0033 closed unbuilt (#576) | |
| `CONFIRMATION`             | AK (`Confirmation`) + AU (`ConfirmationAck`) + BH (`ConfirmationRequest`) | Not now: T-0033 closed unbuilt (#576) | |
| `MULTI_LEG_TRADE_CAPTURE`  | AE (`TradeCaptureReport`) with multi-leg leg group | Not now: T-0033 closed unbuilt (#576) | Requires `MULTILEG` |

### 2.10 `market-data`

Market data variants.

| Value | FIX `MsgType` / message | Status | Notes |
|-------|-------------------------|--------|-------|
| `SNAPSHOT`                | W (`MarketDataSnapshotFullRefresh`)                | Implemented | The `market-data.depth` snapshot path is gated here |
| `INCREMENTAL`             | X (`MarketDataIncrementalRefresh`)                 | Implemented (Feature 026) | Requires `SNAPSHOT`; today's `market.market-data.incremental.enabled=true` |
| `SECURITY_STATUS`         | f (`SecurityStatus`)                                | T-0035 | |
| `TRADING_SESSION_STATUS`  | h (`TradingSessionStatus`)                          | T-0035 | |
| `LULD_STATUS`             | f with limit-up/limit-down fields                   | T-0035 | Requires `SECURITY_STATUS` |

### 2.11 `pre-trade`

Pre-trade behaviours that influence whether/how an order is accepted. These are *behavioural* features — disabling them is not visible to the participant (the matching engine simply skips that step).

| Value | Status | Notes |
|-------|--------|-------|
| `SELF_MATCH_PREVENTION`   | T-0027     | Today's `market.matching.self-match-prevention` |
| `SHORT_SALE_PRICE_TEST`   | T-0026     | Reg-SHO uptick rule; requires `SELL_SHORT` |
| `PRICE_BAND`              | Implemented | Today's `market.pre-trade.price-band.enabled` |
| `POSITION_LIMITS`         | Implemented (Feature 018) | |
| `DAILY_VOLUME_LIMITS`     | Implemented (Feature 018) | |
| `OPEN_EXPOSURE_LIMITS`    | Implemented (Feature 018) | |
| `RATE_LIMITING`           | Implemented (Feature 027) | |
| `DUPLICATE_CLORDID_CHECK` | Implemented (Feature 005, Rule D-1) | Almost universally enabled in real venues |
| `WASH_TRADE_PREVENTION`   | T-0027     | Firm-level SMP variant |

### 2.12 `session-layer`

Session-layer features — affect FIX session lifecycle, not order flow.

| Value | Status | Notes |
|-------|--------|-------|
| `RESEND_REQUEST`          | Implemented | Disabling this implies "explicit gap-fill not supported"; absence is handled by the QFJ stack as a Reject-on-resend |
| `CANCEL_ON_DISCONNECT`    | Implemented | Today's per-session `cancel-on-disconnect` toggle. Catalog membership is the *venue capability*; per-session opt-in remains in `market.sessions[].cancel-on-disconnect` |
| `PASSWORD_EXPIRY`         | T-0034 | |
| `TLS`                     | T-0034 | Capability flag — actual cert config remains in `server.ssl.*` |
| `FIXT_1_1`                | T-0034 | Catalog flag enabling FIXT.1.1 logon negotiation |
| `MULTI_SESSION_PER_FIRM`  | Implemented | Whether more than one FIX session may share a `firm-id` |
| `OE_DIALECT_NEGOTIATION`  | Implemented | T-0181 (Feature 040 Rule NEG-5): each order-entry Logon is resolved to its dialect (`market.oe-fix.dialects`, else `default-dialect`). Read once, at start-up; a change at run time takes effect at the next start |

### 2.13 `auxiliary-channels`

Additional FIX/REST endpoints orthogonal to order entry.

| Value | Status | Notes |
|-------|--------|-------|
| `DROP_COPY`  | Implemented (Feature 017) | Today's `market.drop-copy.enabled` / `market.drop-copy.port` |
| `ADMIN_FIX`  | Implemented (Feature 021) | Today's `market.admin.fix.enabled` |
| `ADMIN_REST` | Implemented (Feature 021) | Today's `market.admin.rest.enabled` |

---

## 3. Reject-Response Semantics

When a participant message exercises a feature that the catalog disables, the platform replies with the **canonical FIX 4.4 reject** for that violation, with `Text (58)` naming the disabled feature in a uniform vocabulary.

| Cause | Response | Reason / Code | `Text (58)` template |
|-------|----------|---------------|----------------------|
| Unknown / disabled `MsgType` | `BusinessMessageReject (35=j)` | `BusinessRejectReason=3 (Unsupported Message Type)`, `RefMsgType (372)` set | `"Feature {CATEGORY}.{VALUE} is not enabled at this venue"` |
| Disabled `OrdType` on 35=D | `ExecutionReport (35=8)` `ExecType=8 (Rejected)` | `OrdRejReason=11 (Unsupported Order Characteristic)` | `"Feature ORDER_TYPES.{VALUE} is not enabled at this venue"` |
| Disabled `TimeInForce` on 35=D | `ExecutionReport (35=8)` `ExecType=8` | `OrdRejReason=8 (Unknown / Invalid TIF)` | `"Feature TIME_IN_FORCE.{VALUE} is not enabled at this venue"` |
| Disabled `Side` on 35=D | `ExecutionReport (35=8)` `ExecType=8` | `OrdRejReason=99 (Other)` | `"Feature SIDES.{VALUE} is not enabled at this venue"` |
| Disabled `ExecInst` flag | `ExecutionReport (35=8)` `ExecType=8` | `OrdRejReason=11` | `"Feature EXEC_INST.{VALUE} is not enabled at this venue"` |
| Disabled `PegPriceType` | `ExecutionReport (35=8)` `ExecType=8` | `OrdRejReason=11` | `"Feature PEG_TYPES.{VALUE} is not enabled at this venue"` |
| Authorisation failure (e.g. `MASS_ACTION` on non-admin session) | `BusinessMessageReject (35=j)` | `BusinessRejectReason=6 (Application Not Available)` | `"MASS_ACTION requires admin session"` |
| Outbound feature off (e.g. `SECURITY_STATUS` disabled) | *silently do not emit* | n/a | n/a |
| Pre-trade behaviour off (e.g. `SELF_MATCH_PREVENTION=false`) | matching engine skips that step | n/a | n/a — not member-visible |
| Inbound feature accepted in config but **unimplemented** by the codebase | same as "disabled" path above | same | `"Feature {CATEGORY}.{VALUE} is not yet implemented (T-NNNN); requests will be rejected"` (also logged as startup WARN) |

**Vocabulary anchor.** `{CATEGORY}` is the SCREAMING_SNAKE_CASE name of the catalog category (e.g. `ORDER_TYPES`, `TIME_IN_FORCE`); `{VALUE}` is the SCREAMING_SNAKE_CASE enum value. This vocabulary is the contract between platform and participant — operators reading rejects can grep their config for the catalog entry directly.

---

## 4. Dependency Rules

`MarketConfigValidator` runs these rules at startup against the resolved feature set; a violation is FATAL with a clear error message naming the violated rule.

| ID | Rule | Rationale |
|----|------|-----------|
| D-01 | `STOP_LIMIT ⇒ STOP` | Stop-limit is a strict superset of stop |
| D-02 | `GTD ⇒ LIMIT` | GTD is meaningful only for resting orders |
| D-03 | `GTC ⇒ LIMIT` | GTC is meaningful only for resting orders |
| D-04 | `OPG ⇒ LIMIT` | At-the-opening orders rest in the auction book until uncrossing |
| D-05 | `CLO ⇒ (LIMIT ∨ MARKET)` | At-the-close orders are either limit or market |
| D-06 | `MASS_CANCEL ⇒ LIMIT ∨ STOP ∨ STOP_LIMIT ∨ MARKET` | Cannot mass-cancel a venue that has nothing to cancel |
| D-07 | `OCO ⇒ MASS_CANCEL ∨ true` | OCO depends on the platform's "cancel on contingent fill" mechanism, which is part of the FIX baseline once any order type is enabled. Encoded as a no-op rule for completeness |
| D-08 | `BRACKET ⇒ OCO` | Bracket = OCO + parent |
| D-09 | `MASS_QUOTE ⇒ RFQ` | Mass-quote is a quote-driven message |
| D-10 | `QUOTE_STATUS_REQUEST ⇒ RFQ` | |
| D-11 | `RFS ⇒ RFQ` | RFS is the streaming variant of RFQ |
| D-12 | `MULTILEG ⇒ SECURITY_DEFINITION_REQUEST` | A multi-leg participant first defines the synthetic instrument |
| D-13 | `MULTI_LEG_TRADE_CAPTURE ⇒ MULTILEG` | Trade capture for a multi-leg is meaningful only when multi-leg orders exist |
| D-14 | `INCREMENTAL ⇒ SNAPSHOT` | Incremental updates are deltas on a snapshot baseline |
| D-15 | `LULD_STATUS ⇒ SECURITY_STATUS` | LULD signals are carried by `SecurityStatus (35=f)` |
| D-16 | `SHORT_SALE_PRICE_TEST ⇒ SELL_SHORT` | Reg-SHO uptick rule applies only to short sells |
| D-17 | `SELL_SHORT_EXEMPT ⇒ SELL_SHORT` | The exempt variant is meaningful only when the base is enabled |
| D-18 | `WASH_TRADE_PREVENTION ⇒ SELF_MATCH_PREVENTION` | Firm-level SMP layered on the per-account engine |
| D-19 | `MULTI_SESSION_PER_FIRM ∨ ¬MULTI_SESSION_PER_FIRM` | (Tautology — placeholder; informational rule that the absence forbids multiple sessions per firm) |
| D-20 | `LOO ⇒ LIMIT ∧ OPG` | Composite — limit-on-open is the conjunction |
| D-21 | `MOC ⇒ MARKET ∧ CLO` | Composite |
| D-22 | `LOC ⇒ LIMIT ∧ CLO` | Composite |
| D-23 | `MOO ⇒ MARKET ∧ OPG` | Composite |
| D-24 | `PRICE_BAND ⇒ true` | No prerequisite — but the validator emits a WARN if `PRICE_BAND` is on and `market.pre-trade.price-band.enabled` is also `false` (config contradiction) |

> **Closed dependency table.** The table is the complete set of inter-feature constraints the validator enforces. Adding a new dependency (e.g. when T-0030 lands `TRAILING_STOP`) means amending this table in the same change as the feature implementation. The mechanism is fixed; the table grows.

---

## 5. Rules

### R-01 — Default-disabled

If `market.features.<category>` is absent or the value is empty, every value in that category is disabled. There are no implicit defaults at the platform level. Production market configs enumerate explicitly; test configs include `application-features-full.yml` as a baseline (see Rule R-09).

### R-02 — Boot-time rejection on inconsistency

`MarketConfigValidator` runs every dependency rule (§4) on the resolved feature set during `ApplicationContext` refresh, before any FIX acceptor port is opened. On any rule violation the process exits with a non-zero status and a FATAL log line naming the violated rule — for example `"D-09: MASS_QUOTE is enabled but RFQ is disabled. Add RFQ to market.features.quote-management."`.

### R-03 — Unimplemented-feature WARN

For every catalog entry whose value is declared but not yet implemented in the codebase (i.e. the value's `FeatureStatus` is `UNIMPLEMENTED`), if the entry is enabled in config, a startup WARN is logged: `"Feature {CATEGORY}.{VALUE} is enabled in config but not yet implemented (T-NNNN); requests will be rejected with {RejectCode}."`. The process starts; inbound requests for the unimplemented feature are rejected at the gate identically to the disabled path.

### R-04 — Inbound gate enforcement points

The catalog is enforced at exactly three inbound enforcement points; matching/RFQ engines downstream do not re-check membership.

1. `SessionHandler.onMessage` — FIX MsgType gate (rejects messages whose MsgType is gated by an `auxiliary-channels`, `mass-operations`, `quote-management`, `cross-and-multileg`, `post-trade`, or `market-data` value that is disabled).
2. `FIXTranslator.translateNewOrderSingle` — `OrdType`, `TimeInForce`, `Side`, `PegPriceType`, and `ExecInst` flag gates.
3. `AdminFIXHandler` — admin-MsgType gate (`auxiliary-channels.ADMIN_FIX`).

The matching layer trusts that an inbound `MatchingCommand` represents an enabled feature; the translation layer does not produce commands for disabled features.

### R-05 — Outbound features are silent when disabled

When a `market-data`, `post-trade`, or session-layer outbound feature (e.g. `SECURITY_STATUS`, `CONFIRMATION`) is disabled, the platform simply does not emit the corresponding message. There is no participant-visible signal; absence is the signal. Subscribers to a disabled outbound feature do not receive a reject — the codebase paths that would have emitted the message are gated upstream.

### R-06 — Pre-trade behaviours are silent when disabled

When a `pre-trade` value (`SELF_MATCH_PREVENTION`, `WASH_TRADE_PREVENTION`, `SHORT_SALE_PRICE_TEST`, `PRICE_BAND`, etc.) is disabled, the corresponding matching/session step is skipped. The participant sees no rejection that would otherwise have been emitted. The behaviour is an internal engine concern, not a member-visible feature.

### R-07 — Per-feature legacy keys are deprecation aliases

The keys `market.rfq.enabled`, `market.drop-copy.enabled`, `market.market-data.incremental.enabled`, `market.admin.rest.enabled`, and `market.admin.fix.enabled` remain accepted for one release cycle. At config-binding time they are mapped onto the corresponding catalog entries:

| Legacy key (when `true`) | Catalog entry added |
|--------------------------|--------------------|
| `market.rfq.enabled`                       | `quote-management.RFQ` |
| `market.drop-copy.enabled`                 | `auxiliary-channels.DROP_COPY` |
| `market.market-data.incremental.enabled`   | `market-data.INCREMENTAL` (and implicitly `market-data.SNAPSHOT` via R-08) |
| `market.admin.rest.enabled`                | `auxiliary-channels.ADMIN_REST` |
| `market.admin.fix.enabled`                 | `auxiliary-channels.ADMIN_FIX` |

If a legacy key is `true` and the corresponding catalog entry is also explicitly enabled, no WARN is emitted — the values agree. If a legacy key is `true` and the corresponding catalog entry is explicitly disabled, the validator FATALs (`"Configuration contradiction: legacy market.rfq.enabled=true conflicts with market.features.quote-management not containing RFQ. Remove the legacy key."`). If a legacy key is `true` and the corresponding catalog entry is absent, the alias adds it implicitly and a startup WARN is logged: `"Legacy key market.rfq.enabled is deprecated; migrate to market.features.quote-management: [RFQ]."`.

### R-08 — Implicit dependencies are not auto-added

`MarketConfigValidator` does **not** auto-add missing dependencies (e.g. enabling `INCREMENTAL` does not silently add `SNAPSHOT`). Instead, the validator FATALs with the specific dependency rule (D-14 in this case). Legacy aliases (R-07) are the only place where one entry implicitly causes another — and only because the legacy key already implied both.

### R-09 — Test-YAML migration via `application-features-full.yml`

Every test YAML (`market-system-tests`, `market-perf-tests`, `market-container-tests`, topology test resources) imports `application-features-full.yml` via Spring's `spring.config.import: classpath:application-features-full.yml`. The full-features file enables every value of every category whose status is *Implemented*. Tests that need a restricted venue override only the specific features they restrict.

Production market-definition YAMLs do not import the full-features file. Production configs are complete and explicit.

### R-10 — Future-task entries declared up front

The catalog enums in `market-api` declare every value that any of T-0025–T-0035 will eventually need. Each value carries a `FeatureStatus` of `IMPLEMENTED` or `UNIMPLEMENTED(T-NNNN)`. Configs may enable an `UNIMPLEMENTED` value; doing so emits the WARN at startup and rejects inbound messages identically to the disabled path. When the owning task lands, it flips the status from `UNIMPLEMENTED(T-NNNN)` to `IMPLEMENTED` (one-line change in the enum) and adds the gating-rule edge to the relevant inbound enforcement point.

### R-11 — Startup banner

At INFO level, the platform emits a structured summary of the resolved feature set after `MarketConfigValidator` passes and before the FIX acceptor opens. The format is one log line per category:

```
FEATURE_CATALOG order-types: [LIMIT, MARKET, STOP, STOP_LIMIT]
FEATURE_CATALOG time-in-force: [DAY, IOC, FOK]
FEATURE_CATALOG sides: [BUY, SELL]
...
FEATURE_CATALOG auxiliary-channels: [DROP_COPY]
```

Operators reading the log can confirm "what venue did I just stand up?" without inspecting YAML.

### R-12 — Catalog membership is venue-wide

The catalog is a single global block (`market.features`). It is **not** per-instrument. Per-instrument capability variation (e.g. an instrument that supports RFQ but not order-entry) continues to be expressed via existing per-instrument keys such as `instruments[].trading-mode = ORDER | RFQ | BOTH` (see architecture.md §5.5). The catalog answers "what does the venue support?"; per-instrument config answers "which instruments expose which subset?"

### R-13 — Catalog membership is restart-only in v1

Feature-catalog values are not runtime-mutable in v1. They live in `MarketProperties.FeaturesConfig` (see [ADR 015 §3](../../system/decisions/015-config-service.md) "static baseline"). The `SystemConfigService` overlay does not expose `ConfigKey<T>` constants for catalog values; an operator must restart to change a feature's enabled state. v2 may expose typed keys for the dynamically-toggleable subset (e.g. `DROP_COPY`, `INCREMENTAL`); turning on a structurally invasive feature like `MULTILEG` will remain restart-only.

---

## 6. Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-1  | A YAML enabling only `LIMIT`, `DAY`, `BUY`, `SELL`, `SNAPSHOT` boots cleanly. Every other inbound `MsgType` / `OrdType` / `TIF` / `Side` is rejected with the canonical FIX reason code (table in §3) and a `Text (58)` matching the vocabulary `"Feature {CATEGORY}.{VALUE} is not enabled at this venue"`. | System |
| AC-2  | A YAML enabling `MASS_QUOTE` without `RFQ` causes the process to exit with a FATAL log line citing rule D-09. | Integration |
| AC-3  | A YAML enabling `INCREMENTAL` without `SNAPSHOT` exits with a FATAL citing rule D-14. | Integration |
| AC-4  | A YAML enabling `MASS_CANCEL` (T-0029, unimplemented) emits a startup WARN naming T-0029. The process continues; inbound `OrderMassCancelRequest (35=q)` is rejected with `BusinessMessageReject` `BusinessRejectReason=3` and `Text="Feature MASS_OPERATIONS.MASS_CANCEL is not yet implemented (T-0029); requests will be rejected"`. | System |
| AC-5  | A YAML containing the legacy key `market.rfq.enabled: true` and not declaring `market.features.quote-management` boots and adds `RFQ` to the resolved set; a startup WARN is logged citing the migration path. | Integration |
| AC-6  | A YAML containing `market.rfq.enabled: true` AND `market.features.quote-management: []` (explicitly empty) exits with a FATAL citing the contradiction. | Integration |
| AC-7  | At INFO level, the startup banner emits one `FEATURE_CATALOG <category>: [VALUES]` line per category, and the line for each category lists exactly the resolved set in alphabetical order. | Unit |
| AC-8  | An inbound `NewOrderSingle` with `OrdType=Stop` against a venue whose catalog disables `STOP` is rejected with `ExecutionReport ExecType=Rejected, OrdRejReason=11, Text="Feature ORDER_TYPES.STOP is not enabled at this venue"`. | Integration |
| AC-9  | An inbound `NewOrderSingle` with `TimeInForce=GTC` against a venue whose catalog disables `GTC` is rejected with `OrdRejReason=8, Text="Feature TIME_IN_FORCE.GTC is not enabled at this venue"`. | Integration |
| AC-10 | An inbound `NewOrderSingle` with `Side=5 (SellShort)` against a venue whose catalog disables `SELL_SHORT` is rejected with `OrdRejReason=99, Text="Feature SIDES.SELL_SHORT is not enabled at this venue"`. | Integration |
| AC-11 | An inbound `MarketDataRequest (35=V)` with `MDUpdateType=1 (Incremental)` against a venue whose catalog disables `INCREMENTAL` is rejected with `MarketDataRequestReject (35=Y)` `MDReqRejReason=6, Text="Feature MARKET_DATA.INCREMENTAL is not enabled at this venue"` (with the original `MDReqID` echoed per existing api-contracts §3). The `MarketDataRequest` MsgType itself remains supported — only the `MDUpdateType=1` sub-mode is gated. | Integration |
| AC-12 | When `SECURITY_STATUS` is disabled, the platform never emits `SecurityStatus (35=f)`. Subscribers to symbol status receive no message and no reject — absence is the signal. | Integration |
| AC-13 | When `SELF_MATCH_PREVENTION` is disabled, the matching engine processes a self-trade pair as a normal cross. No `OrdRejReason` is emitted on either side. | Unit |
| AC-14 | `MarketConfigValidator` runs every rule in the §4 dependency table; on each rule's negative case the FATAL log line names the violated rule ID and a one-sentence remediation. | Unit |
| AC-15 | `application-features-full.yml` enables every catalog value whose `FeatureStatus` is `IMPLEMENTED`, and no `UNIMPLEMENTED` value. The full file is loadable as a stand-alone config (boots without errors) for sanity. | Integration |
| AC-16 | Every existing test YAML under `market-system-tests`, `market-perf-tests`, `market-container-tests`, and topology test resources adds `spring.config.import: classpath:application-features-full.yml`. The migration is performed by a single Python script committed to `scripts/`. | Code review |
| AC-17 | Production market-definition YAMLs (`application-nasdaq-equities.yml`, etc., when added) do not import the full-features file. (No assertion required at v1 since no production configs exist yet; rule documented for future review.) | Code review |
| AC-18 | The 13 enum types live in `market-api/src/main/java/com/soliscode/market/api/features/`. None of them imports `org.springframework.*` or any framework type. | Static analysis |
| AC-19 | `MarketProperties.FeaturesConfig` and every nested record under it are annotated with `@ConstructorBinding`. | Static analysis |
| AC-20 | Switching a value from `UNIMPLEMENTED(T-NNNN)` to `IMPLEMENTED` is a one-line change in the relevant enum's `FeatureStatus` declaration; no other call sites need to change. | Code review (verified during T-0025+ landings) |

---

## 7. Configuration

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| `market.features.order-types`         | list of `OrderTypeFeature` enum names | `[]` | See §2.1 |
| `market.features.time-in-force`       | list of `TifFeature` enum names | `[]` | See §2.2 |
| `market.features.sides`               | list of `SideFeature` enum names | `[]` | See §2.3 |
| `market.features.peg-types`           | list of `PegTypeFeature` enum names | `[]` | See §2.4. Implemented values: `MIDPOINT` (FIX 2), `MARKET` (FIX 4), `PRIMARY` (FIX 5). |
| `market.features.exec-inst`           | list of `ExecInstFeature` enum names | `[]` | See §2.5 |
| `market.features.mass-operations`     | list of `MassOpFeature` enum names | `[]` | See §2.6 |
| `market.features.quote-management`    | list of `QuoteFeature` enum names | `[]` | See §2.7 |
| `market.features.cross-and-multileg`  | list of `CrossMultilegFeature` enum names | `[]` | See §2.8 |
| `market.features.post-trade`          | list of `PostTradeFeature` enum names | `[]` | See §2.9 |
| `market.features.market-data`         | list of `MarketDataFeature` enum names | `[]` | See §2.10 |
| `market.features.pre-trade`           | list of `PreTradeFeature` enum names | `[]` | See §2.11 |
| `market.features.session-layer`       | list of `SessionLayerFeature` enum names | `[]` | See §2.12 |
| `market.features.auxiliary-channels`  | list of `AuxChannelFeature` enum names | `[]` | See §2.13 |

**Deprecated aliases (accepted for one release cycle, then removed):**

| Legacy key | Replacement |
|-----------|------------|
| `market.rfq.enabled`                        | `market.features.quote-management: [RFQ]` |
| `market.drop-copy.enabled`                  | `market.features.auxiliary-channels: [DROP_COPY]` |
| `market.market-data.incremental.enabled`    | `market.features.market-data: [SNAPSHOT, INCREMENTAL]` |
| `market.admin.fix.enabled`                  | `market.features.auxiliary-channels: [ADMIN_FIX]` |
| `market.admin.rest.enabled`                 | `market.features.auxiliary-channels: [ADMIN_REST]` |

---

## 8. Edge Cases

- **Empty catalog.** A YAML with `market.features` absent or every category empty boots. The platform refuses every inbound order, market-data request, and admin command. The FIX acceptor still opens — Logon succeeds — so participants get a structured rejection rather than a TCP refusal. (Useful for fixture verification.)
- **Catalog with `RFQ` but no `LIMIT`.** Permitted. The venue is RFQ-only; `NewOrderSingle (35=D)` is rejected at the MsgType gate (D is gated by membership in `order-types` ⇒ if every value is disabled, the entire 35=D MsgType is rejected; this is expressed by R-04 enforcement at `SessionHandler.onMessage`).
- **`PEGGED` enabled but no peg-type values.** FATAL at startup — implicit rule: `PEGGED ⇒ at least one peg-types value`. Added to §4 as D-25 (deferred to design.md if needed; if not added, validators emit a more general "feature requires sub-config" message).
- **Conflict with `instruments[].trading-mode`.** If `market.features.quote-management` is empty but an instrument is configured `trading-mode: RFQ`, `MarketConfigValidator` issues a WARN (not FATAL — the per-instrument key is the v1 mechanism for instrument-level visibility, but the venue-level catalog is the harder gate). In production this configuration is malformed; the WARN flags the inconsistency without blocking startup.
- **Rolling test deletion.** A test that *removes* a feature from `application-features-full.yml`'s union (e.g. by overriding `market.features.market-data: [SNAPSHOT]`) must use the YAML override syntax for *replacement*, not concatenation. Spring's default is replacement for lists; this is correct.
- **Future status flip.** When T-0029 lands `MASS_CANCEL`, the implementation patch flips `MassOpFeature.MASS_CANCEL.status` from `UNIMPLEMENTED("T-0029")` to `IMPLEMENTED`. Existing configs that already enable `MASS_CANCEL` (and emitted a WARN at startup) now stop emitting the WARN and start serving the request. No config change is required of the operator.
- **Aliases overriding catalog.** A YAML that sets both a legacy key and the catalog entry to *agreeing* values is accepted silently. Disagreement is FATAL (R-07).
- **Reading via SystemConfigService.** Any `ConfigKey<T>` introduced for v2 to expose catalog membership at runtime must use the typed-key pattern of ADR 015. v1 has no such keys.

---

## 9. Out of Scope (v1)

- **Per-instrument feature catalog.** v1 catalog is venue-wide. Per-instrument variation is expressed via existing keys (`trading-mode`, per-instrument price-band overrides, etc.).
- **Runtime mutability of catalog values.** v1 is restart-only. v2 may expose `ConfigKey<T>` for the safe subset.
- **Preset profiles.** No `NASDAQ_EQUITIES`, `CME_FUTURES`, etc. Operators write their own complete configs. (This is an explicit §1 decision in ADR 017.)
- **REST endpoint exposing the resolved catalog.** The startup banner is the v1 introspection mechanism; an `/admin/features` endpoint may be added in a later task if operationally needed.
- **Per-session feature gating.** v1 catalog is venue-wide and applies uniformly to every session. Per-session restrictions (e.g. retail vs. institutional) are not in scope.
- **Auto-derivation of dependencies.** v1 validator rejects missing dependencies; it does not auto-add them. (R-08.)

---

## 10. Dependencies

| Feature / ADR | Relationship |
|--------------|-------------|
| [ADR 015 — Configuration Service](../../system/decisions/015-config-service.md) | The catalog lives in `MarketProperties.FeaturesConfig` (the static baseline of ADR 015). v1 catalog values are not mutable via `SystemConfigService`. |
| [ADR 017 — Feature Catalog](../../system/decisions/017-feature-catalog.md) | Records the architectural decisions this feature realises. |
| [Feature 005 — FIX Session](../005-fix-session/_index.md) | `SessionHandler.onMessage` is the MsgType gate (R-04 point 1). |
| [Feature 011 — RFQ Engine](../011-rfq-engine/_index.md) | Today's `market.rfq.enabled` flows through R-07 alias. |
| [Feature 017 — Drop Copy](../017-drop-copy/README.md) | Today's `market.drop-copy.enabled` flows through R-07 alias. |
| [Feature 026 — Incremental Market Data](../026-incremental-market-data/README.md) | Today's `market.market-data.incremental.enabled` flows through R-07 alias. |
| [Feature 021 — Operator Admin API](../021-operator-admin-api/README.md) | Today's `market.admin.*.enabled` flows through R-07 alias. |
| Tasks T-0025 / T-0026 / T-0027 / T-0028 / T-0029 / T-0030 / T-0031 / T-0032 / T-0033 / T-0034 / T-0035 | Catalog entries declared up front (R-10); each task's landing flips the relevant `FeatureStatus` from `UNIMPLEMENTED` to `IMPLEMENTED`. T-0033 was closed unbuilt: allocations, confirmations and multi-leg trade capture are not supported for now (#576); drop copy's single-leg `TradeCaptureReport` is not affected. |
