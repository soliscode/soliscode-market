# F-038 substrate refactor — design

> Sub-scope B of T-0109 (F-038 wire activation). Written 2026-05-20 as the
> design-pass follow-up to
> [`substrate-refactor-analysis.md`](substrate-refactor-analysis.md). Sub-scope A
> identified the mismatch between `design.md §7`'s "body-encoder-only cut" and
> F-026's actual substrate architecture, and the user selected **Option B
> (FIX-bytes-with-splice-marker)** as the resolution path. This document
> resolves the six open questions in `substrate-refactor-analysis.md §5` so
> implementation (sub-scopes C–I) can proceed.
>
> Implementation pre-conditions assumed by this design:
>
> - F-038 is **bean-construction-active** (T-0108 shipped `market.md-fix.enabled=true` as the venue default; the plugin registry constructs at boot and `Fix44StandardPlugin` loads via ServiceLoader).
> - F-038 is **not data-flow-active**: `MdFixEventDispatcher` is a P2 skeleton; F-026's `DeltaEncoder` + `SnapshotEncoder` + `IoDispatcher` + `QfjSubscriberSender` remain the live FIX MD wire path.
> - The strangler cut in sub-scopes C–I rewires the per-FIX-subscriber path through the plugin SPI; the relay-channel path stays on F-026's encoders for the duration of T-0109 (see §7 below — `SnapshotEncoder`/`DeltaEncoder` cannot be deleted in sub-scope H without a separate relay-path refactor).

## 1. Scope and shape

This is a written design pass. No code lands in sub-scope B. Implementation
begins in sub-scope C with the plugin SPI extension. The decisions in this
document are inputs to sub-scopes C–I and supersede any conflicting
implementation guidance in `design.md §7` (which was written against the
hypothetical F-026 architecture sub-scope A invalidated).

The six questions, in the order they're answered below:

1. Plugin SPI extension for the MDReqID splice offset (§2).
2. `PreEncodedRawBodyMessage` shape — the new QFJ-typed message (§3).
3. Snapshot path treatment — plugin-routed vs. typed-builder (§4).
4. Coalesce-slot integration for the DELTA→SNAPSHOT upgrade (§5).
5. `SnapshotEncoder` (and `DeltaEncoder`) retirement strategy (§6).
6. Test strategy — coverage at the new boundary (§7).

§8 enumerates open implementation risks. §9 maps the decisions back to the
T-0109 sub-scopes. §10 is a brief recommendation for review.

## 2. Question 1 — Plugin SPI extension for the MDReqID splice offset

### 2.1 Decision

Add a **default accessor method** on `MdFixFormatPlugin` that returns the
splice offset recorded by the plugin during the immediately-preceding
`encodeBody*` call:

```java
/// Returns the byte offset within the body buffer where the substrate
/// should splice in `262=<mdReqId>\x01` per subscriber, or `-1` if no
/// splice is needed (the plugin embedded `262=` in the body itself,
/// or the message type does not carry MDReqID).
///
/// MUST be called by the substrate immediately after the corresponding
/// `encodeBody*` call on the same thread; the value reflects only the
/// most recent encode. Single-threaded (matching dispatch thread).
default int lastMdReqIdSpliceOffset() {
    return -1;
}
```

The plugin records the offset as a private instance field during the
`encodeBody*` call. The substrate reads it via the accessor between the
encode call and the per-subscriber fan-out.

### 2.2 Why this shape

- **Allocation-free.** The plugin stores one `int` field; no per-call array,
  no boxed primitive, no `EncodeContext` instance to thread through.
- **Backward-compatible.** Default `return -1` means existing overlay
  plugins compile unchanged against the new SPI. Plugins that never need
  MDReqID-splice support (e.g., a hypothetical message type that doesn't
  carry MDReqID, or a Phase 3 reference overlay that overlays only
  snapshot tags) inherit the default and the substrate falls back to
  the "no-splice" path described in §3.4.
- **Single-threaded by SPI contract.** All `encodeBody*` calls already run
  on the matching dispatch thread (`design.md §4.4` invariant). Reading
  the splice offset on the same thread, immediately after the encode,
  needs no memory barrier and no synchronization. Plugin instance state
  is safe.
- **Plugin instance reuse.** Each loaded plugin is a single instance held
  by `MdFixPluginRegistry` — there is never concurrent encoding on the
  same plugin from two threads.

### 2.3 Plugin contract

Plugins implementing the splice mechanism must:

1. Reset the splice-offset field to `-1` at the start of each `encodeBody*`
   call.
2. Set the field to the byte offset (relative to the body's `offset`
   parameter, i.e. the offset within the body slice the substrate will
   read) **where `262=<mdReqId>\x01` should be inserted** before any other
   field at or after that position.
3. NOT write any bytes at the splice position — the substrate inserts
   `262=<mdReqId>\x01` verbatim. The byte at the splice position in the
   plugin's output is whatever field follows MDReqID in the dialect's
   ordering (typically `83=RptSeq` for FIX 4.4).
4. Return the same `lastMdReqIdSpliceOffset()` value until the next
   `encodeBody*` call mutates it. The accessor is idempotent within a
   single encode-fan-out cycle.

For `Fix44StandardPlugin`, the splice offset is the byte immediately after
the `35=X<SOH>` (or `35=W<SOH>`) prefix the plugin already writes — i.e.,
between MsgType and `83=RptSeq` (when present) or `55=Symbol` (when RptSeq
is omitted). MDReqID lives at that position in the existing F-026 output
(verified against `PreEncodedDeltaMessage.buildBody`'s ordering:
`262 | 83 | 268 | groups…`), so the splice point matches the wire layout
the existing F-026 substrate produces.

### 2.4 Considered alternatives

| Alternative | Why rejected |
|---|---|
| Out-parameter `int[1]` passed into every `encodeBody*` call. | Adds a parameter to every body-encode signature; requires changing the SPI surface and every existing call site simultaneously. The accessor pattern adds one method and leaves existing signatures untouched. |
| Sentinel-bytes convention (plugin emits a placeholder; substrate scans for it). | Cost is O(body length) per fan-out subscriber. Sentinel collision risk (low but non-zero) in user-defined tag values. Worse, debugging a malformed splice would require reading per-subscriber-bytes hex-dumps. |
| `EncodeContext` companion parameter on a new overload set. | Two parallel signatures during transition; doubles the SPI surface. Pure cost with no offsetting benefit over the accessor pattern. |

User confirmed the accessor pattern over the alternatives on 2026-05-20.

## 3. Question 2 — `PreEncodedRawBodyMessage`

### 3.1 Decision

Introduce **two new QFJ-typed messages** in `market-marketdata`, paralleling
the existing `PreEncodedDeltaMessage`:

- `PreEncodedRawIncrementalRefreshMessage extends MarketDataIncrementalRefresh` — for `35=X` deltas and trade prints.
- `PreEncodedRawSnapshotMessage extends MarketDataSnapshotFullRefresh` — for `35=W` snapshots.

Both override `calculateString(StringBuilder buffer, int[] preFields, int[] postFields)` to write the plugin's body bytes with `262=<mdReqId>\x01` spliced in at the offset returned by `plugin.lastMdReqIdSpliceOffset()`.

### 3.2 Why two classes (not one)

QFJ's typed-message hierarchy is the gating constraint: `Session.sendToTarget(Message)` dispatches on the message subclass to look up the dictionary's MsgType and header-field layout. A `PreEncodedRawIncrementalRefreshMessage` that extends `MarketDataIncrementalRefresh` lets QFJ stamp `35=X` in the header position automatically; a `PreEncodedRawSnapshotMessage` extending `MarketDataSnapshotFullRefresh` does the same for `35=W`.

This matches the existing pattern: `PreEncodedDeltaMessage extends MarketDataIncrementalRefresh`. A single generic class is not viable — QFJ needs the typed parent to know how to frame the header.

### 3.3 Body bytes layout — what the plugin emits vs. what `calculateString` writes

The plugin's `encodeIncrementalRefreshBody` currently emits, in order:

```
35=X<SOH> | 83=<RptSeq><SOH> (if rptSeq > 0) | 55=<Symbol><SOH> | 268=<count><SOH> | (269=…|270=…|271=…)+ <SOH>
```

QFJ, when serializing the typed `MarketDataIncrementalRefresh`, writes the
standard header (`8=…|9=…|35=X|34=…|49=…|56=…|52=…|`) **before** invoking
`calculateString` for the body, and the trailer (`10=…`) after. QFJ stamps
`35=X` itself. If `calculateString` writes `35=X<SOH>` again at the start
of the body, the wire output has `35=X` twice — which is incorrect.

`PreEncodedRawIncrementalRefreshMessage.calculateString` therefore:

1. Skips the leading `35=<MsgType><SOH>` bytes from the plugin's body (scan
   for the first SOH, or rely on the convention that body starts with
   `35=…<SOH>` and compute `msgTypePrefixLen` once per `buildBody` call).
2. Writes bytes from `bodyOffset + msgTypePrefixLen` up to (but not
   including) `bodyOffset + spliceOffset`.
3. Writes `262=<mdReqId><SOH>`.
4. Writes bytes from `bodyOffset + spliceOffset` to `bodyOffset + bodyLength`.

Edge case: if `plugin.lastMdReqIdSpliceOffset()` returns `-1` (no splice),
the substrate does not invoke this raw-body message at all — it falls back
to the §3.4 no-splice path.

### 3.4 No-splice fallback path

A plugin that returns `-1` from `lastMdReqIdSpliceOffset()` signals that
its `encodeBody*` output already includes `262=<mdReqId>` (or that the
message type carries no MDReqID — e.g. `35=h TradingSessionStatus`). The
substrate detects `-1` and skips the splice step entirely: it writes the
plugin's body bytes verbatim to `calculateString`, modulo the
leading-`35=` stripping in step 3.3.1 above.

This path is the fallback for the reference overlay plugin (Phase 3) if
its overlay design wants to embed MDReqID inline rather than rely on
substrate splicing, and for any future message type whose body doesn't
carry MDReqID. Phase-1 `Fix44StandardPlugin` will always return a non-`-1`
offset for `35=X`/`35=W`/`35=X-trade`, and `-1` for `35=h`/`35=f`.

### 3.5 Allocation contract

`PreEncodedRawIncrementalRefreshMessage` and `PreEncodedRawSnapshotMessage`
are pre-allocated **one per `IoThread`** (matching the existing
`PreEncodedDeltaMessage` pattern). Each thread reuses its instances across
events. `buildBody` (the public API the substrate calls before
`Session.sendToTarget`) writes into a per-instance `char[]` (or `byte[]`
+ ISO-8859-1 conversion at write time — see §3.6 for trade-offs) sized to
the largest expected message body. The buffer is the same shape and
sizing as `PreEncodedDeltaMessage.buf` — 4096 chars/bytes default, which
matches the existing precedent.

Per-call allocation: zero on the steady state. The first call after
construction may grow the buffer if a plugin emits a body larger than the
default; subsequent calls reuse it (no per-event allocation).

### 3.6 Char[] vs. byte[] internal buffer

`PreEncodedDeltaMessage` uses `char[]` because QFJ's `calculateString`
signature takes a `StringBuilder`, which is a `char[]`-backed structure
internally. Writing bytes into a `char[]` is a 1-to-1 cast under ISO-8859-1
(default FIX charset), which is correctness-equivalent thanks to
`CharsetSupport.isStringEquivalent()`.

The plugin emits `byte[]` (per its SPI signature). The
`PreEncodedRawIncrementalRefreshMessage.buildBody` therefore copies
plugin-emitted bytes into its `char[]` buffer with a cast per byte. The
overhead is < 1 µs at 50-level snapshot depth (~3 KB body) on dev hardware
— well within the budget.

**Alternative considered**: keep a `byte[]` internal buffer and convert
to `char[]` only at `calculateString` time. Rejected — that adds a second
copy per fan-out, on the writer thread, no net win.

### 3.7 Header / trailer ownership

`PreEncodedRawIncrementalRefreshMessage` and `PreEncodedRawSnapshotMessage`
are full QFJ typed messages — QFJ owns the standard header and trailer.
The plugin's existing `frameForSession` method (`Fix44StandardPlugin.java:216–265`) is **not invoked** on the QFJ wire path under this design. It remains in the SPI for SPI-conformance tests and for any future non-QFJ transport (none in scope for T-0109), but is unused at runtime.

This is a non-trivial implication: the plugin's allocation-free framer
(which the strangler-extracted F-026 framer became) becomes dead code on
the production wire path. We retain it in the SPI for two reasons: (1) it
documents the dialect-correct framing for plugin authors, (2) it gives
SPI conformance tests an end-to-end byte-emission target without standing
up QFJ. Plugins implementing the SPI for future non-QFJ transports
(unlikely in v1) get a working framer for free.

The wire-parity test in §7 confirms QFJ-produced header bytes are
byte-identical to the F-026 pre-strangler output modulo MIG-2
non-deterministic fields (`SendingTime`, `MsgSeqNum`, `BodyLength`,
`CheckSum`, `SenderCompID`, `TargetCompID`).

## 4. Question 3 — Snapshot path treatment

### 4.1 Decision

Route **both** subscribe-time and BookChanged-triggered snapshot paths
through the plugin SPI. Remove the typed-builder code in
`MarketDataFIXAcceptor.sendSnapshot` and the typed-builder branch in
`QfjSubscriberSender.sendSnapshot`.

After sub-scope F lands, the per-FIX-subscriber snapshot path is:

```
matching dispatch thread:
  BookChanged or InitialSnapshotRequest →
  plugin.encodeSnapshotFullRefreshBody(SnapshotEvent, buf, offset) →
  spliceOffset = plugin.lastMdReqIdSpliceOffset() →
  enqueue FrameSlot(buf, offset, length, spliceOffset, sessionRef) on writer queue

writer thread (per IoThread):
  drain FrameSlot →
  PreEncodedRawSnapshotMessage.buildBody(mdReqId, bodyBuf, offset, length, spliceOffset) →
  Session.sendToTarget(preEncodedRawSnapshotMessage, sessionId)
```

The typed `MarketDataSnapshotFullRefresh` builder in
`QfjSubscriberSender.sendSnapshot` (lines 47–94) is removed in sub-scope F.

### 4.2 Why route through the plugin

- **Uniformity** with the delta path eliminates one of two parallel implementations of "produce a `35=W` for a FIX subscriber" — the parity surface shrinks correspondingly.
- **`PENDING_SNAPSHOT` ordering** (`design.md §4.4.2`) requires the subscribe-time snapshot to be enqueued and processed on the matching dispatch thread alongside `BookDelta` events — this only works if the encode itself happens on the matching dispatch thread via the plugin SPI. A typed-builder fallback would force a separate code path that violates the §4.4.2 ordering guarantee.
- **Overlay support** for `35=W` only works through the plugin. If subscribe-time snapshots stayed on the typed-builder path, overlay sessions would receive standard-FIX-4.4 snapshots at subscribe time and overlay-dialect snapshots only on subsequent BookChanged events. That's a subtle inconsistency that would surface as test failures and counterparty-side decode warnings.
- **The strangler-fig benefit** for `35=W` is realized — sub-scope H can drop the typed-builder code path entirely.

### 4.3 Halt / EOD path

The halt/EOD snapshot path in `design.md §4.4` ("Halt / EOD broadcast")
also routes through `encodeSnapshotFullRefreshBody`. Same mechanism as
above. No additional design — the dispatch path is identical to
BookChanged once the synthetic event is enqueued.

### 4.4 What stays in `QfjSubscriberSender`

After sub-scope F:

- `sendDelta` — refactored to consume the new `(bodyBuf, offset, length, spliceOffset, rptSeq, mdReqId)` slot format and invoke `PreEncodedRawIncrementalRefreshMessage` (replaces today's `PreEncodedDeltaMessage` + `seg2` decode path).
- `sendSnapshot` — refactored identically, with `PreEncodedRawSnapshotMessage`.
- The `DepthCacheStore.get(instrumentId)` lookup that drives the current typed-builder rebuild path is **removed** — the body bytes are pre-encoded by the matching thread; the writer thread does not touch the depth cache. This is a strict improvement: today the writer thread takes the seq-lock retry path (T-0104) on every snapshot.

The `DepthCacheSnapshotProvider` flyweight (T-0104) is still used — but on the **matching dispatch thread**, owned by the dispatcher (`design.md §4.4.2` Decision). No flyweight instance lives on the writer thread after sub-scope F.

### 4.5 Considered alternative

Keep the typed-builder paths for subscribe-time snapshots only; route
BookChanged-triggered snapshots through the plugin. **Rejected** because:
(a) it leaves two parallel `35=W` implementations behind, (b) it
contradicts `design.md §4.4.2` PENDING_SNAPSHOT ordering, (c) overlay
sessions get inconsistent dialect treatment between subscribe-time and
steady-state snapshots, (d) the saving (one less code path to write) is
small relative to the cost of two parallel implementations to maintain.

User confirmed routing through plugin SPI on 2026-05-20.

## 5. Question 4 — Coalesce-slot integration

### 5.1 Decision

> **Superseded by T-0216 (2026-10-07).** The table below assumes one overwritable slot per subscriber, where a snapshot replaces the queued delta. The implementation is a queue per writer thread, in which the "upgrade" snapshot was appended behind the queued frames and bounded nothing. The dispatcher no longer upgrades a delta because frames are queued. A snapshot is sent in place of the stream only after a frame was actually dropped, under the venue's slow-consumer policy (`api-contracts.md`, "Market Data Delivery Contract"). The rest of this section is kept as the record of the original design.

The coalesce slot per `(session, instrumentId, plugin)` (per `design.md §5.2.1` plugin-local extension state) carries a `FrameSlot` record:

```
FrameSlot {
    state:          DELTA | SNAPSHOT | EMPTY
    bodyBuf:        byte[]      // reference to dispatcher's per-plugin body buffer
    bodyOffset:     int
    bodyLength:     int
    spliceOffset:   int         // -1 if no splice
    msgType:        byte        // 'X' or 'W' — informs writer-thread routing
    rptSeq:         long
}
```

State transitions and the encoder invocation responsibility:

| Current slot | Incoming event | Action | Encoder invoked | Thread |
|---|---|---|---|---|
| EMPTY | BookDelta | Encode delta → slot.DELTA | `encodeIncrementalRefreshBody` | matching dispatch |
| EMPTY | BookChanged | Encode snapshot → slot.SNAPSHOT | `encodeSnapshotFullRefreshBody` | matching dispatch |
| DELTA (writer behind) | BookDelta | **Upgrade**: encode snapshot → slot.SNAPSHOT (overwrite) | `encodeSnapshotFullRefreshBody` | matching dispatch |
| DELTA (writer behind) | BookChanged | Encode snapshot → slot.SNAPSHOT (overwrite) | `encodeSnapshotFullRefreshBody` | matching dispatch |
| SNAPSHOT (writer behind) | BookDelta | Encode snapshot → slot.SNAPSHOT (overwrite; current snapshot stale) | `encodeSnapshotFullRefreshBody` | matching dispatch |
| SNAPSHOT (writer behind) | BookChanged | Encode snapshot → slot.SNAPSHOT (overwrite) | `encodeSnapshotFullRefreshBody` | matching dispatch |

**All encodes happen on the matching dispatch thread.** The writer thread's role on drain is purely:
- Read the slot (volatile read).
- Invoke `PreEncodedRawIncrementalRefreshMessage.buildBody` or `…RawSnapshotMessage.buildBody` per `msgType`.
- `Session.sendToTarget`.
- Mark slot EMPTY (volatile write).

### 5.2 Slot visibility across threads

The slot's data fields are read by the matching dispatch thread (for the
upgrade decision) and the writer thread (for drain). The publication
relationship:

- **Matching thread → writer thread**: matching thread writes the slot fields, then performs a volatile write to a per-slot `pending` flag. Writer thread reads `pending` (volatile), then reads slot fields (happens-before via volatile).
- **Writer thread → matching thread**: writer thread reads slot fields, performs the `sendToTarget`, then volatile-writes `pending = false`. Matching thread reads `pending` to decide upgrade-or-fresh-encode.

This is the same single-volatile-flag pattern F-026 uses today; the slot contents change shape (substrate-intermediate → FIX-bytes+splice), but the synchronization invariants don't.

**Subtle correctness point**: between the matching thread's read of `pending` and its write of the new slot contents, the writer thread could drain (clearing `pending`). The matching thread's "encode snapshot" decision is then overconservative — it encodes a snapshot when a delta would have sufficed. This is correctness-safe (snapshot is a strict superset of the delta) and a wasted snapshot encode is cheap relative to the back-pressure event that triggered the path. This matches F-026's existing semantics — no regression.

### 5.3 Slot storage

The slot lives in plugin-local extension state on the subscription
registry record, per `design.md §5.2.1` and §7.2. Concretely, the slot is
a field on a `(session, instrumentId, plugin)` record stored in the CoW
subscriber-array flyweight that the matching dispatch thread scans during
fan-out. The slot is mutated by the matching dispatch thread (or
the writer thread on drain); no other thread touches it.

### 5.4 Body-buffer aliasing

The slot's `bodyBuf` field is a reference to the dispatcher's **per-plugin
body buffer** (`design.md §4.4.1`) — the single pre-allocated buffer the
plugin writes into on every encode. The slot stores `(bodyBuf, offset,
length, spliceOffset)` as a view, not a copy.

This creates an aliasing risk: if the matching dispatch thread encodes
event N for instrument A, places the slot, then encodes event N+1 for
instrument B (also bound to the same plugin), the plugin's body buffer is
overwritten. The slot for instrument A's subscriber still points into the
buffer — its bytes are now event N+1's bytes for instrument B.

**Resolution**: the slot must hold a **copy** of the body bytes, not a
reference. Each `(session, instrumentId)` slot has its own pre-allocated
`byte[]` (sized to the plugin's `manifest.maxBodyBytes()`), and the
matching thread `System.arraycopy`s the plugin's body buffer into the
slot on each encode. The arraycopy is in the < 5 µs body-encode budget
since the body is at most 8 KB (per `design.md §4.4.1` default sizing).

**Per-subscription buffer cost**: at 200 subscribers × 2 plugins × 8 KB =
3.2 MB resident — comfortably within the existing F-026 substrate's
allocation footprint. The arrays are pre-allocated at subscribe time on
the QFJ session thread (already allocates `SubscriptionEntry`-shaped
objects; allocating a body buffer alongside adds no new lifecycle
problem).

**Alternative considered**: keep the slot as a buffer-reference and
encode-per-subscriber (no fan-out optimization). Rejected — defeats the
body-once optimization that's the dominant cost win at higher subscriber
counts (`design.md §10`).

### 5.5 Compatibility with `design.md §4.5.1` SPSC frame queue

The §4.5.1 frame queue carries a `FrameSlot` per offer. After this
design, the slot contents include the splice offset and msgType. The
queue's slot capacity (1024 default per writer) and overflow policy
(drop-frame-on-overflow, `md.fix.plugin.missed-frames.total` counter) are
unchanged.

### 5.6 IMD-08 / IMD-12 behavior preservation

Rule IMD-08 (DELTA→SNAPSHOT upgrade under back-pressure) and IMD-12 (relay
DELTA frame type) survive intact:

- IMD-08: encoded above as the "DELTA (writer behind) + BookDelta → upgrade to SNAPSHOT" row. Plugin SPI now drives the encode, but the upgrade decision and slot lifecycle are unchanged.
- IMD-12: the relay-channel DELTA frame emission stays on F-026's `BookChangeConsumer.publishDeltaToRelay` path, which still uses `DeltaEncoder`. T-0109 does not touch the relay path (see §6).

## 6. Question 5 — `SnapshotEncoder` / `DeltaEncoder` retirement strategy

### 6.1 Decision

**Do not retire `SnapshotEncoder` or `DeltaEncoder` in T-0109.** Sub-scope
H of T-0109, as filed in `BOARD.md`, calls for deleting both classes. That
deletion is **not viable** within T-0109's scope because both encoders are
load-bearing for the relay-channel path, which T-0109 does not touch.

### 6.2 What stays wired

After sub-scope F lands, the encoders are used by:

| Caller | Path | Reason |
|---|---|---|
| `BookChangeConsumer.publishDeltaToRelay` (line 269–281) | matching dispatch → `DeltaEncoder.encode` → `RelayPublisher.publishDelta` (seg2 frames the relay-channel DELTA payload) | Relay channel's wire protocol uses the substrate-intermediate `seg2` format; not a FIX wire format. Plugin SPI is FIX-only. |
| `BookChangeConsumer.encodeAndDispatch` (line 283–309) — relay branch only | `SnapshotEncoder.encode` → `RelayPublisher.publish` / `publishEmptySnapshot` | Same reason — relay encoding is distinct from per-FIX-subscriber encoding. |

`BookChangeConsumer.encodeAndDispatch`'s `IoDispatcher.dispatch` branch
(line 290–292) becomes **dead** after sub-scope F — the F-038 dispatcher
drives the per-FIX-subscriber path directly. That branch (and the
`SnapshotEncoder` call's role in feeding it) is removed in sub-scope F.
But `SnapshotEncoder` itself remains because the publisher branch (lines
293–308) still consumes its output.

Today `QfjSubscriberSender.sendSnapshot` ignores the body bytes it
receives and rebuilds from depth cache (lines 47–94). After sub-scope F,
both the `IoDispatcher.dispatch` call and the typed-builder rebuild in
`sendSnapshot` are removed — but `BookChangeConsumer` still calls
`snapshotEncoder.encode` to produce bytes for the relay publisher
(line 287).

### 6.3 Sub-scope H scope revision

Sub-scope H's filed deliverable ("Delete `DeltaEncoder` + `SnapshotEncoder`")
must be revised. The realistic deliverable is:

- Remove the `IoDispatcher.dispatch` branch from `BookChangeConsumer.encodeAndDispatch` (post-F: dead code in the per-FIX-subscriber path).
- Remove the typed-builder snapshot-rebuild code from `QfjSubscriberSender.sendSnapshot` (post-F: dead code).
- Retire the seg1/seg2 substrate-intermediate API **on the per-FIX-subscriber path**. `DeltaEncoder.seg2` accessor remains for the relay publisher.
- Update the four Spring `@Configuration` classes (`MarketDataConfiguration`, `MarketDataPrimaryConfiguration`, `MarketDataPrimaryAeronConfiguration`, `MarketDataStandbyConfiguration`) to inject the F-038 dispatcher into the per-FIX-subscriber wiring, leaving the relay-publisher wiring on F-026 encoders untouched.

The deletion of `SnapshotEncoder.java` and `DeltaEncoder.java` is **deferred** to a future task (call it T-0109 successor: "relay-channel plugin SPI") that strangles the relay-channel path with the same SPI mechanism F-038 introduces. That task is out of scope for T-0109 and is not on the current BOARD.

### 6.4 Implication for MIG-5 and AC-28

`design.md` Rule MIG-5 ("retain pre-strangler `DeltaEncoder`/`SnapshotEncoder`
in the build until cutover") and AC-28 ("encoders deleted at cutover-completion")
both assume the encoders become unreachable after F-038 fully strangles
F-026. With the relay-path retention above, **MIG-5 holds permanently for
the relay channel**, and **AC-28 must be amended** to scope to the
per-FIX-subscriber path only.

The amendment, to be applied in sub-scope I:

> **AC-28 (revised)**: F-026's `DeltaEncoder`/`SnapshotEncoder` are not invoked from the per-FIX-subscriber wire path after cutover. They remain in the build to serve the relay channel (`RelayPublisher.publish*`). Full deletion is the deliverable of a follow-up task (relay-channel plugin SPI) outside T-0109's scope.

This is also the right place to update `BOARD.md` T-0109's "Out of scope" section to call this out.

### 6.5 No dual-encode penalty

Routing per-FIX-subscriber snapshots through the plugin and relay
snapshots through `SnapshotEncoder` is **not dual encoding for the same
subscriber** — the relay subscribers (downstream MD-only processes in
Topology B/C) are distinct from the FIX subscribers. Every `BookChanged`
event produces:

- One plugin `encodeSnapshotFullRefreshBody` call (per FIX-subscribed
  plugin, fanned out to all FIX subscribers of that plugin).
- One `SnapshotEncoder.encode` call (for the relay channel; no FIX
  subscriber consumes it).

In Topology A (single-process), the relay publisher is not wired, so only
the plugin encode runs. In Topology B/C (multi-process), both encodes run
on the primary; the standby's relay-side path is gated by `leaseHolder.isHeld()`.
No regression vs. pre-F-038 behavior — F-026 today already runs both the
relay encode and the typed-builder per-FIX-subscriber rebuild.

## 7. Question 6 — Test strategy

### 7.1 What's already proven

- **`Fix44StandardPluginWireParityTest`** (T-0106): proves `Fix44StandardPlugin.encodeIncrementalRefreshBody` and `encodeSnapshotFullRefreshBody` produce bytes byte-identical to F-026's pre-strangler `DeltaEncoder`/`SnapshotEncoder` output for an offline corpus of events. This is the SPI-side proof; it's intact and continues to gate Phase 1.
- **F-026's 154-test corpus** (per T-0004 close-out): proves `PreEncodedDeltaMessage.buildBody` + QFJ frame produces correct on-wire bytes for the substrate-intermediate path. These tests will be re-run against the new substrate path; AC-4 holds iff the wire-diff is empty modulo MIG-2 non-deterministic fields.

### 7.2 What's missing — new tests in sub-scope G

Three new test categories, each at a specific boundary:

1. **`PreEncodedRawBodyMessage` wire-capture** (boundary: `Session.sendToTarget` ↔ wire). For each event in the F-026 corpus, drive the new dispatcher path end-to-end with a mocked QFJ transport that captures the bytes written to the socket. Assert the bytes match the pre-strangler F-026 output modulo MIG-2 fields. Implementation: extend `MarketDataFIXAcceptorIT`-style tests with a `Session.sendToTarget` interceptor.

2. **Coalesce-slot back-pressure** (boundary: matching thread ↔ writer thread under load). Drive a sequence: BookDelta, BookDelta, (writer slow), BookDelta → assert slot upgrades to SNAPSHOT, single `35=W` written to wire, no `35=X` delivered between the first and the upgrade. Mirror the existing `MarketDataFIXAcceptorCoalescingTest` with the new plugin path.

3. **Subscribe-time PENDING_SNAPSHOT ordering** (boundary: session thread ↔ matching dispatch thread). Subscribe a fresh session while BookDelta events are in-flight on the same instrument; assert the first wire bytes the session sees are `35=W` (not `35=X`), and that subsequent `35=X` bytes carry `RptSeq` strictly greater than the snapshot's. Mirror the existing F-026 subscribe-ordering tests with the new plugin path.

### 7.3 Splice-offset unit tests

A new unit-test class `Fix44StandardPluginSpliceOffsetTest`:

- Asserts `lastMdReqIdSpliceOffset()` returns the expected offset (immediately after `35=X<SOH>`) for incremental refresh.
- Asserts the offset for snapshot full refresh.
- Asserts the offset is **reset to -1** at the start of each new encode call (no stale value from a previous call).
- Asserts `lastMdReqIdSpliceOffset()` returns -1 for `encodeTradingSessionStatusBody` (no MDReqID in `35=h`).

Unit test, no QFJ required, fast feedback for sub-scope C.

### 7.4 SPI conformance test

A new `MdFixFormatPluginConformanceTest` (lives in `market-marketdata-test`, derives from the Phase 4 conformance harness in `design.md §12 Phase 4`):

- Given any `MdFixFormatPlugin` implementation, invokes every body-encode method with synthetic events; asserts no allocation (via JMH/JFR allocation profiler hooks); asserts splice-offset accessor reset semantics.
- Run against `Fix44StandardPlugin` (Phase 1) and the Phase 3 reference overlay.

This is partially deferred to Phase 4 of F-038 — T-0109 only requires that the conformance test exists in skeletal form and gates `Fix44StandardPlugin`.

### 7.5 Performance regression gates

Per `design.md §10`, the < 5 µs per-event body-encode and < 5 µs per-(session, event) framing budgets are the regression bar. T-0109 sub-scope G must:

- Re-run F-026's existing `MarketDataLatencyIT`-equivalent against the new plugin path.
- Assert p99 matching-emit → first-writer-enqueue latency is within the F-026 baseline (≤ ~14 ms per F-037 `design.md §10` reference).
- Assert `md.fix.plugin.missed-frames.total` is zero across the run.

No new latency IT is added; the existing F-026 IT, re-run against the
plugin path, is the gate.

## 8. Open implementation risks

Risks identified during this design pass that sub-scopes C–I should
monitor:

- **Plugin instance state on `lastMdReqIdSpliceOffset()`**. Plugin authors may forget to reset the field at the start of each `encodeBody*` call, leading to stale offsets. Mitigation: `Fix44StandardPlugin` writes the field unconditionally on every call's first line; the SPI conformance test in §7.4 explicitly tests reset semantics; the contract is documented in the Javadoc.
- **`35=` prefix stripping in `PreEncodedRawBodyMessage.calculateString`**. The mechanism relies on the plugin emitting `35=<MsgType><SOH>` as the first field. If a future plugin emits a different first field (e.g., a dialect with mandatory pre-header tags), the SOH-scan misidentifies the prefix. Mitigation: document the SPI contract — first field MUST be `35=<MsgType><SOH>`. Add a conformance test that asserts this.
- **Aliasing the dispatcher body buffer into the slot** (§5.4). The slot must hold a copy, not a reference. Implementation slip-up here would silently corrupt slots under load. Mitigation: AC review for sub-scope E and F explicitly includes "slot stores body-byte copy"; the back-pressure test in §7.2.2 will catch obvious cases.
- **`SnapshotEncoder` field-group composition**. `SnapshotEncoder` accepts an `enabledGroups: Set<FieldGroup>` constructor argument and composes a writer chain (lines 30–46). The Phase 1 `Fix44StandardPlugin` does **not** implement this composition — it always emits the `DEPTH` group, never the optional `ORDER_COUNT`, `LAST_TRADE`, `TRADING_STATUS`, `SESSION_STATS` groups. AC-4 wire-diff parity will fail for any deployment with optional groups enabled. Mitigation: either (a) `Fix44StandardPlugin` is extended with the same composition mechanism, (b) optional groups are documented as Phase 2 plugin work, or (c) Phase 1 is gated on a deployment that doesn't enable optional groups. **Decision deferred** to sub-scope G when wire-diff runs identify whether optional groups are exercised in the existing corpus.
- **Plugin `frameForSession` becomes dead code on the wire path** (§3.7). The method remains in the SPI for documentation and SPI conformance, but is unused at runtime. Risk: developer confusion when reading `Fix44StandardPlugin.frameForSession` and assuming it's load-bearing. Mitigation: add a Javadoc note on `frameForSession` clarifying that the QFJ wire path bypasses it; the comment must reference `PreEncodedRawBodyMessage`.
- **Relay path retention** (§6). The decision to leave `SnapshotEncoder` / `DeltaEncoder` in the build for the relay channel means `BOARD.md` T-0109 sub-scope H needs revision (per §6.3) and the F-038 requirements doc's AC-28 + MIG-5 wording needs amendment (per §6.4). Both are mechanical edits but easy to forget during cutover. Mitigation: explicit checklist item in sub-scope I close-out.
- **Megamorphic dispatch under coalesce upgrade**. The coalesce upgrade encoder swap (delta encoder → snapshot encoder, on the same `SafePluginProxy`-wrapped plugin instance) creates a virtual-dispatch call site that may see two distinct call targets. JVM inlining could deoptimize. The accepted-trade-off in `design.md §10` ("Megamorphic dispatch at SPI call sites") covers this, but the upgrade path specifically may be a hot spot if back-pressure is sustained. Mitigation: include the upgrade path in the §7.5 latency regression run.
- **F-026's per-subscriber `MDReqID` injection** sits in `PreEncodedDeltaMessage.buildBody`, which is replaced by `PreEncodedRawIncrementalRefreshMessage.buildBody`. The `seg1` "0-byte placeholder" abstraction (analysis §6) goes away entirely — seg1 was reserved for a future wire-format prefix that never materialized. Confirm no test or production caller assumes a non-zero seg1 before deleting the `seg1` accessor in sub-scope H.

## 9. Sub-scope mapping

Decisions in this document feed the T-0109 sub-scopes as follows:

| Sub-scope | Inputs from this design |
|---|---|
| C: Plugin SPI extension | §2 (accessor method shape, default impl, contract). |
| D: `PreEncodedRawBodyMessage` | §3 (two classes, `calculateString` splice mechanism, `35=` prefix stripping, char[] buffer reuse). |
| E: Dispatcher fan-out rewire | §4 (snapshot through plugin), §5 (coalesce slot data shape, body-buffer copy semantics). |
| F: Wire-cut | §4 (remove typed-builder paths), §6.3 (revised sub-scope H deliverables; sub-scope F's call-site changes preserve relay-path encoders). |
| G: Tests | §7 (three new test categories, splice-offset unit tests, conformance test skeleton, latency IT re-run). |
| H: Cleanup (revised) | §6.3 (do not delete `DeltaEncoder`/`SnapshotEncoder`; remove only the per-FIX-subscriber code paths that consumed them; update Spring configs; amend AC-28/MIG-5 per §6.4). |
| I: Close-out | §6.4 checklist item; BOARD updates per §6.3; close documentation refresh. |

## 10. Recommendation

Sub-scope B's deliverable (this document) is complete. The six open
questions are resolved with explicit decisions; alternatives are recorded
where the user picked one over another. Sub-scope H's scope needs the
revision called out in §6.3 — recommend amending `BOARD.md` T-0109 to
reflect this before sub-scope C begins, so the closure path is clear.

Optionally: run a design review (the reviewers, now archived under `docs/archive/ai-tooling/agents/system-review/`) against this document before
sub-scope C starts. The marketdata + fix + consistency reviewers are the
most relevant; the runbook reviewer can be skipped (no operational rollout
left to validate). The 2026-05-19 review history in
`docs/reviews/2026-05-19-*.md` is largely obsolete after T-0108's
pre-production scope rewrite — only the consistency findings around
config-key drift remain potentially relevant, and those are not affected
by the substrate refactor.

After review (or after the user accepts this document as-is), sub-scope C
proceeds: add `lastMdReqIdSpliceOffset()` to `MdFixFormatPlugin`,
implement it in `Fix44StandardPlugin`, ship the splice-offset unit test
(§7.3).
