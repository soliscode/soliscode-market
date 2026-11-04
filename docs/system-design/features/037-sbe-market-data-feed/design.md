# Feature 037 — SBE Market Data Feed: Design

> See [requirements.md](requirements.md) for operational rules and acceptance criteria.
> See [`_index.md`](_index.md) for the tier-1 baseline context and coexistence with Feature 026.
> Java implementation detail (concrete class names, library versions) lives in `docs/tech-design/features/037-sbe-market-data-feed.md` (generated when implementation starts).

---

## 1. Components

```
                              ┌─────────────────────────── Matching Layer ───────────────────────────┐
                              │   InstrumentProcessor.emit{BookChanged,BookDelta,Trade,...}          │
                              └──────────────────────────────────┬──────────────────────────────────┘
                                                                 │ event reference
                                                                 ▼
                                      ┌────────── MdSbeEventDispatcher (fan-out) ──────────┐
                                      │  Reads matching events from per-instrument out- │
                                      │  bound queue; iterates registered plugins;       │
                                      │  invokes each plugin's matching callback method  │
                                      │  on the matching dispatch thread.                │
                                      └──┬───────────────────────┬────────────────────┬──┘
                                         │                       │                    │
                                         ▼                       ▼                    ▼
                            ┌─ SbeDefaultPlugin (in-tree) ──────────┐  ┌─ AcmeItchClonePlugin (third-party) ─┐
                            │ encode → buffer → Aeron.offer(A & B)  │  │ (proprietary encoder + transport)    │
                            │                                       │  └──────────────────────────────────────┘
                            │  ┌────── Live channel A ───────┐      │
                            │  ▼                             ▼      │
                            │  Aeron pub               Aeron pub    │
                            │  (multicast group A)     (mc group B) │
                            │                                       │
                            │  ┌── Snapshot channel ───┐            │
                            │  ▼                       ▼            │
                            │  Aeron pub                            │
                            │  (mc group S)                         │
                            │                                       │
                            │  ┌── TCP Retransmission Service ─┐    │
                            │  ▼                               ▼    │
                            │  ServerSocket on retransmission.port  │
                            │  Replies from circular buffer of      │
                            │  recently-emitted messages            │
                            └───────────────────────────────────────┘

                                      ┌───── MdSbeControlPlane (pluggable) ─────────────────┐
                                      │  In-tree default: FIX session (reuses Feature 026 │
                                      │  acceptor's session machinery for subscribe       │
                                      │  authentication, entitlement checking, MDReqID    │
                                      │  tracking). Plugins can register alternative      │
                                      │  control planes (REST / gRPC).                    │
                                      └──────────────────────────────────────────────────┘
```

The MD subsystem has four logical components, each scoped to its responsibility:

1. **`MdSbeEventDispatcher`** — fan-out point upstream of all plugins. Receives matching events; invokes each registered plugin's appropriate callback (`onBookChanged`, `onBookDelta`, `onTrade`, `onSecurityState`). Runs on the matching dispatch thread; per Rule PLG-5 plugins MUST NOT block here.

2. **`MdSbeFormatPlugin` SPI + registry** — defines the plugin contract. The registry is populated at boot via `ServiceLoader` (Rule PLG-2). Each plugin owns its encoders, transport bindings, and channels.

3. **`MdSbeControlPlane` SPI** — defines how subscribers authenticate, subscribe, and learn which channels to tune in to. In-tree default uses FIX (Feature 026 session machinery); third-party plugins can implement REST / gRPC.

4. **In-tree default plugin (`SbeDefaultPlugin`)** — the venue's own SBE format. Implements `MdSbeFormatPlugin`; emits on Aeron multicast (A/B + snapshot channel); runs the TCP retransmission service.

The existing Feature 026 `MarketDataFIXAcceptor` subsystem stays untouched — it's a separate path from the matching layer (consumed by the legacy FIX MD 35=W / 35=X wire) that runs in parallel.

## 2. Plugin SPI

The Java interfaces below define the surface a plugin implements. Concrete classes live in `market-marketdata.spi`.

### 2.1 `MdSbeFormatPlugin`

```java
public interface MdSbeFormatPlugin {

    /// Stable plugin identity. Used in logs, metrics, control-plane lookup.
    /// Convention: lowercase-dotted, e.g. "venue.default.v1" or "acme.itch.v1".
    String formatId();

    /// Schema version. Distinct (formatId, schemaVersion) pairs may coexist;
    /// duplicates fail boot per Rule PLG-3.
    int schemaVersion();

    /// Channels this plugin owns. Each MdSbeChannelBinding declares its transport
    /// (Aeron multicast / TCP / IPC), its logical channel name, and its
    /// per-channel sequence-number counter.
    List<MdSbeChannelBinding> channels();

    /// Instrument routing: which logical channel carries which instrumentId.
    /// In-tree default returns "everything → channel 0". Sharded plugins
    /// return arbitrary mappings.
    MdSbeInstrumentRouter router();

    /// Lifecycle. start() called at venue boot after channel bindings
    /// resolved; stop() called at graceful shutdown.
    void start();
    void stop();

    /// --- Matching-event callbacks ---
    /// Called on the matching dispatch thread. Plugins MUST be allocation-
    /// free and MUST NOT block. Per Rule PLG-5.

    void onBookChanged(BookChanged event);
    void onBookDelta(BookDelta event);
    void onTrade(Trade event);
    void onSecurityState(SecurityStateEvent event);
    void onSystemEvent(SystemEvent event);
}
```

### 2.2 `MdSbeChannelBinding`

```java
public interface MdSbeChannelBinding {
    String channelName();            // "live-a", "live-b", "snapshot"
    MdSbeTransportKind kind();            // AERON_MULTICAST, TCP, IPC, FILE
    long nextSeqNum();               // per-channel monotonic counter
    void publish(MutableDirectBuffer buf, int offset, int length);
}
```

The plugin owns one `MdSbeChannelBinding` per logical channel. For Aeron-multicast plugins, `publish` calls `aeronPublication.offer(buf, offset, length)`. For TCP plugins, `publish` writes the framed bytes to each connected subscriber's socket.

### 2.3 `MdSbeControlPlane` SPI

```java
public interface MdSbeControlPlane {

    String name();   // "fix", "rest", "grpc", ...

    void start();
    void stop();

    /// Called by the in-tree default FIX plugin to deliver an immediate
    /// snapshot when the control plane accepts a new subscribe. Other
    /// implementations call this on their own subscribe-acceptance path.
    void deliverSnapshot(SessionId session, int instrumentId);

    /// Query: what channels does this subscriber's entitlements give
    /// access to? Result used in the response to the subscribe request.
    List<MdSbeChannelAccess> channelsFor(SessionId session);
}
```

### 2.4 Service descriptors

A plugin jar ships:

- `META-INF/services/com.soliscode.market.marketdata.spi.MdSbeFormatPlugin` with the fully-qualified class name of the plugin's implementation.
- Optionally: `META-INF/services/com.soliscode.market.marketdata.spi.MdSbeControlPlane` for an alternative control plane.

The venue's `MdSubsystemBootstrap` Spring `@Configuration` class invokes `ServiceLoader.load(MdSbeFormatPlugin.class)` and `ServiceLoader.load(MdSbeControlPlane.class)` at boot, validates uniqueness (Rule PLG-3), registers each plugin's channels with the dispatcher, and starts the plugins.

## 3. Default SBE Schema (v2)

Schema version 2 (ADR 046, T-0290) makes `Price` a composite that states its scale: an `int64` mantissa with a constant exponent of −9, the venue's price scale. A decoder generated from the schema reads the price correctly, and the header's `version=2` tells a version 1 decoder that it cannot read the message. Layouts are unchanged: the mantissa occupies the 8 bytes the v1 `int64` did.

**Schema version 3 (ADR 049, T-0307).** `TradeReport` gains `mechanism` (id 9, `TradeMechanism`,
`uint8`: `ORDER_BOOK` = 0, `RFQ` = 1), `sinceVersion="3"`, appended at the end of its block. A
version 2 decoder reads the block by its `blockLength` and skips the new byte, so it reads every
trade as before and cannot tell an RFQ trade from an order-book one. RFQ trades (Feature 011 Rule
MD-1) are published as `TradeReport`s with `mechanism` RFQ, the requester's side as
`aggressorSide`. No other message changes. The XML below shows version 2; the schema file
(`md-sbe-v1.xml`) is the reference.

```xml
<?xml version="1.0" encoding="UTF-8"?>
<sbe:messageSchema xmlns:sbe="http://fixprotocol.io/2016/sbe"
                   package="com.soliscode.market.marketdata.sbe.v1"
                   id="200" version="2"
                   semanticVersion="2.0"
                   description="Venue default MD wire schema"
                   byteOrder="littleEndian">

    <types>
        <composite name="messageHeader">
            <type name="blockLength" primitiveType="uint16"/>
            <type name="templateId" primitiveType="uint16"/>
            <type name="schemaId"   primitiveType="uint16"/>
            <type name="version"    primitiveType="uint16"/>
        </composite>
        <composite name="groupSizeEncoding">
            <type name="blockLength" primitiveType="uint16"/>
            <type name="numInGroup"  primitiveType="uint16"/>
        </composite>
        <enum name="Side" encodingType="uint8">
            <validValue name="BUY">0</validValue>
            <validValue name="SELL">1</validValue>
        </enum>
        <enum name="UpdateAction" encodingType="uint8">
            <validValue name="NEW">0</validValue>
            <validValue name="CHANGE">1</validValue>
            <validValue name="DELETE">2</validValue>
        </enum>
        <enum name="SecurityState" encodingType="uint8">
            <validValue name="TRADING">0</validValue>
            <validValue name="HALTED">1</validValue>
            <validValue name="SUSPENDED">2</validValue>
            <validValue name="AUCTION_PREOPEN">3</validValue>
            <validValue name="AUCTION_OPENING">4</validValue>
            <validValue name="AUCTION_CLOSING">5</validValue>
            <validValue name="CLOSED">6</validValue>
        </enum>
        <composite name="Price">                  <!-- mantissa × 10^-9 -->
            <type name="mantissa" primitiveType="int64"/>
            <type name="exponent" primitiveType="int8" presence="constant">-9</type>
        </composite>
        <type name="Quantity"   primitiveType="int64"/>
        <type name="SeqNum"     primitiveType="uint64"/>
        <type name="Timestamp"  primitiveType="uint64"/> <!-- nanos since epoch -->
        <type name="InstrumentId" primitiveType="int32"/>
    </types>

    <!-- templateId=1 -->
    <sbe:message name="SnapshotFullRefresh" id="1" semanticType="W">
        <field name="seqNum"       id="1" type="SeqNum"/>
        <field name="sendTime"     id="2" type="Timestamp"/>
        <field name="instrumentId" id="3" type="InstrumentId"/>
        <field name="lastBookSeqNo" id="4" type="SeqNum"/>
        <field name="state"        id="5" type="SecurityState"/>
        <group name="bids" id="10" dimensionType="groupSizeEncoding">
            <field name="level"    id="11" type="uint8"/>
            <field name="price"    id="12" type="Price"/>
            <field name="quantity" id="13" type="Quantity"/>
            <field name="orderCount" id="14" type="uint16"/>
        </group>
        <group name="asks" id="20" dimensionType="groupSizeEncoding">
            <field name="level"    id="21" type="uint8"/>
            <field name="price"    id="22" type="Price"/>
            <field name="quantity" id="23" type="Quantity"/>
            <field name="orderCount" id="24" type="uint16"/>
        </group>
    </sbe:message>

    <!-- templateId=2 -->
    <sbe:message name="IncrementalRefresh" id="2" semanticType="X">
        <field name="seqNum"       id="1" type="SeqNum"/>
        <field name="sendTime"     id="2" type="Timestamp"/>
        <field name="instrumentId" id="3" type="InstrumentId"/>
        <field name="bookSeqNo"    id="4" type="SeqNum"/>
        <group name="entries" id="30" dimensionType="groupSizeEncoding">
            <field name="side"     id="31" type="Side"/>
            <field name="action"   id="32" type="UpdateAction"/>
            <field name="level"    id="33" type="uint8"/>
            <field name="price"    id="34" type="Price"/>
            <field name="quantity" id="35" type="Quantity"/>
        </group>
    </sbe:message>

    <!-- templateId=3 -->
    <sbe:message name="TradeReport" id="3">
        <field name="seqNum"       id="1" type="SeqNum"/>
        <field name="sendTime"     id="2" type="Timestamp"/>
        <field name="instrumentId" id="3" type="InstrumentId"/>
        <field name="tradeId"      id="4" type="uint64"/>
        <field name="price"        id="5" type="Price"/>
        <field name="quantity"     id="6" type="Quantity"/>
        <field name="aggressorSide" id="7" type="Side"/>
        <field name="executionTime" id="8" type="Timestamp"/>
        <!-- schema version 3 (T-0307): <field name="mechanism" id="9" type="TradeMechanism" sinceVersion="3"/> -->
    </sbe:message>

    <!-- templateId=4 -->
    <sbe:message name="SecurityStatus" id="4" semanticType="f">
        <field name="seqNum"       id="1" type="SeqNum"/>
        <field name="sendTime"     id="2" type="Timestamp"/>
        <field name="instrumentId" id="3" type="InstrumentId"/>
        <field name="state"        id="4" type="SecurityState"/>
        <field name="reasonCode"   id="5" type="uint16"/>
    </sbe:message>

    <!-- templateId=5 -->
    <sbe:message name="SystemEvent" id="5">
        <field name="seqNum"       id="1" type="SeqNum"/>
        <field name="sendTime"     id="2" type="Timestamp"/>
        <field name="eventCode"    id="3" type="uint16"/>  <!-- session-start, session-end, market-state, etc. -->
    </sbe:message>

</sbe:messageSchema>
```

**Encoding cost target**: each event encodes in < 1 µs on the matching thread (single matching engine; dev hardware). The buffer is pre-allocated per plugin per thread; no allocation on the hot path.

## 4. Transport (Aeron multicast)

### 4.1 MediaDriver lifecycle

Per Rule XPT-4, the MediaDriver is shared across all Aeron-using subsystems. `market.md-sbe.aeron.media-driver.mode` selects the lifecycle:

- `EMBEDDED` — venue's main JVM starts a `MediaDriver` instance in `EmbeddedMode.NORMAL`. Suitable for dev / CI / single-host deployments.
- `EXTERNAL` — venue's JVM connects to a `MediaDriver` started by the host (e.g., a systemd-managed `MediaDriverLauncher`). Suitable for prod where the MediaDriver lifecycle is owned by the host.
- `DEDICATED-MD` — venue spawns a separate JVM running just the `MediaDriverLauncher`. Suitable when the venue wants the MediaDriver's GC and OS scheduling separated from its own.

### 4.2 Publications

Each plugin owns one Aeron `Publication` per `MdSbeChannelBinding`. The default plugin owns three publications (live-a, live-b, snapshot). Each is configured with:

- `aeron:udp?endpoint=<multicast-group>:<port>&interface=<NIC>` channel URI.
- `streamId` = plugin's reserved stream space + channel index (e.g., default plugin reserves stream 1; live-a=1, live-b=2, snapshot=3).
- MTU sized for the max-block message (10-level snapshot ≈ 256 bytes per side + header ≈ 600 bytes; safely under 1500-byte Ethernet MTU).

### 4.3 Publish path

On each matching event:

```
[matching thread]
  ↓ MdSbeEventDispatcher.dispatch(event)
  ↓ for each plugin: plugin.onBookChanged(event)
  ↓ [SbeDefaultPlugin.onBookChanged]
  ↓   bind to thread-local encode buffer
  ↓   encode SBE bytes
  ↓   seqNum = liveChannelA.nextSeqNum()
  ↓   stamp seqNum + sendTime in the buffer
  ↓   liveChannelA.publication.offer(buffer, 0, length)
  ↓   liveChannelB.publication.offer(buffer, 0, length)
  ↓   retransmissionBuffer.append(seqNum, buffer.slice(0, length))
  ↓ return
```

Single encode per event, two `offer()` calls (A and B), one circular-buffer append for retransmission. No allocation, no I/O.

### 4.4 Aeron offer back-pressure

If `Publication.offer(buf)` returns `BACK_PRESSURED` or `NOT_CONNECTED`:

- Increment `md.sbe.aeron.back-pressure{channel=X}` metric.
- Drop the event for that channel (the message bytes are still in the retransmission buffer; subscribers can recover).
- Do NOT retry — retry would block the matching thread.

The matching engine's outbound queue continues to drain. Lost events propagate to subscribers as a gap they recover via TCP retransmission or the next periodic snapshot.

## 5. Recovery model

### 5.1 Periodic snapshot refresh

A dedicated background thread (`SnapshotRefresher`) iterates the venue's known active instruments every `snapshot.refresh-interval-seconds`. For each instrument, it reads the matching engine's `DepthCache` entry (the same cache the FIX MD path reads from), encodes a `SnapshotFullRefresh` message, and publishes on the snapshot channel.

The snapshot channel is a third Aeron multicast group, distinct from live-a / live-b. Subscribers tune in to the snapshot channel only when they need to recover (mid-stream join, gap fill).

### 5.2 TCP retransmission service

A `RetransmissionService` listens on `retransmission.port`. Subscribers connect, send a small request frame (`format-id`, `channel-name`, `from-seqNum`, `to-seqNum`), and receive the requested message bytes back-to-back. Connection is short-lived (request-reply-close).

The service is fed by a per-plugin `RingBufferRetransmissionStore` that the matching thread appends to on each publish. Size: `retransmission.buffer-events` (default 100 000 events; at peak rate ~100k events/sec the buffer holds 1 s of history — enough for typical recovery scenarios).

Requests for seqNums older than the buffer's oldest entry receive a `GAP_TOO_OLD` error; subscribers fall back to the next periodic snapshot.

### 5.3 Subscribe-time snapshot

The default FIX control plane invokes `MdSbeControlPlane.deliverSnapshot(session, instrumentId)` when accepting a subscribe. This dispatches a one-shot snapshot to the subscriber. The snapshot is sent on the *snapshot channel* (same channel the periodic refresh uses) — subscribers identify their own by `seqNum` correlation (the channel is broadcast, not per-subscriber).

## 6. Control plane (in-tree default)

The default `MdSbeControlPlane` is the FIX session machinery from Feature 026. The control plane:

- Accepts `35=V` MarketDataRequest messages on a dedicated FIX acceptor port (separate from Feature 026's FIX MD port; lets clients pick which subsystem to use by port choice).
- Authenticates against the firm/session model (`market.firms[].sessions[].allowed-instruments`).
- For `SubscriptionRequestType=1` (subscribe+updates): records the subscription, sends an immediate snapshot via `deliverSnapshot`, and replies with a custom-FIX message naming the live multicast group + port the subscriber should join.
- For `SubscriptionRequestType=2` (unsubscribe): records the unsubscribe. Does NOT teardown the multicast publication (it's broadcast).
- For unauthorised subscribes: replies with `35=Y MarketDataRequestReject` matching Feature 026 reason codes.

The custom-FIX reply format for the subscribe-accept (since FIX 4.4 has no standard way to tell a subscriber "tune in to multicast group X") uses a user-defined tag pair:

```
8=FIX.4.4|...|35=Y|...|10000=multicast|10001=239.10.0.1:14001|10002=239.10.0.2:14001|10003=239.10.0.3:14002|10004=14010|...
```

(Custom tags 10000–10004 carry: `transport-kind`, `live-a-endpoint`, `live-b-endpoint`, `snapshot-endpoint`, `retransmission-port`.) Documented in the venue's client integration guide.

## 7. A/B feed architecture

A and B feeds carry identical bytes with identical seqNums. The plugin's `publish` path emits to both `Publication`s in sequence. Subscribers run a deduplication filter:

- Maintain a per-channel `lastDeliveredSeqNum`.
- On a packet with `seqNum > lastDeliveredSeqNum`: deliver, update.
- On a packet with `seqNum <= lastDeliveredSeqNum`: drop (already delivered from the other feed).
- On a packet with `seqNum > lastDeliveredSeqNum + 1`: gap detected; deliver, log gap, schedule TCP retransmission request for the missing range.

This is the standard tier-1 arbitration logic. We do NOT ship a venue-side arbitrator; subscribers implement their own (and our reference SBE client library will include one).

## 8. Channel × instrument mapping

The default plugin's `MdSbeInstrumentRouter` returns the same channel for every instrumentId:

```java
public class SingleChannelRouter implements MdSbeInstrumentRouter {
    @Override
    public ChannelId channelFor(int instrumentId) {
        return ChannelId.LIVE;   // singleton — one channel for everything
    }
}
```

A sharded plugin would return distinct channels per instrument range. The router is consulted by `MdSbeEventDispatcher` for each event: the dispatcher invokes the plugin's callback method, which then publishes on the channel the router selects. This adds one virtual call per event per plugin — well under the encode cost budget.

Subscribers query the venue's control plane for the current `(instrumentId → channelId)` mapping via a custom `35=V` flow at startup (or via the REST control plane equivalent).

## 9. Coexistence with Feature 026

Both subsystems share the matching layer's event emission. Specifically:

```
[matching thread]
  ↓ InstrumentProcessor.emitBookChangedIfNeeded()
  ↓   bookSeqNo++
  ↓   marketDataTransport.send(buffer)  ← Feature 026 path
  ↓   mdEventDispatcher.dispatch(buffer) ← Feature 037 path (new fan-out)
```

The matching layer emits the event once. The dispatch path fans out to (a) Feature 026's `MarketDataFIXAcceptor` (which runs the slot-coalesced Rule-IMD-08 delivery), and (b) F-037's `MdSbeEventDispatcher` (which invokes each registered plugin's callback). Neither subsystem can starve the other — they receive the event reference independently.

Subscribers choose at session-establishment which subsystem to use by which port they connect to:

- Existing FIX MD port (`market.market-data.port`) → Feature 026.
- New SBE control-plane port (`market.md-sbe.control-plane.fix.port`, default 9580) → Feature 037.

A subscriber wanting both subsystems opens two FIX sessions (one per port). De-duplication, if desired, is the subscriber's responsibility.

## 10. Performance targets

| SLI | Target (prod) | Target (dev) | Rationale |
|-----|---------------|--------------|-----------|
| `BookChanged` emit → multicast egress p99 | < 20 µs | < 100 µs | Tier-1 venues hit single-digit µs internal; FIX MD's Rule-IMD-08 slot-drain floor was ~6 ms p50 / 14 ms p99. F-037 closes that gap by ~100×. |
| `BookChanged` emit → multicast egress p99.9 | < 100 µs | < 500 µs | Tail under realistic load + jitter. |
| Encode cost per `IncrementalRefresh` | < 1 µs | < 5 µs | Pre-allocated buffer + SBE-generated encoder. |
| Subscribe-time snapshot delivery (control plane → first multicast bytes) | < 5 ms | < 50 ms | One control-plane RPC + one snapshot emit. Tier-1 FIX MD subscribe-to-first is 5–10 ms. |
| Periodic snapshot refresh cadence | configurable, 30 s default | 30 s | Matches NYSE XDP. |
| TCP retransmission p99 reply latency | < 10 ms | < 100 ms | TCP round-trip + buffer scan + reply. |
| Channel throughput sustained | 1 M events/sec | 100 k events/sec | Aeron handles 6 M+ msgs/sec on commodity hardware (Real Logic published benchmarks). |

These will be measured by `SbeMdLatencyIT` (Phase 1) and `SbeMdScalingIT` (Phase 2), mirroring the T-0097 / T-0073 measurement pattern for Feature 026.

## 11. Phased delivery

### Phase 1 — MVP (T-0098)

- Plugin SPI defined (`MdSbeFormatPlugin`, `MdSbeChannelBinding`, `MdSbeControlPlane`, `MdSbeInstrumentRouter`).
- `ServiceLoader` discovery + Spring bridge for the in-tree default.
- Default SBE schema v1 (the 5 message types above).
- `SbeDefaultPlugin` emits on ONE live Aeron multicast channel (no A/B yet).
- FIX control plane (in-tree default) accepts subscribe + delivers initial snapshot.
- `SbeMdLatencyIT` measures emit → egress p99 on dev hardware.
- Coexistence with Feature 026 verified by a system test that runs both subsystems simultaneously.

**Acceptance**: AC-1, AC-2, AC-3, AC-4, AC-5, AC-6, AC-7, AC-8, AC-9, AC-10, AC-16, AC-17.

### Phase 2 — Resilience (T-0099)

- A/B feed support: each channel emits on two Aeron multicast groups.
- Periodic snapshot refresh service on a third Aeron channel.
- TCP retransmission service.
- `SbeMdScalingIT` measures N-subscriber fan-out cost.

**Acceptance**: AC-11, AC-12, AC-13.

### Phase 3 — Multi-format / fallback (T-0100)

- TCP fallback plugin: emits the same SBE bytes on TCP-per-subscriber.
- REST control plane plugin.
- Reference sharded-channel plugin (one channel per instrument-ID range).
- Documentation: third-party plugin guide.

**Acceptance**: AC-14, AC-15.

## 12. Test strategy

| Test type | Scope | Phase |
|-----------|-------|-------|
| Unit tests | SBE encoder/decoder for each message type; SPI contract (duplicate-formatId detection, plugin lifecycle); router behaviour | 1, 2, 3 |
| Integration tests | `SbeMdIT` exercises the full subscribe → snapshot → live-feed → unsubscribe flow against a single venue + a single Aeron subscriber | 1 |
| Performance ITs | `SbeMdLatencyIT` measures emit → egress p99 on dev hardware; mirrors `MarketDataLatencyIT` shape (warmup + measure + report `PERF md-sbe.* p99=X.X µs`) | 1, 2 |
| Resilience ITs | `SbeMdAbIT` verifies A/B arbitration under simulated drops; `SbeMdRecoveryIT` verifies snapshot refresh + TCP retransmission semantics | 2 |
| Scaling ITs | `SbeMdScalingIT` boots N subscribers; measures aggregate fan-out cost (validates Aeron's single-encode-broadcast advantage over Feature 026's per-subscriber slot model) | 2 |
| Third-party-plugin tests | A reference "test plugin" jar in `market-marketdata-test-plugin/` that ships an alternate `formatId`; an IT verifies `ServiceLoader` picks it up alongside the default and both run independently | 3 |
| Coexistence tests | A system test runs Feature 026 + Feature 037 simultaneously; verifies both wire paths receive every matching event | 1 |

## 13. Risks

| Risk | Mitigation |
|------|------------|
| Aeron's MediaDriver lifecycle conflicts with Feature 012's HA usage | Rule XPT-4: shared driver. Configuration explicitly selects the lifecycle mode. Phase 1 validates the embedded mode works for both subsystems concurrently. |
| Multicast doesn't work in some deployment environments (cloud, dev laptops) | TCP fallback plugin in Phase 3. Default plugin auto-detects multicast availability at boot and logs a clear error if not available; deployments without multicast configure `default-plugin.enabled=false` and enable the TCP fallback. |
| Plugin SPI surface bloats over time as new features land | Versioning the SPI itself (separate from plugin schemaVersion). A `MdSpiVersion` interface lets the venue support older plugins; deprecation path is a published policy. |
| Encoder cost dominates the publish path under load | Phase 1 perf IT measures encode cost in isolation (via `LatencyTaps`). Budget is < 1 µs. If exceeded, switch to a pre-encoded-bytes path where the matching layer hands the plugin a partially-encoded buffer that the plugin only stamps header fields on. |
| Backward compatibility with the existing FIX MD subscribers during rollout | Feature 026 stays untouched (Rule CO-1). Migration is opt-in: subscribers pick the SBE path when they're ready. |
| Retransmission service becomes a DoS vector | Phase 2 design: rate-limit per-source IP; size buffer for typical recovery scenarios; document the operational alarms. |

## 14. Open questions (for implementation)

These are deferred to the implementation phase rather than designed up-front:

- **SBE codec library choice**: Real Logic SBE Tool (canonical Java) vs Aeron's bundled SBE (already in dep tree). Both produce the same wire bytes; default to Aeron's bundled SBE for one less dep.
- **Exact custom FIX tag values** for the subscribe-accept reply (currently named 10000+; pick the range that doesn't conflict with the venue's other custom tags).
- **MediaDriver tuning**: page-size, term-buffer-size, conductor-buffer-size. Default values are reasonable; tune in perf IT runs.
- **Per-channel Aeron `streamId` allocation policy**: how do third-party plugins reserve streamIds without colliding? Publish a registration convention (e.g., the formatId is hashed to a streamId).

## 15. Related documents

- [Feature 026 — Incremental Market Data](../026-incremental-market-data/_index.md) — the coexisting FIX MD subsystem.
- [Feature 012 — Matching-Layer Failover](../012-matching-failover/_index.md) — Aeron HA dependency.
- [`performance-targets.md §4.5`](../../system/performance-targets.md) — SLI targets this feature serves.
- ADR — to file alongside this feature: "F-037 SBE MD as a pluggable multi-format subsystem".
