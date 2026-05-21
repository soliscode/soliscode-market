# Decision 017 — Venue Feature Catalog

## Decision

Introduce a unified **venue feature catalog** — a single declarative configuration block (`market.features`) that enumerates which FIX-protocol features this platform exposes. The catalog covers 13 categories (order types, time-in-force, sides, peg types, exec-inst flags, mass operations, quote management, cross-and-multileg, post-trade, market data, pre-trade behaviours, session-layer features, auxiliary channels), each represented as an enum in `market-api`. `MarketProperties.FeaturesConfig` carries `Set<EnumValue>` per category; an immutable `MarketFeatureSet` value object is published as a Spring bean and constructor-injected into every consumer.

The catalog **supersedes** today's scattered single-concern toggles (`market.rfq.enabled`, `market.drop-copy.enabled`, `market.market-data.incremental.enabled`, `market.admin.*.enabled`). Those keys remain accepted as **deprecation aliases** for one release cycle, mapping at config-binding time onto the corresponding catalog entries with a startup WARN; after the migration window they are removed.

A boot-time `MarketConfigValidator` enforces dependency rules (e.g. `MASS_CANCEL ⇒ at least one cancellable order type`, `INCREMENTAL ⇒ SNAPSHOT`, `LULD_STATUS ⇒ SECURITY_STATUS`) and FATALs on violations. Inbound enforcement gates live at exactly three points: `SessionHandler.onMessage`, `FIXTranslator.translateNewOrderSingle`, and `AdminFIXHandler`. Disabled-feature messages are rejected with the canonical FIX 4.4 reject codes (`BusinessRejectReason=3`, `OrdRejReason=11/8/99`) and a uniform `Text (58)` vocabulary `"Feature {CATEGORY}.{VALUE} is not enabled at this venue"`.

See [Feature 034 — requirements.md](../../features/034-feature-catalog/requirements.md) for the full category enumeration, dependency-rule table, reject-response semantics, and ACs. See [Feature 034 — design.md](../../features/034-feature-catalog/design.md) for module placement, layer-by-layer consumption, and the validation pipeline.

## Consequences

### Decision 1 — Shape: feature catalog (Option B), not flat MsgType list

A flat list of FIX `MsgType`s is too coarse to express the cross-cutting variations real venues exhibit. Self-Match Prevention (SMP) is a tag-7928 behaviour that spans multiple `MsgType`s and produces no new MsgType of its own. `IOC` vs `FOK` vs `GTD` is a `TimeInForce` axis, not a MsgType axis. Disabling `SELL_SHORT` is a `Side` axis. A flat MsgType list cannot express any of these.

Each category is therefore a separate enum in `market-api`. `MarketProperties.FeaturesConfig` holds 13 `Set<EnumValue>` fields; the resolved `MarketFeatureSet` exposes overloaded `supports(...)` methods, one per enum type. The shape survives wire-format changes — a new `OrdType` value is a new enum constant, not a refactor of the catalog.

The cost: 13 enums + 13 sets + 13 dispatch sites. The benefit: every dimension of venue capability is independently expressible, no axis is overloaded, and every gate sees a strongly-typed query.

### Decision 2 — No preset profiles

The codebase ships *no* `NASDAQ_EQUITIES`, `CME_FUTURES`, `EUREX`, `BINANCE_SPOT`, etc. preset. Each market definition is its own complete config file. The codebase author is not a venue-rule oracle; bundling presets risks drift from the real specs that the platform claims to simulate.

The cost: every venue simulator stands up its own complete config. The benefit: the catalog is honest. There is no temptation to "kind of like Nasdaq" — operators read the real spec and enumerate. An operations team that wants common starting points can keep their own `nasdaq.yml.template` in their internal repo without polluting the platform.

If real demand for presets emerges in v2, the mechanism is an additive YAML import (`spring.config.import`) of an operator-supplied `application-nasdaq-baseline.yml` — exactly how the test harness imports `application-features-full.yml`. No platform change is required.

### Decision 3 — Boot-time hard rejection on inconsistency

`MarketConfigValidator` enumerates dependency rules (see [requirements.md §4](../../features/034-feature-catalog/requirements.md)) and refuses to start the process if any rule is violated. Examples: `MASS_CANCEL` requires a cancellable order type; `STOP_LIMIT` requires `STOP`; `GTD` requires `LIMIT`; `OCO` requires the cancellation infrastructure that `LIMIT` already implies; `MASS_QUOTE` requires `RFQ`; `LULD_STATUS` requires `SECURITY_STATUS`; `INCREMENTAL` requires `SNAPSHOT`; `SHORT_SALE_PRICE_TEST` requires `SELL_SHORT`.

The alternative — running with an inconsistent catalog and hoping the rejection paths cover the gaps — leaves a class of bug ("the venue accepts MASS_CANCEL but every order type is disabled, so cancel-all does nothing meaningful") that startup-time validation eliminates entirely. Hard rejection is consistent with the existing `MarketConfigValidator` philosophy ([assembly-and-config.md §3](../../../tech-design/cross-cutting/assembly-and-config.md): collar width, pool size, reference-price file path).

The validator does not auto-add missing dependencies (Rule R-08). Operators who enable `INCREMENTAL` and forget `SNAPSHOT` see a FATAL with a one-sentence remediation, not a silent up-graded config.

### Decision 4 — Default is disabled

If `market.features.<category>` is absent or empty, every value in that category is off. The platform refuses every order, every market-data request, every admin command — the FIX acceptor opens (Logon succeeds), but every business-layer message returns a structured rejection.

The alternative — a default-enabled catalog where the platform enables "everything that is implemented" if nothing is declared — has two failure modes:
1. Production simulator configs drift silently when the platform adds a new feature. An operator who declared "the venue I am simulating" today gets new behaviour tomorrow without changing the config.
2. Test isolation becomes harder — every test must explicitly disable the features it does not want, and forgetting one is a subtle test-pollution bug.

Default-disabled forces every venue config to be an honest, complete description. The migration cost — every existing test YAML now needs the catalog enabled — is paid once, mechanically, by the migration script (`scripts/migrate-test-yamls-to-features-full.py`). The test harness uses `application-features-full.yml` as a baseline import; production configs do not.

### Decision 5 — Migration path: shared `application-features-full.yml` base for tests

Test YAMLs across `market-system-tests`, `market-perf-tests`, `market-container-tests`, and topology test resources include the platform-full baseline via `spring.config.import: classpath:application-features-full.yml`. The base file enables every catalog value whose `FeatureStatus` is `IMPLEMENTED`, and no `UNIMPLEMENTED` value. Per-test restrictions override only what the test specifically restricts.

Production market-definition YAMLs do not import the base. They enumerate explicitly. (Decision 2.)

The implementation is a single Python script committed under `scripts/`, matching the precedent set by T-0006 phase A.2. The script is idempotent and reviewable as one diff covering all migrated files.

### Decision 6 — Scope (c): framework + retrofit + advance-implement future gates

T-0038 lands all three layers in one task:

1. **Framework.** The 13 enums, `MarketFeatureSet`, `FeatureSetValidator`, `MarketProperties.FeaturesConfig`, the inbound enforcement gates, the legacy-key alias resolver, the startup banner.
2. **Retrofit.** Existing per-feature toggles (`market.rfq.enabled`, `market.drop-copy.enabled`, `market.market-data.incremental.enabled`, `market.admin.*.enabled`) are routed through the catalog with deprecation-alias mapping. Their `@ConditionalOnProperty` predicates continue to work because an `EnvironmentPostProcessor` projects catalog→legacy at the bootstrap phase.
3. **Advance-implement future gates.** Catalog enum values for the eleven dependent tasks (T-0025–T-0035) are declared up front. Each value carries a `FeatureStatus` of either `IMPLEMENTED` or `UNIMPLEMENTED("T-NNNN")`. Configs may enable an `UNIMPLEMENTED` value; doing so emits a startup WARN and rejects inbound messages identically to the disabled path.

The alternative scopings considered:

- **Scope (a) — framework only.** Reject. Without the retrofit, the deprecated toggles continue to coexist with a redundant catalog and the catalog never becomes the single source of truth.
- **Scope (b) — framework + retrofit, no future-task entries.** Reject. Each subsequent task (T-0025, T-0026, …) would have to add its own enum values *and* re-do the alias resolver wiring, multiplying coordination cost. Declaring future entries up front is ~30 lines of code in T-0038 and removes that cost entirely.
- **Scope (d) — framework + retrofit + advance-implement future gates + advance-implement the future *features*.** Reject. T-0038 is supposed to land the catalog, not the eleven features. Status-flipping per task (one-line change in the relevant enum) is the right granularity.

Scope (c) lands the catalog as a *load-bearing platform foundation* in one task. Subsequent tasks become incrementally smaller — a feature task is a `FeatureStatus` flip plus the feature's own implementation, not a coordinated catalog-plus-feature change.

## Rationale

### Why a catalog and not a tag-by-tag rule engine

A rule engine ("if `MsgType=D` and `OrdType=3` then reject") is more expressive than a categorised enum catalog but introduces a new DSL, a new validation surface, and a new test surface. The catalog is *less* expressive — by design. Every dimension is a closed enumeration; every gate is a single hash-set probe. This buys allocation-free hot-path checks (one `EnumSet.contains` call per gated field), a static dependency-rule table that reviewers can read, and a single canonical reject path per category.

The cost: features that do not fit any of the 13 categories cannot be expressed. To date no real-venue capability has surfaced that resists categorisation; if one does, the answer is to add a 14th category (and one enum, one set field, one gate) — not a rule engine.

### Why static baseline, not runtime-mutable

Catalog membership maps to *structural* gates: bean existence (`@ConditionalOnProperty` on the RFQ acceptor and the admin REST controller), thread instantiation (the market-data incremental-flush thread), bound port count (the drop-copy port). Toggling these at runtime would require constructing/destroying beans and threads mid-flight — outside the v1 scope of `SystemConfigService` (designed for scalar overlays, not structural reshape).

V2 may introduce `ConfigKey<Boolean>` for the structurally-stable subset (`SELF_MATCH_PREVENTION`, `WASH_TRADE_PREVENTION`, individual `pre-trade.*` toggles, `INCREMENTAL` flush-interval changes that do not require new threads, etc.). The mechanism is additive — a typed key plus a listener firing the relevant matching-engine reset; no change to the v1 catalog itself is required. Toggling structurally invasive features (`MULTILEG`, `RFS`, `ADMIN_FIX`) will remain restart-only; that is a reasonable forever-constraint, not a gap to be filled.

### Why three enforcement gates, not "everywhere"

Inbound enforcement at three points (`SessionHandler.onMessage`, `FIXTranslator.translateNewOrderSingle`, `AdminFIXHandler`) gives the matching engine a strong invariant: every command it receives represents an enabled feature. The matching engine does not re-check membership. Pre-trade *behaviours* (`SELF_MATCH_PREVENTION`, `WASH_TRADE_PREVENTION`, etc.) remain checked inside the matching engine — those are internal engine concerns that *skip a step* rather than reject a message.

This three-gates discipline matches today's structure (the FIX layer is the protocol bouncer; the matching engine matches whatever it receives). Spreading the check across more sites would couple the matching engine to the catalog, multiplying test surface for no marginal correctness gain.

### Why canonical FIX 4.4 reject codes (and not a custom code)

Participants run real FIX clients. Real FIX clients understand `BusinessRejectReason=3 (Unsupported Message Type)`, `OrdRejReason=11 (Unsupported Order Characteristic)`, `OrdRejReason=8 (Unknown / Invalid TIF)`. Inventing a custom code (e.g. `OrdRejReason=42 (FeatureCatalogDisabled)`) would force every participant to special-case the platform.

The cost of using canonical codes: the participant cannot mechanically distinguish "feature genuinely unsupported by my FIX dialect" from "feature disabled at this venue's catalog". The mitigation: the `Text (58)` vocabulary `"Feature {CATEGORY}.{VALUE} is not enabled at this venue"` is uniform and machine-parseable — a participant that wants to disambiguate can pattern-match on `^Feature [A-Z_]+\.[A-Z_]+ `. Operators reading rejection logs can grep their config directly.

### Why `Text (58)` as the vocabulary anchor and not a structured tag

A structured custom tag (e.g. tag 5000 carrying `(category, value)`) would be machine-parseable but vendor-specific. FIX 4.4 reject paths historically use `Text (58)` for the human/ops-readable explanation. The platform follows that convention. The `Text (58)` value is mechanically generated from `(FeatureCategory, EnumValue)` so it is uniform — no free-text drift across reject sites.

### Alternatives considered

- **Single profile field (`market.profile=NASDAQ_EQUITIES`).** Rejected — Decision 2 above. The profile would either be a one-line proxy for a hand-maintained YAML (which the operator should write themselves) or a built-in capability bundle that drifts from the real spec.
- **Per-instrument feature catalog (each instrument carries its own catalog).** Rejected for v1 — Rule R-12. Per-instrument capability variation is expressed via `instruments[].trading-mode` and per-instrument overrides. v1 catalog is venue-wide. v2 may layer per-instrument restrictions on top, mirroring [Feature 033 — Instrument Groups](../../features/033-instrument-groups/_index.md).
- **Default-enabled catalog (everything implemented is on unless explicitly disabled).** Rejected — Decision 4 above. Production configs would drift silently when the platform adds features.
- **Soft validation (WARN on dependency violations, do not FATAL).** Rejected — Decision 3 above. A misconfigured venue that accepts orders but cannot meaningfully cancel them is a bug pattern startup-time validation eliminates entirely.
- **Reject-on-conflict for legacy aliases.** Rejected — when the legacy key and the catalog entry agree, the platform accepts both silently. Only *disagreement* is fatal. Forcing operators to remove the legacy key the moment they introduce the catalog block creates a needless coupling between the two changes; treat them as independent.
- **Catalog values as plain strings (not enums).** Rejected — strings strip type safety and forfeit IDE-assisted refactoring when a value is renamed. The 13-enum approach matches the typed-key principle of [ADR 015](015-config-service.md).

## Implementation

- **`market-api/src/main/java/com/soliscode/market/api/features/`** — 13 category enums, `FeatureStatus` (sealed: `Implemented` | `Unimplemented(String taskId)`), `FeatureCategory`, `MarketFeatureSet` record. Annotation-free.
- **`market-app`** — `MarketProperties.FeaturesConfig` nested record (`@ConstructorBinding`); `FeatureSetValidator` (the §4 dependency-rule table); `LegacyFeatureAliasResolver` (R-07, runs as `EnvironmentPostProcessor`); `FeatureCatalogConfiguration` (`@Bean MarketFeatureSet`); `FeatureCatalogStartupBanner` (R-11).
- **`market-app/src/main/resources/application-features-full.yml`** — platform-full baseline, included by every test YAML.
- **`scripts/migrate-test-yamls-to-features-full.py`** — one-shot migration of every existing test YAML to import the baseline.
- **`SessionHandler.onMessage`** — MsgType gate.
- **`FIXTranslator.translateNewOrderSingle`** — `OrdType`, `TimeInForce`, `Side`, `PegPriceType`, `ExecInst` gates.
- **`AdminFIXHandler`** — admin MsgType gate.
- **System tests** under `market-system-tests` — fully-restricted-venue YAML; contradictory-config rejection; unimplemented-feature WARN; deprecation-alias path; one verification per category that a disabled feature produces the canonical reject.

Phasing within T-0038:
1. System-design milestone — this ADR + Feature 034 requirements.md / design.md + architecture.md / api-contracts.md updates.
2. Tech-design milestone — `docs/tech-design/features/034-feature-catalog.md` + cross-cutting / reference doc updates.
3. Implementation milestone — enums + validator + properties binding + alias resolver + gate insertion + banner + baseline YAML; pause for review before retrofitting all 30+ test YAMLs; then migration script + system tests + final dependency reconciliation for T-0025–T-0035.

## Deferred

- **Per-instrument feature catalog.** v1 catalog is venue-wide; per-instrument variation continues via existing keys. May be revisited in v2 layered on Feature 033 (Instrument Groups).
- **Runtime-mutable catalog values.** v1 is restart-only. v2 may expose `ConfigKey<T>` for the structurally-stable subset.
- **`/admin/features` REST endpoint.** v1 introspection is the startup banner + actuator health detail. May be added in a later task if operationally needed.
- **Preset profiles (`NASDAQ_EQUITIES`, etc.).** Out of scope. Operators write their own complete configs; if real demand emerges, an operator-supplied YAML import is the v2 mechanism.
- **Per-session feature gating.** v1 catalog is venue-wide. Per-session restrictions are a v2 concern, expected to layer on `MembershipService` (per-firm or per-session capability flags).

---

**Cross-references**

- [ADR 015 — Configuration Service](015-config-service.md) — the catalog lives in the static-baseline tier of the configuration model.
- [Feature 034 — Venue Feature Catalog](../../features/034-feature-catalog/_index.md) — requirements.md, design.md.
- [architecture.md §5 Configuration Schema](../architecture.md) — the `market.features` block is documented in §5.12.
- [api-contracts.md §3 Protocol Interactions](../api-contracts.md) — feature-catalog reject paths.
- [assembly-and-config.md](../../../tech-design/cross-cutting/assembly-and-config.md) — boot-time validator pipeline.
