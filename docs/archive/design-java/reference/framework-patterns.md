# Framework Patterns

> Java/Spring/library-specific implementation patterns. For language-agnostic concepts, see [../design/system/](../design/system/). For class locations, see [java-conventions.md](java-conventions.md).

---

## 1. Spring Boot Application Structure

All Spring annotations are confined to `market-app`. Domain modules (`market-session`, `market-matching`, etc.) are annotation-free.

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
    List<SessionConfig> sessions
) { ... }
```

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

```java
@Retryable(maxAttempts = 10, backoff = @Backoff(delay = 1000, multiplier = 2))
public void connect() { ... }
// Eliminates hand-rolled retry loops; configured via Spring Retry
```

---

## 2. SBE Wire Format

SBE (Simple Binary Encoding) codecs are generated from an XML schema at build time. The schema is the source of truth.

### MatchingCommand SBE Schema (key fields)

```xml
<sbe:messageSchema ...>
  <types>
    <type name="templateId" primitiveType="uint8"/>
    ...
  </types>
  <sbe:message name="MatchingCommand" id="1" ...>
    <field name="templateId" id="1" type="uint8"/>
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
    <!-- padding to 72 bytes -->
  </sbe:message>
  ...
</sbe:messageSchema>
```

### Zero-Copy Usage Pattern

```java
// Pre-allocate buffers at startup (no per-call allocation)
private final UnsafeBuffer commandBuffer = new UnsafeBuffer(new byte[48]);
private final MatchingCommandEncoder encoder = new MatchingCommandEncoder();

// Encode on each call (no allocation)
public void send(MatchingCommand cmd) {
    encoder.wrap(commandBuffer, 0);
    encoder.templateId(1);
    encoder.orderId(cmd.orderId());
    // ... etc.
    transport.send(commandBuffer);
}
```

### templateId Routing

- `MatchingCommand.templateId`: 1=NewOrder, 2=Cancel, 3=CancelReplace, 4=CancelAll
- `MatchingEvent.templateId`: 1=ExecReport, 2=BookChanged (off-path queue), 3=PriceReference (session SPSC)

---

## 3. JCTools Queue Usage

```java
// Inbound: multiple session threads → one matching thread
MpscArrayQueue<MatchingCommand> inbound = new MpscArrayQueue<>(4096);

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
  ('topology',                              'SINGLE_PROCESS'),
  ('matching.thread-count',                 '4'),
  ('matching.cancel-replace-priority',      'RESET_ON_ANY_CHANGE'),
  ('matching.self-match-prevention',        'NONE'),
  ('matching.market-order-no-liquidity',    'CANCEL'),
  ('matching.market-order-price-protection','NONE'),
  ('order-entry.port',                      '9876'),
  ('market-data.port',                      '9877'),
  ('market-data.depth',                     '1'),
  ('transport.type',                        'IN_PROCESS'),
  ('codec.type',                            'SBE'),
  ('metrics.enabled',                       'true'),
  ('persistence.enabled',                   'false'),
  ('sessions.heartbeat-policy',             'SERVER_WINS'),
  ('sessions.seq-num-reset-policy',         'CONTINUE'),
  ('sessions.double-logon-policy',          'FORCE_LOGOUT_OLD'),
  ('sessions.min-heartbeat-interval',       '5'),
  ('session.store-type',                    'FILE'),
  ('session.store-path',                    './data/sessions'),
  ('session.log-path',                      './logs/sessions');

INSERT INTO market_instruments
    (id, symbol, tick_size, min_price, max_price, min_qty, max_qty, lot_size,
     pb_enabled, pb_reference, pb_width_bps) VALUES
  (1, 'AAPL', 1, 1, 9999990000, 1, 1000000, 1, TRUE, 'BEST_OPPOSITE', 300),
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

    // No registry beans here — provided by market-metrics-* modules
}
```

Each metrics export backend lives in its own Maven module with a Spring Boot auto-configuration class. Only the module on the classpath is loaded — no unused registry drivers are instantiated.

```
market-metrics-prometheus/
  @ConditionalOnProperty(name = "market.metrics.export.type", havingValue = "prometheus")
  → creates PrometheusMeterRegistry bean

market-metrics-statsd/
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
| `market.rfq.quote-type.default` | `INDICATIVE`, `TRADEABLE` |
| `market.rfq.quote-selection.strategy` | `BEST_PRICE`, `BEST_PRICE_AND_SIZE`, `WEIGHTED` |
| `market.rfq.anonymization.strategy` | `FULL_DISCLOSURE`, `ANONYMOUS`, `POST_TRADE` |
| `market.session.reference-price.store-type` | `NONE`, `FILE`, `JDBC` |
| `market.rfq.execution-mode` | `EXPLICIT`, `AUTO_BEST` |
| `market.rfq.selection-timeout-seconds` | Integer ≥ 0; `0` = disabled (no selection timeout in QUOTES_PRESENTED) |
| `market.metrics.export.statsd.flavor` | `DATADOG`, `STATSD`, `TELEGRAF` (configured within `market-metrics-statsd` module) |

## 9. Config Validation at Startup

`MarketConfigValidator` (in `market-app`) runs during `ApplicationContext` refresh, before any matching or session components start. It validates all loaded config and fails the process with a descriptive error if any constraint is violated. This catches misconfiguration early rather than at runtime.

| Constraint | Condition | Error |
|-----------|-----------|-------|
| Collar width-bps range | `market-order-price-protection=COLLAR` and `market-order-collar.width-bps < 1` | `"Collar width-bps must be ≥ 1; zero-width collar is not permitted (use market-order-price-protection=NONE to disable)"` |
| Price band width-bps range | `price-band.enabled=true` and `price-band.width-bps < 1` | `"Price band width-bps must be ≥ 1; zero-width band is not permitted (disable price-band instead)"` |
| Pool size vs max resting | `order-state-pool-size < max-resting-orders` | `"order-state-pool-size must be ≥ max-resting-orders"` |
| Reference price file path required | `reference-price.store-type=FILE` and `file-path` absent | `"reference-price.file-path is required when store-type=FILE"` |

Additional validations (enum values, required keys when a feature is active) follow the same pattern. All validations run as a batch; all failures are reported together.
