# market-session — Java Module Design

> Java design for the `market-session` module — the FIX session layer.
> Rewritten for the **Artio runtime** (T-0153, 2026-06-07); the pre-Artio
> QFJ design (`MarketAcceptor`/`SessionHandler`) is preserved in git
> history and `docs/archive/`. Threading, backpressure, restart and
> outbound-send invariants below reflect the models settled in
> T-0148…T-0152.

## 1. Module Constraints

| Constraint | Detail |
|------------|--------|
| Depends only on `market-api` at compile scope | Never on Transport/Codec implementations or `market-refdata` (test scope only). Wiring happens in `market-app`. |
| Artio is the FIX engine | `uk.co.real-logic:artio` (engine + library + generated codecs in `artiogen`). QuickFIX/J is fully removed from the runtime path. |
| Spring-free | Zero Spring imports (see CLAUDE.md "Spring annotation confinement"). |
| Allocation tolerance | The session layer is NOT the matching hot path; per-order allocation is acceptable (contexts, reject encoders). The matching hot path's allocation-free rules (TC-1) apply downstream. |

## 2. Package Structure

```
com.soliscode.market.session            — all runtime classes (flat)
com.soliscode.market.session.dialect    — per-session FIX dialect plugin resolution
com.soliscode.market.session.features   — MsgType -> feature-catalog gating
com.soliscode.market.session.artiogen   — generated Artio FIX 4.4 codecs (build output)
com.soliscode.market.session.fixp       — Feature 042's FIXP 1.1 session layer (T-0432 on): framing, stores, state, the acceptor (T-0442), the per-session behaviour and the sink (T-0443), the SBE application messages (T-0433)
com.soliscode.market.session.fixp.sbe.session.generated — the FIXP session codec, generated from the published schema (build output)
```

## 3. Runtime Architecture (Artio)

One Artio **MediaDriver** (usually embedded, shared) hosts up to four
`FixEngine`s per process, each paired with exactly one `FixLibrary` on
dedicated Aeron stream IDs:

| Engine | Streams | Acceptor surface | Config site (market-app) |
|--------|---------|------------------|--------------------------|
| OE (order entry + RFQ demux) | 13/14 | order-entry port | `SessionArtioLibraryConfiguration` |
| DC (drop copy) | 15/16 | drop-copy port (conditional) | `SessionArtioLibraryConfiguration` |
| MD (market data) | 1/2 | MD port | `ArtioInfrastructureConfiguration` |
| SBE control plane | 11/12 | control-plane port (conditional) | `MdSbeConfiguration` |

**Boot ordering invariant (T-0155):** engines launch with
`bindAtStartup(false)`; an `EngineBinder` bean binds each acceptor port
only after its library is connected, so a client logon can never race
the library-engine handshake. Engine temp artifacts (UUID logFileDirs,
monitoring files) are registered with `ArtioTempArtifacts` and deleted
on context close.

**After a logon (T-0325):** the order-entry engine answers a new
session's Logon itself and hands the session to the venue's library a
few tens of milliseconds later. The engine logs every inbound message
(T-0237), so the library's `SessionExistsHandler` asks for what arrived
since the Logon to be replayed as it takes the session
(`requestSession` from the Logon's sequence number and index): nothing a
client sends in that window is lost. `ArtioMarketAcceptor` takes a
replayed message only on its own logged-on session; one replayed to a
session handed over offline (its client has gone) is logged and not
taken. A later logon of a session the library holds offline (T-0237)
does not go through the hand-over. (#155 tried replay-on-acquisition
when nothing was logged inbound, and it replayed nothing. The drop-copy
engine still logs nothing and acquires with `NO_MESSAGE_REPLAY`;
`SOLE_LIBRARY` is ruled out because the in-JVM test clients join the
engine as libraries.)

**After the library is timed out (T-0456):** when the order-entry
library does not poll for the engine's reply timeout (10 s; a host that
sleeps, a long pause), the engine times it out, takes its sessions back
at the library's last outbound position, and goes on reading and logging
what their clients send. When the library reconnects the engine
announces each session again, and the library asks for it:

- *From where.* `ArtioMarketAcceptor` records the last inbound message
  taken on each session, its sequence index and `MsgSeqNum`
  (`ReceivedSequenceNumbers`, the order-entry library's only), across
  reconnects; a message that arrives while Artio waits for the client to
  fill a gap is not recorded, nor is a replayed one the session does not
  take. `LibrarySessionRequests` (market-app) asks for the replay from
  just after it, also when it is before the session's new Logon (the
  client logged on again while the engine held the session, and what it
  sent before was never taken), or from the Logon when nothing is
  recorded in the Logon's sequence index. (Before, every hand-over asked
  from the Logon, so a replay after a reconnect would have taken every
  order since then twice.)
- *The answer.* `LibrarySessionRequests` reads the engine's reply on the
  library's poller. `MISSING_MESSAGES` (the engine handed the session
  over but could not replay all of it: in the report its archive client
  had been closed) has the venue send the client a `ResendRequest` from
  just after the last message the replay delivered (recorded apart: the
  engine resumes the session as it answers, so live messages may be
  taken before the answer is read) up to the session's last received
  number at the hand-over, the end of what the engine held (what came
  after is live, taken or held, and a resent message other than an
  order is not told from a new one);
  the client's resent orders carry `PossDupFlag=Y`, so one already taken
  is not taken again.
  The ResendRequest is tried once per poll (a send that waited out
  back-pressure would stop the poller) until it is sent, while the
  session is held and logged on (a WARN after 10 s), for the range worked
  out when the answer was first acted on (a later hand-over of the
  session does not change it, and its replay, after the live messages
  taken since, does not cover it). The library
  waits 15 s for the answer, longer than the engine's catch-up may run. A
  request that fails is logged and made again when the engine announces
  the session after the next reconnect. One with no answer in time is
  watched for 60 s as well: the engine may still hand the session over
  (its catch-up first waits for its index), and if the session is handed
  to the library meanwhile (counted by the order-entry library's acquire
  handler: Artio may hand back the same session object), the client is
  asked for the rest as for `MISSING_MESSAGES`.
- *What the library reads just after the stall.* The engine had
  forwarded messages before it timed the library out; taken then, their
  orders would go to matching and their reports, sent after the
  engine's takeover, nowhere. So the first application message read 2 s
  or more after the poller's last duty cycle starts a hold
  (`LibraryStallHold`): what arrives is copied, not taken or recorded.
  The gap is the larger on the monotonic clock and on the wall clock (the
  engine times the library out on the wall clock; the monotonic one stops
  while the host sleeps). The hold lasts 1 s and until a poll reads
  nothing (the engine's announcement of a session it took back follows
  what it forwarded), 5 s at most while messages keep coming. At its end,
  the messages held for a session before the engine announced it are
  dropped (the engine replays them as it hands the session over); the
  others, those held after the announcement among them (the engine
  forwards nothing while it holds a session, so they came after the
  hand-back, which after a whole-process pause can come within the
  hold), are taken in order. A session's disconnect read during the hold
  takes its held messages first, by the same rule. The library ignores
  the engine's announcements while it reconnects; on its reconnect Artio
  times out each session the engine took (`SessionHandler.onTimeout`),
  which counts as the announcement, and a hold does not end while the
  library is disconnected.
- *What the venue sends meanwhile (T-0469).* The library learns of its
  timeout only a reply timeout after it wakes, and until the engine
  hands a session back it drops what the library sends on it, and the
  session carries on from the engine's numbers with no gap the client
  can see: a fill made then was never reported. So the library's
  sessions are gated (`SessionOutboundWriter.gate`,
  `LibraryTakeoverGate`): `send` and `sendNextInSequence` first wait,
  outside the send lock, while the poller has not run a duty cycle for
  2 s (on either clock: whether the engine will time the library out is
  not known yet), while a hold after a stall is in progress (it now
  starts at the duty cycle that sees the stall, even when nothing is
  read, so that the engine's announcements are read before it ends),
  and, for a session the engine took back (it announced a session the
  acceptor has registered, or Artio timed it out on the reconnect),
  until it is handed back (the acquire handler, once the acceptor has
  registered it), it disconnects (also as Artio reports it on the
  reconnect), the engine answers the library's request for it with
  `UNKNOWN_SESSION` (its client went meanwhile), or 60 s pass (then it is
  forgotten). A session the library held offline (T-0237) is not
  waited for: the engine does not take those. A send that waited goes on the object
  registered for the session now: Artio hands a session back to a
  reconnected library as a new `Session`, and disables the old one, so a
  send on a disabled object, waited or not, also goes on the one
  registered now. Each sending thread's messages keep their order (there
  is none between threads, as for every send). The gate is held weakly
  by the publication's lock, so a closed venue's library can be
  collected. A send waits 60 s at most, on
  the monotonic clock, and not once the sender is interrupted (WARN; at
  shutdown the senders' pollers interrupt them, since the venue does not
  close the library). Every attempt, a back-pressure retry among them,
  waits for the gate and checks it again under the send lock, just
  before the message is written (a pause between the wait and the
  lock): if it has closed again, the send waits and checks again, until
  the gate opens, its 60 s have passed since it began to wait, the
  library is closed or the sender is interrupted. (A retry after back-pressure waits for the gate
  afresh, so a message the engine both holds and back-pressures may
  wait twice.) A session
  waited for 60 s is forgotten with a WARN. The thread polling the library never waits
  (the gate opens only through its polls): it is recorded at each poll;
  the throttle, whose answers it sends, keeps a session's queue while
  the hold lasts or the session is taken back, and a venue logout of
  such a session (its queued messages rejected, then the Logout) waits
  too: the session is marked disconnecting at once, so nothing queued is
  released meanwhile, and the logout is made on the session object held
  then; a disconnection drops it, so the client's next connection is not
  logged out. Senders hold no lock
  while they wait. A stall of the poller alone (its thread blocked, the
  rest of the process running) now stops the venue's messages too,
  which before kept the library alive at the engine (each counts as a
  heartbeat): past the reply timeout the engine then takes the sessions
  back, and the inbound and outbound rules above see them through.
- *Not fixed:* the client's live messages are taken while it resends what the
  engine could not replay, so a cancel can come before the order it
  cancels, as with any inbound gap today, and the gap the venue asked the
  client to fill is not kept open across a second stall (T-0470). A
  replayed order the throttle queues loses its replay flag, and is
  answered a second time with a duplicate-ClOrdID reject (T-0471).

## 4. Threading Model

| Thread | Owner | Work |
|--------|-------|------|
| FixLibrary poller (one per library) | `LibraryPoller` beans | ALL inbound FIX: `ArtioMarketAcceptor.onMessage` -> `ArtioFixTranslator` -> pre-trade -> dispatch; inline rejects; logon/logout callbacks. The ONLY thread that mutates `OrderContextStore`'s maps. |
| Outbound event poller | `ArtioOutboundEventPoller` | Drains matching events -> `ArtioExecutionReportBuilder` -> ER send; ADR-020 routing fallback; mass-cancel confirmations; downstream listeners (trade pairing, exposure release, position fills). |
| RFQ response poller | `ArtioRfqResponsePoller` | Drains RFQ events -> Quote/QuoteStatusReport/ER sends. T-0355: holds a group of events (a dealer's `WHOLE_LIST` invitation, a list refused whole) until its last and sends it as one message, the reported position held before it; a group cut short is dropped (invitations) or sent as far as it got (refusals). T-0307: pairs each RFQ trade's two legs and tells its `RfqTradeListener`s (drop copy, volume, positions, last price, audit feed, settlement capture). |
| Drop-copy sender (`drop-copy-sender`) | `DropCopyService` | T-0606 (ADR 064): sends each logged-on drop-copy session its next reports from the window in turn; a send refused for back-pressure is tried again. Replaces `DropCopyConsumerThread` and its queues. |
| GTD expiry monitor | `GtdExpiryMonitor` | Low-priority synthetic cancel dispatch (re-queues on backpressure). |

### 4.1 OrderContextStore contract (T-0151)

Single map-mutator thread (the FixLibrary poller) + concurrent readers
over `ConcurrentHashMap`; enumerations are weakly consistent (never
`ConcurrentModificationException`); `reset()` is test-only/quiesced,
`replay()` startup-only. `MutableOrderContext` instances are mutated
post-publication from two thread families: every such field is
`volatile`, except the fill-state trio (`cumQty`/`cumNotional`/
`leavesQty`) whose compound updates are monitor-guarded. Full contract
in the class javadocs.

### 4.2 Outbound sends (T-0152)

`SessionOutboundWriter` is the only legal `Session.trySend` gateway —
per-session monitor serialization (Artio's seqNum-in-encoder coupling
makes a cross-thread byte queue infeasible; see the class doc).
`SessionOutboundWriterGuardTest` fails the build on any raw `trySend`.
Ordering: per-session FIFO in monitor-acquisition order; per-producer
order preserved; no cross-stream contract. Backpressure: the Aeron
position is returned unmodified to each caller.

The lock is the library's outbound publication, which every session of a
library shares, and `FixLibrary.poll` runs under it too (T-0204). Since
T-0255 so does everything else that writes through that publication:
`FixLibrary.initiate`, `Session.logoutAndDisconnect` and
`Session.requestDisconnect` are called only through
`SessionOutboundWriter.initiate` / `.logoutAndDisconnect` /
`.requestDisconnect`, and work a poll thread does between polls (the
market-data slow-consumer disconnects) through `.locked`. Before, the test
clients initiated their session from the test's thread while their poll
thread was polling (an `IndexOutOfBoundsException` in Artio's
`InitiateConnectionEncoder`, or a connect whose reply never came), and
`ArtioMarketAcceptor.disconnectSession` sent a Logout from the membership
listener's thread. The guard test covers these calls as well.

### 4.3 Backpressure semantics (T-0150)

No command is silently dropped after FIX acceptance. On a full dispatch
queue (`SessionDispatcher.dispatch == false`),
`MatchingDispatchFailureHandler` rolls back session state and sends the
deterministic reject: NOS -> context removed + ER ExecType=8; cancel/
replace -> ClOrdID chain restored + OrderCancelReject; RFQ -> 35=j.
CoD skips its reconnection gate when the CancelAll could not dispatch;
GTD expiry re-queues. The ingress rate-limit token is deliberately NOT
refunded on venue-busy (token consumption IS the backpressure).

### 4.4 Restart semantics (ADR-020 / ADR-022, T-0148 / T-0149)

- Order ids: lower-48-bit counters come from `OrderIdSource` — the
  venue-wide `OrderIdAllocator` watermark file when persistence is
  enabled (restart-unique by construction), process-local fallback in
  Topology A only. `seedOrderIdCounter` is a legacy fallback no-op when
  allocator-backed.
- Outbound routing: the orderId-encoded `intSessionId` is NOT
  restart-stable. The outbound poller validates that the id-resolved
  session is owned by the context's participant CompID and otherwise
  re-resolves via `ArtioMarketAcceptor.sessionForParticipant` (and
  never delivers to a session owned by a different participant).
- CoD / mass-cancel / pending-gate bookkeeping match recovered orders
  by live sessionId OR participant CompID (`OrderContextStore`
  OR-match overloads; `PendingCancelAllRegistry.decrementByParticipant`).
- Inbound cancel-by-ClOrdID across restart resolves via
  `findByCompIdAndClOrdId` after `OrderContextStore.replay()`.
- **On a matching cluster (T-0513, ADR 056)** none of the above
  restores the state: the gateway reads it back from an aggregation
  replica before it binds ("A gateway reads its state back", at the
  end of this page). The order id's count starts above the producer's
  highest count in the answer, and a new session's number above every
  session number in the orders read back.

## 5. Class Inventory

| Class | Responsibility |
|-------|----------------|
| `AdminCommandHandler` | Handles session-layer admin commands from the admin transport. |
| `ArtioExecutionReportBuilder` | (T-0378: only the live route resolves an order's pending request, `fill(..., resolveRequests)`, `resolvedRequest()`; an acknowledgement or rejection while one is pending carries the order's own `ClOrdID`. T-0387: so does every report about the order until the request's confirmation, a fill and an order-status answer among them, through `MutableOrderContext.reportedClOrdId(MatchingEvent)`, which also gives a replace's own fills (marked by matching, `MatchingEvent.isReplaceFill()`) the replace's id; `TradePairingCoordinator` snapshots it for each drop-copy side.) Artio sibling of ExecutionReportBuilder — builds |
| `ArtioFixDecoders` | Package-private support types for ArtioFixTranslator: per-message |
| `ArtioFixTranslator` | Artio sibling of FIXTranslator — decodes inbound FIX 4.4 bytes into |
| `ArtioKillSwitchNotifier` | Artio sibling of KillSwitchNotifier — constructs `TradingSessionStatus` |
| `ArtioMarketAcceptor` | Artio sibling of MarketAcceptor. T-0129 Slice 3 — implements |
| `ArtioOutboundEventPoller` | Artio replacement for the former QFJ `SessionResponsePoller`. T-0129 slice 4c2b. T-0523 (ADR 061): routes each `DAY_CLOSED`, with its shard, to the settlement capture, to the daily sequence reset (outcome closed only, once for the last date closed) and to its `DayClosedListener` (`setDayClosedListener`; `ShardDays` in `market-app`); passes over `STATE_ACK`. |
| `ArtioRfqResponsePoller` | Artio replacement for the former QFJ `RfqResponsePoller`. T-0129 Slice 3 — drains the |
| `ArtioSecurityStatusBroadcaster` | Artio sibling of SecurityStatusBroadcaster — fans |
| `ArtioSecurityStatusRequestHandler` | Artio sibling of SecurityStatusRequestHandler — handles inbound |
| `ArtioTradeCaptureReportBuilder` | T-0307: writes TrdType 828=0, TrdSubType 829 by mechanism (`setTrdSubTypes`, -1 omits), TrdMatchID 880 (not 0) and SecondaryExecID 527 (RFQ). Artio sibling of TradeCaptureReportBuilder — builds |
| `ArtioThrottle` | Package-private (T-0375, Feature 027): runs the throttle for `ArtioMarketAcceptor` on the order-entry library's poller thread: the arrival gate and its outcome, drain and release of the queue on each arrival and duty cycle (`dutyCycle`, the poller's after-poll hook via `ArtioMarketAcceptor.throttleDutyCycle`), disconnection, and venue logouts asked from other threads (`requestVenueLogout`). Each session registers a `ThrottleHost` (the acceptor's `FixThrottleHost` for FIX; T-0438) and its messages reach it as `QueuedRequest`s. |
| `ArtioSessionSink` | Package-private (T-0438, Feature 042 design §4.2): a FIX session's `OrderEntrySink`; sends each report at once on its Artio session through `OeOutboundSender`, and the `OrderMassCancelReport` from its view (T-0182: in the session's dialect). `ArtioSessionSinks` keeps one per Artio session for the outbound poller's thread. T-0181: `OeOutboundSender` encodes and frames each send in its session's dialect (`OeSessionDialects`); a drop-copy session's reject names drop copy's own dialect (T-0182). |
| `AuthFailureThrottler` | Tracks consecutive authentication failures per SenderCompID and enforces lockout after |
| `BreachCounter` | Feature 027 Rule RL-18: a session's throttled messages in a rolling window of one-second slots. |
| `LogonGates` | Public (T-0438, Feature 042 design §3.2): the logon-time admission gates every order-entry protocol applies (recovery, overdue GTD expiry, quiescence, pending cancel-all, RFQ withdrawal), each answering with a `Cause`; `ArtioMarketAcceptor` holds them and logs out a refused FIX logon. |
| `OrderEntryProtocol` | Public (T-0438): FIX or FIXP, the protocol of a session (Feature 042 SET-1) and of a `QueuedRequest`. |
| `OrderEntrySink` | Public (T-0438, Feature 042 design §4.2): where a session's reports go, whatever its protocol: `report`, `cancelReject`, `massCancelReport` with the event's journal shard and position (`NO_SHARD` for the session layer's own), `isLive`, `participantCompId`. `ArtioOutboundEventPoller` resolves one per event (`setOrderEntrySinks`, `setOfflineSinks`; FIX's by default; T-0439: `addOrderEntrySinks` adds another protocol's, after FIX's by session id and before them by participant and offline, its sink of a participant with no live session being the session held offline). |
| `QueuedRequest`, `ThrottleHost` | Public (T-0438, Feature 042 design §4.3): one inbound request as the throttle sees it (frame, protocol, `MsgType`, FIXP number), and a session's side of the throttle. |
| `OrderEntrySessions`, `ArtioOrderEntrySessions` (package-private) | Public interface (T-0443, Feature 042 design §6, SET-2, SET-3): another protocol's session registered as the FIX acceptor registers an order-entry session (`ArtioMarketAcceptor.orderEntrySessions()`): a session id from the acceptor's allocator, which skips the ids so held; its registry binding, participant id and rate-limit state; the throttle's arrival gate and step-11 outcome per message (`Registration.arrive`, `afterMessage`, the gate's `PASS`, `QUEUED` or `TAKEN`); at its end the queue discarded (RL-17), the id released and cancel on disconnect. |
| `fixp.Sofh` | T-0432 (Feature 042 FXS-2): the Simple Open Framing Header: a frame's length once whole, `INCOMPLETE`, or `INVALID` (another encoding type than SBE 1.0 little-endian, a length under the SOFH and SBE headers or over the maximum frame); writes a header. |
| `fixp.FixpMessageStore`, `fixp.RingFixpMessageStore`, `fixp.InMemoryFixpMessageStore`, `fixp.MappedFixpMessageStore` | T-0432 (Feature 042 design §3.4, §3.6): a FIXP session's outbound messages numbered from 1 and kept for retransmission up to the retention (count and bytes, the oldest evicted first, one evicted unwritten logged WARN and counted), the highest number written, the end-of-day cut of what was written, and the highest journal position per shard (`holds`). One ring implementation over three buffers, on the heap (Topology A) or in a mapped file (B and C) that reopens with its geometry and reconciles its last position; an unwritten eviction goes to a `fixp.FixpEvictionListener` (WARN by default). Not thread-safe: the FIXP session's lock guards every call (T-0442). |
| `fixp.FixpSessionState` | T-0432 (Feature 042 FXS-5, SEQ-3): a configured session's FIXP status, current and used session ids (cleared at the end-of-day cut), `nextExpected`, `highestAccepted` and keepalive, in memory or a mapped file; `begin` supersedes the current FIXP session in a crash-safe order. |
| `fixp.FixpFiles` | T-0432: the FIXP files' places under the session persistence path (`fixp/<client-comp-id>/state.dat`, `.../<uuid>.dat`); refuses a CompID that cannot name a directory. |
| `fixp.FixpAcceptor` | T-0442 (Feature 042 design §3, §7; tech design decisions 2, 3): the binary acceptor, a non-blocking server socket and its connections on one `Selector` taken with `selectNow(Consumer)`; `poll()` accepts, then gives each connection one bounded turn (reads, the store at its cursor, the timers). Runs on the order-entry library poller's thread (wired by T-0439, `market-app`'s `FixpConfiguration`). `endOfDay()` clears the used ids and cuts what was written; `requestEndOfDay()` (T-0439, any thread) has the next poll make it; `remove(compId)` (T-0439, any thread) marks a session removed, refused at Negotiate and Establish, and the next poll ends its connection (Terminate, `SESSION_REMOVED`). `bind` may run on another thread while it polls (a cold spare named active). |
| `fixp.FixpConnection` (package-private) | T-0442: one connection's state machine (connected, negotiated, established, closing, closed) and I/O: SOFH framing, the session messages, Idempotent inbound sequencing (`nextExpected`, `highestAccepted`, NotApplied for a gap, stored and numbered, duplicates dropped), the Recoverable live cursor, retransmission (Retransmission, the messages marked `possRetrans`, then a Sequence), the graceful finish, keepalive, the negotiate, establish and keepalive timeouts, the slow consumer. Allocates nothing per message once established. |
| `fixp.FixpEstablishment` (package-private) | T-0442 (FXS-4 to FXS-8): Negotiate and Establish, each refusal with its standard code and design §3.2's text, the logon gates through `LogonGates`. |
| `fixp.FixpSession` | T-0442: a configured session on the binary port: its `SessionInfo`, its `FixpSessionState`, the current FIXP session's store and lock, the connection attached. `append` numbers, writes the venue header (`fixp.FixpOutboundHeader`) and stores under the lock; `negotiate` supersedes the FIXP session, carrying the unwritten messages over. |
| `fixp.FixpStores` | T-0442: where state and stores come from, on the heap (Topology A) or mapped under the session persistence path (B, C). |
| `fixp.FixpAuthenticator` | T-0442 (tech design decision 14): `<client-comp-id>[:<password>]` credentials through `PasswordAuthenticator` and `AuthFailureThrottler`. |
| `fixp.FixpSettings`, `fixp.FixpSessionListener`, `fixp.FixpApplicationHandler`, `fixp.UnsupportedMessageReject` | T-0442: the acceptor's settings (bound by T-0439 from `market.order-entry.fixp`), the established and ended callbacks (T-0443 hangs cancel on disconnect on them), the application-message hook, and the BusinessMessageReject (unsupported message type) of a message the venue does not take (APP-5; T-0433: on the generated codec, and the catalog's refusal with its text). |
| `fixp.FixpOrderEntry` | T-0443 (Feature 042 design §3.3, §4.3, §6; tech design decisions 9, 13, 15): the acceptor's handler and listener in front of the request handler. At each Establish the configured session is registered through `OrderEntrySessions`; each application message (templates 1 to 4 weighed as `D`, `F`, `G`, `q`) passes the throttle's gate, a queued one held as queued (`FixpSession.queued`), a released one applied and a rejected one answered through `fixp.FixpThrottleReplies`; the throttle's disconnect is a Terminate (`Rate limit exceeded`). At each end of an established connection the queue is discarded, `highestAccepted` falls back to the highest applied or rejected, and cancel on disconnect runs. Gives the outbound poller each session's sink by session id (an atomic array over the 16-bit ids) and by CompID (T-0439 composes them with FIX's). |
| `fixp.FixpSessionSink` (package-private), `fixp.FixpReportEncoder`, `fixp.FixpThrottleReplies` | T-0443 (RTX-4, RTX-6): a FIXP session's `OrderEntrySink`: under the session's lock, a journal event at or below its shard's stored position is skipped (`FixpSession.ALREADY_HELD`), else it is encoded by the sink's own `FixpReportEncoder` (`fixp.SbeReportEncoder`, T-0433) and appended; live while a connection is established, so that a session with none is reported to as one held offline. `FixpThrottleReplies` is the throttle's reject and warning on FIXP (T-0433: each type's FIX-counterpart reject, from the frame; and the catalog's refusal before the throttle counts a message). |
| `OrderEntryCore`, `OrderEntryOrigin`, `RejectSink`, `ArtioOrderEntryCore` (package-private) | Public seams (T-0433, Feature 042 design §4.1, tech design decisions 7, 8): the order-entry core both protocols share, from a request's view to matching (`ArtioMarketAcceptor.orderEntryCore()`): the translator's view entries (`ArtioFixTranslator.newOrder`, `cancel`, `cancelReplace`, `massCancel`, each after FIX's decoding), the order id, the dispatch, the mass-cancel flow (moved from the acceptor, T-0041's semantics unchanged; a deferred report to the requester's sink: a FIX session's while logged on, another protocol's the one it asked through, which stores it offline), the throttle's reject per type (`rejectThrottled`, FIX's too). `OrderEntryOrigin` is the session as the core knows it; `RejectSink` the order-entry half of `RejectionCallback`. `CancelRejects` is public, so each protocol builds the same cancel reject. |
| `fixp.FixpOrderRequests`, `fixp.SbeRequestViews`, `fixp.SbeChars`, `fixp.SbeExecInst` (package-private), `fixp.FixpRejectSink` (package-private) | T-0433 (Feature 042 design §5, APP-2, APP-3, APP-5, THR-2): the FIXP request handler and the throttle's replies: templates 1 to 4 read in place as the order-entry views (a digit's value or a character's code for each enumeration, as FIX's decoder; absent at 0 or null), handed to the core with the session's origin; the rejects written in the venue's schema echoing the request (`FixpRejectSink`), a reject not stored leaving the message unaccepted; a block shorter than its template's a decoding error; a template that is not a request a BusinessMessageReject. |
| `fixp.SbeReportEncoder`, `fixp.FixpFieldLimits`, `fixp.FixpEvictionWarning` (package-private) | T-0433: the outbound application messages (ExecutionReport, OrderCancelReject, OrderMassCancelReport, BusinessMessageReject) from the report views, each field when and as FIX 4.4's encoder writes its tag; the venue's values the fixed-length fields must hold (refused at start-up with FIXP enabled, T-0439); the eviction WARN naming an ExecutionReport's ExecID. |
| `BestPriceCache` | Per-instrument best bid/ask cache. Updated from PriceReference events (eventType=3). |
| `CancelOnDisconnectHandler` | Encapsulates cancel-on-disconnect (CoD) logic invoked by |
| `CertificateCompIdValidator` | Validates that the client certificate CN matches the FIX SenderCompID when mTLS is enabled |
| `CinbBestPriceMonitor` | T-0046 — Runtime enforcement of FIX `ExecInst='d' (CINB / Cancel If Not Best)`. On each best-price change it reads only the instrument's CINB orders, from `OrderContextStore`'s CINB index (T-0346), never the whole store. |
| `DailyVolumeRecord` | Tracks daily cumulative filled quantity and notional for a single |
| `DailyVolumeStore` | Tracks daily cumulative filled quantity and notional per (accountId, instrumentId) pair. T-0307: written by the outbound poller (fills) and the RFQ response poller (RFQ legs); records in a copy-on-write map, a lock on a miss only. T-0523 (ADR 061): reset at each shard's `DAY_CLOSED` with outcome closed, not by the end-of-day run: `resetInstruments` (the rows of the shard's instruments) on a matching cluster, `resetAll` off one. |
| `DealerListLoader` | Loads per-instrument dealer allowlists (CompIDs) for the gateway's RFQ terms. T-0310: no dealer ids. |
| `DropCopyPairer` | T-0606 (ADR 064 section 3): pairs a trade's two fill records (same fill id; of one command on a cluster, of one instrument off one) into one `DropCopyReport`, whatever their firms; every field from the records, the account's name from membership. Fed by one thread: the role's reader or a gateway's outbound poller. Replaces `TradePairingCoordinator`. |
| `DropCopyReport` | T-0606: one kept trade: the paired `DropCopyTradeRecord`, its `reportId` (571 and 17: the first leg's `ExecID` on a cluster, the fill id off one, `R` and the trade id for RFQ), its real time (for `PossResend`), instrument and `TradeDate`. |
| `DropCopyService` | T-0606 (ADR 064 sections 3 and 4): the window, the sessions and the `drop-copy-sender` thread, the same in the drop-copy role and in a gateway off a cluster. Each session gets only its firm's trades; at Logon a News message and the default subscription; a TradeCaptureReportRequest answered by an AQ and a snapshot; `PossResend` marking; a session that falls out of the window logged out. Replaces `DropCopyDispatcher`, `DropCopySessionState` and `DropCopyConsumerThread`. |
| `DropCopySessionHandler` | T-0606 (ADR 064 section 2): the drop-copy role's Artio session handler: takes a session only if it is a drop-copy session of one of the partition's firms; a TradeCaptureReportRequest goes to `DropCopyService`, any other application message gets a BusinessMessageReject. |
| `DropCopyWindow` | T-0606: the reports kept, each at a place that never changes, let go once their `TradeDate` is before the window's earliest date (the earliest current trading date among the instruments and the `replay-days` − 1 dates of kept reports before it). |
| `DropCopyTradeRecord` | T-0307: also `mechanism` (`ORDER_BOOK`, `RFQ`), `matchId` (TrdMatchID 880) and `secondaryExecId` (527, RFQ); a side's `orderIdText` (an RFQ side's `R<n>-1` / `R<n>-2`). Immutable snapshot of a paired trade, queued for delivery to drop |
| `DuplicateEventFilter` | Per-session duplicate event detection using `eventSeqNo` from `MatchingEvent`. |
| `EventLogCatchUpReader` | (T-0378: applies events through `ArtioExecutionReportBuilder.rebuild`, which leaves pending requests as the context log left them, and skips refusals of requests. T-0389: before moving rebuild-from to reported it records each order it changed through `OrderContextStore.fillStateRebuilt` (a FILL_STATE record as of reported; T-0182: both only in `complete()`, after the check of moved participants, so a refused start changes neither), and it applies an order's events only after `MutableOrderContext.fillStateAsOf()`, so a restart between the two applies none twice. T-0402: then it registers every closed order held, rebuilt or replayed closed, for the retention (`OrderContextStore.closedOnRestart`), so it is released as a live-closed order is.) On startup (Topology B/C): reads the matching-layer event log from the last watermark position |
| `ExecIdGenerator` | Generates monotonically increasing ExecID (FIX tag 17) values as decimal strings, for the reports that have no output record (an order status, a suspended order's report) and where matching is not a cluster. T-0511: the report of a cluster event takes its `ExecID` and its trade id from the event's record (`ArtioExecutionReportBuilder.derivedExecId`, `tradeIdText`, `VenueIds`; `modules/market-cluster.md` §2). |
| `ExecInstCancelReplacePolicy` | Policy applied when an inbound `OrderCancelReplaceRequest (35=G)` |
| `ExposureReleaseHandler` | Releases open-order exposure from `OpenOrderTracker` and |
| `FileReferencePriceStore` | CSV-backed implementation of `ReferencePriceStore`. |
| `FirmConfigLoader` | Loads firm and session configuration from a JDBC source at startup. |
| `FirmDailyVolumeStore` | Aggregates daily cumulative fills per (firmId, instrumentId) pair. |
| `FirmOpenOrderTracker` | Rule N-2F: per-firm aggregate open exposure tracker. |
| `FirmPositionStore` | Aggregates cumulative filled quantity per (firmId, instrumentId) pair, summing fills from |
| `FixSpecRejectCodeMapper` | FIX-spec-correct default mapping for `RejectCause` to |
| `GtdExpiryMonitor` | Dedicated low-priority thread that monitors GTD order expiry times and synthesizes |
| `InboundOrderContext` | Package-private: the acceptor's pre-scan of an inbound order-entry message (ClOrdID, OrigClOrdID, Symbol, Side, and since T-0375 QuoteReqID 131, QuoteID 117) for the rejects it sends. A throttled mass cancel is answered from its dialect's view (`ThrottledMassCancel`, T-0487). Moved out of `ArtioMarketAcceptor` unchanged (T-0375). |
| `JdbcReferencePriceStore` | JDBC-backed implementation of `ReferencePriceStore`. |
| `KillSwitchRegistry` | Thread-safe sets of blocked sessions, firms, and accounts. |
| `LastTradePriceCache` | Per-instrument last trade price cache with venue segmentation (CLOB vs RFQ). Feature 018. T-0307: `updateRfq` called by `RfqTradeDownstream` once per RFQ trade; entries in a copy-on-write map, each price written by one poller. |
| `LimitResolver` | Evaluates the precedence chain and returns the effective limit for a given |
| `LimitType` | Risk limit type discriminator for the five-level precedence chain in `LimitResolver`. |
| `MarketStateManager` | Shared open/closed flag for the market. |
| `MassCancelTotalAffectedSemantics` | Semantics applied to `TotalAffectedOrders (tag 533)` on the |
| `MatchingDispatchFailureHandler` | T-0150 — turns a failed matching dispatch (shard queue full) into a |
| `MessageWeightTable` | Immutable lookup table mapping FIX `MsgType` string to a consumption weight used by the |
| `MutableOrderContext` | Mutable session-layer context for a live order. Wraps the immutable `OrderContext` from |
| `MutableRfqCommand` | Mutable POJO implementation of `RfqCommand` for FIX-to-domain translation. T-0310: also the client's id, a named dealer QuoteID, the CompID, the instrument terms and firms' facts, a risk answer. |
| `RfqCommandOutbox` | T-0310 (ADR 065 §2): one sender's commands to the RFQ engine that a full queue may not drop (a session's logon or logoff, a risk answer, an instrument closed or opened, `EOD_CUT`): kept in order and offered again by `flush`, never blocking. While the acceptor's outbox keeps any (`holdsKept`), a client's RFQ command from the library thread is refused "Venue busy". |
| `RfqEntryTerms` | T-0310 (§3): the interface the translators ask for the facts an RFQ opens under (instrument terms, firms' facts, relationships); `market-app`'s `RfqGatewayTerms` implements it. |
| `RfqRiskAnswers` | T-0310 (§6): on the response poller's thread, answers each `RISK_CHECK` with `RfqPreTradeRisk` (sessions found from the CompIDs) by a `RISK_ANSWER` through its outbox; counts a passed trade in flight until its `RISK_RESOLVED`; at start-up answers only the checks still unresolved at the journal's end. |
| `RfqIds` | T-0310, rewritten: what the gateway echoes, built from the journal's `PARTICIPANT` and `RFQ_CONTEXT` records and the events (`onJournaled`): CompIDs, each request's QuoteReqID, each quote's dealer QuoteID, each acceptance's QuoteRespID, each status request's QuoteStatusReqID and the QuoteID it named (`CLIENT_ID_STATUS_QUOTE_ID`, by the request's reference, the last 1,024). On the library thread, only the QuoteIDs and QuoteRespIDs each session sent (for the ClOrdID check), for one run. `clientIdRefusal` refuses an id over 64 characters or not ASCII. The venue's ids are the engine's; `RfqContextLog` is deleted. |
| `OeOrderMappings` | Package-private: `ArtioFixTranslator`'s static mappings of FIX order-entry values (side, order type, peg type, auction order types, feature catalog). Moved out of the translator unchanged (T-0375). |
| `OeRejectSender` | Package-private: the rejects `ArtioMarketAcceptor` sends (`ExecutionReport` rejects, `OrderCancelReject`, `QuoteStatusReport` refusals, `BusinessMessageReject`). Moved out of the acceptor unchanged (T-0375). |
| `OpenOrderTracker` | Tracks open order exposure per session for Rule R-2 (resting-order count) and Rule N-2 |
| `OrderContextLogWriter` | Chronicle Queue-backed writer and replayer for `OrderContextStore` state. Records: PUT, REMOVE, UPDATE_CLORDID, REPLACE (T-0286), and (T-0378) REQUEST (a cancel or cancel/replace accepted, written by `OrderContextStore.requestBegun` once applied and before the rename, from `MutableOrderContext.recordedRequest()`: the prior `ClOrdID`s, the peg and `ExecInst` values a refusal puts back, a replace's terms carrying those it applies, no exposure; replay restores them and the CINB index) and REQUEST_END (the order id, the request's `ClOrdID` and whether it was refused, written once the answer is sent; replay ends the request only if it is that one, and undoes a refused one), and (T-0389) FILL_STATE (the order id, cumQty, the two halves of the cumulative notional, leavesQty, the closed status and the journal position it is as of, written by the start-up rebuild; replay restores it through `restoreFillState`). An older reader skips them with a WARN. |
| `NewOrderBlocks` | T-0520 — the client block of the new order that the translator is accepting (`ClientBlock`, one for every order of the order-entry thread), and its way to the matching shard. `make` builds it before the pre-trade checks count the order, and refuses one that does not fit a log entry (the translator rejects with `RejectCause.ORDER_TOO_LONG`). `dispatch` sends the new order's command with it (`SessionDispatcher.dispatch(command, block)`); `sendSuspended` sends a suspended order's entry, and on failure has `MatchingDispatchFailureHandler.onSuspendedDispatchFailure` drop and refuse the order. `ArtioMarketAcceptor` gives it the dispatcher (`via`) |
| `OrderContextStore` | Thread-safe map of orderId to `MutableOrderContext`, with a |
| `OrderEntryAuthenticationStrategy` | Artio replacement for the former QFJ `ForceLogoutIoFilter`. T-0129 Slice 3 — runs. T-0439 (Feature 042 SET-1): `setOtherProtocol` refuses a session configured for FIXP before its password is checked, uncounted. |
| `OrderIdAllocator` | Venue-wide allocator for the lower-48-bit counter portion of an |
| `OrderIdSource` | T-0149 / ADR-022 — the lower-48-bit order-id counter source for the |
| `OrderToTradeMonitor` | Per-session rolling-window order-to-trade ratio (OTR) tracker using a pre-allocated circular |
| `ParticipantIdAllocator` | Venue-wide allocator that maps a FIX `senderCompID` (stable across |
| `PasswordAuthenticator` | Verifies FIX Password (tag 554) against bcrypt hashes from the `market_sessions` JDBC table. |
| `PendingCancelAllRegistry` | Tracks sessionIds with in-flight `CancelAll` commands. |
| `PendingMassCancelRegistry` | The `CONFIRMED` mass cancels whose reports wait. Each entry is known by itself, never by its ClOrdID (T-0487): order ids map to it, it holds its requester, and whoever answers claims it first |
| `MassCancelFlow` (package-private) | T-0487 (Feature 040 §6.3): a mass cancel from its translated request to its report, for every protocol: the order of the checks, the one filter (type, side, instrument), each refusal's answer, and at most one answer whatever fails. `ArtioOrderEntryCore` gives it what step 11 lets through. It returns `false` when the request's own immediate report was not stored. FIXP accepts a request by that and `FixpRejectSink.failed()`, not by the session's `storeFailed()` |
| `MassCancelReader` (package-private) | T-0487 (Feature 040 §6.3): reads a mass cancel's view into a `MassCancelRequestDescriptor`, during its callback on FIX, in the order of the checks, each value once and each text copied before the next. A view that fails, with an `Error` too, is a failed request |
| `MassCancelRequestDescriptor`, `MassCancelInstrument` | T-0487: a mass cancel as the platform reads it, and what it names (none, known, unknown, conflicting, badly named). One that cannot be read is given back as failed, so that step 11 counts it before it is answered |
| `MassCancelUnknownInstrument` | `REJECT` or `ACCEPT`: `market.session.mass-cancel.unknown-instrument` (T-0487), set with `ArtioMarketAcceptor.setMassCancelUnknownInstrument` |
| `ThrottledMassCancel` (package-private) | T-0487: the answer to a throttled FIX mass cancel, from what its session's dialect reads and not from the acceptor's scan |
| `fixoe.plugins.FieldWalk`, `MassCancelDecoder`, `RefusedFields` | T-0487: shared by the FIX dialects. The walk reads a message to its end, with each version's data fields, and reports malformed fields. The decoder is a mass cancel's. The refused fields come from each version's resource file (`fix44-refused-fields.txt`, `fix50sp2-refused-fields.txt`) |
| `PendingRequestCodec` | T-0378 — an order's pending cancel or cancel/replace request as the context log's records carry it (Topologies B and C): the request's `ClOrdID` and the order's before it, the overrides a refusal puts back, a replace's terms. Little-endian, strings as a length (short) and ASCII bytes. A recovered request has no exposure to undo. (Until T-0513 it was also the session journal's record of a request for the spare; the journal, `SessionJournalRecords` and `OrderContextCodec` are removed.) |
| `PositionFillHandler` | Updates `PositionStore` and `DailyVolumeStore` on every fill; T-0307 `onRfqTrade` for each RFQ leg, on the leg's account |
| `PositionRecord` | Tracks cumulative filled quantity for a single |
| `PositionStore` | Tracks cumulative filled quantity per (accountId, instrumentId) pair across all trading sessions. T-0307: two writer threads; copy-on-write map as `DailyVolumeStore`. |
| `PreTradeValidator` | Applies business-rule pre-trade checks in the defined order (step 0 + 29 steps). |
| `PresetRejectCodeMapper` | Per-venue `RejectCodeMapper` (T-0054 Phase 3 / ADR 021) composing |
| `QuiescenceMonitor` | Tracks conditions for planned-update quiescence gating. |
| `RateLimitAction` | Feature 027: the throttle action, `REJECT`, `DROP` or `QUEUE` (T-0375). |
| `RateLimitChecker` | Feature 027: the arrival-order gate (`gate`), the step-11 check for every order-entry type (`check`: bucket, action, queue bounds, breach count, warning, then OTR on 35=D and 35=G), and queue expiry (`expired`); records the outcome on the session's context (T-0375). |
| `RateLimitConfigReloader` | Feature 027 / 039: copies runtime changes of the `RateLimitKeys` into `RateLimitSettings` or a session's `SessionRateLimitOverride`. |
| `RateLimitKeys` | Feature 027 / 039: the runtime keys, venue (`rate-limit.enabled`, `rate-limit.session.*`, `rate-limit.warning-threshold-pct`, `rate-limit.otr.*`) and per session (`rate-limit.sessions.<sender>:<target>.<field>`, typed `String`, `inherit` for the venue default; record `SessionKey`). |
| `RateLimitKeysRegistrar` | Contributes `RateLimitKeys` to the `ConfigKeyCatalog`. |
| `RateLimitMetrics` | Feature 027 Rule RL-9: the per-session rate-limit metrics as an interface; `NOOP` records nothing. |
| `RateLimitRanges` | Feature 027: the settings' ranges, checked at boot and at runtime. |
| `RateLimitSettings` | Feature 027: the throttle's venue defaults, runtime-adjustable, with one generation per concern and a separate test-reset generation (`requestTestReset`); nested record `Defaults`. |
| `ReferencePriceStore` | Interface for persisting and loading per-instrument reference prices across restarts. |
| `RejectCodeMapper` | Maps a semantic `RejectCause` to the FIX-wire `OrdRejReason` |
| `RejectCodePreset` | Enumerates the named per-venue reject-code presets shipped with |
| `RiskConfig` | Global-level risk limit defaults from `market.risk.*`. Immutable value object |
| `RiskConfigReloader` | Runtime reload entry point for global risk limits. |
| `RiskKeys` | Typed `ConfigKey` constants for venue-wide risk limits. |
| `RfqTradeDownstream` | T-0307 (ADR 049): an `RfqTradeListener` that, for each paired RFQ trade, updates positions and daily volume per leg, the RFQ last price once, and fans one `DropCopyTradeRecord` (requester as aggressor) to both firms' drop-copy sessions. |
| `RfqTradeListener` | T-0307: told by `ArtioRfqResponsePoller`, on its thread, of each `TRADE_EXECUTED` leg and `EOD_CUT` as read (`onJournaled`) and of each trade once both legs are read (`onTrade`, an `RfqTrade` with each side's OrderID, ClOrdID and CompID). |
| `RiskKeysRegistrar` | Contributes `RiskKeys` constants to the `ConfigKeyCatalog`. |
| `SessionAdminCommandHandler` | Implements com.soliscode.market.api.AdminCommandHandler for the session process. |
| `SessionDispatcher` | Routes encoded `MatchingCommand`s to the correct sequencer `Transport` endpoint |
| `SessionEventLogWatermark` | Durable record of the last matching-layer event log position processed by the session layer. |
| `SessionOutboundWriter` | T-0152 / T-0204 / T-0255 — the single legal gateway for outbound `Session.trySend`, `FixLibrary.poll`, `FixLibrary.initiate` and session disconnects. |
| `SessionOverrideField` | Feature 027: the ten runtime-adjustable per-session fields: key suffix, parse and range check of the text value, apply. |
| `SessionRateLimitContext` | Feature 027: one session's throttle state (effective settings, bucket, queue, breach counter, warning, OTR monitor) and the throttle's outcome for the message being processed (`Outcome`: `NONE`, `HELD`, `DROPPED`, `REJECTED`, `DISCONNECT`). Poller thread only. |
| `SessionRateLimitContextFactory` | Creates each session's `SessionRateLimitContext` at logon, whatever the master switch says; warns of capacities below the largest weight. Nested record `ExtensionDefaults`. |
| `SessionRateLimitOverride` | Feature 027 Rule RL-3: one session's overrides, any field `null` to inherit, runtime-mutable with per-concern generations; nested record `Values`. |
| `SessionRateLimitOverrides` | Feature 027: the configured sessions' overrides keyed by CompID pair. |
| `SessionRegistry` | Maps session SenderCompID/TargetCompID to firmId and session. T-0439: each `SessionInfo` carries its `protocol` (`SessionProtocol`, FIX by default). |
| `SessionThrottleSettings` | Feature 027: a session's effective throttle settings, resolved field by field from its override and the venue defaults. |
| `SessionTradingStateCache` | Cross-session-readable cache of per-instrument trading state (phase and circuit breaker status). |
| `ThrottleCause` | Feature 027 Rule RL-6: why the throttle rejected a message, with each cause's `Text`, the disconnection suffix and the Logout text. |
| `ThrottleQueue` | Feature 027 Rules RL-14, RL-15: one session's ring of 2,048-byte slots holding copies of over-limit messages in arrival order; grows once on a runtime raise, never shrinks. |
| `WeightedTokenBucket` | Per-session continuous fractional token bucket (Feature 027). A runtime change keeps its tokens, capped at the new capacity; `reset()` fills it. |
| `features/SessionMsgTypeFeatureMap` | Static immutable lookup from FIX `MsgType` (the value of tag 35) to |
| `dialect/SessionDialectResolver` | Resolves an inbound FIX session's bound plugin at Logon time. T-0181: checks a [`DialectIdentity`] (format id, `BeginString`, `ApplVerID`), so the market-data and the order-entry paths each have an instance over their own registry. |
| `dialect/DialectIdentity` | T-0181: what the resolver checks a Logon against, built from either manifest type. |
| `fixoe/OeSessionDialects` | T-0181 (Feature 040 Rules NEG-1, NEG-3, NEG-5, design §6.1): each order-entry session's dialect. At Logon (engine framer thread) it decides the dialect, refuses one that cannot be bound (no session dictionary for its `BeginString`, or FIXT.1.1 with an ApplVerID other than 9), and records it by connection id; at a hand-over (library poll thread) it binds the Artio session id to the connection's record, else keeps the binding it holds, else gives it the participant's current dialect (`currentDialect`: the mapped one if it can be bound, else the default). T-0182: a session whose version is not its dialect's is refused, and `forSession` returns `null` for it, so nothing is decoded or sent on it until a Logon of its version. `dropCopyDialect` is drop copy's own FIX 4.4 dialect. Copy-on-write table, read by the sending threads with no lock or allocation; the default dialect is held as no entry, and each binding to another is logged at INFO; the switch is fixed at start-up. |
| `fixoe/OeSessionSetup` | T-0182 (ADR 052): made once, and shared by the engine, the library, the dialects, the lookups and the daily reset: the FIX versions order entry accepts, the session keys, and how a session's version is read. Every process uses `byVersion` (FIX 4.4 and FIXT.1.1, the venue's key): `oneVersion` was for a process with session replication, which T-0513 removed. |
| `fixoe/VersionedSessionIdStrategy` | T-0182 (ADR 052): the order-entry session key with the `BeginString`, kept as the key's local location id and never sent. |
| `FixtEncodedMessage` | T-0182: `OeOutboundSender.sendEncoded` on a FIXT.1.1 session: a generated FIX 4.4 encoder's body, adapted to SP2 (`y`, `d`) and framed with `1128=9`. Every encoder sent on an order-entry session goes through `sendEncoded`, and a test fails on a direct send. |
| `RelatedSymbolsParser` | T-0182: reads `R` and `AG` entry by entry: with the FIX 4.4 groups, or by tag on a FIXT.1.1 session, where an SP2-only field would end an entry. |
| `OfflineSessions`, `SequenceResets`, `DailySequenceReset` | T-0182: only a participant's current session is held or looked up. The sessions awaiting their first Logon after the daily reset are kept by CompID and version, and the reset goes by session id, so it covers every version's. |
| `OeSessionBinding` | T-0181: binds the order-entry library's sessions only (the drop-copy library shares the acceptor, with overlapping ids): its acquire handler marks each session it hands over, by id and object. Also the dialect's refusals: an `ApplVerID (1128)` other than a FIXT.1.1 dialect's (`OeApplVerIdValidator`, `373=18`) and an order-entry message type the dialect does not declare (`35=j`, `380=3`). |
| `OeApplVerIdValidator` | T-0181 (Rule NEG-4, DIC-4): the session `Reject (35=3)`, `371=1128`, `373=18`, of an unsupported `ApplVerID` on a FIXT.1.1 dialect's session; the pattern of the market-data `MdApplVerIdValidator`. |

## 6. Key Flows

### 6.1 Inbound order (happy path)
`FixEngine` (TCP) -> library poller -> `ArtioMarketAcceptor.onMessage`
-> feature-catalog gate -> `ArtioFixTranslator.translateNewOrder`
(validation, rate limit, context `put`) -> `dispatchMatching`
(participantId stamped) -> sequencer/matching.

### 6.2 Outbound ER
Matching event -> `ArtioOutboundEventPoller.route` (sessionId
resolution + ADR-020 identity-validated fallback) ->
`ArtioExecutionReportBuilder` (context-enriched) ->
`SessionOutboundWriter.send` -> downstream listeners.

### 6.3 Disconnect / CoD
`onDisconnect` -> displacement check -> `CancelOnDisconnectHandler`
(participant-aware open-order count; CancelAll dispatch; pending-gate
registration ONLY if dispatched) -> CANCELLED events clear the gate by
participant CompID.

### 6.4 Recovery (Topology B/C)
`OrderContextStore.replay()` (full rebuild, P-08) ->
`EventLogCatchUpReader` from `SessionEventLogWatermark` -> logons gated
until both complete (`setRecoveryComplete`).

## 7. Cross-references

ADR-020 (restart routing), ADR-022 (order-id allocation), ADR-023
(participant ids), ADR-032 (Artio persistence mode; archive deferred to
T-0123), ADR-033 (MD fan-out). Work items: #129 (Artio migration
slices), #135 -> #152 (outbound writer), #148/#149 (restart), #150
(backpressure), #151 (store threading), #155 (lifecycle hardening),
#157/#160 (open flake hunts), #123 (logon-window fix).

## RFQ lists (T-0355)

Feature 011 design "Lists", Rule RF-LS; api-contracts "RFQ over FIX 4.4", "Lists".

- **Decoding.** `ArtioFixDecoders.QuoteRequestAcceptor` and the dealer's `QuoteRequestRejectAcceptor` read NoRelatedSym (146) with Artio's `OtfParser` given a `LongDictionary` of the whole FIX 4.4 group tree (`FixGroupFields`, built from the venue's `/artio/FIX44.xml`, Parties nested), so each line arrives between `onGroupBegin` and `onGroupEnd`. A single request decodes as before.
- **Translation.** `ArtioRfqListTranslator` (used by `ArtioFixTranslator.translateQuoteRequest` for 146 ≥ 2; `setListSettings(maxLines, rejectWholeList, wholeListInvitation)`) makes every check before any answer: the request-level ones (role, the entries read, `max-lines`, an instrument on two lines, the QuoteReqID), each line's as a single request's, then the throttle once and `RfqIds.openList`. A refusal of the whole request is one QuoteRequestReject naming every line (`RejectionCallback.rejectQuoteList`); line refusals under `INVALID_LINES` are sent only after the command reaches the engine's queue.
- **Ids.** `RfqIds.openList` takes the list's id and its lines' ids from the RFQ id counter; the requester's QuoteReqID names the list (`requesterList`), each line's `Rfq` record its list (`listId`), a dealer's `L<n>` the list (`dealerList`, `RfqList.lineOn(instrument)`), and `dealerQuoteReqId(rfqId)` gives the QuoteReqID a dealer sees. A list is forgotten as one unit. The RFQ context log keeps it as one record (`RECORD_LIST`: the list's id, the invitation mode, the requester, each line's id, instrument and side). *(T-0310: the engine gives the list's and lines' ids; `RfqIds` learns the list from the journal, the invitation mode from a grouped invitation; the context log is gone.)*
- **Named dealers (T-0379).** After the QuoteReqID check, `ArtioRfqListTranslator.namedDealersRefusal` refuses the list as a whole when lines with well-formed Parties name different firms (`PartiesReader.namesTheSameAs`, any order, each once; 99, "Lines j and k name different dealers") or more than `market.rfq.max-dealers` (8); a line with malformed Parties stays a line refusal. Each command line carries its place in the request (`MutableRfqCommand.addLine(..., number)`).
- **Dealers' messages by `L<n>`.** A Quote names its line by the list's id and its Instrument; a pass of several lines is one DEALER_PASS command with a `lines` group; Cancel All and QuoteStatusRequest naming the list carry its id as `rfqId`.
- **Outbound.** `ArtioRfqResponsePoller.setPerLineListId(boolean)`: a `PER_LINE` invitation of a list's line carries RFQReqID (644) `L<n>`; every message to a dealer about a line of a list opened under `WHOLE_LIST` carries `L<n>` as QuoteReqID.


## What losing dealers learn (T-0314)

Feature 011 design "What losing dealers learn"; api-contracts "What losing dealers learn". The RFQ
engine decides who is told what; the session layer writes it. `ArtioRfqResponsePoller.buildDealerNotice`
writes a cover or done-away notice (QuoteRespType 4 or 5, `QUOTE_RESP_COVER`, `QUOTE_RESP_DONE_AWAY`)
with the event's price, when above 0, as Price (44), the traded price under dealer-feedback `BEST`,
and never BidPx or OfferPx; a counter (2), since T-0357, carries Price (44), Side (54) and OrderQty (38),
and BidPx (132) and OfferPx (133) only on a two-way counter journaled before T-0312. Entries
written before T-0314 carry no price on 4 or 5, so a resent or restart-read notice is as it was sent.
T-0312: with the traded price, Side (54) the side the requester traded, for an event of this run or
journaled from schema 15 on.

## Two-way requests and size disclosure (T-0312)

Feature 011 design "Two-way requests and size disclosure". `ArtioQuoteResponseTranslator.sideProblem`
refuses a hit's or counter's Side (54) by BusinessMessageReject (missing on a two-way request 380=5; not 1
or 2 there, or not a one-way request's own, 380=0), before the QuoteRespID is claimed, and the command
carries the side named in `responseSide`; a counter's price and tick check follow that side
(`tradeSide`). `ArtioRfqResponsePoller` leaves OrderQty out of an invitation flagged
`RfqEvent.INVITATION_SIZE_HIDDEN`, writes BidSize and OfferSize on a status answer or a presented quote
only above 0, and Side (54) with a counter's Price on a dealer's status answer (`carriesTradedSide`:
schema version 0 or 15 on).

## Partial sizes (T-0358)

Feature 011 design "Partial sizes". `ArtioQuoteResponseTranslator` refuses a hit's or counter's OrderQty
(38) of 0 or less by BusinessMessageReject 380=0 (`ORDER_QTY_NOT_ABOVE_ZERO`), before the QuoteRespID is
claimed, and passes OrderQty on as the command's quantity (0 when absent), which the engine bounds. The
Quote's translation passes OrderQty alone as the command's quantity (it passed OrderQty else the larger
of BidSize and OfferSize), with BidSize and OfferSize as before, so the engine reads each side's size;
`sentSize` passes a size sent as 0 on as -1, apart from one not sent (0), and the engine refuses it on a
side the requester may take.

## Counters (T-0357)

Feature 011 design "Counters". `ArtioQuoteResponseTranslator` translates QuoteResponse (35=AJ) for
`ArtioFixTranslator` (whose `translateQuoteResponse` delegates to it; `ArtioMarketAcceptor` passes the
session's RFQ dealer id): a requester's hit, counter or pass, or a dealer's answer to a counter on its own
quote (1 accepts, 6 declines). It refuses a counter while `allow-negotiation` is off, and a counter's price
or side that does not agree, by BusinessMessageReject; a dealer's answer refused for its own state
(killed, a used QuoteRespID) by QuoteStatusReport 5 about its quote. `ArtioFixDecoders.QuoteResponseAcceptor`
reads Price (44) and Side (54). `ArtioRfqResponsePoller` writes the counter's notice, a re-quote's and the
counter reports' QuoteRespID (693), the dealer's accept's QuoteRespID on its fill, and Price (44) on the
dealer's status answer about its countered quote.

## RFQ disclosure (T-0313)

Feature 011 design "Disclosure models", Rule RF-AN; api-contracts "Who is named".

- **Who is named.** The RFQ engine decides; the session layer only names. `ArtioRfqResponsePoller.counterpartyPartyId(event)` turns a non-zero `RfqEvent.counterpartyId()` into the PartyID (448): participant id → CompID (`RfqIds`) → firm (`setFirms(...)`, from the session registry); the firm id when the CompID has a firm, else the CompID. A participant id with no CompID names no one, with a WARN once per participant. The poller keeps no decision of its own, so a resend, an offline fill and a fill read back after a restart name what the event says.
- **Parties (453).** One entry: PartyIDSource (447) `D` and PartyRole (452) `PARTY_ROLE_LIQUIDITY_PROVIDER` (35) for the dealer on every message to the requester, `PARTY_ROLE_ORDER_ORIGINATION_FIRM` (13) for the requester on the invitation (in each NoRelatedSym entry) and the dealer's status answer, `PARTY_ROLE_CONTRA_FIRM` (17) for the requester on the dealer's fill.
- **Drop copy.** `RfqTradeDownstream` marks a `DropCopyTradeRecord` `anonymous` when the requester's leg names no one. `DropCopyService` (T-0606; `DropCopyConsumerThread` before it) passes its session's firm to `ArtioTradeCaptureReportBuilder.build(record, recipientFirmId)`, which on an anonymous record leaves out the Account and ClOrdID of the side that isn't that firm's. OrderID and Side stay.

## What a gateway puts in a matching shard's log (T-0543)

The design is ADR 056, section 2, with "As built". On a transport that is not a matching cluster's, each of these does nothing (`Transport`'s defaults).

| Class | Responsibility |
|---|---|
| `SessionDispatcher` | Dispatches with the client's sequence number; `dispatchSession` gives each transport a session's logon or logoff once, though it may serve several slots; `dispatchSuspendedEnd` |
| `NewOrderBlocks` | `clientSequence`: the number of the client's message that the order-entry thread is translating, which every dispatch through it carries. `makeReplace` and `acceptedReplace`: a replace's command goes with a block of the order as the context holds it after the replace. `accepted`, `sendSuspended`, `acceptedReplace` take the value that the checks counted against the session's open exposure. `endCancelled`: a suspended order's end, once, with the cancel's `ClOrdID`. `named`: a cancel's command gets the cancel's own `ClOrdID` |
| `PreTradeValidator` | `lastSessionCounted`: what the last `validate` counted against the session's open exposure |
| `GtdExpiryMonitor` | A suspended good-till-date order is followed from its acceptance, and its expiry is an end entry, not a cancel; it holds no logon at recovery |
| `ArtioOrderEntrySessions`, `ArtioMarketAcceptor` | A session's logon entry at its registration and its logoff entry at its disconnect, before the cancel on disconnect, for FIX and FIXP. The acceptor gives the core each message's `MsgSeqNum`; `FixpOrderRequests` gives FIXP's sequence number |
| ~~`OrphanOrders`~~ | Removed by T-0513, with the handling of requests sent again after a takeover (below) |

`ArtioFixTranslator` and `ArtioMarketAcceptor` are at the file-length limit (2,000 lines): what this task adds to them is in `NewOrderBlocks` and `ArtioOrderEntrySessions`.

## A gateway reads its state back, and a participant logs on (T-0513)

On a matching cluster the session layer keeps nothing across a start that is not made from a shard's log. The design is ADR 056, sections 4, 5 and 7, with "As built: sections 4, 5 and 7". The steps of the read-back are driven from `market-app` (`GatewayReadBack`); this module builds the state from a replica's answer and handles each session's reports. Topologies A, B and C use none of it.

**Removed with ADR 043's session replication:** `SessionJournal`, `ReplicaRouting`, `OrphanOrders`, `OrderContextCodec`; the journal hooks of `OrderContextStore`, `SessionOutboundWriter` and `OeOutboundSender` (the follower-session writes among them); the Logon listener of `OrderEntryAuthenticationStrategy` (`setLogonListener`, `logonAccepted`); `ExecIdGenerator.raiseFloor`; and their tests (`SessionReplicationPiecesTest`, `OrphanOrdersClOrdIdTest`).

| Class | Responsibility |
|---|---|
| `ReadBackInstaller` (new) | Builds a gateway's state from a replica's answer: a context for each open order from its client block (terms, account, sender, peg values, the applied `ExecInst` flags, both `ClOrdID`s, quantities, the fills' value, whether it is suspended); the `ClOrdID` index with the used ones; each session's open exposure and resting-order counts from what was counted for each order; the good-till-date orders for the expiry monitor. No request is pending and every session is logged off. An open order whose instrument is not known stops the read-back. One thread, before the acceptor is bound |
| `WaitingReports` (new) | What the gateway knows of each session, in memory only: whether it has logged on since the start, the last record of each shard that the gateway itself sent it, and how many reports of its orders were read since and not sent. A session is off (its reports are counted, not sent), pending (its tail is being fetched and sent) or on. It goes from pending to on only on the routing thread, between two events, and only if nothing was counted since the tail's place |
| `SessionReports` (new) | What the acceptor does with a session's reports at its logon and logoff on a matching cluster: the waiting reports are fetched and sent, and only then is the session's logon entry sent to the shards. No session is held offline |
| `ArtioOutboundEventPoller` | With `WaitingReports` set, a report of a session that is not on is counted and not sent. `sendWaiting` sends a session its fetched tail on the poller's thread, in the output's order, each report as it was and with its record's `ExecID`, those at or before the gateway's fence record marked `PossResend=Y`; a FIXP session, which keeps its own reports, is given its tail before the gateway's first event. `ReplicaRouting`, the takeover's replay and the floors are gone |
| `ArtioMarketAcceptor` | `SessionReports` at a session's logon and logoff; sessions that log on after a read-back are numbered above a floor (the highest session number in the orders read back) |
| `ArtioExecutionReportBuilder` | Fills a report that is sent again from a context that is the order right after the event (the replica's tail has it); nothing is applied to the gateway's own context |
| `OeOutboundSender`, `SessionOutboundWriter`, `OrderEntrySink`, `ArtioSessionSink` | An `ExecutionReport` and an `OrderCancelReject` can be marked `PossResend=Y` (a report that the gateway before may have sent); a sink sends a cancel reject again |
| `ExecIdGenerator` | `under(identity)`: a gateway's own `ExecID`s are the identity of its fence record in shard 0, a full stop and a count from 1 (`<20 characters>.<n>`). An output record's `ExecID` has no full stop |
| `OrderContextStore` | A used `ClOrdID` that is read back and is not an open order's current one (a closed order's, or one before a replace) is kept for the `ClOrdID` retention from the read-back on. The spare's `put`/`remove`/rename without recording are gone |
| `MutableOrderContext`, `OpenOrderTracker`, `OpenOrderTrackers`, `RestingOrderCounts` | Setters for an order that is read back: its current and previous `ClOrdID`, and its exposure and resting counts at what was counted when it was accepted, with no limit applied |
| `OrderEntryAuthenticationStrategy` | The credential checks alone; the order-entry engine's strategy in `market-app` adds the dialect and, on a cluster, the gateway's Logon rule |

**One owner thread.** `WaitingReports` has no lock: the outbound poller's thread reads and writes all of it, and every other thread hands its work to that thread with `ArtioOutboundEventPoller.betweenEvents`. Once the poller's loop has named itself the owner (`ownedBy`), the calls that change a session's state throw on any other thread; `start` alone is called by the read-back's thread, before the first event, and is published by a volatile field. `SessionReports.loggedOn` and `loggedOff` carry the session's connection, so that work for one connection never acts on the participant's next one.

**The Logon path on a matching cluster** (ADR 056, section 5; `GatewayLogons` in `market-app` drives it):

1. The Logon is authenticated (password, then dialect). If it is the session's first Logon since the gateway started and its `MsgSeqNum` is not 1, it is refused there with a Logout that has a text, so the FIX engine compares no number and asks for no resend.
2. The Logon is held while a thread of `GatewayLogons` asks a replica for the session's tail as of the gateway's place in each shard: always at a first Logon, at a later one only if `WaitingReports` counted something. No answer within 5 seconds refuses the Logon with a text.
3. The Logon is accepted, and once the session is registered the poller's thread sends the tail's reports that are after the last record the gateway itself sent. If reports of the session were counted meanwhile, another tail is fetched and sent, up to five times; then the session is logged out.
4. The session goes on, and its logon entry is sent to every shard.

**Tests:** `ReadBackInstallerTest`, `WaitingReportsTest`, `DerivedExecIdTest`, `CancelRefusalRoutingTest`, `ArtioOutboundEventPollerRoutingTest`/`LoopTest`/`SinkTest`, `ArtioMarketAcceptorBranchesTest`, `ArtioSessionSinkTest`, `OeOutboundSenderDialectTest`; over the FIX wire, `GatewayReadBackSystemTest` (`market-system-tests`, `ForkGroup4Suite`).

## Breach levels and blocks from the log (T-0587)

ADR 059, with its "As built (T-0587)"; Feature 018 Rule BL-1 and Feature 020 Rules KS-13 and KS-14. On a matching cluster the blocks of kill switches and breach levels come from the shards' records (`KILL_SWITCH_ACK`, `BREACH_LEVEL_ACK`, session 0); off a cluster the session layer owns both (the registry a kill switch, the decider a breach state), so a kill switch's record is passed over and a breach record is not written into `LogBlocks`; a cancelling breach record there only ends the firm's suspended orders while the decider's state still cancels. A suspended order the sweep ends is closed and its counts released (`BlockSweep.setSuspendedReleased`).

| Class | Responsibility |
|---|---|
| `LogBlocks` (new) | Each shard's last record of each kill-switch target and of each firm's breach level of each limit, as read from the output or installed by a read-back. Derives: a target is blocked if any shard holds it; a firm's action is the strongest over both limits and every shard, its gap the largest of its `throttle` records; for the sweep, the record from which each shard has held a target blocked (or a firm refusing new orders) without a break. The derived values are an immutable view of Agrona primitive maps, published through one volatile field: the order path reads it with no lock and no allocation. Writers are serialised. Logs each change of a firm's action at WARN; counts the firms at each action and the requests refused under each |
| `KillSwitchRegistry` | Its checks and `blocked*` lists include `LogBlocks` (so `QUERY_BLOCKED` lists the shards' blocks too). `followReleases()`, on a cluster only: a shard's release record of a target also ends its local block |
| `BreachLevelStep` (new) | The breach-level part of step 0: one lookup of the firm's state. `reject-new` and `cancel-all` refuse new orders and replaces; `halt` refuses every request; `throttle` refuses a request that is not a cancel within the gap after the firm's last admitted one on this gateway (monotonic clock, one long per firm in a primitive map sized up front). Texts start `Breach level: firm ` (`refusedText`, `haltedText`, `throttledText`). `refusesNew` is the RFQ party's check (Feature 011 Rule RK-2) |
| `PreTradeValidator` | Builds `BreachLevelStep` over the registry's `LogBlocks`. Step 0 asks it after the kill switch; a cancel is refused only under `halt` (`breachCancelStep`, `haltedCancelRefused`, an `OrderCancelReject` with `CxlRejReason` 99); the RFQ checks refuse a firm at `reject-new` or stronger |
| `ValidationCauses`, `FixSpecRejectCodeMapper` | A text that starts with the breach-level prefix is `RejectCause.BREACH_LEVEL`, `OrdRejReason` 99 in the FIX preset. `ArtioFixTranslator.rfqRefusalReason`: a breach level's QuoteRequest refusal is Not Authorized (658 = 6), as a kill switch's; `ArtioRfqResponsePoller.ordRejReason` gives it 99 |
| `BlockSweep` (new) | The second sweep: at each of the gateway's own orders' acceptance (its first report, at a record of a shard) it cancels the order, as a venue cancel, if the shard held its target blocked from an earlier record; the cancel's report carries `Kill switch` or `Breach level` (`MutableOrderContext.cancelText`). A cancel the dispatch queue does not take is retried; one the engine refuses while a replace is outstanding is sent again when the replace is answered. `sweepReadBack` runs the rule over a read-back's open orders by their origin records. `endSuspended` ends the gateway's suspended orders of a firm at `cancel-all` or `halt` (the end entry, no client reply yet) |
| `ArtioOutboundEventPoller` | Passes `BREACH_RELEASE_ACK` by (T-0588: the deciding replica's). Takes `KILL_SWITCH_ACK` and `BREACH_LEVEL_ACK` off the order path (`routeControlAck`) into the sweep's `LogBlocks`, with the shard and record number; ends suspended orders on a cancelling breach record; tells the sweep of acceptances, refusals and answered replaces; retries the sweep's due cancels in its loop |
| `BreachLevel`, `BreachLevelList`, `BreachLevelLists` (new) | A level as the start checks passed it; one limit's resolved list for a firm, with its digest (the bits of a `BREACH_LEVEL` index it); the venue's lists and the firms' own, read at start |
| `BreachEvaluation` (new) | One evaluation of a limit: a level is set above `at` (strictly), `auto` cleared at or below `release-below`, `operator` cleared only by a raised limit; a firm with no resolved limit has every level cleared. Exact: `total × 100` against `percent × limit` in 128 bits |
| `BreachState` (new) | A limit's whole state as the command states it: bits, action, gap, operator limit, digest |
| `BreachTotals` (new) | The firm's totals and limits as the decider reads them: the gateway's own count plus the copy's other producers' shares, and the resolved limits |
| `BreachDecider` (new) | The decider. `tick` (never on the order path) evaluates each firm and limit every `EVALUATE_NANOS` (10 ms) and after each publication accepted; a changed state is sent to every shard and kept pending per shard until that shard reports it (a record stating it read after the send), resent after `DEFAULT_RESEND_NANOS` (1 s). `start` merges what the shards report (union of bits, highest operator limit, largest gap) or holds a state under another digest until an operator release. `release` serves `BREACH_RELEASE`. Off a cluster (`localApply`) a state is applied to `LogBlocks` before it is sent. One lock |
| `BreachReleases` (new) | Where `BREACH_RELEASE` goes: the decider, a queue to shard 0 on a matching cluster (T-0588: its `Outcome` is `queued`), or `NOT_DECIDER`, which refuses it |
| `AdminCommandHandler` | `BREACH_RELEASE` (72): `INVALID_STATE` where it is not served, `BAD_REQUEST` for a missing firm or limit, `OK` with `{"firmId":…,"limit":"…","detail":"…"}` from a decider, `ACCEPTED` with the same body when queued for the deciding replica (T-0588), `UNAVAILABLE` when it could not be queued |
| `BreachReports` (T-0588) | What the decider reads of the shards' reports: `LogBlocks` off a cluster, the deciding replica's `BlockStates` (an adapter in `market-app`) on one |
| `BreachDecider` (T-0588) | A second constructor for a matching cluster's deciding replica, over `BreachReports`. `applyRelease(firm, limit, record)` applies an operator's release that shard 0 recorded, once for each record, and answers it with a state sent to shard 0 even when it did not change (a `Pending` whose `answer` flag skips the "already reported" shortcut; a state that replaces it carries the flag). Every state sent names the last release applied (`Sender.send(…, releaseReflected)`, a default method) |
| `RestingOrderCounts` | `firmLimit()`: the firm resting-order limit that its breach levels are a percentage of |

**Tests:** `LogBlocksTest`, `KillSwitchRegistryLogTest`, `BreachStateTest`, `BreachLevelListTest`, `BreachEvaluationTest`, `BreachDeciderTest`, `BlockSweepTest`, `ArtioOutboundEventPollerSweepTest`, `PreTradeValidatorBreachLevelTest`, `AdminCommandHandlerTest`, `FixSpecRejectCodeMapperTest`, `ValidationCauseTest`.

## RFQ's gateway side on RFQ's cluster (T-0614)

ADR 066, section 5. With several gateways (`market.session.gateways` above 1) the response poller and the risk
answers are given which CompIDs are this gateway's (the sessions reference data assigns to it):
`ArtioRfqResponsePoller.setOwnCompIds` delivers only to them, after every record is taken in (ids, risk, the
downstream counters); `RfqRiskAnswers.setOwnCompIds` answers only their legs (`RfqPreTradeRisk.checkRequester` and
`checkDealer`), naming them in `RISK_ANSWER`'s `riskLegs`. The poller's start-up scan of the whole journal
keeps every unresolved `RISK_CHECK` for the catch-up's end, and forgets the refused command's client id
(`RfqIds.clearRefused`). `ArtioMarketAcceptor.setRfqRequestLimit` refuses a request too long for RFQ's log,
BusinessMessageReject "Request too large: …".

## The poller and drop copy on RFQ's output (T-0617)

ADR 067, sections 2 and 9. The response poller reads RFQ's output (through market-app's `RfqOutputEvents`), and a
position is a record number: its start is one pass from the first record, `takeInContextUpTo(R)` taking in the
records up to the reported position `R` (context, risk, totals) and stopping before the first record past it, which
the catch-up then delivers first. `liveCopy` is gone (a record is read once recorded, so a group is read whole).
The venue's QuoteRespIDs to dealers are `R<n>-N<record number>`.

| Class | Responsibility |
|---|---|
| `RfqTradeIds` | The ids each side of an RFQ trade knows it by (each leg's OrderID and ClOrdID, each side's CompID), from the context records in an `RfqIds`; shared by the poller and the drop-copy role's reader |
| `RfqDropCopy` | An RFQ trade as drop copy reports it (one TradeCaptureReport to both firms' sessions, report id `R` and the trade id), split out of `RfqTradeDownstream`, which uses it, as does the drop-copy role's reader |
| `DropCopyService.alsoOnReset` | Something else a reset lets go of: the drop-copy role's waiting RFQ legs |

**Tests.** `RfqRestartSessionTest` (`theStartIsOnePassSplitAtTheReportedPosition`, `theStartTakesInTheContextThenDeliversFromReported`, `aReportedPositionAtTheOutputsEndDeliversNothing`), `RfqListPollerTest`, `SessionJournalPositionTest`, `DropCopyServiceTest.aResetAlsoRunsWhatWasAdded`.

