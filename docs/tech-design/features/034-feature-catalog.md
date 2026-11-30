# Feature Implementation Design: 034 — Venue Feature Catalog

> Source: [docs/system-design/features/034-feature-catalog/](../../system-design/features/034-feature-catalog/_index.md)
> ADR: [docs/system-design/system/decisions/017-feature-catalog.md](../../system-design/system/decisions/017-feature-catalog.md)
> Status: Design complete; phased implementation plan below.

---

## Summary

Realise the venue feature catalog (ADR 017) as Java types in `market-api` (annotation-free) plus Spring wiring in `market-app`. The catalog is a flat block of 13 enum-typed sets — `MarketProperties.FeaturesConfig` — bound at startup, validated by a fixed dependency-rule table, and published as an immutable `MarketFeatureSet` Spring bean. Consumers (`SessionHandler`, `FIXTranslator`, `MarketDataAcceptor`, `AdminFIXHandler`, the matching engine for pre-trade behaviours) take the bean by constructor injection.

Existing single-concern toggles (`market.rfq.enabled`, `market.drop-copy.enabled`, `market.market-data.incremental.enabled`, `market.admin.{fix,rest}.enabled`) keep their `@ConditionalOnProperty` predicates intact: a `LegacyFeatureAliasResolver` running as `EnvironmentPostProcessor` projects catalog→legacy at the bootstrap phase so the conditional predicates see consistent values regardless of whether the operator wrote the legacy key or the new catalog block. The reverse projection (legacy→catalog) populates `MarketFeatureSet` with deprecation-aliased entries.

This task lands the **framework**, the **retrofit** of existing toggles, and the **advance-declared** entries for tasks T-0025 through T-0035 — see ADR 017 §6 (scope-c).

---

## Affected Modules

| Module | Change type | Reason |
|--------|-------------|--------|
| `market-api` | New enums + records | 13 category enums, `FeatureStatus` (sealed), `FeatureCategory`, `MarketFeatureSet` record; all annotation-free |
| `market-app` | New `@Bean` wiring + properties + validator + `EnvironmentPostProcessor` + startup banner | `MarketProperties.FeaturesConfig`, `LegacyFeatureAliasResolver`, `FeatureSetValidator`, `FeatureCatalogConfiguration`, `FeatureCatalogStartupBanner`, baseline YAML resource |
| `market-session` | Inbound gate insertion + bean injection | `SessionHandler.onMessage` MsgType gate, `FIXTranslator.translateNewOrderSingle` `OrdType` / `TimeInForce` / `Side` / `PegPriceType` / `ExecInst` gates, `MarketDataRequestHandler.handle` MDUpdateType gate |
| `market-admin` | Inbound gate insertion | `AdminFIXHandler.onMessage` admin-MsgType gate (`MASS_ACTION` admin-only path); `AdminRestController` becomes `@ConditionalOnProperty` keyed on the alias (already the case for one of two REST entry sets) |
| `market-matching` | Conditional skips of pre-trade behaviour steps | Matching engine consults `MarketFeatureSet.supports(SELF_MATCH_PREVENTION)`, `WASH_TRADE_PREVENTION`, `PRICE_BAND` etc. before invoking the corresponding step. No new gating for order types — those are already filtered upstream by the session layer |
| `market-marketdata` | `@ConditionalOnProperty` keyed on `INCREMENTAL` (via alias) for the incremental-flush thread; outbound silence for `SECURITY_STATUS` etc. | Catalog drives bean existence and emission paths |
| `market-rfq` | `@ConditionalOnProperty` keyed on `RFQ` (via alias) for the RFQ acceptor | Catalog drives bean existence |
| `market-system-tests`, `market-perf-tests`, `market-container-tests`, topology test resources | YAML migration | Every test YAML imports `application-features-full.yml`; performed by a single Python script in `scripts/` |

No changes to `market-sequencer`, `market-transport`, `market-audit`. The catalog never reaches the wire; it is a venue-binding decision applied at the FIX boundary.

---

## Java Types — `market-api/src/main/java/com/soliscode/market/api/features/`

The package contains **only** annotation-free types. No Spring imports. No Jackson. No Lombok.

### Category enums (13)

Each enum has the same shape:

```java
package com.soliscode.market.api.features;

public enum OrderTypeFeature implements CatalogValue {
    LIMIT       (FeatureStatus.implemented()),
    MARKET      (FeatureStatus.implemented()),
    STOP        (FeatureStatus.implemented()),
    STOP_LIMIT  (FeatureStatus.implemented()),
    ICEBERG     (FeatureStatus.implemented()),
    PEGGED      (FeatureStatus.implemented()),
    MOO         (FeatureStatus.unimplemented("T-0025")),
    LOO         (FeatureStatus.unimplemented("T-0025")),
    MOC         (FeatureStatus.unimplemented("T-0025")),
    LOC         (FeatureStatus.unimplemented("T-0025")),
    TRAILING_STOP(FeatureStatus.unimplemented("T-0030")),
    DISCRETIONARY(FeatureStatus.unimplemented("T-0030")),
    OCO         (FeatureStatus.unimplemented("T-0030")),
    BRACKET     (FeatureStatus.unimplemented("T-0030"));

    private final FeatureStatus status;
    OrderTypeFeature(FeatureStatus status) { this.status = status; }
    @Override public FeatureStatus status() { return status; }
    @Override public FeatureCategory category() { return FeatureCategory.ORDER_TYPES; }
}
```

The same shape is applied verbatim to `TifFeature`, `SideFeature`, `PegTypeFeature`, `ExecInstFeature`, `MassOpFeature`, `QuoteFeature`, `CrossMultilegFeature`, `PostTradeFeature`, `MarketDataFeature`, `PreTradeFeature`, `SessionLayerFeature`, `AuxChannelFeature`. Constants and statuses are listed in [requirements.md §2](../../system-design/features/034-feature-catalog/requirements.md).

### `FeatureStatus` (sealed)

```java
public sealed interface FeatureStatus
        permits FeatureStatus.Implemented, FeatureStatus.Unimplemented {

    record Implemented() implements FeatureStatus { }
    record Unimplemented(String taskId) implements FeatureStatus {
        public Unimplemented {
            if (taskId == null || taskId.isBlank())
                throw new IllegalArgumentException("taskId required");
        }
    }

    static FeatureStatus implemented()              { return IMPLEMENTED; }
    static FeatureStatus unimplemented(String task) { return new Unimplemented(task); }

    Implemented IMPLEMENTED = new Implemented();
}
```

### `FeatureCategory`

```java
public enum FeatureCategory {
    ORDER_TYPES, TIME_IN_FORCE, SIDES, PEG_TYPES, EXEC_INST,
    MASS_OPERATIONS, QUOTE_MANAGEMENT, CROSS_AND_MULTILEG, POST_TRADE,
    MARKET_DATA, PRE_TRADE, SESSION_LAYER, AUXILIARY_CHANNELS;
}
```

### `CatalogValue` (marker)

```java
public interface CatalogValue {
    FeatureStatus status();
    FeatureCategory category();
    String name();   // Enum#name()
}
```

### `MarketFeatureSet`

```java
public record MarketFeatureSet(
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
        EnumSet<AuxChannelFeature>    auxChannels) {

    public MarketFeatureSet {
        // Defensive copy to enforce immutability of EnumSet contents
        orderTypes       = unmodifiableEnumSet(orderTypes,       OrderTypeFeature.class);
        timeInForce      = unmodifiableEnumSet(timeInForce,      TifFeature.class);
        // ... 11 more
    }

    public boolean supports(OrderTypeFeature v)  { return orderTypes.contains(v); }
    public boolean supports(TifFeature v)         { return timeInForce.contains(v); }
    public boolean supports(SideFeature v)        { return sides.contains(v); }
    public boolean supports(PegTypeFeature v)     { return pegTypes.contains(v); }
    public boolean supports(ExecInstFeature v)    { return execInst.contains(v); }
    public boolean supports(MassOpFeature v)      { return massOperations.contains(v); }
    public boolean supports(QuoteFeature v)       { return quoteManagement.contains(v); }
    public boolean supports(CrossMultilegFeature v){ return crossAndMultileg.contains(v); }
    public boolean supports(PostTradeFeature v)   { return postTrade.contains(v); }
    public boolean supports(MarketDataFeature v)  { return marketData.contains(v); }
    public boolean supports(PreTradeFeature v)    { return preTrade.contains(v); }
    public boolean supports(SessionLayerFeature v){ return sessionLayer.contains(v); }
    public boolean supports(AuxChannelFeature v)  { return auxChannels.contains(v); }
}
```

`EnumSet.contains` is a single bitmap-AND on the enum's ordinal-bit and is allocation-free. The 13 dedicated overloads give the compiler dispatch through the strongest static type — no `Enum<?>` casts at call sites.

### MsgType → CatalogValue maps (per enforcement module)

The MsgType→catalog dispatch tables live in the modules that own the FIX wire — **not** in `market-api`. `market-api` stays protocol-agnostic; FIX string literals (`"q"`, `"AB"`, etc.) belong to the protocol-bearing modules.

Two small tables, one per enforcement module:

- **`SessionMsgTypeFeatureMap`** in `market-session` (`com.soliscode.market.session.features`) — the business MsgTypes routed through the order-entry / market-data / RFQ / drop-copy ports.
- **`AdminMsgTypeFeatureMap`** in `market-admin` (`com.soliscode.market.admin.features`) — admin-FIX MsgTypes only.

The two maps share no entries (admin MsgTypes are never accepted on the business ports and vice versa), so duplication is none and the split keeps each module's gate self-contained.

```java
// market-session/src/main/java/com/soliscode/market/session/features/SessionMsgTypeFeatureMap.java
public final class SessionMsgTypeFeatureMap {
    private static final Map<String, CatalogValue> MAP = Map.ofEntries(
        Map.entry("q",  MassOpFeature.MASS_CANCEL),
        Map.entry("AF", MassOpFeature.MASS_STATUS),
        Map.entry("R",  QuoteFeature.RFQ),
        Map.entry("i",  QuoteFeature.MASS_QUOTE),
        Map.entry("a",  QuoteFeature.QUOTE_STATUS_REQUEST),
        Map.entry("s",  CrossMultilegFeature.CROSS),
        Map.entry("AB", CrossMultilegFeature.MULTILEG),
        Map.entry("c",  CrossMultilegFeature.SECURITY_DEFINITION_REQUEST),
        Map.entry("J",  PostTradeFeature.ALLOCATION),
        Map.entry("AK", PostTradeFeature.CONFIRMATION)
        // ... business MsgTypes only
    );
    public static CatalogValue lookup(String msgType) { return MAP.get(msgType); }
    private SessionMsgTypeFeatureMap() {}
}
```

```java
// market-admin/src/main/java/com/soliscode/market/admin/features/AdminMsgTypeFeatureMap.java
public final class AdminMsgTypeFeatureMap {
    private static final Map<String, CatalogValue> MAP = Map.ofEntries(
        Map.entry("CA", MassOpFeature.MASS_ACTION)
        // ... admin MsgTypes only
    );
    public static CatalogValue lookup(String msgType) { return MAP.get(msgType); }
    private AdminMsgTypeFeatureMap() {}
}
```

Both maps reference enum constants from `com.soliscode.market.api.features` (`market-api`) — that dependency is already in place for both modules. Neither map carries any annotation; they are plain static initialisers.

`NewOrderSingle (35=D)` and the FIX baseline session messages (Logon, Logout, Heartbeat, ResendRequest, etc.) are absent from both maps — they are gated at the *field* level inside `FIXTranslator`, not the MsgType level, or they are unconditionally accepted as part of the FIX 4.4 baseline.

---

## `market-app` Wiring

### `MarketProperties.FeaturesConfig`

Nested record under `MarketProperties`; **must carry `@ConstructorBinding`** per the project's known nested-record landmine (see [framework-patterns.md §1](../reference/framework-patterns.md), and the existing user-memory note `feedback_record_constructor_binding.md`).

```java
@ConfigurationProperties(prefix = "market")
public record MarketProperties(
        Topology topology,
        // ... existing nested records
        FeaturesConfig features
) {

    @ConstructorBinding
    public record FeaturesConfig(
            List<String> orderTypes,
            List<String> timeInForce,
            List<String> sides,
            List<String> pegTypes,
            List<String> execInst,
            List<String> massOperations,
            List<String> quoteManagement,
            List<String> crossAndMultileg,
            List<String> postTrade,
            List<String> marketData,
            List<String> preTrade,
            List<String> sessionLayer,
            List<String> auxiliaryChannels
    ) {
        public FeaturesConfig {
            orderTypes        = nullToEmpty(orderTypes);
            timeInForce       = nullToEmpty(timeInForce);
            // ... 11 more
        }
        private static List<String> nullToEmpty(List<String> in) {
            return in == null ? List.of() : List.copyOf(in);
        }
    }
}
```

> **Why `List<String>` and not `EnumSet<OrderTypeFeature>`?** Spring's `@ConfigurationProperties` binder *can* coerce a YAML list of strings to an `EnumSet`, but the coercion blows up the moment a YAML enum value is misspelled — the binder throws a `BindException` whose message is "Failed to bind properties under 'market.features.order-types': could not convert ..." with no list of valid values. By keeping the bound type as `List<String>` and converting to `EnumSet` inside the `FeatureCatalogConfiguration` bean, we get fully-typed validation errors that name the misspelled value and list the legal alternatives.

### `LegacyFeatureAliasResolver`

Runs as a Spring Boot `EnvironmentPostProcessor` registered via `META-INF/spring.factories`:

```java
public final class LegacyFeatureAliasResolver implements EnvironmentPostProcessor {
    @Override
    public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication app) {
        Map<String, Object> projected = new HashMap<>();
        // Project legacy → catalog (so MarketFeatureSet sees the legacy key's meaning)
        if (boolProperty(env, "market.rfq.enabled"))
            addToList(projected, "market.features.quote-management", "RFQ");
        if (boolProperty(env, "market.drop-copy.enabled"))
            addToList(projected, "market.features.auxiliary-channels", "DROP_COPY");
        if (boolProperty(env, "market.market-data.incremental.enabled")) {
            addToList(projected, "market.features.market-data", "INCREMENTAL");
            addToList(projected, "market.features.market-data", "SNAPSHOT"); // see Note A
        }
        if (boolProperty(env, "market.admin.fix.enabled"))
            addToList(projected, "market.features.auxiliary-channels", "ADMIN_FIX");
        if (boolProperty(env, "market.admin.rest.enabled"))
            addToList(projected, "market.features.auxiliary-channels", "ADMIN_REST");

        // Project catalog → legacy (so existing @ConditionalOnProperty predicates see consistent values)
        Set<String> qm = listProperty(env, "market.features.quote-management");
        if (qm.contains("RFQ"))                 projected.put("market.rfq.enabled", "true");
        Set<String> ax = listProperty(env, "market.features.auxiliary-channels");
        if (ax.contains("DROP_COPY"))           projected.put("market.drop-copy.enabled", "true");
        Set<String> md = listProperty(env, "market.features.market-data");
        if (md.contains("INCREMENTAL"))         projected.put("market.market-data.incremental.enabled", "true");
        if (ax.contains("ADMIN_FIX"))           projected.put("market.admin.fix.enabled", "true");
        if (ax.contains("ADMIN_REST"))          projected.put("market.admin.rest.enabled", "true");

        env.getPropertySources().addFirst(
            new MapPropertySource("featureCatalogProjection", projected));
    }
}
```

> **Note A — the `SNAPSHOT` implicit dependency.** The legacy `market.market-data.incremental.enabled` key implies both `INCREMENTAL` and `SNAPSHOT` (the legacy code path enabled both). Adding both at projection time prevents Rule D-14 from FATALing on an otherwise-correct legacy config. This is the *only* place `MarketConfigValidator` will see implicit dependencies (Rule R-08 forbids auto-adding missing dependencies elsewhere).
>
> **Note B — conflict detection runs in `MarketConfigValidator`, not the post-processor.** The post-processor merges legacy values into the catalog; it does *not* detect contradictions (legacy=true AND catalog explicitly empty). That is `MarketConfigValidator`'s job — it sees both the projected and the original sources and FATALs on disagreement per Rule R-07. Keeping the post-processor side-effect-free (no logging, no exit) matches Spring Boot's contract for `EnvironmentPostProcessor`s.

`META-INF/spring.factories`:

```
org.springframework.boot.env.EnvironmentPostProcessor=\
    com.soliscode.market.app.config.LegacyFeatureAliasResolver
```

### `FeatureSetValidator`

A plain Java class (no Spring annotations); collaborator of `MarketConfigValidator`. Holds the §4 dependency-rule table:

```java
public final class FeatureSetValidator {

    public List<String> validate(MarketFeatureSet set) {
        List<String> violations = new ArrayList<>();
        // D-01
        if (set.supports(OrderTypeFeature.STOP_LIMIT) && !set.supports(OrderTypeFeature.STOP))
            violations.add("D-01: STOP_LIMIT requires STOP. Add STOP to market.features.order-types.");
        // D-02
        if (set.supports(TifFeature.GTD) && !set.supports(OrderTypeFeature.LIMIT))
            violations.add("D-02: GTD requires LIMIT. Add LIMIT to market.features.order-types.");
        // ... D-03..D-24
        return violations;
    }
}
```

`MarketConfigValidator` invokes the validator and merges the returned violations into its existing batch (collar-width, pool-size, reference-price-path, etc.). Failure mode is unchanged — every violation is reported and the process exits.

### `FeatureCatalogConfiguration`

```java
@Configuration
public class FeatureCatalogConfiguration {

    @Bean
    public MarketFeatureSet marketFeatureSet(MarketProperties props) {
        FeaturesConfig f = props.features() == null ? FeaturesConfig.empty() : props.features();
        return new MarketFeatureSet(
            parseSet(f.orderTypes(),         OrderTypeFeature.class,     ORDER_TYPES),
            parseSet(f.timeInForce(),        TifFeature.class,           TIME_IN_FORCE),
            parseSet(f.sides(),              SideFeature.class,          SIDES),
            parseSet(f.pegTypes(),           PegTypeFeature.class,       PEG_TYPES),
            parseSet(f.execInst(),           ExecInstFeature.class,      EXEC_INST),
            parseSet(f.massOperations(),     MassOpFeature.class,        MASS_OPERATIONS),
            parseSet(f.quoteManagement(),    QuoteFeature.class,         QUOTE_MANAGEMENT),
            parseSet(f.crossAndMultileg(),   CrossMultilegFeature.class, CROSS_AND_MULTILEG),
            parseSet(f.postTrade(),          PostTradeFeature.class,     POST_TRADE),
            parseSet(f.marketData(),         MarketDataFeature.class,    MARKET_DATA),
            parseSet(f.preTrade(),           PreTradeFeature.class,      PRE_TRADE),
            parseSet(f.sessionLayer(),       SessionLayerFeature.class,  SESSION_LAYER),
            parseSet(f.auxiliaryChannels(),  AuxChannelFeature.class,    AUXILIARY_CHANNELS));
    }

    @Bean
    public FeatureSetValidator featureSetValidator() {
        return new FeatureSetValidator();
    }

    @Bean
    public FeatureCatalogStartupBanner featureCatalogStartupBanner(MarketFeatureSet set) {
        return new FeatureCatalogStartupBanner(set);
    }

    private static <E extends Enum<E>> EnumSet<E> parseSet(
            List<String> raw, Class<E> type, FeatureCategory cat) {
        EnumSet<E> out = EnumSet.noneOf(type);
        for (String s : raw) {
            try {
                out.add(Enum.valueOf(type, s));
            } catch (IllegalArgumentException ex) {
                throw new IllegalStateException(
                    "Unknown value '" + s + "' for market.features." + cat.name().toLowerCase()
                    + "; legal values: " + Arrays.toString(type.getEnumConstants()));
            }
        }
        return out;
    }
}
```

### `FeatureCatalogStartupBanner`

```java
public final class FeatureCatalogStartupBanner {
    private static final Logger LOG = LoggerFactory.getLogger(FeatureCatalogStartupBanner.class);

    public FeatureCatalogStartupBanner(MarketFeatureSet set) {
        emit(FeatureCategory.ORDER_TYPES,        set.orderTypes());
        emit(FeatureCategory.TIME_IN_FORCE,      set.timeInForce());
        emit(FeatureCategory.SIDES,              set.sides());
        // ... one line per category
    }

    private void emit(FeatureCategory cat, EnumSet<?> values) {
        List<String> sorted = values.stream().map(e -> ((Enum<?>) e).name()).sorted().toList();
        LOG.info("FEATURE_CATALOG {}: {}", cat.name().toLowerCase(Locale.ROOT), sorted);
    }
}
```

The banner runs once at construction (eager singleton); it does not log on bean refresh. Output is the AC-7 contract.

### `MarketConfigValidator` — additions

Existing class; new collaborator + new batch entries. After binding `MarketProperties`, validator pseudo-code:

```java
List<String> errors = new ArrayList<>();
// existing checks: collar, pool size, reference-price path, etc.
errors.addAll(featureSetValidator.validate(marketFeatureSet));
errors.addAll(detectLegacyAliasContradictions(env, marketProperties));
if (!errors.isEmpty()) throw new FatalConfigException(String.join("\n", errors));

// Unimplemented-feature WARN pass — non-fatal
warnUnimplemented(marketFeatureSet);
```

`detectLegacyAliasContradictions` reads both the original legacy keys (from `Environment` excluding the alias-projection `PropertySource`) and the resolved `marketFeatureSet` to surface R-07 conflicts (`market.rfq.enabled=true` while `market.features.quote-management` is explicitly `[]` — i.e. present, empty, and non-projected).

`warnUnimplemented` walks all 13 `EnumSet`s, filters values whose `status()` is `Unimplemented`, and logs at WARN level: `"Feature {CAT}.{VALUE} is enabled in config but not yet implemented ({TASK_ID}); requests will be rejected with {RejectCode}."`

---

## Inbound Gate Insertion

### Gate 1 — `SessionHandler.onMessage` (MsgType gate)

```java
@Override
public void fromApp(Message msg, SessionID sid) throws ... {
    String msgType = msg.getHeader().getString(MsgType.FIELD);
    CatalogValue gated = SessionMsgTypeFeatureMap.lookup(msgType);
    if (gated != null && !featureSet.supports(gated)) {
        sendBusinessReject(msg, BusinessRejectReason.UNSUPPORTED_MESSAGE_TYPE,
            featureRejectText(gated));
        return;
    }
    // existing dispatch
}
```

`featureRejectText(CatalogValue v)` is a static helper:

```java
public static String featureRejectText(CatalogValue v) {
    return switch (v.status()) {
        case FeatureStatus.Implemented i ->
            "Feature " + v.category().name() + "." + v.name() + " is not enabled at this venue";
        case FeatureStatus.Unimplemented u ->
            "Feature " + v.category().name() + "." + v.name()
            + " is not yet implemented (" + u.taskId() + "); requests will be rejected";
    };
}
```

The same helper is used by all four gates so the `Text (58)` vocabulary is uniform.

### Gate 2 — `FIXTranslator.translateNewOrderSingle`

In order: `OrdType`, `TimeInForce`, `Side`, `PegPriceType` (only if `OrdType=PEGGED`), `ExecInst`. Each gate either accepts or returns a `RejectingTranslation` with the canonical reason code (`OrdRejReason=11/8/99`) and the `Text (58)` from `featureRejectText`.

```java
TranslationResult translateNewOrderSingle(NewOrderSingle in, OrderContext ctx) {
    OrderTypeFeature ot = mapOrdType(in.getOrdType());
    if (ot == null || !featureSet.supports(ot))
        return rejectExecutionReport(OrdRejReason.UNSUPPORTED_ORDER_CHARACTERISTIC,
            ot != null ? featureRejectText(ot)
                       : "Unsupported OrdType value");

    TifFeature tif = mapTimeInForce(in.getTimeInForce());
    if (tif != null && !featureSet.supports(tif))
        return rejectExecutionReport(OrdRejReason.UNKNOWN_OR_INVALID_TIF, featureRejectText(tif));

    SideFeature side = mapSide(in.getSide());
    if (side == null || !featureSet.supports(side))
        return rejectExecutionReport(OrdRejReason.OTHER,
            side != null ? featureRejectText(side)
                         : "Unsupported Side value");

    if (ot == OrderTypeFeature.PEGGED) {
        PegTypeFeature peg = mapPegType(in.getPegPriceType());
        if (peg == null || !featureSet.supports(peg))
            return rejectExecutionReport(OrdRejReason.UNSUPPORTED_ORDER_CHARACTERISTIC,
                peg != null ? featureRejectText(peg)
                            : "Unsupported PegPriceType value");
    }

    for (ExecInstFeature flag : parseExecInstFlags(in.getExecInst())) {
        if (!featureSet.supports(flag))
            return rejectExecutionReport(OrdRejReason.UNSUPPORTED_ORDER_CHARACTERISTIC,
                featureRejectText(flag));
    }

    // existing translation
}
```

The map functions (`mapOrdType` etc.) translate the FIX wire value to a catalog enum or `null` for an unrecognised value; an unrecognised value is also rejected (with a generic message per the existing convention) — the catalog gate is *additive* to the existing parser, not a replacement.

### Gate 3 — `MarketDataRequestHandler.handle`

```java
void handle(MarketDataRequest req) {
    MDUpdateType type = req.getMDUpdateType();
    MarketDataFeature gated = (type == MDUpdateType.INCREMENTAL_REFRESH)
        ? MarketDataFeature.INCREMENTAL
        : MarketDataFeature.SNAPSHOT;
    if (!featureSet.supports(gated)) {
        sendMarketDataRequestReject(req, MDReqRejReason.OTHER, featureRejectText(gated));
        return;
    }
    // existing handling
}
```

### Gate 4 — `AdminFIXHandler.onMessage`

Mirror of Gate 1, scoped to admin MsgTypes. Uses `AdminMsgTypeFeatureMap` (in `market-admin`) for the lookup. Failures use `BusinessMessageReject` `BusinessRejectReason=3`.

---

## Pre-Trade Behaviour Skips (matching engine)

The matching engine consults `featureSet.supports(...)` on engine startup (the set is immutable; one read at engine construction is sufficient — the result becomes a `final boolean`):

```java
public InstrumentProcessor(MarketFeatureSet features, ...) {
    this.smpEnabled       = features.supports(PreTradeFeature.SELF_MATCH_PREVENTION);
    this.washEnabled      = features.supports(PreTradeFeature.WASH_TRADE_PREVENTION);
    this.priceBandEnabled = features.supports(PreTradeFeature.PRICE_BAND);
    // ...
}
```

In the hot path:

```java
if (smpEnabled) checkSelfMatch(aggressor, resting);
```

A skipped step is silent (Rule R-06). No participant-visible reject is emitted; no metric is incremented.

> **v2 watch-item — these cached booleans are the dynamic-toggle refresh points.** ADR 017 reserves the right for v2 to expose `ConfigKey<Boolean>` for the structurally-stable subset of `pre-trade.*` (`SELF_MATCH_PREVENTION`, `WASH_TRADE_PREVENTION`, `PRICE_BAND`, `POSITION_LIMITS`, `DAILY_VOLUME_LIMITS`, `OPEN_EXPOSURE_LIMITS`, `RATE_LIMITING`, `DUPLICATE_CLORDID_CHECK`). When that lands, every `final boolean` cached at `InstrumentProcessor` construction must become a `volatile boolean` (or an `AtomicBoolean`) updated by a `SystemConfigService` listener firing on the command-drain thread. The v2 implementation should: (a) drop `final` from these fields in `InstrumentProcessor`; (b) register a listener per cached key that writes the new value into the field; (c) ensure the writer thread is the same command-drain thread the matching engine reads on, so the read is naturally lock-free. Searching for `featureSet.supports(PreTradeFeature.` gives the complete list of refresh points — they are intentionally co-located here so a future `grep` finds them all.
>
> Structurally invasive features (`MULTILEG`, `RFS`, `ADMIN_FIX`, `INCREMENTAL` flush-thread, the RFQ acceptor) remain restart-only. They consult `MarketFeatureSet` once at bean construction or `@ConditionalOnProperty` evaluation, and there is no v2 plan to make them mutable in place.

---

## `application-features-full.yml`

`market-app/src/main/resources/application-features-full.yml`:

```yaml
market:
  features:
    order-types:        [LIMIT, MARKET, STOP, STOP_LIMIT, ICEBERG, PEGGED]
    time-in-force:      [DAY, GTC, IOC, FOK, GTD]
    sides:              [BUY, SELL]
    peg-types:          [PRIMARY, MIDPOINT, MARKET, BID_ASK]
    exec-inst:          []                          # all values UNIMPLEMENTED today
    mass-operations:    []
    quote-management:   [RFQ]
    cross-and-multileg: []
    post-trade:         []
    market-data:        [SNAPSHOT, INCREMENTAL]
    pre-trade:          [SELF_MATCH_PREVENTION, PRICE_BAND, POSITION_LIMITS,
                         DAILY_VOLUME_LIMITS, OPEN_EXPOSURE_LIMITS, RATE_LIMITING,
                         DUPLICATE_CLORDID_CHECK]
    session-layer:      [RESEND_REQUEST, CANCEL_ON_DISCONNECT, MULTI_SESSION_PER_FIRM, OE_DIALECT_NEGOTIATION]
    auxiliary-channels: [DROP_COPY, ADMIN_FIX, ADMIN_REST]
```

The file enumerates every value whose `FeatureStatus` is `Implemented` and no `Unimplemented` value. AC-15 verifies that booting from this file alone succeeds; AC-16 verifies that every existing test YAML imports this file.

---

## Test-YAML Migration Script

`scripts/migrate-test-yamls-to-features-full.py` (Python 3.10+; idempotent):

```text
WALK    market-system-tests/, market-perf-tests/, market-container-tests/, topology test resources
SKIP    application-features-full.yml itself; non-test YAMLs; YAMLs already importing features-full
FOR EACH test YAML:
    PARSE existing spring.config.import (if present) preserving order
    APPEND 'classpath:application-features-full.yml' (so test overrides win — see Note C)
    WRITE back; record diff
EMIT    one-line summary per file modified
```

> **Note C — `spring.config.import` ordering.** Spring's contract is that imports declared in the importing file are merged *under* the importing file's keys (importing wins on conflict). This is the desired semantics: tests that override `market.features.order-types: [LIMIT]` win over the baseline's `[LIMIT, MARKET, STOP, STOP_LIMIT, ICEBERG, PEGGED]`.

Migration is committed as one large diff (a single PR), reviewable per-file via `git log --stat`. The script is committed alongside; future test additions run it locally to scaffold their YAML.

---

## Implementation Phases

### Phase 1 — Core types, baseline binding, no gates yet

**Scope:**
- 13 enums, `FeatureStatus`, `FeatureCategory`, `CatalogValue`, `MarketFeatureSet` in `market-api`.
- `MarketProperties.FeaturesConfig` (with `@ConstructorBinding`) in `market-app`.
- `FeatureCatalogConfiguration` producing the `MarketFeatureSet` bean.
- `FeatureSetValidator` with the §4 dependency-rule table; integration into `MarketConfigValidator`.
- `FeatureCatalogStartupBanner`.
- `application-features-full.yml`.
- Unit tests: enum `FeatureStatus` shape; `MarketFeatureSet` immutability; `FeatureSetValidator` against every D-NN positive and negative case; `parseSet` error message naming legal values; banner output.

**Non-scope:** `LegacyFeatureAliasResolver`, gate insertion, retrofit, test-YAML migration.

**Risk:** low. Pure data types + Spring binding. The biggest risk is misspelt `@ConstructorBinding` placement — covered by `feedback_record_constructor_binding.md` memory note.

**Footprint:** ~25 new files, ~1200 lines production, ~600 lines tests.

### Phase 2 — `LegacyFeatureAliasResolver` + gate insertion

**Scope:**
- `LegacyFeatureAliasResolver` and its `META-INF/spring.factories` registration.
- `SessionMsgTypeFeatureMap` in `market-session`; `AdminMsgTypeFeatureMap` in `market-admin`.
- Gate insertion at `SessionHandler.onMessage`, `FIXTranslator.translateNewOrderSingle`, `MarketDataRequestHandler.handle`, `AdminFIXHandler.onMessage`.
- `featureRejectText` helper in `market-session`.
- `MarketConfigValidator.detectLegacyAliasContradictions` and `warnUnimplemented`.
- Pre-trade behaviour skip wiring in `InstrumentProcessor`.
- Unit tests for each gate (positive: enabled feature passes; negative: disabled feature emits the canonical reject with the correct `Text (58)`).
- Integration test on Topology A: full lifecycle with a fully-restricted venue YAML (AC-1).

**Non-scope:** test-YAML migration (every existing test runs without a catalog block today; the validator allows an absent block by treating every category as empty — once gates are in, *every* test breaks because nothing is enabled). The migration must run as part of Phase 2's commit, not a separate phase. Phase 2's commit is the structurally-disruptive one.

**Risk:** high. This phase migrates every existing test YAML. The phase boundary deliberately groups the gate-and-migration changes together because either alone leaves the system red.

**Mitigation:** `scripts/migrate-test-yamls-to-features-full.py` is committed and runnable *before* the gate code is added to verify the migration is safe (the YAMLs still parse and run with the existing un-gated code). Then the gates land as a follow-up commit. CI gating ensures both halves go in together.

**Footprint:** ~15 new files, ~30 modified files, ~1500 lines production, ~1500 lines tests, ~100 modified test YAMLs.

### Phase 3 — Future-task entries declared, system tests for unimplemented + contradiction paths

**Scope:**
- (Already declared in Phase 1's enums; Phase 3 verifies behaviour.)
- System test: contradictory-config rejection (`MASS_QUOTE` without `RFQ`, `INCREMENTAL` without `SNAPSHOT`, etc.) — AC-2, AC-3, AC-14.
- System test: enabling an `UNIMPLEMENTED` feature emits the WARN and rejects inbound at the gate — AC-4.
- System test: legacy-alias contradiction is FATAL — AC-6.
- System test: legacy alias resolves cleanly — AC-5.
- System test: startup banner format — AC-7.
- BOARD reconciliation: T-0025 through T-0035 promoted from `## Blocked` to `## Planned`.

**Non-scope:** any individual feature implementation (T-0025 et al.).

**Risk:** low. Verification phase.

**Footprint:** ~6 system tests, ~600 lines tests.

---

## Failure Modes and Test Coverage

| Failure mode | Detected by | Reported as |
|--------------|-------------|-------------|
| Misspelt enum value in YAML | `parseSet` in `FeatureCatalogConfiguration` | `IllegalStateException` at startup naming the misspelt value and listing legal values |
| Dependency rule violation (D-01..D-24) | `FeatureSetValidator` | FATAL with rule ID and remediation in `MarketConfigValidator` batch |
| Legacy key + explicit empty catalog (R-07 conflict) | `MarketConfigValidator.detectLegacyAliasContradictions` | FATAL naming the legacy key and the remediation |
| Unimplemented feature enabled in config | `MarketConfigValidator.warnUnimplemented` | WARN at startup; runtime rejection at the gate |
| Disabled-feature inbound message | The relevant gate | Canonical FIX 4.4 reject with the uniform `Text (58)` |
| Wire-format MsgType not in `SessionMsgTypeFeatureMap` / `AdminMsgTypeFeatureMap` and not a baseline FIX 4.4 message | `SessionHandler.onMessage` / `AdminFIXHandler.onMessage` (existing path) | `BusinessMessageReject BusinessRejectReason=3` (existing behaviour, not specific to the catalog) |

## Open Items

None. Every design question raised during the system-design milestone is answered in [requirements.md](../../system-design/features/034-feature-catalog/requirements.md) and [ADR 017](../../system-design/system/decisions/017-feature-catalog.md).

The five points the user flagged for review at the system-design milestone (category naming, `OrdRejReason=99` for `Side`, `PEGGED ⇒ peg-types`, MD-request rejection code, `CANCEL_ON_DISCONNECT` venue capability vs per-session opt-in) are noted here as "settled at design review" and not re-litigated in implementation.
