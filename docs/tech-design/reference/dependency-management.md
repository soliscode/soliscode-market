# Electronic Market — Dependency Management

> Versions, policies, and update strategy. For build commands and module graph, see [build-and-test.md](build-and-test.md).

---

## 1. Dependency Table

| Dependency | Version | Module(s) | Purpose | License |
|-----------|---------|-----------|---------|---------|
| Java | 25 | All | Language runtime | GPL v2 + CE |
| Maven | 3.9+ | All | Multi-module build | Apache 2.0 |
| Spring Boot (`spring-boot-starter`, `spring-boot-starter-actuator`, `spring-boot-starter-webflux`) | 3.x | market-app | Lifecycle, DI, config binding, scheduled tasks, Actuator | Apache 2.0 |
| QuickFIX/J | 2.x | market-session, market-admin, market-app, market-test-support, market-system-tests | FIX 4.4 session state, sequence numbers, heartbeats. **Being migrated out** under ADR 032 (T-0119 → T-0124). New code should not introduce QFJ imports; existing code is migrated phase-by-phase. After T-0122 the dependency is **session-layer-only** — `market-marketdata` has zero QFJ imports and no QFJ dependencies. The remaining session-layer usage retires in T-0123 / T-0124. | QuickFIX License |
| Artio (`uk.co.real-logic:artio-core`, `artio-codecs`) | **0.168** | market-app | Real Logic FIX engine; built on Aeron. Replaces QFJ over the T-0120 → T-0124 migration. Artio 0.168 targets Aeron 1.47.4 upstream and is binary-compatible with our pinned Aeron 1.47.5 (same minor line). Pin Aeron and Artio together — bumping Artio typically requires bumping Aeron in lockstep. | Apache 2.0 |
| Artio TestKit (`uk.co.real-logic:artio-system-tests`) | **0.168** | market-app (test) | TestKit initiator used by `ArtioInfrastructureSmokeTest` to verify Logon round-trip without a full Spring context. Test scope only. | Apache 2.0 |
| JCTools | latest | market-transport | `MpscArrayQueue`, `SpscArrayQueue` for in-process transport | Apache 2.0 |
| Real Logic SBE + Agrona | latest | market-transport | SBE generates Java codecs from XML schema; Agrona provides `DirectBuffer` | Apache 2.0 |
| Aeron | **1.44.0** | market-transport (optional) | Real Logic Aeron IPC / UDP for `HighPerfTransport`; shares Agrona dependency. **Version pinning is mandatory:** the Aeron client jar and the Aeron media driver jar must be at the **identical** version; a mismatch causes silent data corruption or connection failure. Pin this version explicitly in the Maven BOM; do not allow transitive version drift. | Apache 2.0 |
| Chronicle Queue | latest | market-matching (optional), market-session | Memory-mapped persisted ring buffer; command log and event log; not used in Topology A. Note: `market-session` depends on Chronicle Queue for `EventLogCatchUpReader` (reading fill events during session reconnect). This is an exception to the annotation-free isolation rule — Chronicle Queue is a framework dependency. | Apache 2.0 |
| Jackson Databind | (Spring Boot transitive) | market-transport | Spring Boot transitive dependency; used in `TextCodec` | Apache 2.0 |
| etcd + jetcd (`io.etcd:jetcd-core`) | latest | market-matching (optional) | TTL-based lease and fencing token for matching-layer and RFQ-layer primary/standby; not used in Topology A | Apache 2.0 |
| Spring Retry (`spring-retry`) | latest | market-app | `@Retryable` with `ExponentialBackOffPolicy` on transport connection establishment | Apache 2.0 |
| SLF4J + Log4j2 | latest | All | Log4j2 async appender (LMAX Disruptor-backed) for allocation-free hot-path logging | Apache 2.0 |
| JUnit 5 (Jupiter) | latest | All (test) | Unit testing | EPL 2.0 |
| AssertJ | latest | All (test) | Assertions | Apache 2.0 |
| Mockito | latest | All (test) | Mocking | MIT |
| JMH | latest | market-matching (test) | Throughput and latency benchmarks for matching engine | GPL v2 + CE |
| Micrometer Core | (via Actuator) | market-app | `CompositeMeterRegistry` auto-configured by Actuator; registry implementations provided by optional `market-metrics-*` modules | Apache 2.0 |
| `micrometer-registry-prometheus` | latest | market-metrics-prometheus (optional) | Prometheus metrics export; loaded only when on classpath | Apache 2.0 |
| `micrometer-registry-statsd` | latest | market-metrics-statsd (optional) | StatsD metrics export; loaded only when on classpath | Apache 2.0 |
| Spring JDBC (`spring-boot-starter-data-jdbc`) | 3.x | market-app | `JdbcTemplate` in `JdbcMarketConfigLoader`; only active when `market.config.source: JDBC` | Apache 2.0 |
| Flyway (`flyway-core`) | latest | market-app | Idempotent migrations for `market_config_properties`, `market_instruments`, `market_sessions`, `market_session_instruments` | Apache 2.0 |
| PostgreSQL driver | latest | market-app (runtime) | Target database for JDBC config source in production | BSD 2-Clause |
| H2 | latest | All (test scope) | In-memory; loaded with the same Flyway migrations; test scope only | MPL 2.0 / EPL 1.0 |

## 2. Version Policy

- **Aeron** depends on Agrona, so adding `HighPerfTransport` does not introduce a second Agrona dependency. The Aeron client and Aeron media driver must be at the same version (currently **1.44.0**); the media driver is deployed as a standalone JAR on each Topology C host and must be updated in lockstep with the application classpath version.
- **SBE's code generator** runs as a Maven plugin at `generate-sources`; generated sources live in `market-transport/target/generated-sources/`.
- **Log4j2's async appender** requires its own LMAX Disruptor dependency; this is separate from JCTools.
- **Spring Boot** brings Jackson Databind as a transitive dependency; no separate Jackson declaration is needed for `TextCodec`.
- **`spring-boot-starter-webflux`** brings Reactor Netty, which serves the management endpoints; the main application does not use reactive programming — Netty is used solely for the management server.
- **`spring-boot-starter-data-jdbc`** and all database dependencies are conditional; they are present in the classpath but the `DataSource` bean is only created when `market.config.source: JDBC` is set.
- **H2** is declared with `test` scope so it is never included in production builds; production JDBC config requires PostgreSQL to be reachable at startup.
- **Chronicle Queue** is an optional dependency of `market-matching`; present at runtime only in Topology B/C (controlled by `market.persistence.enabled`).
- **jetcd** is an optional dependency of `market-matching`; present at runtime only in Topology B/C (controlled by `market.lease.type`). In Topology A the `InMemoryLeaseManager` is used and no etcd connection is established.
- **Agrona** is a transitive dependency of both SBE and Chronicle Queue; no separate Agrona declaration is needed.

## 3. BOM / Parent POM

The root `pom.xml` must declare a `<dependencyManagement>` block that pins all versions listed in §1. Critical pinning requirements:

- **Aeron:** declare `io.aeron:aeron-client:1.44.0` and `io.aeron:aeron-driver:1.44.0` in `<dependencyManagement>`. Both must be at the same version as each other and as the media driver JAR deployed on each host. Never allow either to be upgraded independently. When upgrading Aeron, update all three in lockstep (BOM + deployed media driver binary).
- **Agrona:** Aeron and SBE both pull in `org.agrona:agrona`; pin a single version in `<dependencyManagement>` to prevent transitive resolution from selecting different versions in different modules.
- **Spring Boot:** use the Spring Boot parent POM (`spring-boot-starter-parent`) or import the Spring Boot BOM to ensure all Spring and Jackson versions are consistent.

## 4. Update Strategy

Not yet documented.

---

## Appendix: Library Choice Rationale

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
