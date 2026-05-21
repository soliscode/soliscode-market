# Component: Application (market-app)

> Spring Boot entry point and wiring. All dependency injection, scheduling, and infrastructure setup lives here. Domain modules remain annotation-free.

## Responsibilities

- Start the Spring Boot application; select the active profile from `market.topology`
- Wire all layers together with the configured transport and codec (topology-specific `@Configuration` classes)
- Load and validate all `market.*` configuration from the selected source (YAML file or JDBC)
- Drive periodic background tasks: metrics reporting, snapshot writing, trading schedule
- Expose health and metrics endpoints via Spring Boot Actuator
- Gate FIX logon requests until the matching layer signals crash recovery is complete

## Component Breakdown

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

## Key Classes

See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) §2 (market-app).

## Spring Patterns

See [../../../tech-design/reference/framework-patterns.md](../../../tech-design/reference/framework-patterns.md) §1 for `@Configuration`, `@Bean`, `@Scheduled`, `@ConditionalOnProperty`, and `@Retryable` usage patterns.
