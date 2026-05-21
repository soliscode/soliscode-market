# AL-11 Dive: market-app.md SessionConfiguration Wiring Gap

> Date: 2026-03-20
> Source: docs/tech-design/synthesis.md (2026-03-19 second pass)
> Severity: Tier 1 — Must Fix Before Implementation

---

## 1. Issue Statement

The `SessionConfiguration` class in `docs/tech-design/modules/market-app.md §4.3` is the Spring
`@Configuration` class responsible for wiring every session-layer bean. The synthesis flagged that
`preTradeValidator()` constructed `PreTradeValidator` with only 4 of its 17 required dependencies,
meaning the application could not compile.

---

## 2. Current State (as of 2026-03-20 re-read)

The document has been **partially updated** since the synthesis:

- **Fixed:** `preTradeValidator()` @Bean now correctly declares all 17 parameters with their full
  types. This method would compile correctly if its dependencies were available as beans.

- **Still open:** Thirteen of those 17 required dependencies have **no @Bean factory method**
  anywhere in `market-app.md`. Without these factory methods, Spring cannot construct the
  application context and the process will fail at startup with
  `NoSuchBeanDefinitionException`.

- **Additionally open:** The `MarketAcceptor` @Bean factory is misspecified. It passes only
  `port`, `sessions`, `matchingTransport`, `orderContextStore`, and `recoveryHealth::isUp`.
  The authoritative constructor in `market-session.md §5.1` requires 13 arguments.

- **Additionally open:** ~9 other session-layer beans have no factory method at all, including
  beans that are not direct PreTradeValidator dependencies but are required by `MarketAcceptor`
  and `SessionHandler`.

---

## 3. Detailed Gap Inventory

### 3.1 PreTradeValidator Dependencies — Missing @Bean Factories

The following 13 parameters in `preTradeValidator()` have no corresponding @Bean in `SessionConfiguration`:

| Bean type | Origin | Notes |
|-----------|--------|-------|
| `InstrumentRegistry` | Feature 001/004 | Maps FIX Symbol → instrumentId + per-instrument config |
| `SessionTradingStateCache` | Feature 016 | ConcurrentHashMap tracking per-instrument phase/circuit-breaker; set by TradingScheduler |
| `ParticipantRegistry` | Feature 005 | Maps SenderCompID/TargetCompID → firmId + session metadata |
| `FirmRegistry` | Feature 017 | Maps firmId → firm metadata; populated by FirmConfigLoader |
| `OpenOrderTracker` | Feature 004 | Per-session open order count tracking for Rule R-2 |
| `FirmOpenOrderTracker` | Features 004/018 | Per-firm aggregate open exposure tracking for Rule N-2F |
| `PositionStore` | Feature 018 | Per-(accountId, instrumentId) cumulative fill quantities |
| `DailyVolumeStore` | Feature 018 | Per-(accountId, instrumentId) daily fill quantities; reset at market open |
| `ShortSaleStateCache` | Feature 004 | SSR locate state cache for Rules SS-1/SS-2 |
| `ActiveRfqSet` | Feature 011 | Set of active RFQ instrument IDs checked by Rule WT-1 |
| `KillSwitchRegistry` | Feature 020 | Thread-safe blocked-sessions/firms/accounts set; empty on startup with WARN |
| `ParticipantSuspensionRegistry` | Feature 021 | CopyOnWriteArraySet of suspended SenderCompIDs |
| `RateLimitChecker` | Feature 027 | Orchestrates session bucket + firm bucket + OTR; wraps FirmTokenBucketRegistry |

### 3.2 MarketAcceptor @Bean — Constructor Mismatch

Current `market-app.md §4.3` constructs `MarketAcceptor` as:

```java
return new MarketAcceptor(
    props.orderEntry().port(),
    props.sessions(),
    matchingTransport,
    orderContextStore,
    recoveryHealth::isUp);
```

The authoritative constructor in `market-session.md §5.1` is:

```java
public MarketAcceptor(
    ParticipantRegistry participantRegistry,
    InstrumentRegistry instrumentRegistry,
    OrderContextStore orderContextStore,
    SessionDispatcher sessionDispatcher,
    Transport<RfqCommand, RfqEvent> rfqTransport,
    MarketStateManager marketStateManager,
    LastTradePriceCache lastTradePriceCache,
    BestPriceCache bestPriceCache,
    GtdExpiryMonitor gtdExpiryMonitor,
    PendingCancelAllRegistry pendingCancelAllRegistry,
    DropCopyDispatcher dropCopyDispatcher,
    ExecIdGenerator execIdGenerator,
    SessionSettings sessionSettings
)
```

Eight of these are absent from the existing factory. `recoveryHealth::isUp` (the gate function) and
`port`/`sessions` (used for QFJ config) are present in the actual class but not shown in its formal
constructor signature in §5.1, suggesting the market-session.md constructor listing itself omits
session-settings parameters that are injected via QFJ's `SessionSettings` object.

### 3.3 Other Session Beans with No @Bean Factory

The following session-layer classes appear in `market-session.md §2` Package Structure but have
no @Bean factory in any Configuration class in `market-app.md`:

| Bean type | Used by |
|-----------|---------|
| `FirmConfigLoader` | Populates `FirmRegistry` and `ParticipantRegistry`; called at startup |
| `AccountRegistry` | Used by FIXTranslator to map FIX Account → accountId |
| `PendingCancelAllRegistry` | Used by MarketAcceptor for CoD gate; also by CancelOnDisconnectHandler |
| `ExecIdGenerator` | Used by ExecutionReportBuilder for FIX ExecID (tag 17) |
| `TradeReportIdGenerator` | Used by TradeCaptureReportBuilder for FIX TradeReportID (tag 571) |
| `DuplicateEventFilter` | Used by ExecutionReportBuilder; primed by EventLogCatchUpReader |
| `DropCopyDispatcher` | Used by MarketAcceptor (drop-copy session registration) and SessionHandler |
| `TradeCaptureReportBuilder` | Used by SessionHandler to construct FIX MsgType=AE |
| `QuiescenceMonitor` | Required by planned-shutdown flows |
| `KillSwitchNotifier` | Sends FIX TradingSessionStatus on kill switch activate/release |
| `SessionAdminCommandHandler` | Admin command listener for session-layer admin types |
| `FirmTokenBucketRegistry` | Dependency of RateLimitChecker |
| `MessageWeightTable` | Dependency of RateLimitChecker |
| `LimitResolver` (Feature 018) | Dependency of PreTradeValidator for Rules N-1 through N-4 |
| `AccountRiskConfigRegistry` (Feature 018) | Dependency of LimitResolver for per-account overrides |
| `RiskAccumulatorPersister` (Feature 018) | Background JDBC flush thread for risk accumulator state |

---

## 4. How Similar Systems Handle This

### Pattern: Configuration Class Decomposition

Large Spring Boot applications with many beans in one domain avoid monolithic `@Configuration`
classes. The standard pattern is to group beans by **concern cohesion** and use `@Import` to pull
sub-configurations into the parent.

Examples from production trading system architectures:

- **QuickFIX/J reference implementations** separate session infrastructure (`AcceptorConfig`),
  business logic wiring (`OrderHandlerConfig`), and persistence (`StoreConfig`).
- **Spring Batch** uses `BatchInfrastructureConfiguration` + `SimpleBatchConfiguration` +
  user-defined `JobConfig` classes to keep infrastructure beans separate from job beans.
- **Axon Framework** uses `AxonAutoConfiguration` at the top level but breaks into
  `EventStorageConfiguration`, `CommandBusConfiguration`, and `QueryBusConfiguration`
  sub-configs, each owned by a distinct concern.

The principle in all cases is: group beans whose construction depends on the same subset of
inputs, and whose lifecycle is coupled. This makes each configuration class independently
testable and keeps the line count manageable.

### Pattern: Registry-Then-Domain Ordering

A second common pattern in systems with session-level validation (FIX gateways, OEMS, broker
middleware) is to instantiate registries (static read-only maps loaded from config at startup)
before domain objects, and to explicitly model the initialization order via `@DependsOn` or
constructor injection chains. This ensures:
1. Registries fail fast on bad config before any transport or validator is built.
2. Validators receive fully populated registries, not partially initialized ones.

### Pattern: PreTrade as Its Own Configuration

In systems with complex pre-trade validation (e.g., SS&C Eze, TradingTechnologies XTrader
risk configurations), the risk accumulator stores, limit resolvers, and position stores are
typically in a dedicated `RiskConfiguration` class. This isolates Feature 018 additions from
general session infrastructure changes, and makes it easy to disable the whole block
conditionally (e.g., a `market.risk.enabled` flag).

---

## 5. Root Cause

The `SessionConfiguration` in `market-app.md` was initially written when the session layer had
far fewer dependencies (~8 classes). Features 008, 014, 016, 017, 018, 020, 021, and 027 each
added new session-layer classes (documented in `market-session.md`) but the corresponding
`market-app.md` @Bean factories were not updated in parallel. The synthesis identified this lag
as AL-11. The partial fix (updating the `preTradeValidator()` method signature) was applied
after the synthesis but the missing factory methods were not added.

---

## 6. Recommended Fix

### Option A: Expand SessionConfiguration (Simplest)

Add all missing @Bean methods directly to the existing `SessionConfiguration` class. This is
the smallest textual change but results in a class with ~35 @Bean methods — unwieldy but
functional.

**Verdict:** Acceptable for now (design-phase document), but risks being hard to navigate.

### Option B: Decompose into Sub-Configurations (Recommended)

Split `SessionConfiguration` into cohesion-aligned sub-configurations. Each remains in
`market-app`. The split proposed is:

| New class | Beans owned |
|-----------|-------------|
| `SessionRegistryConfiguration` | `InstrumentRegistry`, `AccountRegistry`, `ParticipantRegistry`, `FirmRegistry`, `FirmConfigLoader` |
| `PreTradeConfiguration` | `OpenOrderTracker`, `FirmOpenOrderTracker`, `LimitResolver`, `AccountRiskConfigRegistry`, `PositionStore`, `FirmPositionStore`, `DailyVolumeStore`, `FirmDailyVolumeStore`, `ShortSaleStateCache`, `ActiveRfqSet`, `PreTradeValidator`, `RiskAccumulatorPersister` |
| `RateLimitConfiguration` | `FirmTokenBucketRegistry`, `MessageWeightTable`, `RateLimitChecker` |
| `DropCopyConfiguration` | `DropCopyDispatcher`, `TradeCaptureReportBuilder`, `TradeReportIdGenerator` |
| `SessionConfiguration` (retained) | `MarketAcceptor`, `OrderContextStore`, `FIXTranslator`, `ExecutionReportBuilder`, `ExecIdGenerator`, `DuplicateEventFilter`, `PendingCancelAllRegistry`, `SessionDispatcher`, `GtdExpiryMonitor`, `KillSwitchRegistry`, `KillSwitchNotifier`, `ParticipantSuspensionRegistry`, `SessionAdminCommandHandler`, `QuiescenceMonitor`, `LastTradePriceCache`, `BestPriceCache`, `MarketStateManager` |

`SessionConfiguration` would `@Import` the four sub-configurations (or Spring's dependency
injection would resolve them automatically as long as all are component-scanned).

**`MarketAcceptor` @Bean correction:**

```java
@Bean
public MarketAcceptor marketAcceptor(
        MarketProperties props,
        ParticipantRegistry participantRegistry,
        InstrumentRegistry instrumentRegistry,
        OrderContextStore orderContextStore,
        SessionDispatcher sessionDispatcher,
        Transport<RfqCommand, RfqEvent> rfqTransport,
        MarketStateManager marketStateManager,
        LastTradePriceCache lastTradePriceCache,
        BestPriceCache bestPriceCache,
        GtdExpiryMonitor gtdExpiryMonitor,
        PendingCancelAllRegistry pendingCancelAllRegistry,
        DropCopyDispatcher dropCopyDispatcher,
        ExecIdGenerator execIdGenerator,
        RecoveryHealthIndicator recoveryHealth) {
    SessionSettings sessionSettings = buildSessionSettings(props);
    return new MarketAcceptor(
        participantRegistry, instrumentRegistry, orderContextStore,
        sessionDispatcher, rfqTransport, marketStateManager,
        lastTradePriceCache, bestPriceCache, gtdExpiryMonitor,
        pendingCancelAllRegistry, dropCopyDispatcher, execIdGenerator,
        sessionSettings, recoveryHealth::isUp);
}
```

### Option C: Defer to Implementation (Not Recommended)

Leave the gap in the design document and resolve it during coding. **Not recommended** because
the gap is large enough (35+ missing or wrong beans) that a developer would have to re-derive
all the constructor signatures from the module design rather than from the app wiring document.
The whole point of `market-app.md` is to be the definitive wiring reference.

---

## 7. Specific Changes Required in market-app.md

### 7.1 Update §2 Configuration Class Inventory

Add four new rows to the class inventory table:
- `SessionRegistryConfiguration` — `@Configuration` — Always — Wires `InstrumentRegistry`, `AccountRegistry`, `ParticipantRegistry`, `FirmRegistry`, `FirmConfigLoader`
- `PreTradeConfiguration` — `@Configuration` — Always — Wires all Feature 018 risk stores, `LimitResolver`, `AccountRiskConfigRegistry`, `PreTradeValidator`
- `RateLimitConfiguration` — `@Configuration` `@ConditionalOnProperty(name = "market.rate-limit.enabled", havingValue = "true")` — Rate limiting enabled — Wires `FirmTokenBucketRegistry`, `MessageWeightTable`, `RateLimitChecker`
- `DropCopyConfiguration` — `@Configuration` `@ConditionalOnProperty(name = "market.drop-copy.enabled", havingValue = "true")` — Drop copy enabled — Wires `DropCopyDispatcher`, `TradeCaptureReportBuilder`, `TradeReportIdGenerator`

### 7.2 Add §4.3a SessionRegistryConfiguration

```java
@Configuration
public class SessionRegistryConfiguration {

    @Bean
    public InstrumentRegistry instrumentRegistry(MarketProperties props) {
        var registry = new InstrumentRegistry();
        for (var cfg : props.instruments()) {
            registry.register(cfg.id(), cfg.symbol(), cfg.tickSize(),
                cfg.minPrice(), cfg.maxPrice(), cfg.minQty(), cfg.maxQty(),
                cfg.lotSize(), cfg.priceBand(), cfg.minDisplayQty(), cfg.shard());
        }
        return registry;
    }

    @Bean
    public AccountRegistry accountRegistry(MarketProperties props) {
        var registry = new AccountRegistry();
        // Accounts registered dynamically on first use; no startup seeding required.
        return registry;
    }

    @Bean
    public FirmConfigLoader firmConfigLoader(MarketProperties props) {
        // Selects JDBC or YAML source based on market.config.source
        return switch (props.config().source()) {
            case JDBC -> new JdbcFirmConfigLoader(/* DataSource injected if JDBC enabled */);
            case YAML -> new YamlFirmConfigLoader(props);
        };
    }

    @Bean
    public FirmRegistry firmRegistry(FirmConfigLoader firmConfigLoader) {
        return firmConfigLoader.loadFirmRegistry();
    }

    @Bean
    public ParticipantRegistry participantRegistry(
            MarketProperties props,
            FirmConfigLoader firmConfigLoader) {
        return firmConfigLoader.loadParticipantRegistry(props.sessions().list());
    }
}
```

### 7.3 Add §4.3b PreTradeConfiguration

```java
@Configuration
public class PreTradeConfiguration {

    @Bean
    public OpenOrderTracker openOrderTracker() {
        return new OpenOrderTracker();
    }

    @Bean
    public FirmOpenOrderTracker firmOpenOrderTracker() {
        return new FirmOpenOrderTracker();
    }

    @Bean
    public PositionStore positionStore() {
        return new PositionStore();
    }

    @Bean
    public FirmPositionStore firmPositionStore() {
        return new FirmPositionStore();
    }

    @Bean
    public DailyVolumeStore dailyVolumeStore() {
        return new DailyVolumeStore();
    }

    @Bean
    public FirmDailyVolumeStore firmDailyVolumeStore() {
        return new FirmDailyVolumeStore();
    }

    @Bean
    public ShortSaleStateCache shortSaleStateCache() {
        return new ShortSaleStateCache();
    }

    @Bean
    public ActiveRfqSet activeRfqSet() {
        return new ActiveRfqSet();
    }

    @Bean
    public AccountRiskConfigRegistry accountRiskConfigRegistry(
            MarketProperties props) {
        return AccountRiskConfigRegistry.fromConfig(props);
    }

    @Bean
    public LimitResolver limitResolver(
            MarketProperties props,
            InstrumentRegistry instrumentRegistry,
            ParticipantRegistry participantRegistry,
            FirmRegistry firmRegistry,
            AccountRiskConfigRegistry accountRiskConfigRegistry) {
        return new LimitResolver(
            props.risk(),
            instrumentRegistry,
            participantRegistry,
            firmRegistry,
            accountRiskConfigRegistry);
    }

    @Bean
    public RiskAccumulatorPersister riskAccumulatorPersister(
            MarketProperties props,
            PositionStore positionStore,
            FirmPositionStore firmPositionStore,
            DailyVolumeStore dailyVolumeStore,
            FirmDailyVolumeStore firmDailyVolumeStore) {
        return new RiskAccumulatorPersister(
            props.risk(),
            positionStore, firmPositionStore,
            dailyVolumeStore, firmDailyVolumeStore);
    }
}
```

### 7.4 Add §4.3c RateLimitConfiguration

```java
@Configuration
@ConditionalOnProperty(name = "market.rate-limit.enabled", havingValue = "true")
public class RateLimitConfiguration {

    @Bean
    public MessageWeightTable messageWeightTable(MarketProperties props) {
        return MessageWeightTable.fromConfig(props.rateLimit().weights());
    }

    @Bean
    public FirmTokenBucketRegistry firmTokenBucketRegistry(
            FirmRegistry firmRegistry,
            MarketProperties props) {
        return FirmTokenBucketRegistry.fromFirmRegistry(firmRegistry, props.rateLimit());
    }

    @Bean
    public RateLimitChecker rateLimitChecker(
            FirmTokenBucketRegistry firmTokenBucketRegistry,
            MessageWeightTable messageWeightTable,
            MarketProperties props) {
        return new RateLimitChecker(
            firmTokenBucketRegistry, messageWeightTable, props.rateLimit());
    }
}
```

**Note on conditional:** When `market.rate-limit.enabled=false` (or absent), the three beans
are not created. `PreTradeValidator` step 11 receives `null` for `RateLimitChecker` and skips
that check. This is already documented in `market-session.md §5.4`.

### 7.5 Add §4.3d DropCopyConfiguration

```java
@Configuration
@ConditionalOnProperty(name = "market.drop-copy.enabled", havingValue = "true")
public class DropCopyConfiguration {

    @Bean
    public TradeReportIdGenerator tradeReportIdGenerator() {
        return new TradeReportIdGenerator();
    }

    @Bean
    public TradeCaptureReportBuilder tradeCaptureReportBuilder(
            OrderContextStore orderContextStore,
            TradeReportIdGenerator tradeReportIdGenerator) {
        return new TradeCaptureReportBuilder(
            orderContextStore, tradeReportIdGenerator);
    }

    @Bean
    public DropCopyDispatcher dropCopyDispatcher(FirmRegistry firmRegistry) {
        return new DropCopyDispatcher(firmRegistry);
    }
}
```

### 7.6 Expand §4.3 SessionConfiguration (Retained Beans)

The existing `SessionConfiguration` needs:
1. `MarketAcceptor` @Bean corrected to 13-arg constructor (see §6.2 above).
2. Missing factories added for: `ExecIdGenerator`, `DuplicateEventFilter`,
   `PendingCancelAllRegistry`, `KillSwitchRegistry`, `KillSwitchNotifier`,
   `ParticipantSuspensionRegistry`, `SessionAdminCommandHandler`, `QuiescenceMonitor`,
   `SessionTradingStateCache`.

Example additions:

```java
@Bean
public KillSwitchRegistry killSwitchRegistry() {
    // Always starts empty. WARN is logged by KillSwitchRegistry constructor.
    return new KillSwitchRegistry();
}

@Bean
public ParticipantSuspensionRegistry participantSuspensionRegistry() {
    return new ParticipantSuspensionRegistry();
}

@Bean
public PendingCancelAllRegistry pendingCancelAllRegistry() {
    return new PendingCancelAllRegistry();
}

@Bean
public ExecIdGenerator execIdGenerator(MarketProperties props) {
    // Reads persisted counter from disk on startup; file path from persistence config.
    return new ExecIdGenerator(props.persistence().eventLogPath());
}

@Bean
public DuplicateEventFilter duplicateEventFilter(MarketProperties props) {
    int shardCount = props.matching().threadCount(); // one slot per matching shard
    return new DuplicateEventFilter(shardCount);
}

@Bean
public SessionTradingStateCache sessionTradingStateCache(
        MarketProperties props) {
    var cache = new SessionTradingStateCache();
    // Pre-populate all configured instrument IDs in CONTINUOUS phase (default)
    props.instruments().forEach(i -> cache.setState(i.id(), TradingState.CONTINUOUS));
    return cache;
}

@Bean
public QuiescenceMonitor quiescenceMonitor(
        SessionDispatcher sessionDispatcher,
        MarketProperties props) {
    return new QuiescenceMonitor(sessionDispatcher, props.session());
}

@Bean
public KillSwitchNotifier killSwitchNotifier() {
    return new KillSwitchNotifier();
}

@Bean
public SessionAdminCommandHandler sessionAdminCommandHandler(
        ParticipantSuspensionRegistry participantSuspensionRegistry,
        KillSwitchRegistry killSwitchRegistry,
        OrderContextStore orderContextStore) {
    return new SessionAdminCommandHandler(
        participantSuspensionRegistry,
        killSwitchRegistry,
        orderContextStore);
}
```

---

## 8. Open Questions for Design Decision

1. **`market.rate-limit.enabled` vs `market.rfq.enabled` conditionality for `RateLimitChecker`:**
   The synthesis treats rate limiting as always-on (no separate enable flag); Feature 027 uses
   `market.rate-limit.enabled`. The `RateLimitConfiguration` conditional should match whatever
   Feature 027 defines. Verify in `docs/tech-design/features/027-rate-limiting.md`.

2. **`market.drop-copy.enabled` flag:** The drop copy feature (`Feature 017`) is currently
   wired as part of `SessionConfiguration` without an explicit enable flag. The `DropCopyConfiguration`
   proposed above introduces one. Verify that Feature 017 specifies this flag in its requirements.

3. **`ShortSaleStateCache` source at startup:** The design does not specify whether `ShortSaleStateCache`
   is empty on startup (locate checks start fresh) or is seeded from JDBC. This should be clarified
   before implementing the `@Bean` factory.

4. **`AccountRiskConfigRegistry` population path:** Feature 018 adds per-account risk limit overrides.
   The config source (YAML vs JDBC) and the startup loading path need to be documented before the
   `@Bean` factory can be finalized.

---

## 9. Summary

AL-11 is **still open** despite the partial fix to `preTradeValidator()`. The issue has three
dimensions:

| Dimension | Count | Status |
|-----------|-------|--------|
| PreTradeValidator @Bean — parameter count | 17/17 correct | Fixed |
| PreTradeValidator dependencies — @Bean factories | 13 missing | Open |
| MarketAcceptor @Bean — constructor mismatch | 8 args wrong/missing | Open |
| Other session beans — no @Bean at all | ~16 missing | Open |

**Recommended action:** Implement Option B (decomposed sub-configurations) in `market-app.md`,
adding §4.3a–§4.3d as new sections and expanding §4.3 SessionConfiguration with the missing
factories. This fully closes AL-11 and structures the wiring document for the 200+ beans that
will exist in the full application.
