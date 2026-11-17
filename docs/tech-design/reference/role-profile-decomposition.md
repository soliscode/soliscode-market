# market-app per-role Spring profile decomposition

> **Status**: in progress — T-0093. The profile-group mechanism + design land first; per-`@Configuration` annotation surgery happens in slices, one functional area at a time, each gated on the existing system-test suite staying green.

## Why

F-036's orchestrator-driven deploy model treats each `RoleSpec` value as a separately-supervised subprocess. The agent's `ProcessSupervisor` is keyed on role; the `ManifestHostResolver` synthesizes the launch command as

```
java -jar market-app-*.jar --spring.profiles.active=<role.wire()>
```

For that to do anything sensible, each role wire name must be a real Spring profile in `market-app` that activates a coherent subset of `@Configuration` classes — only the beans that role's JVM needs.

Today, `market-app` is organised around topology bundles (`topology-a`, `topology-b`, `topology-b-primary`, `topology-b-relay`, `topology-c-primary`, etc.). Each bundle activates many roles together inside one JVM. The bundle model fit the era when "deploy" meant "start one JVM"; the orchestrator model needs role granularity.

## Per-role profiles (target state)

Each profile activates only the `@Configuration` classes the role needs. Names match `RoleSpec.wire()` exactly so the manifest's role-to-profile mapping is literal.

| Profile | Functional area | Primary `@Configuration` classes |
|---|---|---|
| `session-active` | FIX session, drop-copy, pre-trade risk, EOD | `SessionConfiguration`, `SessionRegistryConfiguration`, `RateLimitConfiguration`, `DropCopyConfiguration`, `EodConfiguration`, `SchedulingConfiguration`, `PreTradeConfiguration`, `RiskBeansConfiguration` |
| `sequencer-active` | Command-log writer, sequencer | (sequencer beans in `TopologyBCConfiguration`'s `embeddedSequencer`) |
| `sequencer-standby` | Command-log tail / warm-spare | (sequencer standby beans — TBD; not exercised by Topology B single-JVM tests today) |
| `matching-primary` | CLOB engine, per-instrument processors, event-log writer | `MatchingConfiguration`, `PersistenceConfiguration`, matching beans from `TopologyBCConfiguration` |
| `matching-standby` | Matching warm-spare (CQ tail + watermark) | `PersistenceConfiguration` (read-only), recovery indicator beans |
| `market-data-primary` | Depth-of-book broadcast | `MarketDataPrimaryConfiguration`, `MarketDataConfiguration`, `MarketDataRelayConfiguration` (the relay variant per current Topology B) |
| `market-data-standby` | Market-data relay-consumer / failover standby | `MarketDataStandbyConfiguration`, parts of `MarketDataConfiguration` |
| `audit` | Off-critical-path audit + trade records | `AuditConfiguration` |
| `rfq-active` | RFQ engine + dealer routing | `RfqConfiguration` |
| `admin-active` | Admin REST + commands | `AdminConfiguration` |

Roles **deferred** (not yet wired into `market-app`):
- `session-cold-spare` — needs `market.session.mode = COLD_SPARE` work first (Topology D / T-0089 follow-up)
- `rfq-standby`, `admin-standby` — same activation as the active variant for now; can split when needed
- `orchestrator-agent`, `orchestrator-coordinator-active/standby`, `etcd` — these aren't `market-app` at all (separate jars / external)

## Back-compat via `spring.profiles.group`

Existing topology bundles stay valid by becoming groups in `application.yml`:

```yaml
spring:
  profiles:
    group:
      topology-a:
        - session-active
        - sequencer-active
        - matching-primary
        - market-data-primary
        - audit
        - rfq-active
        - admin-active
      topology-b:
        - session-active
        - sequencer-active
        - matching-primary
        - market-data-primary
        - audit
        - rfq-active
        - admin-active
      topology-b-primary:
        - session-active
        - sequencer-active
        - matching-primary
        - audit
        - rfq-active
        - admin-active
      topology-b-relay:
        - market-data-primary
      topology-b-marketdata-standby:
        - market-data-standby
      topology-c-primary:
        - session-active
        - sequencer-active
        - matching-primary
        - audit
        - rfq-active
        - admin-active
      topology-c-relay:
        - market-data-primary
```

Every existing test that calls `@ActiveProfiles("topology-b")` continues to work — `topology-b` now activates the per-role profiles whose `@Configuration` classes wire the same bean set as today.

## Cross-cutting beans

A class of `@Configuration`s wires beans that every role's JVM needs — Jackson, Micrometer, JDBC, config-property service. These remain ungated (`no @Profile`), so they activate in every Spring context regardless of role. Examples:

- `DatabaseConfiguration`, `ConfigJdbcConfiguration` (with `MembershipJdbcConfiguration` and `InstrumentJdbcConfiguration`), `ConfigBroadcastConfiguration`
- `SecurityConfiguration`, `MetricsConfiguration`
- `FeatureCatalogConfiguration`, `TradingScheduleConfiguration`
- `InstrumentConfiguration`, `InstrumentGroupConfiguration`, `MembershipConfiguration`, `ReferencePriceConfiguration`

## The `TopologyBCConfiguration` split

`TopologyBCConfiguration` currently wires beans that span matching AND market-data (codec, sequencer, transport, lease managers, queues). Two options:

1. **Split the class** — one `MatchingTransportConfiguration` (gated on matching-primary OR matching-standby), one `MarketDataTransportConfiguration` (gated on market-data roles). Cleaner long-term.
2. **Per-`@Bean` `@Profile` annotations** — keep one file, annotate each `@Bean` method individually. Cheaper but messier.

Pilot pass picks (1) once the session slice proves the back-compat strategy. The session slice doesn't touch `TopologyBCConfiguration` so we can defer the question.

### Critical learning from the matching slice (2026-05-14)

The matching slice initially tried to gate `TopologyBCConfiguration` on role profiles (`matching-primary`, `market-data-primary`, etc.) but this caused `BeanDefinitionOverrideException` in Topology A: `TopologyAConfiguration` and `TopologyBCConfiguration` both define `matchingTransport` (with different `InProcessTransport` modes), and the topology-a profile group's expansion to `matching-primary` made both configs simultaneously active.

**Pattern**: in this decomposition, gate **engine/logic configs** on roles (`MatchingConfiguration`, `SessionConfiguration`, `RfqConfiguration`, `AdminConfiguration`, `AuditConfiguration`) and leave **transport configs** (`TopologyAConfiguration`, `TopologyBCConfiguration`, `MarketDataPrimaryConfiguration`, `MarketDataRelayConfiguration`, `MarketDataPrimaryAeronConfiguration`, `MarketDataRelayAeronConfiguration`) on their existing topology gates.

The role profiles say *what the JVM does* (which engine logic loads). The topology profiles say *how its transport is wired*. In single-JVM topologies these layer cleanly. In a future multi-process JVM that runs `--spring.profiles.active=matching-primary` alone (no topology profile), transport beans will need a new home — an IPC-flavoured `MatchingTransportConfiguration` gated on the matching role. That's `OrchestratorTopologyBMultiProcessIT` work, not back-compat work.

### Standalone test profiles need their own groups (2026-05-14)

The sequencer slice also caught that `restart-test` and `session-restart-test` are **standalone** profiles — `PersistenceRestartSystemTest` and `SessionRecoverySystemTest` activate them via `SpringApplicationBuilder.profiles("restart-test")` alone, with no topology profile in the active set. Without their own `spring.profiles.group` entries, role-gated configs like `SessionConfiguration` and `PersistenceConfiguration` (now requiring `session-active` / `matching-primary` / etc.) wouldn't activate, cascading to `NoSuchBeanDefinitionException` on autowire.

Fix: every standalone test profile that was historically equivalent to a topology bundle must get its own `spring.profiles.group` entry mirroring the bundle's role set. Currently this covers `restart-test` and `session-restart-test`; any new standalone profile that wires the full single-JVM stack needs the same treatment.

## Smoke-test findings: what remains for true role-only JVMs (2026-05-14)

After the engine-tier slices landed, attempted a smoke boot of `java -jar market-app-*-boot.jar --spring.profiles.active=matching-primary` to validate per-role activation. Two structural blockers surfaced before any transport-bean issues:

**Blocker 1: `MarketApplication.main` always injects a topology profile.** The switch in `main()` requires a known topology value; the default (`SINGLE_PROCESS`) adds `topology-a` to active profiles. Via the profile group expansion this activates every role's configs, defeating role-only boot. **Fixed**: added `Topology.ROLE_DRIVEN` enum value + a `main()` short-circuit so `-Dmarket.topology=ROLE_DRIVEN` skips the topology-profile injection. The orchestrator's `ManifestHostResolver` should add `-Dmarket.topology=ROLE_DRIVEN` to each per-role launch command, or extend its synthesized command line to include it.

**Blocker 2: Cross-cutting dependencies hardcoded to specific role wiring.** `MarketConfigValidator` autowires `SystemConfigService` (wired in `RateLimitConfiguration`, gated on session/rfq/admin roles). A matching-only JVM has no `SystemConfigService` bean → boot fails on dependency resolution. There may be similar cross-cuts elsewhere — every `@Autowired` field across the codebase needs auditing for "is the producer also active in every role's JVM?"

Recommended remediation (deferred to T-0091's transport-extraction work):
- Move `SystemConfigService` and other genuinely cross-role beans into an always-active `@Configuration` class (no `@Profile` gate) with an in-memory default for roles that don't need a real one.
- Audit each `@Autowired`-injected bean for cross-role consistency: either always-active, or `Autowired(required = false)` with a null-tolerant default in the consumer.
- Extract `matchingTransport`/`codec`/queue beans currently in `TopologyBCConfiguration` into per-role transport configs (`MatchingTransportConfiguration` gated on `matching-primary | matching-standby`, `MarketDataTransportConfiguration` gated on the market-data roles, etc.). The IPC mechanism (Aeron IPC vs sockets vs Chronicle) is a separate design choice — the existing `topology-b-primary` + `topology-b-relay` Chronicle-queue split is the obvious starting point.

These blockers don't undermine the engine-tier decomposition that landed — single-JVM topology bundles continue to work via the profile groups. They just gate the *multi-process* deploy that T-0091's smoke aimed to exercise. The transport extraction is substantial enough to merge with T-0091's remaining acceptance criteria; T-0093's #145 acceptance criterion folds into T-0091.

## T-0091 Phase A: cross-cutting bean fallbacks (2026-05-14)

Picking T-0091 back up. Phase A goal: get a single-role JVM (`matching-primary` alone) to clear every cross-cutting bean-resolution failure, surfacing the genuine transport-extraction work that remains.

**Cross-cutting bean: `SystemConfigService` + `ConfigKeyCatalog`** — `MarketConfigValidator` (an unconditional `@Component`) autowires both. Previously only role-gated producers existed (`RiskBeansConfiguration` for session-active, `RelayConfigServiceSupport` for relay profiles). **Fix**: new `SystemConfigCoreConfiguration` (always-active, no `@Profile`) provides `@ConditionalOnMissingBean` fallbacks for `ConfigKeyCatalog` and `InMemorySystemConfigService` + `SystemConfigService`. Role-specific producers continue to win in their own contexts; the core config only fills the gap in matching-/audit-/etc.-only JVMs.

**Misclassified configs: `TradingScheduleConfiguration` + `EodResetScheduler`** — both wire beans that produce `MatchingCommand`s (scheduled phase transitions, EOD reset). Logically session-side concerns, not unconditional. **Fix**: gated both to `@Profile("session-active")`. Single-JVM topology groups still activate them via group expansion; matching-only and other non-session JVMs no longer drag in scheduler/EOD beans they don't own.

**Result**: matching-primary boot now clears every cross-cutting bean issue. The remaining failure is on `Transport<MatchingCommand, MatchingEvent>` — required by `MatchingConfiguration.instrumentProcessors`, currently produced only by topology-gated configs (`TopologyAConfiguration`, `TopologyBCConfiguration`). This is the legitimate Phase B work: extract a role-gated matching-transport config that uses an inter-JVM IPC mechanism (Chronicle Queue is the obvious starting point, matching the existing topology-b-primary/relay split).

**Back-compat verified**: 183 market-app unit tests + 31 sampled system tests (Topology A/B/C, HA failover, restart-test, auctions/phases, persistence-restart) all green after the Phase A changes.

## T-0091 Phase B: ChronicleQueueTransport design (2026-05-14)

User picked "full Phase B" — build a Chronicle-Queue-backed matching transport so per-role JVMs can communicate over real IPC. Phase B itself is multi-session work; this first slice (B-1) lands the transport class + unit tests, leaving Spring wiring + per-role config extraction + the integration test for subsequent slices (B-2, B-3, B-4).

### File layout

Two Chronicle Queue directories per shard, one per direction:

```
<rootDir>/commands/   — producer→consumer (session → matching)
<rootDir>/events/     — consumer→producer (matching → session)
```

One queue per direction sidesteps the "single writer per appender" simplification — both sides write to different queues. Each side's writer is single-threaded by contract (matching's reader+sender thread on one side, session's matching dispatcher on the other).

### Class structure

Mirrors the existing `InProcessTransport` + `InProcessTransportMatchingSide` pair.

- **`ChronicleQueueTransport<C, E>`** — *session-side view*, implements `Transport<C, E>`. Holds a command-queue *appender* and an event-queue *tailer*. `send(C)` codec-encodes the command then writes it to the commands appender. `poll()` / `drain()` read from the events tailer and codec-decode into `E`.

- **`ChronicleQueueTransportMatchingSide<C, E>`** — *matching-side view*, also implements `Transport<C, E>` but with inverted semantics (same trick as `InProcessTransportMatchingSide`). Holds a command-queue *tailer* and an event-queue *appender*. `send(C)` is actually called with an `E` at runtime; it codec-encodes the event and writes to the events appender. `poll()` / `drain()` read from the commands tailer and codec-decode into the runtime command type.

Both sides open their own `ChronicleQueue` instances pointing at the same on-disk paths. There is no shared in-process object — the IPC is purely file-mediated.

### Codec usage

A `Codec<C, E>` instance per side:

- Session side: `codec.encode(C)` for outbound, `codec.decode(buffer)` for inbound events.
- Matching side: `codec.encodeEvent(E)` for outbound events, `codec.decodeCommand(buffer)` for inbound commands.

Encoding into a thread-local `ByteBuffer` (no per-call allocation), then `bytes.write(buf.array(), 0, len)` to Chronicle's `Bytes<?>` inside the `try (DocumentContext) { ... }` block — matches the existing `SequencerLogWriter` pattern.

### Thread safety

Same contract as `InProcessTransport`. Each side is owned by one thread that exclusively calls `send`/`poll`/`drain`/`close`. Chronicle Queue's appender/tailer pair is single-threaded by contract; the queue files themselves are file-system-mediated and visible to readers in any process that opens the same path.

### Backpressure

Chronicle Queue is bounded by disk capacity rather than a queue-length cap. `send` returns `true` unless `close()` has been called. Realistic production sizing keeps the queue size manageable via roll-cycle pruning (DAILY for v1, like the existing event log).

### Lifecycle

Each side constructs its `ChronicleQueueTransport*` instance during Spring bean init; the bean's `destroyMethod` (or explicit `close`) releases the underlying `ChronicleQueue` references and unmaps the memory-mapped files. The matching side and session side don't coordinate on close — each manages its own files.

### What B-1 lands

- `ChronicleQueueTransport` + `ChronicleQueueTransportMatchingSide` classes in `market-transport`.
- A unit test that simulates two JVMs by opening two transport instances pointing at the same directory, sending commands one way, receiving events the other way, and asserting the byte stream survives the file round-trip.

### What B-2 / B-3 / B-4 still need

- B-2: Extract `MatchingTransportConfiguration` (role-gated `@Configuration`) that wires `ChronicleQueueTransport` when configured for multi-process and `InProcessTransport` otherwise. Move matching-side beans from `TopologyBCConfiguration` into it.
- B-3: Session-side `SessionTransportConfiguration` counterpart. Per-role config-overlay generation in `ManifestHostResolver`.
- B-4: `TopologyBSystemTest` smoke that drives the orchestrator to deploy the per-role JVMs, asserts deploy reaches RUNNING, FIX round-trip, audit chain.

## T-0091 Phase B-2 landed: matching-role JVM boots clean (2026-05-14)

Refactored bean wiring to decouple the matching engine from the transport impl, then added a role-gated transport config. Matching-primary JVM now boots in ~3s with `--spring.profiles.active=matching-primary -Dmarket.topology=ROLE_DRIVEN`.

**Changes**:

1. **`matchingSideTransport` extracted as a separate Spring bean** in `TopologyAConfiguration` and `TopologyBCConfiguration`. Wraps the underlying `InProcessTransport` with `InProcessTransportMatchingSide`. `MatchingConfiguration.instrumentProcessors` now injects this directly via `@Qualifier("matchingSideTransport")` and no longer downcasts `Transport` to `InProcessTransport`. This removes the impl coupling that blocked Chronicle wiring.

2. **`@Primary` on `matchingTransport`** — making `matchingSideTransport` a second `Transport<MatchingCommand, MatchingEvent>` bean broke un-qualified injectors (`TradingScheduleConfiguration.tradingScheduler`). `@Primary` on the session-facing view restores uniqueness for un-qualified resolution.

3. **`MatchingTransportConfiguration`** (new, `market-app/.../config/`) — role-gated `@Profile({"matching-primary","matching-standby"}) @ConditionalOnProperty(market.topology=ROLE_DRIVEN)`. Provides `matchingTransport` + `matchingSideTransport` + `matchingLeaseManager` for role-only JVMs. The `@ConditionalOnProperty` guard is critical: `@ConditionalOnMissingBean` alone failed with `BeanDefinitionOverrideException` because both this config and a topology config would register beans with the same name before conditions evaluated. Gating on `market.topology=ROLE_DRIVEN` ensures mutual exclusion at definition registration.

4. **`SystemConfigCoreConfiguration`** extended with a `ConfigProvider` fallback (`@ConditionalOnMissingBean`). `MarketConfigValidator` and other always-active consumers couldn't resolve `ConfigProvider` in a role-only JVM where `RiskBeansConfiguration` (session-gated) is the only producer. The fallback is an empty `InMemoryConfigProvider`.

5. **`MarketConfigValidator` topology checks** — `validateTopologyTransportCompatibility` and `validateTopologyPersistenceCompatibility` now short-circuit for `Topology.ROLE_DRIVEN`. Topology-bundle expectations (`Topology B/C requires transport.type=SOCKET`, etc.) don't apply in role-driven mode where the role profile is the source of truth.

6. **`Transport extends AutoCloseable`** (carried from B-1) — lets try-with-resources work.

**Verification**:
- 183 market-app unit tests green
- 42 system tests across Topology A/B/C, relay, HA failover, restart/recovery, RFQ, auctions all green — full back-compat preserved
- `java -jar market-app-*-boot.jar -Dmarket.topology=ROLE_DRIVEN --spring.profiles.active=matching-primary` boots cleanly in ~3s with the engine ready to receive commands (queues are JVM-local for now — see B-3 below)

**What B-2 deferred to B-3**:

- The transport queues are still `InProcessTransport` (JVM-local). The matching JVM can't actually receive commands from a separate session JVM yet. B-3 swaps these to `ChronicleQueueTransport` + `ChronicleQueueTransportMatchingSide` using `market.transport.matching-channel.chronicle-path` config. The bean wiring shape doesn't change — only the bean instances do.
- Session-side `SessionTransportConfiguration` counterpart that wires the session-side `ChronicleQueueTransport`.
- Per-role config-overlay generation in `ManifestHostResolver` so each launched JVM gets the right Chronicle paths.

## T-0091 Phase B-3 partial: CHRONICLE mode wired in MatchingTransportConfiguration (2026-05-14)

`MatchingTransportConfiguration` now supports both `IN_PROCESS` and `CHRONICLE` transport modes via the `market.transport.matching-channel.type` property.

**Config schema** (read via `@Value`, not `MarketProperties`, per the
nested-record binding fragility note):

| Property | Default | Purpose |
|---|---|---|
| `market.transport.matching-channel.type` | `IN_PROCESS` | `IN_PROCESS` or `CHRONICLE` |
| `market.transport.matching-channel.chronicle-path` | `""` | Root dir for Chronicle Queue files (required when `type=CHRONICLE`) |
| `market.codec.type` | `SBE` | `SBE` or `TEXT` for the Chronicle-mode codec |

**Behaviour**:

- `IN_PROCESS` (default): JCTools-backed `InProcessTransport` + `InProcessTransportMatchingSide`. Queues are JVM-local; a separate session JVM cannot reach this matching engine. Useful for boot-only smoke tests.
- `CHRONICLE`: file-mediated IPC via `ChronicleQueueTransport` (session-facing) + `ChronicleQueueTransportMatchingSide` (matching-engine view). Both point at `<chroniclePath>/commands/` and `<chroniclePath>/events/`. The session JVM's transport config (B-3 follow-on) wires the matching-facing side of the same queue pair.

**Codec bean**: provided unconditionally by `MatchingTransportConfiguration` (since the role config activates only in `ROLE_DRIVEN` topology — no collision with `TopologyBCConfiguration.codec` which is topology-gated). `SBE` (default) or `TEXT`.

**Verification**:
- 183 market-app unit tests green
- 40 system tests across A/B/C, relay, HA failover, restart, RFQ, auctions all green — full back-compat preserved in `IN_PROCESS` mode
- `java -jar ... -Dmarket.topology=ROLE_DRIVEN --spring.profiles.active=matching-primary` with `matching-channel.type=CHRONICLE` boots in 3.5s, creates Chronicle Queue files at the configured path (`commands/`, `events/`, with `metadata.cq4t` files)

**What B-3 still needs (B-3 follow-on / B-4)**:

- **`SessionTransportConfiguration`** — role-gated `@Profile("session-active") @ConditionalOnProperty(market.topology=ROLE_DRIVEN)`. Mirrors `MatchingTransportConfiguration`'s switch but on the session JVM side: in `CHRONICLE` mode it wires a `ChronicleQueueTransport` (session-facing) using the matching JVM's chronicle path. The session JVM then has a working `matchingTransport` bean that's actually backed by file-mediated IPC to the matching JVM.
- **`ManifestHostResolver`** — passes `-Dmarket.topology=ROLE_DRIVEN`, `-Dmarket.transport.matching-channel.type=CHRONICLE`, and per-shard chronicle paths to each launched JVM. The matching and session JVMs for the same shard must receive the same chronicle path.
- **`TopologyBSystemTest`** (B-4) — drives the orchestrator to deploy two real JVMs (matching + session) connected via Chronicle Queue, sends a FIX order through, asserts round-trip.

## T-0091 Phase B-3 session-side: SessionTransportConfiguration landed (2026-05-14)

Session-side counterpart of `MatchingTransportConfiguration`. Symmetric design: role-gated, `@ConditionalOnProperty(market.topology=ROLE_DRIVEN)`, `IN_PROCESS` vs `CHRONICLE` switch on the same `market.transport.matching-channel.type` property.

**Beans**:
- `codec` — must match the matching JVM's codec (`SBE` default).
- `matchingTransport` (session-facing view, `@Primary`) — in `CHRONICLE` mode this is a `ChronicleQueueTransport` pointing at the same `chronicle-path` as the matching JVM. Session code that injects `Transport<MatchingCommand, MatchingEvent>` now gets a working file-mediated IPC channel.

**Symmetric IPC verified end-to-end at the bean-wiring level**: spawned two real subprocess JVMs in this session pointing at the same `/tmp/role-boot/chronicle/` root —
- Matching JVM (`--spring.profiles.active=matching-primary`): booted in 6.05s
- Session JVM (`--spring.profiles.active=session-active`): booted in 6.32s
- Both opened the same Chronicle Queue files (`commands/metadata.cq4t`, `events/metadata.cq4t`) without contention
- No bean wiring failures in either JVM

**Verification**:
- 183 market-app unit tests green
- 33 system tests across A/B/C, relay, HA failover, restart, RFQ, auctions all green — full back-compat preserved in `IN_PROCESS` mode
- Two-JVM simultaneous boot test: both processes share chronicle-path without conflict

**What still gates the T-0091 smoke**:

- **`ManifestHostResolver` plumbing** — generate the shared chronicle path per shard, pass `-Dmarket.topology=ROLE_DRIVEN`, `-Dmarket.transport.matching-channel.type=CHRONICLE`, and `-Dmarket.transport.matching-channel.chronicle-path=<path>` on each launched JVM's command line. Both matching and session JVMs for a given shard must receive the same chronicle path.
- **`TopologyBSystemTest`** (B-4) — drive the orchestrator to deploy two real JVMs connected via Chronicle Queue, send a FIX order through, assert order round-trip via the cross-JVM IPC.

## T-0091 Phase B-3 plumbing landed: ManifestHostResolver injects ROLE_DRIVEN + chronicle paths (2026-05-14)

`ManifestHostResolver.buildCommand` now synthesizes the full launch command an orchestrator-spawned market-app JVM needs to run in `ROLE_DRIVEN` mode against the Chronicle Queue matching channel.

**Generated command shape**:
```
java <JVM flags>
     -jar <artifact.jar>
     --spring.config.additional-location=file:<configOverlay>
     --spring.profiles.active=<role.wire()>
     --market.topology=ROLE_DRIVEN
     [--market.transport.matching-channel.type=CHRONICLE
      --market.transport.matching-channel.chronicle-path=<transportRoot>/matching
      (for matching-primary, matching-standby, session-active)]
```

**JVM flags**: `--enable-preview`, `--sun-misc-unsafe-memory-access=allow`, `-XX:+EnableDynamicAgentLoading`, `-Xshare:off`, plus the standard `--add-opens` set required by Agrona / Chronicle Queue on Java 25. Matches `OrchestratorProcessFixture`'s spawn flags exactly — coordinator-driven launches now have the same runtime environment as fixture-driven ones.

**Chronicle path**: `<transportRoot>/matching`, where `transportRoot` is a new `CoordinatorProperties` field defaulting to `/tmp/market-orchestrator-transport`. All three matching-channel roles (`matching-primary`, `matching-standby`, `session-active`) receive the same path so the matching JVMs and the session JVM agree on the on-disk Chronicle Queue files.

**Wired** in `OrchestratorCoordinatorApplication.hostResolver` from `props.transportRoot()`.

**Verification**:
- 60 orchestrator unit tests green
- 23 system tests across A/B/C, HA failover, persistence-restart, RFQ green — back-compat preserved
- Earlier session validated that two real JVMs (matching + session) can share the same Chronicle Queue files at the bean-wiring level; this plumbing means the orchestrator-driven deploy will now generate command lines that produce the same configuration

**What remains for T-0091's smoke**:

- **`TopologyBSystemTest`** (B-4) — drive the orchestrator to deploy two real JVMs (matching + session) on a Topology B manifest, send a FIX order via QuickFIX/J, assert the order round-trips through the cross-JVM Chronicle Queue IPC, and validate the audit chain. The pieces are all in place; this is the integration test that exercises them together.

## T-0091 Phase B-4a partial: ManifestHostResolver unit test (2026-05-14)

`ManifestHostResolver` refactored to take a `Supplier<Optional<DeploymentManifest>>` instead of `EtcdManifestStore` directly, enabling unit testing without the etcd store. Production wiring in `OrchestratorCoordinatorApplication` now passes `() -> manifestStore.read().map(ManifestWithRevision::manifest)`.

**Unit test** at `market-orchestrator/src/test/.../coordinator/ManifestHostResolverTest.java` — 10 tests covering:

- `matching-primary`, `matching-standby`, `session-active` all get `chronicle-path` arg
- Matching and session roles share the same chronicle path (critical for IPC to work)
- Non-matching-channel roles (e.g. `audit`) get `--market.topology=ROLE_DRIVEN` but **no** chronicle path
- Command starts with `java` + required Agrona/Chronicle JVM flags (`--enable-preview`, `--add-opens java.base/jdk.internal.misc=ALL-UNNAMED`, etc.)
- Spring CLI args present (`--spring.config.additional-location=file:...`, `--spring.profiles.active=...`)
- Error cases: missing role separator, unknown host, role not declared on host, manifest missing

**Verification**:
- 10 new tests green
- Full orchestrator unit suite at 70 tests (was 60) — all green

**What still gates the full T-0091 smoke** (B-4b — next session(s)):

The full orchestrator-driven `TopologyBSystemTest` (`OrchestratorProcessFixture` spawn + CLI deploy + FIX round-trip + audit assertion) needs every Topology-B-required role to boot cleanly. So far only `matching-primary` and `session-active` have been verified to boot in role-only mode. The remaining 7 roles (`sequencer-active`, `sequencer-standby`, `matching-standby`, `market-data-primary`, `market-data-standby`, `audit`, plus the orchestrator-coordinator-active / etcd which aren't market-app) likely have similar cross-cutting bean issues that need fixing one slice at a time, in the same pattern as Phase A:

1. Smoke-boot each role JVM with `--spring.profiles.active=<role>` + `-Dmarket.topology=ROLE_DRIVEN`
2. Catalog the first bean-resolution failure
3. Fix (move producer to always-active config OR make consumer null-tolerant OR gate the over-eager `@Component`)
4. Repeat until clean boot

After all 9 roles boot, the integration test itself becomes:
- Use `OrchestratorProcessFixture` (already built) to spawn etcd + coordinator + agent
- Submit the Topology B manifest via the CLI (`orchestrator apply --manifest topology-b.yaml`)
- Trigger deploy (`orchestrator deploy --operator alice`)
- Poll deploy state until RUNNING
- Connect a `FixTestClient` to the session JVM's order-entry port
- Send a `NewOrderSingle`, assert `ExecutionReport(New)`
- Read the audit log file, assert PHASE_TRANSITION chain

## T-0091 Phase B-4 remaining-role boots: all 10 Topology B roles boot clean (2026-05-14)

Batch-tested every Topology-B-required market-app role in role-only `ROLE_DRIVEN` mode and fixed the remaining gaps. **Every role now boots in ~2.5–4.5s with `Started MarketApplication` log line and no bean-resolution failures**:

| Role | Boot status | Notes |
|---|---|---|
| `session-active` | ✅ ~5s | B-3 |
| `matching-primary` | ✅ ~3s | B-2 |
| `audit` | ✅ ~2.7s | clean from existing config |
| `sequencer-active` | ✅ ~2.6s | clean — no bean wiring issues |
| `sequencer-standby` | ✅ ~2.8s | clean |
| `matching-standby` | ✅ ~4.3s | shares `MatchingTransportConfiguration` with primary |
| `market-data-primary` | ✅ ~3.1s | needed `MarketDataTransportConfiguration` + stub session config |
| `market-data-standby` | ✅ ~3.3s | same as primary |
| `rfq-active` | ✅ ~2.6s | clean |
| `admin-active` | ✅ ~2.6s | clean |

**Fix landed**: `MarketDataTransportConfiguration` (mirror of `MatchingTransportConfiguration`, gated on `@Profile({"market-data-primary","market-data-standby"}) @ConditionalOnProperty(market.topology=ROLE_DRIVEN)`). Provides the `marketDataLeaseManager` fallback bean for market-data-only JVMs. The `@ConditionalOnProperty` guard prevents `BeanDefinitionOverrideException` with `TopologyBCConfiguration` in single-JVM mode.

**Config note for the eventual IT**: the market-data role's `MarketDataFIXAcceptor` rejects boot with `No acceptor sessions found in settings` if no FIX session is configured. The per-role config overlay generated for the market-data JVM must include at least one MARKET_DATA-type session in `market.sessions.list`. Same pattern likely applies to other FIX-acceptor-bearing roles — the per-role overlay generator (B-4c) needs to know which roles need which session-config subsets.

**Verification**:
- 183 market-app unit tests green
- 26 system tests across A/B/C, relay, HA failover, restart, RFQ all green — back-compat preserved
- All 10 Topology B roles boot independently in `ROLE_DRIVEN` mode

**What's now finally remaining for the T-0091 smoke** (B-4b — the integration test):

The structural and per-role boot work is done. The remaining work is integration-test composition:

1. **Per-role config-overlay generator** — `ManifestHostResolver` or a sibling helper synthesizes the right YAML overlay per role (the market-data role needs session config, audit/sequencer don't). This can live in the test harness for v1 since the orchestrator's `ArtifactSpec.configOverlay` is a file path — a single overlay can be shared if it covers all roles' needs, or per-role overlays can be generated and referenced from per-role manifests.
2. **`TopologyBSystemTest`** in `market-system-tests`:
   - Use `OrchestratorProcessFixture` to spawn etcd + coordinator + agent
   - Submit the Topology B manifest via CLI
   - Trigger deploy
   - Poll deploy state until RUNNING (all 10 process records terminal-positive)
   - Connect `FixTestClient` to session JVM's port, send `NewOrderSingle`, assert `ExecutionReport`
   - Read audit log, assert PHASE_TRANSITION chain

## T-0091 Phase B-4b scaffolded: TopologyBMultiProcessSystemTest (2026-05-14)

Test class landed at `market-system-tests/src/test/.../systemtest/TopologyBMultiProcessSystemTest.java`. Direct two-JVM FIX-roundtrip test (no orchestrator-driven deploy in this slice — that requires manifest filtering work for non-market-app roles which is its own task):

- Allocates two ports via `SharedPortAllocator`
- Writes a YAML overlay with the Chronicle path, firm/session config, and per-role applicable fields
- Spawns matching-primary JVM via `ProcessBuilder` with the same JVM flags / `ROLE_DRIVEN` / Chronicle-path args that `ManifestHostResolver` would synthesize in a real orchestrator deploy
- Spawns session-active JVM the same way, sharing the Chronicle path
- Polls each JVM's log file for the `Started MarketApplication` marker (~45s deadline)
- Connects a `FixTestClient` to the session JVM's order-entry port, sends a `NewOrderSingle`, asserts the `ExecutionReport(New)` round-trip

**Currently `@Disabled`** with explanation. Reaches the FIX-logon stage successfully (proving the Phase B per-role JVM transport infrastructure works), but the session JVM rejects the logon with `Logon attempt when session is disabled`. This is a separate FIX-session-enablement / market-state issue:

The in-JVM `TopologyBSystemTest` base class in `market-test-support` calls `marketStateManager.open()` in `@BeforeEach`. Our subprocess test can't do this directly. Three plausible enablement paths for follow-on work:

1. Add an `application-startup` flag (e.g. `market.startup.initial-state=OPEN`) that initialises the market open at boot
2. Enable admin-REST on the session JVM and trigger market open from the test
3. Configure a trading schedule that has the current wall-clock time falling in the CONTINUOUS window

**What this test proves about Phase B**:
- Both per-role JVMs spawn under `-Dmarket.topology=ROLE_DRIVEN` with the role-specific Spring profile
- The role-gated transport configs activate correctly (`MatchingTransportConfiguration`, `SessionTransportConfiguration`)
- Chronicle Queue files materialize at the shared path
- Each JVM opens its end of the queue pair without contention
- The session JVM's QuickFIX/J acceptor binds to its port
- TCP socket from a FIX client connects to the acceptor

The full FIX-round-trip assertion needs the market-state enablement work above.

## Cross-process transport modes — the three-cell matrix

T-0091's Phase B (matching channel) and the upcoming Phase C (admin broadcast) follow the same shape. Each cross-process transport has three implementations switched by a `*.type` property:

| Transport | `IN_PROCESS` | `CHRONICLE` (Topology B) | `AERON` (Topology C/D) |
|---|---|---|---|
| Matching channel | Phase A baseline (single JVM) | Phase B-3 ✅ (`ChronicleQueueTransport`) | **T-0092 scope** (mirror of `MarketDataRelayAeronConfiguration`) |
| Admin broadcast | (in-context bean) | **Phase C — next** (Chronicle Queue) | **T-0092 scope** |

**Design rule**: every new cross-process channel introduced for ROLE_DRIVEN topologies follows this three-cell pattern. The `*Configuration` class branches on `market.<channel>.type` and produces the right `@Bean` for each mode. Bean-wiring shape is identical across modes — only the impl instance differs. This means:

- Implementing the Chronicle variant unblocks Topology B
- Implementing the Aeron variant unblocks Topology C/D — config change in `ManifestHostResolver`, not a refactor
- The `IN_PROCESS` fallback is mostly redundant but kept for boot-only smoke tests where a role JVM needs to start without a real peer

**Why introduce the property switch up-front when implementing Chronicle**: avoids a refactor later. The Chronicle impl + the property switch is ~5 extra lines vs hardcoding Chronicle. The Aeron impl then drops into the same switch as a third branch. Compare to retrofitting the switch post-hoc, which would mean refactoring tested code.

The market-data layer already follows this pattern (`MarketDataPrimaryConfiguration` for Chronicle, `MarketDataPrimaryAeronConfiguration` for Aeron — though there it's split by file rather than by `type` property). The role-driven configs adopt the property-switch form since the role profile is shared across modes.

## Per-role config overlay schema

Each role's JVM reads the same `application.yml` plus a role-specific overlay. Port keys are role-scoped:

| Key | Used by role | Meaning |
|---|---|---|
| `market.order-entry.port` | `session-active` | FIX 4.4 order-entry acceptor port |
| `market.drop-copy.port` | `session-active` | Drop-copy acceptor port |
| `market.market-data.port` | `market-data-primary` | Market-data acceptor port |
| `server.port` | every role with Actuator | Spring Boot HTTP port (health/metrics) |
| `market.persistence.command-log-path` | `sequencer-active/standby`, `matching-primary/standby` | Chronicle Queue path |
| `market.persistence.event-log-path` | `matching-primary/standby`, `market-data-primary` | Chronicle Queue path |
| `market.persistence.snapshot-path` | `matching-primary/standby` | Snapshot directory |

The orchestrator's `ArtifactSpec.configOverlay` resolves to a per-deployment overlay YAML. v1 has one overlay file per deployment; future hardening can introduce per-role overlay files.

## Rollout

1. **Mechanism slice** (this session): land `spring.profiles.group` aliases in `application.yml`; no `@Configuration` annotation changes; existing tests stay green.
2. **Session-active pilot** (this session): apply `@Profile("session-active")` to session-only `@Configuration` classes that currently have no profile gate. Re-run the system-test suite; every existing Topology B / C test must still pass because the topology profile groups activate `session-active`.
3. **Matching slice** (subsequent session): split `TopologyBCConfiguration` and apply `@Profile("matching-primary | matching-standby")` to matching-relevant classes.
4. **Market-data slice** (subsequent session): resolve the relay-vs-standby ambiguity in `MarketDataConfiguration`'s negative profile gate; apply per-role gates.
5. **Sequencer + audit + rfq + admin slices** (subsequent sessions): same pattern, one per session.
6. **`OrchestratorTopologyBMultiProcessIT`** (final session): spawn the per-role JVM set via `OrchestratorProcessFixture`, drive a FIX order round-trip, assert inter-JVM order flow.

Each slice ends with the full existing system-test suite green. If a slice breaks back-compat, it stays in-flight until fixed before moving to the next.

## Phase C: admin command bus — moving the trading scheduler to `admin-active`

### Architectural revisit

Phase A gated `TradingScheduleConfiguration` and `EodResetScheduler` to `session-active`. That was a stopgap — both classes wire scheduled phase-transition emitters that produce `MatchingCommand`s. They were placed in `session-active` because the matching transport bean lived there in (then) single-JVM mode.

**The right home is `admin-active`.** The trading scheduler is operational/control-plane (when does the market open?), not session-layer (how do FIX messages translate). In role-decomposed Topology B+, the responsibilities split cleanly:

- `admin-active`: produces admin commands — both operator-driven (REST) and schedule-driven (`TradingScheduler`). They are semantically identical downstream.
- `session-active`: consumes admin commands, applies session-layer effects (open/close market-wide gate, suspend participants, block targets).
- `matching-primary` (and `standby`): consumes admin commands, applies matching-layer effects (halt instrument, kill switch, instrument-state transitions).
- `market-data-primary`: consumes admin commands relevant to its broadcast (e.g. instrument suspend).

### The market-state OPEN/CLOSE gap

`AdminCommandType` today has per-instrument trading-state commands (HALT/RESUME/SUSPEND_INSTRUMENT) but no market-wide gate command. The market-wide gate is `MarketStateManager.open()` / `.close()` — a session-side boolean that `PreTradeValidator` consults. Production opens this via `TradingScheduler` firing at the configured wall-clock time, not via admin REST.

Two new `AdminCommandType` values capture the market-wide gate as proper admin commands so they flow through the same broadcast channel as everything else:

- `MARKET_STATE_OPEN` (session-layer-direct, `stateMutating=true`, `killSwitch=false`, not sequenced)
- `MARKET_STATE_CLOSE` (similar)

`session-active` applies these by calling `MarketStateManager.open()`/`.close()`. Matching, market-data, etc. ignore them (they don't gate on the market-wide flag).

### Wiring under ROLE_DRIVEN

`AdminBroadcastConfiguration` already exists in `market-app` (Feature 031). It gates on `market.admin.broadcast.mode` = `PRIMARY` / `TAILER`. Phase C adapts it to ROLE_DRIVEN by introducing the per-role activation:

| Role | Broadcast mode | Behavior |
|---|---|---|
| `admin-active` | PRIMARY | Owns the channel writer; admin REST + `TradingScheduler` both publish |
| `session-active`, `matching-primary`, `matching-standby`, `market-data-primary`, `market-data-standby`, `audit` | TAILER | Owns a channel reader + daemon-thread tailer; dispatches to per-role consumer handlers |

Mode chosen by `market.admin.broadcast-channel.type` = `IN_PROCESS` / `CHRONICLE` / `AERON`, matching the three-cell matrix. Phase C implements `IN_PROCESS` (single-JVM back-compat) + `CHRONICLE` (Topology B); `AERON` is T-0092's scope.

### Sub-slices (one landable per session)

- **C-2**: Add `MARKET_STATE_OPEN` and `MARKET_STATE_CLOSE` to `AdminCommandType`. Extend `AdminBroadcastFrame` encode/decode (likely no schema change since the frame is generic; just new command-type values). Unit tests for round-trip of the new types.
- **C-3**: Move `TradingScheduleConfiguration` and `EodResetScheduler` from `@Profile("session-active")` to `@Profile("admin-active")`. Replace the `Transport<MatchingCommand, MatchingEvent>` injection with an `AdminBroadcastChannel` publish path for market-wide state. Per-instrument trading commands (HALT/RESUME) stay matching-direct since they're already sequenced through matching; only the market-wide open/close moves to admin broadcast.
- **C-4**: Build a role-gated `AdminBroadcastConfiguration` adapter with the `market.admin.broadcast-channel.type` switch. `admin-active` produces a PRIMARY channel + `AdminBroadcastPublisher` (used by REST controllers and `TradingScheduler`). Other roles produce a TAILER channel + role-specific `AdminBroadcastConsumer` daemon thread.
- **C-5**: `session-active`'s admin-broadcast consumer dispatches `MARKET_STATE_OPEN` → `MarketStateManager.open()` and `MARKET_STATE_CLOSE` → `MarketStateManager.close()`. Same plumbing can later route `SUSPEND_PARTICIPANT` to `SessionRegistry.suspend(...)` etc. — Phase C only wires the market-state pair.
- **C-6**: `ManifestHostResolver` plumbing — add `-Dmarket.admin.broadcast-channel.type=CHRONICLE` + `--market.admin.broadcast-channel.chronicle-path=<transportRoot>/admin` to **every** role's launch command (admin-active publishes; everyone else subscribes). Per-deployment path under `<transportRoot>/admin`, distinct from the matching channel's `<transportRoot>/matching`.
- **C-7**: Update `TopologyBMultiProcessSystemTest` to spawn three JVMs (admin-active + session-active + matching-primary). Configure `TradingSchedule` in the overlay so the current wall-clock time falls in `CONTINUOUS` (or have the scheduler publish a one-shot MARKET_STATE_OPEN at boot+1s — TBD per which is simpler to test). Wait for the session JVM's MarketStateManager to flip open (poll a status endpoint or observe via FIX logon success). Drive FIX round-trip. Remove `@Disabled`.

Each sub-slice ends with full back-compat verified — `topology-a`/`topology-b`/`topology-c` profiles continue to wire the same beans because their group expansions include both `session-active` AND `admin-active`, so the moved configurations still load.
