# Electronic Market — Assembly and Configuration

> Application wiring, dependency injection, configuration loading, and lifecycle.

---

## 1. Application Entry Point

| Class | Module | Responsibility |
|-------|--------|---------------|
| `MarketApplication` | `market-app` | `@SpringBootApplication` entry point; sets active Spring profile from `market.topology` |

Spring annotations are confined to the application/composition modules: `market-app` (all DI wiring), `market-admin`'s operator-facing REST/JMX surface (its beans are wired by `market-app`), and the standalone `market-orchestrator` app (ADR 026). Business-logic modules (`market-session`, `market-matching`, `market-rfq`, `market-marketdata`, `market-audit`, `market-eod`, `market-transport`, `market-refdata`, `market-api`) contain zero Spring imports.

```java
@SpringBootApplication
public class MarketApplication {
    public static void main(String[] args) {
        SpringApplication.run(MarketApplication.class, args);
        // Sets active profile from market.topology value
    }
}
```

## 2. Dependency Injection

Topology selection drives which beans are instantiated. Domain modules receive their dependencies via constructor injection in `market-app` configuration classes.

| Component | Injected Dependencies | Configured By |
|-----------|----------------------|---------------|
| `TopologyAConfiguration` | `InProcessTransport` (no codec) | `@Profile("topology-a")` |
| `TopologyBCConfiguration` | `SocketTransport` or `HighPerfTransport`, `SbeCodec`, optionally `DurableTransport` | `@Profile("topology-b")` / `@Profile("topology-c")` |
| `MetricsConfiguration` | `CountersManager` (Agrona off-heap) | `@ConditionalOnProperty(name = "market.metrics.enabled", havingValue = "true")` |
| `MetricsReporter` | Reads Agrona counters, updates Micrometer | `@Scheduled(fixedRateString = "${market.metrics.reporting-interval-seconds:10}000")` |
| `SnapshotScheduler` | Triggers matching-thread snapshot | `@ConditionalOnProperty(name = "market.persistence.enabled", havingValue = "true")` |
| `TradingScheduler` | Sets `MarketStateManager` to OPEN/CLOSED | Two `@Scheduled` cron tasks; not created when trading-hours not configured |
| `RecoveryHealthIndicator` | Surfaces on `/actuator/health` | `@Component` implementing `HealthIndicator`; DOWN until recovery complete |
| `MarketConfigValidator` | Validates all `MarketProperties` constraints | `@Component`; runs during `ApplicationContext` refresh before matching/session start |
| `FeatureCatalogConfiguration` | Produces immutable `MarketFeatureSet` bean from `MarketProperties.FeaturesConfig`; runs the dependency-rule validator | `@Configuration`; bean is required (no conditional) |
| `LegacyFeatureAliasResolver` | Projects deprecated single-concern toggles ↔ `market.features.*` keys at the bootstrap phase | `EnvironmentPostProcessor` registered via `META-INF/spring.factories` |
| `FeatureCatalogStartupBanner` | Logs one INFO line per category at startup (`FEATURE_CATALOG <category>: [VALUES]`) | `@Component`; eager singleton |
| `YamlMarketConfigLoader` | Loads config from YAML | `@ConditionalOnProperty(name="market.config.source", havingValue="YAML", matchIfMissing=true)` |
| `JdbcMarketConfigLoader` | Loads config from database via `JdbcTemplate` | `@ConditionalOnProperty(name="market.config.source", havingValue="JDBC")` |

```java
@Configuration
@Profile("topology-a")
public class TopologyAConfiguration {
    @Bean
    public Transport<MatchingCommand, MatchingEvent> inProcessTransport() { ... }
    // No codec wired — InProcessTransport passes object references
}

@Configuration // active for topology-b and topology-c
public class TopologyBCConfiguration {
    @Bean
    public Transport<MatchingCommand, MatchingEvent> socketTransport() { ... }
    @Bean
    public Codec<MatchingCommand, MatchingEvent> sbeCodec() { ... }
    @Bean
    @ConditionalOnProperty(name = "market.persistence.enabled", havingValue = "true")
    public DurableTransport durableTransport() { ... }
}
```

### Transport Reconnection

```java
@Retryable(maxAttempts = 10, backoff = @Backoff(delay = 1000, multiplier = 2))
public void connect() { ... }
// Eliminates hand-rolled retry loops; configured via Spring Retry
```

## 3. Configuration Schema

### Configuration Binding

```java
@ConfigurationProperties(prefix = "market")
public record MarketProperties(
    Topology topology,
    Matching matching,
    OrderEntry orderEntry,
    MarketData marketData,
    PreTrade preTrade,
    Transport transport,
    Codec codec,
    Metrics metrics,
    Persistence persistence,
    List<InstrumentConfig> instruments,
    List<SessionConfig> sessions,
    FeaturesConfig features    // venue feature catalog (Feature 034); see "Feature Catalog" below
) { ... }
```

### Valid Configuration Enum Values

| Property | Type | Valid Values |
|----------|------|-------------|
| `market.topology` | Enum | `SINGLE_PROCESS`, `MULTI_PROCESS_LOCAL`, `MULTI_MACHINE` |
| `market.transport.type` | Enum | `IN_PROCESS`, `SOCKET`, `HIGH_PERF` |
| `market.codec.type` | Enum | `SBE`, `TEXT` (ignored when transport is `IN_PROCESS`) |
| `market.matching.cancel-replace-priority` | Enum | `RESET_ON_ANY_CHANGE`, `PRESERVE_ON_DECREASE_ONLY` |
| `market.matching.self-match-prevention` | Enum | `NONE`, `CANCEL_AGGRESSIVE`, `CANCEL_RESTING`, `CANCEL_BOTH` |
| `market.matching.market-order-no-liquidity` | Enum | `CANCEL`, `HOLD`, `REJECT_IF_EMPTY` |
| `market.matching.market-order-price-protection` | Enum | `NONE`, `COLLAR` |
| `market.matching.market-order-collar.reference` | Enum | `LAST_TRADE`, `BEST_OPPOSITE` |
| `market.pre-trade.price-band.reference` | Enum | `LAST_TRADE`, `BEST_OPPOSITE` |
| `market.pre-trade.trading-hours.timezone` | String | Any `java.time.ZoneId` string (e.g. `UTC`, `America/New_York`) |
| `market.config.source` | Enum | `YAML`, `JDBC` |
| `market.sessions.heartbeat-policy` | Enum | `SERVER_WINS`, `CLIENT_WINS` |
| `market.sessions.seq-num-reset-policy` | Enum | `CONTINUE`, `RESET_ON_LOGON`, `HONOR_RESET_FLAG` |
| `market.sessions.double-logon-policy` | Enum | `FORCE_LOGOUT_OLD`, `REJECT_NEW` |
| `market.session.store-type` | Enum | `FILE`, `MEMORY` |
| `market.rfq.quote-window.default-type` | Enum | `TIMER`, `MIN_DEALER`, `REQUESTER_CLOSE`, `FIRST_RESPONSE` |
| `market.rfq.quote-type.default-value` | Enum | `INDICATIVE`, `TRADEABLE` |
| `market.rfq.quote-selection.strategy` | Enum | `BEST_PRICE`, `BEST_PRICE_AND_SIZE`, `WEIGHTED` |
| `market.rfq.anonymization.strategy` | Enum | `FULL_DISCLOSURE`, `ANONYMOUS`, `POST_TRADE` (the venue's RFQ disclosure model; per group and instrument too, T-0313) |
| `market.rfq.anonymization.min-dealers` | Integer | 1 to `max-dealers`; default 1 (fewest dealer firms an anonymous request must reach) |
| `market.session.reference-price.store-type` | Enum | `NONE`, `FILE`, `JDBC` |
| `market.rfq.execution-mode` | Enum | `EXPLICIT`, `AUTO_BEST` |
| `market.rfq.selection-timeout-seconds` | Integer | Integer >= 0; `0` = disabled |
| `market.metrics.export.statsd.flavor` | Enum | `DATADOG`, `STATSD`, `TELEGRAF` |

### Config Validation at Startup

`MarketConfigValidator` (in `market-app`) runs during `ApplicationContext` refresh, before any matching or session components start. It validates all loaded config and fails the process with a descriptive error if any constraint is violated.

| Constraint | Condition | Error |
|-----------|-----------|-------|
| Collar width-bps range | `market-order-price-protection=COLLAR` and `market-order-collar.width-bps < 1` | `"Collar width-bps must be >= 1; zero-width collar is not permitted (use market-order-price-protection=NONE to disable)"` |
| Price band width-bps range | `price-band.enabled=true` and `price-band.width-bps < 1` | `"Price band width-bps must be >= 1; zero-width band is not permitted (disable price-band instead)"` |
| Pool size vs max resting | `order-state-pool-size < max-resting-orders` | `"order-state-pool-size must be >= max-resting-orders"` |
| Reference price file path required | `reference-price.store-type=FILE` and `file-path` absent | `"reference-price.file-path is required when store-type=FILE"` |
| Feature catalog dependency rules | Any of D-01..D-24 violated (see "Feature Catalog Dependency Rules" below) | `"D-NN: <rule>. <one-sentence remediation>"` (one error per violated rule) |
| Legacy feature alias contradiction | A legacy key (`market.rfq.enabled`, `market.drop-copy.enabled`, `market.market-data.incremental.enabled`, `market.admin.{fix,rest}.enabled`) is `true` and the corresponding `market.features.*` entry is *explicitly* empty (present in YAML, value `[]`) | `"Configuration contradiction: legacy market.rfq.enabled=true conflicts with market.features.quote-management not containing RFQ. Remove the legacy key."` (one error per conflict) |
| Misspelt feature enum value | A YAML string under `market.features.*` does not match any enum constant for that category | `"Unknown value 'X' for market.features.<category>; legal values: [...]"` |

Additional validations (enum values, required keys when a feature is active) follow the same pattern. All validations run as a batch; all failures are reported together.

### Feature Catalog (`market.features`)

The venue feature catalog is the canonical place to express **what FIX-protocol features the venue supports** — order types, time-in-force values, sides, peg/exec-inst flags, mass operations, quote management, cross/multi-leg, post-trade, market-data variants, pre-trade behaviours, session-layer features, and auxiliary channels (drop-copy, admin). The catalog is a single declarative block (`market.features`) with 13 enum-typed sets; default for every category is empty (feature off).

See [Feature 034 — Venue Feature Catalog](../../system-design/features/034-feature-catalog/_index.md) for the full enumeration, [ADR 017](../../system-design/system/decisions/017-feature-catalog.md) for the architectural decisions, and [docs/tech-design/features/034-feature-catalog.md](../features/034-feature-catalog.md) for Java types and Spring wiring.

**Why the catalog exists.** Real venues differ on every axis a FIX implementation can vary; today's scattered single-concern toggles (`market.rfq.enabled`, `market.drop-copy.enabled`, `market.market-data.incremental.enabled`, `market.admin.*.enabled`) cover only a slice. The catalog provides one place to express venue capability so the same codebase can simulate Nasdaq equities, CME futures, FX RFS-only, crypto spot, etc., by configuration alone.

**Where it lives in the binding chain.**

```
YAML / JDBC source
    │
    ▼
LegacyFeatureAliasResolver (EnvironmentPostProcessor)
    │   projects legacy keys → market.features.*  AND
    │   projects market.features.* → legacy keys (so existing
    │   @ConditionalOnProperty predicates see consistent values)
    ▼
MarketProperties.FeaturesConfig  (record, @ConstructorBinding)
    │
    ▼
FeatureCatalogConfiguration.marketFeatureSet(...)
    │   parseSet: List<String> → EnumSet<E>; misspelt values FATAL with legal-values list
    ▼
MarketConfigValidator
    │   FeatureSetValidator.validate(set) — runs the dependency-rule table
    │   detectLegacyAliasContradictions(env, props) — R-07 conflicts
    │   warnUnimplemented(set) — startup WARN per UNIMPLEMENTED feature
    ▼
MarketFeatureSet  (immutable; @Bean; injected into SessionHandler, FIXTranslator,
                   MarketDataAcceptor, AdminFIXHandler, InstrumentProcessor)
    ▼
FeatureCatalogStartupBanner — emits one INFO line per category before FIX acceptor opens
```

**Boot-time validator behaviour.** `FeatureSetValidator` is a private collaborator of `MarketConfigValidator`; its violations are merged into the existing batch and reported together. The current dependency-rule table (24 rules; full list in [requirements.md §4](../../system-design/features/034-feature-catalog/requirements.md)):

| Rule | Antecedent | Requires |
|------|-----------|----------|
| D-01 | `STOP_LIMIT` | `STOP` |
| D-02 | `GTD`        | `LIMIT` |
| D-03 | `GTC`        | `LIMIT` |
| D-04 | `OPG`        | `LIMIT` |
| D-05 | `CLO`        | `LIMIT ∨ MARKET` |
| D-06 | `MASS_CANCEL`| any cancellable order type |
| D-08 | `BRACKET`    | `OCO` |
| D-09 | `MASS_QUOTE` | `RFQ` |
| D-10 | `QUOTE_STATUS_REQUEST` | `RFQ` |
| D-11 | `RFS`        | `RFQ` |
| D-12 | `MULTILEG`   | `SECURITY_DEFINITION_REQUEST` |
| D-13 | `MULTI_LEG_TRADE_CAPTURE` | `MULTILEG` |
| D-14 | `INCREMENTAL`| `SNAPSHOT` |
| D-15 | `LULD_STATUS`| `SECURITY_STATUS` |
| D-16 | `SHORT_SALE_PRICE_TEST` | `SELL_SHORT` |
| D-17 | `SELL_SHORT_EXEMPT` | `SELL_SHORT` |
| D-18 | `WASH_TRADE_PREVENTION` | `SELF_MATCH_PREVENTION` |
| D-20..D-23 | `LOO`/`MOC`/`LOC`/`MOO` (composite TIF+OrdType auction values) | the corresponding `LIMIT`/`MARKET` and `OPG`/`CLO` pair |

The table grows as new features land; new dependencies are added in the same change as the new feature.

**Unimplemented features.** Every catalog enum value carries a `FeatureStatus` of either `Implemented` or `Unimplemented(taskId)`. Configs may enable an unimplemented value; doing so emits a startup WARN naming the owning task and rejects inbound messages identically to the disabled path. When the owning task lands (e.g. T-0029 lands `MASS_CANCEL`), the implementation flips the status from `Unimplemented("T-0029")` to `Implemented` — a one-line change in the relevant enum. No operator action is required of configs that already enabled the value.

**Test-YAML migration.** Every test YAML under `market-system-tests`, `market-perf-tests`, `market-container-tests`, and topology test resources includes the platform-full baseline via:

```yaml
spring.config.import: classpath:application-features-full.yml
```

`application-features-full.yml` lives in `market-app/src/main/resources/` and enables every catalog value whose `FeatureStatus` is `Implemented`. Per-test restrictions override the relevant category — Spring's list-merging contract is *replacement*, so `market.features.order-types: [LIMIT]` in a test YAML replaces the baseline's `[LIMIT, MARKET, STOP, ...]` entirely. Tests that need the union must declare it explicitly.

The migration is performed by `scripts/migrate-test-yamls-to-features-full.py` (idempotent) and committed alongside the framework changes. Production market-definition YAMLs do not import the baseline — they are complete, explicit descriptions of the simulated venue.

**Protocol for future feature tasks.** Every subsequent feature task (T-0025 through T-0035 today; future tasks tomorrow) follows this protocol when adding a catalog entry:

1. Declare the new enum constant in the appropriate `*Feature` enum in `market-api`. Initial status is `Unimplemented(taskId)` — the value is on the menu but inbound is rejected.
2. Add the value to `application-features-full.yml` only when ready to flip status to `Implemented`.
3. Add gating-rule edges (`D-NN`) to `FeatureSetValidator` if the new feature has dependencies.
4. Wire the inbound enforcement in the relevant gate (`SessionHandler.onMessage`, `FIXTranslator`, `AdminFIXHandler`, `MarketDataRequestHandler`).
5. Wire the outbound emission path (silent-when-disabled per Rule R-05).
6. Add the matching/RFQ/market-data engine logic.
7. Add the system test verifying "enabling the catalog entry makes the feature live; disabling rejects with the canonical FIX reject code".
8. Flip `FeatureStatus.Unimplemented` → `Implemented` in the enum.

The catalog grows in lockstep with implementation; configs declared at v1 work forward without operator changes.

**Restart-only in v1.** `MarketProperties.FeaturesConfig` is the static-baseline tier of [ADR 015](../../system-design/system/decisions/015-config-service.md). Catalog values are not runtime-mutable in v1 — toggling one would require constructing/destroying beans (the RFQ acceptor, the admin REST controller) and threads (the market-data incremental-flush thread) mid-flight, outside the v1 `SystemConfigService` overlay model. v2 may expose `ConfigKey<Boolean>` for the structurally-stable subset (e.g. `SELF_MATCH_PREVENTION`); structurally invasive features remain restart-only.

## 4. Profiles / Modes

| Profile | Purpose | Key Differences |
|---------|---------|----------------|
| `topology-a` | Single-process development/test | `InProcessTransport`, no codec, no persistence, no sequencer thread, `RecoveryHealthIndicator` reports UP immediately |
| `topology-b` | Multi-process, single machine | `SocketTransport`, `SbeCodec`, Chronicle Queue persistence, sequencer thread per shard |
| `topology-c` | Multi-machine production | `HighPerfTransport` (Aeron), `SbeCodec`, Chronicle Queue persistence, etcd lease for HA |

## 5. Startup Sequence

1. Load configuration via `MarketConfigLoader` (YAML or JDBC)
2. `MarketConfigValidator` validates all constraints; fail-fast if any violated
3. Initialize transport layer (`InProcessTransport` or `SocketTransport`/`HighPerfTransport`)
4. Recovery (Topology B/C only): `SnapshotLoader` loads latest valid snapshots, `SequencerLogReplayer` replays from snapshot position
5. Recovery (Topology B/C only): `OrderContextStore` replays Chronicle Queue log, `EventLogCatchUpReader` processes missed events
6. `RecoveryHealthIndicator` transitions to UP
7. Start matching threads (`MatchingThreadPool`)
8. Open FIX acceptor (session layer accepts Logon requests only after recovery complete)
9. Start scheduled tasks (`MetricsReporter`, `SnapshotScheduler`, `TradingScheduler`)

## 6. Shutdown Sequence

1. Close FIX acceptor port (no new Logons)
2. Send FIX Logout to all sessions; trigger cancel-on-disconnect for each session
3. Stop GTD Expiry Monitor (no new Cancel commands injected)
4. Wait for all session threads to finish encoding final commands (MPSC inbound queue drained)
5. Sequencer drains and flushes Chronicle Queue log (Topology B/C); signals matching layer
6. Matching threads process all remaining sequenced commands to exhaustion; enqueue final BookChanged and audit events
7. Wait for all outbound SPSC queues to drain (all ExecutionReports delivered)
8. `ReferencePriceStore.persist(lastTradePriceCache)` writes current reference prices to durable storage
9. Market Data Consumer drains BookChanged queue; flushes DepthCache; closes Chronicle Queue tailer
10. Audit Consumer drains audit event queue; writes remaining fill records; advances and persists `AuditEventLogWatermark`
11. Snapshot Scheduler takes a final snapshot (records clean checkpoint)
12. Async Log Appender drains internal ring buffer; flushes all pending structured log entries
13. Process exits cleanly
