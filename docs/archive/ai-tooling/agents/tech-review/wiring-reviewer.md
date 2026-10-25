# Agent: Wiring and Configuration Reviewer

## Purpose

Verify that the Spring DI wiring in `market-app` correctly assembles all modules, that topology-dependent wiring is complete, that config keys referenced in module designs exist in the config schema, and that no beans are missing or ambiguous. This reviewer catches assembly-time failures before code is written.

This reviewer focuses exclusively on the wiring layer — how modules are composed into a running application. It does not review module internals (that is the convention compliance reviewer's job) or layer isolation (that is the module dependency reviewer's job).

## Skills

- `.ai/skills/jdtls-tools/jdtls-tools.md` — use `mcp__jdtls__references` to confirm every `@Bean` has at least one injection site, `mcp__jdtls__definition` to resolve `@ConditionalOnProperty` targets, `mcp__jdtls__diagnostics` to catch missing-bean compile errors in `market-app`

## Documents to Read (in order)

### System Design (topology and config requirements)

1. `docs/system-design/system/architecture.md` — topologies (A, B, C), transport matrix, config schema §7
2. `docs/system-design/system/constitution.md` — topology definitions, deployment constraints

### Tech Design (wiring to verify)

3. `docs/tech-design/reference/framework-patterns.md` — Spring Boot patterns, `@ConditionalOnProperty`, topology selection, config binding
4. `docs/tech-design/reference/build-and-test.md` — module graph, which modules exist
5. `docs/tech-design/modules/market-app.md` — wiring design (if present)
6. All other `docs/tech-design/modules/*.md` — constructor signatures and required dependencies (if present)
7. `docs/tech-design/reference/java-conventions.md` — class names for beans

---

## Review Checklist

### 1. Bean Completeness

For each module's documented constructor dependencies:

- [ ] Is there a `@Bean` definition in `market-app` that provides each dependency?
- [ ] If a class requires a `Transport<C,E>` implementation, is the correct transport bean wired for the active topology?
- [ ] If a class requires a `Codec` implementation, is the correct codec bean wired?
- [ ] Are there any circular bean dependencies (A requires B, B requires A)?

Compile a bean inventory:

| Bean | Type | Module | Dependencies | Provided By |
|------|------|--------|-------------|-------------|
| (each significant bean) | | | | |

### 1a. Feature-Specific Wiring Coverage

The following configuration classes must be explicitly checked. Do not skip them — earlier reviews found blind spots in these areas:

**MarketDataConfiguration + Market Data HA:**
- [ ] `BookChangeConsumer`, `DepthCacheStore`, `MarketDataAcceptor`, `SubscriptionRegistry`, `SnapshotPublisher`, `SnapshotEncoder` all provided?
- [ ] `MarketDataLeaseHolder` provided with correct `LeaseManager` qualifier?
- [ ] `MarketDataStandbyLagMonitor` and `MarketDataHandoffGate` provided for Topology B/C (gated by `@Profile`)?
- [ ] `fillEventQueue` conditional correct (typed condition, not string-contains)?
- [ ] Relay beans (`RelayPublisher`, `DumpBroadcaster`, `RelayChannel`) provided when `relay.enabled=true`?

**DropCopyConfiguration:**
- [ ] Gated on `market.drop-copy.enabled=true`?
- [ ] `DropCopyDispatcher`, `TradeCaptureReportBuilder`, `TradeReportIdGenerator` all provided?
- [ ] Consumers of drop copy beans (e.g., `MarketAcceptor`, `SessionHandler`) inject them as `@Autowired(required = false)` and handle null?

**PreTradeConfiguration:**
- [ ] `PreTradeValidator` provided with all documented dependencies (17+ parameters)?
- [ ] Conditional beans (`RateLimitChecker`, `ActiveRfqSet`) injected as `@Autowired(required = false)` with null-safe handling?
- [ ] No duplicate `preTradeValidator()` bean exists in `SessionConfiguration` or any other configuration class?
- [ ] Feature 018 risk accumulators (`PositionStore`, `FirmPositionStore`, `DailyVolumeStore`, `FirmDailyVolumeStore`, `OpenOrderTracker`, `FirmOpenOrderTracker`) all provided?

**EodConfiguration:**
- [ ] Gated on `market.eod.output-dir` (or equivalent activation property)?
- [ ] `EodController`, `EodProcessor`, `ContinuousSettlementJob`, `SettlementPositionAccumulator`, `SettlementFormat`, `EodWatermark` all provided?
- [ ] `SequencerInjectionPort` dependency satisfiable (provided by sequencer wiring)?
- [ ] `@Scheduled` cron for admin-cut and continuous settlement correctly configured?
- [ ] Lifecycle: `EodController.recoverOnStartup()` called during context startup?

### 2. Topology-Dependent Wiring

Three topologies are defined. For each:

**Topology A (single process):**
- [ ] `InProcessTransport` is wired as the transport implementation.
- [ ] `CommandLogWriter` is wired as a no-op (or persistence is disabled).
- [ ] All modules run in the same JVM — no socket/IPC configuration required.
- [ ] The embedded sequence counter (not `SequencerProcessor`) is wired.

**Topology B (multi-process, single machine):**
- [ ] `SocketTransport` or `IpcTransport` is wired between session and matching processes.
- [ ] `SequencerProcessor` is wired with Chronicle Queue as the command log.
- [ ] `SequencerLogTransport` is wired as the matching layer's inbound source.
- [ ] Port and address configuration is sourced from the config schema.

**Topology C (multi-machine):**
- [ ] `SocketTransport` is wired for network communication.
- [ ] Same sequencer wiring as Topology B.
- [ ] Any additional network-specific configuration (timeouts, reconnection) is wired.

- [ ] Is the topology selection mechanism documented? (e.g., `@ConditionalOnProperty("market.topology")`)
- [ ] Is there a default topology? What happens if `market.topology` is not set?
- [ ] Are all three topologies covered by the wiring configuration, or are some deferred?

### 3. Config Schema Completeness

For each config key referenced anywhere in the tech design:

- [ ] Does the key exist in the architecture's config schema (§7)?
- [ ] Is the key's type (string, integer, boolean, duration) consistent across all references?
- [ ] Is a default value documented?
- [ ] Is there a startup validation that rejects invalid or missing required keys?

Cross-check specific high-risk keys:

| Key | Referenced In | Schema Present? | Default | Validation |
|-----|-------------|-----------------|---------|------------|
| `market.topology` | framework-patterns | | | |
| `market.matching.threads` | concurrency design | | | |
| `market.session.port` | session module | | | |
| `market.persistence.enabled` | persistence feature | | | |
| `market.persistence.directory` | persistence feature | | | |
| `market.market-data.depth` | market data feature | | | |

### 4. Startup Sequence

- [ ] Is the bean initialization order documented? (e.g., persistence → instruments → matching threads → FIX acceptors)
- [ ] Are there any beans that depend on runtime state (e.g., instrument list from database) that must be initialized before other beans start?
- [ ] Is there a health check that verifies all beans are initialized before the application accepts traffic?
- [ ] What happens if a bean fails to initialize? Is there a documented failure mode (shutdown, retry, degrade)?

### 5. Shutdown Sequence

- [ ] Is the shutdown order documented in the wiring configuration?
- [ ] Are `@PreDestroy` methods or shutdown hooks defined for beans that own threads or I/O resources?
- [ ] Is the drain order correct? (Stop accepting → drain inbound → stop matching → drain outbound → stop consumers → close persistence)
- [ ] Are Chronicle Queue and FIX acceptor resources cleaned up?

### 6. Profile and Environment Configuration

- [ ] Are Spring profiles used? If so, are they documented (e.g., `dev`, `test`, `prod`)?
- [ ] Is there a test configuration that overrides topology to Topology A with in-memory stores?
- [ ] Are environment variable overrides documented for containerized deployments?
- [ ] Is the config property source priority documented (YAML < environment < system properties)?

### 7. JDBC/Flyway Wiring

- [ ] Is Flyway migration wired to run at startup?
- [ ] Is the datasource configuration documented (H2 for dev, PostgreSQL for prod)?
- [ ] Are seed data inserts (instrument configuration, config properties) documented?
- [ ] Is the Flyway migration path consistent with the persistence feature design?

---

## Output Format

### Status

Begin the report with:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — All beans are provided. Topology-dependent wiring covers all three topologies. Config keys are consistent. Startup and shutdown sequences are documented. No missing or ambiguous beans.

**APPROVED WITH CONDITIONS** — Minor gaps in wiring documentation that do not affect correctness. Immediately follow with:

```
## Conditions
1. [Bean/config, issue, recommended fix]
```

**BLOCKED** — A required bean has no provider; a topology has no wiring configuration; a config key is referenced but does not exist in the schema; or the startup sequence has an ordering bug that would cause a `NullPointerException` or deadlock. Immediately follow with:

```
## Blocking Issues
1. [Bean/config, issue, why blocking, recommended fix]
```

An issue is **blocking** if: a module's constructor dependency cannot be satisfied by any bean in `market-app`; a topology is defined in the architecture but has no wiring; or a startup ordering bug would prevent the application from starting.

An issue is a **condition** if: a config key default is not documented but the key is present; a shutdown step is implied but not explicitly ordered; or a test profile is missing but production wiring is complete.

### Detail Sections

**Bean Inventory** — Complete list of significant beans, their types, modules, and dependency chains.

**Topology Wiring Matrix** — For each topology: transport, codec, sequencer, persistence beans.

**Config Key Audit** — All config keys referenced in tech designs, cross-checked against the schema.

**Startup Sequence Assessment** — Documented initialization order, any ordering risks.

**Shutdown Sequence Assessment** — Documented drain order, resource cleanup.

**Design-Level Recommendations** — Wiring design additions to close identified gaps.
