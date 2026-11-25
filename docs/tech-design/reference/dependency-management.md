# Electronic Market — Dependency Management

> Versions, policies, and update strategy. For build commands and module graph, see [build-and-test.md](build-and-test.md).

---

## 1. Dependency Table

| Dependency | Version | Module(s) | Purpose | License |
|-----------|---------|-----------|---------|---------|
| Java | 25 | All | Language runtime | GPL v2 + CE |
| Maven | 3.9+ | All | Multi-module build | Apache 2.0 |
| Spring Boot (`spring-boot-starter`, `spring-boot-starter-actuator`, `spring-boot-starter-webflux`; `spring-boot-starter-webmvc` in market-admin / market-orchestrator) | **4.1.1** (Spring Framework 7) | market-app, market-admin, market-orchestrator | Lifecycle, DI, config binding, scheduled tasks, Actuator. Upgraded from 3.5.x in T-0184 (required by the SolisCode WebUI framework consumed by `admin-ui`). Boot 4 auto-configuration is modular: health types live in `org.springframework.boot.health.contributor`, `EnvironmentPostProcessor` in `org.springframework.boot`. | Apache 2.0 |
| Artio (`uk.co.real-logic:artio-core`, `artio-codecs`) | **0.168** | market-app | Real Logic FIX engine; built on Aeron. **Replaced QuickFIX/J** — the QFJ dependency was fully removed in T-0124 (2026-06-04); the QFJ→Artio migration (ADR 032 / T-0119 → T-0124) is complete with zero `quickfix` references and no QFJ jars in the build. Artio 0.168 targets Aeron 1.47.4 upstream and is binary-compatible with our pinned Aeron 1.47.5 (same minor line). Pin Aeron and Artio together — bumping Artio typically requires bumping Aeron in lockstep. | Apache 2.0 |
| Artio TestKit (`uk.co.real-logic:artio-system-tests`) | **0.168** | market-app (test) | TestKit initiator used by `ArtioInfrastructureSmokeTest` to verify Logon round-trip without a full Spring context. Test scope only. | Apache 2.0 |
| JCTools | latest | market-transport | `MpscArrayQueue`, `SpscArrayQueue` for in-process transport | Apache 2.0 |
| Real Logic SBE + Agrona | latest | market-transport | SBE generates Java codecs from XML schema; Agrona provides `DirectBuffer` | Apache 2.0 |
| Aeron | **1.44.0** | market-transport (optional) | Real Logic Aeron IPC / UDP for `HighPerfTransport`; shares Agrona dependency. **Version pinning is mandatory:** the Aeron client jar and the Aeron media driver jar must be at the **identical** version; a mismatch causes silent data corruption or connection failure. Pin this version explicitly in the Maven BOM; do not allow transitive version drift. | Apache 2.0 |
| Chronicle Queue | latest | market-matching (optional), market-session | Memory-mapped persisted ring buffer; command log and event log; not used in Topology A. Note: `market-session` depends on Chronicle Queue for `EventLogCatchUpReader` (reading fill events during session reconnect). This is an exception to the annotation-free isolation rule — Chronicle Queue is a framework dependency. | Apache 2.0 |
| Jackson Databind 3 (`tools.jackson.core:jackson-databind`) | (Spring Boot BOM) | market-app, market-admin, market-orchestrator, market-container-tests (test) | JSON for admin REST bodies, command-log broadcast payloads and etcd records. Jackson 3 (`tools.jackson.*`): `JacksonException` is unchecked, `ObjectMapper` is immutable (configure via `JsonMapper.builder()`), java.time and parameter-names support are built in. Jackson 2 (`com.fasterxml.jackson.databind`) is not used; annotations remain in `com.fasterxml.jackson.annotation`. | Apache 2.0 |
| Apache Kafka clients (`org.apache.kafka:kafka-clients`) | (Spring Boot BOM, 4.2.x) | market-event-feed only | The market event feed's Kafka output (ADR-037, T-0197): idempotent producer and admin client for the compacted state topics and retained event topics. Banned everywhere else by the `ban-kafka-clients` enforcer rule (rule I-1). Test scope: `kafka_2.13` / `kafka-server` / `kafka-metadata` / `kafka-raft` / `kafka-storage` for the in-JVM KRaft test broker (market-event-feed, market-system-tests) and `webui-plugin-kafka` for the consumer-contract test | Apache 2.0 |
| etcd + jetcd (`io.etcd:jetcd-core`) | latest | market-matching (optional) | TTL-based lease and fencing token for matching-layer and RFQ-layer primary/standby; not used in Topology A | Apache 2.0 |
| SLF4J + Log4j2 | latest | All | Log4j2 async appender (LMAX Disruptor-backed) for allocation-free hot-path logging | Apache 2.0 |
| JUnit Jupiter 6 | (Spring Boot BOM) | All (test) | Unit testing | EPL 2.0 |
| AssertJ | latest | All (test) | Assertions | Apache 2.0 |
| Mockito | latest | All (test) | Mocking | MIT |
| JMH | latest | market-matching (test) | Throughput and latency benchmarks for matching engine | GPL v2 + CE |
| Micrometer Core | (via Actuator) | market-app | `CompositeMeterRegistry` auto-configured by Actuator; dedicated `market-metrics-*` registry modules are **planned, not yet built** (see build-and-test.md §2) | Apache 2.0 |
| `micrometer-registry-prometheus` | latest | *(planned `market-metrics-prometheus` — module not yet built)* | Prometheus metrics export; currently served via Spring Boot Actuator in market-app | Apache 2.0 |
| `micrometer-registry-statsd` | latest | *(planned `market-metrics-statsd` — module not yet built)* | StatsD metrics export | Apache 2.0 |
| Spring JDBC (`spring-boot-starter-data-jdbc`) | 4.x | market-app | `JdbcTemplate` in `JdbcMarketConfigLoader`; only active when `market.config.source: JDBC` | Apache 2.0 |
| Flyway (`flyway-core`) | latest | market-app | Idempotent migrations for `market_config_properties`, `market_instruments`, `market_sessions`, `market_session_instruments` | Apache 2.0 |
| PostgreSQL driver | latest | market-app (runtime) | Target database for JDBC config source in production | BSD 2-Clause |
| H2 | latest | All (test scope) | In-memory; loaded with the same Flyway migrations; test scope only | MPL 2.0 / EPL 1.0 |
| `alpine` (container image) | **3.22.2** | none: `.gitlab-ci.yml` and `publish-javadoc.sh --register-runner` | The image of the `pages` job, which deploys the published Javadoc (T-0468; build-and-test.md, "The published Javadoc"). Not part of the build. | MIT (Alpine's own packages under their licences) |

## 2. Version Policy

- **Aeron** depends on Agrona, so adding `HighPerfTransport` does not introduce a second Agrona dependency. The Aeron client and Aeron media driver must be at the same version (currently **1.44.0**); the media driver is deployed as a standalone JAR on each Topology C host and must be updated in lockstep with the application classpath version.
- **SBE's code generator** runs as a Maven plugin at `generate-sources`; generated sources live in `market-transport/target/generated-sources/`.
- **Log4j2's async appender** requires its own LMAX Disruptor dependency; this is separate from JCTools.
- **Spring Boot** brings Jackson 3 Databind through its web starters; modules that use Jackson outside a Spring context (market-container-tests) declare `tools.jackson.core:jackson-databind` with no version.
- **Boot 4 auto-configuration class names.** `spring.autoconfigure.exclude` entries must use Boot 4's modular packages (e.g. `org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration`). A stale Boot 3 name (`org.springframework.boot.autoconfigure.jdbc.…`) is silently ignored, not rejected.
- **Repackaged jars include optional dependencies.** Boot 4's `spring-boot-maven-plugin` leaves `<optional>` dependencies out of the fat jar by default. The root POM sets `includeOptional=true`, because market-app's optional `aeron-client` / `aeron-archive` are required at runtime by the multi-JVM topologies.
- **Boot-managed versions are not re-pinned.** Micrometer, Flyway, JUnit, Mockito, SLF4J, H2, Jackson and Testcontainers take their versions from the Spring Boot BOM. Explicit overrides exist only for CVE remediation: netty and log4j (BOMs imported ahead of Boot), embedded Tomcat (`tomcat.version`, explicit `dependencyManagement` entries), Vert.x / gRPC / Protobuf (jetcd transitive).
- **`spring-boot-starter-webflux`** brings Reactor Netty, which serves the management endpoints; the main application does not use reactive programming — Netty is used solely for the management server.
- **`spring-boot-starter-data-jdbc`** and all database dependencies are conditional; they are present in the classpath but the `DataSource` bean is only created when `market.config.source: JDBC` is set.
- **H2** is declared with `test` scope so it is never included in production builds; production JDBC config requires PostgreSQL to be reachable at startup.
- **Chronicle Queue** is an optional dependency of `market-matching`; present at runtime only in Topology B/C (controlled by `market.persistence.enabled`).
- **jetcd** is an optional dependency of `market-matching`; present at runtime only in Topology B/C (controlled by `market.lease.type`). In Topology A the `InMemoryLeaseManager` is used and no etcd connection is established.
- **Agrona** is a transitive dependency of both SBE and Chronicle Queue; no separate Agrona declaration is needed.
- **`alpine`** is the one version outside Maven, and it is soliscode-parent's, not market's: the parent pins it in `.gitlab-ci.yml` and in `publish-javadoc.sh`'s `--register-runner` (the runner's default image), both installed unchanged from the parent's tag (its `docs/design/reference/documentation.md` §3.6). It changes only when market moves `<parent>` and `soliscode:docs` installs the new pair; never edit market's copies. The job installs nothing (`busybox` has `wget` and `unzip`).

## 3. BOM / Parent POM

The root `pom.xml` must declare a `<dependencyManagement>` block that pins all versions listed in §1. Critical pinning requirements:

- **Aeron:** declare `io.aeron:aeron-client:1.44.0` and `io.aeron:aeron-driver:1.44.0` in `<dependencyManagement>`. Both must be at the same version as each other and as the media driver JAR deployed on each host. Never allow either to be upgraded independently. When upgrading Aeron, update all three in lockstep (BOM + deployed media driver binary).
- **Agrona:** Aeron and SBE both pull in `org.agrona:agrona`; pin a single version in `<dependencyManagement>` to prevent transitive resolution from selecting different versions in different modules.
- **Spring Boot:** the root POM imports the Spring Boot BOM (`spring.boot.version`, currently 4.1.1) so all Spring and Jackson versions are consistent. In `<dependencyManagement>`, the first import wins; explicit entries win over every import.

## 4. Update Strategy

Not yet documented.

---

## Appendix: Library Choice Rationale

| Library | Rationale |
|---------|-----------|
| Artio (Real Logic) | Aeron-based FIX engine; allocation-free hot path, Library/Engine split for warm-standby HA, single transport stack shared with the matching layer. Replaced QuickFIX/J (removed in T-0124) — see ADR 032. |
| JCTools | Production-grade lock-free queue implementations (`MpscArrayQueue`, `SpscArrayQueue`); widely used in trading systems; Agrona is an indirect dependency anyway |
| SBE + Agrona | Binary encoding specifically designed for trading systems; zero-copy flyweight codec; ~64 bytes per command vs. 200–500 for FIX text; generator eliminates hand-coded serialisation |
| Aeron | Industry-standard high-performance messaging for IPC and UDP; designed for financial use cases; shares Agrona dependency |
| Chronicle Queue | Memory-mapped persisted ring buffer that fits the pluggable `Transport` abstraction as `DurableTransport`; already an indirect dependency via Agrona/SBE |
| Micrometer | Decouples instrumentation call sites from export backends; Prometheus and StatsD can be simultaneously active; each backend is an optional module loaded via Spring Boot auto-configuration — adding a new backend requires only a new module, no changes to `market-app` |
| Spring Boot | Handles application lifecycle, DI wiring, config binding, and periodic tasks; Actuator replaces a custom Prometheus HTTP server and adds health endpoints; domain modules remain annotation-free — all Spring wiring is confined to `market-app` |
| etcd + jetcd | etcd TTL leases map directly to the `LeaseManager` interface; revision numbers serve as native fencing tokens with no additional implementation; lighter to operate than ZooKeeper (no JVM, no ensemble minimum for single-node); a single local etcd instance suffices for Topology B, a three-node cluster for Topology C |
| PostgreSQL / H2 | PostgreSQL is the production database for JDBC config source in multi-process deployments; H2 is test-only, eliminating the need to run PostgreSQL in CI |
