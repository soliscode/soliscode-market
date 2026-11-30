# Feature 040 — Pluggable Order-Entry FIX Dialects: Design

> See [requirements.md](requirements.md) for the rules (OEP, DEC, ENC, NEG, CAP, MIG, MOD) and acceptance criteria this design satisfies.
> Architectural decision recorded in [ADR-036](../../system/decisions/036-order-entry-fix-dialect-spi.md).
> Java implementation detail (concrete class names, dictionary file layout) lives in `docs/tech-design/features/040-*.md` (generated when implementation starts).

---

## 1. Summary

F-040 makes **order-entry** FIX versions/dialects pluggable — the bidirectional,
session-layer analogue of F-038. Every order-entry wire format the venue accepts
(FIX 4.2, FIX 4.4, FIXT.1.1 / FIX 5.0 SP2, future counterparty extensions) is a
plugin loaded at boot via `ServiceLoader`, addressed by a dotted `formatId`, and
bound to a session at Logon by the same `SessionDialectResolver` the MD path uses.

The load-bearing decision (ADR-036): **plugins own the application wire bytes
directly** — OTF tag-walk inbound, raw-byte encode outbound — and the **session
protocol stays on Artio's session codecs**. No per-dialect Artio application-codec
generation. This is the same session-vs-application split ADR-034 chose for market
data, and it sidesteps the precise cost driver (Artio FIX 5.0 app-codec
generation) that ADR-034 named when it deferred order-entry FIXT.1.1.

## 2. Why raw bytes, not generated codecs

The order-entry path is **already half-way there**: inbound decode is an
`OtfParser` tag-walk over hardcoded FIX 4.4 tags (`ArtioFixDecoders` /
`ArtioFixTranslator`) — generated Artio decoders were never used inbound. Only
outbound exec-report uses a generated `ExecutionReportEncoder`. So the choice is
not "keep generated codecs vs. rewrite", it is "generate codecs for two *new*
dialects (the deferred cost) vs. finish the OTF/raw-byte approach already in use".
Raw bytes win on every axis that matters here: no per-dialect codegen, dialects
are self-contained jars (N-08), full wire control for strict conformance
(ADR-035 discipline), and no generated-encoder hardcoded-`BeginString` trap
(the T-0034 bug). The cost — hand-rolled encode/decode and no codec-level
validation — is the posture the MD path already runs with, bounded by wire-diff
parity (§7) and per-dialect tests.

## 3. SPI shape (bidirectional, translation-only)

`OeFixFormatPlugin`, in `market-api` `com.soliscode.market.api.fixoe.spi`:

```
OePluginManifest manifest();          // identity (OEP-3)
InputStream      dictionarySource();  // session-layer Artio dictionary + tooling schema
void             start(OeStartupContext ctx);
void             stop();
OeCapabilities   capabilities();      // supported msg types + optional features (CAP-1)

// INBOUND — OTF tag-walk -> dialect-agnostic flyweight via the sink (DEC-1/2)
boolean decodeApplicationMessage(long msgType, byte[] buf, int offset, int length,
                                 OeRequestSink sink);   // heap array: no Agrona type in market-api

// OUTBOUND — dialect-agnostic event view -> raw body bytes (ENC-1)
int encodeExecutionReportBody(OeExecReportView view, byte[] out, int offset);
int encodeOrderCancelRejectBody(OeCancelRejectView view, byte[] out, int offset);
int encodeBusinessRejectBody(OeRejectView view, byte[] out, int offset);
```

**Neutral boundary types** (also in `market-api`, so the plugin never sees session
internals):
- `OeRequestSink` — receives one of the reusable decoded views below; the
  platform implementation builds the `MatchingCommand`.
- `OeNewOrderView` / `OeCancelView` / `OeCancelReplaceView` / `OeMassCancelView` —
  read-only flyweights. Enumerated fields (side, order type, time in force, peg price
  type, handling instruction) carry the **canonical order-entry codes** of `OeCodes`,
  which the plugin maps its dialect's wire values to; every optional field has a
  `has*()` presence flag; prices are scaled longs. `OeCancelReplaceView` extends
  `OeNewOrderView` with the original order id. See §3.1 for why these are canonical
  codes and not domain enums.
- `OeExecReportView` / `OeCancelRejectView` / `OeRejectView` — read-only views the
  platform fills from a `MatchingEvent` + `OrderContext`; the plugin reads them and
  emits dialect bytes (its own ExecType/OrdStatus chars, tag set, price scale).
- `OePluginManifest`, `OeCapabilities`, `OeStartupContext` — peers of the
  `api.fixmd.spi` equivalents.

The plugin is a pure translator: dialect ⇄ domain. Everything stateful
(`OrderContextStore`, `PreTradeValidator`, dispatch, session protocol) is platform-owned
and untouched (DEC-3 / MIG-3).

### 3.1 As built (T-0180)

Three points of the sketch above changed during implementation, each to keep the FIX 4.4
strangler behaviour-identical:

- **Inbound views carry canonical codes and presence flags, not domain enums.** The
  platform's validation needs more than a domain value: it rejects on a handling
  instruction other than "automated", distinguishes an absent time in force (default
  DAY, or the original order's on a replace) from a zero one, checks the legacy
  market-on-open/close order-type letters against the time in force, gates sell-short
  sides by feature, and quotes the raw execution-instruction text in its reject. A
  domain-enum view loses all of that. So the plugin maps wire values to `OeCodes` (the
  canonical code space, numerically the FIX 4.4/5.0 values, so those dialects map by
  identity), passes an unmappable value through unchanged, and the platform keeps every
  validation and reject text (OEP-5, DEC-3). No dialect wire constant is left in the
  platform's order path (DEC-2).
- **Outbound report views cover the reject and status shapes.** `OeExecReportView` also
  carries `OrdRejReason`, `MassStatusReqID`, a transaction time, and flags for a reject
  of an order the venue never accepted (no order details; client order id and symbol only
  if the request had them), plus `OeExecType.ORDER_STATUS`. The report's side is a
  canonical code, so a reject can echo the request's side.
- **Duplicate format ids fail boot, whatever their schema version.** A session binds to a
  dialect by format id alone, so a second schema version of a loaded format would
  silently replace the first.

**Sending.** `OeOutboundSender` (in `market-session` `...session`) asks the plugin for
the body, frames it with `OeArtioFixFramer` and sends through
`SessionOutboundWriter.sendNextInSequence`, which reads the next sequence number, frames
and sends under the session's send lock. Each sending thread has its own buffers.

**Not behind the SPI (unchanged, still on Artio's generated codecs):**
`OrderMassCancelReport (35=r)`, the inbound `OrderMassStatusRequest (35=AF)`, the RFQ
messages and drop copy (OQ-3). The acceptor's pre-scan that echoes the client order id,
symbol and side on a reject still reads those four tags itself, because it runs before
(and for messages other than) the dialect decode.

## 4. Inbound flow

```
Artio library poll thread
  ArtioMarketAcceptor.onMessage(msgType, buf, ...)
    -> codec = boundPluginFor(session)              // per-session binding (NEG-3)
    -> codec.decodeApplicationMessage(msgType, buf, ..., sink)   // OTF tag-walk (DEC-1)
         sink receives OeNewOrderView (domain enums)              // DEC-2
    -> platform translator: view -> MatchingCommand              // DEC-3 (unchanged)
    -> PreTradeValidator / OrderContextStore                     // DEC-3 (unchanged, dialect-agnostic)
    -> dispatch to matching
  (unsupported msgType/field -> codec signals reject -> platform sends 35=j / reject)  // DEC-4
```

## 5. Outbound flow

```
Matching-event path
  ExecutionReport build:
    platform fills OeExecReportView from MatchingEvent + OrderContext
    -> codec.encodeExecutionReportBody(view, bodyBuf, 0)         // raw bytes (ENC-1)
    -> OeArtioFixFramer.frame(bodyBuf, ..., beginString, seqNum) // header/trailer (ENC-2)
       (mirrors MdArtioFixFramer)
    -> Session.trySend(framed, ..., seqNum, msgType)             // Artio owns seqnum + resend replay
```

Both directions are allocation-free (ENC-3): reusable flyweight views inbound,
reusable encode + frame buffers outbound, matching the MD encoders.

## 6. Negotiation (reuses F-038 infra)

`SessionDialectResolver` and `SessionLayerFeature` are reused verbatim:

- **`OrderEntryLogonAuthenticationStrategy`** composes the existing password
  `OrderEntryAuthenticationStrategy` with `resolver.resolveAtLogon(senderCompId,
  beginString, defaultApplVerId)` (NEG-1/NEG-2). Password fail **or** dialect
  mismatch → `Logout(35=5)` + `Text(58)`. *As built (§6.1): a credential failure closes the
  connection silently, as before; only a dialect mismatch gets the `Logout` and its `Text`.*
- The resolved `formatId` → plugin index is bound to the session at Logon (NEG-3);
  `ArtioMarketAcceptor` looks it up per message.
- The order-entry Artio engine registers the **session** dictionaries
  (FIX.4.4 + FIXT.1.1 + FIX.4.2) via `overrideAcceptorFixDictionary`, mirroring
  `ArtioInfrastructureConfiguration`'s MD wiring; the **application** bytes are
  plugin-owned regardless.
- Per-message `ApplVerID(1128)` validation for FIXT sessions (NEG-4) reuses the MD
  `ApplVerIdValidator` pattern.
- Gated by a `SessionLayerFeature` flag (NEG-5); off ⇒ today's FIX-4.4-only path.

### 6.1 As built (T-0181)

**The switch (NEG-5).** By the user's decision a new value,
`SessionLayerFeature.OE_DIALECT_NEGOTIATION`, listed in `market.features.session-layer`, switches
order-entry negotiation on; `FIXT_1_1` stays the market-data path's. By the user's decision the venue
reads it **once, at start-up**: a reload of the feature catalog that changes it is logged with a WARN
saying it takes effect at the next start. So every Logon and every hand-over in a process sees the
same switch, and a spare resolves a session as its Logon was resolved when the two processes started
with the same value. A change takes effect in each process at its own next start, a spare among them:
in Topologies B and C a change persisted to the broadcast log or JDBC is read by a spare started after
it while the active runs the old value, so after a failover clients negotiate the new setting (each
process is self-consistent; reports already sent are resent as archived). Until then the spare may
report in its own setting's dialect: a fill routed while it takes a session over offline, before the
client logs on again, is encoded and kept for resend in the dialect the spare resolves, which is the
client's only if the two processes started with the same value. Persisting each session's format id
for the spare would close that, and was weighed against the start-up read and not chosen. A reloadable
switch would let a spare's takeover, which has only the switch and the mapping to go by, bind a
dialect other than the one the client negotiated, with nothing to catch it when the two share a
`BeginString`.
- Off, every order-entry session is bound to `market.oe-fix.default-dialect`. A Logon whose
  `BeginString` is not the default dialect's is refused silently, with Artio's plain reject. Today
  Artio's library disconnects such a Logon at its `BeginString` check, so the client sees the same
  thing: no Logon reply and a closed connection. It matters from T-0182, which registers a FIXT.1.1
  session dictionary (below) that would otherwise let a FIXT.1.1 Logon through to a FIX 4.4 dialect.
- On, the Logon is resolved as below.
- The platform-full baseline (`application-features-full.yml`) lists the value, so the system suite
  runs with negotiation on and its FIX 4.4 sessions reach the default dialect through the resolver.
- With the switch off, a `market.oe-fix.dialects` entry is still validated at boot, and a WARN says it
  has no effect.

**One resolver class, two instances (NEG-1).** `SessionDialectResolver` checks a dialect's identity,
its `BeginString` and its `ApplVerID`, not a market-data manifest: its manifest lookup returns a
dialect identity (format id, `BeginString`, optional `ApplVerID`), which each side builds from its own
manifest type. Order entry has its own instance, seeded from `market.oe-fix.dialects` and
`default-dialect` at boot and fixed for the process's life; the admin path's runtime mapping changes
still apply to the market-data instance only.

**Logon (NEG-1, NEG-2).** `OrderEntryLogonAuthenticationStrategy` (`market-app`) is the order-entry
engine's strategy. The drop-copy engine keeps the password strategy alone. One password-strategy
instance serves both engines, and the spare sets its T-0269 Logon listener on it, so the listener is
split from the checks: the password strategy gains `checkCredentials(logon)` (the checks, no listener)
and `logonAccepted(logon)` (the listener). Its own `authenticate`, which the drop-copy engine calls, is
the two in turn, as today. The order-entry strategy calls `checkCredentials`, then the dialect, then
`logonAccepted`. In `authenticateAsync`, on the engine's framer thread:
1. The password strategy's checks run first and unchanged: a CompID configured for FIXP, a locked-out
   CompID, the password, with failures counted as before. A failure is refused as today (plain
   `reject()`, no Logout and no Text), by the user's decision, which amends NEG-2: only a dialect
   refusal carries a `Text`. The password comes first so an unauthenticated client learns nothing of
   the venue's dialects.
2. Then the dialect. With the switch off, the `BeginString` check above, refused with a plain
   `reject()`. With it on, `resolveAtLogon(SenderCompID, BeginString, DefaultApplVerID)`, then the
   dictionary refusal (below); a refusal is sent through
   `reject(Encoder, linger)` as a `Logout (35=5)` whose `Text (58)` is the resolver's reason
   (`BEGINSTRING_MISMATCH: expected=FIX.4.4 received=FIXT.1.1`, …), and the connection is closed
   after a linger of 1 s. Artio's framer encodes the reject on a later duty cycle, so each reject
   builds a new encoder (a Logon is not the hot path). The encoder is chosen by the Logon's
   `BeginString` alone: a FIXT.1.1 Logon is answered with the FIXT.1.1 session codecs'
   `LogoutEncoder` (`8=FIXT.1.1`), though no FIXT.1.1 dictionary is registered, because a
   FIXT.1.1 client drops a Logout with another `BeginString` unread; any other is answered with FIX
   4.4's, its header's `BeginString` set to the Logon's. So a FIX.4.2 Logon, which Artio decodes
   with the FIX 4.4 dictionary until T-0183, is answered `8=FIX.4.2` (a FIX 4.2 `Logout` has the same
   fields).
3. Only a Logon that passes both is reported to the Logon listener (T-0269) and accepted. The format id
   it resolved is recorded for the Logon's connection (below).

**A dialect needs its session dictionary.** A session's application messages and its session
protocol must speak one version, so a dialect is accepted only if the order-entry engine has a
session dictionary for its `BeginString`. In T-0181 the engine has one, Artio's default (FIX 4.4),
and the venue reads that dictionary's `BeginString` from Artio rather than writing it down. The
registry already loads a plugin of another `BeginString` (a third party's FIX 4.2 or FIXT.1.1), and
the messages not behind the SPI (below) are written in FIX 4.4. So in T-0181:
- a Logon from a CompID whose dialect (mapped, or the default) has a `BeginString` with no session
  dictionary, and is the Logon's own `BeginString`, is refused with a `Logout` whose `Text (58)` is
  `UNSUPPORTED_DIALECT: <BeginString> order entry (<formatId>) is not supported`, before the
  resolver's checks. Without a FIXT.1.1 dictionary a FIXT.1.1 Logon is decoded with the FIX 4.4
  session codecs, which do not read `DefaultApplVerID`, so the resolver's ApplVerID check would
  wrongly say it is absent. Any other Logon goes to the resolver (a FIXT.1.1 or FIX.4.2 Logon to a
  FIX 4.4 dialect gets `BEGINSTRING_MISMATCH`), and one it binds to a dialect with no dictionary is
  refused the same way;
- a `market.oe-fix.dialects` entry naming such a dialect is logged with a WARN at start-up;
- a `default-dialect` with no session dictionary fails start-up;
- at an acquisition without a Logon (rule 3, below), a resolved dialect must have the session's
  `BeginString`, which Artio takes from a registered dictionary, so it cannot be one of these;
- the order-entry engine registers no other session dictionary, so a FIXT.1.1 or FIX.4.2 Logon is
  decoded with the FIX 4.4 dictionary as today, and nothing stamps the Logon reply's
  `DefaultApplVerID`.
T-0182 adds the FIXT.1.1 dictionary with its dialect, stamps 1137 from the dialect resolved for each
connection (not one venue-wide value, as the market-data acceptor's), and brings the other messages
under the dialect; T-0183 adds the FIX 4.2 dictionary. The binding, the framing and the `ApplVerID`
check below already serve a FIXT.1.1 dialect, and are unit tested with one.

**Binding (NEG-3).** `OeSessionDialects` (`market-session` `fixoe`) holds each order-entry session's
dialect by Artio session id: the plugin, its `BeginString` and `ApplVerID` bytes for the framer, its
capabilities, and the `Text` of its unsupported-message reject, precomputed.
- **A Logon without a hand-over.** A Logon that reaches a session the library already holds (a
  spare's session taken over offline, `SessionTakeover`) is not a second acquisition: Artio's library
  calls `onSessionStart` for it, on the poll thread, before any message after the Logon. There the
  acceptor takes the Logon record of `session.connectionId()` and binds it, first, as at an
  acquisition. Rule 3 bound the same dialect at the takeover, since the switch and the mapping are
  fixed; taking the record keeps the binding the Logon's even if they were not. A sequence reset while
  connected, which also calls `onSessionStart`, finds no record of its connection and keeps the
  binding. A session re-bound at a Logon keeps the reports sent to it before in the dialect they were
  sent in: a resend request returns them as archived, and only reports made after the Logon use the
  new dialect.
- **Order-entry sessions only.** The drop-copy library shares the acquire handler, and drop-copy
  session ids overlap order-entry's (as for `ReceivedSequenceNumbers`, T-0456). An Artio `Session`
  does not say which library holds it, so the order-entry library's acquire wrapper (`market-app`,
  beside T-0456's `LibrarySessionRequests`) marks each session it hands over, by id and object.
  `onSessionAcquired` and `onSessionStart` bind only a session so marked, and the lazy registration
  (below) only for a message from the order-entry library (`onMessage`'s library id, as
  `ReceivedSequenceNumbers` tells it). No other thread writes the table. The marks are a concurrent
  map by session id, written on the order-entry poll thread and read on both poll threads; each
  acquisition replaces its id's entry, so they are bounded by the participants, and the acceptor holds
  the session objects as its other session maps already do. A drop-copy session's
  replies (its `35=j`) are sent with the default dialect explicitly, never looked up by id.
- **What it binds.** At `onSessionAcquired`, first, before `OfflineSessions.onAcquired` and
  `registerSession`, so that no report to the session can go out in another dialect:
  1. the Logon record of `session.connectionId()` is taken (removed) and bound; else
  2. a binding this process already holds for the id is kept unchanged. This covers a hand-back
     after a library stall and a session's re-acquisition while held offline: the session keeps the
     dialect it logged on with. The default dialect is held as no entry (so the table is never
     copied for it), and a session on the default is resolved again, to the same dialect; else
  3. with no binding in this process (a session held at start-up, a spare's first takeover), the
     dialect is resolved with `resolveFormatId`, or the default with the switch off: what the
     session's Logon resolved, in any process of the venue configured alike. It must have
     the `BeginString` of `session.beginString()`, which Artio takes from the session's FIX
     dictionary. If it does not, which can only follow a restart with a changed mapping, the venue
     logs an ERROR. It then binds the default dialect, which matches the dictionary of every
     session before T-0182, and logs out a session that is connected, with that reason. A session
     held disconnected keeps its reports in the default dialect until its next Logon.
- **Early messages.** A message can reach the library before `onSessionAcquired` (the engine answers
  the Logon, then hands the session over; the acceptor registers such a session lazily, in
  `orderEntryKey`). The lazy registration binds first too, by the same rules, before the message is
  checked or decoded.
- **The Logon record.** It is a concurrent map by connection id of the format id, written on the
  engine's framer thread and taken on the library poll thread. Each connection touches only its own
  record: Artio authenticates a second Logon of a CompID before it refuses it as a duplicate, and
  that Logon's record never reaches the first connection's session. The strategy's
  `onDisconnect(sessionId, connectionId, reason)`, which Artio calls when any authenticated connection
  closes, refused ones among them, removes the record of that connection.
- **Threads and visibility.** The table is copy-on-write: the order-entry poll thread is its only
  writer, and it publishes each new table with a volatile write. The three sending threads read it
  without a lock or an allocation. A binding is never removed: a session held offline gets its
  reports in its dialect. An id with no binding uses the default dialect.

**Inbound (NEG-3, NEG-4, DEC-4).** `onApplicationMessage`, which every order path passes through (the
throttle's release and the takeover's replay among them), looks the session's dialect up once and
hands it to the translator, which decodes with it. Both run on the library poll thread.
- **Unsupported message type.** The capability check sits beside the Feature 034 catalog gate, in the
  same place and with the same `msgTypeStr`, and runs after it: a message type the venue's catalog
  refuses keeps its catalog reject. An order-entry message type (`D`, `F`, `G`, `q`) the dialect does
  not declare in `OeCapabilities.inboundMsgTypes()` is answered with a `BusinessMessageReject (35=j)`,
  `BusinessRejectReason (380) = 3` (unsupported message type), and the dialect's precomputed
  `Text (58)`, `Unsupported message type for dialect <formatId>`. It is not decoded.
- **ApplVerID.** On a session bound to a FIXT.1.1 dialect, a header `ApplVerID (1128)` other than the
  dialect's is answered with a `Reject (35=3)`, `RefTagID (371) = 1128` and
  `SessionRejectReason (373) = 18`, and the message is dropped (DIC-4). This is
  `OeApplVerIdValidator`, after the pattern of `MdApplVerIdValidator`.

**Outbound (NEG-3).** `OeOutboundSender` serves every dialect. Each send looks the session's dialect
up in `OeSessionDialects`, has its plugin encode the body, and frames it with the dialect's
`BeginString` and, for FIXT.1.1, its `ApplVerID`. The body buffer is sized for the largest
`maxBodyBytes` loaded. A drop-copy reply names the default dialect (above).

**Session keys (NEG-6).**
- **Key prefix.** The acceptor's `"<BeginString>:SENDER->TARGET"` key is composed from
  `session.beginString()`, for order-entry and drop-copy sessions alike. The binding check above makes
  it the bound dialect's `BeginString` for every order-entry session but one logged out for a
  mismatch.
- **Disconnect.** `onDisconnect` and the order-entry key lookups use the key stored for the Artio id
  at registration (`compositeKeyByArtioId`), not one rebuilt from the session, so a session whose
  dialect changes across a re-logon leaves no stale entry.
- **Lookups by CompIDs.** `isSessionRegistered` and `disconnectSession`, which have the CompIDs alone,
  try each `BeginString` the registry has loaded.
- **Literals that stay.** No `"FIX.4.4"` literal is left on the order-entry path but these:
  - the FIX 4.4 plugin's own manifest;
  - `InstrumentDiscovery`'s size measurement, which measures a generated FIX 4.4 security list;
  - Artio's generated encoders;
  - `OeArtioFixFramer`'s FIX 4.4 convenience overload, which only the parity tests use.

**Not changed here.** The messages not behind the SPI (`35=r`, `35=f`, the security list, RFQ and drop
copy, §3.1) are still written by Artio's generated FIX 4.4 encoders. That is right for every
FIX.4.4-family dialect, which is all a session can be bound to before T-0182 (a dialect needs its
session dictionary, above); T-0182 brings them under the FIXT.1.1 dialect or rejects them there.

**Documents updated with the build.**
- ADR 036: Amendment 2 (T-0181), for the switch, the key's source, the dictionaries and the
  credential refusal kept silent (NEG-2's as-built note).
- Feature 034 `requirements.md` §2.12: the new value.
- `api-contracts.md`, "FIX Protocol Messages": the order-entry Logon refusal and its `58` tokens, the
  `380=3` for a dialect's unsupported message, and `373=18` on the order-entry port.
- `java-conventions.md` and `build-and-test.md`: their session-layer value lists.
- `settings.md`, the `market.features.session-layer` row (reloadable but for this value, read at
  start-up), and Feature 039's requirements, where runtime reconfiguration is described.
- `market-session.md`: the binding, the sender and the keys.
- `RELEASES.md` Unreleased: the new value (read at start-up), the baseline's change and the wire
  refusals.

**Tests.**
- **Unit tests.**
  - The strategy: the password before the dialect; the Logout's text in each codec family; the
    listener only on success; the switch off, and its `BeginString` refusal; a new encoder per
    reject.
  - The binding table: the Logon record taken; an existing binding kept at a no-Logon hand-over; the
    resolved fallback and its mismatch; the default; two Logons of one CompID on two connections, the
    second refused, each binding only its own; a record dropped when its connection closes.
  - The lazy registration of a message before the acquisition binds the Logon's dialect; a
    drop-copy message on an unregistered drop-copy session, or a session not marked by the
    order-entry library, writes no binding.
  - A reload that changes the switch is logged and changes nothing.
  - A Logon reaching a session held without a second acquisition re-binds it at `onSessionStart` to a
    different format id with the same `BeginString`; a reset while connected keeps the binding.
  - The acceptor: a drop-copy acquisition with an order-entry session's id leaves its binding alone;
    the binding is written before the session is held or registered.
  - The capability and `ApplVerID` rejects, with a FIXT.1.1 stub manifest; the per-dialect framing;
    the keys.
- **System test.** `OeDialectNegotiationSystemTest`, in a fork group, loads a second FIX.4.4-family
  stub dialect from the plugin directory, as `ExternalPluginSystemTest` does. The stub declares no
  `35=q`, marks the `Text` of its reports, and decodes a lower-case `Symbol (55)` (it upper-cases it
  before the standard decode), which the default dialect would refuse as an unknown instrument: so a
  mapped sender's `55=aapl` order acknowledged shows its inbound decode went through the stub.
  - A sender mapped to it round-trips an order through it while an unmapped sender's order goes
    through the default.
  - Its mass cancel is answered `380=3`.
  - It logs off, its order is filled while it is held offline (T-0237), and on its next Logon the
    resent report carries the stub's marker.
  - A FIXT.1.1 Logon from a sender bound to a FIX.4.4 dialect is refused with a `Logout` that
    starts `8=FIXT.1.1` and carries `58=BEGINSTRING_MISMATCH: …`.
- **Unit tests of the dictionary refusal:** a FIXT.1.1 Logon decoded with the FIX 4.4 codecs (no
  `DefaultApplVerID`), from a CompID mapped to a FIXT.1.1 dialect, and a FIX.4.2 Logon from one
  mapped to a FIX.4.2 dialect, get `UNSUPPORTED_DIALECT`; a `default-dialect` of either fails
  start-up; a FIX.4.2 refusal's `Logout` starts `8=FIX.4.2`.

## 7. Strangler-fig migration (FIX 4.4)

Mirror ADR-031. `fix.4.4.oe.standard` re-expresses the live path:
- **Inbound** is a re-home — `ArtioFixDecoders`/`ArtioFixTranslator`'s tag-walk +
  wire-value maps move into the plugin behind `decodeApplicationMessage`; the
  platform-side command build + validation stay where they are.
- **Outbound** is the one real change — `ArtioExecutionReportBuilder` moves from
  the generated `ExecutionReportEncoder` to a raw-byte encoder.
- **Parity gate (MIG-2):** a wire-diff IT compares framed output byte-for-byte
  against the pre-strangler generated-codec output across the order-entry corpus;
  non-deterministic fields (`SendingTime(52)`, `MsgSeqNum(34)`, generated
  `ExecID(17)`) are enumerated and masked.
  *As built (T-0180):* `Fix44OeWireParityTest` (`market-session`) feeds both paths the
  same execution ids, sequence number, sending time and transaction time and compares
  the whole frame with **nothing masked**. It covers matching-event reports for every
  execution type across 27 order shapes, order-status and suspended reports, order
  rejects, cancel rejects and business rejects. The generated-codec path of
  `ArtioExecutionReportBuilder` is retained as its reference (and for the event-log
  catch-up reader, which uses it for its side effects only).
- **What the gate found.** Artio's generated encoder writes fields in the dictionary's
  message order, not the order the old builder called its setters in; writes decimals
  without trailing zeros (`100.5`, `100`, `0`); orders the header 35, 49, 56, 34, 52; and
  omits an empty optional string. The plugin and framer reproduce all four.
- **Two behaviours kept on purpose.** A cancel reject is sent only when the request had
  both a client order id and an original client order id (the generated encoder could
  not encode one without them, so nothing was sent). A cancel reject still reports
  `CxlRejResponseTo = 1` for a rejected cancel/replace, as before; correcting that is a
  wire change and is not part of the strangler.
  *Superseded by T-0214 (below).*
- **Intentional wire changes after the strangler (T-0214).** The cancel replies were then
  brought to FIX 4.4, on the plugin path and on the retained generated-codec reference
  alike, so the parity test still holds both equal:
  - the confirmation of a requested cancel gains `OrigClOrdID`:
    `…|37=<id>|11=CXL-1|17=…` becomes `…|37=<id>|11=CXL-1|41=ORD-1|17=…`
    (an unsolicited cancel is unchanged);
  - a cancel reject carries the request type, a reason code and the real order:
    `35=9|37=NONE|11=CXL-2|41=ORD-1|39=8|434=1|102=99|58=Order already terminal|` becomes
    `35=9|37=<id>|11=CXL-2|41=ORD-1|39=2|434=1|102=0|58=Order already terminal|`, and a
    rejected cancel/replace has `434=2`;
  - a cancel or cancel/replace request with no `ClOrdID` or `OrigClOrdID` is answered with a
    `BusinessMessageReject` (`380=5`) where nothing was sent before.
  The cause-to-reason mapping is in `api-contracts.md` ("OrderCancelReject content").
- **One difference.** A reject report echoes the request's side only when it is a digit
  `1`-`9`; any other byte now falls back to Buy, where the old code echoed the byte.

After T-0180, FIX 4.4 order entry runs through the SPI with identical wire output
— single-dialect, but the seam is real. T-0181 makes it multi-dialect; T-0182 /
T-0183 add the FIXT.1.1/5.0 SP2 and 4.2 dialects.

## 8. Dialect set + capabilities

| `formatId` | BeginString | ApplVerID | Notes |
|---|---|---|---|
| `fix.4.4.oe.standard` | FIX.4.4 | — | strangler baseline; full current feature set (35=D/F/G/q, peg, iceberg) |
| `fix.5.0sp2.oe.standard` | FIXT.1.1 | 9 | resolves the ADR-034 OE deferral; 5.0 SP2 enums/extensions; reference-conformant (ADR-035 discipline) |
| `fix.4.2.oe.standard` | FIX.4.2 | — | older clients; `ExecTransType(20)` exec-report model; no `35=q`; TIF/OrdType subsets — capability-gated (CAP-2) |

`OeCapabilities` lets the platform reject an unsupported message/feature cleanly
(DEC-4/CAP-1) instead of trial-decoding.

## 9. Module layout

```
market-api      com.soliscode.market.api.fixoe.spi   — OeFixFormatPlugin, OePluginManifest,
                                                        OeRequestSink, Oe*View, OeCapabilities (MOD-1)
market-session  com.soliscode.market.session.fixoe        — OeFixPluginRegistry, SafePluginProxy,
                                                             OeArtioFixFramer, the platform translator
                com.soliscode.market.session.fixoe.plugins.* — fix.4.4 / fix.5.0sp2 / fix.4.2 plugins
                com.soliscode.market.session.dialect         — SessionDialectResolver (reused)
market-app      com.soliscode.market.app.config           — OeFixConfiguration, OeFixProperties,
                                                             OrderEntryLogonAuthenticationStrategy,
                                                             engine dictionary registration
market-api      com.soliscode.market.api.features         — SessionLayerFeature (reused)
```

`market-session` stays Spring-free (MOD-2). New dialect = new jar + `ServiceLoader`
descriptor + config mapping (MOD-3 / N-08).

## 10. Plugin packaging, deployment & boot lifecycle

How a third-party codebase ships an order-entry dialect and how the venue loads
it. Mirrors F-038's deployment model; the exact packaging-guide specifics are
deferred to tech-design (a `third-party-plugin-guide.md`), as F-038 did.

### 10.1 Authoring (compile-only dependency on `market-plugin-api`)
A plugin author depends **only** on `market-plugin-api` (the versioned SPI artifact,
ADR 051; `market-api` before T-0413) at `provided` scope, and overrides
`pluginApiVersion()` with `PluginApiVersion.CURRENT` — they get `OeFixFormatPlugin`, `OePluginManifest`, the neutral views, and
`OeCapabilities`, never the engine. They implement the plugin, ship a FIX
dictionary XML as a classpath resource (`dictionarySource()`), and add a
`ServiceLoader` descriptor to their jar:

```
# META-INF/services/com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin
com.acme.fixoe.AcmeFix44OePlugin
```

### 10.2 Deployment onto the venue classpath
Discovery is `ServiceLoader.load(OeFixFormatPlugin.class, …)` over the venue's
class path and its plugin directory (ADR 051), so the plugin jar must be in one of them. `market-app` is a Spring Boot **fat jar**
(`spring-boot-maven-plugin repackage`), which gives two supported routes:

- **(a) Rebuild-in** — add the plugin jar as a `market-app` dependency and rebuild;
  it lands in `BOOT-INF/lib` and the default `JarLauncher` discovers it. Simplest;
  appropriate for venue-vendored dialects.
- **(b) Drop-in directory (no rebuild)** — name a directory in `market.plugins.directory`
  and place the plugin jar (plus its non-platform transitive deps) in it; at start-up
  the venue puts every `*.jar` there on one class loader, child of its own, and
  discovers the plugins through it. The plugin compiles against the published
  `market-plugin-api` artifact alone, and declares the plugin API version it was
  built against; the venue loads it only if that version is compatible with its own.
  This is the third-party drop-in path ([ADR 051](../../system/decisions/051-plugin-api-artifact.md),
  T-0413, which replaced the `PropertiesLauncher` route sketched here before).

### 10.3 Enablement & configuration
The operator enables and binds the dialect via the `market.oe-fix.*` namespace
(peer of `market.md-fix.*`):

```yaml
market:
  oe-fix:
    enabled: true
    default-dialect: fix.4.4.oe.standard
    dialects:
      ACMECLIENT: fix.4.4.acme          # SenderCompID -> formatId (DIA-1)
    plugins:
      fix.4.4.acme:
        enabled: true                   # default true; false keeps the plugin out of the registry
        config: { some-key: some-value } # opaque to the venue, handed to the plugin's start()
```

`plugins.<formatId>.config.enabled` (the form `market.md-fix` uses) is also honoured;
the explicit `enabled` wins when both are set. `market.oe-fix.enabled` defaults to
`true`: order entry cannot run without the registry.

Plugin-private configuration lives under `market.oe-fix.plugins.<formatId>.config.*`
and is delivered opaquely to the plugin via `OeStartupContext` at `start()` — the
venue does not interpret it. A dialect that introduces a **new `BeginString`
family** (e.g. FIXT.1.1, FIX.4.2) also needs its **session** dictionary registered
on the order-entry acceptor (`overrideAcceptorFixDictionary`); a same-family
dialect (e.g. `fix.4.4.acme`) reuses the FIX.4.4 session dictionary already
present.

### 10.4 Boot validation & lifecycle (fail-fast)
`OeFixConfiguration` discovers, filters by `enabled`, and validates **before any
session is accepted** — boot fails (the venue does not start) on any of:

- duplicate `(formatId, schemaVersion)` across loaded jars — ERROR naming **both**
  offending jars (OEP-3);
- `beginString`/`applVerId` inconsistency (FIXT.1.1 ⇒ `applVerId` required);
- malformed / unparseable dictionary XML — ERROR naming the offending plugin;
- a plugin throwing from `start()` — ERROR naming the plugin + exception; `stop()`
  is invoked best-effort on every already-started plugin before exit.

On success each plugin is wrapped in a `SafePluginProxy` and assigned a dense
index. At Logon, `SessionDialectResolver` binds the `SenderCompID` to the
`formatId`; the acceptor routes that session's decode/encode through the bound
plugin.

### 10.5 Operational invariants & caveats
- **Identical jars across all venue processes** — every process in a venue
  (primary + each standby, across topologies) MUST load the **identical**
  plugin-jar set. Divergent jars produce divergent effective dictionaries, so a
  standby could not reproduce the primary's wire output after failover. Enforcing
  jar parity across hosts is an operator-deployment concern (out of design scope),
  same as F-038.
- **Classloader isolation (v1)** — discovery uses the venue's class loader and one
  class loader for the whole plugin directory (ADR 051); there is no per-plugin classloader, so two plugins with conflicting transitive
  dependencies could collide. v1 relies on tightly-controlled in-tree plugins plus
  operator vetting of third-party jars; a per-plugin classloader is a future
  extension, not in scope.

## 11. Threading & allocation

- Inbound decode: Artio library poll thread; reusable flyweight views; no
  per-message heap allocation.
- Outbound encode + frame: matching-event path; reusable encode/frame buffers.
- Per-session codec binding is a cheap index lookup; no per-message map allocation.
- The platform's `OrderContextStore` / `PreTradeValidator` / dispatch are unchanged
  and remain on their existing threads.

## 12. Open questions (resolve during implementation)

- **OQ-1** — exact `OeRequestSink` shape: one polymorphic `accept(view)` vs.
  per-message-type sink methods. Lean per-type for allocation-free dispatch;
  settle in T-0180.
- **OQ-2** — whether `fix.4.4.oe.standard` and the others share an
  `AbstractStandardOeFormatPlugin` base for the version-stable tags (as F-038's
  `AbstractStandardMdFormatPlugin` does). Likely yes for 4.4↔5.0 SP2; 4.2 may
  diverge enough to stand alone. Settle in T-0182/T-0183.
- **OQ-3** — drop-copy / RFQ FIX messages (`35=R/S/Z/AJ`, `35=AE`) are out of
  F-040's initial scope (order entry `35=D/F/G/q` + reports only); open a
  follow-up if a dialect needs them pluggable.
