# Feature 042 — Binary Order Entry (FIXP + SBE): Design

> Rules in [requirements.md](requirements.md). Decision in
> [ADR 050](../../system/decisions/050-binary-order-entry-fixp.md). Java design in
> [tech-design/features/042-binary-order-entry.md](../../../tech-design/features/042-binary-order-entry.md).

## 1. Summary

```mermaid
flowchart LR
    C[FIXP/SBE client] -- SOFH + SBE --> BA[Binary acceptor<br/>FIXP session layer]
    F[FIX 4.4 client] -- tag-value --> FA[FIX acceptor<br/>Artio]
    BA -- order-entry views --> CORE[Order-entry core<br/>validation, order contexts,<br/>command building, dispatch]
    FA -- order-entry views --> CORE
    CORE -- commands --> M[Sequencer and matching]
    M -- event journal --> P[Outbound poller<br/>report building]
    P -- report views --> BS[Binary session sink]
    P -- report views --> FS[FIX session sink]
    BS --> C
    FS --> F
```

Three parts:

1. **A FIXP session layer** owned by the venue (ADR 050): SOFH framing, the Negotiate/Establish
   state machine, Idempotent inbound and Recoverable outbound flows, keepalive, retransmission from a
   per-session message store, termination.
2. **An SBE application codec**: the venue's order-entry schema, whose decoders present the
   protocol-neutral order-entry request views of Feature 040 and whose encoders write from its report
   views.
3. **Two seams in the shared order-entry path**, so that a second protocol plugs in below its wire
   code: a request entry that takes views rather than FIX bytes, and a session sink that the outbound
   poller routes reports to, whichever protocol the session speaks.

Everything from the views down is the FIX path's own code, unchanged in behaviour. That is how
"semantically equal" is achieved by construction rather than by a second implementation kept in
step (APP-2, APP-3).

**Scope.** Feature 042 carries order entry: new, cancel, replace, mass cancel and their reports.
The FIX order-entry session's other services are not on the binary path (§12, question 4):
SecurityStatus requests and broadcasts (35=e, 35=f), order mass status (35=AF), SecurityList and
SecurityDefinition (35=x, 35=c), RFQ, drop copy.

## 2. Wire format

- **Framing (FXS-2).** Simple Open Framing Header: `uint32 messageLength` (including the header) and
  `uint16 encodingType` = `0xEB50` (SBE 1.0 little-endian), both big-endian, so the encoding type's
  bytes on the wire are `EB 50`. Then the SBE message header (`blockLength`, `templateId`,
  `schemaId`, `version`, all `uint16` little-endian) and body.
- **Two schemas on one connection.** Session messages use the FIXP SBE binding's published schema,
  its schema id, template ids and enumerations taken from the FIX Trading Community's published file
  (FIXP 1.1, schema id 2748, version 0; T-0432 keeps the file unchanged and checks it against the
  published one). Application messages use the venue's schema (§5), a different
  schema id. The schema id in each SBE header says which; nothing else is used to tell them apart.
- **Maximum frame** is a setting (default 4 KiB; the largest application message is under 400
  bytes).

## 3. Session layer

### 3.1 States

```mermaid
stateDiagram-v2
    [*] --> Connected
    Connected --> Negotiated : Negotiate accepted
    Connected --> Established : Establish for a session negotiated before
    Connected --> [*] : anything else, Terminate
    Negotiated --> Established : Establish accepted
    Negotiated --> [*] : EstablishmentReject or timeout
    Established --> Established : application messages, Sequence, RetransmitRequest
    Established --> Finishing : FinishedSending either side
    Finishing --> [*] : FinishedReceiving both sides, Terminate
    Established --> Disconnected : connection lost, Terminate, keepalive lapsed
    Disconnected --> Established : Establish on a new connection, same session id
    Disconnected --> [*] : Negotiate of a new session id ends it
```

A **FIXP session** (one session id) outlives connections: a connection is one transport attachment.
A **configured session** (a member of the venue's session configuration) has at most one FIXP
session at a time and at most one connection (FXS-5, FXS-8). The configured session is what the
rest of the venue knows (firm, participant, rate limits, cancel on disconnect, order contexts); the
FIXP session id only scopes sequence numbers and retention.

**Superseding a FIXP session (FXS-5, FXS-8).** A Negotiate for a configured session with a
connection established is refused (NegotiationReject, unspecified, "session established"); the
connection is not disturbed. With no connection, a Negotiate with a new session id supersedes the
old FIXP session:

- every report the old session stored and never wrote to a connection becomes the first messages of
  the new one (renumbered from 1), so nothing the venue holds is dropped (ADR 045);
- reports the old session wrote to a connection are not carried over: by renegotiating, the client
  gives up retransmission of the old session, as a FIX client gives up resends by resetting its
  numbers;
- the old session id joins the configured session's **used ids**, kept with its state and cleared at
  the end-of-day cut, so a used id is refused (duplicate id) within the trading day, restart
  included.

### 3.2 Negotiate and Establish

- **Credentials** (FXS-4) are a UTF-8 string `<client-comp-id>[:<password>]`, where
  `<client-comp-id>` is the configured session's client CompID (the FIX session's TargetCompID as the
  venue sees it, the key the session registry, the pending cancel-all and the rate limits use). They
  go through the same authenticator and failure throttle as a FIX Logon's 554 (FXS-7), with the same
  lockout. The FIX path's current gap (no password is ever registered, so any configured name
  passes) is shared, not widened; it is the FIX path's to close.
- **Flows.** Client Idempotent, venue Recoverable (the iLink 3 arrangement). A client asking for
  Recoverable or Unsequenced gets NegotiationReject (flow type not supported).
- **Timestamps** are nanoseconds since the epoch. A Negotiate or Establish more than the configured
  skew from the venue clock is refused (unspecified, "Timestamp out of window").
- **Logon gates** (FXS-7) are the FIX Logon gates, called with the configured session. FIX ends the
  Logon without a text; FIXP gives the code and text below.

  | Gate | EstablishmentReject code | Text |
  |------|--------------------------|------|
  | venue recovering | Unspecified | `Venue recovering` |
  | overdue GTD expiry pending | Unspecified | `Venue recovering` |
  | venue quiescing | Unspecified | `Venue not accepting sessions` |
  | cancel-all from the last disconnect pending | Unspecified | `Cancel on disconnect pending` |
  | authentication failure | Credentials | `Authentication failed` |
  | authentication lockout | Credentials | `Too many authentication failures` |

  The RFQ-withdrawal gate cannot arise (no RFQ role, SET-4).
- **Keepalive** (FXS-6) between `keepalive.min` and `keepalive.max`, else refused
  (KeepaliveInterval).
- **Establish's NextSeqNo** is the client's next number, compared with `nextExpected`, which is
  `highestAccepted + 1` whenever a connection starts (§3.3). Above it is a gap (NotApplied, then
  continue from it, SEQ-2). At or below it is accepted: the client is rewinding to resend, and the
  messages up to `highestAccepted` are dropped as duplicates (SEQ-3).

### 3.3 Inbound sequencing (Idempotent)

Per session the venue keeps `nextExpected` and `highestAccepted`. Each application message takes
`nextExpected` as its number and advances it (SEQ-1). A message is **accepted** when it is applied,
rejected, or queued by the throttle.

| Arrival | Action |
|---------|--------|
| number == nextExpected | accept; highestAccepted = number |
| number > nextExpected (after a Sequence or an Establish) | NotApplied(nextExpected, gap); continue from number |
| number ≤ highestAccepted | drop silently (a resend of a message already accepted) |

- **NotApplied** is an application message of the session schema that consumes a number in the
  venue's Recoverable flow, as the published schema describes it (the user's decision of
  2026-11-18, T-0442): it is stored and numbered as a report is, written in order with the reports
  and retransmitted (without `possRetrans`, which only the venue's own schema carries). A FIXP
  session superseded with a NotApplied unwritten does not carry it over: it answers the old
  session's numbers.
- **NotApplied** numbers are lost under those numbers: once a later message is accepted they are at
  or below `highestAccepted`. The client resends their content under new numbers (SEQ-2).
- **Queued messages (THR-2).** A message the throttle queues is accepted but not applied. If the
  connection ends with messages still queued, the queue is discarded (as on FIX, RL-17),
  `highestAccepted` falls back to just below the oldest number discarded, and `nextExpected` is set
  to `highestAccepted + 1`, so the client's resends of the discarded messages are taken, not dropped,
  and an Establish that skips them is a gap (NotApplied for them). The queue holds each message's
  FIXP number, for the RefSeqNum of a later reject. The connection ends, for the queue, when it
  begins to end (a Terminate written or received): a queued message released or expiring before the
  socket is closed is discarded as at the close, and a message refused as the throttle ends the
  session (THR-2's disconnect) is not accepted either, whatever its template. A queued head that
  expires counts with the numbers rejected behind it up to the next one still queued.
- **Persistence.** The persisted `highestAccepted` never includes numbers that are only queued: it is
  written to the session's store after the message's command is dispatched (or its reject written).
  The queued numbers are kept beside it in memory, and the duplicate check takes the larger. While
  messages are queued, no order-entry message is applied (each one arriving joins the queue or is
  rejected or dropped behind it), so what is persisted stays below the oldest queued number even
  after a later one is rejected; a resend of such a rejected number, after a discard or a restart,
  is taken again, which applies nothing twice.
  What the venue promises across a crash is in §3.6.

### 3.4 Outbound sequencing, the store and the connection cursor (Recoverable)

**The store is the only source of the bytes a connection sends.** The outbound poller never writes
to a socket:

1. A report (from the outbound poller) or a session-layer application message (a reject from the
   inbound thread) is numbered with the session's next outbound number and appended to the session's
   store, under the session's lock. The lock is held for that one append.
2. The connection has a **cursor**, the next number it has written. The acceptor (§7) writes from
   the store at the cursor to the socket, without blocking, as far as the socket takes it, and
   advances the cursor. Messages are written in number order, every number once, so the client's
   implicit numbering is always right: a connection never skips a number; it falls behind.
3. **Backlog** is the bytes stored and not yet written. A connection whose backlog exceeds the
   slow-consumer bytes for the slow-consumer time is ended (Terminate, then close), as Artio ends a
   slow FIX client (ADR 045); what it did not write stays in the store.

- **Offline (RTX-4).** With no connection, reports are still numbered and stored: the binary
  counterpart of the FIX path's offline session (ADR 045). Nothing waits on the client, nothing is
  dropped while it is retained.
- **Establish.** EstablishmentAck gives the venue's next outbound number; the cursor starts there.
  Everything before it that the client lacks is recovered by retransmission (§3.6).
- **Retransmission (RTX-2, RTX-3).** On RetransmitRequest the connection's live cursor pauses. The
  acceptor sends Retransmission (from, count), then the stored messages `from .. from+count−1`, over
  as many duty cycles as the socket needs. Then it sends a **Sequence** with the live cursor's number,
  so the client's implicit numbering resumes at the right number, and the live cursor resumes. Live
  reports produced meanwhile are stored and wait for the live cursor. A second RetransmitRequest
  during one is refused (RetransmitReject, request in progress).
- **Sequence before any discontinuity.** The only discontinuity in what a connection writes is the
  end of a retransmission; nothing else skips or repeats numbers. No keepalive Sequence is written
  while a retransmission is in progress (it would carry the live number inside the retransmitted
  run).
- **Retention.** Each session's store keeps messages up to a count and a byte limit. A message is
  evicted oldest first. One evicted before any connection wrote it is a report the client never got:
  the venue logs a WARN (session, number, ExecID) and counts it. A request for an evicted message
  gets RetransmitReject (out of range). Topology A's in-memory store has its own, smaller byte limit
  (ADR 044's bounded memory).
- **Store kinds.** Topology A keeps it in memory; B and C keep it in a memory-mapped file under the
  session persistence path (RTX-6).

### 3.5 Keepalive, termination and the end of day

- **Keepalive** (FXS-10). Sequence after one interval with nothing sent; Terminate after two of the
  client's intervals with nothing heard.
- **Termination codes.** The venue uses only the standard schema's codes: Finished for a graceful
  close, ReRequestOutOfBounds and ReRequestInProgress where the standard names them, and
  UnspecifiedError for everything else, with the case in the Reason text (`Not negotiated`, `Not
  established`, `Keepalive lapsed`, `Decoding error: <what>`, `Slow consumer`, `Store write failed`,
  `Rate limit exceeded`).
- **Graceful (FXS-9).** The client's FinishedSending carries its LastSeqNo. A gap (LastSeqNo beyond
  the venue's last accepted) gets NotApplied first. The venue then applies what it has (it waits for the
  throttle's queue to be applied or rejected, at most the queue's wait), writes
  every stored report up to its last number (the NotApplied among them, §3.3), then answers
  FinishedReceiving and sends its own FinishedSending with that number; the client's FinishedReceiving ends it with Terminate (Finished).
  Reports produced after the venue's FinishedSending (fills, cancel-on-disconnect cancels) are
  stored for the session's next connection.
- A connection lost during the exchange is a disconnect (cancel on disconnect applies).
- **End of day.** A FIXP session is not reset at the end-of-day cut: its numbering continues, and only
  messages already written to a connection are eligible to be cut from retention. The client
  renegotiates when it chooses (§3.1). The cut clears the used session ids.

### 3.6 Recovery

**After a reconnect (RTX-5)**, exactly once in both directions:

1. The client reconnects and sends Establish with its session id and next number.
2. The venue answers EstablishmentAck with its next outbound number.
3. The client compares that with the last number it received and sends RetransmitRequest for the gap.
4. The client resends any requests it is unsure of, from the first it did not see answered; the
   venue drops those at or below `highestAccepted` (SEQ-3), so none is applied twice, and takes
   those discarded from the throttle queue (§3.3).

**Across a venue restart (RTX-6)** in Topologies B and C, the session ids, both directions' numbers
and the store survive, and:

- **Outbound, exactly once.** Each shard has its own event journal (ADR 045), so the store's header
  records, per shard, the journal position of the last event stored from it. On restart the outbound
  poller's catch-up may route events again; the FIXP sink skips an event at or below its own shard's
  position, so no report is stored twice under two numbers. Every message the sink stores from a
  journal event (report, cancel reject, mass cancel report) carries its shard and position; one the
  session layer produces itself (a reject from validation, a mass cancel report sent before dispatch)
  is not from the journal and is not replayed by the catch-up.
- **Inbound, as on FIX.** Dispatch puts a command on the sequencer's inbound queue; the sequencer
  logs it later (ADR 010; the cluster's ingress in Topology C). `highestAccepted` is written after
  dispatch (§3.3), so a request still on that queue at a crash is lost with its number counted as
  accepted: its resend under the same number is dropped (SEQ-3). FIX has the same window, its engine
  having persisted the inbound number. The client learns it from its own state after
  retransmission: no report for the request. It resends the content under a new number; if the
  request was in fact logged, the order-level duplicate checks (duplicate ClOrdID, unknown
  OrigClOrdID) refuse the resend as on FIX, and otherwise it is applied once. Tying `highestAccepted`
  to the sequencer's logged position would close the window for FIXP alone; not in F-042.

### 3.7 Refusals and their texts

Beyond the logon gates (§3.2) and the termination texts (§3.5), the venue answers with these
(T-0442). A refusal of a Negotiate or Establish closes the connection, apart from one on a connection
already established, which is refused and left as it was (FXS-8).

| Message | Case | Code | Text |
|---------|------|------|------|
| Negotiate, Establish | the credentials name no configured FIXP session, or none | Credentials | `Authentication failed` |
| Negotiate, Establish | the password is wrong / the CompID is locked out | Credentials | `Authentication failed` / `Too many authentication failures` |
| Negotiate, Establish | timestamp outside the skew | Unspecified | `Timestamp out of window` |
| Negotiate | client flow not Idempotent | FlowTypeNotSupported | `Flow type not supported` |
| Negotiate | a connection is attached to the configured session (negotiated or established on it) | Unspecified | `Session established` |
| Negotiate | a second Negotiate on a negotiated connection | Unspecified | `Already negotiated` |
| Negotiate | the id used before in the trading day, or that of a store kept after a stop inside a supersession | DuplicateId | `Duplicate session id` |
| Negotiate | the trading day's 1,024 ids used | Unspecified | `Session ids exhausted` |
| Establish | no FIXP session negotiated, another id, or finalized | Unnegotiated | `Session not negotiated` |
| Establish | established, on this connection or another | AlreadyEstablished | `Session established` |
| Establish | keepalive outside the bounds | KeepaliveInterval | `Keepalive interval out of bounds` |
| Establish | credentials of another session than the one negotiated on the connection | Credentials | `Authentication failed` |
| RetransmitRequest | another session id | InvalidSession | `Unknown session id` |
| RetransmitRequest | one in progress / count over the limit | RequestLimitExceeded | `Request in progress` / `Count over the limit` |
| RetransmitRequest | empty, from 0, or beyond the last number sent | OutOfRange | `Beyond the last number sent` |
| RetransmitRequest | below the first retained | OutOfRange | `Not retained` |

A message evicted while its retransmission is under way ends the connection (Terminate,
ReRequestOutOfBounds, `Not retained`); one evicted before the live cursor wrote it ends it as a slow
consumer. A reject answering an inbound frame is written when that frame is read, so it can precede
an application message stored in the same duty cycle; neither interrupts the other. On a client's
FinishedSending the venue writes what it has stored (a gap's NotApplied among it), then
FinishedReceiving and its own FinishedSending together, numbered with the last message stored when
it reaches the store's end (reports stored while the backlog drains are included). The client's
FinishedReceiving finalizes the FIXP session only once the venue's FinishedSending has gone to the
socket. A Terminate before Establish is answered with Terminate (Finished) too. An application
frame whose block is longer than its body, or a Terminate whose Reason overruns the frame, is a
decoding error (`truncated message`); the application frame takes no number. An Establish whose
gap NotApplied cannot count is refused so before any EstablishmentAck. An application message after the client's
FinishedSending ends the session with `Not established` (APP-6); an UnsequencedHeartbeat before
Establish is refused as any other first message (FXS-3). A message is written, for retention, the
end-of-day cut and supersession, once its last byte has gone to the socket, live or retransmitted,
each message on its own: one written past a gap (a retransmission of part of the offline range, or
live traffic after it) leaves the gap unwritten, so a supersession carries the gap's reports and an
eviction counts them. The last number sent, for a RetransmitRequest's range, is the one before
EstablishmentAck's or the highest live message whose last byte has gone, whichever is higher. A
slow consumer's Terminate is written as the socket allows, within the close linger.
While a client reads too slowly for the venue's send buffer, the venue stops handling its frames
and the keepalive lapse is not applied; a hold that lasts the slow-consumer time ends the
connection (`Slow consumer`), as does a backlog over the slow-consumer bytes for that time. A
Terminate that does not fit a full send buffer is written as soon as there is room, within the
close linger. A retransmission is in progress until its closing Sequence has gone to the socket.
A FinishedSending or FinishedReceiving naming another session id ends the connection (`Unknown
session id`); a gap of more numbers than NotApplied's 32-bit count can name is a decoding error.
The acceptor takes at most 16 new connections a duty cycle. A failure handling one connection
closes that connection only. A client's Terminate is answered with Terminate (Finished) before the close. A
session that cannot be registered at its Establish (the venue-internal id, the participant id or the
rate limits, §6; T-0443) is ended after its EstablishmentAck with Terminate (UnspecifiedError,
`Session registration failed`), nothing it sent applied. A message released from the throttle's
queue whose processing fails ends the connection (Terminate, UnspecifiedError, `Processing failed`)
and is not accepted, as a failure handling an arriving frame closes its connection without counting
it.

## 4. The order-entry seams

### 4.1 Inbound: a request entry that takes views

Today the translator's public entry points take a FIX message's bytes, decode them through the
dialect plugin into the order-entry views, then run the protocol-neutral steps: instrument
resolution, shape, TIF, side and peg checks, the duplicate ClOrdID check, pre-trade validation, the
order-to-trade record, the order context, the command, dispatch. Feature 042 splits each entry into
the decoding (FIX's) and a **view entry** (shared) that takes:

- the request view (new order, cancel, replace, mass cancel),
- the configured session's identity (session id, participant, firm),
- an **echo** for rejects (the ClOrdID, OrigClOrdID, symbol and side as received; on FIX the pre-scan
  supplies it, on FIXP the decoder),
- a **reject sink** that writes the protocol's reject (FIX: 35=8, 35=9, 35=j; FIXP: §5).

The view entry is the only path to matching from either protocol. Its results are unchanged for FIX
(the FIX path's tests stay as they are), and FIXP's parity tests compare against them (TST-2).

### 4.2 Outbound: a session sink

The outbound poller fills a protocol-neutral report view per event (the FIX path's report builder,
unchanged), resolves the order's session from the order id and its context, and today writes FIX.
Feature 042 puts a **session sink** between: a per-session object the poller hands the report view
to. The FIX sink is the current code (live session, offline session, misrouting checks); the FIXP
sink numbers and stores (§3.4). The session registry maps the session id in the order id to its sink
whatever its protocol, so routing, offline handling and ExecID derivation are shared.

The mass-cancel report gets a view of its own (today it is built with FIX's generated encoder), so
the mass-cancel flow reaches the FIXP sink too. The cancel reject already has one.

The FIXP sink is **live** while a connection is established. A sink that is not live is reported to
as a FIX session held offline is: the report is numbered and stored (RTX-4), and the cancels of a
cancel on disconnect count down the session's pending cancel-all, so that its next Establish is
taken. The skip of an event already held (§3.6), the encoding and the append are one step under the
session's lock. Each established connection takes a venue-internal session id from the FIX
acceptor's allocator and gives it back at its end, as a FIX logon does, so that the session id an
order id carries names one sink whatever its protocol; between connections the poller finds the
FIXP sink by the order's participant (ADR 020's re-resolution).

### 4.3 Throttle

The throttle weighs messages by their FIX MsgType. A FIXP message is weighed and counted as its FIX
counterpart (THR-1). Its queue (the QUEUE action) holds the raw frame, the protocol and, for FIXP,
the message's number, and replays it through the protocol that queued it (THR-2, §3.3).

A FIXP session is registered with the throttle at each Establish, with the rate-limit state its
configured session and firm give it, and unregistered at each end of the connection, which discards
its queue. A message the throttle rejects is answered referring to the request by its ClOrdID, as FIX's rejects do (they have no field for a sequence number; the user's decision of 2026-11-18, T-0433); one it drops gets
nothing. On the throttle's disconnect the venue writes Terminate at once; a reject it stored just
before is not lost, but recovered by retransmission at the next Establish (RTX-4). The rate-limit
warning (Feature 027 RL-8), which FIX sends as a TradingSessionStatus, has no message in the binary
schema (§5.2) and is logged until T-0445 carries it over SBE (the user's decision of 2026-11-18). A
throttle reject is the type's FIX counterpart (the user's decision of 2026-11-18, T-0433): an
ExecutionReport rejected for a new order, an OrderCancelReject for a cancel or a replace (naming the
order when the venue knows it), an OrderMassCancelReport rejected (MassCancelRejectReason 99) for a
mass cancel, each with the throttle's text, built by the shared core as FIX's are.

**The catalog's gate.** A message type the venue's feature catalog gates and does not enable (a
mass cancel without `MASS_OPERATIONS.MASS_CANCEL`, Feature 034) is refused before the throttle counts
it, as FIX's gate refuses its 35=q: a BusinessMessageReject, reason 3, with the catalog's text.

## 5. The SBE application schema

Schema id **300**, version 1, little-endian. Ids 1 (transport), 200 (SBE market data), 666 (Artio),
101 and 111 (Aeron) are taken. The full schema is in
[api-contracts](../../system/api-contracts.md) ("Binary Order Entry over FIXP", T-0433); its shape:

### 5.1 Common

**The venue's outbound message header** (not part of the FIXP standard, whose Recoverable flow
numbers messages implicitly): every outbound application message starts with `seqNum` (`uint64`),
`sendingTimeEpochNs` (`uint64`) and `possRetrans` (`BooleanType`), as iLink 3 carries them, written
by the session layer in place before storing (§3.4) and set on retransmission. They are redundant
with the implicit numbering and are there for the client's logs and its cross-check. Inbound
messages carry no header fields.

Types:

- `price` = `int64` mantissa, constant exponent −9 (ADR 046), null `INT64_MIN`.
- `qty` = `int64` in venue units, null `INT64_MIN`.
- `ClOrdID` = `char[20]`; `account` = `char[16]`; `symbol` = `char[16]`.
- **Instrument identity as on FIX (Feature 041):** `symbol` and/or `securityID` (`char[12]`, a
  CUSIP, ISIN or the venue's id as text) with `securityIDSource` (`char`, FIX 4.4's values).
- **Enumerations are `char` with FIX 4.4's values, passed through raw** (Side, OrdType, TimeInForce,
  ExecType, OrdStatus, MassCancelRequestType, …): an unknown value reaches the shared validation
  unchanged and gets the reject FIX gives it.
- `execInst` = `char[8]`, the FIX 4.4 multiple-char value without spaces (one ExecInst per char), so
  an unknown ExecInst reaches the validation as on FIX.
- `text` = varData (`uint16` length), last in the message.

### 5.2 Messages

| Template | Message | Direction | Fields (FIX tag) | FIX counterpart |
|----------|---------|-----------|------------------|-----------------|
| 1 | NewOrderSingle | in | ClOrdID 11, Account 1, Symbol 55, SecurityID 48, SecurityIDSource 22, Side 54, OrdType 40, TimeInForce 59, Price 44, StopPx 99, OrderQty 38, MaxFloor 111, MinQty 110, ExecInst 18, PegPriceType 1094, PegOffsetValue 211, PegLimitPrice 1096 (as F-025), ExpireDate 432, ExpireTime 126, HandlInst 21 | 35=D |
| 2 | OrderCancelRequest | in | ClOrdID 11, OrigClOrdID 41, OrderID 37, Symbol 55, SecurityID 48, SecurityIDSource 22, Side 54 | 35=F |
| 3 | OrderCancelReplaceRequest | in | those of 1 plus OrigClOrdID 41, OrderID 37 | 35=G |
| 4 | OrderMassCancelRequest | in | ClOrdID 11, MassCancelRequestType 530, Symbol 55, SecurityID 48, SecurityIDSource 22 | 35=q |
| 10 | ExecutionReport | out | OrderID 37, ClOrdID 11, OrigClOrdID 41, ExecID 17, ExecRefID 19, ExecType 150, OrdStatus 39, OrdRejReason 103, Account 1, Symbol 55, SecurityID 48, SecurityIDSource 22, SecurityType 167, MaturityDate 541, IssueDate 225, CouponRate 223, Side 54, OrdType 40, TimeInForce 59, Price 44, StopPx 99, OrderQty 38, ExecInst 18, PegPriceType 1094, PegOffsetValue 211, PegLimitPrice 1096, ExpireDate 432, HandlInst 21, LastQty 32, LastPx 31, LeavesQty 151, CumQty 14, AvgPx 6, TradeReportID 571, MassStatusReqID 584, TransactTime 60, Text 58 | 35=8 |
| 11 | OrderCancelReject | out | OrderID 37, ClOrdID 11, OrigClOrdID 41, OrdStatus 39, CxlRejResponseTo 434, CxlRejReason 102, Text 58 | 35=9 |
| 12 | OrderMassCancelReport | out | OrderID 37, ClOrdID 11, MassCancelRequestType 530, MassCancelResponse 531, MassCancelRejectReason 532, TotalAffectedOrders 533, Symbol 55, TransactTime 60, Text 58 | 35=r |
| 13 | BusinessMessageReject | out | RefSeqNum 45 (the FIXP number), RefMsgType 372 (the template id), BusinessRejectReason 380, BusinessRejectRefID 379, Text 58 | 35=j |

The ExecutionReport has every field the FIX 4.4 encoder writes and the report view carries (T-0433
checked the list against them field by field: `SbeReportEncoderTest` holds each kind of report's
SBE fields equal to FIX's tags). The check took two fields out of this table: the OrderCancelReject
carries no TransactTime, as FIX's 35=9 has none, and the OrderMassCancelReport no SecurityID, as its
view has none (FIX's 35=r names the instrument by Symbol alone). One template for every ExecType, as FIX 4.4 has one
35=8, so the mapping of an event to fields is the FIX path's report builder, unchanged. (B3 and
iLink 3 split it per ExecType to shrink the message; the venue keeps one so equality holds by
construction. T-0450's benchmark, §11, measures the one template against FIX, not a split, so
whether the split would pay is unmeasured.)

### 5.3 Equality

The decoders present the inbound messages as the request views; the encoders write the report
views. Every field the FIX path reads from a request or writes to a report has a field here, with
the same domain values. What differs is only encoding, and these are all the differences:

| FIX 4.4 | FIXP/SBE | Effect |
|---------|----------|--------|
| decimal strings for price and quantity; the venue rejects an inexact one | fixed-point integers at the venue's scale | the "inexact" rejects cannot arise on FIXP |
| ClOrdID, Account, Symbol, SecurityID of any length | `char[20]`, `char[16]`, `char[16]`, `char[12]` | longer values cannot be sent on FIXP; the venue's configured symbols, security ids and types (`char[16]`) and accounts must fit, and with FIXP enabled the start-up refuses one that does not (`FixpFieldLimits`, T-0433; called at start-up by T-0439). A session's orders entered over FIX can carry longer values (a 30-character ClOrdID); their reports could not be encoded for a FIXP session, so a session's protocol is not changed while it has open orders: with FIXP enabled, start-up refuses an open order of a FIXP session, recovered from the order-context log, whose ClOrdID, OrigClOrdID or Account does not fit, naming the session and the order; the orders that fit carry on over FIXP (T-0439, the user's decision of 2026-11-18; the sink's own guard is T-0448) |
| ExecInst space-separated | one char per value, up to 8 | the same values, the same rejects |
| MsgSeqNum on every message, PossDupFlag | implicit numbers, Idempotent flow | resend handling by SEQ-3, not by the PossDup takeover |
| RefSeqNum and RefMsgType of the FIX message | the FIXP number and the template id | the same rejects, referring to FIXP's identifiers |
| TransactTime read by no one inbound; venue clock used | not carried inbound | the same |
| Logon gates end the Logon without a text | EstablishmentReject with a code and text (§3.2) | more information, the same refusal |
| a request without ClOrdID (11), a new order, cancel or replace without Side (54), a new order or replace without OrdType (40), or a mass cancel without MassCancelRequestType (530): the venue does not check an application message's body against the FIX dictionary. A mass cancel with no type gets a `35=j` with `380=5` (T-0487), and the others are the shared validation's | a `char` array or `char` left empty | BusinessMessageReject, reason 5, naming the field (`Side (54) is required`), before the core; nothing applied. It does not reach the core's step 11. One that the throttle rejects on arrival gets the type's reject, with an empty ClOrdID if it has none, and type 7 for a mass cancel with no type |
| (no counterpart: a FIX tag value is text) | an enumeration byte that is not a printable character (`0x01`) | read as no valid value (`SbeRequestViews.INVALID_CODE`), so the validation rejects it; it is never the digit of the same value |
| a Side, TimeInForce, HandlInst or PegPriceType that is not a digit is misread by FIX's decoder (Side `X` rejected as an unsupported OrdType, TimeInForce `Q` taken as Day; T-0446) | the character, passed to the validation | rejected with the field's own reject |

## 6. Per-session settings

A configured session gains a **protocol** (FIX, the default, or FIXP; SET-1). The rest of its
settings keep their meaning:

| Setting | FIXP |
|---------|------|
| firm, participant | as FIX |
| rate limit, firm rate limit, throttle action | as FIX (THR) |
| cancel on disconnect | as FIX, at every end of an established connection: connection loss, Terminate from either side, keepalive lapse, slow consumer, the graceful finish (SET-3) |
| session type | order entry only (SET-4) |
| RFQ role, RFQ cancel on disconnect | refused (SET-4) |
| heartbeat interval, FIX dialect | refused (SET-5); FIXP has keepalive bounds instead |

A session is refused on the other protocol's port: a FIXP session's Logon on a FIX port (not
counted as an authentication failure) and a FIX session's Negotiate on the binary port. The
protocol is configuration: a session added at runtime is a FIX session, and the binary acceptor's
sessions are those configured at start-up. Start-up refuses, naming the session: a FIXP session while
binary order entry is off; one with a role or a FIX setting the table above refuses; and two FIXP
sessions whose CompIDs differ only in case (their files would share a directory), and a FIXP session's client CompID used by another session under another acceptor CompID. A FIXP session an operator removes at runtime is disconnected (Terminate, `Session removed`) and refused from then on, as a removed FIX session is logged out and refused, its orders left as a removed FIX session's are; a session added at runtime may not take a FIXP session's client CompID.

Venue-wide binary settings: on/off, port and bind address, maximum frame, keepalive bounds,
negotiate and establish timeouts, timestamp skew, retransmission count limit, retention (count and
bytes, and Topology A's in-memory bytes), slow-consumer limits, reads per poll. The binary port must
differ from every other port the process binds (order entry, market data, admin, drop copy), checked
at start-up against the port each of the process's acceptors and servers is configured to listen on.
Keys and defaults are in the tech design.

## 7. Threading

- **The acceptor runs on the order-entry library poller's thread**: its duty cycle polls the FIX
  library and then the binary acceptor (accept, read, decode, apply, retransmit, write from the store
  at each connection's cursor). A connection is on a selector until it is established; then it is
  read directly every duty cycle, a non-blocking read that finds nothing being one system call,
  because the JDK's selectors box each ready connection's file descriptor, an allocation per
  message (PERF-1). The established connections are at most one per configured FIXP session, so
  their cost per duty cycle (about a microsecond each when idle) is bounded by the configuration;
  a connection that has not established costs nothing while idle (the user's decision of
  2026-11-18, T-0433). That thread stays the only mutator of the order-context store, so the
  view entry needs no locking and is shared as it is. Reads and writes are non-blocking and bounded
  per connection per cycle, so one busy binary client cannot starve FIX or another client.
- **The outbound poller only appends** reports to the FIXP session's store (§3.4), under the
  session's lock, held for one append. It never writes to a socket, so a slow binary client cannot
  hold up the poller, which serves every session, FIX included. A report waits at most one duty cycle
  of the library poller to be written.
- **Session messages** (Sequence, Retransmission, the rejects, FinishedReceiving, FinishedSending,
  Terminate) are written by the acceptor between whole application messages, never inside one.
  NotApplied is numbered and written from the store (§3.3).
- **Cold spares.** The binary acceptor binds its port under the same rule as the FIX order-entry
  acceptor: a session host in cold-spare mode binds only when it is named active.
- **Scaling.** One binary acceptor per session host, as one FIX library per session host. A session
  host that the venue scales out (ADR 042, ADR 043) has its own binary port. Taking FIXP sessions
  over on a session host's loss (ADR 043 for FIX) is not part of this feature (§12, question 3).
- **A gateway's start on a matching cluster (T-0513, ADR 056, section 5).** ADR 043's mechanism is
  removed, for FIX too. At a gateway's start or takeover a FIXP session's store is not continued:
  the client negotiates again (a new session id, both directions from 1). At the read-back, before
  the shards' output is released, each configured FIXP session is given its report tail from an
  aggregation replica, so its store holds the reports that the gateway before may not have
  delivered, and they are the new session's first messages. On a running gateway a FIXP session
  keeps its store as §3 has it. Exact continuity of the numbers across a gateway's loss is a later
  task. Not tested over the wire.

## 8. Allocation

PERF-1: framing, the session state machine, decoding into the views, encoding from the views,
storing, the cursor writes and socket polling allocate nothing per message in the steady state.
Flyweights over the receive buffer, preallocated per-connection buffers, a reused report view,
`long`-keyed maps, a selector poll that does not allocate an iterator per poll. Connect, Negotiate
and Establish may allocate.

`FixpCodecAllocationBenchmark` (T-0433) gates it: a round trip over loopback to a real acceptor
(the frame read, sequenced, gated and decoded to its view; a report encoded, appended under the
session's lock and written at the cursor; the client reading it) under JMH's allocation profiler in
`HotPathAllocationProfilingIT`, `< 1 B/op`, with a stand-in for the shared core.

The shared view entry is the FIX path's code and allocates what it allocates today (an order
context and a command per order, per ADR 044's retention). F-042 does not change that: both
protocols carry the same cost, and the benchmark (§11) measures it. Making the view entry
allocation-free is not in F-042; it serves both protocols and is filed as T-0437 (the user's
decision of 2026-11-17).

## 9. Failure handling

| Case | Venue behaviour |
|------|-----------------|
| Malformed SOFH, unknown encoding type, frame too long | close without a reply (FXS-2) |
| Unknown schema id, bad block length, truncated message | Terminate (UnspecifiedError, `Decoding error: <what>`) |
| Unknown template on the application schema | BusinessMessageReject, unsupported message type (APP-5) |
| Application message before Establish | Terminate (UnspecifiedError, `Not established`) |
| Matching queue full | the FIX path's reject ("Venue busy - request not processed (queue full)"), as ExecutionReport rejected or OrderCancelReject |
| Retention exceeded | oldest evicted; an unsent one logged WARN and counted; a request for one gets RetransmitReject (out of range) |
| Store write fails | session ended (Terminate, UnspecifiedError, `Store write failed`), logged ERROR; its messages are not sent unstored. The failure is cleared when that connection ends, so the next Establish is taken; a process stopped inside a supersession, the state's status fallen to none, keeps the store of the id the state names, whose unwritten messages the next Negotiate (of another id) carries over; a state naming an id with no store (a stop between its two halves) keeps the store file left beside it, the old one or the new one filled from it, in its place; a store that fails again ends it again. A message over 65,535 bytes is refused by the store as a failure |

## 10. System test method (TST-1, TST-2)

- **Standard client.** The test client is built from the FIXP standard's published session schema
  and the venue's published application schema with the SBE tool, in the test-support module, from
  its own copies of the schemas and not from the venue's codec classes, so a codec error on the venue
  side cannot hide behind the same error on the client's. It numbers the venue's messages as a FIXP
  client must (from the EstablishmentAck, a Retransmission or a Sequence, one per application
  message, NotApplied included) and checks each against the venue's header and its `possRetrans`
  flag. The FIX Trading Community's reference implementation (silverflash) does not speak FIXP 1.1's
  binding as published (T-0434, §12 question 2), so this client is the standard client.
- **Scenarios.** Negotiate and establish; new, cancel, replace, mass cancel, each accepted and
  rejected; a fill; a gap (NotApplied); a resend of an applied message (dropped); disconnect with
  reports pending, reconnect, retransmission, nothing lost or repeated; renegotiation with unsent
  reports carried over; cancel on disconnect; throttle reject and queue; graceful terminate; on
  Topology B, a venue restart between disconnect and reconnect (RTX-6). T-0434 runs them all; a mass
  cancel's reject is the throttle's. Since T-0487 each mass cancel that is refused is answered, on FIX
  as on FIXP, and type 7 with an instrument cancels only its orders (Feature 040 §6.3). A superseding session's carried-over reports
  take its first numbers before its Establish, so its EstablishmentAck names the number after them
  and the client recovers them by retransmission, as any report stored while it was away (§3.4).
- **Parity (TST-2).** At unit level (T-0433), each request and report through both protocols' views
  and the shared core, compared. At system level (T-0449), the same request sequences over FIX and
  FIXP against a running venue, outcomes compared field by field: new, replace and cancel, each
  accepted and rejected; a mass cancel by security and the cancels it makes; the throttle's reject
  of a new order and of a mass cancel; a fill, partial on one side and whole on the other. Each
  protocol's sessions are configured alike. A report is read as FIX tags, a FIXP one's by the field
  ids its schema gives each field, over every field of the venue's schema (FIX's tags the schema
  does not carry are not compared). ClOrdIDs, and texts that quote them, are compared without the
  run's protocol prefix, quantities and prices as decimals. The ids the venue generates (order,
  execution, trade) are compared as the same or a different id, so that an order keeps its id across
  its reports alike on both protocols; the times and the reference to a request's number for
  presence only. Each scenario also checks the outcome it is about (a rejection rejected, a fill
  filled), since parity alone would pass if both protocols went wrong alike. Reports are compared
  per session and ClOrdID in arrival order, since a reject from the session layer and an
  acknowledgement from matching may arrive in either order.

## 11. Benchmark method (PERF-2) and results

- **Same machine, same topology (A and B), same reference data, same order mix** (limit orders that
  rest and that cross, cancels, replaces), the same client-side timing (send to acknowledgement read,
  one session, warm).
- **Latency** at a fixed rate below saturation: p50, p99, p99.9, max, for FIX 4.4 and FIXP/SBE.
- **Throughput**: the highest sustained order rate with p99 within N-01's development target, per
  protocol.
- **Allocation**: the binary path's framing and codecs under the JMH allocation profiler, gate
  `< 1 B/op` (PERF-1), as the matching hot path is gated.

### 11.1 The harness (T-0450)

The benchmark is `FixpVsFixLatencyIT` (Topology A) and `FixpVsFixLatencyTopologyBIT` (Topology B)
in the perf tests, one venue per class so that each has its fork's machine to itself. Each boots the
venue with one firm holding a FIX 4.4 session and a FIXP session configured alike (profile
`fixp-perf`: the throttle off, the risk limits out of reach, self-match prevention off for the
firm, the queues between the session layer and matching at the venue's default size), and drives both through the same code:

- **Clients.** Both are plain TCP initiators on the same host as the venue: FIX through the plain
  FIX test client, FIXP through the standard FIXP client of TST-1. Each builds and encodes a request
  on the sending thread and stamps a reply as it is read, before decoding it.
- **Order mix.** A cycle of five requests: a buy that rests, a replace (quantity 2 to 1), a cancel,
  a sell that rests, a buy that crosses it. The replace acts on the resting buy of an earlier cycle,
  and the cancel on the replace of an earlier cycle, each sent at least 12 ms (20 ms once the cycles
  are whole) after the request it follows, so that none is sent while its order's last request is
  in flight (a cancel of an order whose replace is pending is rejected, on both protocols alike).
  After each step, untimed mass cancels empty the book: one is sent, and sent again 200 ms later,
  until its report affects no order, since the venue may refuse some of a mass cancel's cancels when
  its queue to matching is full.
- **Timing.** Each request to the read of the first reply naming its ClOrdID, timed twice: from just
  before it is built, and from the time its schedule gave it. Requests are sent open-loop, each on
  its schedule; the sender parks until 200 µs before a request's time and spins the rest, so that
  a park's late wake-up is not counted as the venue's. A sender held up (a pause of the JVM, a
  socket write that blocks) sends late; the latency from the send leaves the hold-up out, the
  latency from the schedule keeps it, so the verdicts use the latter. A sender more than 1 s behind
  its schedule stops there and fails the trial: past saturation, a socket that takes writes only at
  the venue's pace once stretched a 5-second trial to 80 minutes. The reply must be the one the mix expects (New, Replaced, Canceled, New,
  New) and each crossing buy must also trade.
- **Trials.** A trial passes when every request is answered as expected, its sender ends within 5 %
  of its schedule, and its p99 from the schedule is within 5 ms (N-01's development target). Each
  rate runs three trials per protocol, the protocols alternating trial by trial; a rate passes when
  two of its three trials do and none lost a request (a request unanswered, a crossing buy's trade
  unreported beyond the buys a refused sell leaves with nothing to trade against, or a reply stamped
  before its request, fails the rate whichever trial it is in), since on the development machine a
  single pause of 10 to 30 ms decides a lone trial. A passed rate is reported by the median of its
  passed trials (by p99 from the schedule; of two, the worse), a failed one by the median of all. In
  the sweep a protocol runs no further trial at a rate once the rate can no longer pass (a request
  lost, or two trials failed); a rate that can still pass runs all three.
- **Run.** Each protocol warms for 10 s at 2,000 requests a second, then runs its trials of 10 s at
  the fixed rate of 1,000 a second, then its trials of 5 s at each of 2,000, 5,000, 10,000, 20,000,
  50,000 and 100,000 a second until a rate fails. The highest rate passed is the protocol's
  sustained rate, a lower bound between that rate and the next. The run is made on AC power with
  the machine held awake (`caffeinate`): an idle sleep freezes the venue mid-step and was the stall
  behind T-0456. Each topology's run is limited to 20 minutes (a healthy one takes about six), so
  that a venue that wedges fails the run with its log kept instead of holding the machine.
- **Asserted.** Nothing received that the mix does not expect (no session reject, no numbering
  error: on FIX each MsgSeqNum the one after the last, on FIXP the client's checks of each
  message's number); at the fixed rate, every trial's requests answered as expected and on schedule, and the
  rate passed, for each protocol. Results are logged and written to
  `target/perf/fixp-vs-fix-<topology>.md`; rates, durations and trials are system properties
  (`market.perf.fixp.*`; the rates must ascend).

### 11.2 Results

Not yet recorded: the recorded run is T-0457's. It needs the machine to itself for about
15 minutes, and T-0450's runs were void: one stalled by an idle sleep (T-0456), one at the system
tests' 128-slot queues instead of the venue's, and one wedged past saturation in Topology B before
the run-time bounds of §11.1 stopped such a trial. T-0457 records the machine, the JVM, the power and
load, both topologies' tables and each protocol's sustained rate here, and the summary in
`performance-targets.md` §9.

## 12. Decided questions

All four were decided by the user on 2026-11-17, at T-0409's design review.

1. **Roles (SET-4).** The schema carries order entry only, so a drop-copy or RFQ session on FIXP is
   refused at start-up. Drop copy (the venue's ExecutionReport over a read-only FIXP session) would
   be a small addition; RFQ over SBE is a schema of its own. **Decided: order entry only** for F-042;
   drop copy and RFQ over SBE are tasks of their own when a client needs them.
2. **Standard client.** silverflash dates from 2016–2020; whether it matches FIXP 1.1's published
   SBE binding is checked in T-0434. **Decided:** if it does not, the client generated from
   independent copies of the published schemas (§10) is the standard client. **Checked (T-0434,
   2026-11-19): it does not.** Its session schema is a copy from FIXP's RC3 (2016) without the
   published 1.1 file's MessageTemplate (template 19); its client does not re-establish a
   Recoverable flow (Establish's NextSeqNo is never sent, EstablishmentAck's is not read), sends no
   credentials at Establish and has no keepalive; its one release (`io.fixprotocol.silverflash` 1.1.1)
   is of 2016, for Java 8. The generated client is the standard client.
3. **Session-host failover.** FIX sessions survive the session host's loss through the session
   journal (ADR 043). The binary store is local to its host; taking FIXP sessions over on a spare
   needs the store replicated as the session journal is. **Decided:** not in F-042; filed as T-0435.
   *(Since T-0513 the session journal is removed and no session, FIX or FIXP, survives its
   gateway's loss on a matching cluster: each starts again, and the reports that it may lack come
   from a replica's tail. §7, "A gateway's start on a matching cluster"; ADR 056, section 5.)*
4. **The order-entry session's other services** (§1 Scope). A FIXP client learns of a halt only from
   its orders' rejects, not from SecurityStatus. **Decided:** SecurityStatus over SBE filed as
   T-0436.
