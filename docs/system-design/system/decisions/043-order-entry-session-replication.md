# ADR 043 — Order-entry FIX sessions survive the session host's loss: an asynchronous session journal, ExecutionReports recovered from the cluster's output stream

> **Superseded on a matching cluster by [ADR 056](056-gateways-read-state-back.md). Its mechanism
> was removed by T-0513 (#513, 2026-12-03).** The session journal, its publisher and follower, the
> replication archive, the spare's replay and follower sessions, the takeover's drain, the orphan
> orders and every `market.session.replication.*` setting are gone from the code: a process that is
> given one of those settings does not start. A gateway (a session process) on a matching cluster
> now reads its state back from an aggregation replica at every start and at a takeover.
>
> **What this ADR gave and is gone:** a session's sequence numbers that continue across the loss of
> its gateway, and with them the resend of the original messages (`PossDupFlag=Y`). After a gateway
> is lost or restarted, each of its sessions starts again at 1 at a Logon that asks for the reset,
> and the venue sends the session's reports again with their original `ExecID`, marked
> `PossResend=Y` (ADR 056, section 5).
>
> **What stays of it:** decision 1's rule that a report's `ExecID` is made from its output record's
> identity, the same in every process (since T-0511 with the log's incarnation); the cold spare as a
> process that waits to be named; and the binding in etcd. The text below is kept as the record of
> the decision. It does not describe the venue as it is.

**Status:** Superseded on a matching cluster by ADR 056; the mechanism was removed by T-0513
(2026-12-03). Accepted (2026-10-21), by the user, who chose the industry pattern for T-0269 (#269).
Built in T-0269. In the orchestrated topologies on the matching cluster (Topology D's cold spare),
it supersedes [ADR 024](024-fix-engine-defer-artio-migration.md)'s constraint that a session failover
needs `ResetOnLogon=Y`, and [Feature 036](../../features/036-production-orchestration/design.md) §7's
"pre-existing FIX state is not transferred". It is the order-entry counterpart of
[ADR 042](042-scaled-out-market-data.md)'s market-data sessions. Topologies A, B and C are unchanged.

## Context

A session process's cold spare (F-036 §7, T-0092) binds its acceptor when the coordinator names its
host. Until now its clients logged on with `ResetSeqNumFlag=Y`: the replaced process's sequence
numbers and sent messages were lost with it, and so was every report it had produced but not
delivered. For market data a gap fill is acceptable (ADR 042); for order entry it is not: a lost
`ExecutionReport` has to arrive.

The user weighed two models on 2026-10-21:

- **Synchronous replication**: the active waits for the spare's acknowledgement before it sends a
  command to the matching cluster and before each message goes on the wire. Exact (the spare holds
  everything the client may have seen) at the cost of a LAN round trip or two on the order-to-report
  path.
- **The industry pattern**: venues whose gateways are stateless (Nasdaq's OUCH over SoupBinTCP,
  Eurex ETI's `ApplMsgID`, LSE's recovery service) keep the recoverable record in the replicated
  core, not the gateway; FIX venues usually let the client reconcile, dropping repeats by `ExecID`.

The user chose the industry pattern: nothing on the order or report path waits for the spare.

## Decision

1. **The matching cluster's output stream is the record ExecutionReports are recovered from.** An
   event of the stream has an identity that every process reading it agrees on:
   `MatchingEvent.streamEventId()` = `(shard + 1) << 48 | recordNumber`. The report of an event takes
   its `ExecID` from it (`1 << 62 | streamEventId`, above every counter-issued id), so the same event
   reported again carries the same `ExecID`. **Since T-0511 (ADR 054, step 1)** an event of the
   cluster also carries its log's incarnation, and its `ExecID` is 20 characters made from the
   incarnation, the shard and the record number
   ([ADR 041](041-aeron-cluster-matching.md), "The ids that clients and operators see"): the same in
   every process and after every restart, as before, and never given again by a log that was emptied
   or restored. The decimal form above is still that of an event with no incarnation (Topologies B
   and C). Counter-issued `ExecID`s (reports the session layer makes
   itself: pre-trade refusals, order status) start above every earlier producer epoch's
   (`epoch << 20`), as order ids do. The cluster's service copies a command's `ClOrdID` onto the
   events of the command's order (the matching engine leaves it out), so a process that never saw the
   command can tell the participant's order by it.

2. **The active writes a session journal; the spare follows it, asynchronously.** Each session
   process has an Aeron Archive of its own. The active offers journal records to a stream on its
   driver's IPC that its archive records; the spare replays the recording from the active's archive
   as it grows (a replay of a live recording, reconnecting from where it was). Nothing waits for the
   spare: an offer is retried briefly under the archive's back pressure, and a record that cannot be
   offered is counted. The records:
   - every message sent on an order-entry session, as framed (captured in `SessionOutboundWriter`,
     the one gateway for sends);
   - each session's sequence numbers, every 20 ms, read under the library's send lock and recorded
     once the cluster has acknowledged every request sent before they were read: the last-received
     number never counts a message whose request may not have reached the cluster;
   - each order context stored, removed or renamed (the `OrderContextStore` mutations that
     `OrderContextLogWriter` keeps for a restart);
   - (T-0378) each cancel or cancel/replace request accepted for an order, recorded once applied
     and before its rename (the order's `ClOrdID` before it; the peg and `ExecInst` values a
     refusal puts back and those a replace gives the order, as values rather than overrides, so a
     context built from a snapshot takes them alike; a replace's terms; not the exposure it
     changed, since the trackers are not rebuilt), and its end, naming the request and whether it
     was refused, once its answer is sent; a refused request's end puts the order back on the
     spare;
   - each event of the output stream the active has reported.

3. **The spare keeps a current copy, and says how current.** It writes each message the active sent
   into its own Artio engine's log through a follower session (`FixLibrary.followerSession`, keyed as
   the participant's Logon), under the message's own sequence number; it applies the context records
   to its store; its outbound event poller routes an event only once the active's journal says the
   active has reported it, and then only updates the order contexts (fills, leaves, closed
   status), sending nothing. Requests it takes from the journal alone (T-0378): an event cannot be
   tied to a request, so the spare leaves its pending requests to the active's records, which come
   before the event's. After a takeover it routes and resolves requests as an active, and its
   snapshot for its own spare records each context's pending request after the context (an order
   the snapshot shows already renamed to its request takes the link to its `ClOrdID` before it). Lag is reported as `session.replication.lag.bytes` and
   `session.replication.lag.ms` (and logged every 5 s), with `session.replication.connected` and
   `session.replication.records`.

4. **Artio logs both directions and keeps the numbers.** With replication on, both session processes'
   order-entry engines run with `logInboundMessages` and `logOutboundMessages` (Artio keeps numbers
   across logons only with both logs), on the process's archive, and keep each session's numbers
   across logons, except for a **fresh Logon**: one with `ResetSeqNumFlag=Y`, or starting again at
   `MsgSeqNum` 1, starts the session afresh, as every Logon did when sessions did not keep their
   numbers (the session persistence strategy decides per Logon). On the spare, a fresh Logon also
   drops what the journal said of the participant's numbers. A resend request is answered from the log: the messages
   themselves, `PossDupFlag=Y`, and gap fills for the numbers the log holds nothing for. This holds on
   the active too: a client that reconnects to the same process gets its messages, not a gap fill.

5. **The takeover**, when the coordinator names the spare's host (before its acceptor binds):
   1. what has arrived of the journal is applied (until 500 ms pass with nothing, or the active's
      archive is gone); the spare opens a producer epoch newer than the active's (the takeover's
      time, whenever the two processes started: both start in one deploy, so their start-time epochs
      can be equal), and issues order ids and counter `ExecID`s above it; an order id below it is
      the active's;
   2. each participant the journal named is taken over **offline** (the follower session acquired by
      the library while its participant is not connected), its outbound number set to the higher of
      the last message held and the active's last recorded number, plus a margin
      (`outbound-margin`, 100 000) over what the active may have sent since, and its inbound number to
      the last the journal recorded. Reports for the participant are kept by Artio for its resend
      request until it logs on; at its Logon the numbers are set again, before the Logon is answered
      (the offline session does not carry the received number over);
   3. the poller routes every event again; an event past where the active's journal ended and not
      past the takeover's fence may have been reported by the active, and its report is marked
      `PossResend=Y`, with the `ExecID` it had;
   4. a `FENCE` request (a numbered request that changes nothing) on each shard opens the spare's
      producer epoch: once it is acknowledged no request of the active's can be applied, and the
      poller routes every event up to the record its acknowledgement announced before the acceptor
      binds;
   5. good-till-date orders are registered for expiry, as after a restart;
   6. the spare opens a journal of its own, starting with every context, for a spare of its own.

6. **A participant's requests sent again are taken once.** A session that resumes asks for the
   numbers its journal did not record as received; the participant sends them again,
   `PossDupFlag=Y`. A resent order, cancel or replace whose `ClOrdID` is known, or which an event of
   the uncertain range shows the cluster applied, is not taken again. A resent order of the active's
   that the spare has no context for (its context did not reach the spare, its command did reach the
   cluster) is found among the events kept for it (`OrphanOrders`, by participant and the echoed
   `ClOrdID`): its context is the resend, its order id the one it had, it is not sent to the cluster
   again, and its kept events are then reported.

7. **What a participant sees.** It logs on to the spare without a reset; the numbers continue. Its
   resend request returns the original messages the spare holds (`PossDupFlag=Y`); the range written
   within the replication lag at the crash is gap-filled, and every `ExecutionReport` in it is sent
   again from the output stream, `PossResend=Y`, with its original `ExecID`. Every report arrives; a
   repeat is marked, and the participant drops it by `ExecID`.

8. **Orders stay on the book.** A host failover is not a participant's disconnect: the spare's
   sessions were never connected to it, and cancel-on-disconnect does not run.

9. **Configuration.** `market.session.replication.*` (`SessionReplicationSettings`): `enabled`, the
   archive's directory and control endpoint, the other process's control endpoint, the replay
   endpoint, the stream ids, the margin, the interval. The orchestrator's `ManifestHostResolver` sets
   them for both session roles of a cluster manifest that has a spare (ports from
   `aeronBasePort + 3000`).

## Consequences

- No wait on the order or report path. The journal costs an IPC offer per message sent and per
  context change, and a re-encoding of each message sent with a generated encoder.
- Both session processes keep an archive of every message of their sessions for the day.
- Across a failover a participant can receive a report twice, marked. The constitution's
  exactly-once delivery holds by `ExecID`, not by the wire.
- After a takeover the spare's state is as after a restart (ADR 020) plus what the journal adds:
  contexts, fills (the spare applied every event), sequence numbers and sent messages. Exposure and
  rate-limit state is rebuilt as after a restart: not at all, as today.
- A session-generated report lost in the crash window (a pre-trade refusal of a request the
  participant then sends again) is answered again with a new `ExecID`: the refusal of a request,
  twice.
- A second failover (back to the old host) needs the old host's process to come back as the spare;
  the new active's journal starts with a snapshot of its contexts. Messages sent before the first
  failover are not in the new journal: a resend request for them is gap-filled.

## Rejected

- **Synchronous replication** (the user's choice, above): exact, at one or two LAN round trips on
  the order-to-report path.
- **Journal records through the matching cluster's log**: replication and catch-up for free, but
  every report would pass through Raft consensus and the matching service thread.
- **Aeron Archive replication of Artio's own archive and index files**: Artio's sequence-number and
  replay indexes refer to the source archive's recording ids; replicated, they do not match the
  destination's. Artio's follower sessions are the documented way to fill a follower's log.
