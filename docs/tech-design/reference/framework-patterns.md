# Electronic Market — Framework Patterns

> Java/Spring/library-specific implementation patterns. For language-agnostic concepts, see [../../system-design/system/](../../system-design/system/). For class locations, see [java-conventions.md](java-conventions.md).

**Template mapping:** This file contains content that spans multiple tech template categories:
- **Assembly and Config** — Sections 1 (Spring Boot Application Structure), 8 (Valid Configuration Enum Values), 9 (Config Validation at Startup)
- **Serialization** — Section 2 (SBE Wire Format)
- **Concurrency / Transport** — Section 3 (JCTools Queue Usage)
- **Observability** — Sections 4 (Agrona CountersManager), 5 (Log4j2 Async Appender), 7 (Micrometer Registry Setup)
- **Persistence** — Section 6 (Flyway Database Schema)

---

## 1. Spring Boot Application Structure

Spring annotations are confined to the application/composition modules: `market-app` (all DI wiring), `market-admin`'s operator-facing REST/JMX surface (its beans are wired by `market-app`), and the standalone `market-orchestrator` app (ADR 026). Business-logic modules (`market-session`, `market-matching`, `market-rfq`, `market-marketdata`, `market-audit`, `market-eod`, `market-transport`, `market-refdata`, `market-api`) contain zero Spring imports.

```java
// Entry point
@SpringBootApplication
public class MarketApplication {
    public static void main(String[] args) {
        SpringApplication.run(MarketApplication.class, args);
        // Sets active profile from market.topology value
    }
}

// Topology selection via profiles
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
    List<Firm> firms,           // firm-nested sessions (firmId > 0)
    Sessions sessions,          // infrastructure sessions (firmId = 0) + shared config
    FeaturesConfig features     // venue feature catalog (Feature 034)
) { ... }
```

#### Nested Records and `@ConstructorBinding` (mandatory)

Spring Boot (3.x and 4.x) binds nested records via their canonical constructor. **Any nested record under `MarketProperties` that has more than one constructor — including a record that defines a compact canonical constructor with normalisation logic and is then enriched with a convenience constructor — must be annotated with `@ConstructorBinding`** on the constructor used for binding. Without it the binder picks the wrong constructor and silently binds every field to `null`, especially under mixed CLI + YAML property sources.

This rule applies to every record under `MarketProperties` going forward, not just the new `FeaturesConfig`. Past incidents around this landmine are recorded in the user's auto-memory under `feedback_record_constructor_binding.md` and `feedback_spring_nested_record_binding.md`.

```java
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
        List<String> auxiliaryChannels) {

    public FeaturesConfig {
        // canonical-ctor normalisation: null → empty list, defensive copy
        orderTypes = nullToEmpty(orderTypes);
        // ... 12 more
    }

    public static FeaturesConfig empty() { return new FeaturesConfig(null, null, /*...*/); }

    private static List<String> nullToEmpty(List<String> in) {
        return in == null ? List.of() : List.copyOf(in);
    }
}
```

> **Why `List<String>` and not `EnumSet<E>`?** Spring's binder *can* coerce a YAML list of strings to an `EnumSet`, but on a misspelt enum value it throws `BindException` with a generic "could not convert" message and no list of legal values. By keeping the bound type as `List<String>` and converting to `EnumSet` inside `FeatureCatalogConfiguration`, the platform produces a fully-typed startup error naming the misspelt value and listing the legal alternatives. See [docs/tech-design/features/034-feature-catalog.md](../features/034-feature-catalog.md).

#### Bootstrap-phase property projection — `EnvironmentPostProcessor`

When a deprecated key (`market.rfq.enabled`, `market.drop-copy.enabled`, `market.market-data.incremental.enabled`, `market.admin.{fix,rest}.enabled`) and a new key (`market.features.*`) must both work — and `@ConditionalOnProperty` predicates evaluated at bean-definition time must see consistent values regardless of which key the operator wrote — use a Spring Boot `EnvironmentPostProcessor` to perform bidirectional projection at the bootstrap phase, *before* `@ConditionalOnProperty` is evaluated:

```java
public final class LegacyFeatureAliasResolver implements EnvironmentPostProcessor {
    @Override
    public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication app) {
        Map<String, Object> projected = new HashMap<>();
        // legacy → catalog (so MarketFeatureSet sees the legacy key's meaning)
        if (boolProperty(env, "market.rfq.enabled"))
            addToList(projected, "market.features.quote-management", "RFQ");
        // ...
        // catalog → legacy (so existing @ConditionalOnProperty predicates see consistent values)
        Set<String> qm = listProperty(env, "market.features.quote-management");
        if (qm.contains("RFQ")) projected.put("market.rfq.enabled", "true");
        // ...
        env.getPropertySources().addFirst(
            new MapPropertySource("featureCatalogProjection", projected));
    }
}
```

Register via `META-INF/spring.factories` (Spring Boot 4 key; Boot does **not** read `EnvironmentPostProcessor`s from `META-INF/spring/*.imports` files):

```
org.springframework.boot.EnvironmentPostProcessor=\
    com.soliscode.market.app.config.LegacyFeatureAliasResolver
```

**`PropertySource` ordering rule.** The projected `MapPropertySource` is added with `addFirst()` so projected keys *override* anything else in the environment for the projection's specific keys. The original property source (which holds the operator's literal YAML) remains in place for `MarketConfigValidator` to inspect when detecting legacy-key contradictions (`market.rfq.enabled=true` AND `market.features.quote-management: []` explicitly empty).

**Side-effect-free contract.** The post-processor must not log, throw, or `System.exit`. It runs before logging is fully initialised; failures or warnings here are swallowed or arrive in unexpected places. Conflict detection and operator-facing diagnostics belong in `MarketConfigValidator`, which runs later under the application logger.

### Scheduled Tasks

```java
@Component
public class MetricsReporter {
    @Scheduled(fixedRateString = "${market.metrics.reporting-interval-seconds:10}000")
    public void report() { ... }  // reads Agrona counters, updates Micrometer
}

@Component
@ConditionalOnProperty(name = "market.persistence.enabled", havingValue = "true")
public class SnapshotScheduler {
    @Scheduled(fixedRateString = "${market.persistence.snapshot-interval-seconds:300}000")
    public void snapshot() { ... }
}

@Component
// Not created when trading-hours not configured
public class TradingScheduler {
    @Scheduled(cron = "0 30 9 * * MON-FRI", zone = "UTC")  // example; from config
    public void marketOpen() { ... }  // sets MarketStateManager to OPEN

    @Scheduled(cron = "0 0 16 * * MON-FRI", zone = "UTC")  // example; from config
    public void marketClose() { ... }  // sends CancelAll per session; sets CLOSED
}
```

### Health Indicator

```java
@Component
public class RecoveryHealthIndicator implements HealthIndicator {
    @Override
    public Health health() {
        return recoveryComplete ? Health.up().build() : Health.down().build();
    }
}
// Surfaces on /actuator/health; session layer gates Logon until UP
```

### Transport Reconnection

`spring-retry` was removed in T-0184 (it was enabled but had no `@Retryable` users). If declarative retry is needed, use Spring Framework 7's built-in resilience support rather than re-adding `spring-retry`:

```java
@EnableResilientMethods          // on a @Configuration class
...
@Retryable(maxRetries = 10, delay = 1000, multiplier = 2)   // org.springframework.resilience.annotation
public void connect() { ... }
```

---

## 2. SBE Wire Format

SBE (Simple Binary Encoding) codecs are generated from an XML schema at build time. The schema is the source of truth.

### MatchingCommand SBE Schema (key fields)

```xml
<sbe:messageSchema ...>
  <types>
    <type name="commandType" primitiveType="uint8"/>
    ...
  </types>
  <sbe:message name="MatchingCommand" id="1" ...>
    <field name="commandType" id="1" type="uint8"/>
    <field name="sessionId" id="2" type="uint16"/>
    <field name="instrumentId" id="3" type="int32"/>
    <field name="orderId" id="4" type="int64"/>
    <field name="side" id="5" type="uint8"/>
    <field name="orderType" id="6" type="uint8"/>
    <field name="accountId" id="7" type="int32"/>
    <field name="firmId" id="12" type="int32"/>
    <field name="price" id="8" type="int64"/>
    <field name="stopPrice" id="9" type="int64"/>
    <field name="quantity" id="10" type="int64"/>
    <field name="minQuantity" id="11" type="int64"/>
    <!-- padding to 72 bytes (end of matching-critical block) -->
    <field name="receiptTimestampNs" id="13" type="int64"/>
    <field name="clOrdId" id="14" type="char64"/>  <!-- char[64], null-padded (Feature 028) -->
  </sbe:message>
  ...
</sbe:messageSchema>
```

### Zero-Copy Usage Pattern

```java
// Pre-allocate buffers at startup (no per-call allocation)
private final UnsafeBuffer commandBuffer = new UnsafeBuffer(new byte[144]);
private final MatchingCommandEncoder encoder = new MatchingCommandEncoder();

// Encode on each call (no allocation)
public void send(MatchingCommand cmd) {
    encoder.wrap(commandBuffer, 0);
    encoder.commandType(1);
    encoder.orderId(cmd.orderId());
    // ... etc.
    transport.send(commandBuffer);
}
```

### commandType / eventType Routing

- `MatchingCommand.commandType`: 1=NewOrder, 2=Cancel, 3=CancelReplace, 4=CancelAll
- `MatchingEvent.eventType`: 1=ExecReport, 2=BookChanged (off-path queue), 3=PriceReference (session SPSC)

> **Note:** `commandType`/`eventType` are the payload-level discriminator fields in the SBE message body (field id=1 in each schema). They are distinct from the SBE `MessageHeader.templateId` which is part of the standard SBE framing header. The application routing logic uses `commandType`/`eventType`; SBE generated code exposes `templateId` at the header level and `commandType`/`eventType` at the message body level.

---

## 3. JCTools Queue Usage

```java
// Inbound: multiple session threads → one matching thread
MpscArrayQueue<MatchingCommand> inbound = new MpscArrayQueue<>(4096);
// Note: the capacity `4096` shown here is illustrative only. The actual queue capacity is governed
// by the `market.transport.inbound-queue-capacity` configuration key. Set this key based on
// expected burst size and processing latency targets (see Queue Sizing Rationale in build-and-test.md).

// Outbound: one matching thread → one session thread (per session)
SpscArrayQueue<MatchingEvent> outbound = new SpscArrayQueue<>(4096);

// Matching thread drain loop (non-blocking)
while (true) {
    MatchingCommand cmd = inbound.poll();
    if (cmd == null) { /* spin or yield */ continue; }
    process(cmd);
}
```

Both queue types are false-sharing-padded; no lock or CAS on the fast path. Pre-allocated with a power-of-two capacity.

### RFQ Timer Thread Batch Semantics

The `QuoteWindowManager` timer thread runs a tight loop calling `currentTimeMillis()` once per iteration and draining all expired entries from the `PriorityQueue<(expiryMs, rfqId)>` in a single batch before sleeping until the next scheduled expiry. This batching approach prevents timer starvation when multiple RFQs expire at the same millisecond tick and avoids waking the thread for every individual expiry when multiple deadlines have passed.

```java
// Timer thread loop (pseudocode)
while (!shutdown) {
    long now = System.currentTimeMillis();
    while (!deadlines.isEmpty() && deadlines.peek().expiryMs <= now) {
        TimerEntry entry = deadlines.poll();
        rfqTimerCommandPublisher.publish(WINDOW_EXPIRED, entry.rfqId);
    }
    long nextExpiry = deadlines.isEmpty() ? Long.MAX_VALUE : deadlines.peek().expiryMs;
    long sleepMs = Math.max(1, nextExpiry - System.currentTimeMillis());
    LockSupport.parkNanos(sleepMs * 1_000_000L);
}
```

The timer thread does not use `System.nanoTime()` — millisecond granularity is sufficient for quote windows measured in seconds. Synthetic `WINDOW_EXPIRED` commands are pre-allocated objects from a per-thread pool; no allocation occurs in the timer loop.

---

## 4. Agrona CountersManager (Off-Heap Metrics)

```java
// Allocate at startup (market-app wiring)
CountersManager countersManager = new CountersManager(
    new UnsafeBuffer(new byte[METADATA_LENGTH]),  // metadata buffer
    new UnsafeBuffer(new byte[VALUES_LENGTH])      // values buffer
);

// Claim a counter slot per metric (startup only — no runtime allocation)
int fillCounterSlot = countersManager.allocate("matching.fills.total");
int latencyMinSlot  = countersManager.allocate("matching.latency.min.ns");

// Hot-path write (matching thread — no allocation, no synchronisation)
countersManager.setCounterValue(fillCounterSlot, currentFillCount);

// Background read (MetricsReporter thread — volatile-safe)
long fills = countersManager.getCounterValue(fillCounterSlot);
```

Single-writer per counter slot: the matching thread writes, the reporter thread reads. Agrona's volatile-safe protocol ensures the reader sees a consistent value without locks.

---

## 5. Log4j2 Async Appender

```xml
<!-- log4j2.xml -->
<Configuration>
  <Appenders>
    <Async name="AsyncFile">
      <AppenderRef ref="File"/>
    </Async>
  </Appenders>
  <Loggers>
    <Root level="info">
      <AppenderRef ref="AsyncFile"/>
    </Root>
  </Loggers>
</Configuration>
```

The LMAX Disruptor-backed async appender means the calling thread (including the matching thread) never blocks on I/O. Log4j2's `Disruptor` dependency is separate from JCTools; both must be declared in the parent POM.

**All Log4j2 appenders on any path that can be called from the matching thread must be configured with `asyncQueueFullPolicy=Discard`.** If the async ring buffer fills and the queue policy is the default (`ENQUEUE` or `SYNCHRONOUS`), Log4j2 will block the calling thread — including the matching thread — until space is available, directly violating the sub-microsecond latency NFRs in Topology B/C. With `Discard`, the matching thread never blocks on a full queue; the log entry is dropped instead. Set this via the `log4j2.asyncQueueFullPolicy=Discard` system property or the `<AsyncLogger>` / `<AsyncRoot>` `blocking="false"` attribute. Size the async ring buffer large enough that drops are rare under normal operation; monitor `log4j2.discard.count` if exposed via JMX.

---

## 6. Flyway Database Schema

The JDBC config tables are created by Flyway migrations applied at startup:

```sql
-- V1__init_config_tables.sql
CREATE TABLE market_config_properties (
    key   VARCHAR(255) PRIMARY KEY,
    value VARCHAR(1000) NOT NULL
);

CREATE TABLE market_instruments (
    id             INTEGER     PRIMARY KEY,
    symbol         VARCHAR(20) NOT NULL UNIQUE,
    tick_size      INTEGER     NOT NULL,
    min_price      BIGINT,
    max_price      BIGINT,
    min_qty        BIGINT,
    max_qty        BIGINT,
    lot_size       INTEGER,
    pb_enabled     BOOLEAN,
    pb_reference   VARCHAR(20),  -- LAST_TRADE | BEST_OPPOSITE
    pb_width_bps   INTEGER
);

CREATE TABLE market_sessions (
    sender_comp_id       VARCHAR(64) NOT NULL,
    target_comp_id       VARCHAR(64) NOT NULL,
    heartbeat_interval   INTEGER     NOT NULL DEFAULT 30,
    cancel_on_disconnect BOOLEAN     NOT NULL DEFAULT TRUE,
    PRIMARY KEY (sender_comp_id, target_comp_id)
);

CREATE TABLE market_session_instruments (
    sender_comp_id VARCHAR(64) NOT NULL,
    target_comp_id VARCHAR(64) NOT NULL,
    instrument_id  INTEGER     NOT NULL REFERENCES market_instruments(id),
    PRIMARY KEY (sender_comp_id, target_comp_id, instrument_id),
    FOREIGN KEY (sender_comp_id, target_comp_id)
        REFERENCES market_sessions(sender_comp_id, target_comp_id)
);

-- V2__add_reference_prices.sql
CREATE TABLE market_reference_prices (
    instrument_id      INTEGER     NOT NULL PRIMARY KEY REFERENCES market_instruments(id),
    clob_last_px       BIGINT      NOT NULL,
    rfq_last_px        BIGINT,
    last_update_source VARCHAR(4)  NOT NULL,  -- 'CLOB' or 'RFQ'
    updated_at         TIMESTAMP   NOT NULL DEFAULT CURRENT_TIMESTAMP
);
```

Example seed data for a single instrument and two sessions:

```sql
INSERT INTO market_config_properties (key, value) VALUES
  ('market.topology',                              'SINGLE_PROCESS'),
  ('market.matching.thread-count',                 '4'),
  ('market.matching.cancel-replace-priority',      'RESET_ON_ANY_CHANGE'),
  ('market.matching.self-match-prevention',        'NONE'),
  ('market.matching.market-order-no-liquidity',    'CANCEL'),
  ('market.matching.market-order-price-protection','NONE'),
  ('market.order-entry.port',                      '9876'),
  ('market.market-data.port',                      '9877'),
  ('market.market-data.depth',                     '1'),
  ('market.transport.type',                        'IN_PROCESS'),
  ('market.codec.type',                            'SBE'),
  ('market.metrics.enabled',                       'true'),
  ('market.persistence.enabled',                   'false'),
  ('market.sessions.heartbeat-policy',             'SERVER_WINS'),
  ('market.sessions.seq-num-reset-policy',         'CONTINUE'),
  ('market.sessions.double-logon-policy',          'FORCE_LOGOUT_OLD'),
  ('market.sessions.min-heartbeat-interval',       '5'),
  ('market.session.store-type',                    'FILE'),
  ('market.session.store-path',                    './data/sessions'),
  ('market.session.log-path',                      './logs/sessions');

INSERT INTO market_instruments
    (id, symbol, tick_size, min_price, max_price, min_qty, max_qty, lot_size,
     pb_enabled, pb_reference, pb_width_bps) VALUES
  (1, 'AAPL', 100000, 100000, 999999000000000, 1, 1000000, 1, TRUE, 'BEST_OPPOSITE', 300),  -- raw × 10⁹ (ADR 046)
  (2, 'MSFT', 1, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL);

INSERT INTO market_sessions
    (sender_comp_id, target_comp_id, heartbeat_interval, cancel_on_disconnect) VALUES
  ('MARKET', 'CLIENT1', 30, TRUE),
  ('MARKET', 'CLIENT2', 10, FALSE);

INSERT INTO market_session_instruments
    (sender_comp_id, target_comp_id, instrument_id) VALUES
  ('MARKET', 'CLIENT2', 1),  -- CLIENT2 restricted to AAPL and MSFT
  ('MARKET', 'CLIENT2', 2);
-- CLIENT1 has no rows → all instruments permitted
```

```sql
-- V3__add_firm_config.sql
CREATE TABLE market_firm_config (
    firm_id    VARCHAR(64)   NOT NULL,
    config_key VARCHAR(64)   NOT NULL,
    value      VARCHAR(255)  NOT NULL,
    PRIMARY KEY (firm_id, config_key)
);
-- Supported config_key values:
--   max-firm-open-exposure   (long)    Per-firm aggregate open exposure cap (N-2F)
--   max-orders-per-second    (integer) Per-firm message rate limit (R-1F)
--   max-order-notional       (long)    Per-firm per-order notional cap (N-1, RF-N-1D)
```

Example seed data:

```sql
INSERT INTO market_firm_config (firm_id, config_key, value) VALUES
  ('PRIME_DEALER',   'max-firm-open-exposure',  '50000000'),
  ('PRIME_DEALER',   'max-orders-per-second',   '500'),
  ('PRIME_DEALER',   'max-order-notional',      '5000000'),
  ('PROP_DESK',      'max-firm-open-exposure',  '0'),        -- no cap
  ('RETAIL_BROKER',  'max-orders-per-second',   '50'),
  ('RETAIL_BROKER',  'max-order-notional',      '100000');
```

`market_firm_config` is read at startup by `FirmConfigLoader` when `market.config.source=JDBC`. All rows are loaded into an in-memory `LongObjectHashMap<FirmConfig>` keyed on `firmId` (resolved from `FirmRegistry`). Live updates require process restart unless the Admin API live-reload is used (Feature 021).

---

## 7. Micrometer Registry Setup

`MetricsConfiguration` in `market-app` owns the Agrona `CountersManager` and the `MetricsReporter` bridge. It does **not** create any Micrometer registry beans — those are provided by optional backend modules via Spring Boot auto-configuration.

```java
@Configuration
@ConditionalOnProperty(name = "market.metrics.enabled", havingValue = "true")
public class MetricsConfiguration {

    @Bean
    public CountersManager countersManager() {
        return new CountersManager(...);
    }

    // No registry beans here — planned market-metrics-* modules (not yet built)
}
```

Each metrics export backend lives in its own Maven module with a Spring Boot auto-configuration class. Only the module on the classpath is loaded — no unused registry drivers are instantiated.

```
market-metrics-prometheus/   (planned — not yet built)
  @ConditionalOnProperty(name = "market.metrics.export.type", havingValue = "prometheus")
  → creates PrometheusMeterRegistry bean

market-metrics-statsd/   (planned — not yet built)
  @ConditionalOnProperty(name = "market.metrics.export.type", havingValue = "statsd")
  → creates StatsdMeterRegistry bean
```

Multiple backends can be active simultaneously by including multiple modules and using a list-valued config:

```yaml
market:
  metrics:
    enabled: true
    export:
      types: [prometheus, statsd]   # activates all matching modules
```

Each auto-configuration class uses `@ConditionalOnProperty(name = "market.metrics.export.types")` with a custom `Condition` that checks list membership, or individual modules can use `@ConditionalOnClass` to activate when on the classpath. The registry beans are automatically added to Micrometer's `CompositeMeterRegistry` by Spring Boot Actuator.

---

## 8. Valid Configuration Enum Values

| Config key | Valid values |
|------------|-------------|
| `market.topology` | `SINGLE_PROCESS`, `MULTI_PROCESS_LOCAL`, `MULTI_MACHINE` |
| `market.transport.type` | `IN_PROCESS`, `SOCKET`, `HIGH_PERF` |
| `market.codec.type` | `SBE`, `TEXT` (ignored when transport is `IN_PROCESS`) |
| `market.matching.cancel-replace-priority` | `RESET_ON_ANY_CHANGE`, `PRESERVE_ON_DECREASE_ONLY` |
| `market.matching.self-match-prevention` | `NONE`, `CANCEL_AGGRESSIVE`, `CANCEL_RESTING`, `CANCEL_BOTH` |
| `market.matching.market-order-no-liquidity` | `CANCEL`, `HOLD`, `REJECT_IF_EMPTY` |
| `market.matching.market-order-price-protection` | `NONE`, `COLLAR` |
| `market.matching.market-order-collar.reference` | `LAST_TRADE`, `BEST_OPPOSITE` |
| `market.pre-trade.price-band.reference` | `LAST_TRADE`, `BEST_OPPOSITE` |
| `market.pre-trade.trading-hours.timezone` | Any `java.time.ZoneId` string (e.g. `UTC`, `America/New_York`) |
| `market.config.source` | `YAML`, `JDBC` |
| `market.sessions.heartbeat-policy` | `SERVER_WINS`, `CLIENT_WINS` |
| `market.sessions.seq-num-reset-policy` | `CONTINUE`, `RESET_ON_LOGON`, `HONOR_RESET_FLAG` |
| `market.sessions.double-logon-policy` | `FORCE_LOGOUT_OLD`, `REJECT_NEW` |
| `market.session.store-type` | `FILE`, `MEMORY` |
| `market.rfq.quote-window.default-type` | `TIMER`, `MIN_DEALER`, `REQUESTER_CLOSE`, `FIRST_RESPONSE` |
| `market.rfq.quote-type.default-value` | `INDICATIVE`, `TRADEABLE` |
| `market.rfq.quote-selection.strategy` | `BEST_PRICE`, `BEST_PRICE_AND_SIZE`, `WEIGHTED` |
| `market.rfq.anonymization.strategy` | `FULL_DISCLOSURE`, `ANONYMOUS`, `POST_TRADE` |
| `market.session.reference-price.store-type` | `NONE`, `FILE`, `JDBC` |
| `market.rfq.execution-mode` | `EXPLICIT`, `AUTO_BEST` |
| `market.rfq.selection-timeout-seconds` | Integer ≥ 0; `0` = disabled (no selection timeout in QUOTES_PRESENTED) |
| `market.metrics.export.statsd.flavor` | `DATADOG`, `STATSD`, `TELEGRAF` (configured within `market-metrics-statsd` module) |
| `market.matching.market-order-collar.width-bps` | Integer ≥ 1; required when `market.matching.market-order-price-protection=COLLAR`; `0` is rejected at startup (see §9 validator and Feature 001 Rule R9) |

## 9. Config Validation at Startup

`MarketConfigValidator` (in `market-app`) runs during `ApplicationContext` refresh, before any matching or session components start. It validates all loaded config and fails the process with a descriptive error if any constraint is violated. This catches misconfiguration early rather than at runtime.

| Constraint | Condition | Error |
|-----------|-----------|-------|
| Collar width-bps range | `market-order-price-protection=COLLAR` and `market-order-collar.width-bps < 1` | `"Collar width-bps must be ≥ 1; zero-width collar is not permitted (use market-order-price-protection=NONE to disable)"` |
| Price band width-bps range | `price-band.enabled=true` and `price-band.width-bps < 1` | `"Price band width-bps must be ≥ 1; zero-width band is not permitted (disable price-band instead)"` |
| Pool size vs max resting | `order-state-pool-size < max-resting-orders` | `"order-state-pool-size must be ≥ max-resting-orders"` |
| Reference price file path required | `reference-price.store-type=FILE` and `file-path` absent | `"reference-price.file-path is required when store-type=FILE"` |
| Feature catalog dependency rules (D-01..D-24) | Any catalog dependency rule violated | `"D-NN: <rule statement>. <one-sentence remediation>"` (one error per violated rule). Example: `"D-09: MASS_QUOTE is enabled but RFQ is disabled. Add RFQ to market.features.quote-management."` |
| Misspelt feature enum value | A YAML string under `market.features.*` does not match any constant in the relevant enum | `"Unknown value 'X' for market.features.<category>; legal values: [LIMIT, MARKET, STOP, STOP_LIMIT, ICEBERG, PEGGED, ...]"` |
| Legacy feature alias contradiction | A legacy key (`market.rfq.enabled`, etc.) is `true` and the corresponding `market.features.*` entry is *explicitly* empty (R-07 conflict) | `"Configuration contradiction: legacy market.rfq.enabled=true conflicts with market.features.quote-management not containing RFQ. Remove the legacy key."` |

| Admin REST bind-address wildcard | `market.topology` is `MULTI_PROCESS_LOCAL` or `MULTI_MACHINE` and `market.admin.rest.bind-address` resolves to `0.0.0.0` or `::` | `"Admin REST bind-address must not be a wildcard (0.0.0.0 or ::) in Topology B/C — bind to a management network interface"` |
| mTLS truststore required | `market.tls.require-client-cert=true` and `market.tls.truststore-path` is absent | `"market.tls.truststore-path is required when require-client-cert is true"` |
| Admin transport TLS in Topology C | `market.topology=MULTI_MACHINE` and `market.admin.transport.tls.enabled=false` | WARN: `"Admin transport TLS is disabled in Topology C (multi-machine) — admin commands will traverse the network unencrypted. Set market.admin.transport.tls.enabled=true for production deployments"` |

Additional validations (enum values, required keys when a feature is active) follow the same pattern. All validations run as a batch; all failures are reported together.
