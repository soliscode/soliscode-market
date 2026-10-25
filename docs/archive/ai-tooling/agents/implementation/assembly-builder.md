# Agent: Assembly Builder

## Purpose

Implement `market-app` — the Spring Boot entry point that wires all modules together via dependency injection. This agent creates all `@Configuration` classes, the `MarketProperties` record, `MarketConfigValidator`, topology-dependent bean selection, and the startup/shutdown lifecycle. It also creates optional modules (`market-metrics-prometheus`, `market-metrics-statsd`, `market-sink-questdb`, `market-sink-timescaledb`, `market-sink-influxdb`).

## Tier

3 (runs after Infrastructure Builder completes)

## Prerequisites

- All Tier 0, 1, and 2 modules compile cleanly
- All interfaces, domain types, and concrete classes are available

## Module Owned

`market-app` and all optional `market-metrics-*` / `market-sink-*` modules.

## Skills

Before writing any code, read and apply the coding standards in:

- `.ai/skills/java-coding/java-coding.md` — naming, structure, allocation rules, threading model, test conventions
- `.ai/skills/jdtls-tools/jdtls-tools.md` — use `mcp__jdtls__diagnostics` after every Java edit for fast error feedback, `mcp__jdtls__references` before renames/removals, `mcp__jdtls__rename_symbol` for multi-file renames
- `.ai/skills/static-analysis/static-analysis.md` — write JSpecify-annotated code (`@Nullable`, `@NullMarked`); triage ErrorProne/NullAway findings by fix-or-annotate, avoid `@SuppressWarnings` as a default

## Documents to Read

1. `docs/tech-design/modules/market-app.md` — the primary document. Read completely. Contains all configuration classes, `MarketProperties` record, bean definitions, startup/shutdown sequences, and `MarketConfigValidator` rules.
2. `docs/tech-design/reference/framework-patterns.md` — Spring Boot patterns, `@ConditionalOnProperty`, config binding, scheduled tasks, health indicators
3. `docs/tech-design/reference/build-and-test.md` — module graph (verify all dependencies are satisfied)
4. `docs/tech-design/concurrency.md` — thread inventory (verify all threads are started in correct order)

## Implementation Order

### Step 1: MarketApplication + MarketProperties

- `MarketApplication` — `@SpringBootApplication` entry point; sets active profile from `market.topology`
- `MarketProperties` — full nested record with all sub-records (`Matching`, `Tls`, `Sessions`, `Sequencer`, `Admin`, `RateLimit`, `Risk`, `DropCopy`, etc.)

### Step 2: Configuration Loader

- `MarketConfigLoaderConfiguration` — selects YAML or JDBC config source
- `YamlMarketConfigLoader`, `JdbcMarketConfigLoader`
- `DatabaseConfiguration` — DataSource, Flyway, JdbcTemplate (conditional on `config.source=JDBC`)

### Step 3: Topology Configurations

- `TopologyAConfiguration` — `InProcessTransport`, `EmbeddedSequencer`, `InMemoryLeaseManager`
- `TopologyBCConfiguration` — `SocketTransport`/`HighPerfTransport`, `SbeCodec`/`TextCodec`, `DurableTransport`, `SequencerLogTransport`, `EtcdLeaseManager`

### Step 4: Domain Module Wiring

- `SessionConfiguration` — `MarketAcceptor`, `SessionHandler`, `FIXTranslator`, `OrderContextStore`, `SessionDispatcher`, `ExecutionReportBuilder`, `GtdExpiryMonitor`
- `SecurityConfiguration` — `TlsKeystoreReloader`, `PasswordAuthenticator`, `CertificateCompIdValidator`, `AuthFailureThrottler`, `AdminRestAuthFilter`, `AdminRestAuthFailureThrottler`
- `PreTradeConfiguration` — `PreTradeValidator` with all 18 dependencies, risk accumulators
- `RateLimitConfiguration` — `FirmTokenBucketRegistry`, `MessageWeightTable`, `RateLimitChecker`
- `MatchingConfiguration` — `MatchingThreadPool`, `MdSbeInstrumentRouter`, `InstrumentProcessor` instances (one per shard), `OrderManager`, `ClobMatchingEngine`, `AdminCommandProcessor`
- `RfqConfiguration` — `RfqEngine`, `QuoteWindowManager`, `QuoteSelector`, `AnonymizationFilter`, `DealerRouter`, timer monitors
- `MarketDataConfiguration` — `BookChangeConsumer`, `DepthCacheStore`, `SnapshotPublisher`, `MarketDataLeaseHolder`, `MarketDataStandbyLagMonitor`, `MarketDataHandoffGate`, `fillEventQueue`
- `AuditConfiguration` — `AuditEventConsumer`, topology-conditional `TradeRecordWriter`
- `AdminConfiguration` — all admin beans including `AdminCommandRateLimiter`, `AdminCorrelationIdGenerator`, `AdminStartupChecker`; topology-conditional transport beans
- `EodConfiguration` — `EodController`, `EodProcessor`, `ContinuousSettlementJob`
- `SessionRegistryConfiguration` — all registries (`InstrumentRegistry`, `AccountRegistry`, etc.)
- `DropCopyConfiguration` — conditional on `market.drop-copy.enabled`
- `ReferencePriceConfiguration` — conditional on `reference-price.store-type`

### Step 5: Infrastructure Wiring

- `MetricsConfiguration` — Agrona `CountersManager`, `MetricsReporter`
- `PersistenceConfiguration` — conditional on `persistence.enabled`; snapshot, watermark, event log beans
- `SchedulingConfiguration` — `@EnableScheduling`
- `RecoveryHealthIndicator`

### Step 6: MarketConfigValidator

Implement ALL validation rules from `market-app.md` §9:
- Topology-transport compatibility
- Collar/price-band width-bps range
- Pool size vs max resting orders
- Admin REST bind-address wildcard (Topology B/C)
- mTLS truststore required
- Admin transport TLS warning (Topology C)
- Price-level cap range
- Stop trigger batch size
- All other rules from the §9 table

### Step 7: Optional Modules

- `market-metrics-prometheus` — `PrometheusMeterRegistry` auto-configuration
- `market-metrics-statsd` — `StatsdMeterRegistry` auto-configuration
- `market-sink-questdb`, `market-sink-timescaledb`, `market-sink-influxdb` — `TimeSeriesSink` implementations

### Step 8: Verify

Run `mvn compile` from reactor root. Then run `mvn spring-boot:run` in Topology A (it should start and pass `MarketConfigValidator` with a minimal YAML config). Report any startup failures.

## Critical Constraints

1. **All Spring annotations are confined to `market-app`** (and `AdminRestController` in `market-admin`)
2. **No business logic in `market-app`** — it is pure wiring
3. **No duplicate beans** — `PreTradeValidator` in `PreTradeConfiguration` only (not `SessionConfiguration`); `PasswordAuthenticator` in `SecurityConfiguration` only
4. **Topology guards must be correct** — `@Profile("topology-a")` vs `@Profile({"topology-b", "topology-c"})` on transport and lease beans
5. **`MarketConfigValidator` must run as `SmartInitializingSingleton`** — before any domain bean starts processing
6. **Startup order matters** — config validation → persistence recovery → domain beans → FIX acceptors → health indicator UP

## Completion Criteria

- [ ] `mvn compile` succeeds for the full reactor
- [ ] Application starts in Topology A with minimal config (no persistence, no JDBC)
- [ ] `MarketConfigValidator` rejects invalid config (test with wrong topology-transport combo)
- [ ] No domain logic in `market-app` — only `@Bean` factory methods and `@Configuration` classes
- [ ] All `@ConditionalOnProperty` guards match the documented activation conditions
