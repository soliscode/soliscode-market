# Dependency Management

> Library choices, versions, and rationale. For build commands and module graph, see [build-and-test.md](build-and-test.md).

---

## 1. Tech Stack

| Concern | Library / Version | Notes |
|---------|-------------------|-------|
| Language | Java 25 | |
| Build | Maven 3.9+ | Multi-module |
| Application framework | Spring Boot 3.x (`spring-boot-starter`, `spring-boot-starter-actuator`, `spring-boot-starter-webflux`) | Lifecycle, DI, config binding, scheduled tasks, Actuator |
| FIX session | QuickFIX/J 2.x | FIX 4.4 session state, sequence numbers, heartbeats |
| Lock-free queues | JCTools (latest) | `MpscArrayQueue`, `SpscArrayQueue` for in-process transport |
| Binary encoding | Real Logic SBE + Agrona | SBE generates Java codecs from XML schema; Agrona provides `DirectBuffer` |
| High-perf transport | Aeron (optional) | Real Logic Aeron IPC / UDP for `HighPerfTransport`; shares Agrona dependency |
| Durable transport / persistence | Chronicle Queue (Real Logic) | Memory-mapped persisted ring buffer; command log and event log; not used in Topology A |
| Config parsing | Jackson Databind | Spring Boot transitive dependency; used in `TextCodec` |
| Lease coordination | etcd (single-node or cluster) + jetcd (`io.etcd:jetcd-core`) | TTL-based lease and fencing token for matching-layer and RFQ-layer primary/standby; not used in Topology A |
| Transport reconnection | Spring Retry (`spring-retry`) | `@Retryable` with `ExponentialBackOffPolicy` on transport connection establishment |
| Logging | SLF4J + Log4j2 | Log4j2 async appender (LMAX Disruptor-backed) for allocation-free hot-path logging |
| Unit testing | JUnit 5 (Jupiter) | |
| Assertions | AssertJ | |
| Mocking | Mockito | |
| Benchmarking | JMH | Throughput and latency benchmarks for matching engine |
| Metrics facade | Micrometer Core (via Actuator) | `CompositeMeterRegistry` auto-configured by Actuator; registry implementations provided by optional `market-metrics-*` modules |
| Metrics — Prometheus | `micrometer-registry-prometheus` | Optional; provided by `market-metrics-prometheus` module; loaded only when on classpath |
| Metrics — StatsD | `micrometer-registry-statsd` | Optional; provided by `market-metrics-statsd` module; loaded only when on classpath |
| Config DB access | Spring JDBC (`spring-boot-starter-data-jdbc`) | `JdbcTemplate` in `JdbcMarketConfigLoader`; only active when `market.config.source: JDBC` |
| Config DB schema | Flyway (`flyway-core`) | Idempotent migrations for `market_config_properties`, `market_instruments`, `market_sessions`, `market_session_instruments` |
| Production DB | PostgreSQL driver (`postgresql`, runtime scope) | Target database for JDBC config source in production |
| Development / test DB | H2 (test scope) | In-memory; loaded with the same Flyway migrations; test scope only |

---

## 2. Dependency Notes

- **Aeron** depends on Agrona, so adding `HighPerfTransport` does not introduce a second Agrona dependency.
- **SBE's code generator** runs as a Maven plugin at `generate-sources`; generated sources live in `market-transport/target/generated-sources/`.
- **Log4j2's async appender** requires its own LMAX Disruptor dependency; this is separate from JCTools.
- **Spring Boot** brings Jackson Databind as a transitive dependency; no separate Jackson declaration is needed for `TextCodec`.
- **`spring-boot-starter-webflux`** brings Reactor Netty, which serves the management endpoints; the main application does not use reactive programming — Netty is used solely for the management server.
- **`spring-boot-starter-data-jdbc`** and all database dependencies are conditional; they are present in the classpath but the `DataSource` bean is only created when `market.config.source: JDBC` is set.
- **H2** is declared with `test` scope so it is never included in production builds; production JDBC config requires PostgreSQL to be reachable at startup.
- **Chronicle Queue** is an optional dependency of `market-matching`; present at runtime only in Topology B/C (controlled by `market.persistence.enabled`).
- **jetcd** is an optional dependency of `market-matching`; present at runtime only in Topology B/C (controlled by `market.lease.type`). In Topology A the `InMemoryLeaseManager` is used and no etcd connection is established.
- **Agrona** is a transitive dependency of both SBE and Chronicle Queue; no separate Agrona declaration is needed.

---

## 3. Library Choice Rationale

| Library | Rationale |
|---------|-----------|
| QuickFIX/J | Battle-tested FIX 4.4 library; handles session state, sequence numbers, and message parsing; reduces implementation risk vs. rolling a custom FIX engine |
| JCTools | Production-grade lock-free queue implementations (`MpscArrayQueue`, `SpscArrayQueue`); widely used in trading systems; Agrona is an indirect dependency anyway |
| SBE + Agrona | Binary encoding specifically designed for trading systems; zero-copy flyweight codec; ~64 bytes per command vs. 200–500 for FIX text; generator eliminates hand-coded serialisation |
| Aeron | Industry-standard high-performance messaging for IPC and UDP; designed for financial use cases; shares Agrona dependency |
| Chronicle Queue | Memory-mapped persisted ring buffer that fits the pluggable `Transport` abstraction as `DurableTransport`; already an indirect dependency via Agrona/SBE |
| Micrometer | Decouples instrumentation call sites from export backends; Prometheus and StatsD can be simultaneously active; each backend is an optional module loaded via Spring Boot auto-configuration — adding a new backend requires only a new module, no changes to `market-app` |
| Spring Boot | Handles application lifecycle, DI wiring, config binding, and periodic tasks; Actuator replaces a custom Prometheus HTTP server and adds health endpoints; domain modules remain annotation-free — all Spring wiring is confined to `market-app` |
| etcd + jetcd | etcd TTL leases map directly to the `LeaseManager` interface; revision numbers serve as native fencing tokens with no additional implementation; lighter to operate than ZooKeeper (no JVM, no ensemble minimum for single-node); a single local etcd instance suffices for Topology B, a three-node cluster for Topology C |
| PostgreSQL / H2 | PostgreSQL is the production database for JDBC config source in multi-process deployments; H2 is test-only, eliminating the need to run PostgreSQL in CI |
