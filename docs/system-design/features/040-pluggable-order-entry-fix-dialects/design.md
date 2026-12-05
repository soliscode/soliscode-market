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
A sending thread (here the outbound event poller, for an ExecutionReport)
  ExecutionReport build:
    platform fills OeExecReportView from MatchingEvent + OrderContext
    -> codec.encodeExecutionReportBody(view, bodyBuf, 0)         // raw bytes (ENC-1)
    -> OeArtioFixFramer.frame(bodyBuf, ..., beginString, seqNum) // header/trailer (ENC-2)
       (mirrors MdArtioFixFramer)
    -> Session.trySend(framed, ..., seqNum, msgType)             // Artio owns seqnum + resend replay
```

Both directions are allocation-free (ENC-3): reusable flyweight views inbound,
encode and frame buffers of each thread outbound.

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

*T-0182 (§6.2) changed some of this section.* Rule 3 gives a session its participant's current dialect. A
session whose version is not its dialect's is refused, and no longer gets the default dialect. A
session's version, and order entry's key text, come from its key, not `Session.beginString()`. `1137` is 9
on every FIXT.1.1 Logon, not the dialect resolved for the connection. Drop copy's replies use a
FIX 4.4 dialect of its own. What this section says waits for T-0182 is built.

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
*(T-0513, ADR 056: on a matching cluster a spare no longer takes a session over offline, and keeps
no report for a client that has not logged on. A session has a dialect only from its own Logon to
the process that serves it, and the reports that it lacks are encoded then, in that dialect. So the
case above of a fill encoded "in the dialect the spare resolves" is gone there.)*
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
engine's strategy. The drop-copy engine kept the password strategy alone until T-0182, whose
`DropCopyLogonAuthenticationStrategy` adds a check of the session's type (§6.2). One password-strategy
instance serves both engines, and the spare set its T-0269 Logon listener on it, so the listener was
split from the checks: the password strategy gained `checkCredentials(logon)` (the checks, no listener)
and `logonAccepted(logon)` (the listener). *(T-0513 removed the listener and `logonAccepted` with the
spare's replay. On a matching cluster the order-entry strategy's third step is now the gateway's own
rule for a Logon, after the credentials and the dialect: ADR 056, section 5.)* Its own `authenticate` is the two in turn, and the drop-copy
strategy calls the two with its check between them. The order-entry strategy calls `checkCredentials`, then the dialect, then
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
  session held offline; until T-0513 also a spare's session taken over offline, `SessionTakeover`,
  which is removed) is not a second acquisition: Artio's library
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

### 6.2 FIX 5.0 SP2 order entry (T-0182)

> **Session replication is removed (T-0513, [ADR 056](../../system/decisions/056-gateways-read-state-back.md), section 7), and with it this section's limit "Not with session replication, until #491".** There is no `market.session.replication.enabled` any more (a process that is given it does not start). Every order-entry process, a matching cluster's active and its cold spare too, has FIX 4.4 and FIXT.1.1, the venue's own session key with the version in it, and one session for each version. Wherever this section says "with replication" or "with session replication", it records the design of T-0182 for a case that no longer exists; what it says "without replication" is what holds for every process. On a matching cluster the session store is working files that are new at every start, so nothing of a session is kept there across a start (ADR 056, "Section 4 as built").

Decisions marked *(user)* are the user's, recorded on #182. "SP2" is FIX 5.0 SP2 over FIXT.1.1. The
independent reference is QuickFIX's `FIX50SP2.xml`, kept unchanged in the test support beside the
FIX 4.4 one, with its source, licence and SHA-256. A name in the venue's FIX 4.4 dictionary is no
proof of what its tag means in SP2: the conformance tests compare names as well as numbers.

**Scope** *(user)*. Four parts of an earlier design are tasks of their own, and have limits here until then:
takeovers and SP2 with session replication (#491), reports kept for a moved participant (#492), and the
side as sent, with changes to saved formats (#493). #494 is whether a hard kill can lose reports from a
resend. Saved orders, the replication journal, audit and end-of-day data do not change here.

**The plugin API may break** *(user)*. The design uses the best interface, not the closest to the old one.
FIX messages are not included: FIX 4.4 order entry does not change, but for when the port opens after a
restart (below, approved by the user) and the session store's one start from empty.
- **The order-entry session store starts empty.** Its keys have a new format (below). Artio cannot read
  the old ones: `load` returns `null`, and it opens the store as an empty one, with no error. So the
  store has a marker, `session-format`, in `session-path`, with the format number (2).
  - It is checked at the start of `OrderEntrySessionStore`'s constructor, **before its first
    `createDirectories`**, and so before its archive and the engine. It covers `engine`, `archive` and
    `sequence-resets`. Data is any regular file under `engine` or `archive`, or a `sequence-resets` file.
    Empty directories are not data.
  - **With data,** a marker that is missing, unreadable or another number **refuses start-up**, and this
    store is not opened or changed (others may have been): `Start-up refused. The order-entry session store at <path>
    <has data but no session-format marker | has format <n>, not 2 | has a session-format marker that
    cannot be read>. The session store was not opened or changed. Stop the venue and move engine,
    archive and sequence-resets out of <path> together. Do not delete them. Then start again.`
  - **With none,** any marker is replaced, whatever it holds, so those steps always work:
    1. check all three items, creating nothing;
    2. create `session-path` if needed, and if it is new, force its parent directory to disk;
    3. write a temporary marker, force it to disk, move it into place atomically, and force
       `session-path` to disk;
    4. only then create `engine` and `archive`.

    A temporary marker left by a crash is not data, and is replaced. A crash before the first Logon
    leaves a marked store, which is not refused.
  - `fixp`, in the same directory, has its own format, which does not change. It is not emptied or
    checked. Working files (no `session-path`) start empty each time, and a process with session
    replication does not use this store. Neither has a marker.
  - **What is lost:** sequence numbers, reports not yet collected, the last reset date and the entries
    awaiting a first Logon, not orders. With the date gone, the same end-of-day marker would reset the
    sessions again, so all of the day's end-of-day reports are finished first. A participant with
    open orders then has no session until it logs on, as a new one has none, so reports before that
    cannot be collected by resend. So it is done when the trading day has ended and its reports have been
    collected. Each client starts at 1, and those with good-till orders log on before trading
    starts. An older release must not be started on the new store: it would open it as empty.
    `RELEASES.md` and the operator documents say so.
- **Plugins are rebuilt for API 2.0.0,** market-data ones included: both kinds share the version, and a
  venue refuses another major (ADR 051).

**Logon.** The order-entry engine, and only it, registers Artio's FIXT.1.1 session dictionary beside
its default. Artio picks a dictionary by the Logon's `BeginString`, so FIX 4.4 Logons are decoded as
before, and the drop-copy engine refuses FIXT.1.1 as before.
- **Not with session replication, until #491** *(user)*. *(Removed by T-0513: see the note at the top
  of this section.)* In a process with it, the FIXT.1.1 dictionary is not
  registered, so §6.1's rule for a dialect with no session dictionary applies, as it does today: as
  the default it stops start-up, and a mapping to it is warned of and refused at Logon
  (`UNSUPPORTED_DIALECT`). Every process of the active and spare pair sets it.
- **Only ApplVerID 9.** Otherwise a dialect can be bound if its `BeginString` is the default dictionary's,
  or is FIXT.1.1 and its ApplVerID is `9`, the one version the messages outside the dialect (below)
  are checked for. Any other FIXT.1.1 dialect is treated as one with no session dictionary is in
  §6.1. A Logon with its `BeginString` is refused as `UNSUPPORTED_DIALECT`, before the ApplVerIDs are
  compared, and another `BeginString` as today. The session dictionary is checked before the
  ApplVerID, so with replication the existing texts are used. Otherwise:
  - as the default, start-up is refused with `market.oe-fix.default-dialect: The default order-entry
    dialect '<format id>' has ApplVerID <v>, but FIXT.1.1 order entry supports only ApplVerID 9`;
  - a mapping is warned of with `market.oe-fix.dialects.<CompID> = <format id> has ApplVerID <v>, but
    FIXT.1.1 order entry supports only ApplVerID 9: its Logons are refused`.
  - The existing refusal of a default with no dictionary lists the engine's versions, now sorted. For
    a FIX 4.2 default without replication it therefore ends `(it has [FIX.4.4, FIXT.1.1]); it is not
    supported yet`. With replication it still has `[FIX.4.4]`, and the operator guide says that
    replication is why SP2 is refused.
- **`DefaultApplVerID (1137)` on the Logon** is compared with a FIXT.1.1 dialect's, with negotiation on or
  off *(off was added in the review)*. A missing or different one is refused as `APPLVERID_MISMATCH`.
- **`DefaultApplVerID (1137)` on the reply.** Every FIXT.1.1 session the venue accepts therefore has
  `9`, so the customisation strategy writes `9` on FIXT.1.1 Logons, whatever the connection. This
  replaces §6.1's "from the dialect resolved for each connection": Artio gives the strategy the
  session id, the Logon record is kept by connection, and the reply can be written on either side of
  the hand-over. The engine and the order-entry library both have it: a session the library holds
  writes its own Logons, the reply to a `ResetSeqNumFlag=Y` Logon among them (T-0455).
- With negotiation off, a Logon's `BeginString` must still be the default dialect's (§6.1), which now
  matters: the engine can decode a FIXT.1.1 Logon.

**Each FIX version has its own session** *(user)*. Artio resends an archived message in the version it
was sent in. So, without session replication, `BeginString` is part of the order-entry session key, and a
participant has a session of its own, with its own numbers and archive, for each version it has used.
No message, number or resend of one can reach another. A program on a real engine, library and archive
(Artio 0.177) showed it, across restarts, offline sessions and resets (#182's notes).
- **The key** is the venue CompID, the participant CompID and the `BeginString`, through the venue's own
  `SessionIdStrategy`. The order-entry engine **and** its library both have it. Drop copy keeps Artio's.
  Its `validateCompIds` checks both CompIDs of every message, as Artio's does.
  - The version is the key's local location id, which Artio carries to the library and back. It is never
    sent: `setupSession` writes the CompIDs alone. `save` writes a format byte and the three parts.
  - `onAcceptLogon` takes the version from the header's `BeginString`, and from nothing else a client
    sends (142, 143, 50 and 57 are not read).
  - `onInitiateLogon` never throws: with no version it gives a key that matches no session. If it threw,
    the lookup would never end. Every `lookupSessionId` gives the version as `localLocationId`.
- *(Removed by T-0513: no process has session replication, and none keeps Artio's own key for order
  entry.)* **A process with session replication keeps Artio's own key,** on its engine and library. It has only one
  version (above), so its journal, spare, follower sessions and takeover code do not change. Its lookups
  give no version, as today. #491 changes this.
- **One order-entry setup object** holds the key strategy, the supported versions and how a session's version
  is read. It is made once (since T-0513 always the same: both versions, the venue's key), and given to the engine, the library,
  `OeSessionDialects`, the awaiting entries and the lookups. None of them decides it separately.
- **A session's version** is read through that object, by the library that has the session: from the
  key, or with Artio's own key, the one version the engine has. A missing part of a key is never a version. It is not
  read from `Session.beginString()`, which comes from Artio's dictionary. Order entry's key text uses it
  too. Drop copy shares the acquire handler and the static `compositeKey(Session)`, and its session ids
  overlap. It stays FIX 4.4, whatever replication is, and its key text does not change.
- **A participant's current dialect** is its mapped one if that is loaded **and can be bound** (it has a
  session dictionary and, if FIXT.1.1, ApplVerID 9). Otherwise, and with negotiation off, it is the
  default. Its **current** version is that dialect's, and its current session is the one in that
  version. Binding without a Logon record, holding, lookups, reports, awaiting entries and the move check all use this
  one answer. The mappings are fixed at start-up.
  - **A Logon is decided as today,** from the mapped dialect itself: one that cannot be used is
    refused. A mapping or a default that names a dialect that is not loaded stops start-up, as today, so
    `DIALECT_NOT_LOADED` is only a safeguard. So a participant whose mapping cannot be used cannot log on, but its session in the
    default's version is held, and keeps its reports until the mapping is put right and the venue
    restarted. The same dialect is bound as today, with replication and at a takeover too. Today's
    mismatch ERROR is no longer logged when it is held, because its current dialect now matches. The
    mapping's WARN or the Logon refusal reports the problem.
  - Every lookup by CompID (offline sessions, reports, and a daily reset's first Logon) takes the CompID
    and the version. `startsAfresh` uses the Logon's own CompID and `BeginString`. Only current sessions
    are held offline, at start-up and after a logoff. Those in other versions stay in the engine with
    their messages, and nothing is sent on them.
- **Moving a participant** is a change of its mapping and a restart. Its CompID stays, and no storage is
  emptied. Its orders stay its own. It collects the reports in its old session first: it can do so
  later only if it is moved back, when that session goes on with its own numbers.
- **A participant with open orders cannot be moved, until #492** *(user)*. It has no session in the new
  version before its first Logon, so reports made until then could be lost.
  - **When.** Recovery is now two beans, because today the hook's bean method first creates the RFQ
    response poller (ADR 048). With durable RFQ that creates the order-entry binder, which holds the
    sessions and opens the acceptor, and then sends RFQ's reports and moves its reported position.
    1. **`orderContextRecovery`** replays the order contexts, runs the event-log catch-up for the orders'
       state, and then makes the check. It **keeps the catch-up's last-trade updates, in order, and does
       not apply them.** It depends on `membershipBootstrap` and `firmConfigLoader`, so every session in
       the settings and in JDBC is in the registry. It needs the launched, **unbound** engine and the
       dialects, and no binder or poller. The acceptor may be created, but no order-entry port is bound. Where this bean runs recovery, the Logon gate is closed, for FIXP's Establish too. *(The review found it was open in Topologies B and C: the acceptor took their in-process transport for Topology A's.)* A Logon it refuses does not take the place of its participant's session, which is held again once it disconnects. `catchUpResult()` and `persistenceEnabled()` move to it.
    2. **The hook** depends on it, and no longer replays or catches up. It creates the RFQ poller (whose
       catch-up is part of that), **then applies the kept last-trade updates,** with today's instrument
       check, **and only then sets `rebuilt()`,** by a method of its own. Then, as today, it recovers
       good-till-date orders, seeds the order ids and opens the Logon gate.
    - **Why that order:** with `LAST_TRADE`, the price band uses whichever price was updated last. Today RFQ's
      catch-up is first, so a rebuilt order fill wins. In the other order RFQ's price would win, and
      FIX 4.4 orders would be accepted or rejected differently. Before `rebuilt()`, the outbound poller
      reports nothing from the event log, as today.
    - The order-entry binder, the outbound poller, the RFQ poller, and FIXP's acceptor and binder all
      depend on the first bean, and the outbound poller does not depend on the hook. A context test proves
      that there is no cycle.
    - **Each kind of process.** With persistence, the first bean always replays and catches up. A cold spare
      skips only the move check. Without saved sessions, the check passes. In each case, the hook still
      applies the last-trade updates and sets `rebuilt()`. Without persistence, the first bean does
      nothing. Without RFQ, the hook does the rest in the same order. Topology A and role-driven
      processes read their events as today. If the check fails, the hook never runs.
    - **The order-entry port opens only after recovery and the check** *(user)*. Until
      then, connections are refused. After it opens, Logons are still refused until recovery is
      complete. With durable RFQ, or where the binder is created early, the port can open before
      recovery today, and a client that connects then can be logged out. This applies wherever the first bean runs
      recovery, to FIX 4.4 clients too. No message's contents change.
  - **Who fails it.** A participant fails if its CompID has an open order (`OrderContextStore`'s own rule:
    quantity left, and not reported closed) and a session in another version, and none in its current
    one. Orders are counted by CompID whatever protocol they were entered on, because the context does
    not keep the protocol. A participant the registry has as FIXP is skipped: its reports do not go
    to a FIX session. A FIX participant's open FIXP orders count.
  - **Start-up is refused for everyone,** naming each such participant: `Start-up refused. <CompID> has <n>
    open order(s) and a saved <old> order-entry session, but none for <new>. Reports made before its
    first Logon could be lost. Change its dialect, or the default dialect, back to <old> and restart.
    Before moving it again, close its orders and wait until the venue has reported that they are
    closed.` There is one full message for each, and an ERROR: `Move check: <CompID> has <n> open order(s).
    Order ids: <up to 20 ids>.`, then ` <m> more not listed.` if there are more.
  - **Undoing the move works.** No order-entry session has been held, no order-entry port has been bound,
    no order or RFQ report has been sent, and neither reported position has moved. (Drop copy and market
    data may already be running.) The rebuild's fill states are recorded, and `rebuild-from` moved, only
    when recovery is completed, after the check *(changed in the review: they were saved before it, so a
    refused start lost the rebuilt fills' last-trade updates)*. So the next start reads the same events,
    with the same fills and last-trade updates, and the pollers report the rest.
  - A participant that has not moved, or has a session in its current version, passes. So does one with
    no session in any version: it is new, or the store was emptied.
  - **What it does not cover:**
    - a process that does not keep its sessions (`session-path`) and its orders (persistence);
    - activity that is not an open order: RFQ's, and later reports on closed orders, such as busts and
      corrections;
    - **a move back** to a version with a saved session, even with open orders. The client must go on
      with its old numbers. A Logon at 1 loses the reports made before it, unless a daily reset has left that
      version awaiting its first Logon. `141=Y` always does;
    - **a cold spare.** The check is for a process that starts as the active one. Nobody may be moved by
      a takeover.
  - **Catch-up applies only events the venue has already reported.** An order with an unreported close
    still counts as open, and so does an overdue good-till-date order. The move is undone, the venue
    started until the close is reported, and the move made again.
  - **An order matching never received** (#405) stays open in the context after a crash, and a cancel does
    not close it. It would block its participant's move until #405 is fixed. The logged order ids show
    which it is, and the operator documents say so. The venue still starts once the move is undone.
  - The operator documents give all of these limits.
- **The daily reset covers every version's session,** tracked by session id. Today it tracks CompIDs, and
  would skip a second session. As today, it resets sessions that are logged on and held through the
  library, and any other through the engine (the sessions in other versions are among these). Then it
  prunes the archive.
  - `SequenceResets` keeps its awaiting entries by CompID **and** version, and a reset adds one for every
    session that is offline, other versions' included. Only a Logon in that version removes its entry.
    So after a move back, a first Logon at 1 goes on with the session. The file has both, one entry
    to a line, and the store's marker covers its change of format.
  - A reset stopped part-way is as today. #491 covers that.
- **What cannot be kept.** With no `session-path`, the sessions are lost when the process stops. With
  replication, they are lost if both processes stop. A participant with open orders then looks new, so a
  fill before its first Logon cannot be collected by resend. That is so today, whatever the version.
  The operator documents say so, and say how it learns its orders' state (`35=AF`, drop copy).
- **Binding.** On every bind path, a Logon record's dialect comes first, then a kept binding, then the
  participant's current dialect (above), which replaces §6.1 rule 3's fallback. If its `BeginString`
  is still not the session's version, no dialect is bound, no application message is decoded or sent, an ERROR is logged, and a connected
  session is logged out with `SESSION_VERSION_MISMATCH: session uses <BeginString>`. With replication
  the engine has only the default's version, so a held session is bound as today.
  - **A mismatch is stored as a refused state of its own.** Today a missing binding means the default, and
    still does: with SP2 as the default, a mismatched FIX 4.4 session without this would be sent SP2.
    Every send and decode checks for it **before** using a dialect. A matching Logon record replaces it.
    Anything refused this way is dropped and logged. The Logout and Artio's own session messages are not
    affected. The check is only for order-entry sessions, never for drop copy, whose session ids overlap.
  - A session's version never changes, so a report encoded before the send lock still matches when it
    is sent. Dialects are still bound before senders can find the session.

**Drop copy** stays FIX 4.4. Its `35=j` is sent in the venue's own FIX 4.4 dialect, never in the default,
which can now be SP2. That dialect is an instance of the FIX 4.4 standard plugin kept for this, even
if `market.oe-fix.plugins` switches the plugin off for Logons. It runs behind `SafeOePluginProxy`, with no
plugin settings. It starts and stops with the registry, and is stopped if start-up fails. If it
does not start, start-up is refused (Rule DEP-3, as for any plugin). It is in neither the resolver nor
`byFormatId`, so no Logon is bound to it, and it counts in `maxBodyBytes()`.
- **Only on its own port** *(user, during the build)*. A drop-copy participant's Logon on the order-entry port is refused,
  **in every version, FIX 4.4 included**. Nothing checked this, although Feature 017 gives drop copy a port of
  its own (DC-02). Over SP2, such a session was registered for drop copy, whose messages are FIX 4.4.
  - It is the third exception to "FIX 4.4 order entry unaffected". A client that uses FIX 4.4
    drop copy on the order-entry port must move to the drop-copy port.
  - It is refused as a FIXP participant on this port is: a WARN, and no Logout. The check comes after
    the password's, and uses the venue's and the client's CompIDs and the sessions as configured then.
- **And only drop copy on the drop-copy port** *(user, during the review)*. Any other participant's Logon there
  is refused in the same way: after the password, with a WARN and no Logout
  (`DropCopyLogonAuthenticationStrategy`). It is the eighth exception. An order-entry client that uses that
  port must move to the order-entry port.
  - The drop-copy engine only checked the password, and both libraries share one acceptor, which registers
    a session by its configured type. So orders were taken there, and the version check, which covers only
    the order-entry library's sessions, never saw them. On a real venue, a FIX 4.4 participant's order
    got a FIXT.1.1 report: with SP2 as the default, and with FIX 4.4 as the default when an SP2
    participant was logged on at the order-entry port. The two engines' session ids overlap.

**The dialect.** `fix.5.0sp2.oe.standard`, schema version 1, `FIXT.1.1`, ApplVerID `9`; inbound `D`,
`F`, `G`, `q` and `BE`; outbound `8`, `9`, `j`, `r`, `BF` and `CB`. OQ-2 is settled: what the two
dialects share (text fields, decimals, timestamps, writing a field) moves to one place
both use, and each keeps its own tags and field order. `Fix44OeWireParityTest` stays as it is and
holds FIX 4.4 byte for byte.
- **`ExecInst (18)` has SP2's meanings.** `Z` is cancel-if-not-best and maps to the canonical flag,
  which the venue writes as `d` on FIX 4.4; SP2 reports write it as `Z`. The venue's other values
  (`G`, `6`, `E`, `F`, `S`) are the same. **Every other value is refused**, the pegs `L`, `M`, `O`, `P`, `R`,
  `T`, `W`, `a` and `d` among them, whatever the other values and before any replace policy. The
  conformance test checks each value's meaning against the dictionary. FIX 4.4 does not change.
- **`OrdType (40)`: 1, 2, 3 and 4 are taken, and every other value is refused,** before any mapping to the
  venue's codes. The venue's own `M` and `C` (market on open and on close) are fund valuation and forex
  orders in SP2. Market and limit auction orders use 1 and 2 with `59=2` or `59=7`. `P` is also refused
  ("Pegged orders").
- **`TimeInForce (59)` has FIX's meanings:** 0, 1, 2, 3, 4, 6, and **7, at the close**, which maps to the
  venue's code for it (5). Reports write 7. 5 is good till crossing in FIX, and is refused with every
  other value, 8, 9, `A`, `B` and `C` among them. FIX 4.4's 5 is #337's, and does not change here.
- **`Side (54)`: 1 and 2** *(user)*. Every other value is refused, as an unsupported value is: 5 and 6 (short
  sales) until #493, because the venue keeps only buy or sell, and a report would show an ordinary sell.
  So is `H`. A value that is not one character is never read as another. A `G` that is refused changes
  nothing.
- **The side on reports.** `OeExecReportView.side()` has its raw value beside it. Whether a report has the
  order's details (`hasOrderDetails()`) says where the side is from, not `ExecType`:
  - **with details** it is the order's, buy or sell, as the venue keeps it. So a short sale entered on
    FIX 4.4 or FIXP is reported as 2. One can be open on SP2 only if its participant already had a saved SP2
    session, or the move check does not apply. It can be cancelled there, but a replace must have `54=2`.
    #493 and #489 are for that;
  - **without** (a session-layer reject), it is the request's. FIX 4.4 and FIXP echo what they echo
    today (FIX 4.4: any digit from 1 to 9). **SP2** echoes 1, 2, 5 or 6, as sent. If the side is missing
    or any other value it writes `54=7` (undisclosed) *(user)*, because SP2 requires 54 on a report and buy would
    be wrong.
  - `Fix44OeWireParityTest` and FIXP's report tests hold this, with short sales and session and matching
    rejects of each side added. The order context, its log, the journal and pending requests do not change.
- **`OrdType` on reports,** from the venue's internal order type: 1 for market, market on open and market on
  close; 2 for limit, immediate-or-cancel, fill-or-kill, limit on open and limit on close; 3 for
  stop; 4 for stop limit. An immediate-or-cancel or fill-or-kill market order has the market type,
  so it is 1. A test fails if an internal type has no entry. SP2 does not use FIX 4.4's encoder for
  it, which writes 2 for market on open and on close.
- **A missing or empty `OrdType` or `Side`,** both required in SP2, is never taken for a value. Its `Text` is
  `Required field missing: <name> (<tag>)`.
  - It has a cause of its own, `REQUIRED_FIELD_MISSING`, which is `103=99` on a `D` unless the venue's
    mapper (ADR 021) says otherwise. A `G` gets `35=9`, `102=99`.
  - **On `D`** a repeated field is answered first, then a missing one, then an unsupported one, then an unreadable number,
    then an inexact value.
  - **On `G`** it is answered where an unsupported field is: after `replaceableOrder`, and before
    `replacementInstrument`. So a missing 41, an inexact value, and an unknown, closed, suspended or
    pending order are answered as today, and the answer has the order's real id and status.
  - FIX 4.4 and FIXP still take a missing `OrdType` on a replace from the order.
- **A number that cannot be read is never guessed** *(user)*. FIX 4.4's decoder can stop at one and lose
  the fields after it (#446), which here could hide a field that must be refused. So SP2 **always
  reads the whole message**, whatever is in it. A price, quantity or other number the dialect uses is
  a sign at most, digits, and one decimal point at most. Letters, spaces, a second point and
  exponents are refused. Its `Text` is `Invalid <name> (<tag>)` (`INVALID_VALUE`): `103=99` on a `D`
  unless the venue's mapper says otherwise, and `102=99` on a `G`, answered where an unsupported field
  is, with the order unchanged. An empty one is missing. FIX 4.4 does not change.
- **`OrderQty (38)` must be there and be more than 0** *(user)*. The venue's shared checks refuse 0 only
  when the instrument has a minimum, and SP2 makes 38 optional. Missing or empty is
  `Required field missing: OrderQty (38)`, after 40 and 54. Zero or negative is `Invalid OrderQty (38)`, as a
  number that cannot be read. An order with only `CashOrderQty (152)` has no 38. On `D` and `G`, with
  their codes and order. FIX 4.4 and FIXP do not change (#495).
- **A repeated field is refused on SP2** *(user, during the review)*. Which value the client meant cannot be
  known, so a `D`, `F`, `G` or `q` is refused if a field the dialect reads on it comes twice, even with
  the same value or an empty one (`REPEATED_FIELD`). None of them is in a repeating group. Its `Text` is
  `Repeated field: <name> (<tag>)`, and it comes before the dialect's other problems.
  - `D`: `103=99`, with the cause `INVALID_REQUEST_FIELD`. `G` and `F`: `35=9`, `102=99`, with the order
    unchanged. On `G` it is answered where an unsupported field is. On `F` it comes once the order is
    known to be one that can be cancelled, and before its symbol is checked.
  - `q`: nothing is cancelled. A `35=r` has `531=0` and `532=99`. If 530 itself is repeated, there is none to
    write, so it is a `35=j` with `380=0`, before every other problem. A missing 530 or one that is too
    long also comes before any other repeated field.
  - FIX 4.4 and FIXP do not change. `OeCancelView` has a `problem()` for this.
- **A data field is read by its length,** if that comes just before it, is its own and ends at an SOH, so
  what is inside it is never taken for a field. A wrong length hides nothing: the field then ends at the
  next SOH. A pair is data only on a message that has it, besides the header's and the trailer's: on
  another it would hide what must be refused. A test takes each message's pairs from the dictionaries.
  The acceptor's first scan (ids, `Side`, 43 and 1128) reads a FIXT.1.1 `D`, `F`, `G` or `q` by the same
  rule, to its end. Other messages, and FIX 4.4, are scanned as before.
- **The version in `Unsupported on <version>: ...`** *(user, during the review)* is the dialect's own, from
  its `BeginString` and ApplVerID. SP2's text is as approved. A version the venue has no name for is its
  `BeginString`, then ` ApplVerID <id>` when it has one.
- **Codes are typed values across the plugin API,** not numbers: `OeOrdType`, `OeTimeInForce`, `OeSide` and
  `OeExecInst`, each with `UNKNOWN` and, beside it, the raw value as sent. A dialect maps its own wire
  values both ways, so no number can be one thing to a dialect and another to the venue, as `M`, `C`
  and `59=5` are today. Reports give the internal order type, and each dialect writes its own code.
  - **FIX 4.4 keeps every wire value it has,** 5 for at the close, `M` and `C` among them, and each reject
    text that quotes a value still quotes the raw one. `Fix44OeWireParityTest` holds its reports.
    A new test holds its input, compared with the decoder from before the change: leading zeros,
    several digits, signs, letters, spaces, and missing, empty and repeated fields. Each is sent with
    fields that matter both before and after it, because a bad value can stop later ones being read
    (#446, kept as it is). It compares the commands, contexts, rejects, coherence and feature checks,
    a replace's defaults and every quoted text.
  - FIXP maps its schema's values in the same way, and its tests hold its wire.
- **Codes are checked by meaning.** A comparison of the two dictionaries misses a code the venue uses
  in its own way in both. So a test lists every code the dialect takes or writes, with its SP2 meaning
  and the venue's, and checks the first against the dictionary.
- **Displayed quantity:** `DisplayQty (1138)`; `MaxFloor (111)`, still in SP2, when 1138 is absent.
- **Instructions the venue does not support** are refused: see "Unsupported instructions" and
  "Pegged orders". Informational fields are ignored, as on FIX 4.4.
- **Conditional fields.** SP2 no longer requires `Symbol` (an instrument can be named by
  `SecurityID`, as the venue already takes it) or `OrigClOrdID` on `F` and `G`. The venue does need
  `OrigClOrdID`, and answers a request without it as on FIX 4.4 (`35=j`, `380=5`).
- **`35=8`:** SP2 has no `TradeReportID (571)` there; the fill's id goes in `TrdMatchID (880)`.
  `ThrottleStatus (1609)` and `ThrottleInst (1685)` are written when the view has them.
- **`35=r`** is written by the session's dialect, on every session. SP2 adds
  `MassActionReportID (1369)`, which it requires. The platform makes
  one for each report: a random 64-bit value drawn at start-up, in hex, then `-` and a counter. So no
  two processes or starts share one, whatever the shard. A resend is the archived message and keeps
  its id. The FIX 4.4 dialect writes its own `35=r` in place of Artio's generated encoder, byte for byte as
  before and without 1369: `Fix44OeWireParityTest` gains every shape of it.

**Plugin API 2.0.0.** A major version, with the best interface and no defaults kept for older plugins:
a plugin that lacks something does not compile, rather than inheriting an answer that hides it.
- **`pluginApiVersion()` has no default** on both plugin interfaces, and `PluginApiVersion.BASELINE` goes,
  with the warning for a plugin that declares it. A plugin built for 1.x is refused at start-up,
  whichever way it fails: its declared version, a missing `pluginApiVersion()` (an `AbstractMethodError`),
  or a linkage or service-loading error at any of these steps: when it is found, loaded, created or
  asked for its manifest. Every such message names
  the plugin, or its jar, and says to rebuild it for API 2.0.0, even if its version cannot be read.
  A plugin its settings switch off is not checked once its manifest has been read, but a failure
  before that refuses start-up, because its format id is not known until then. The text is `Start-up
  refused. Plugin <name or jar> does not work with plugin API 2.0.0: <cause>. Rebuild it for API
  2.0.0.` This text is used for a declared 1.x version, and for every linkage or service-loading
  error, because an older plugin can fail that way. A malformed or any other incompatible version, and any other
  plugin error, keeps its existing text. ADR 051's rule, its
  check and its lists carry on from 2.0.0. The 1.x lists are kept, unedited.
- **Order entry:**

| Change | What it is |
|--------|------------|
| `OeFixFormatPlugin.encodeMassCancelReportBody(...)` | Required of every dialect. There is no opt-in and no fallback of the platform's |
| `OeCapabilities.throttleExtension()` | A component of the record, as Feature 027's design has it |
| `OeThrottleExtension` and `OeFixFormatPlugin.throttleExtension()` | Decodes a `UserRequest` (BE), and encodes a `UserNotification` (CB) and a `UserResponse` (BF). `null` exactly when the capability is false. Where they disagree: `Start-up refused. Plugin <format id> says its throttle extension is <on\|off>, but it <does not provide one\|provides one>.` |
| `OeUserRequestView`, `OeUserNotificationView`, `OeUserResponseView`, `OeUserRequestSink`, `ThrottleDescription` | New types |
| `OeRequestProblem` and `problem()` on the new-order, replace, cancel and mass-cancel views | The one thing about a request that the dialect finds wrong, or `null`: its kind (`UNSUPPORTED_FIELD`, `UNSUPPORTED_VALUE`, `MISSING_FIELD`, `INVALID_VALUE`, `REPEATED_FIELD`), the field's name and tag, and the raw value where there is one. The dialect says what is wrong. The platform decides the answer and its text (Rule OEP-5) |
| `OeNewOrderView.hasThrottleInst()`, `throttleInst()` (a replace's view extends it) | Required |
| `OeOrdType`, `OeTimeInForce`, `OeSide` and `OeExecInst`, in place of `OeCodes`' numbers for them | New types, on every view that has those values, with the raw value beside each on requests |
| `OeMassCancelView.massCancelRequestType()` | One parsed result: missing, valid (with its value), or too long (with its raw value) |
| `OeExecReportView.side()` and its raw value | The order's side, or the request's on a report without order details |
| `OeExecReportView.orderType()` | Now the venue's internal type, so that each dialect writes its own code |
| `OeExecReportView.hasThrottleStatus()`, `throttleStatus()`, `hasThrottleInst()`, `throttleInst()` | Required |
| `OeMassCancelReportView.massActionReportId()` | Required |
| `OeRejectView.hasRefSeqNum()`, `refSeqNum()` | Required |

- **Market data:** only `pluginApiVersion()` changes. Its plugins are rebuilt for the new version.
- **The proxy.** `SafeOePluginProxy` implements every method, with no default to inherit, and wraps the
  extension with the same isolation. A failure to write `35=r` is handled as any encode failure is.
- **Moved together:** the version constant, the module's version, the root property, a new
  `2.0.0.signatures`, and every in-tree plugin, proxy and test plugin. The jar built against
  `market-api` 0.1.35 that `ExternalPluginSystemTest` loads becomes a test that it is refused. A new one,
  built at run time against `market-plugin-api` alone, is the one that loads.
- **What the user-message types carry.** A request: `UserRequestID`, `UserRequestType`, `Username`. A
  notification: `UserStatus`, `Text`. A response: `UserRequestID`, `Username`, `UserStatus` and
  `UserStatusText`, a field of its own and not `Text`. The last two take an optional
  `ThrottleDescription` (rate, interval, action, counted message types): none, and no
  `ThrottleParamsGrp` is written. Its free text goes in the message's own text field.

**The throttle extension (Rule CAP-3).** This task builds what the dialect must decode and encode,
with the types above. T-0376 built their use (Feature 027 Rules TX-1 to TX-8, and its design's
"Throttle Extension", "As built"). A `UserRequest` on a session without the extension is answered as
on any session, `35=j` with `380=3`.

**Messages outside the dialect.** RFQ is supported in SP2, in both directions *(user; amends OQ-3)*.
On a FIXT.1.1 session, every message written by a generated FIX 4.4 encoder (`f`, `h`, `y`, `d`, and
RFQ's `R`, `S`, `AI`, `AJ`, `AG` and `8`) is sent by `OeOutboundSender`: it encodes the message with a
stand-in header, takes the body after that header, adapts it, and frames it with the session's
`BeginString` and `1128=9`, taking the sequence number under the send lock
(`sendNextInSequence`). A session of a non-FIXT dialect goes to `SessionOutboundWriter.send` as
today, with the same bytes.
- **Every sender on an order-entry session goes through it:** the RFQ poller and refusals, the
  security status, kill switch and rate warnings, and instrument discovery (a mass cancel report is the
  dialect's). Drop
  copy does not: its session ids overlap order entry's (§6.1), and it stays FIX 4.4. A test fails on a
  new direct `SessionOutboundWriter.send` of an encoder in the order-entry senders.
- **What is adapted.** Compared with the SP2 dictionary, the RFQ messages' fields are allowed, and
  the fields of the `NoRelatedSym (146)` groups the venue writes (`R`, `AG`) are in its order: they
  change only in their framing. `35=y` is written for SP2: within an entry, the Instrument's fields
  with `MinPriceIncrement (969)` in their place, then `RoundLot (561)`, then `Currency (15)`. `35=d`
  leaves out `RoundLot`: SP2 has it only in a `NoMarketSegments` entry, which starts with
  `MarketID (1301)`, and the venue has no market id to send. It is optional there, and `35=y` has it.
  `MinPriceIncrement` goes with the Instrument. `y` is split into fragments by its SP2 size.
- **Size.** The scratch buffer is the session buffer's size, and a message too large for it returns
  `MESSAGE_TOO_LARGE`, as today. The size is checked before `sendNextInSequence`, which does not
  catch a frame too large for its buffer. These messages allocate today; order reports do not use this path,
  and still allocate nothing.
- **Inbound.** RFQ, `AF`, `e`, `x` and `c` are read by tag or by the generated FIX 4.4 decoders. Tests
  send each as SP2 allows it, with SP2-only fields between and inside the groups (`2376` within
  Parties, fields SP2 adds to the Instrument). A decoder that stops at one is replaced by a tag walk.
  The `1128` check (Rule NEG-4) already comes before any dispatch, so it covers all of them; an absent
  `1128` means the session's default, `9`.
- **`AF` with no `Symbol`** *(user, during the build)*. It asks for every open order of the client, but the
  generated decoder throws when asked the length of a field that is not there. So the venue logged an error, and the client
  got no answer, on FIX 4.4 too. It is now answered in both versions, with a report for each
  open order. This is the fourth exception to "FIX 4.4 order entry unaffected".
- **Whose orders** *(user, during the review)*. `AF` and mass cancels chose orders by the venue's session
  number (`530=7` by the CompID too). Numbers start again at 1 in each process, and
  saved orders keep theirs. So after a restart a mass cancel could cancel another participant's orders, and `AF`
  could show them. A test on a FIX 4.4 venue showed both. After a reconnect, `530=1` and `AF` also missed the
  participant's own earlier orders. An order that has its owner's CompID is now that participant's
  alone, and the number is used only for an order saved with none. This covers `AF` with and without
  a `Symbol`, both mass cancels, FIXP's too, and the orders that cancel-on-disconnect's
  reconnection gate counts. (Its cancel goes by the participant's permanent id, where there is one: ADR 023.)
  It is the fifth exception.
- **Whose order a cancel or replace names** *(user, during the review)*. `F` and `G` found an order by its
  `ClOrdID` across the whole venue, and neither the session layer nor matching checked its owner. A test
  on a real venue cancelled and changed another participant's orders. They now find only the
  participant's own, by the rule above. Another's gets `102=1`, `Unknown OrigClOrdID: <id>`, with
  nothing about the order, and a throttled `F` or `G` has none of its details.
- **A cancel's own `ClOrdID (11)`** *(user, during the review)* was never checked, and took the place of any
  other order's in the venue's index. So another participant could no longer cancel or replace its own
  live order by its `ClOrdID`. An `F` whose `ClOrdID` is another participant's order's is refused,
  after its symbol is checked and before anything changes: `102=6`, `Duplicate ClOrdID: <id>`. A
  participant may reuse its own, as before.
- **The `ClOrdID` an order had before its pending request** *(user, during the review)* could be used by anyone
  until matching answered, and a refusal then took it back: another participant's live order could no
  longer be found by it. It is now reserved until the answer. Another participant's `D`, `G` or `F`
  with it is a duplicate, as today, and its owner's answers do not change. A refusal gives it back, and
  a confirmation frees it. The reservation follows the pending request, so a replay and a spare have
  it. An order in the index lets go only of its own entry, a rename takes none that another
  participant's held order has, and a lookup checks the owner of the order it returns (a refusal
  changes the index on another thread). During a refusal, the refused request's own `ClOrdID` stays in the
  index where it is the order's. If it were let go and put back, another participant's replace could take it in
  between and then not be found by it. (The same one refused twice on one order is let go after the second,
  as before: #505.) After a replay of an older log on a restart, an order the venue
  still holds has the `ClOrdID` that another participant's cancel took, unless a later order has used it.
  Old data is not repaired beyond that, and nothing is promised for a spare. A resend is checked
  against used `ClOrdID`s alone.
- These hold on FIX 4.4, SP2 and FIXP, and are the sixth exception. Once an order's context is released
  (T-0271), its owner is not known, and its `ClOrdID` is answered and used as before. `ClOrdID`s on new orders
  and replaces are still unique across the venue.
- **A session registered as away at the daily reset** *(user, during the review)*, after a quick disconnect or
  a spare's takeover, was reset but not awaited. So its client's first Logon, at 1, started it afresh,
  and the reports made since the reset could not be resent. A test on a real engine reproduced it. It
  is now awaited, as a held session is, on FIX 4.4 and SP2. It is the seventh exception.

**Pegged orders are not taken on SP2 until #479** *(user)*. They need a rework of matching and the
risk checks, which is #479's, with SP2's peg fields. Matching, the risk checks, the command log, and
FIX 4.4 and FIXP pegs do not change here.
- **What is refused:** a `D` or `G` with `OrdType (40) = P`, or with any field of SP2's
  `PegInstructions` component: 211, 835 to 838, 840, 1094 and 1096 to 1099, whatever its value.
  - `1096` is `PegSecurityIDSource` there, so it is never read as a price. The codes of 1094 are not
    read at all: SP2's 3 is an opening peg, and the venue's is a last-trade peg.
  - The conformance test takes the component's fields from the reference dictionary and fails if
    the decoder's list is another.
- **How:** as any unsupported instruction (below).
- **A peg entered on FIX 4.4** can be open on SP2 only if its participant already had a saved SP2 session, or
  the move check does not apply. Its reports on
  SP2 carry none of the PegInstructions fields, 1096 among them: FIX 4.4's echo of 1094 writes a sell
  primary peg as 4, which is market in SP2. It can be cancelled as before. A replace with no peg
  field is taken as it is on FIX 4.4 today, until #479.

**Unsupported instructions** *(user)*. On `D` and `G`, a field the venue does not support is refused if
it could change how or when the order trades, whatever its value. Informational fields are ignored.
- **The list.** Every field SP2 has on `D` or `G`, at any depth, that the standard FIX 4.4 dictionary does
  not have on that message: 2,634 tags. Each is classified by its component, unless the tag is
  listed itself:

| Class | Components and fields |
|-------|-----------------------|
| Supported | `DisplayQty (1138)`, `ThrottleInst (1685)` (decoded; used since T-0376) |
| Refused, whole components | `TriggeringInstruction` (1100 to 1114, 1628), `PegInstructions`, `MatchingInstructions`, `ValueChecksGrp`, `DisclosureInstructionGrp`, `StrategyParametersGrp`, `TargetParties` (who may trade with it), `RateSource`, `TrdRegPublicationGrp` (waivers, and how the order is shown), `OrderAttributeGrp` (2594 has `HIDDEN`), `Stipulations` (SP2-only on `G`, below), and `DisplayInstruction` but for 1138 |
| Refused, fields of the message | 1805, 1803, 1804 (auctions), 1822 `MinQtyMethod`, 1089 `MatchIncrement`, 1090 `MaxPriceLevels`, 2676 `MaximumPriceDeviation`, 2362 and 2964 (self-match prevention), 1300 `MarketSegmentID`, 1092 `PriceProtectionScope`, 1740 to 1742 (negotiated and upfront price), 1629 and 1916 (exposure time), 1810 and 1811 (release), 2829 `DuplicateClOrdIDIndicator`, 797 `CopyMsgIndicator` (a copy must not become an order), 2704 `ExDestinationType` (can limit it to a systematic internaliser), 1080 and 1081 (can name an order or quote), 1806 `RefClOrdID` (can name another order), 2679 `OrderOwnershipIndicator` (a change of party) |
| Ignored, whole components | What is traded: `Instrument`, `UndInstrmtGrp`, `FinancingDetails`, `SpreadOrBenchmarkCurveData`. Who, and what happens after: `Parties`, `PreAllocGrp`, `CommissionData`, `CommissionDataGrp`, `TrdRegTimestamps` |
| Ignored, fields of the message | 2422, 1133, 2102, 1688, 2838, 2897, 2404, 2351, 2352, 1815, 1934, 1091, 1390, 2899, 2795, 1816, 1028 to 1032, 1724 to 1726, 2882 to 2884, 2525, 522, 2524 |

  `PegInstructions` also has fields FIX 4.4 has, and all of it is refused ("Pegged orders").
- **New values in a field both versions have** *(user)*. If SP2 adds a value that could change how or
  when an order trades, the field is refused whatever its value, those FIX 4.4 has included.
  `ExecInst`, `OrdType`, `Side` and `TimeInForce` have their own rules (above). 34 fields have values
  only SP2 lists:
  - **Read:** 423 `PriceType`, since T-0482: each value is converted or refused as §6.4 says; 854
    `QtyType`, since T-0483 (§6.5); 336 `TradingSessionID` and 625 `TradingSessionSubID` on `D` and `G`,
    since T-0485 (§6.6).
  - **Refused:** 388 `DiscretionInst`, 847 `TargetStrategy`, 452 `PartyRole`, 233 `StipulationType` and 529
    `OrderRestrictions`, and 836 with the pegs.
    - 452 *(user)*: roles 56, 57, 84 and 85 can limit who the order trades with, so any role is refused.
      #486 adds the support. RFQ messages keep their `Parties`.
    - 233: its new values limit the quantity traded or shown (`LEAVEQTY`, `MAXORDQTY`, `ORDRINCR`,
      `AVAILQTY`). On `D`, 232 and 234 without 233 are ignored.
    - 529 *(user)*: its new `F` is `Cross`, and the specification does not say whether the order must be crossed.
    - #67 (388) and #484 (847) add the support; #483 added 854's and #485 336's and 625's.
  - **Ignored:** 13, 22, 63, 77, 114, 121, 167, 201, 221, 377, 447, 528, 581, 582, 635, 660, 803, 865, 875
    and 919. They describe the order, its parties, the instrument or settlement, or are Booleans
    whose `Y` and `N` SP2 only lists. The venue still reads and checks 22, as on FIX 4.4. The client
    documents say that 63's terms (`B`, `C`) are not applied.
  - A field both versions have, and to which SP2 adds no value, is treated as on FIX 4.4.
- **The completeness test** works both lists, the tags and the new values, out from the two reference
  dictionaries. It fails on a tag or a field with no class, a class with no such tag, or a decoder
  that refuses other tags than these. It proves that nothing is missing, not that a class is right:
  each class's reason is recorded beside it, checked against the FIX specification, and the refused
  ones have tests by effect (an order that would have traded, or been shown, does not). It
  sends each refused tag, the counter of each refused group among them, and each ignored one.
- **How.** The dialect says which it does not take, through `problem()`: the first in the message. The
  platform's text for it is `Unsupported on FIX 5.0 SP2: <name> (<tag>)`, or, for a value of `ExecInst`, `OrdType`, `Side` or
  `TimeInForce`, `Unsupported on FIX 5.0 SP2: <name> (<tag>) value <v>`. The platform decides, and answers (Rule OEP-5):
  - **`D`:** before the instrument lookup, with nothing stored: an `ExecutionReport` with
    `OrdRejReason (103) = 11`, and the text.
  - **`G`:** a missing `OrigClOrdID` is still `35=j` with `380=5`. Then the order is looked up, changing
    nothing, and an unknown, closed, suspended or pending order, or an inexact value, is answered as
    today. For any other, the refusal comes once `replaceableOrder` has succeeded and before
    `replacementInstrument`, so before `beginRequest`, the exposure and every other change: an
    `OrderCancelReject` with `CxlRejReason (102) = 99`, the text, and the order's real `OrderID` and
    `OrdStatus (39)`.
  - The arrival throttle still comes first, as for any request. The FIX 4.4 dialect and FIXP always
    answer `null` for these, so they are as before, and a test checks it. (FIX 4.4's `q` is §6.3's.)

**Mass cancels** *(user)*. Ignoring a field that narrows a `35=q` would cancel orders the client meant to
keep. On SP2 a request with one that the venue does not use is refused and cancels nothing. So is one
whose `MassCancelRequestType (530)` is not 1 or 7.

| Field of `q` | On SP2 |
|--------------|--------|
| `Parties`, `TargetParties`, `MarketID (1301)`, `MarketSegmentID (1300)` | refused (SP2 only: #480) |
| `Side (54)`: "the side of the market for which orders are to be canceled" | refused (#488) |
| `TradingSessionID (336)`: "in which orders are to be canceled", and `TradingSessionSubID (625)` | refused (#488) |
| `UnderlyingInstrument`, any field | refused (#488) |
| `Symbol`, `SecurityID` and `SecurityIDSource` | type 1: used, as today. Type 7: refused (#488): the specification does not say that they do not narrow it |
| The other `Instrument` fields | type 1: ignored, because they describe the security the three above name. Type 7: refused (#488) |
| `ClOrdID`, 530 | used |
| `SecondaryClOrdID`, `TransactTime`, `Text`, `EncodedTextLen`, `EncodedText` | ignored: they do not choose orders |

The quotations are from the FIX specification's comments on the message, the same in 4.4 and SP2 (OnixS).
A test takes the message's fields from the dictionary, and fails if one is not in this table. The
platform answers what the view's `problem()` says:
- **When:** after the core's step 11, where the throttle takes its tokens, so that a refused request
  counts as an unsupported type does today. It is before any order is looked for.
- **A refused field or type:** a `35=r` with `MassCancelResponse (531) = 0`, the request's 530, and
  `MassCancelRejectReason (532)` 99 (other) for a field or 0 (not supported) for a type. If both apply,
  the field is answered. `Text (58)` is `Unsupported on FIX 5.0 SP2: <name> (<tag>)`, or
  `Unsupported on FIX 5.0 SP2: MassCancelRequestType (530) value <v>`.
- **530 missing or empty, or longer than one character,** comes before any refused field, because a `35=r`
  cannot be written without a valid 530. Missing or empty is a `35=j`, `BusinessRejectReason (380) = 5`,
  `Required field missing: MassCancelRequestType (530)`. Too long is a `35=j`, `380=0`,
  `Invalid MassCancelRequestType (530)`. Neither is ever shortened to a value.
- **The same when it is throttled.** The pre-scan keeps only 530's first character today, and the
  throttle's answer takes a missing one for 7. On SP2 both answers use the one parsed result. A
  throttled request whose 530 is missing or too long is a `35=j`, `380=4`, with the throttle's text.
  Its tokens and its place in the queue are as for any mass cancel.

#481 adds the types. FIX 4.4 and FIXP do not change, because their views' `problem()` is always `null`:
unsupported types there are #453's, and FIX 4.4's one-sided cancel is #487's.

**Switching it on.** Nothing uses the dialect until a `market.oe-fix.dialects` entry or the default
names it. It needs `OE_DIALECT_NEGOTIATION` for a mapping (and, until T-0513, session replication off). No
setting is added, and no default changes.

**Tests.** Besides unit tests of each rule above:
- **Conformance.** Each outbound message, of every shape the venue sends, is checked against the SP2
  dictionary: allowed and required fields, and names. Unlike `StandardFix44`, the check includes each
  group's first field and field order. Encoded by hand, an SP2 client's requests carry SP2-only fields.
- **Pegs.** Each refused field and `OrdType`, on `D` and `G`, with the order untouched after a refused
  `G`; an open FIX 4.4 peg's reports on an SP2 session, for each peg type, side, offset and cap.
- **Session keys,** on a real engine, library and archive, checking the bytes on the wire. The scratch
  program's checks become a test of the venue's own strategy: separate ids, numbers, archives and
  resends; a restart; offline sessions; lookups with and without a version; resets; 142, 143, 50 and 57
  never sent, and a Logon with 143 set to another version; a wrong CompID on a later message; a strategy
  that never throws.
- **The session store.** Each of `engine`, `archive` and `sequence-resets` alone with old data: start-up is
  refused before any directory, the archive or Artio is made, with this store unchanged and the exact
  text. Another format and an unreadable or cut-short marker, each with data (refused) and with none
  (replaced); empty directories; a `session-path` that does not exist; a stop after each step, a left
  temporary marker among them, and before the first Logon; a restart on a marked store. The same end-of-day marker after the store was emptied. `fixp` is kept, and its sessions go
  on. With no `session-path`, and with replication: no check and no marker.
- **The key setup.** With replication on and off: the engine and library have the same strategy, and only
  the expected dictionaries are registered. Order entry and drop copy together, with the same Artio session
  id: their versions, drop copy's key text as before, and the awaiting entries.
- **A mapping that cannot be used.** *(The replicated takeover, the rest of this paragraph up to "Without
  replication", was moved to #491 by the user during the review: it depends on resends after a
  takeover, which #491 fixes.)* With replication and FIX 4.4 as the default, a spare is restarted with an
  SP2 mapping for a participant with open orders, and takes over. Its Logon gets `UNSUPPORTED_DIALECT`.
  A later fill is kept in its FIX 4.4 session, and it gets the fill once the mapping is put right. Without
  replication: a FIX 4.2 dialect, and a FIXT.1.1 one with another ApplVerID. Each has its exact WARN and
  Logon refusal, the FIX 4.4 session is held, and the move check passes. A mapping and a default that
  name a dialect that is not loaded each stop start-up with today's exact text. A unit test covers the
  safeguard. Each default that is refused has its exact text, with and without replication.
- **Recovery order.** A restart with a rebuilt fill at 100 and an unreported RFQ trade at 200: a FIX 4.4
  order that passes only against 100 is accepted. In a separate test, an order fill is also
  unreported. RFQ's catch-up is held partway, then the price updates are. *(As built, accepted in the
  review: a venue is held while RFQ's catch-up takes a trade, with each of the three beans first. A unit
  test stops before each price update, and the test above checks the price band.)* With the outbound poller, the
  hook and the binder each created first, that fill is not reported until both are done. Without RFQ,
  with persistence and no `session-path`, and on a cold spare, the poller waits until the price updates
  are applied. In Topology A, in a role-driven process and without persistence, order events are read
  as today and do not wait for this `rebuilt()`. `SessionRecoverySystemTest` and `SessionContextRecoveryHookTest` take the catch-up's
  result from the first bean. `EventLogCatchUpReaderTest` expects `rebuilt()` to be false until the hook
  sets it, and the wiring test that the poller waits is kept. Where the first bean runs recovery, a connection before the port opens is refused. After it opens and before recovery is complete, a Logon is.
- **A moved participant.** To SP2 and back, with no open orders: each version's numbers, messages and
  resends are its own, and a report never goes to another version's session.
  - **With an open order,** each way: start-up is refused with the exact text. The exact ERROR is logged, with 20 order ids and with 21. One test has durable RFQ
    with an event not yet reported, and another a fill in the event log not yet reported. Each poller,
    and the order-entry and FIXP binders, are asked for first in turn, with position files that already exist. After the refusal no order-entry session is held, no
    order-entry port is bound, no order or RFQ report is sent, and **neither reported position has moved**. With the move undone, both reports arrive. With an overdue
    good-till-date order, no expiry reaches matching.
  - A final fill in the event log but not reported: refused, undone, reported, then moved.
  - These pass: a session in the current version as well, none in any version, an unmoved participant,
    only closed orders (one closed by the catch-up among them), and a participant now configured
    for FIXP with an old FIX 4.4 session, in the settings and then in JDBC, with the binder and then the
    hook asked for first. A FIX participant with open FIXP orders fails. Several
    participants are all named, as are those moved by a change of the default dialect with negotiation off.
  - **Moved back** with open orders, and a fill made before the first Logon: continuing gets it, `141=Y`
    does not, and a Logon at 1 does only if that version is awaiting its first Logon.
- **The daily reset** with sessions in two versions: logged on, held and neither. All start again at 1. A
  Logon in one version leaves the other's awaiting entry, across a restart. Moved, reset, moved back,
  then a fill made before the first Logon: a Logon at 1 gets it by resend, and one with `141=Y` does not.
- **Session replication** *(these tests went with session replication, T-0513)*. SP2 as the default stops start-up. A mapping to it is warned of, and the
  Logon refused with `UNSUPPORTED_DIALECT`, with the FIXT.1.1 dictionary not registered. Both the active
  and the spare have Artio's own key strategy. The existing replication and takeover tests pass unchanged.
- **Unsupported instructions.** The completeness test above. Each `ExecInst` value, alone and with
  others, both ways. Each `OrdType` with each `TimeInForce`, with market and limit orders on the open
  and the close. A refused `G` on a new, part-filled, suspended *(found by `AF`: it is not acknowledged until #496)*,
  pending, closed and unknown order, and
  with an inexact value: its 37, 39, 41 and 102, and the order unchanged. FIX 4.4 bytes unchanged.
- **Counterparties and quantities.** Each refused shared field. An order that names an unacceptable
  counterparty (452=57) does not trade with it, and one that limits its quantity (233) does not trade.
- **Sides.** On SP2, 5, 6, 7, `H` and a longer value refused on `D` and on `G`, with the order unchanged, and
  54 on each `35=8` reject as above (`35=9` has no 54). FIX 4.4's and FIXP's short sales as today. On SP2, after a saved SP2 session, a move back to FIX 4.4, a
  short sale and a move to SP2 again: its reports, a cancel, and replaces with 54=5 and 54=2. *(As built, an
  ordinary sell: no venue takes a short sale yet, T-0026, and one would be kept as a sell.)* A FIX 4.4 peg
  is tested in the same way. Every internal order type and `TimeInForce` as its report writes it.
- **Unreadable numbers.** Each number the dialect reads, with letters, spaces, two points, an exponent and
  a sign alone, before and after every other field, on `D` and `G`: the exact text, nothing stored or
  changed, and each field after it still read. With a missing field or an unsupported one anywhere in
  the message, that one is answered.
- **`OrderQty`** missing, empty, 0, `-1` and `0.0`, and `CashOrderQty` alone, on an instrument with and
  without a minimum quantity, on `D` and `G`.
- **Missing 40 or 54.** Each pair of a missing, an unsupported and an inexact field on `D`, and each of
  them with every order state on `G`.
- **The plugin API.** A plugin built for 1.0 and one for 1.1, of each kind, enabled and switched off,
  and failing at each stage: each refusal has the exact text, and a malformed and a newer version keep theirs. One for 2.0.0 loads. A capability and an extension that disagree, each way, with the exact text. A `35=r` that cannot be
  written.
- **Mass cancels.** Each refused field and type, and a missing or long 530, alone and with a refused
  field, with orders open on both sides: the answer, every order on both sides still open, and the
  throttle's tokens taken. A missing or long 530 at the arrival gate, at step 11, queued, released
  and expired. FIXP and
  FIX 4.4 as before.
- **Binding and drop copy.** With SP2 as the default dialect, and with the FIX 4.4 plugin switched off, a
  drop-copy `35=j` is in FIX 4.4. A mismatch on each bind path, with SP2 as the default: nothing is
  bound, and every send and decode path is refused. A connected session gets the exact Logout. A drop-copy session with the same
  id is not affected. A later matching Logon then works.
- **System tests,** in a fork group: `Fix50Sp2OrderEntrySystemTest` (a FIXT.1.1 client logs on, its
  reply has `1137=9`, and it enters, replaces, fills, cancels and mass-cancels orders; a wrong `1137` is
  refused with a `Logout`; a wrong `1128` gets `373=18`; a pegged order is refused; a FIX 4.4 session
  trades with it), an RFQ from request to fill between SP2 and FIX 4.4 firms
  in both roles, a `ResetSeqNumFlag=Y` logon, and a restart that moves a FIX 4.4
  participant with no open orders to SP2 and back, with the same CompID.

**Documents updated with the build:** a new ADR for the session key by version, its store marker and the limits
on replication and moves; ADR 036 (Amendment 3) and ADR 051 (2.0.0); ADR 045 and Feature 009, where
they describe the session store; ADR 020, ADR 048 and Feature 009's Rule P-20, for the two recovery beans
(RFQ's catch-up still comes before the last-trade updates and `rebuilt()`, and Logons open last);
this feature's requirements, and §6.1 where this section changes it (rule 3,
drop copy's replies, the source of 1137, and what it says waits for T-0182); Feature 025 (no pegs on
SP2 until #479); Feature 027's "Throttle Extension" (the interface's final names); `api-contracts.md`, with the new
`Logout` texts, the unsupported fields and values, the codes the dialect takes, and the mass cancel
refusals; the `market-session`, `market-plugin-api` and standalone-venue
documents; `CLAUDE.md`'s plugin API version; the settings document, where it describes
`market.oe-fix`, `market.persistence.session-path` and `market.session.replication.enabled` (no SP2 with
it until #491; turning it off uses the older numbers in `session-path` again, as today; the setting is removed by T-0513); the operator guide,
with the steps and limits above and when the port opens (also in `RELEASES.md`); and `RELEASES.md` Unreleased, with how to move a
participant to another version (close its orders and collect its old session's reports first), what
starting the session store empty loses, the limits on replication and short sales, and rebuilding
every plugin.

### 6.3 Mass cancels: which orders, and an answer to each (T-0487)

This replaces §6.2's "Mass cancels" where they differ: `Side`, the instrument on type 7, and what it says
of FIX 4.4 and FIXP. §6.2's statement that the FIX 4.4 dialect's `problem()` is always `null` now holds for
`D`, `F` and `G` only. Decisions marked *(user)* are on #487. The rules are MC-1 to MC-6.

**The filter.** A mass cancel takes the participant's own open orders (§6.2, "Whose orders"), recovered
ones included, that match **every** condition the request has. There is one filter, which #480 and #481
extend:

| Condition | From | Protocols |
|-----------|------|-----------|
| Instrument | `Symbol`, or `SecurityID` with `SecurityIDSource`, or both (RD-4). Type 1 needs it. Type 7 may have it *(user)* | FIX 4.4, SP2, FIXP |
| Side | `Side (54)`: 1 is buys, 2 is every sell, short sales included, because only buy or sell is saved *(user)*. Absent is both | FIX 4.4, SP2 |

An order's symbol is compared with the resolved instrument's, as type 1 does today. `35=r` counts the
orders that match under every `TotalAffectedOrders` semantics. Under `CONFIRMED` only those are waited
for. A request that matches none is accepted with `533=0`, at once. An accepted report has the resolved
`Symbol` when the request names a known instrument, on type 7 too.

**How FIX 4.4 reads `q`** *(user)*. Artio's on-the-fly parser stops at a malformed field, which hides those
after it, and the decoder keeps only 530's first character. So the FIX 4.4 dialect reads `q` with a walk
that goes to the message's end, shared with SP2's. It is told of each malformed field: one with no `=`
(an empty one included), or whose tag is not a positive number of at most 9 digits.
- **Any malformed field refuses the request.** The walk reads on, so that 530 is found wherever it is.
  SP2 still skips the field, as §6.2 says.
- **530 is kept whole.** Missing or empty, or longer than one character, it has SP2's answers.
- **Data fields are read by their length** *(user)*, with §6.2's rule, so an SOH in one is not the start of a
  malformed field, and its text is never read as fields. A wrong length hides nothing. The pairs are
  FIX 4.4's own, on `q` and in its header and trailer: 90/91, 212/213, 93/89, 348/349, 350/351, 354/355,
  362/363 and 364/365. SP2's other pairs are not data on FIX 4.4, where they could hide a field. A test
  takes them from the standard dictionary. This is `q`'s part of #498, for the decoder.
- **530's one character** is its byte, 0 to 255, on both versions, so a report has the byte that was sent. SP2
  decodes it as ASCII today, which changes a byte over 127.
- What FIX 4.4 does with a repeated field stays #499's: the last value is used. But a refused field or `Side`,
  or a 55, 48 or 22 that is empty or too long (below), refuses the request wherever it comes. So `54=5` and
  then `54=2` is refused, and so is a `Symbol` that is too long and then a valid one. `D`, `F` and `G` do not
  change.

**Refused fields, on FIX 4.4 as on SP2** *(user)*. Nothing is cancelled:

| Field of `q` | Problem |
|--------------|---------|
| `TradingSessionID (336)`, `TradingSessionSubID (625)` (#481: on `D` and `G` they are read since T-0485), any `UnderlyingInstrument` field, empty or not | `UNSUPPORTED_FIELD` |
| On type 7, the `Instrument` fields other than 55, 48 and 22, empty or not. On type 1 they are ignored, because they describe the security | `UNSUPPORTED_FIELD` |
| `Side` of one character other than 1 and 2, 5 and 6 (#493) included | `UNSUPPORTED_VALUE`, with the value |
| `Side` that is empty, or longer than one character | `INVALID_VALUE`, without the value |
| An empty 55, 48 or 22, on types 1 and 7. Taken as absent, it could remove the filter. The versions also read it differently on type 1 today | `INVALID_VALUE` |
| A 55, 48 or 22 over 64 characters, on types 1 and 7, whatever the setting below *(user)*. The decoders keep 64, so one cut short could name another instrument, whose orders would be cancelled | `INVALID_VALUE`, without the value |
| SP2 only: the four filters of #480, as before | `UNSUPPORTED_FIELD` |
| FIX 4.4 only: a malformed field | `MALFORMED_FIELD`, a new kind |

- These are the fields each version defines for `q`. Others, such as 1301 on FIX 4.4, are ignored as today,
  as they are on any message. MC-1 says so.
- The FIX 4.4 dialect has a list of its own. As for SP2, a test takes the message's fields from the
  **standard** dictionary (`market-test-support`, `fix/standard/FIX44.xml`), and fails if one is not in
  exactly one class. The session dictionary (`artio/FIX44.xml`) has no `UnderlyingInstrument` on `q`.
- SP2 also refuses a repeated 54.
- FIXP has none of these problems. An empty `char` array there is an absent field, by its schema.

**The order of the checks.** The first that applies is answered, and no order is looked for before the
last has passed. They are in the shared core, **after** the throttle's step 11, so a refused request
counts. Today a type 1 with no instrument is refused before it. A request that could not be decoded, or
whose view failed, is also given to the core, as a failure. It takes step 11, with its reject, queue and
drop actions, and is answered only if step 11 lets it through. So does one that is released from the
queue. **One exception, as today:** FIXP refuses
a request with no `ClOrdID` or no 530 (template 13, reason 5) before the core, and so before step 11.

1. **530's state,** whatever `problem()` says, so that no report is ever written without a valid type.
   Missing is a `35=j` with `380=5`. Too long is one with `380=0`. The texts are §6.2's. The venue does
   not check an application message's body against the FIX dictionary, so this is the only check.
   A repeated 530 on SP2 comes first, with its own `35=j`, as today.
2. **What the dialect finds** (`problem()`): on FIX 4.4 a malformed field, on SP2 a repeated one. Then the first
   refused field or `Side` in the order sent, then a 55, 48 or 22 that is empty or too long, then the type.
3. **A type other than 1 or 7.**
4. **A side that is not a buy or a sell,** when the dialect reports no problem. The platform refuses it,
   so that no plugin can widen a request by mistake.
5. **Type 1 with none of 55, 48 and 22.**
6. **An instrument that cannot be used,** on type 1, or on type 7 with any of the three. `SecurityIDSource`
   alone counts as naming one, and is refused, not ignored.

**The view is read during its callback,** throttled or not, because it is valid only then (`OeRequestSink`).
Read later, one that its plugin had cleared could have lost its side or instrument, and the request would cancel
too much. It is read in the order of the checks: the `ClOrdID`, the type and `problem()`, and then the side and
the instrument, but each only if the request is not refused by then. So a failure of a later one cannot change
the answer to a request that checks 1 to 4 refuse. Each is read once, and a text is copied before the next is
read, because a plugin may reuse one for all of them. FIXP reads its view in the same order. If `problem()`
itself throws, the view has failed, whatever 530's state: the platform cannot tell whether a repeated 530
should come first. An `Error` from a view is a failure like any other, and so what it had given is kept.

**The answers.** Except where check 1 gives a `35=j`, each is one `35=r` (template 12 on FIXP) with the
request's `ClOrdID` and 530. The fields and text are the same on all three protocols, but for the version
in a dialect's text:

| Case | 531 | 532 | `Text (58)` |
|------|-----|-----|-------------|
| Unsupported type | 0 | 0 | `Unsupported MassCancelRequestType (530) value <v>`. SP2 keeps its dialect's text |
| Refused field or value (check 2) | 0 | 99 | the problem's text (§6.2). For `MALFORMED_FIELD`, `Malformed field` |
| Side refused by the platform (check 4) | 0 | 99 | `Unsupported Side (54)` |
| Type 1 that names no instrument | 0 | 99 | `MassCancelRequestType (530) 1 requires Symbol (55) or SecurityID (48)` |
| **Badly named instrument:** 48 without 22, 22 without 48, or a source the venue does not take | 0 | 99 | RD-4's text |
| **Conflicting instrument** *(user)*: a pair that is another instrument's than the `Symbol`, known or not, or an unknown pair with a known `Symbol` | 0 | 1 | RD-4's text |
| **Unknown instrument:** an unknown `Symbol`, an unknown pair, or both | by the setting | | |
| ... with `REJECT`, the default *(user)* | 0 | 1 | RD-4's text |
| ... with `ACCEPT` *(user)* | 530 | | none. `533=0`, and the `Symbol` if one was sent |
| **Internal error** before anything is sent | 0 | 99 | `Internal error` |

- **`ACCEPT` is only for a request that names no instrument the venue knows** *(user)*. So a known `Symbol` is
  never reported with 0 orders affected while its orders are open. A conflict, a bad name and every
  other refusal are rejected with either setting.
- **532 is 0 only for an `UNSUPPORTED_VALUE` of 530.** Today every `UNSUPPORTED_VALUE` gets 0, and so would a
  `Side` value. A problem has no `35=r` only when its kind is `MISSING_FIELD`, `INVALID_VALUE` or
  `REPEATED_FIELD` **and** its tag is 530. Today any missing or invalid field would have none. A
  `MALFORMED_FIELD` always has tag 0 (the record's constructor refuses another), and so always has a `35=r`
  after check 1.
- **Every report fits.** A `Side` is never echoed beyond one character. The platform does the same for any
  plugin: a mass cancel's `UNSUPPORTED_VALUE` whose value is over 64 characters is answered with the text
  `Invalid <name> (<tag>)`. So is one with an SOH, which would add fields to the report. No other kind's text
  has the value.
  Otherwise a long value would make a report that cannot be encoded, and so no answer.
- **The `ClOrdID` of an answer** *(user)*, on FIX: throttled or not, a `35=r` or a `35=j` has the whole `ClOrdID`,
  up to 1,024 characters, and the first 1,024 of a longer one. A `35=r` has no tag 11 when the request had none
  *(user)*: before, a throttled one had `11=NONE`. The limit is the platform's, so it holds for any
  plugin and for the scan's. With the 64 of each other value, the longest report fits in 8 KiB. An answer that
  was not throttled had 64 before.
- **An internal error has at most one answer.** The venue attempts one, and never a second. The mass cancel
  no longer uses `rejectCancel`, which sends nothing for a request with no `OrigClOrdID`. Who answers
  depends on how far the request got:

  | Failure | What happens |
  |---------|--------------|
  | **Before a report is given to the sink, or a pending entry is registered:** decoding, a view, a check, finding the orders | Nothing is cancelled. The answer is the `35=r` above if 530 was read and is valid. If not, it is a `35=j` (template 13) with `380=0`, and the `ClOrdID` if it is known. On FIX, until the view gives its own, that is the scan's. What the view gave is kept for the answer, also when decoding then fails. But if its `problem()` is that 530 is missing, too long or repeated, the answer is the `35=j`, whatever type it gave |
  | **`CONFIRMED`, from registering up to the first dispatch:** registering, scheduling the timer, building the first cancel | Nothing is cancelled. The failure, the timer and confirmations (of separate cancels of the same orders) all have to claim the entry's `emitted` flag, so only one answers. If the failure gets it, it cancels the timer, removes what is **its own** (below), and answers as above. If another got it, the failure is only logged. Nothing is dispatched in either case, or if the timer could not be scheduled. Where no scheduler is set, there is no timer, as today |
  | **`CONFIRMED`, once the first dispatch has been tried** | Only the pending entry answers, when all have confirmed or at its timer. A cancel that cannot be built, or whose dispatch throws, is logged, is counted as failed, and does not stop those after it |
  | **`DISPATCHED` and `REQUESTED`, once the report has been given to the sink and not refused** | Logged, and not answered again. A cancel that cannot be built, or whose dispatch throws, is counted as failed and does not stop those after it |
  | **The sink itself fails** | Below. It is never answered with another report |

- **A pending entry is known by itself, not by its `ClOrdID`.** Each order id maps to its entry, and the
  entry holds its requester. The timer and confirmations are given the entry, and **nothing is kept by
  `ClOrdID`**. The entry is made before any of it is published, so a failure while registering can claim and
  remove it. When it ends, in any way, it removes only the order ids that are still its own. So a retry of
  a failed request, with the same `ClOrdID` and perhaps fewer orders, never counts the failed one's
  confirmations, and the failed one's late callbacks never answer for it.
- **Requests with the same `ClOrdID` no longer collide** (#447's first criterion). **What is left of #447** does
  not depend on the `ClOrdID`: if two pending requests cover the same order, its confirmation counts only for
  the later one. If the later one fails before its first dispatch, the order is not given back. Either
  way, the earlier one may report at its timer, with a low count and the text that says it may be
  incomplete. Today's code has the same limit.
- **A deferred report that fails is logged and cleaned up.** Whatever the sink does, the entry removes
  what is its own, the failure (an exception, or a result that says it was not sent or stored) is logged
  with the `ClOrdID` and session, and nothing is thrown into the
  timer or the poller. Today, if the sink throws, nothing is cleaned up. On the timer nothing is logged,
  and on the poller the rest of that event's work is skipped.
- **The sink on FIX** does not store. `ArtioSessionSink` catches its own exceptions and returns
  `ENCODE_FAILED`. The core catches none around the immediate call to a sink, so FIXP's get through. If a
  report cannot be encoded or sent, that is logged, and the cancels still go, as today (T-0182's
  `aFixReportThatCannotBeSentDoesNotStopTheMassCancel`). So the one attempt can fail. The rules above keep
  every report small enough to encode.
- **The sink on FIXP** stores. A refused request is accepted once its answer is stored.
  - **If the answer is not stored,** because the store fails or the report cannot be encoded, nothing is
    dispatched, and the request is **not** accepted. A failed store is handled as today. If encoding throws,
    the core lets the exception through, so the connection ends, as today. It is never only logged, because
    the request would then be accepted with no answer, and its resend dropped. One case is an instrument
    added while the venue runs, whose symbol is over FIXP's 16 characters.
  - **Once it is stored,** the request is accepted. A failure after that, of a dispatch included, is logged
    and does not throw, so a resend cannot add an answer.
  - **Acceptance goes by the request's own result, never by the session's `storeFailed` flag.** That flag
    is set by any report of the session, the poller's too, so today it can refuse a request whose own
    answer is stored, and its resend gets a second one. The flag still ends the connection.
    - **Not accepted:** the request's own immediate report returned `NOT_STORED`, or `r.failed()` is set, or an
      exception got through. The outcome that the core's `massCancel` and `rejectThrottled` return says only
      whether that report returned `NOT_STORED`. `rejectThrottled`'s also says whether it handled the type,
      as its boolean does today.
    - **Any other normal return from the core lets acceptance go on as today,** and the checks before the
      core are as today. That includes an answer through `r`
      (template 13, or a throttled `D`, `F` or `G`) that was stored, and a stop at step 11, whose reject, queue and
      drop actions then apply as today: a dropped request must not be marked refused, or its resend could be
      applied. It also includes a `CONFIRMED` request once its first dispatch has been tried, or once the timer
      or confirmations have claimed its `emitted` flag, even if nothing was dispatched.
    - A request released from the queue follows the same rule.
  - A deferred `CONFIRMED` report is made after its request was accepted. If it fails, it is as above.
- **A `35=j` on FIXP** needs `FixpRejectSink.rejectBusiness`, which is not overridden: the default would send
  an ExecutionReport (template 10). It writes template 13 with the request's number, template 4, the
  reason, the `ClOrdID` and the text. If that cannot be stored, `failed()` says so.

**When it is throttled,** on every path (arrival, step 11, queued, expired and logout), a FIX request is
answered from the **dialect's** view: its `ClOrdID`, its parsed 530 and its problem, copied together inside
the decode callback, where a view's failure is caught too. The acceptor's first scan is not used, except for its
`ClOrdID` until the view gives its own. If the view, or the decoding, fails after it gave its own, the answer is the `35=j` with that `ClOrdID`. An answer that is not throttled keeps the same
`ClOrdID`. The scan uses the parser that stops at a malformed field, so it can lose the `ClOrdID` or the type,
and it keeps one character. The core reports the type it is given, and makes up none, so one that is a NUL byte is
reported as sent. Missing, too
long, or repeated on SP2 is a `35=j` with `380=4`. Any other is the `35=r` of Feature 027, with the
request's own type. If the dialect cannot decode it, it is the `35=j`, with the `ClOrdID` its view gave, or else the scan's. FIXP does not change: a throttled
request with no 530 is still reported with type 7, which FIXP's request handler gives the core (Feature 042
§5.3).

**The setting** *(user)*: `market.session.mass-cancel.unknown-instrument`, `REJECT` (the default) or `ACCEPT`.
It is for the whole venue, is read at start-up, and is beside `total-affected-semantics`. Any other
value stops start-up, as for that enum. It changes only the "Unknown instrument" row.

**The plugin API is 3.0.0** (ADR 051; since T-0585 the API is numbered `0.1.n`, and this section's and the later sections' version numbers, 3.0.0 to 7.0.0, are history). Both changes are major. The 2.0.0 list is not edited, and 3.0.0 gets
its own. Every 2.x plugin must be rebuilt. No release had 2.0.0.
- **`OeMassCancelView.side()`,** with no default, is an `OeMassCancelSide`, parsed once as 530 is: `ABSENT`,
  `VALID` with its `OeSide`, or `INVALID`. Only a missing field is `ABSENT`. An empty or unknown value is
  `INVALID`, so it can never mean both sides. `OeSide.UNKNOWN`, which elsewhere also means absent, is
  never `VALID`: the type's constructor refuses it.
- **`OeRequestProblem.Kind.MALFORMED_FIELD`:** a field that cannot be read, so its name and tag are not known
  (an empty name, tag 0). Of the venue's dialects, only FIX 4.4's uses it, for `q`. If a plugin finds one on
  a `D`, `F` or `G`, it has the codes of `INVALID_VALUE`, and the text `Malformed field`.

**Allocation.** The dialects allocate nothing to decode a valid mass cancel that has one 530. Apart from that, the
platform's handling of one already allocates (texts and a descriptor during the callback, and then a list and a
report). The filter adds nothing
for each order, and new orders, cancels and replaces do not change.

**Tests.**
- **The filter,** with real messages through each dialect and through FIXP's view: each type, side (FIX) and
  instrument, alone and together, under the three semantics. Orders are open on both sides and on two
  instruments, current and recovered, beside another participant's. Each test checks every order that
  must stay open.
- **Reading FIX 4.4's `q`:** each kind of malformed field before and after each of 530, 54, 55, 48, 22, 336,
  625 and an `Underlying` field, and 530 missing, empty, `75`, `15` and the byte `0xE9`. SP2 is tested with the
  same messages, and skips the field.
- **Data fields on FIX 4.4's `q`:** each of the eight pairs, with an SOH, text that looks like a field, and
  text that looks malformed in its data: taken, and nothing in it is read. A length that is wrong, not
  just before its field, or another field's hides nothing after it. An SP2-only pair is not data.
- **The answers:** every row of the tables, on each protocol that can send it, with both values of the
  setting. Each checks that there is exactly one answer and nothing was cancelled. A request is counted
  before it is refused, except FIXP's above. Two problems at once get the first. A plugin's problem with
  54 and no 530 gets the `35=j`. A `Side`, and a plugin's value, over 8 KiB are answered on both versions.
- **Instruments:** each mix of a known, unknown, empty and absent `Symbol` with a known, unknown, conflicting,
  incomplete and absent pair, on types 1 and 7, with both settings.
- **Failures:** decoding, a view, registering, scheduling, building the first and a later cancel, and the
  sink before and after it stores, under each semantics. With each, the timer, confirmations of separate
  cancels of the same orders, and a FIXP resend run afterwards. Each checks how many answers there are
  (never two), what was dispatched, and on FIXP whether the request was accepted. Template 13's stored
  bytes, and a store that fails.
- **A failed request retried** with the same `ClOrdID` and a narrower side: an order only the failed one had
  is then confirmed, and the failed one's old timer and confirmation callbacks run. The retry's report
  waits for its own orders, and counts only those. Nothing of either is left afterwards.
- **A deferred report whose sink throws,** on the timer and on the poller: logged, all cleaned up, and the
  poller still finishes the event (`reported()` and the journal).
- **FIXP acceptance:** another report of the session fails to store after the answer is stored, after the
  first `CONFIRMED` dispatch, and after a throttled answer. The client then reconnects and resends, and
  gets no second answer. If the request's own answer is not stored, it is not accepted, and its
  resend is answered. Also: each step 11 action (with a reconnect and a resend after a drop), a released
  request, template 13 and a throttled `D`, `F` and `G` (each stored and not stored), and a first build that
  fails after the timer or a confirmation has claimed the entry, then a resend.
- **Two requests pending together** from different participants, with one `ClOrdID` and different orders, over
  FIX and FIXP: each gets its own report and count, also when one fails before its first dispatch.
- **Throttled:** 530 missing, too long, and after a malformed field, and 11 after one, on every path. A
  request that fails to decode, with one token left, and with the reject, queue and drop actions.
- **The fields:** each dialect against its standard dictionary. The FIX 4.4 input recording changes only for
  mass cancels, and each changed line is explained.
- **The setting:** its binding, its default and its catalog entry. The plugin API: a plugin for 2.0.0 refuses
  start-up, and one for 3.0.0 loads.
- **The shared test builder** (`ArtioOrderMassCancelRequestBuilder`) adds `54=1` to each request with no side
  today. It must leave 54 out, or every test and benchmark that uses it (`FixLane`, so
  `FixpVsFixBenchmark`, among them) would cancel only buys. A test checks its default message, and each
  caller is checked.
- **System tests,** in a fork group, over FIX 4.4, SP2 and FIXP: a one-sided cancel (FIX), type 7 with an
  instrument, the orders left open shown to be still open, and each case that had no answer. A FIX 4.4
  request with a malformed field and one with `530=75` cancel nothing. One venue has `ACCEPT`. A restart on
  a persistent topology covers recovered orders.

**Documents updated with the build:** `api-contracts.md` (its claim that the FIX dictionary refuses a missing
field included), ADR 051, an amendment to ADR 036, Feature 027 (the throttled answers), Feature 042
(§5.3's row on missing fields), `market-plugin-api.md`, `market-session.md`, the settings catalog, `CLAUDE.md`'s
plugin API version, and `RELEASES.md` "Unreleased", where #182's text about mass cancels and plugin API
2.0.0 also changes.

### 6.4 What an order's price means: `PriceType (423)` (T-0482)

Decisions marked *(user)* are the user's, recorded on #482. A FIX 4.4 or SP2 client says with
`PriceType (423)` what the prices on its `NewOrderSingle (35=D)` or `OrderCancelReplaceRequest (35=G)`
mean. Until #482 SP2 refused the field (§6.2) and FIX 4.4 ignored it, so a discount was taken for a price.

**The values.** Meanings from the FIX specification (OnixS FIX 4.4 and 5.0 SP2 dictionaries and glossary;
FIX Latest on Orchimate). Every value is supported or refused; none is ignored. The user chose the
whole table *(user)* on #482: supporting 1, 2, 4 and 5 and refusing every other value, 13 to 19 after
the specification was found silent on them; the reasons are the ones the user was given.

| Value | Meaning | Here | Why |
|-------|---------|------|-----|
| 1 | Percentage (percent of par, "dollar price") | supported on an instrument priced as a percentage of par | it is the venue's own price there |
| 2 | Per unit (per share or contract) | supported on an instrument priced per unit | it is the venue's own price there |
| 3 | Fixed amount (absolute value) | refused | a price for the whole order, which rarely divides onto the tick |
| 4 | Discount: percentage points below par | supported on percentage-of-par instruments: venue price = 100 − value | "the difference between 100 and the bond's percent-of-par price" (glossary): arithmetic only |
| 5 | Premium: percentage points over par | supported on percentage-of-par instruments: venue price = 100 + value | arithmetic only |
| 6 | Spread (basis points) | refused | needs a benchmark's yield (#362, #356) |
| 7, 8 | TED price, TED yield | refused | need a yield model (#362) |
| 9 | Yield | refused | needs a yield model (#362) |
| 10, 11 | Fixed and variable cabinet trade price | refused | cabinet trades close out listed options; the venue lists none |
| 12 | Price spread | refused | a multileg spread (#356) |
| 13 to 19 | Product ticks in halves to one-twenty-eighths | refused *(user)* | the specification does not say how `Price (44)` is written with them (a count of ticks, or points with the ticks as digits), and a wrong guess trades at the wrong price. A client sends the decimal percent of par instead (99-16 is 99.5; ADR 046) |
| 20, 21 | Normal and inverse rate representation | refused | FX rates; the venue lists no FX instrument |
| 22 | Basis points | refused | of what is not said: needs a benchmark (#362) |
| 23, 25 | Upfront points, percentage of notional | refused | credit default swap quoting; needs a pricing model |
| 24 | Interest rate | refused | the venue lists no instrument quoted as a rate |

An instrument's basis is its effective `price-basis` (Feature 041; T-0289). Value 2 on a percentage-of-par
instrument, and 1, 4 or 5 on a per-unit one, are refused: the client means something the
instrument's price is not. With no `PriceType`, prices are the instrument's own, as before.

**Where.** The gateway converts, in the platform, right after the instrument is resolved (§6.2's
refused fields and T-0288's inexact values first), before every other check. From there on the order
has only the venue's price: the pre-trade checks (tick, limits, price band, collar), the risk checks,
which therefore value the order by what it means, the matching command, the client block and the
book. So matching, the log and every stored format are unchanged, and nothing about the type is kept.
The plugin only reads the field (Rule DEC-2); what a value means for an instrument is the platform's
(Rule OEP-5). This replaces the note of 2026-12-02 on #482 that the value would be a field of the client
block: no reader after the gateway needs it. The cost: reports never echo the type (below), and a `G`
without 423 is read in the instrument's own basis, as FIX's replace restates the whole order. A throttled
order is held as its bytes (`ThrottleQueue`) and converted when it is released.

**Which prices.** `Price (44)` and `StopPx (99)` are both in the order's type, converted the same way.
A pegged order with 4 or 5 is refused: on a `D`, `OrdType=P` or any `PegPriceType (1094)`; on a
`G`, the same, or an order that is pegged now, whatever the `G` says (a `G` without `OrdType` takes the
order's own type, so the wire alone cannot tell), and the order is left unchanged. It is refused
because its offset is in ticks of the venue's price and its `PegLimitPrice (1096)` would be in the other
direction. With 1 or 2 it is as before. An order with no price (market, MOO, MOC) takes any supported value that fits its
instrument, and has nothing to convert.

**Discount and premium values.** A price of 0, sent so or empty (FIX 4.4 reads an empty price as 0), is
not converted: the venue holds 0 as no price, so the order is refused or taken as it would be without the
type, never priced at par (a discount of 0 is sent as type 1 and 100; found by Codex's review). The value must not be negative (a negative discount is a premium,
and the other type is the one to send). A discount that gives a price of zero or less is refused
(`Discount 120 gives a price of -20`). A premium whose price cannot be held is refused as too large
(T-0288). The converted price then meets the same checks as any other: a discount of 0.3 on a
1/32 tick is off the tick, and refused as such.

**Replaces.** A `35=G`'s 423 applies to that request's prices only, and a `35=G` without it has the
instrument's prices, whatever the order's earlier requests said: nothing of the type is kept. A refused
replace leaves the order as it was.

**Reports.** Every price on an `ExecutionReport`, a drop copy, a trade capture report and market data
is the venue's price in the instrument's basis, as today, and no report carries 423. So a client that
sent a discount of 0.5 sees `Price (44) = 99.5`. FIX 4.4 and SP2 report bytes do not change.

**Answers.**
- A refused value or a value that does not fit the instrument: on `35=D`, an `ExecutionReport` rejected
  with the new cause `UNSUPPORTED_PRICE_TYPE` (`OrdRejReason=11` by default, settable like every cause);
  on `35=G`, an `OrderCancelReject` with `CxlRejReason=99`. Texts: `Unsupported PriceType (423) value <v>`;
  `PriceType (423) <v> does not apply to <symbol>, priced <per unit | as a percentage of par>`;
  `PriceType (423) <v> is not supported on a pegged order`.
- A negative discount or premium, or a discount that leaves no price: `VALIDATION_FAILED`, with
  `PriceType (423) 4 needs a discount of 0 or more; send 5 for a premium` (5: `needs a premium of 0 or
  more; send 4 for a discount`), or `Discount <v> gives a price of <p>`. On a `G` every refusal of this
  section is an `OrderCancelReject` with `CxlRejReason=99` and the same text, and the order is unchanged.
- A value that is not one or two digits, an empty one included: refused in both dialects, never taken
  as absent. On SP2 it is the dialect's `INVALID_VALUE` problem; 423 is an exception to §6.2's rule that an
  empty field is missing, because a missing type would read the price in the instrument's basis. On FIX
  4.4 it is `UNSUPPORTED_PRICE_TYPE` with `Invalid PriceType (423)` and no value, so the answer always
  fits a report.
- A 423 that comes twice: on SP2 the dialect's `REPEATED_FIELD` problem, like every field it reads; on FIX
  4.4 `Invalid PriceType (423)` (cause `UNSUPPORTED_PRICE_TYPE`), because which one was meant cannot be
  known (found by the reviews). A one- or two-digit value outside the table is `Unsupported PriceType (423) value <v>`.

**The plugin API: 5.0.0** (ADR 051). `OeNewOrderView` and `OeCancelReplaceView` gain, without defaults,
`hasPriceType()`, `priceType()` (a new enum `OePriceType`: `PERCENTAGE`, `PER_UNIT`, `DISCOUNT`,
`PREMIUM`, `UNKNOWN` for any other value) and `rawPriceType()` (a `CharSequence`, the value as sent, like `rawExecInst()`). FIXP's views return
no type: its schema has none. Every plugin is rebuilt.

**FIX 4.4.** Takes 423 as SP2 does (the user's rule on #552: one task for both versions). A FIX 4.4
client that sends 423 today has it ignored; after #482 a value other than the instrument's own is
converted or refused. `RELEASES.md` says so.

**Not built here (filed if it matters):** RFQ quotes and requests with 423 (#362, #356); `MinPriceIncrement`
style publication of the basis (#294).

**Tests.** The conversion for every value on both bases, at the edges (0, a negative value, a price of 0,
one too large, off the tick). On `D` and `G`, in both dialects: each value alone and with each order type
(limit, market, stop, stop limit, pegged, LOO, LOC, MOO, MOC), time in force, and execution
instruction (AON, PDI, DNI, DNR, CINB, and S: a suspended discount order enters the book at the venue
price when released); a `G` with 4 and without
`OrdType` on a pegged order is refused and leaves it unchanged; the order trades at the
converted price and not at the value as sent; a refused `G` leaves the order unchanged; the risk check's
notional is the converted price's. An unreadable value on SP2. Reports carry the venue price and no 423.
FIX 4.4 bytes unchanged without 423. The SP2 conformance test with 423 no longer refused. A system test,
`PriceTypeSystemTest`, in a fork group: an SP2 and a FIX 4.4 client trade a percentage-of-par bond by
discount and by percentage, and are refused 9 and 17, and 1 on an equity.

**Documents updated with the build:** this feature's requirements (Rule PT-1), `api-contracts.md` (the
field on `D` and `G`, the texts), ADR 021's cause table, `reject-code-mapping.md` and `market-api.md`
(the new cause, appended at the end of `RejectCause`, since presets index causes by position; its
FIX-spec code is 11 and no preset changes it), `fix-conformance.md`, ADR 051 (5.0.0), `market-plugin-api.md`,
`CLAUDE.md`'s plugin API version, and `RELEASES.md` "Unreleased".

### 6.5 What an order's quantity counts: `QtyType (854)` (T-0483)

Decisions marked *(user)* are the user's, recorded on #483. A FIX 4.4 or SP2 client says with
`QtyType (854)` what the quantities on its `NewOrderSingle (35=D)` or `OrderCancelReplaceRequest (35=G)`
count. Until #483 SP2 refused the field (§6.2) and FIX 4.4 ignored it, so a quantity of units was taken
for one of contracts.

**What the venue's quantity counts.** Contracts: an order's notional is quantity × price ×
`contract-multiplier` (Feature 018 Rule NV-1, T-0289), so one contract is `contract-multiplier` units.
The multiplier is 1 by default, where a contract is one unit (a share, or one of face value on a
percentage-of-par instrument).

**The values.** Meanings from the FIX specification (`QtyType`: 0 units, "shares, par, currency";
1 contracts, with `ContractMultiplier (231)`; 2 units of measure per time unit, with `UnitOfMeasure (996)`
and `TimeUnit (997)`). The user chose the table *(user)* on #483. Every value is supported or refused;
none is ignored.

| Value | Meaning | Here | Why |
|-------|---------|------|-----|
| 0 | Units | supported where the instrument's effective `contract-multiplier` is 1; refused at a multiplier above 1 | at 1 a unit is a contract, so the quantity is the venue's own; above 1 it would have to be divided, and reports in contracts would not match what the client sent |
| 1 | Contracts | supported on every instrument | it is the venue's own quantity |
| | | | A FIX `int` may have leading zeros: `00` and `01` are 0 and 1 |
| 2 | Units of measure per time unit | refused | needs a unit of measure and a time unit (energy: MW per hour); the reference data has neither and the venue lists no such instrument. Adding them is not done *(user)* |
| any other | | refused | not a FIX value |

With no `QtyType`, quantities are contracts, as before. No reference data is added *(user)*.

**`ContractMultiplier (231)`.** FIX says a client that sends 1 states the size of its contract in
`ContractMultiplier (231)` (in the order's `Instrument` block). Until #483 both dialects dropped 231 on `D`
and `G`, so a client sending `854=1|231=50` on an instrument of multiplier 100 would have had each of its
contracts taken as 100 units, twice what it meant (found by the design review). From #483 both dialects
read 231 on `D` and `G`, and the platform refuses one that is not the instrument's effective
`contract-multiplier`, with or without 854: a contract of another size is another instrument. A 231 equal
to it is taken, written as an integer or with a fraction of zeros (`50`, `50.0`); a readable value with
another fraction, 0 or another integer cannot equal it and is refused as not matching. One that is not a
decimal number is unreadable (below).

**Where.** The gateway checks 854 and then 231, in the platform, right after the instrument is resolved
and its `PriceType (423)` read (§6.4) (so after §6.2's refused fields and T-0288's inexact values, as for
423), before every other check, and looks the multiplier up only when either field is present: on a `D` with the instrument it names, on a
`G` with the order's. A supported value changes nothing, so the pre-trade checks, the risk checks
(which value the order as contracts, and so by what it means), the matching command, the client block,
the book and every stored format are unchanged, and nothing about the type is kept. Restarts, replays of
the shard's log and takeovers therefore need nothing new. The multiplier is the effective one from the
same lookup as the notional checks (`NotionalBasis`, Feature 041); a later change of the multiplier does
not touch orders already taken, which hold contracts. The plugin only reads the field (Rule DEC-2); what a
value means for an instrument is the platform's (Rule OEP-5). A throttled order is held as its bytes and
checked when it is released.

**Which quantities.** `OrderQty (38)`, `DisplayQty (1138)` (`MaxFloor (111)` on FIX 4.4) and
`MinQty (110)` alike: one type applies to every quantity on the request. Lot sizes are in contracts and
unchanged. Every order type, time in force and execution instruction takes 0 (at multiplier 1) and 1:
the type changes no quantity, so no combination is refused for it.

**Replaces.** A `35=G`'s 854 applies to that request only. A `G` without it has contracts, whatever the
order's earlier requests said. A refused replace leaves the order as it was.

**Reports.** Every quantity on an `ExecutionReport`, a drop copy, a trade capture report and market data is
in contracts, as today, and no report carries 854. Where 0 is taken the numbers are the client's own.
FIX 4.4 and SP2 report bytes do not change.

**Answers.**
- A refused value or one that does not fit the instrument: on `35=D`, an `ExecutionReport` rejected with the
  new cause `UNSUPPORTED_QTY_TYPE` (`OrdRejReason=11` by default, settable like every cause, appended at the
  end of `RejectCause`); on `35=G`, an `OrderCancelReject` with `CxlRejReason=99` and the same text. Texts:
  `Unsupported QtyType (854) value <v>`; `QtyType (854) 0 does not apply to <symbol>, whose contract
  multiplier is <m>; send 1 and the quantity in contracts`; `ContractMultiplier (231) <v> does not match
  <symbol>'s contract multiplier <m>`.
- A value that is not one or two digits, an empty one included: refused in both dialects, never taken as
  absent. On SP2 it is the dialect's `INVALID_VALUE` problem; like 423, 854 is an exception to §6.2's rule
  that an empty field is missing. On FIX 4.4 it is `UNSUPPORTED_QTY_TYPE` with `Invalid QtyType (854)`.
- An 854 that comes twice: on SP2 the dialect's `REPEATED_FIELD` problem; on FIX 4.4 `Invalid QtyType (854)`.
- A 231 that is not a decimal number (digits, with at most one point between digits): a sign, an exponent,
  a lone, leading or trailing point, an empty value or more than 20 characters. On SP2 the dialect's `INVALID_VALUE` problem; on FIX
  4.4 `UNSUPPORTED_QTY_TYPE` with `Invalid ContractMultiplier (231)`. One that comes twice: on SP2
  `REPEATED_FIELD`; on FIX 4.4 `Invalid ContractMultiplier (231)`. A dialect keeps at most 20 characters of
  231, and one longer is refused as unreadable, never cut to another value.

**The plugin API: 6.0.0** (ADR 051). `OeNewOrderView` (and so `OeCancelReplaceView`) gains, without
defaults, `hasQtyType()`, `qtyType()` (a new enum `OeQtyType`: `UNITS`, `CONTRACTS`, `UNKNOWN` for any other
value, 2 included) and `rawQtyType()` (the value as sent), and `hasContractMultiplier()` and `rawContractMultiplier()`
(231 as sent; the platform reads the number, as what a multiplier means for an instrument is the
platform's). FIXP's views return neither: its schema has none.
Every plugin is rebuilt: one built for 5.x would leave the field unread, and a quantity of units would be
taken as contracts.

**FIX 4.4.** Takes 854 as SP2 does (the user's rule on #552). A FIX 4.4 client that sends 854 today has it
ignored; after #483 every value other than 1, and 0 at a multiplier above 1, is refused, an empty,
unreadable or repeated 854 included, and so is a 231 that is not the instrument's multiplier, which was
ignored too. `RELEASES.md` says so.

**Not built here:** 854 and 231 on `QuoteRequest (35=R)`, the one RFQ message that carries 854 (`Quote`
has none, and the venue has no `NewOrderMultileg`), are ignored as before: noted on #567, which refuses
the quote values the venue does not handle. Publishing the multiplier in `SecurityDefinition` (#294).

**Tests.** The check for every value at multiplier 1 and above, on both price bases. On `D` and `G`, in both
dialects: 0 and 1 alone and with each order type (limit, market, stop, stop limit, pegged, LOO, LOC, MOO, MOC),
time in force, and execution instruction, taken with the quantities as sent and the risk check's notional
unchanged; 0 at a multiplier above 1, 2, 9 and 12 refused on `D` and on `G`, the order unchanged after a refused `G`;
an unreadable and a repeated value in each dialect; 231 equal to the multiplier (`50`, `50.0`) taken, and
231 of another value, a fraction, 0, a negative and an unreadable one refused, with and without 854, on `D` and
`G` in each dialect. Reports carry no 854. FIX 4.4 bytes unchanged without
854. The SP2 conformance test with 854 no longer refused. A system test, `QtyTypeSystemTest`, in a fork
group: an SP2 and a FIX 4.4 client trade by units on a multiplier-1 instrument and by contracts on one with
a multiplier above 1, and are refused 0 there, 2 on any, and a 231 of another size.

**Documents updated with the build:** this feature's requirements (Rule QT-1), `api-contracts.md`, ADR 021's
cause table, `reject-code-mapping.md` and `market-api.md` (the new cause, FIX-spec code 11),
`fix-conformance.md`, ADR 051 (6.0.0), `market-plugin-api.md`, `CLAUDE.md`'s plugin API version, and
`RELEASES.md` "Unreleased".

### 6.6 Which trading sessions an order is for: `TradingSessionID (336)` and `TradingSessionSubID (625)` (T-0485)

Decisions marked *(user)* are the user's, recorded on #485 ("Map onto what exists"). A FIX 4.4 or SP2
client says which trading sessions its `NewOrderSingle (35=D)` or `OrderCancelReplaceRequest (35=G)` is for
with the `NoTradingSessions (386)` group: each entry a `TradingSessionID (336)` and a
`TradingSessionSubID (625)`. Until #485 SP2 refused 336 and 625 on `D` and `G` (§6.2) and FIX 4.4 ignored
them, so an order meant for the closing auction alone could trade all day.

**The venue's sessions.** One trading session a day, which market data already names `336=1` (DAY) on
`TradingSessionStatus (35=h)`. Its phases (Feature 016) are pre-open, the opening auction, continuous
trading, intraday auctions, pre-close, the closing auction and post-close. The extended-hours sessions of
#336 are not built.

**The values.** Meanings from the FIX specification. FIX 4.4 gives neither field a list of values (both are
`String`); SP2 gives the lists below. Every value is supported or refused; none is ignored. Both fields are
strings: a value is taken only as sent, so `01` is not `1`.

`TradingSessionID (336)`:

| Value | Meaning | Here | Why |
|-------|---------|------|-----|
| 1 | Day | supported | the venue's one session *(user)* |
| 2 to 7 | Half day, morning, afternoon, evening, after-hours, holiday | refused | the venue has no such session *(user)*; #336 may add after-hours |
| any other | | refused | the venue defines no other session |

`TradingSessionSubID (625)`:

| Value | Meaning | Here | Why |
|-------|---------|------|-----|
| 2 | Opening or opening auction | supported: the order trades as `TimeInForce (59)` at the opening (OPG) | the venue's OPG is an order for the opening auction alone *(user)* |
| 4 | Closing or closing auction | supported: the order trades as `TimeInForce (59)` at the close (CLO: `59=5` on FIX 4.4, `59=7` on SP2; #337) | the venue's CLO is an order for the closing auction alone *(user)* |
| 3 | Continuous | refused | a Day order also trades in the auctions, so taking 3 would let it trade where the client said it should not *(user)* |
| 1, 5 to 13 | Pre-trading, post-trading, the intraday, unscheduled, private, public and group auctions, quiescent, any auction, out of main session | refused | no order the venue has trades in that sub-session alone *(user)* |
| any other | | refused | the venue defines no other sub-session |

**The group** *(user)*. One entry at most: an order for several sessions is refused. A 625 without a 336
is taken: it is a sub-session of the venue's only session. Concretely:
- no 386, 336 or 625: nothing changes;
- `386=0` and no 336 or 625: nothing changes (an empty group);
- `386=1` and at most one 336 and at most one 625, at least one of them, in place: straight after the 386,
  the 336 first when both come, with no other field between (Codex's design review): checked as above;
- anything else is refused: 386 above 1, a 386 that is not a number, a 386 that comes twice, a second 336
  or 625 (a second entry), a 336 or 625 without a 386 or out of place (before the 386, after another field,
  or a 336 after the 625), and `386=1` with neither. 386 is a FIX `NumInGroup`,
  so leading zeros are allowed (`01` is 1), up to three characters: a 386 of more than three is refused.

**What a supported 625 does.** The request's `TimeInForce` is the one it states, or Day when it states none;
on a `G` without 59 it is the order's (as today, `replacementFixTif`). With 625=2 that `TimeInForce` must
be Day or OPG, and the order is taken as OPG; with 625=4 it must be Day or CLO, and the order is taken as
CLO. Any other `TimeInForce` (GTC, IOC, FOK, GTD, or the other auction's) is refused, since it would let
the order trade outside the auction or contradict it. So is 625=2 or 4 on a pegged order (`OrdType=P`, or a
limit with `PegPriceType (1094)`): what a peg does in an auction is not specified, and the same order with
`TimeInForce` 2 or 5 is #582's. From there the order is checked and handled exactly
as one sent with that `TimeInForce`: the order types OPG and CLO take (market and limit, becoming MOO, LOO,
MOC and LOC; the market-on-open and market-on-close `OrdType`s with their own auction only), the phases in which they are accepted (Feature 035),
the venue's catalog (an OPG or CLO switched off refuses the order), and the execution instructions. So no
order trades in a way its 625 does not allow, and no new combination rule is needed.

**Where.** The gateway checks the group in the platform, after §6.2's refused fields and T-0288's inexact
values, right after `QtyType (854)` (§6.5) on a `D` and after the replace's `QtyType` on a `G`, and then works out the
`TimeInForce` where the platform reads it today: `newOrderTif` on a `D`, `replacementFixTif` on a `G`. The
plugin only reads the fields (Rule DEC-2); what a value means is the platform's (Rule OEP-5). A throttled
order is held as its bytes and checked when it is released.

**Stored, reported, restarted.** Nothing new is stored. The order context, the matching command, the
client block, the book, snapshots and the shard's log carry the order's `TimeInForce`, OPG or CLO, as they
do for an order that sent it; restarts, replays of the shard's log and takeovers need nothing new, and no
stored format changes. Reports write that `TimeInForce`: an order sent with 625=2 and no 59 is reported with
`59=2`, and one sent with 625=4 with the dialect's at-the-close value (`59=5` on FIX 4.4, `59=7` on SP2), which
says how it trades. No report carries 336 or 625. The risk checks value the order as they
value an OPG or CLO order of the same price and quantity: a session changes no price or quantity.

**Replaces.** A `G`'s group applies to that request only: a `G` without one has the `TimeInForce` it
states, or the order's. A 625 on a `G` does what the same `TimeInForce` does on a `G` *(user, checkpoint 2)*,
and today a replace never makes an OPG or CLO order: the gateway derives the replacement's order type without
the auction (`deriveOrderType`), so the pre-trade check refuses OPG or CLO with a non-auction type
(`Incoherent OrdType/TIF combination`). So a `G` that leaves an order OPG or CLO is refused, whether it says
so with 59, with 625 or by stating neither on an OPG or CLO order; a `G` with `59=0` and no 625 makes an OPG
or CLO order a Day order, as today. Replacing an auction order is #581's. A refused replace leaves the order
as it was, and no replace makes an order trade outside its 625.

**Answers.** Each refusal: on `35=D`, an `ExecutionReport` rejected with the new cause
`UNSUPPORTED_TRADING_SESSION` (`OrdRejReason=11` by default, settable like every cause, appended at the end
of `RejectCause`); on `35=G`, an `OrderCancelReject` with `CxlRejReason=99` and the same text. Texts:
- `Unsupported TradingSessionID (336) value <v>; the venue's session is 1`;
- `Unsupported TradingSessionSubID (625) value <v>`;
- `TradingSessionSubID (625) <v> does not fit TimeInForce (59) <t>`, where `<t>` is the time in force's name
  (`Good Till Cancel`, `At the Close`, ...), as its value differs between the dialects (#337);
- `One trading session entry is supported: NoTradingSessions (386) 1 with one TradingSessionID (336)
  and TradingSessionSubID (625) at most`.

**A limit on FIX 4.4, kept by the user's decision (#583).** FIX 4.4 reads `D` and `G` with Artio's on-the-fly
parser, which stops at the first field it cannot read and does not honour data-field lengths. So a group
placed after an unreadable field (`59=Q`, `44=abc`, a field with no `=`) is lost, and the order is taken as if
it had none, as every later field is lost today (#446); and SOH-separated bytes inside `EncodedText (355)`
are read as fields. Reading `D` and `G` to their end, as the mass cancel is, refuses such orders and is
#583's (found by Codex's MR review; it changes 2,308 of `Fix44OeInputParityTest`'s recorded outcomes). SP2
reads with `FieldWalk`: a malformed or refused field between the group's fields puts them out of place.

The group's shape is refused by the platform in both dialects with that cause, not as a dialect problem:
a second entry is a valid FIX message the venue does not support, not a repeated field. A dialect keeps
at most 16 characters of 336 and of 625 and 4 of 386; a longer value is never cut to a supported one
(every supported value is one character), and a refusal quotes what was kept.

**The plugin API: 7.0.0** (ADR 051). `OeNewOrderView` (and so `OeCancelReplaceView`) gains, without
defaults: `noTradingSessionsCount()` (how many times 386 came), `rawNoTradingSessions()` (386 as sent),
`tradingSessionIdCount()` and `rawTradingSessionId()` (how many 336 came and the first as sent), and
`tradingSessionSubIdCount()` and `rawTradingSessionSubId()` (the same for 625), and `tradingSessionsInPlace()`
(whether every 336 and 625 came in place). The dialect reads the group flat and says only where its fields
came; whether that shape is taken is the platform's. FIXP's views return 0, empty and in place: its schema has
none of them. Every plugin is rebuilt: one built for 6.x would leave the group unread,
and an order for the closing auction would trade all day.

**FIX 4.4.** Takes the group as SP2 does (the user's rule on #552). A FIX 4.4 client that sends 336 or 625
on `D` or `G` today has them ignored; after #485 every value other than 336=1, 625=2 and 625=4 is refused,
and so is a group of another shape. `RELEASES.md` says so.

**Not built here:** 336 and 625 on `OrderMassCancelRequest (35=q)` stay refused on both versions (§6.3); a
mass cancel by trading session (`MassCancelRequestType` 6) is #481's. `TriggerTradingSessionID
(1113)` and `TriggerTradingSessionSubID (1114)` stay refused on SP2. The venue's admin `TradingSessionStatus`
names its session `DEFAULT`, not `1`: recorded on #485's issue (checkpoint 2) for a task of its own.

**Tests.** The check for every value of both tables and every group shape, the same counts and values in
place and out of place included, unit-tested in the platform. On `D`, through the translator on FIX 4.4 (the
check is the dialects' shared platform code; SP2 is covered by its decoder test and the system test): 336=1
alone, 625=2 and
625=4 with and without 336=1, each with Day, no 59, its own auction's TIF (taken), and GTC, IOC, FOK, GTD and
the other auction's TIF (refused); 625=2 and 4 with
market and limit (taken as MOO, LOO, MOC, LOC), with stop orders (refused, as OPG and CLO refuse them) and
with both forms of pegged order (refused); in continuous trading under the default entry policy `STRICT`, an
order with 625=4 refused as one with `TimeInForce` at the close is; the refused values and shapes. On `G`: 336=1
alone taken; the refused values and shapes refused as on `D`; and a `G` whose 625 maps to OPG or CLO, or that
leaves an OPG or CLO order so, refused as the same `G` with its 59 is (#581), the mapping itself tested in the
platform; a `G` with `59=0` taken as Day. The order unchanged after a
refused `G`. Reports carry `59` as taken and no 336 or 625. FIX 4.4 bytes unchanged
without the group. The SP2 conformance test with 336 and 625 read on `D` and `G` (in the group, each in one
place) and no longer refused there. A system test, `TradingSessionSystemTest`, in a fork group, under the
default entry policy (`STRICT`): an SP2 and a FIX 4.4 client send crossing limit orders with 625=4 in the
closing auction's collection, which do not trade there, are reported with the dialect's at-the-close value and
trade at the uncross; crossing limit orders with 625=2 in the opening auction's collection, which trade at its
uncross; an order with 625=4 refused in continuous trading; and are refused 336=2, 625=3 and two entries.

**Documents updated with the build:** this feature's requirements (Rule TS-1), `api-contracts.md`, ADR 021's
cause table, `reject-code-mapping.md` and `market-api.md` (the new cause, FIX-spec code 11),
`fix-conformance.md`, ADR 051 (7.0.0), `market-plugin-api.md`, `CLAUDE.md`'s plugin API version, and
`RELEASES.md` "Unreleased".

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
  built against; the venue loads it only if that version is its own (before the API's 1.0, `0.1.n`
  and no other version: T-0585).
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
- Outbound encode + frame: several sending threads, possibly at once; encode/frame buffers of each thread. A
  plugin's encode methods are thread-safe.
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
- **OQ-3** (*RFQ settled for FIX 5.0 SP2 by T-0182, §6.2: supported, outside the SPI*) — drop-copy / RFQ FIX messages (`35=R/S/Z/AJ`, `35=AE`) are out of
  F-040's initial scope (order entry `35=D/F/G/q` + reports only); open a
  follow-up if a dialect needs them pluggable.
