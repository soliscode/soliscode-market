# T-0120 — Aeron Media Driver + Artio engine scaffolding

**Goal:** stand up the shared Artio infrastructure that T-0121 (MD migration) and T-0123 (session migration) depend on. No FIX functionality migrates here.

**Closure gate:** a smoke test verifies an Artio TestKit initiator can connect to an Artio acceptor running in the same JVM as the existing QFJ acceptors, without interfering with them.

## Files to add

| Path | Purpose |
|---|---|
| `market-app/src/main/java/com/soliscode/market/app/config/ArtioInfrastructureConfiguration.java` | Spring `@Configuration` — Media Driver lifecycle + Artio engine bean |
| `market-app/src/main/java/com/soliscode/market/app/config/ArtioProperties.java` | `@ConfigurationProperties` for `market.artio.*` settings |
| `market-app/src/test/java/com/soliscode/market/app/config/ArtioInfrastructureSmokeTest.java` | Logon round-trip smoke test |
| `docs/tech-design/reference/dependency-management.md` (edit) | New Artio + Aeron rows |

## Files to edit

| Path | Change |
|---|---|
| `pom.xml` (root) | Add `<dependencyManagement>` entries for `io.aeron:aeron-driver`, `io.aeron:aeron-client`, `uk.co.real-logic:artio-core`, `uk.co.real-logic:artio-codecs`, `uk.co.real-logic:artio-system-tests` (test-scope) |
| `market-app/pom.xml` | Add Artio + Aeron compile-scope dependencies |
| `market-app/src/main/resources/application.yml` | New `market.artio.*` section (defaults: embedded driver, SHARED threading, `/dev/shm/aeron-${user}` directory) |

## Decisions baked into this task

- **Single Media Driver per JVM**, embedded by default. Production deployments can flip to external via `market.artio.external-driver=true` (T-0123 era — production rollout decision).
- **Single Artio engine**, four FIX session configs added incrementally (T-0121 adds MD; T-0123 adds OE+Admin+DC).
- **In-memory `MessageStore`** per Q2 in ADR 032.
- **Aeron IPC channel** (`aeron:ipc`) for engine ↔ library communication within the same JVM. UDP unicast deferred to T-0123 if cross-JVM library deployment is needed.

## Configuration model

```yaml
market:
  artio:
    enabled: true
    external-driver: false                  # true ⇒ skip embedded MediaDriver
    aeron-directory: /dev/shm/aeron-${user}
    media-driver-threading-mode: SHARED     # SHARED | DEDICATED
    engine:
      acceptor-bind-host: 0.0.0.0
      # acceptor ports added in T-0121 (MD) and T-0123 (OE+Admin+DC)
      message-store: in-memory              # in-memory | aeron-archive (T-0123)
```

## Acceptance checklist

- [ ] `pom.xml` declares Artio + Aeron versions; transitive resolution clean (no version conflicts with existing Aeron use in `market-marketdata` for `AeronRelayChannel`).
- [ ] `ArtioInfrastructureConfiguration` boots an embedded `MediaDriver` + an empty Artio engine (no FIX sessions yet — that's T-0121's job).
- [ ] `ArtioInfrastructureSmokeTest`: start an empty engine, connect with `ArtioSystemTestKit` initiator (test-scope dependency), assert Logon round-trip. No QFJ involvement.
- [ ] `mvn install -Djacoco.check.skip=true -DskipTests` BUILD SUCCESS across all 18 modules with Checkstyle + ErrorProne + NullAway green.
- [ ] `mvn test` green; all existing QFJ-based tests continue to pass (Aeron Media Driver + empty Artio engine running alongside QFJ doesn't break anything).

## Out of scope

- Migrating any production FIX paths. That's T-0121 (MD) and T-0123 (session).
- Aeron Archive setup. That's T-0123 along with warm-standby work.
- Configuration of FIX session ports / SenderCompIDs. Those land in T-0121 and T-0123 as each role migrates.
