# Feature 034 — Venue Feature Catalog: Design

> See [requirements.md](requirements.md) for rules and acceptance criteria.
> See [ADR 017](../../system/decisions/017-feature-catalog.md) for the architectural decisions.

---

## 1. Where the Catalog Lives

The catalog is a single immutable value object — `MarketFeatureSet` — held by a Spring-managed singleton bean in `market-app` and exposed via `market-api` so any module can take it as a constructor dependency. It is constructed once during `ApplicationContext` refresh, validated by `MarketConfigValidator`, and never mutated.

```
market-api/                                — annotation-free domain types
  features/
    OrderTypeFeature       (enum)          — IMPLEMENTED | UNIMPLEMENTED("T-NNNN") via inner record
    TifFeature             (enum)
    SideFeature            (enum)
    PegTypeFeature         (enum)
    ExecInstFeature        (enum)
    MassOpFeature          (enum)
    QuoteFeature           (enum)
    CrossMultilegFeature   (enum)
    PostTradeFeature       (enum)
    MarketDataFeature      (enum)
    PreTradeFeature        (enum)
    SessionLayerFeature    (enum)
    AuxChannelFeature      (enum)
    FeatureStatus          (sealed interface — Implemented | Unimplemented)
    FeatureCategory        (enum — name() = SCREAMING_SNAKE_CASE per category)
    MarketFeatureSet       (record holding 13 EnumSet<...> fields, plus
                             supports(...) overloads per enum type)

market-app/
  config/
    MarketProperties.FeaturesConfig          (record + @ConstructorBinding)
    FeatureSetValidator                      (the §4 dependency-rule table)
    FeatureCatalogConfiguration              (@Configuration — produces MarketFeatureSet bean)
    LegacyFeatureAliasResolver               (R-07 — maps deprecated keys onto the catalog)
    FeatureCatalogStartupBanner              (R-11 — emits the FEATURE_CATALOG log lines)
```

The package `com.soliscode.market.api.features` is annotation-free per the layer-isolation laws of [constitution.md §4](../../system/constitution.md). All Spring binding lives in `market-app`.

### `MarketFeatureSet`

```text
record MarketFeatureSet(
    EnumSet<OrderTypeFeature>     orderTypes,
    EnumSet<TifFeature>           timeInForce,
    EnumSet<SideFeature>          sides,
    EnumSet<PegTypeFeature>       pegTypes,
    EnumSet<ExecInstFeature>      execInst,
    EnumSet<MassOpFeature>        massOperations,
    EnumSet<QuoteFeature>         quoteManagement,
    EnumSet<CrossMultilegFeature> crossAndMultileg,
    EnumSet<PostTradeFeature>     postTrade,
    EnumSet<MarketDataFeature>    marketData,
    EnumSet<PreTradeFeature>      preTrade,
    EnumSet<SessionLayerFeature>  sessionLayer,
    EnumSet<AuxChannelFeature>    auxChannels
) {
    boolean supports(OrderTypeFeature v)  { return orderTypes.contains(v); }
    boolean supports(TifFeature v)         { return timeInForce.contains(v); }
    // ... one overload per enum type
}
```

`EnumSet.contains(...)` is constant-time and allocation-free. The hot-path gate is one method call per inbound message field.

---

## 2. Consumption by Layer

### 2.1 Session Layer (`market-session`)

The session layer owns three of the four enforcement points (the fourth is `AdminFIXHandler` in `market-admin`).

| Enforcement Point | Catalog axes consulted |
|-------------------|-----------------------|
| `SessionHandler.onMessage` | `auxiliary-channels`, `mass-operations`, `quote-management`, `cross-and-multileg`, `post-trade`, `market-data` (via the inbound MsgType lookup table) |
| `FIXTranslator.translateNewOrderSingle` | `order-types`, `time-in-force`, `sides`, `peg-types`, `exec-inst` |
| `MarketDataRequestHandler` (within `SessionHandler`) | `market-data` (`SNAPSHOT` vs `INCREMENTAL` is gated on `MDUpdateType` field) |

`MarketFeatureSet` is constructor-injected into `SessionHandler` and `FIXTranslator`. They take the immutable set; no callbacks, no listener registrations. (v1 catalog is restart-only — see [ADR 017 §3](../../system/decisions/017-feature-catalog.md).)

The dispatch table from FIX `MsgType` to catalog membership is a static immutable `Map<String, FeatureCategoryEntry>` produced once at startup. Hot-path lookup is a single map probe; the result names `(category, value)` so the reject's `Text (58)` can be filled in directly.

### 2.2 Admin Layer (`market-admin`)

`AdminFIXHandler.onMessage` checks `auxChannels.contains(ADMIN_FIX)` once at startup (admin-FIX acceptor refuses to bind if disabled — no per-message gate is necessary because the entire acceptor is conditional). Inbound admin commands carrying disabled `mass-operations` values are rejected at the dispatcher before being applied to the matching layer.

`AdminRestController` is `@ConditionalOnProperty` keyed on `auxChannels.ADMIN_REST` membership (resolved by the catalog bean's `supports(ADMIN_REST)` accessor exposed via a Spring SpEL `#{marketFeatureSet.supports(...)}` predicate). When `ADMIN_REST` is absent, the REST controller is not instantiated and the `/admin/*` endpoints return 404.

### 2.3 Matching Layer (`market-matching`)

The matching layer is **not** a catalog gatekeeper. By the time a `MatchingCommand` reaches the matching thread, the session/translation layer has already verified that every gated field on the source `NewOrderSingle` was an enabled feature. The matching engine matches whatever it receives.

Two exceptions:
1. **Pre-trade behaviours** (`pre-trade.*`): the matching engine checks `featureSet.supports(SELF_MATCH_PREVENTION)` before invoking the SMP step, `featureSet.supports(WASH_TRADE_PREVENTION)` before the firm-level cross check, etc. These are *internal* gates — disabling them silently skips the corresponding step (Rule R-06).
2. **`OCO` and `BRACKET`**: when these are implemented (T-0030), the matching engine consults the catalog before instantiating the linkage state machine. If the contingent legs survive a config edit that disables `OCO`, the engine logs a startup WARN and treats them as independent orders. (Same pattern as today's `market-phase-enforcement`.)

### 2.4 RFQ Layer (`market-rfq`)

The RFQ acceptor (port B-RFQ) is `@ConditionalOnProperty` keyed on `quote-management.RFQ`. When absent, the acceptor is not instantiated. Any inbound `QuoteRequest (35=R)` arriving on the order-entry port is rejected by `SessionHandler.onMessage` per the existing cross-port rejection rule (api-contracts.md §3).

When `RFS`, `MASS_QUOTE`, or `QUOTE_STATUS_REQUEST` are unimplemented (per R-10) but enabled in config, the RFQ acceptor accepts the connection and rejects each gated `MsgType` with `BusinessRejectReason=3`.

### 2.5 Market Data Layer (`market-marketdata`)

The market-data layer is silent-when-disabled (Rule R-05). When `SECURITY_STATUS` is absent, no `SecurityStatus (35=f)` is ever emitted. When `INCREMENTAL` is absent, the depth-of-book broadcaster falls back to snapshot-only mode regardless of subscriber preference (and rejects `MarketDataRequest` with `MDUpdateType=1` per AC-11).

The market-data process is constructor-injected with `MarketFeatureSet` and consults it once at startup to decide which threads/queues to instantiate.

### 2.6 Audit Layer (`market-audit`)

The audit layer is feature-agnostic. Audit records every event regardless of whether the feature that produced it was "old" or "new". (Audit traces the wire; the catalog determines what may reach the wire.)

---

## 3. Cross-Topology Propagation

### Topology A (single process)

`MarketFeatureSet` is a Spring singleton bean. All layers receive the same instance via DI. No propagation needed.

### Topology B (multi-process, single host)

Each process binds its own `MarketProperties.FeaturesConfig` from the same YAML / JDBC source at startup. `MarketConfigValidator` runs in each process. Because v1 catalog values are restart-only ([ADR 015 §3](../../system/decisions/015-config-service.md) static baseline), there is no propagation channel — every process loads the same baseline and validates it independently.

Operationally: a feature-catalog change requires a coordinated restart of every process in the matching/session/market-data/RFQ/admin set. This is consistent with the v1 deployment model for any baseline change.

### Topology C (multi-machine)

Identical to Topology B for v1. Each machine's process loads the YAML / JDBC config at startup. Operationally: a feature-catalog change is a rolling-restart event coordinated by the operator.

### Why catalog is restart-only in v1

Catalog values map to *structural* gates: bean existence (`@ConditionalOnProperty` on the RFQ acceptor, the admin REST controller), thread instantiation (the market-data incremental-flush thread), bound port count (the drop-copy port). Toggling these at runtime would require constructing/destroying beans and threads mid-flight — well outside the v1 scope of `SystemConfigService` (which is designed for scalar overlays). v2 may expose `ConfigKey<Boolean>` for the structurally-stable subset (`SELF_MATCH_PREVENTION`, `PRICE_BAND` width changes, etc.) but the current contract is simple: catalog changes require restart.

---

## 4. Boot-Time Validation Pipeline

`MarketConfigValidator` runs as a `@Component` whose `@PostConstruct` fires during `ApplicationContext` refresh, before any FIX acceptor opens.

Steps:

1. **Bind raw config.** `MarketProperties.FeaturesConfig` is bound from YAML / JDBC sources. Empty / absent categories default to empty `EnumSet`s.
2. **Resolve legacy aliases.** `LegacyFeatureAliasResolver` reads the deprecated keys (`market.rfq.enabled`, etc.), maps each to its catalog entry, and merges into the `FeaturesConfig`. Conflicts (legacy=true vs catalog explicitly empty) are FATAL per R-07.
3. **Build `MarketFeatureSet`.** The merged `FeaturesConfig` is converted into the immutable `MarketFeatureSet` value object via `EnumSet.copyOf(...)`.
4. **Run `FeatureSetValidator`.** Iterate the §4 dependency-rule table; each rule is an `(antecedent, consequent, ruleId, message)` tuple. Any violation accumulates into a list. After all rules are checked, if the list is non-empty the validator throws a fail-fast error containing every violation. (Batched failure reporting matches existing `MarketConfigValidator` style.)
5. **Run `FeatureStatusValidator`.** For every enabled value whose `FeatureStatus` is `Unimplemented(taskId)`, log a startup WARN naming the task ID (R-03).
6. **Emit `FEATURE_CATALOG` banner.** `FeatureCatalogStartupBanner` runs at INFO level, one log line per category (R-11).
7. **Publish bean.** `MarketFeatureSet` is registered as a Spring bean; consumers receive it by constructor injection.

Steps 4 and 5 are independent — a missing-dependency FATAL in step 4 short-circuits before step 5, but configurations that pass dependencies but enable unimplemented features simply WARN.

---

## 5. Spring-Bean Wiring

```text
MarketProperties (existing record, prefix = "market")
    └── FeaturesConfig features  (new nested record, @ConstructorBinding)
        ├── List<String> orderTypes
        ├── List<String> timeInForce
        └── ... 13 list fields

@Configuration
class FeatureCatalogConfiguration {

    @Bean
    MarketFeatureSet marketFeatureSet(
            MarketProperties props,
            LegacyFeatureAliasResolver legacyResolver,
            FeatureSetValidator validator) {
        FeaturesConfig merged = legacyResolver.resolve(props);
        MarketFeatureSet set = MarketFeatureSet.from(merged);
        validator.validate(set);  // throws on FATAL
        return set;
    }
}
```

Consumers (`SessionHandler`, `FIXTranslator`, `MarketDataAcceptor`, etc.) take `MarketFeatureSet` as a constructor parameter — `market-app` does the wiring; the consumer modules never reference Spring.

The `@ConditionalOnProperty` predicates that gate bean construction (e.g. RFQ acceptor) consult the alias-resolved YAML keys — they cannot consult `MarketFeatureSet` because the bean does not exist yet at the time `@ConditionalOnProperty` is evaluated. This is handled by `LegacyFeatureAliasResolver` *also* writing back into the Spring `Environment` at the bootstrap phase (via an `EnvironmentPostProcessor` registered in `META-INF/spring.factories`), so that conditional predicates see consistent values whether the operator used the legacy key or the catalog key.

> **Why `EnvironmentPostProcessor`?** `@ConditionalOnProperty` is evaluated against `Environment` at bean-definition time, before any application bean has run. To make `market.features.auxiliary-channels: [DROP_COPY]` toggle the drop-copy bean's `@ConditionalOnProperty(name="market.drop-copy.enabled")` predicate, the catalog→legacy projection must run before `@ConditionalOnProperty` evaluation. This is exactly what `EnvironmentPostProcessor` is for. The reverse projection (legacy→catalog) used by R-07 runs at the same phase. See [framework-patterns.md](../../../tech-design/reference/framework-patterns.md) for the full pattern.

---

## 6. Reject-Path Mechanics

The reject paths (§3 of requirements.md) are realised by:

| Reject path | Code site | Mechanism |
|-------------|-----------|-----------|
| `BusinessMessageReject (35=j)` | `SessionHandler.sendBusinessReject(refMsgType, reason, text)` | Existing infra; new call sites added at the MsgType gate |
| `ExecutionReport (35=8)` `OrdRejReason=11` | `FIXTranslator.rejectExecutionReport(...)` | Existing infra — the same path used today for `HandlInst != 1` |
| `ExecutionReport (35=8)` `OrdRejReason=8` | `FIXTranslator.rejectExecutionReport(...)` | New call site for unsupported `TimeInForce` |
| `ExecutionReport (35=8)` `OrdRejReason=99` | `FIXTranslator.rejectExecutionReport(...)` | New call site for unsupported `Side` |

The `Text (58)` value is built from a single helper:
```text
String featureRejectText(FeatureCategory cat, Enum<?> value, FeatureStatus status) {
    if (status instanceof FeatureStatus.Unimplemented u)
        return "Feature " + cat.name() + "." + value.name()
             + " is not yet implemented (" + u.taskId() + "); requests will be rejected";
    return "Feature " + cat.name() + "." + value.name() + " is not enabled at this venue";
}
```

The two paths (disabled vs. unimplemented) deliberately share a code site — from the participant's perspective they are the same ("the feature does not work here"); from the operator's perspective they differ in the startup-banner story.

---

## 7. Test-YAML Migration Strategy

A single Python script `scripts/migrate-test-yamls-to-features-full.py` performs the migration:

1. Walks `market-system-tests/`, `market-perf-tests/`, `market-container-tests/`, and topology test resource directories for `application*.yml` files.
2. Skips files that are themselves the baseline (`application-features-full.yml`) or are not test-side.
3. For each test YAML, prepends `spring.config.import: classpath:application-features-full.yml` (or appends to an existing `spring.config.import` list).
4. Reports the list of files modified and the diff for each.

Tests that need a restricted venue (e.g. the AC-1 fully-restricted-venue test) override the catalog blocks explicitly. Spring's default list-merging behaviour is *replacement* — `market.features.order-types: [LIMIT]` in the test YAML replaces the `application-features-full.yml` value entirely. This is the desired semantics; tests that want to *add* to the baseline must declare the full union explicitly.

The migration script is committed as part of T-0038; it runs once per CI pipeline (no-op on already-migrated files) and once per developer pulling the change.

---

## 8. Unimplemented-Feature Lifecycle

When task T-NNNN (one of T-0025 through T-0035) lands:

1. The task's implementation flips one or more enum values' `FeatureStatus` from `Unimplemented(taskId)` to `Implemented`. This is a one-line change.
2. The task adds inbound enforcement at the relevant gate (e.g. T-0029 adds `MASS_CANCEL` handling in `SessionHandler.onMessage`'s MsgType dispatch).
3. The task adds the relevant outbound emission path (e.g. T-0035 wires `SecurityStatus` emission into the market-data layer).
4. The task adds a system test verifying the feature works when enabled and is rejected when disabled (its catalog acceptance criterion: "feature is gated by the catalog entry declared in T-0038; enabling the entry in config makes the feature live, disabling rejects with the canonical FIX reject code").

Existing configs that already enabled the unimplemented value continue to work — they stop emitting the WARN and start serving the request. No operator action is required.

---

## 9. Diagnostic Surface

V1 introspection mechanisms:

1. **Startup banner** (R-11) — one INFO line per category, written at boot.
2. **Health-check log** — `RecoveryHealthIndicator` includes a `featureCatalog` map in its detail payload; `/actuator/health` returns the resolved set as JSON for operator tools.
3. **Audit emission** — when an inbound message is rejected for catalog-disabled or catalog-unimplemented, the rejection is audited with `auditEventType="CATALOG_REJECT"` and the `(category, value, reason)` triple. Operators monitoring audit can quantify "how often does my venue refuse feature X?"

Future v2 additions (out of scope for T-0038):

- `/admin/features` REST endpoint returning the resolved set as JSON, with per-value status (`enabled/disabled/unimplemented`).
- `featureCatalog` metric tagged by `(category, value, status)` with gauge value 0/1 for Prometheus ingestion.
- Dynamic feature toggle for the structurally-stable subset via `SystemConfigService`.

---

## 10. Open Questions

None at v1. The design space was explored in the BOARD task block (six resolved decisions) and codified in [ADR 017](../../system/decisions/017-feature-catalog.md). The two questions left to design (rather than to architecture) are settled here:

- **Q: How does the catalog interact with `@ConditionalOnProperty` predicates that today key on legacy `market.rfq.enabled` etc.?** A: §5 — the `LegacyFeatureAliasResolver` runs as an `EnvironmentPostProcessor`, projecting both directions (catalog→legacy for `@ConditionalOnProperty` predicates, legacy→catalog for `MarketFeatureSet` resolution). Bean conditional predicates remain unchanged.
- **Q: Where in the startup sequence does feature-catalog validation fire relative to the existing `MarketConfigValidator` checks (collar width, pool size, etc.)?** A: §4 — the feature-catalog validation runs as part of `MarketConfigValidator`'s existing batch, sharing its fail-fast and report-all-violations behaviour. Implementation note: `FeatureSetValidator` is a private collaborator of `MarketConfigValidator`, not a separate `@Component`.
