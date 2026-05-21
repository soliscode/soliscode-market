# Build and Test

> Maven commands, module graph, and test execution guide. For class locations, see [java-conventions.md](java-conventions.md). For dependency versions, see [dependency-management.md](dependency-management.md).

---

## 1. Maven Commands

All commands run from `market/`:

```bash
# Compile all modules
mvn compile

# Package (creates target/*.jar per module)
mvn package

# Run the application
mvn exec:java -Dexec.mainClass="com.soliscode.MarketApplication"

# Clean build artifacts
mvn clean

# Run all tests
mvn test

# Run a single test class
mvn test -Dtest=ClobMatchingEngineTest

# Run a single test method
mvn test -Dtest=ClobMatchingEngineTest#priceTimePriority

# Run JMH benchmarks (after package)
java -jar market-matching/target/benchmarks.jar -f 1 -wi 5 -i 10
```

---

## 2. Module Dependency Graph

```mermaid
graph TD
    market_transport["market-transport"] --> market_api["market-api"]
    market_session["market-session"] --> market_api
    market_sequencer["market-sequencer"] --> market_api
    market_sequencer --> market_transport
    market_matching["market-matching"] --> market_api
    market_rfq["market-rfq"] --> market_api
    market_marketdata["market-marketdata"] --> market_api
    market_audit["market-audit"] --> market_api
    market_sink_questdb["market-sink-questdb"] --> market_marketdata
    market_sink_timescaledb["market-sink-timescaledb"] --> market_marketdata
    market_sink_influxdb["market-sink-influxdb"] --> market_marketdata
    market_app["market-app"] --> market_session
    market_app --> market_sequencer
    market_app --> market_matching
    market_app --> market_rfq
    market_app --> market_marketdata
    market_app --> market_audit
    market_app --> market_transport
    market_app -.-> market_sink_questdb
    market_app -.-> market_sink_timescaledb
    market_app -.-> market_sink_influxdb
    market_metrics_prometheus["market-metrics-prometheus"] --> market_api
    market_metrics_statsd["market-metrics-statsd"] --> market_api
    market_app -.-> market_metrics_prometheus
    market_app -.-> market_metrics_statsd
    market_admin["market-admin"] --> market_api
    market_admin --> market_transport
```

`market-session`, `market-matching`, and `market-rfq` depend only on `market-api`. They never reference a `Transport` or `Codec` implementation — those are injected by `market-app` at startup. This is the compile-time enforcement of the layer-decoupling rule.

`market-sequencer` is the sole exception: it depends on both `market-api` and `market-transport` because it wraps Chronicle Queue directly via `SequencerLogTransport` (see [ADR 010](../design/system/decisions/010-sequencer.md)).

`market-admin` depends on `market-api` and `market-transport` (for `AdminTransport` and SBE-encoded admin messages). It does not depend on any business-logic module — consistent with the layer isolation laws. In Topology A, `market-admin` components are embedded in `market-app`.

---

## 3. Persistence Modules (Optional)

`CommandLogWriter`, `EventLogWriter`, `SnapshotWriter`, `SnapshotLoader`, `CommandLogReplayer`, and `WatermarkStore` live inside `market-matching`. They depend on Chronicle Queue, which is declared as an **optional dependency** of `market-matching` (present at runtime only in Topology B/C). The `market-app` module conditionally activates persistence components via `@ConditionalOnProperty(name = "market.persistence.enabled", havingValue = "true")`; persistence beans are not instantiated in Topology A.

The `OrderContextStore` persistence log in `market-session` follows the same Chronicle Queue pattern. On restart, the store is **fully** rebuilt by replaying the log from the beginning (hard requirement, P-08 — partial recovery is not acceptable). After the store rebuild, the session layer reads the matching-layer event log from its last watermark position to catch up on fills that arrived during the outage, then gates Logon requests until both replay steps are complete.

---

## 3a. Time-Series Sink Modules (Optional)

Three optional sink modules implement the `TimeSeriesSink` interface from `market-marketdata`. Each module is independent — only the module on the classpath is loaded at runtime via Spring Boot auto-configuration (`@ConditionalOnProperty`). Dashed arrows in the dependency graph indicate optional runtime dependencies.

| Module | Database | Test Approach | Docker Required? |
|--------|----------|---------------|-----------------|
| `market-sink-questdb` | QuestDB (ILP) | Embedded `CairoEngine` — in-process, sub-second startup | No |
| `market-sink-timescaledb` | TimescaleDB (JDBC) | Testcontainers with `timescaledb/timescaledb:latest-pg16` | Yes |
| `market-sink-influxdb` | InfluxDB OSS v2 (HTTP) | Testcontainers with `influxdb:2.7` | Yes |

To include a sink, add the module as a dependency of `market-app`:

```xml
<!-- market-app/pom.xml — include exactly one -->
<dependency>
  <groupId>com.soliscode</groupId>
  <artifactId>market-sink-questdb</artifactId>
  <optional>true</optional>
</dependency>
```

The sink activates when `market.market-data.sink.enabled=true` and `market.market-data.sink.type` matches the module's auto-configuration property value (`questdb`, `timescaledb`, or `influxdb`).

---

## 3b. Metrics Backend Modules (Optional)

Metrics export backends follow the same auto-configuration pattern as time-series sinks. Each backend is an independent Maven module; only the module(s) on the classpath are loaded. Multiple backends can be active simultaneously.

| Module | Backend | Registry |
|--------|---------|----------|
| `market-metrics-prometheus` | Prometheus pull (served at `/actuator/prometheus`) | `PrometheusMeterRegistry` |
| `market-metrics-statsd` | StatsD push (UDP datagrams) | `StatsdMeterRegistry` |

To include a backend, add the module as a dependency of `market-app`:

```xml
<!-- market-app/pom.xml — include one or both -->
<dependency>
  <groupId>com.soliscode</groupId>
  <artifactId>market-metrics-prometheus</artifactId>
  <optional>true</optional>
</dependency>
```

Each module's auto-configuration creates the registry bean when it detects itself on the classpath. Spring Boot Actuator's `CompositeMeterRegistry` automatically aggregates all registry beans. `MetricsConfiguration` in `market-app` owns only the Agrona `CountersManager` and `MetricsReporter` bridge — it does not create any registry beans.

---

## 4. SBE Code Generation

SBE codecs are generated from an XML schema by a Maven plugin configured in `market-transport/pom.xml`:

```xml
<plugin>
  <groupId>uk.co.real_logic</groupId>
  <artifactId>sbe-tool</artifactId>
  <executions>
    <execution>
      <phase>generate-sources</phase>
      ...
    </execution>
  </executions>
</plugin>
```

Generated sources land in `market-transport/target/generated-sources/`. The schema source lives in `market-transport/src/main/resources/`.

---

## 5. Test Framework

| Concern | Library |
|---------|---------|
| Test runner | JUnit 5 (Jupiter) |
| Assertions | AssertJ |
| Mocking | Mockito |
| Benchmarks | JMH |
| In-memory DB (tests) | H2 (test scope only) |

**H2:** Declared with `test` scope; never included in production builds. Production JDBC config requires PostgreSQL to be reachable at startup.

**JMH:** Benchmarks live in `market-matching`. Run after `mvn package` with the shaded benchmark JAR.

---

## 6. Configuration for Development

### Topology A (single process, no DB, no persistence)

```yaml
# application.yml
market:
  config:
    source: YAML
  topology: SINGLE_PROCESS
  transport:
    type: IN_PROCESS
  persistence:
    enabled: false
  metrics:
    enabled: false
  order-entry:
    port: 9876
  market-data:
    port: 9877
    depth: 1
  instruments:
    - id: 1
      symbol: AAPL
      tick-size: 1
  sessions:
    - sender-comp-id: MARKET
      target-comp-id: CLIENT1
      cancel-on-disconnect: true
      allowed-instruments: "*"
```

### JDBC Config (multi-process topologies)

```yaml
# bootstrap section (always YAML)
market:
  config:
    source: JDBC
    datasource:
      url: jdbc:postgresql://localhost:5432/market
      username: market_user
      password: secret
```

All `market.*` properties except `market.config.*` are then read from the `market_config_properties`, `market_instruments`, `market_sessions`, and `market_session_instruments` tables. Flyway migrations create the schema on startup.

### Multi-Process Profile Override

```yaml
# application-multi-process.yml
market:
  topology: MULTI_PROCESS_LOCAL
  transport:
    type: SOCKET
    matching-host: localhost
    matching-port: 7001
    market-data-host: localhost
    market-data-port: 7002
  codec:
    type: TEXT
  persistence:
    enabled: true
```

Activate with `spring.profiles.active=multi-process`.
