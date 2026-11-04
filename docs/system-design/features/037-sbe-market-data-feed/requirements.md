# Feature 037 — SBE Market Data Feed: Requirements

> See [design.md](design.md) for the SPI, schema layout, Aeron transport details, recovery protocol, control-plane integration, and phased delivery plan.
> See [`_index.md`](_index.md) for the tier-1 baseline this feature targets and the coexistence story with Feature 026.

---

## Rules

Rules are grouped by responsibility area. Each rule prescribes one observable behaviour and is referenced by acceptance criteria below.

### Plugin SPI (PLG)

#### Rule PLG-1 — Single SPI for all MD formats

Every market-data format the venue emits — including the in-tree default — implements the same `MdSbeFormatPlugin` interface. There is no privileged "built-in" code path that bypasses the SPI. This guarantees the SPI surface is exercised by the venue's own use, not just by third parties.

#### Rule PLG-2 — Plugin loading via Java `ServiceLoader`

External plugins are discovered at venue boot via `ServiceLoader.load(MdSbeFormatPlugin.class)`. The venue's own default plugin ALSO registers via `ServiceLoader` (its META-INF descriptor ships with the `market-marketdata` jar). A Spring bridge `@Bean` exposes the loaded plugins to the venue's DI graph but does not interpose on the SPI contract.

#### Rule PLG-3 — Plugins declare immutable identity

Each plugin reports `(formatId, schemaVersion)` at registration time. `formatId` is a short stable string (e.g., `"venue-default-v1"`, `"acme-itch-clone"`); `schemaVersion` is a positive integer. `(formatId, schemaVersion)` pairs must be unique across all loaded plugins at boot — duplicates cause boot to fail with a clear error naming both jars.

#### Rule PLG-4 — Plugins are channel-owning

A plugin owns one or more transport channels (Aeron `(channel, streamId)` tuples for multicast plugins, TCP `(host, port)` tuples for TCP plugins). The plugin declares its channels at registration; the venue is responsible only for wiring up matching-layer event dispatch to the plugin's `onBookChanged` / `onBookDelta` / `onTrade` / `onSecurityState` callbacks. Encoding and transport are the plugin's responsibility.

#### Rule PLG-5 — Plugins do not block the matching thread

Plugin callback methods (`onBookChanged`, etc.) run on the matching dispatch thread. They MUST be allocation-free on the hot path and MUST NOT do blocking I/O. Encode-once-into-pre-allocated-buffer-then-publish-to-Aeron is the canonical pattern (matches the existing `BookChangedBufferPool` + `Transport.send` pattern). Plugins that need to block (TCP retransmission service replies, etc.) MUST off-load to a dedicated thread.

#### Rule PLG-6 — Plugins are independent

A failure in one plugin's encode or publish path MUST NOT affect other plugins' delivery. The venue catches exceptions from plugin callbacks, logs them, and continues dispatching to other plugins. A failing plugin does not block the matching thread.

### Wire format (WIR)

#### Rule WIR-1 — SBE-encoded message body

All MD messages carry SBE-encoded bodies per the FIX SBE 1.0 / SBE 2.0 templating standard. Every message starts with the canonical 8-byte SBE message header (`blockLength`, `templateId`, `schemaId`, `version`).

#### Rule WIR-2 — Schema version in the header

The SBE `version` field in the header carries the schema version. v1 and v2 messages MAY coexist on the same channel during a rolling client migration. Decoder logic in subscribers branches on the header version. No "version" envelope outside the SBE header.

#### Rule WIR-3 — Default schema event types (v1)

The in-tree default plugin's v1 schema covers exactly these event types:

| SBE templateId | Event | Source |
|----------------|-------|--------|
| 1 | `SnapshotFullRefresh` | Initial snapshot on subscribe; periodic refresh (Phase 2) |
| 2 | `IncrementalRefresh` | `BookChanged` / `BookDelta` from matching |
| 3 | `TradeReport` | `Trade` event from matching; since schema version 3 (T-0307) also each RFQ trade, told apart by `mechanism` (`ORDER_BOOK`, `RFQ`) |
| 4 | `SecurityStatus` | Halt / suspend / resume / auction-phase transitions |
| 5 | `SystemEvent` | Session start / end / market-state transitions |

`templateId` values 6+ are reserved for future v2/v3 message types (e.g., RFQ events, admin broadcasts) without breaking v1 decoder logic.

#### Rule WIR-4 — Sequence number per channel

Every outbound message carries a 64-bit `seqNum` field. `seqNum` is **per-channel monotonic** and starts at 1 for each new channel binding. The matching-side `bookSeqNo` is NOT used as the wire `seqNum`; the plugin maintains its own counter so the channel sequence remains contiguous even when the matching layer emits events not visible on this channel (e.g., per-instrument bookSeqNos are dense within an instrument; channel seqNum is dense across all instruments on the channel).

#### Rule WIR-5 — Per-message instrument identifier

Every message that pertains to an instrument carries the matching-layer `instrumentId` (4-byte int). Subscribers filter client-side. This matches Nasdaq ITCH / NYSE XDP: one channel carries all instruments; subscriber filters.

#### Rule WIR-6 — Schema evolution is append-only

Within a (formatId, schemaId) pair, schema upgrades MAY:
- Add new fields at the end of an existing message's block.
- Add new optional fields at the end of a repeating-group entry.
- Add new message templates (new templateId values).
Schema upgrades MUST NOT:
- Remove existing fields.
- Reorder existing fields.
- Change the type of an existing field.
- Repurpose an existing templateId for a different message.

The default schema's version 2 (ADR 046) is the one exception: `Price` became a composite with an `int64` mantissa and a constant exponent of −9, and its unit changed from 10⁻⁴ to 10⁻⁹. The venue emits only version 2; a version 1 decoder must reject messages whose header version is 2, and consumers regenerate their decoders from the v2 schema.

Decoder code MUST tolerate trailing unknown bytes (read until `blockLength`, ignore the rest) so a v1 decoder reading a v2 message works for the v1 fields. This is the standard SBE evolution rule; we document it here so third-party plugins know the contract.

#### Rule WIR-7 — Endianness

All multi-byte fields are little-endian. Matches CME MDP 3.0 and Nasdaq ITCH; opposite of Aeron's wire (Aeron carries SBE bytes as opaque payload, so no conflict).

### Transport (XPT)

#### Rule XPT-1 — Default plugin uses Aeron UDP multicast

The in-tree default plugin publishes on Aeron with `aeron:udp?endpoint=…&interface=…` channels. Two channels per format-channel-pair (A/B; see Rule AB-1).

#### Rule XPT-2 — Transport is plugin-private

Plugins MAY use any transport: UDP multicast, TCP, IPC, file. The venue does not prescribe the transport; the plugin declares which transport-binding it owns and the venue's responsibility ends at handing the plugin the matching-layer events. This lets a third-party plugin emit on Solace, ZeroMQ, Kafka, etc., without venue changes.

#### Rule XPT-3 — TCP fallback plugin (Phase 3) ships in-tree

A second in-tree plugin emits the same SBE schema over TCP-per-subscriber. Each subscriber's TCP socket carries the same SBE wire bytes that the multicast plugin emits. Encoded once per event, framed with a 4-byte length prefix on TCP. The TCP plugin is for deployments where multicast is unavailable (cloud environments without IGMP support, dev/CI hosts).

#### Rule XPT-4 — Aeron MediaDriver is shared

The MediaDriver instance is shared across all Aeron-using subsystems (Feature 012 HA + Feature 037 MD). The MD subsystem does not start its own MediaDriver. Configuration: `market.aeron.media-driver.mode=EMBEDDED | EXTERNAL | DEDICATED-MD` selects the lifecycle.

#### Rule XPT-5 — Multicast group allocation

Each plugin declares its multicast endpoint(s) in its plugin manifest. The venue's deployment config maps the plugin's logical channel names to physical multicast addresses. This decouples plugin code from network deployment specifics.

### Recovery (REC)

#### Rule REC-1 — Periodic snapshot refresh on dedicated channel

The in-tree default plugin runs a periodic snapshot-refresh service that publishes a full `SnapshotFullRefresh` for every active instrument on a separate Aeron channel (the "snapshot channel") every `snapshot.refresh-interval-seconds` (default 30 s; matches NYSE XDP; CME uses 60 s). Subscribers tune in to the snapshot channel only when they need to recover.

#### Rule REC-2 — TCP retransmission service

Subscribers that detect a gap (seqNum N+1 expected, seqNum N+5 arrives) request retransmission by opening a short-lived TCP connection to the venue's retransmission service. The service replays the requested seqNum range from a circular buffer of recently-emitted messages. Buffer size: `retransmission.buffer-events` events (default 100 000; sized for ~10 s of peak load at the venue's per-channel rate).

#### Rule REC-3 — Retransmission service does not block matching thread

The retransmission service runs on a dedicated thread. It reads from the circular buffer (lock-free MPSC) populated by the live-feed publish path. The matching thread's publish is non-blocking; retransmission replies are best-effort.

#### Rule REC-4 — Subscribe-time snapshot

A subscriber that completes the control-plane subscribe receives an immediate `SnapshotFullRefresh` for each instrument it's entitled to and that is currently active. This bootstraps the subscriber without requiring it to wait for the next periodic refresh.

### Control plane (CTL)

#### Rule CTL-1 — Control plane is pluggable

The MD subsystem accepts a registered `MdSbeControlPlane` implementation. The in-tree default uses the venue's FIX session machinery (Feature 026 acceptor). External projects MAY ship a REST / gRPC / proprietary control-plane plugin by implementing the same SPI.

#### Rule CTL-2 — Subscribe authorises against the firm/session model

The default FIX control plane authorises subscribe requests against the same firm/session entitlement model used by Feature 026 (`market.firms[].sessions[].allowed-instruments`). A subscribe for an unauthorised instrument is rejected with the same `35=Y MarketDataRequestReject` reason codes Feature 026 uses.

#### Rule CTL-3 — Control plane delivers initial snapshot

When the control plane accepts a subscribe, the venue dispatches an immediate snapshot to the subscriber's MD channel. The control plane informs the subscriber of which multicast group / TCP port carries the live feed they should now tune in to.

#### Rule CTL-4 — Unsubscribe is per-channel

Subscribers may unsubscribe by sending a `35=V SubscriptionRequestType=2` (FIX control plane) or the equivalent in the active control plane. The venue records the unsubscribe in its entitlements but does not stop multicast emission — the subscriber simply stops listening. (Multicast is broadcast; no per-subscriber teardown is possible. The control-plane record matters for entitlement audit.)

### A/B feeds (AB)

#### Rule AB-1 — Two independent multicast groups per channel

Each Aeron-multicast-plugin's logical channel emits on TWO independent multicast groups (A and B). The two groups carry identical message bytes with identical seqNums; subscribers arbitrate (take whichever arrives first, dedupe by seqNum).

#### Rule AB-2 — A/B groups use distinct network paths

Operational rule (not enforced in code): A and B multicast groups SHOULD be configured on distinct NICs / switches / network fabrics where physically possible. This is what gives A/B its resilience value. The venue logs which interface each channel binds to so operators can verify deployment correctness.

#### Rule AB-3 — A/B emission is single-encode

The plugin encodes the message once into the pre-allocated buffer, then publishes the same buffer to both Aeron publications (A and B). No double-encode cost. The matching thread's publish cost is one encode + two `Aeron.offer(buffer)` calls.

### Channel × instrument mapping (CHN)

#### Rule CHN-1 — Default plugin: single channel for all instruments

The in-tree default plugin emits every instrument's MD on the same logical channel (one A/B pair). Subscribers filter client-side by `instrumentId`. Matches Nasdaq ITCH / LSE MITCH.

#### Rule CHN-2 — Plugin declares its instrument-to-channel mapping

The plugin SPI exposes a `Map<Integer instrumentId, ChannelId> mapping()` method. The in-tree default returns "everything → channel-0". Sharded plugins (Phase 3 or third-party) return arbitrary mappings.

#### Rule CHN-3 — Mapping is queryable from control plane

Subscribers can query the venue's control plane for the current `(instrumentId → channelId)` mapping so they know which channels to tune in to. This is a control-plane RPC, not a multicast emission.

### Coexistence with Feature 026 FIX MD (CO)

#### Rule CO-1 — FIX MD subsystem stays unchanged

The existing `MarketDataFIXAcceptor` + Rule-IMD-08 slot machinery is not modified by **this feature** (F-037). SBE MD runs as a parallel subsystem.

> **Supersession note (2026-05-18):** [Feature 038 — FIX Market Data Plugins, Rule MIG-1](../038-fix-market-data-plugins/requirements.md) introduces a strangler-fig migration of F-026's body-encoder (`DeltaEncoder` / `SnapshotEncoder`) into the new FIX MD plugin SPI. CO-1's "FIX MD is unchanged" wording reflects F-037's scope at the time of writing; F-038 supersedes it for the body-encoder seam. F-026's per-session framing, `IoThread` pool, MDReqID substitution, slot-coalesce machinery, and entitlement model all remain untouched per F-038 §7.2 — the strangler cut is body-encoder-only. The two SPIs (F-037 SBE, F-038 FIX) remain parallel per [ADR 030](../../system/decisions/030-parallel-md-spis.md).

#### Rule CO-2 — Both subsystems consume the same matching events

Both the FIX MD acceptor and SBE plugins receive `BookChanged` / `BookDelta` / `Trade` / `SecurityState` events from the matching layer via the same event-dispatch path. The matching layer emits once; both subsystems consume from a fan-out point upstream of either.

#### Rule CO-3 — Subscribers choose which subsystem to use at session-establishment

A FIX session opening against the FIX MD acceptor port gets the FIX 4.4 wire path. A subscribe request via the SBE control plane's FIX session gets the SBE wire path. A subscriber may use both simultaneously across two FIX sessions, but each session is bound to one subsystem.

#### Rule CO-4 — No double-delivery enforcement

The venue does not de-duplicate across subsystems. A subscriber that wants both FIX MD and SBE MD will receive both — the venue assumes this is intentional (e.g., A/B-arbitration across feed protocols, or migration testing).

## Acceptance Criteria

| ID | Criterion | Verification | Phase |
|----|-----------|--------------|-------|
| AC-1 | A jar with `META-INF/services/com.soliscode.market.marketdata.spi.MdSbeFormatPlugin` and a class implementing the SPI is auto-discovered at boot; `(formatId, schemaVersion)` shows up in `GET /actuator/info`'s `md.plugins` list. | integration | 1 |
| AC-2 | Two plugins with the same `(formatId, schemaVersion)` cause boot to fail with a log line naming both jars. | unit | 1 |
| AC-3 | The in-tree default plugin emits `IncrementalRefresh` (SBE templateId=2) on Aeron multicast for every `BookChanged` / `BookDelta` event from the matching layer. End-to-end: a test Aeron subscriber receives the SBE bytes and decodes them. | integration | 1 |
| AC-4 | An SBE decoder fails gracefully (logs + skips) when it encounters an unknown `templateId` in the wire stream. | unit | 1 |
| AC-5 | A v1-decoder reads the v1 fields of a v2-emitted message correctly (forward-compatibility: trailing v2 fields are ignored). | unit | 1 |
| AC-6 | Subscribers receive `seqNum=1` for the first message on a freshly-bound channel; seqNums are dense and monotonic per channel; per-instrument bookSeqNo can be sparse without affecting channel seqNum density. | integration | 1 |
| AC-7 | The default FIX control plane (`MdSbeFormatPlugin` ServiceLoader picks it up) accepts a `35=V SubscriptionRequestType=1` and emits an immediate `SnapshotFullRefresh` (SBE templateId=1) on the subscriber's channel. Unauthorised subscribe returns `35=Y` with the same reason code Feature 026 uses. | integration | 1 |
| AC-8 | A trade event from the matching layer results in `TradeReport` (SBE templateId=3) emitted on the channel within the plugin's encode budget. | integration | 1 |
| AC-9 | A `HALT_INSTRUMENT` admin command results in `SecurityStatus` (SBE templateId=4) emitted on the channel. | integration | 1 |
| AC-10 | Performance: at 100 orders/sec on dev hardware, matching-emit → multicast-egress p99 < 100 µs (vs FIX MD's ~6 ms slot-drain floor). Measured by `SbeMdLatencyIT`. | perf-IT | 1 |
| AC-11 | The default plugin emits on TWO independent multicast groups (A and B) for each logical channel; subscribers arbitrate-by-seqNum. A test that drops every other A-stream message verifies the B-stream backfills. | integration | 2 |
| AC-12 | Periodic `SnapshotFullRefresh` lands on the snapshot channel every `snapshot.refresh-interval-seconds` seconds; a subscriber that joins mid-flight gets a snapshot within `refresh-interval` seconds. | integration | 2 |
| AC-13 | TCP retransmission service replies with the requested seqNum range when in-buffer; replies with a "gap-too-old" error code when the requested range has aged out. | integration | 2 |
| AC-14 | TCP fallback plugin emits the same SBE bytes the multicast plugin emits, framed with a 4-byte length prefix, to each connected TCP subscriber. | integration | 3 |
| AC-15 | REST control plane plugin accepts a POST with subscribe details + auth token; returns the multicast group / port the subscriber should tune in to. | integration | 3 |
| AC-16 | The FIX MD acceptor (Feature 026) and the SBE MD subsystem both deliver MD for the same matching event when both have an active subscriber; FIX subscriber sees `35=W` / `35=X`, SBE subscriber sees the SBE `IncrementalRefresh`. | integration | 1 |
| AC-17 | A failing plugin (throws on every callback) does NOT prevent other plugins from receiving and emitting events. | integration | 1 |

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.md-sbe.enabled` | `true` / `false` | `true` | Master switch for the SBE MD subsystem. When `false`, no plugins are loaded and the subsystem is dormant. |
| `market.md-sbe.aeron.media-driver.mode` | `EMBEDDED` / `EXTERNAL` / `DEDICATED-MD` | `EMBEDDED` | How the Aeron MediaDriver is sourced. `EMBEDDED` = venue starts an in-process driver; `EXTERNAL` = connects to a driver started by the host; `DEDICATED-MD` = venue starts a driver in a separate process. |
| `market.md-sbe.default-plugin.enabled` | `true` / `false` | `true` | Whether the in-tree default SBE plugin is registered. Set `false` to use a third-party plugin instead without disabling the SPI. |
| `market.md-sbe.default-plugin.channels.live-a` | Aeron channel URI | `aeron:udp?endpoint=239.10.0.1:14001` | Live A-feed channel. |
| `market.md-sbe.default-plugin.channels.live-b` | Aeron channel URI | `aeron:udp?endpoint=239.10.0.2:14001` | Live B-feed channel. |
| `market.md-sbe.default-plugin.channels.snapshot` | Aeron channel URI | `aeron:udp?endpoint=239.10.0.3:14002` | Snapshot refresh channel. |
| `market.md-sbe.default-plugin.snapshot.refresh-interval-seconds` | positive integer | `30` | Cadence of periodic snapshot emissions per instrument. |
| `market.md-sbe.default-plugin.retransmission.port` | port number | `14010` | TCP port for the retransmission service. |
| `market.md-sbe.default-plugin.retransmission.buffer-events` | positive integer | `100000` | Circular-buffer capacity for retransmission. |
| `market.md-sbe.default-plugin.encode.buffer-bytes` | positive integer | `8192` | Per-event encode buffer size (sized for the largest schema message; default fits SnapshotFullRefresh with 10-level depth). |
| `market.md-sbe.control-plane.type` | `FIX` / `REST` / `NONE` | `FIX` | Which control-plane plugin to activate. `NONE` is for fully-open feeds (no auth). |
| `market.md-sbe.tcp-fallback.enabled` | `true` / `false` | `false` | Whether the TCP-fallback plugin runs. Disabled by default — opt-in for deployments without multicast. (Phase 3) |
| `market.md-sbe.tcp-fallback.port` | port number | `14020` | TCP fallback listener port. (Phase 3) |

## Edge Cases

- **MediaDriver crash mid-emission:** the matching thread's `Aeron.offer(buffer)` returns a "back-pressured" or "closed" sentinel. The plugin logs and drops the event for that channel; the next event re-attempts. Lost events are recovered by subscribers via the periodic snapshot + TCP retransmission path. The matching thread MUST NOT block on Aeron failure.
- **Subscriber joins mid-flight on the live channel:** their first received message is `seqNum=K` for some K > 1. They request retransmission of 1..K-1 from the TCP service (if needed) or wait for the next periodic snapshot.
- **Snapshot refresh during high-rate live updates:** snapshot emissions interleave with live updates on the snapshot channel only (they don't compete for the live channel). Subscribers know they're reading a snapshot from the message's `templateId=1`.
- **Channel seqNum wraparound:** at 1 µs per event, the 64-bit seqNum exhausts after ~585 000 years. Not a realistic edge case but documented for completeness.
- **Plugin throws during `onBookChanged`:** the venue catches, logs WARN with the plugin id + the event seqNum, increments a `md.plugin.errors{plugin=X}` metric, and continues. Three consecutive failures within a 1-second window trigger a `MD-PLUGIN-DEGRADED` admin event (alert path: operator decides whether to fail the plugin out).
- **Subscriber over-subscribes (asks for thousands of instruments via the control plane):** the control plane enforces the same `max-subscriptions-per-session` Feature 026 enforces. Over-subscribe is rejected with `35=Y reason=SUBSCRIPTION_LIMIT`.
- **A and B feeds out of sync:** the venue's plugin is the single emitter; A and B carry identical bytes. Out-of-sync means a multicast group has dropped messages independently — that's a subscriber-side observation. Subscribers arbitrate and dedupe by seqNum; the venue does not attempt to re-sync the feeds.
- **TCP retransmission requests for a seqNum range that aged out:** service responds with a `GAP_TOO_OLD` error code naming the oldest seqNum available. Subscriber recovers by reading the next periodic snapshot.
- **Boot-time plugin classpath conflict:** two plugins claim the same `(formatId, schemaVersion)` — boot fails per Rule PLG-3.
- **Plugin manifest declares an unreachable multicast endpoint:** plugin's `start()` fails with a clear error. The venue continues with the other plugins (Rule PLG-6).
- **FIX MD subscriber and SBE MD subscriber on the same firm/session:** both subsystems route the events to their respective wire paths; the subscriber gets both. Documented as intentional (Rule CO-4).
- **Idempotent subscribe:** a duplicate `35=V SubscriptionRequestType=1` for the same instrument returns the same `(channel, port)` info without creating a second subscription record. Control plane is idempotent by `(session, instrumentId)`.

## Out of Scope (v1)

- **Order-by-order book messaging** (Nasdaq ITCH / Eurex EOBI granularity). v1 ships level-aggregated. Order-level is a future schema extension.
- **Implied / synthetic instruments in the wire**: v1 emits only real instruments. Synthetics (RFQ-derived prices, strategy spread legs) are a v2 schema add.
- **MD for derivatives-specific events** (futures expiry, settlement, mark-to-market). v1 ships equity-style events; derivatives need their own message types.
- **Multi-region active-active MD**: v1 ships per-region. Active-active is bounded by ADR-027 (cross-region orchestration).
- **Subscriber-side latency arbitrage (FAST encoding)**: SBE is the only encoding. FAST is a separate compression layer; not in scope.
- **Inter-venue MD aggregation**: this feature is about emitting MD, not consuming it. A future feature would handle consuming external venues' SBE.
- **Compression of the wire** (LZ4, Zstd on the SBE bytes). Not in scope; SBE is already compact for the message types we ship.

## Dependencies

| Feature | Relationship |
|---------|--------------|
| [Feature 026 — Incremental Market Data](../026-incremental-market-data/_index.md) | Coexists; F-037 runs alongside, not as a replacement. Same matching events upstream; different wire path. |
| [Feature 012 — Matching-Layer Failover](../012-matching-failover/_index.md) | Aeron MediaDriver is shared between Feature 012 (HA lease + replay) and Feature 037 (MD multicast). |
| [Feature 014 — Session-Layer Recovery](../014-session-layer-recovery/_index.md) | The default FIX control plane plugin reuses Feature 014's session machinery for subscribe authentication and entitlements. |
| [Feature 015 — Config Service](../015-config-service/_index.md) | Plugin configuration (multicast endpoints, snapshot interval, retransmission buffer size) is distributed via the config service. |
