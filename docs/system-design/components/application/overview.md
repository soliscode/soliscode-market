# Application (market-app) — Overview

> Responsibilities, boundaries, and interfaces for the Application layer.

---

## 1. Responsibility

Spring Boot entry point and wiring. All dependency injection, scheduling, and infrastructure setup lives here. Domain modules remain annotation-free.

## 2. Interfaces

### Provided

| Interface | Description |
|-----------|-------------|
| Spring Boot application entry point | Starts the application; selects the active profile from `market.topology` |
| Health and metrics endpoints | Exposed via Spring Boot Actuator |
| Configuration loading | Loads and validates all `market.*` configuration from YAML file or JDBC |

### Consumed

| Interface | Provider | Description |
|-----------|----------|-------------|
| All domain module beans | `market-session`, `market-matching`, `market-rfq`, `market-marketdata`, `market-audit`, `market-sequencer`, `market-transport` | Wired together with topology-specific `@Configuration` classes |
| `market.topology` config | Configuration source | Determines which transport and codec implementations to wire |

## 3. Boundaries

- **Owns:** Spring Boot lifecycle, dependency injection wiring, topology-specific `@Configuration` classes, configuration loading and validation, scheduled background tasks (metrics, snapshots, trading schedule), health indicators
- **Does not own:** Business logic, domain types, matching logic, FIX session management, transport implementations (those are owned by their respective modules)

## 4. Internal Structure

| Component | Responsibility |
|-----------|---------------|
| `MarketApplication` | `@SpringBootApplication` entry point; sets active Spring profile from `market.topology` |
| `TopologyAConfiguration` | `@Configuration @Profile("topology-a")`; wires `InProcessTransport`; no codec |
| `TopologyBCConfiguration` | `@Configuration` for topology-b/c; wires `SocketTransport`/`HighPerfTransport`, `DurableTransport`, `SbeCodec` |
| `MarketProperties` | Typed record holding all `market.*` config |
| `MarketConfigLoader` | Interface with two implementations: `YamlMarketConfigLoader` and `JdbcMarketConfigLoader` |
| `YamlMarketConfigLoader` | Active when `market.config.source=YAML` (default) |
| `JdbcMarketConfigLoader` | Active when `market.config.source=JDBC`; reads four config tables via `JdbcTemplate` |
| `MarketConfigRepository` | JDBC operations; not instantiated when source is YAML |
| `MetricsConfiguration` | Allocates Agrona `CountersManager`; does not create registry beans (those are provided by `market-metrics-*` modules) |
| `MetricsReporter` | `@Scheduled`; reads Agrona counter slots; updates Micrometer; not created when disabled |
| `SnapshotScheduler` | `@Scheduled`; triggers `SnapshotWriter`; conditional on `persistence.enabled=true` |
| `TradingScheduler` | Two `@Scheduled` cron tasks (open, close); not created when trading-hours not configured |
| `RecoveryHealthIndicator` | `HealthIndicator`; reports `DOWN` until matching layer signals recovery complete |

## 5. Key Invariants

- Domain modules (`market-session`, `market-matching`, `market-rfq`) remain annotation-free; no Spring/framework imports outside `market-app`
- FIX logon requests are gated until the matching layer signals crash recovery is complete
- Configuration is loaded and validated before any domain module is started

## 6. Dependencies

| Dependency | Type | Notes |
|-----------|------|-------|
| Spring Boot | Compile | Application framework, DI, scheduling, Actuator |
| `market-api` | Compile | Domain types and interfaces |
| `market-transport` | Compile | Transport and codec implementations |
| `market-session` | Compile | FIX session layer beans |
| `market-matching` | Compile | Matching layer beans |
| `market-rfq` | Compile | RFQ layer beans |
| `market-marketdata` | Compile | Market data layer beans |
| `market-audit` | Compile | Audit layer beans |
| `market-sequencer` | Compile | Sequencer beans |
| Agrona | Runtime | `CountersManager` for metrics |
| Micrometer | Runtime | Metrics reporting |

---

**Key Classes:** See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) §2 (market-app).

**Spring Patterns:** See [../../../tech-design/reference/framework-patterns.md](../../../tech-design/reference/framework-patterns.md) §1 for `@Configuration`, `@Bean`, `@Scheduled`, `@ConditionalOnProperty`, and `@Retryable` usage patterns.
