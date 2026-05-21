# F-038 substrate refactor — architectural analysis

> Sub-scope A of T-0109 (F-038 wire activation). Written 2026-05-20 after the
> exploration pass revealed an architectural mismatch between the strangler-fig
> cut described in [`design.md §7`](design.md) and the actual F-026
> substrate implementation. This document captures the seam analysis;
> sub-scope B is the design pass that resolves the open questions.

## 1. The mismatch

`design.md §7.1` describes the strangler-fig cut as "body-encoder-only" — replace
F-026's `DeltaEncoder.encode` / `SnapshotEncoder.encode` with the plugin SPI's
`encodeBody` family. The diagram is:

```
event → encoder.encode → FIX body bytes → per-session framer → wire
                                                  ↑
                                          F-026's framing
                                          stays untouched
```

The actual F-026 wire path is:

```
                                          ┌→ QfjSubscriberSender#1 (per writer thread)
BookDelta → DeltaEncoder.encode() ────────┤   for each subscriber:
              ↓                           │    PreEncodedDeltaMessage.buildBody(seg2)
            seg2 (substrate-private       │    Session.sendToTarget(preEncodedMsg)
            compact binary; NOT FIX) ──── │   ← QFJ stamps header (BeginString, MsgSeqNum,
                                          │      SendingTime, BodyLength, CheckSum, MDReqID
                                          │      via PreEncodedDeltaMessage's calculateString)
                                          └→ QfjSubscriberSender#N
```

Two things turn out to be different from the design:

1. **`DeltaEncoder.encode` does not produce FIX wire bytes.** It produces a
   substrate-private compact binary (`seg2`) that `PreEncodedDeltaMessage`
   later decodes and re-encodes to FIX wire bytes per subscriber. The
   intermediate format exists as an allocation-free fan-out optimization —
   it lets the encoder run *once* per book event while still letting each
   subscriber's writer stamp its own `MDReqID` and `MsgSeqNum`.
2. **`SnapshotEncoder.encode` does produce FIX wire bytes**, but it feeds
   `IoDispatcher.dispatch` / relay topology — not the per-FIX-subscriber path.
   The per-subscriber FIX MD snapshot path in
   `MarketDataFIXAcceptor.sendSnapshot` rebuilds the `35=W` body via QFJ's
   typed `MarketDataSnapshotFullRefresh` builder, *not* via `SnapshotEncoder`.

`Fix44StandardPlugin.encodeIncrementalRefreshBody`, by contrast, writes raw
FIX wire bytes directly via `FixTagWriter`. It does not produce
substrate-intermediate bytes, and it omits `MDReqID` from the body (per
design.md §7.2 "MDReqID substitution at frame time").

## 2. Why this matters

The "body-encoder-only cut" in design.md §7 assumed the encoder's output is FIX
bytes that flow through a per-session framer to the wire. The plugin's
`encodeBody` family fits that assumption — it produces FIX bytes minus MDReqID.

But F-026's actual encoder output is substrate-intermediate. The framer that
"stays untouched" per the design (`PreEncodedDeltaMessage` +
`QfjSubscriberSender`) is hard-wired to consume substrate-intermediate, decode
it back to fields, and re-encode FIX bytes per subscriber. It cannot consume
the plugin's FIX wire bytes directly.

Concretely: dropping `Fix44StandardPlugin.encodeIncrementalRefreshBody`'s
output into `PreEncodedDeltaMessage.buildBody` doesn't work — `buildBody`'s
parameter is `seg2` compact binary, not FIX bytes; its implementation calls
`DeltaEncoder.readEntryCount(seg2, offset)` and re-builds tags from the binary
fields.

## 3. The QFJ-sendRaw constraint and how F-026 already solved it

QFJ's `Session.sendToTarget(Message msg)` accepts a typed `quickfix.Message`
that QFJ then serializes. There's no native "send raw byte[]" API. T-0004
(closed 2026-04-28) worked around this for the F-026 delta path by introducing
`PreEncodedDeltaMessage`:

- Subclasses `MarketDataIncrementalRefresh` (so QFJ accepts it).
- Overrides `calculateString(StringBuilder, int[], int[])` to write a
  pre-allocated `char[]` of FIX body bytes directly into QFJ's serialization
  buffer.
- QFJ's post-processing still stamps `BodyLength` and `CheckSum` correctly
  because `CharsetSupport.isStringEquivalent()` is true for the default
  ISO-8859-1 charset.

This is the precedent for any sendRaw work F-038 might do. The mechanism is
proven and ships in production for F-026's delta path. The constraint isn't
QFJ — it's the substrate-intermediate format that `PreEncodedDeltaMessage`
currently consumes.

## 4. Resolution options

Four architectural directions resolve the mismatch:

### Option A — Plugin emits substrate-intermediate format

Plugins implement an additional SPI method like
`encodeIncrementalRefreshIntermediate(IncrementalRefreshEvent, byte[], int)`
that produces F-026's `seg2` compact binary. `PreEncodedDeltaMessage.buildBody`
stays as-is.

- **Pro**: Smallest change. F-026 substrate stays. Plugins compose with
  existing fan-out.
- **Con**: Defeats the strangler-fig goal — the dialect-specific intermediate
  format is opaque to the platform but still bound to F-026's binary schema.
  Every plugin must understand the same intermediate. Worse for FIX 4.2 (different
  field set than `seg2` assumes — e.g., no `MDUpdateAction` for some message
  shapes).
- **Verdict**: Defeats the purpose. Not recommended.

### Option B — Plugin emits FIX wire bytes; substrate refactored to splice MDReqID inline

Plugins emit body bytes *with a marker* indicating where `262=<MDReqID>\x01`
should be inserted. The substrate's drain path splices `262=<mdReqId>\x01`
at the marker offset per subscriber, then hands the result to a sendRaw path
(via a new `PreEncodedRawBodyMessage` analogous to `PreEncodedDeltaMessage`).

- **Pro**: Plugins produce FIX bytes — matches design.md §7 intent. The
  splice operation is cheap (memcpy + memmove or two writes). MsgSeqNum and
  the header stay QFJ's job. Encode-once fan-out preserved.
- **Con**: Plugin SPI needs to expose the splice offset. The substrate's
  internal storage shape changes from `seg2` compact binary to FIX bytes plus
  splice offsets. Snapshot path needs the same treatment (currently uses QFJ
  typed `MarketDataSnapshotFullRefresh`, not the substrate).
- **Estimated cost**: 8–12 sessions including snapshot path rework.

### Option C — F-038 dispatcher owns per-subscriber fan-out (substrate bypass)

F-038's `MdFixEventDispatcher` does its own per-subscriber fan-out without
using F-026's substrate (`IoDispatcher`, `QfjSubscriberSender`, `IoThread`
pool). It still uses `PreEncodedDeltaMessage`-style FIX-bytes injection via
QFJ but builds its own writer pool, writability probe, coalesce-slot
machinery.

- **Pro**: F-038 isolated from F-026 substrate. Clean architectural boundary.
- **Con**: Reimplements substrate features inside F-038 — writability probe,
  IMD-08 coalesce slot, IoThread pool, per-writer back-pressure handling.
  Code duplication; bugs likely to diverge. The substrate is the load-bearing
  hot-path optimization in F-026; reimplementing it well is hard.
- **Estimated cost**: 10–15 sessions.

### Option D — Substrate carries FIX wire bytes end-to-end; intermediate format retired

Replace `seg2` compact binary with FIX body bytes throughout the substrate.
`PreEncodedDeltaMessage.buildBody` is rewritten to consume FIX bytes (or
replaced with `PreEncodedRawBodyMessage`). `DeltaEncoder` becomes a wrapper
that calls the plugin's `encodeIncrementalRefreshBody` and stores the result
in the substrate's slot. The `seg2` intermediate format goes away entirely.

- **Pro**: Cleanest end state. One byte format (FIX wire bytes) flows through
  the entire substrate. Plugin SPI is the source of truth for body encoding.
  Matches design.md §7's "body-encoder-only cut" intent.
- **Con**: Largest blast radius. Touches `DeltaEncoder`, `SnapshotEncoder`,
  `IoDispatcher`, `IoThread`, `QfjSubscriberSender`, `PreEncodedDeltaMessage`,
  and all their tests + benchmarks. The MDReqID-splice point and MsgSeqNum
  stamping still need a resolution (option B's splice mechanism or option C's
  per-subscriber rebuild).
- **Estimated cost**: 15+ sessions.

## 5. Recommendation for sub-scope B

Option B (FIX bytes with splice marker) is the cleanest compromise: it
preserves the encode-once fan-out optimization that makes F-026's hot path
fast, while giving F-038's plugins control over wire bytes.

The design pass in sub-scope B should resolve:

1. **Plugin SPI extension** — how does a plugin indicate the splice offset?
   New return value from `encodeBody*` (e.g., `int encodeBody(..., out
   int[] mdReqIdSpliceOffset)`)? Or an SPI convention (e.g., emit a placeholder
   byte sequence the substrate scans for)?
2. **`PreEncodedRawBodyMessage`** — the new QFJ typed message that consumes
   FIX bytes + splice offset and overrides `calculateString` to write the bytes
   with `262=<mdReqId>\x01` spliced in.
3. **Snapshot path** — currently uses QFJ's typed `MarketDataSnapshotFullRefresh`
   builder per subscriber. Either route through the same FIX-bytes-with-splice
   mechanism (consistency with delta path) or leave the typed path in place
   (loses the strangler benefit for `35=W`). Probably worth doing once for
   uniformity.
4. **Coalesce-slot integration** — IMD-08's DELTA→SNAPSHOT upgrade lives
   inside the substrate's slot. When the upgrade fires, which encoder runs?
   The plugin's `encodeSnapshotFullRefreshBody`, by design.md §7.2 — but the
   slot needs to know how to invoke it.
5. **`SnapshotEncoder` retirement** — once snapshots route through the plugin
   path, `SnapshotEncoder` becomes unused for the per-subscriber path but is
   still wired into the IoDispatcher.dispatch path (for relay topology, see
   `BookChangeConsumer.encodeAndDispatch`). Either dual-encode or refactor the
   relay path.
6. **Test strategy** — `Fix44StandardPluginWireParityTest`'s offline-corpus
   assertion proves the plugin produces correct bytes. Integration tests
   need to prove the substrate end-to-end produces correct bytes via the
   plugin path. Likely requires new wire-capture tests at the
   `QfjSubscriberSender.sendDelta` / `sendSnapshot` boundary.

## 6. Open implementation risks

- **`SnapshotEncoder` is used by the relay topology**, not just F-026's
  per-FIX-subscriber path. Look at `RelayPublisher.publish`,
  `BookChangeConsumer.encodeAndDispatch`, `DepthCacheSnapshotSource`,
  `SnapshotPublisher`. Refactoring snapshots to plugin-driven bytes affects
  the relay payload format — may require updates to the relay-side decoder
  too.
- **The substrate's `MDReqID` splice point logic is in `seg1/seg2` split**:
  `DeltaEncoder` reserves `seg1` as "0 bytes" (placeholder for a future
  wire-format prefix; `seg2` is everything after). The current splice happens
  at the seg1/seg2 boundary. Moving to FIX-bytes-with-splice changes this
  abstraction.
- **`PreEncodedDeltaMessage` has a hard-coded FIX 4.4 tag layout** (writes
  tags 262, 83, 268, 279, 269, 270, 271 in that order). Plugins for other
  dialects (FIX 4.2, FIXT.1.1, overlays) will emit different tag orderings.
  The substrate-side splicer needs to be dialect-agnostic.
- **Snapshot path has *two* current implementations** —
  `BookChangeConsumer.encodeAndDispatch` (substrate path; uses
  `SnapshotEncoder`) AND `MarketDataFIXAcceptor.sendSnapshot` (per-subscriber
  initial-snapshot path; uses QFJ typed `MarketDataSnapshotFullRefresh`). Both
  need to be reconciled with the plugin path.

## 7. Calendar-time and risk

Sub-scope B (design pass) is itself 1–2 sessions. Sub-scopes C–H (the
implementation work) span 8–12 additional sessions if Option B is chosen.
Total: ~10–14 sessions of focused work.

The risk profile is moderate-to-high because:
- The substrate is the load-bearing hot path. Subtle regressions in
  `MarketDataIncrementalRefresh` byte ordering or `BodyLength` computation
  would break every FIX MD subscriber.
- F-026 has extensive integration tests (`MarketDataFIXAcceptorRequestTest`,
  `MarketDataFIXAcceptorIncrementalTest`, `MarketDataFIXAcceptorCoalescingTest`,
  `MarketDataFIXAcceptorLimitsTest`, `QfjSubscriberSenderTest`, 154+ tests in
  T-0004's coverage alone). These must all keep passing during the refactor.
- The MDReqID-splice-offset mechanism crosses a plugin SPI boundary. SPI
  changes have to be backward-compatible (overlay plugins must still compile).

## 8. Recommendation

Do **sub-scope B (Option B design pass)** as the next session of work, before
any code lands. Produce a design document (sibling to this one, or a section
in design.md) that decides the six open items in §5. After that design is
reviewed and approved, sub-scopes C–H proceed with implementation.

Sub-scope A's deliverable (this document) is sufficient to inform sub-scope B
without further exploration.
