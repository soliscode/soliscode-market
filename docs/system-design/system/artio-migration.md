# Artio migration — system design

**Status:** active migration (ADR 032). This document is the operational + topology view of the migration; the **why** lives in ADR 032, and the **per-file commit lists** live in `docs/tech-design/artio-migration/`.

## Scope of this document

- Shared infrastructure: Aeron Media Driver lifecycle, Artio engine layout, port + session-binding configuration.
- Dictionary codegen pipeline: where Artio's compile-time decoder generation plugs into the existing Maven build, where the FIX 4.4 dictionary lives, how plugin-specific custom tags are handled.
- Wire-byte parity strategy: what the migration promises participants on the wire, and what it doesn't.
- Parity-testing approach for the dual-engine window: how T-0121 validates Artio MD against today's QFJ-MD output without breaking participants in the field.

## Infrastructure topology

### Aeron Media Driver

Single embedded `MediaDriver` per JVM, lifecycle-managed by Spring (`ArtioInfrastructure` config in `market-app`):

```
@Bean(initMethod = "start", destroyMethod = "close")
public MediaDriver mediaDriver(MarketProperties props) {
    var ctx = new MediaDriver.Context()
            .threadingMode(props.artio().mediaDriverThreadingMode())
            .aeronDirectoryName(props.artio().aeronDirectory())
            .dirDeleteOnStart(true)
            .dirDeleteOnShutdown(true);
    return MediaDriver.launch(ctx);
}
```

Configuration toggles via `market.artio.*`:
- `media-driver-threading-mode` — `SHARED` (dev/test default), `DEDICATED` (prod default for low-latency).
- `aeron-directory` — `/dev/shm/aeron-${user}` default; configurable for prod (typically a tmpfs mount).
- `external-driver` — boolean; when `true`, skip the embedded driver and connect to an externally-launched `MediaDriver`. Production deployments may externalise the driver for HA reasons (driver crash doesn't take down the JVM, and vice versa).

### Artio engine

**One engine, four FIX sessions** (Q1 decision in ADR 032). The engine owns the four acceptor ports:

| Acceptor | Port (default) | SessionType | Outbound message types |
|---|---|---|---|
| Order Entry | 9100 | `OE` | 35=8, 35=9, 35=j, 35=r, 35=BQ |
| Market Data | 9200 | `MD` | 35=W, 35=X, 35=Y, 35=f, 35=h |
| Drop Copy | 9300 | `DC` | 35=AE (TradeCaptureReport) |
| Admin | 9400 | `ADMIN` | 35=f, 35=h responses to admin commands |

Engine configuration:

```
new EngineConfiguration()
    .bindTo("0.0.0.0", port)
    .aeronChannel("aeron:ipc")
    .messageStore(MessageStore.inMemory())   // T-0121 default; T-0123 may switch to Aeron Archive
    .acceptorSessionAcquireHandler(...)
    .libraryConfiguration(...)
    .libraryAeronChannel("aeron:ipc");
```

The `MessageStore.inMemory()` choice (Q2 decision) mirrors today's `MemoryStoreFactory` behaviour exactly. T-0123 swaps in Aeron Archive when warm-standby work needs it.

### Session-to-role routing

Each Artio session has a `SenderCompID` / `TargetCompID` pair plus a port. Today's `SessionRegistry` (in `market-session`) already tracks `(senderCompId, targetCompId, sessionType)`. Under Artio:

- Logon arrives on a port → engine creates a `Session` → handler dispatches by port to one of: `MarketAcceptor`, `MarketDataFIXAcceptor`, `DropCopyFIXAcceptor`, `AdminFIXHandler`.
- `SessionRegistry` lookup still drives firm-id / allowed-instruments / cancel-on-disconnect. No change to this surface.
- The role dispatch (port → handler) is mechanical; `ArtioInfrastructure` config builds it.

## Dictionary codegen pipeline

Artio uses **build-time codegen** from FIX XML dictionaries via the `uk.co.real-logic:artio-codec-generation-plugin` Maven plugin. The pipeline:

```
market-marketdata/src/main/resources/FIX44.xml              ← venue's base dictionary
                              ↓ (artio-codec-generation-plugin)
market-marketdata/target/generated-sources/artio/...        ← typed decoder/encoder classes
                              ↓ (build-helper-maven-plugin add-source)
market-marketdata/src/main/java/...                         ← code can reference the generated classes
```

The same pattern is already in use for SBE codegen (see `market-marketdata/pom.xml` SBE plugin configuration). Artio codegen plugs in as a sibling Maven plugin execution; the build-helper plugin already aggregates `target/generated-sources/` into the compilation source set.

### Per-plugin dictionaries

External F-038 plugins (those discovered via `ServiceLoader`) ship their own `dictionarySource()` returning a FIX XML stream. Under QFJ today this is **runtime-parsed**. Under Artio:

- **Standard envelope** (Logon, Heartbeat, `35=V`, etc.) uses Artio's compile-time-baked FIX 4.4 decoder. Always available.
- **Plugin-specific custom tags** on standard messages — walked via Artio's `OtfFix` (on-the-fly) decoder through the existing `parseDialectMdReqExtensions(Session, MdRequestView)` SPI. No build-time codegen required for the plugin.
- The plugin's `dictionarySource()` remains useful for **validation reference + documentation** (the runtime can compare actual tag emit-set against the declared dictionary for diagnostics), but is not used for decoder generation.

This means **external plugin authors do not need a per-plugin Artio codegen pipeline** — see ADR 032's appendix for the full capability table.

### Adding a new dialect

If the venue adds a fully-new FIX dialect (different `BeginString`, e.g., FIX 5.0):
1. Add the dictionary XML to `market-marketdata/src/main/resources/`.
2. Add an `<execution>` block to the Artio codegen plugin configuration for the new dictionary.
3. Implement an `MdFixFormatPlugin` for the new dialect.
4. Rebuild; the generated decoders for the new dictionary are available.

For dialect variants that add custom tags to FIX 4.4 (the common case for venue-extended FIX 4.4), no new codegen is needed — the OTF path covers it.

## Wire-byte parity strategy

**Field-level parity, not byte parity** (Q4 decision in ADR 032).

### What we promise participants

- Same FIX field set on every outbound message.
- Same field values (semantically — `326=17` is `326=17` whether QFJ or Artio emits it).
- Standard FIX-header order: `8 → 9 → 35 → 49 → 56 → 34 → 52 → ... → 10`. Artio's default emit order is compliant.
- `52=SendingTime` precision stays **milliseconds** (matches today's QFJ output via `SENDING_TIME_FMT = "yyyyMMdd-HH:mm:ss.SSS"`).
- Checksum computation per FIX 4.4 (sum-of-bytes-modulo-256, formatted as zero-padded 3-digit).

### What we don't promise

- Exact byte-for-byte equality. Two FIX-compliant encoders may emit fields in different order within an optional-field group; both are valid FIX messages.
- The order of message types within a snapshot's `NoMDEntries` group is FIX-defined (bids then asks); both engines respect that.
- The internal padding bytes (none today in FIX 4.4; this is a clarification for future participants).

### What retires

- `Fix44StandardPluginWireParityTest` — its job was to keep F-026 and F-038 encoders byte-identical within QFJ during the F-038 strangler-fig. F-026 is gone (T-0110 closed); under Artio the test would compare an Artio encoder against a QFJ baseline that's also going away. **Retire as part of T-0121.**

## Parity-testing approach for the dual-engine window

Between T-0121 close (Phase 1 done; MD on Artio) and T-0123 close (Phase 2 done; session on Artio), the JVM runs QFJ session-layer + Artio MD-layer in the same process. The risk to manage: a regression in Artio MD that participants notice in production before the session-layer migration starts.

### Side-by-side validation in T-0121

T-0121's acceptance includes:
1. **Field-by-field comparison**: a test client connects to both the QFJ MD acceptor (kept live on an alternate port for the migration window) and the Artio MD acceptor on the live port; for each `35=W` / `35=X` / `35=f` / `35=h` received on Artio, the test compares field-by-field with the QFJ output. The two are kept connected to the same `MdFixSubscriptionRegistry` so they see identical event streams.
2. **Same `MarketDataLatencyIT` test**, two runs: against QFJ (recorded baseline) and against Artio. The Artio run must beat the QFJ baseline by ≥3× on p99 snapshot-rtt to count as the perf win that justifies the migration.

### Dual-engine operational window

During the window (after T-0121, before T-0123):
- QFJ session-layer (OE + Admin + DropCopy) on its current ports. No change for those participants.
- Artio MD-layer on the MD port. MD subscribers see a slightly different wire (per "what we promise" above) but no FIX-level difference.
- One Aeron Media Driver. One Artio engine with one acceptor session config (MD). The OE/Admin/DC sessions are still QFJ.
- Operational metrics: separate dashboards for QFJ-side and Artio-side latency / throughput for the duration of the window.

The window's length should be measured in **weeks**, not quarters — see ADR 032 §"Sequencing decision" on the inertia risk. T-0123 must have a committed close date when T-0121 lands.

## Operational model under Artio

### Process layout

Same as today: one JVM per venue process, with the addition of:
- An embedded Aeron Media Driver (or external — config-toggleable).
- Aeron IPC directory (tmpfs-mounted; ephemeral; recreated on restart).

The Aeron Archive (deferred to T-0123) adds:
- An Aeron Archive process (typically same host; can be remote in HA setups).
- Persistent archive directory (durable; matters for warm-standby replay).

### Metrics

- Today's QFJ-side metrics (`market.fix.session.*`) retire in T-0124.
- New Artio-side metrics: `market.artio.engine.*`, `market.artio.session.*`, `market.aeron.driver.*`. Surface and naming live in `docs/tech-design/artio-migration/observability.md` (a sub-task of T-0119).

### Failover behaviour

| Phase | Failover model | Participant TCP reconnect required |
|---|---|---|
| Today (QFJ) | Cold restart with log replay (Feature 014) | Yes |
| After T-0121 (MD on Artio, session on QFJ) | Same as today | Yes |
| After T-0123 (warm standby via Artio Library/Engine handoff) | Library handoff with virtual-IP failover | **No** |

The HA-topology re-open trigger that activated this migration is satisfied at T-0123 close, not T-0121 close.

### Recovery-time objective (RTO) — measured characteristics (T-0130)

The lease-based HA path (matching warm-standby via etcd lease, Feature 012; session-layer fast-restart, Feature 014) has an RTO with two components:

```
unplanned-failover RTO  ≈  lease_TTL_expiry_wait  +  promotion_and_first_accept
planned-failover  RTO   ≈                            promotion_and_first_accept   (no TTL wait — primary releases the lease voluntarily)
```

- **Lease-TTL floor is second-scale.** etcd leases are integer-second granularity (minimum TTL 2 s per `MarketConfigValidator`: `ttl ≥ 2 ∧ heartbeat < ttl/2`), and the matching standby's lease-acquire poll is heartbeat-bound (≥ 1 s). An *unplanned* (crash) failover must wait out the dead primary's lease expiry, so its RTO is **bounded by the lease TTL** — consistent with constitution **N-11** ("failover RTO bounded by lease TTL"). Sub-second-under-kill is therefore **not** achievable on this path.
- **The promotion component is fast.** The in-JVM `SessionLayerWarmStandbyRtoSystemTest` measures the promotion + first-order-accept latency (the non-TTL part) via a planned lease release → re-acquire → promote cycle: **~49 ms clean-state, ~2–3 ms under load / after high volume**. So a real unplanned failover lands at roughly `lease_TTL (2–10 s) + tens-of-ms`.
- **Session layer fast-restarts; it does not warm-stand-by** (Feature 014). On failover the participant's TCP connection to the dead primary drops and the client reconnects to the promoted node's OE acceptor (a fresh FIX session). The test client's `FixTestClient.reconnect(host,port)` models this re-point.

**What requires further work (not the lease path):**

- **Sub-second RTO + zero participant reconnect** needs the **Path-B** Artio `Library.release`/`acquire` handoff with virtual-IP socket takeover (Aeron Archive session-state replication). Tracked as **T-0137**.
- **Real-process (container) RTO verification** under an OS-level SIGKILL is written as `SessionLayerWarmStandbyRtoIT` (market-container-tests) but `@Disabled` until the app's `topology-c-primary` standalone deployment is repaired (a `codec` bean collision under `allow-bean-definition-overriding=false`, plus runtime config). Tracked as **T-0138**.

## Risks + mitigations

- **Artio API version churn.** Real Logic releases Artio actively; we pin to a specific version in T-0120 and re-pin only on explicit upgrade tasks.
- **Aeron Media Driver crashes.** Embedded driver crash takes the JVM down (same blast radius as today). External driver crash decouples the failure mode at the cost of one more managed process. Production-grade deployments should evaluate external driver via T-0123 design.
- **`FixTestClient` rewire is the largest single block.** 115 system tests depend on it. T-0123 must assess this risk in its first session and stop-and-report if the test-support migration alone looks like >6 sessions.
- **Plugin authors caught off-guard by the workflow change.** Mitigation: T-0119's tech-design folder includes a migration note for external plugin authors before T-0124 lands.
- **Aeron Archive operational footprint** (T-0123 risk). Archive adds a new operational surface — log file rotation, replay correctness across restarts, replication topology if any. T-0123 design covers it.

## Related

- ADR 024 — superseded by ADR 032; preserved as the why-we-migrate record.
- ADR 032 — this migration's decision document.
- `docs/tech-design/artio-migration/` — per-file commit lists (T-0119 deliverable).
- `performance-targets.md` — `§4.5` defines the tier-1 + binary-venue latency anchors.
- T-0119 → T-0124 — implementation tasks.
