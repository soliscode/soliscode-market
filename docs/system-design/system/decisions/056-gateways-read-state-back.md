# ADR 056 — A gateway keeps nothing that is not made from a shard's log: it reads its state back, and its sessions start again at 1

**Status:** Accepted by the user (2026-12-03; step 3 of [ADR 054](054-shard-log-only-truth.md)).
**Sections 1 to 3, and what a replica answers (section 4, step 3), are built** (T-0543, #543: "As
built: sections 1 to 3"). **Sections 4, 5 and 7 are built** (T-0513, #513: "As built: sections 4,
5 and 7"): a gateway reads its state back, its sessions start again at 1, and ADR 043's journal
and the spare's replay are gone. **Section 6 is built in part** (T-0522, ADR 057 section 6; #547 was
closed unbuilt into #522 on 2026-12-04): a session process binds only if its gateway's binding names
it, and a fenced exit is not counted by the supervisor. The request protocol is dropped (the user's
decision on #547).
This is the second design. The first, with session marks, was withdrawn by the user on 2026-12-03
("History", at the end). The user's decisions are marked *(user)* and listed under "The choices,
and who made them".

It replaces the mechanism of [ADR 043](043-order-entry-session-replication.md) (the session journal
and the spare's replay) on a matching cluster, and one thing that ADR 043 gave: a session's
sequence numbers no longer continue across the loss of its gateway. Topologies A, B and C are not
changed: the order-context log and T-0404's repair, which run only there, go with step 9 (T-0526)
*(user: "Move them to step 9")*.

## The rule

**A gateway keeps nothing that is not made from a shard's log.** Whatever a gateway needs after a
start is a function of the logs, and it reads it from an aggregation replica, which computes that
function. There is no store that is written at another time than a log: no session journal, no
session marks, no takeover token.

Two things follow that a client can see:

- **After a gateway is lost or restarted, each of its sessions starts again at 1** at its next
  Logon. FIX sequence numbers count messages that are in no log (heartbeats, logons, resend
  requests, the gateway's own refusals), so no successor can compute them.
- **The venue sends again what the client may have missed,** marked, and never asks the client to
  send anything again. The client drops a repeat by its `ExecID`, and sends again, by itself, a
  request that it got no answer for.

*(user, 2026-12-03: "Let's go with the recommendation". What a session does after a gateway loss
is a setting, `market.session.after-gateway-loss`, and `reset` is its only value for now. A jump
in the numbers, as the London Stock Exchange's FIX gateway makes, and exact continuity on FIXP
sessions, as CME's iLink 3 gives for each market segment, can each be a task of its own.)*

## Context

On a matching cluster a gateway (a session process) holds, in memory only, facts that are nowhere
else: an order's terms after a replace, the `ClOrdID` before a replace or cancel, the `ClOrdID`s of
orders that have closed, and which reports it has sent. ADR 043 copies some of them to a spare
through an asynchronous journal. A gateway that restarts on its own host has none of them.

What exists since steps 1 and 2: each shard's log holds every accepted request, and a new order's
entry holds the order as sent (the client block). Each member records the shard's output. An
aggregation replica (ADR 055) reads every shard and keeps a record for each open order. Nothing
asks it for them yet.

What was read in the code for this design (2026-12-03):

- **A producer epoch is the producer's wall clock in seconds.** Two processes that start in one
  second have the same epoch, and a clock that steps back gives a lower one. With an equal epoch a
  successor's first requests are answered as duplicates and dropped. With a lower one every
  request is refused for ever.
- **A fenced gateway does not stop.** It logs the refusal once and sends its outbox again, for ever.
- **The leader replays output only from a ring in memory** (32,768 records by default: two or three
  seconds of a busy shard).
- **Every shard's cluster client of a gateway answers on one channel and one stream.** ADR 055
  found that a replica took another archive's answers that way.

## Decision

### 1. The shard gives the epoch, and the grant is the fence

- **Every producer that sends numbered requests opens an epoch in each shard before its first
  one, at every start:** a gateway, and the admin and migration producers. It sends an
  `OPEN_EPOCH` request with its producer id. The request is an entry in the log. A process that
  sends no numbered request (the market-data processes, which share producer id 0, and the
  replicas) opens none and is never fenced.
- **The service, in log order,** sets that producer's epoch to the higher of the stored epoch plus
  one and the log's time in seconds (the entry's timestamp, on the same origin as today), and its
  request mark to 0. It writes one output record, the **fence record**, which names the producer
  and the epoch, and answers with the epoch and the fence record's number.
- **So no epoch is used twice,** whatever the producers' clocks say and however fast two processes
  start. The epoch comes from the log, and the log gives it once.
- **The grant is the fence.** After that entry, a request with an older epoch of that producer is
  refused (`STALE_EPOCH`, as today). Every request of the old gateway that was applied is before
  the entry, so each of its output records has a number below the fence record's.
- **The last process to open holds the epoch.** Which process should hold it is the binding's
  matter (section 6), and a process opens only after it has read that the binding names it.
- **An answer that is lost** (a change of leader) is asked for again, which is one more grant. The
  request carries a number that the answer repeats, and a producer uses only the answer to its
  latest request.
- **A gateway that is fenced stops.** It learns it in two ways: a request of its own is refused
  for a stale epoch, or it reads in a shard's output a fence record of its producer id that is
  numbered after its own fence record there. It judges by the record's number, not by when the
  record arrives: until a shard has answered its `OPEN_EPOCH` it keeps that shard's fence records
  with the other kept records (section 4), and judges them once it knows its own. A fenced gateway
  closes
  its acceptor, disconnects its sessions, says so in its log and a gauge, and its process exits.
  It does not send its outbox again. *(Today it goes on for ever.)*
- **A shard's log that is restored under a gateway** (a new incarnation) can have lost entries
  that the gateway holds answers for: an order that it shows as open may not exist any more. **A
  gateway that sees a shard's incarnation change stops, as a fenced one does, and its next start
  reads everything back from the logs as they now are.** That is ADR 054's rule R4 for a reader
  that is ahead of a fork. A restore is an operator's act, and it costs the gateway's sessions a
  reset. **The gateway looks at a record's incarnation before its number,** and at the incarnation
  that the shard names each time the gateway's client connects again: a restored log numbers its
  output again from the restore's boundary, below the gateway's place, and today's reader drops
  such records as repeats without looking. The restore's procedure already says to stop every
  gateway first; this rule is for when that was not done. The other producers (admin, migration) hold no such state, and open their epoch there
  again.
- **An epoch is given once in a log's history.** A restored log can give again an epoch that only
  the abandoned stretch had, and no entry of the restored log carries it.
- **The `FENCE` request goes,** and so does the epoch setting
  (`market.transport.matching-channel.cluster.epoch`): a process that is given it refuses to start.
- **Shards may give different epochs.** A producer uses each shard's own for that shard's requests.
- **The ids that a gateway makes do not lean on the epoch's value.** Today an order id and the
  `ExecID` of a gateway's own report start at the epoch shifted by 20 bits, which is safe only
  while an epoch is the time: a gateway makes fewer than 2^20 ids a second. An epoch that the
  shard gives can run ahead of the time (several grants in one second), and a gateway that then
  runs for long would pass into the next epoch's range.
  - **An order id is a session number above a count, and one count serves every session of a
    gateway.** The count starts above the highest count of the producer that is in any shard's
    log: the low 48 bits of the order id of every entry with a block, a suspended order's too. A
    replica keeps that number for each producer and shard (section 3), and the read-back's answer
    has it as of the fence. Every order of the old gateway that exists is before the fence, so no
    id of an order that exists is given again. (The highest order id as a whole number would be
    wrong: it is the highest session's, not the highest count's.)
  - **A gateway's own `ExecID`s** (for the reports that it makes itself, which are in no log) are
    made from the identity of its fence record in its first shard (the record's incarnation, shard
    and number, as an output record's `ExecID` is since T-0511) and a count beside it, set apart so
    that none can be read as an output record's `ExecID`. A record's
    identity never repeats, after a restore either, so they do not repeat. An epoch's number
    would not do: a restored log can give it again.
  - Order ids across several gateways are T-0522's (ADR 054, decision 2).
  - *To check in the build:* that a shard's log time never goes back across a change of leader.
    If it can, the service keeps the highest time it has given, and uses that.
- **The old gateway may still be running.** Nothing here needs it stopped. The test for the third
  acceptance box runs it on.

### 2. What the log holds that it does not hold today

Each is a fact that a gateway has in memory today and that a successor needs. None is decoded by
the engine.

- **A session's logon and its logoff are entries,** in every shard: the session's `SenderCompID`
  and the session number that the gateway uses for it in its commands. The service passes them by,
  as it does a suspended order, and writes one output record for each.
  - **A gateway sends the logon entry when it has accepted a Logon and holds what the session is
    owed** (section 5), and the logoff entry when the session ends, with the cancel on disconnect.
  - **A fence record is the logoff of every session of its producer in that shard.** A gateway that
    is lost sends no logoff.
- **A gateway that has sent a shard nothing for 10 seconds sends it an entry that says only that
  it is alive.** The service writes one output record for it, as for a logon, so that a replica,
  which reads the entries that output records name, sees it. Every other reader of the output
  passes that record by, as it does the logon's and the logoff's. The log then shows until when a
  gateway was there, which the tail's rule needs (section 3). A busy gateway sends none.
- **A replace's entry carries a client block** *(user: "Block on a replace, with exposure")*: the
  order as it is after the replace, whole (order type, time in force, price, quantities, expiry,
  account, peg and `ExecInst` values as the gateway applied them, the new `ClOrdID`). ADR 041 left
  this "to the first reader that needs it".
- **A block carries the value that the gateway counted against the session's open exposure** for
  the order (the price that it used for a market or pegged order is not in the order).
- **A suspended order's end is an entry** *(user: "The end entry here, replies in #496")*. When a
  gateway ends a suspended order (its expiry, and its client's cancel), it sends an entry that
  names the order and the reason. ADR 055 left a suspended order's record open for ever. The
  replies to the client stay T-0496's.
- **Each numbered entry carries the client's sequence number** of the message that it came from,
  or 0 for a request that the gateway made itself. Nothing uses it yet; a reader gives it with the
  entry, and a test reads it. It is there so that exact continuity on FIXP sessions needs no
  further change of format *(user)*.

**Formats.** The client block's version, the protocol's format and a member's directory format each
go up by one, and so does the checkpoint's. The upgrade needs new cluster directories, and the
replicas' checkpoints are removed with them, as at every step so far. `RELEASES.md` says so.

### 3. What a replica keeps, all of it made from the logs

Two replicas at the same places hold the same of all of this, and their checkpoints are equal byte
for byte (ADR 055's rule, which stays whole). Every time below is a shard's own log time, so the
order in which a replica reads the shards changes nothing.

- **Order records,** as in ADR 055, and:
  - an accepted replace's block becomes the record's block, and the `ClOrdID` that the record had
    becomes its **previous `ClOrdID`** (FIX's `OrigClOrdID`). **The switch is made at the first
    record of the replace's entry that shows it was accepted:** a fill that the replace itself made
    (the engine marks it, and reports it before the replace's own report) or the replace's report.
    A refused replace changes nothing;
  - the value of the record's fills (the sum of price times quantity), for the average price;
  - a bust of a fill takes the fill's quantity and value back, as a gateway does. (A bust is made
    on the cluster service's thread today, and so is in the output. That busts become entries of
    their own is T-0537's.)
- **Used `ClOrdID`s.** The `ClOrdID` of every entry (a new order's, a replace's, a cancel's, applied
  or refused by the engine), by `(SenderCompID, ClOrdID, shard, order id)`, with the producer id
  and whether its order has closed. An entry is dropped when its shard's log time has passed its
  order's close by more than `market.aggregation.clordid-retention` (10 minutes by default: the
  gateway's retention today). *(Rule D-1 after a restart; ADR 055 left it here.)*
- **For each producer and shard:** the highest count (the low 48 bits) among the order ids of
  its entries with a block, and the identity of its latest fence record (section 4 asks by it).
- **Sessions.** For each session and shard: logged on or logged off, and since which record. A
  logon entry logs it on; a logoff entry, or a fence record of its producer, logs it off.
- **The report tail** *(user: "Replica keeps the reports")*. For each session and shard, the output
  records that are reports for the session's orders, each with what a gateway needs to send it
  again as it was: the order's quantities and fills' value right after it, the block that was in
  force, and the previous `ClOrdID`.
  - **The engine's refusal of a client's cancel or replace is in the tail too.** Its record has
    the refused request's `ClOrdID` and the reason, and the tail keeps the order's `ClOrdID` at
    that time with it, which is the reply's `OrigClOrdID` in all but one case ("What a client
    sees, and what is lost"). **A refusal whose record has no
    `ClOrdID` is of a cancel that the venue made itself** (an expiry, a mass cancel's, cancel on
    disconnect): it is not in the tail, and no reply is made for it, as today. A gateway makes the `OrderCancelReject`
    again from those two. That reply has no `ExecID`: sent again it is marked `PossResend=Y`, and
    a client knows the repeat by the request's `ClOrdID`.

  A report leaves the tail when both hold:
  - its session is logged on in that shard, and
  - **an entry of the session's gateway** (its producer and epoch) in that shard has a log time
    more than `market.aggregation.report-hold` (30 seconds by default) past the later of the
    report and the session's logon.
  So the hold is counted on the gateway's own entries, not on the clock: **after a gateway's last
  entry nothing leaves its sessions' tails,** however long it is until a successor's fence. A
  gateway that is lost leaves a tail from 30 seconds before its last entry, and its last entry is
  at most 10 seconds before the loss (section 2). A logged-off session's tail holds every report
  since 30 seconds before its logoff.
  - The rule is applied as each entry of that shard is applied, never later, so that equal places
    give equal tails.
  - **A shard's day end cuts a logged-off session's tail** *(user: "Cut at the reset, as today")*:
    what is before it is dropped, as the daily reset removes Artio's stored messages today.
- **The retention and the hold are part of the state:** they are in the checkpoint, and a replica
  refuses a checkpoint of other values. Every replica is given the same.

### 4. Reading back, at every start

A start and a takeover are the same steps. A gateway that starts on its own host takes over from
itself.

1. **Choose a replica.** A gateway is given every replica's endpoint. It asks each whether it is
   ready (ADR 055, section 10) and whether it is incomplete, and takes the first complete one
   that answers. With none, it stops here and asks again every few seconds: nothing has been
   fenced yet. It never starts with nothing, which would be a quiet loss of every open order's
   client half. With only incomplete replicas it waits too, unless an operator has set
   `market.session.read-back.allow-incomplete`.
2. **Subscribe to each shard's output, and open an epoch in each shard** (section 1). The gateway
   now has each shard's fence record, and keeps every record that arrives after it, unapplied.
3. **Ask the replica for its state as of the fence.** The request names the producer id and each
   shard's fence record by its identity (its incarnation and number, as since T-0511), not by its
   number alone. **The replica answers only once that very record is the producer's latest fence
   record that it has applied in each shard.** After a shard's log was restored, a replica that
   still reads the abandoned stretch can be past the fence's number without having applied the
   fence: it does not answer, its reader stops at the fork (R4), and the gateway asks another
   replica. The answer is the replica's state between two records:
   - the place that it has applied in each shard, and the producer's highest count of order ids
     (section 1);
   - **everything of that producer id:** every open record, suspended ones included, and every
     used `ClOrdID`. (A session's tail is asked for at its Logon, section 5.)
   - its `ClOrdID` retention, and whether it is incomplete.
   The answer is assembled on the replica's applying thread and sent from another, in chunks, as a
   checkpoint's copy is.
4. **Build the state from the answer.** A context for each record, from its block: the terms, the
   account, the expiry, the `ExecInst`, the current and the previous `ClOrdID`, the quantities and
   the fills' value, and whether it is suspended. The `ClOrdID` index, with the used ones. The
   good-till-date expiries. The index for cancel on disconnect. Each session's open exposure and
   resting-order counts, from the records' counted values.
   - **No request is pending.** Every request of the old gateway that reached a log is before the
     fence, and so its answer is in the state, and in a tail if its session may lack it. A request that reached no log does not
     exist.
   - **Every session is logged off:** the fence record said so.
   - **A suspended order is suspended,** and its expiry sends matching no cancel (T-0516's fault):
     it sends the entry of section 2, which ends its record.
   - **The `ClOrdID` index is keyed as the block is, in a running gateway too:** a byte that the
     FIX decoder lost is `?`, and a text is cut where the command cuts it. A lookup changes the
     request's `ClOrdID` the same way first. So Rule D-1 refuses the second of two texts that are
     equal in their blocks, and a gateway of this build makes no clash. *(#513's note of
     2026-12-03.)* Two records under one key from an older gateway are both built, and a request
     that names that key is refused and raises an alert.
   - **The FIX store's order-entry sessions are cleared.** No number is continued (the rule).
5. **Apply the kept records that are after the answer's place, and go on with the stream.** The
   gateway does not ask the leader's ring for the stretch between the place and now, which a large
   answer's transfer could outlast.
   - **The kept records have a bound** (`market.session.read-back.kept-records`, 1,000,000 by
     default: about 250 MB at the usual record's size, off the heap). Past it the gateway starts
     again from step 3, with the same epoch.
   - **A gap that the ring cannot fill is an error, not a gap.** The leader answers a replay
     request below its ring with a refusal that says so, and the gateway starts again from step 3.
     *(Today the leader starts the replay at the ring's first record and logs a warning.)*
   - After the place, an entry with a block is the gateway's own request, which it knows. So the
     live stream, which has no blocks, is enough.
6. **Then bind the acceptor.**

- **A gateway on a matching cluster needs a replica.** The orchestrator's manifest check refuses a
  matching cluster with a gateway and no replica, and a deploy starts the replicas before the
  gateways.
- **Each shard's cluster client has an answer stream of its own,** as each of a replica's has since
  T-0539.
- **Not read back:** a session's rate-limit bucket and its order-to-trade ratio, which start
  afresh at a Logon today, and positions, daily volumes and the firm-wide trackers, which are
  T-0522's totals.

### 5. A participant logs on

*(user: "From the output at logon".)* A gateway keeps no report for a participant that is logged
off. Artio's offline sessions are not used on a matching cluster.

- **A gateway knows, for each of its sessions, the last record of each shard that it has sent to
  it** since the gateway started (none, at first), and counts the records of the session's orders
  that it has read since. That is in its memory only, and is not needed after it is gone.
  A report counts as sent once Artio has taken it into the session's store, with a number. One
  whose send failed as the connection dropped is not sent, and waits.
- **At a Logon,** in this order:
  1. **The numbers.**
     - **The session's first Logon to this gateway since the gateway started must ask for a
       reset** *(user: "Client must ask for it")*. A Logon with `ResetSeqNumFlag=Y`, or at number
       1, starts the session afresh, as such a Logon does today. **Any other Logon is refused**
       (one with the flag and another number than 1 too) **with a Logout whose `Text` says to log
       on with `ResetSeqNumFlag=Y`.** Today a gateway refuses a FIX Logon without a text; this
       refusal needs one, since it is the client's only sign of what to do. It is made where a
       Logon is authenticated, before a session exists that could compare numbers. The venue does not start a reset itself: FIX
       4.4 defines only the reset that the one who logs on asks for, and client engines differ in
       what they send after any other. The gateway's FIX engine is never given a number to find a
       gap against, so it asks the client for nothing.
     - **A later Logon to the same running gateway:** the numbers continue from the gateway's own
       FIX store, as today, and that store answers the client's resend requests.
  2. **The reports that wait,** fetched before the Logon is answered, and never on the FIX
     engine's own thread: the Logon is held while another thread asks, so no other session waits
     for a replica. If it is the session's
     first Logon since the start, or the count says that some wait, the gateway asks a replica
     for the session's tail, as of its own place in each shard.
     - **With no replica that answers, the Logon is refused** with a text that says so, before
       anything of the session has changed, and the participant tries again.
     - With none waiting at a later Logon, no replica is asked.
  3. **The Logon is answered, and the reports are sent:** those that are after the last record
     that the gateway sent to the session itself (all of them, at a first Logon), in the output's
     order, each with its original `ExecID` (made from the record's identity, as since T-0511).
     **Those at or before the gateway's own fence record are marked `PossResend=Y`:** the gateway
     before it may have sent them. The others were never sent, and are not marked. The session's
     records that arrive meanwhile are held, and sent after them, in order.
  4. **Then the gateway sends the logon entry.**
- **Reports made after a session's connection dropped and before its logoff entry was applied**
  are not lost: they are after the last record that the gateway sent, and the tail holds them.
- **A report that is sent again is the report as it was:** its quantities, average price, terms and
  `OrigClOrdID` are those right after its record.
- **The daily sequence reset** is done by the running gateway, as today: in the session for one
  that is logged on, and in its FIX store for one that is logged off. Nothing of it is kept across
  a start, since every start resets. *(This replaces the user's "In the session mark": there is no
  mark, and no state is needed.)* Topologies B and C keep `SequenceResets` until T-0526.
- **Requests.** The venue never asks a client to send a request again. When a client does so by
  itself:
  - **its `ClOrdID` is in the state** (an open order's, or a used one): Rule D-1 refuses it as a
    duplicate, as today, and it is not sent to matching again;
  - **its `ClOrdID` is not in the state:** it reached no log, and is a new request (T-0405's and
    T-0392's fault: the old gateway's memory of it is gone with the old gateway).
- **FIXP sessions** follow the same rule at a gateway's start: the session's own store is not
  continued, the client negotiates again, and the tail's reports are sent. On a running gateway a
  FIXP session keeps its store, as ADR 050 has it. Exact continuity for them is the later task.

### 6. A takeover is one request

Today the binding is one record with the active host's name, and a spare acts on the name.

- **The binding keeps the settled host and at most one pending request,** with a random id. A
  session process reads the record's top-level fields as JSON.
- **A request** (`POST /coordinator/v1/session/bind`, or the CLI) is `PENDING` for the host that
  it names. That host answers it by one etcd transaction that needs the request to be the pending
  one:
  - **`ACCEPTED`:** the host becomes the settled host in the same transaction. It first chooses a
    replica (section 4, step 1): with none that can serve, it answers `REFUSED` with that reason,
    and the active serves on, unfenced.
  - **`REFUSED`,** with the reason, also if it is stopping.
  - If it does not know whether its write was applied, it sends the same write again until it
    knows. It never changes its answer after a timeout.
- **The binding keeps the id of the request that settled the host,** so that a successor that
  stops after it accepted still knows, when it starts again, which request to answer.
- **When its acceptor is bound it writes the result** under the request's id: the epoch and the
  fence record of each shard, the replica it read, the sessions, orders and waiting reports that
  it read back, and how long it took. Until then the result says what it waits for.
- **A session process binds only if it is the settled host.** It reads the binding when it starts,
  and again before it opens its epochs, each time from etcd itself and not from a watch's copy. One that is not the settled host waits as a spare, whatever
  its manifest role says. The first start of a deployment has no binding: the process whose role
  is the active creates it, only if none exists.
- **Kept of the user's decisions in T-0493's review** (#513's note of 2026-12-01): a new request
  while one is `PENDING` supersedes it; a pending request can be cancelled
  (`POST /session/requests/{id}/cancel`, and a CLI command); results are kept for 30 days by an
  etcd lease; each request has an audit record with its operator and reason.
  - **Dropped, because it has nothing left to protect:** the rule that replacing an accepted
    request needs its id and a confirmation that its host is stopped. An accepted request has
    settled its host, and a request for another host is simply the next takeover. The fence makes
    it safe whether the first host is stopped or not.
- **A successor does not act on an old request:** only the pending one, by its id, for its host.
- **The race that is left.** A process that was the settled host, read the binding, and was then
  held up (a pause, a slow start) can open its epochs after the new settled host has. It then
  holds the fence, and the new settled host is fenced and exits. Its supervisor starts it again,
  it is still the settled host, and it opens again and wins; the other, fenced, exits, starts,
  reads that it is not the settled host, and waits. **The sessions are dropped once more, and
  nothing is lost:** each open is a full read-back. The race needs a read of the binding from
  before the answer, and every later read sees the answer, so it does not repeat. An exit because
  of a fence does not count towards the supervisor's limit on restarts, or a few takeovers in a
  short time would keep the old host from coming back as a spare. The process exits with a status
  of its own for it, which the supervisor reads. The token of the first design excluded this
  race, at the cost of a second store to agree with.

#### Section 6 as built (T-0522)

- **Built:** a session process on a matching cluster with etcd binds only if its gateway's binding
  names it, read from etcd itself at its start and again before it opens its epochs; the manifest's
  `session-active` creates the binding only if none exists; one that is not named waits as a spare,
  whatever its role; etcd out of reach is waited for. One binding for each gateway (ADR 057): gateway
  1's is the key of this section. At a deploy the coordinator replaces a binding that names a host no
  longer among its gateway's session hosts. **Status 71 means fenced and nothing else** (a newer epoch);
  a restored log, a lost output and a failed takeover read-back stop with **72**. The orchestrator's
  supervisor reads the exit status (it recorded `-1` before), restarts a process that exited 71 without
  counting it towards its circuit breaker, and counts every other unrequested exit.
- **Dropped** *(user, 2026-12-04, closing #547: "close it and fold those items into #522")*: the
  takeover request with an id, its answer and result, supersede and cancel, the 30-day results and the
  audit record of a request. The fence and the read-back make a takeover safe without them; a binding's
  write keeps its audit record, as before. The race this section describes (a read from before the
  takeover, then a slow start) is left: it drops the sessions once more and loses nothing.

### 7. What is removed

- The session journal, its publisher and follower, the replication archive, the follower sessions,
  the routing that follows the active, the takeover's drain, the orphan orders, and the handling
  of requests sent again after a takeover.
- `market.session.replication.*`. A process that is given one of these settings refuses to start
  and names it. A cluster gateway no longer opens the replication archive's directory, and never
  reads a journal recording.
- The rule that replication allows one FIX version only (T-0491's last point) has no reason left.
- **Kept:** the cold spare as a process that waits to be named, and the binding in etcd.

## Settings

| Setting | Default | |
|---|---|---|
| `market.session.after-gateway-loss` | `reset` | The rule. No other value yet |
| `market.session.read-back.replicas` | none; required on a matching cluster | Each replica's endpoint for gateways |
| `market.session.read-back.allow-incomplete` | false | Section 4 |
| `market.session.read-back.kept-records` | 1,000,000 | Section 4, step 5 |
| `market.aggregation.gateway-endpoint` | unset: the replica answers no gateway | Where a replica answers gateways |
| `market.aggregation.clordid-retention` | 10 minutes | Section 3 |
| `market.aggregation.report-hold` | 30 seconds | Section 3 |
| `market.session.alive-interval` | 10 seconds | Section 2: an entry to a shard that the gateway has sent nothing |

Removed: `market.session.replication.*`, `market.transport.matching-channel.cluster.epoch`.

## What a client sees, and what is lost

- **A sequence reset after its gateway is lost or restarted, which the client must ask for.** Its
  next Logon is refused with a text unless it carries `ResetSeqNumFlag=Y` (or is at 1). A client
  whose engine or operator does not send it stays out until one does. `api-contracts.md` says so,
  and that a planned restart of a gateway does the same until T-0531 hands sessions over.
- **Reports again,** marked `PossResend=Y`, from at least 30 seconds before the loss, however long
  the gateway is away. A report that had not arrived and is older than that is lost: a session
  that stayed connected to a live gateway for 30 seconds after it was sent is taken to have it.
- **A request that the client sends again by itself and whose order closed more than 10 minutes
  before** is no longer a used `ClOrdID`, and is taken as a new order. It needs a client that
  never got that order's reports and waited that long.
- **No answer for a request that reached no log.** The client sends it again, as a new request.
- **An answer that the gateway made itself and that had not arrived** (a pre-trade refusal, an
  answer to a status request) is lost. The client asks again.
- **A cancel reject that is sent again names the order's `ClOrdID` as its `OrigClOrdID`.** The
  first one named what the request named, which differs only when the request named the `ClOrdID`
  of a replace that the engine had refused. A request's `OrigClOrdID` is not in its entry.
- **After a shard's log is restored, its gateways stop and their sessions reset** (section 1).
- **An `OrderID` that the old gateway showed in a refusal of its own, for a request that reached
  no log,** can be given to another order by its successor.
- **A mass cancel that the gateway had taken and only partly sent to the shards** stays partial:
  the cancels that it had not sent are gone with it. The client sees the orders that are still
  open, and sends a new one. *(This is so today, with or without a spare.)*
- **A logged-off participant's reports from before a day end** (section 3), as today.
- **The text of a cancel that the gateway asked for** (cancel on disconnect, an expiry) is made
  again from the record, and can differ from the first.
- **In the race of section 6, the sessions are dropped a second time.**
- **The client's replies for a suspended order** (T-0496), and the positions, daily volumes and
  firm-wide trackers (T-0522).
- **Everything that a replica has lost** (ADR 055, section 9): an order with no record is not read
  back, and its reports are passed by.

## Consequences

- **A gateway depends on a replica** to start, for a takeover to be accepted, and for a Logon with
  reports waiting. Two replicas are the least for a venue that must not stop for one.
- **The gateway reads no recording.** The replica is the one reader of the members' recordings.
- **The order path gets shorter:** the journal's offer for each message sent and each context
  change, and its second encoding of each message, go, and nothing replaces them. A replace's
  entry gets longer by its block, and every entry by the client's sequence number.
- **A logon and a logoff cost one entry in each shard,** and an idle gateway one entry in each
  shard every 10 seconds.
- **A replica holds more:** used `ClOrdID`s for 10 minutes, and a tail of 30 seconds of reports for
  each connected session and of everything since its logoff, up to the day end, for each
  logged-off one.
- **A spare reads its state when it takes over.** Today's spare follows its active and is current.
  If the measured read-back is too long, a spare can read back ahead of time and follow the
  output without sending: all that it needs is in the logs. That is not part of this design.
- **ADR 054's decision 5 changes:** it had a session resume "as in ADR 043", with session marks.
  ADR 054 gets a note that points here.

## What is measured

On the development laptop, as T-0519 did and against its baseline (`performance-targets.md`), the
same way: the matching hop with a replace's block and the client's sequence number in the entry,
and the gateway's order-to-acknowledgement path against the same build with the journal. How long
a read-back takes for 100,000 and for 1,000,000 open orders, with the shard trading, against the
time that the kept records' bound allows (about 50 seconds of a busy shard). The laptop shows the
cost of the change, not the production targets.

## Tests, by acceptance box

| Box | Test |
|---|---|
| 1. A gateway with empty directories serves its open orders | A system test over the FIX wire on an orchestrated matching cluster with replicas: orders of several kinds (a replaced one, one replaced by a replace that crossed the book, a partly filled one, one with a busted fill, a good-till-date one, a pegged one, one with `ExecInst`), then the gateway's directories are emptied and it is restarted. Status, cancel, replace and a fill of each, with its `ClOrdID`, `OrigClOrdID`, account, expiry, `ExecInst` and average price. A session's exposure and resting counts after it |
| 2. One request, one known result | Orchestrator tests on etcd: accepted and refused, two quick requests, a cancel that races the answer, the answer's write applied late, a restart before and after the answer, an old request that changes nothing, no replica (refused, and the active serves on), results removed after 30 days. The REST and CLI answers. The race of section 6: the named host ends up serving, and the fenced exits do not use up the supervisor's restarts |
| 3. No epoch twice, and the fence with the old gateway running | Cluster tests: two producers that open in one second, a clock that is behind, a log time that does not move, a lost answer asked for again, a shard's log restored under a gateway (it stops, and its next start serves what the restored log holds) and under another producer (it opens again), a fence record of an earlier start read while opening, another process's fence record that arrives before the gateway's own answer, a process that sends no request starting beside one that does, many grants in one second and then more than 2^20 orders before the next start, with two sessions of which the one with the higher number has the lower count (no order id twice), and the market-data and event readers passing the new records by. System tests: the old gateway is paused, the successor takes over, the old one is let go and sends: nothing of it is applied, and it stops. An idle fenced gateway stops |
| 4. The reset, and every report from 30 seconds before the loss | A system test: fills while the session is connected and after the gateway is killed. A Logon without `ResetSeqNumFlag=Y` is refused with a Logout that has the text, and the gateway sends no resend request. With the flag the session starts at 1, and every report from 30 seconds before the loss arrives with its `ExecID`, those before the fence marked `PossResend=Y`. The same with the gateway away for longer than the hold, with fills all the while (the hold is shortened for the test). The same for a session that was logged off when the gateway was lost. A fill and a cancel on disconnect that land between a disconnect and its logoff record arrive at the next Logon. A report sent again of a replace that crossed the book has the fills' `ClOrdID` right. A cancel and a replace that the engine refused just before the gateway was killed: the `OrderCancelReject` arrives, with its `ClOrdID` and `OrigClOrdID`, marked; a refused cancel of the venue's own makes none. A later Logon to the same running gateway continues its numbers and gets the reports since its logoff, unmarked. A day end cuts a logged-off session's tail |
| 5. A known `ClOrdID` is not sent again | A system test: after a restart and after a takeover the client sends again an order, a cancel and a replace that were applied. Each is refused as a duplicate and the book is unchanged. A `ClOrdID` with a byte above 0x7F. A `ClOrdID` of an order that closed within the retention |
| 6. A request in no log is processed once | A system test: the gateway is killed between taking a request and sending it (a test hook holds the send). After the restart and after a takeover the client sends it again, and it is applied once |
| 7. A suspended order | A system test: a suspended good-till-date order, a restart, a takeover. It is suspended, and its expiry sends no cancel. After the expiry and a second restart it is gone |
| 8. A real crash | The takeover tests kill the gateway's process (`kill -9`), with sessions connected and requests in flight. A read-back with the shard trading and an answer large enough to outlast the ring. A read-back after a shard's log was restored, with a replica that has not yet met the fork: it does not answer, and another does |
| 9. The journal and the spare's replay are gone | The build has no such class or setting. A start-up test: a `market.session.replication.*` setting, and the epoch setting, refuse the start |
| 10. No wait on the path | "What is measured" |
| 11. The documents | ADR 043, ADR 020, ADR 041, ADR 054 (decision 5), ADR 055, Feature 036, Feature 014, `api-contracts.md` (the reset after a gateway loss, `PossResend=Y`, a Logon refused for want of a replica, Rule D-1 on a `ClOrdID` with a lost byte), the settings catalog, the session, cluster and aggregation modules' documents, `RELEASES.md` |

The replicas' comparison tests (ADR 055) gain: a `ClOrdID` that closes in one shard and is used in
another, read in both orders; sessions that log on and off, and a fence, with two replicas that
read at different paces; a tail's reports leaving at the hold, and not leaving after a gateway's
last entry.

## As built: sections 1 to 3, and a replica's answers (T-0543)

The user split step 3 in two on 2026-12-03 ("Two tasks"). T-0543 puts in each shard's log, and in
the replica, what a gateway reads back, and lets the shard give the epoch. Nothing reads the new
state yet: the gateway keeps its journal and its spare's replay until T-0513. What follows is where
the build differs from the sections above, or settles what they left open.

**Formats.** The cluster protocol is format 3, the client block version 2, a member's directory
format 5, the service's snapshot version 6 and a replica's checkpoint version 2. A gateway's
protocol with a replica is new (version 1). Each of the older ones is refused, never read.

### Section 1 as built

*Since T-0588 ([ADR 060](060-deciding-replica-lease.md), section 2): an `OPEN_EPOCH`'s body is the asker's token and
then a lease token (0 for a producer that holds no lease; the deciding replica's etcd create revision). A shard
keeps, with each producer's marks, the highest lease token it has granted under (snapshot version 8), and answers
an open under a lower one with an `EPOCH_GRANT` of epoch 0, writing nothing and taking no command number; the asker
is then fenced (`SUPERSEDED`). The cluster protocol's format version is 5.*

- **`OPEN_EPOCH` (ingress kind 14)** is not a numbered request. Its body is a token. The service
  gives the producer the higher of its last epoch plus one and the log's time in seconds since
  2026-01-01, sets its request mark to 0, takes a command number, writes the fence record
  (`OUT_FENCE`, kind 8: the producer and the epoch) and answers with an `EPOCH_GRANT` (the epoch,
  the token, the fence record's number and its incarnation). The client tells its output's reader
  of that record's number, as it does of an acknowledgement's, so that a fence record whose offer
  on the output was lost is asked for. A shard with no incarnation gives
  none, and the client asks again.
  - **A request in any other epoch than the one given is refused** (`STALE_EPOCH`): an older one,
    one that was never given, and any request of a producer that never opened one.
  - **The log's time may go back:** the next epoch of a producer is still higher than its last
    (tested). Epochs are per producer, so two producers can have the same number.
- **A client asks by itself** before its first numbered request, and again every half second until
  it is answered, each time with a new token. **A client that holds an epoch asks for no other,**
  whoever asks it to (the stand-in's finding on the branch: a spare's takeover logged its sessions
  on, which opened the epoch, and then opened a second one, whose fence record logged those
  sessions off in the replica). Only a restored log makes a client ask again, and it keeps its old
  epoch until the new one is given, so that the acknowledgements still on their way count. A request's epoch and its number in the epoch are
  written when the request is offered, so a request can wait in the outbox before the grant.
  A gateway does not yet ask at its start: its first entry (a session's logon) does. A spare asks
  at its takeover, which is its fence.
- **A fenced client sends nothing more.** Its sends answer "fenced", and its outbox is not sent
  again. It is fenced by a `STALE_EPOCH` refusal, or by a fence record of its producer with a
  later epoch than its own, which the output's reader gives it.
  - **The later record is told by its epoch, not by its number.** An epoch that a shard gives a
    producer is higher than every one before, so within one incarnation the two orders are one.
    A record read before the client's own grant is kept and judged at the grant.
- **A fenced process stops:** `AeronClientTerminationGuard.stopFenced` starts the orderly shutdown
  (the ordinary one: the FIX engine and its library are closed as at any stop, which closes the
  acceptor and disconnects the sessions) with **exit status 71**, and halts the
  JVM if the shutdown does not end in the configured time. The gauge is
  `matching.cluster.producer.fenced`. **The supervisor does not read the status yet:** an exit
  because of a fence counts towards its limit on restarts until T-0513 (section 6).
  - This holds for every producer, not only a gateway: an admin process that is fenced (another
    process with its producer id opened an epoch) stops too.
- **A restored log.** A fork is the sign of a restore. A client learns of it in three ways, and
  acts on the first: the incarnation that the shard answers when the client's session connects
  again; **the new incarnation that the leader sends every connected client when a fork is
  applied** (new); and the fork's record in the output, when it names the client's incarnation as
  the one it forks from. A gateway (the `session-active` profile) then stops as a fenced one does.
  Any other producer opens its epoch again, and sends its unacknowledged requests in the new one.
  - **Not as designed:** a reader does not look at every record's incarnation. A record of another
    incarnation can be one of the log's earlier ones, published again for another consumer, and
    it would stop a gateway for nothing. Only a fork's record is looked at, before its number.
  - **A producer that sends a request to a restored log before the fork** is refused if the
    restored log has not its epoch, and stops as a fenced one. The restore's procedure already
    says to stop every gateway and to fork before anything else is started.
- **The fork is not a numbered request any more, and the fork tool opens no epoch.** Its fence
  record would lie after the restore's boundary and before the fork's record, in the old
  incarnation, and a reader at the boundary could not read past it. A fork to the incarnation
  that the log is already in changes nothing.
- **Each shard's client of a process has an answer stream of its own** (4260 plus the shard's
  index).
- **The `FENCE` request (kind 7) and the epoch setting are gone.** A process that is given
  `market.transport.matching-channel.cluster.epoch` does not start, and says why.
- **Not built here: ids that do not lean on the clock.** A gateway's order ids and its own
  `ExecID`s still start above its start time in seconds, shifted by 20 bits, as before; they no
  longer come from the epoch. The count from the logs needs the read-back (T-0513). The replica
  already keeps each producer's highest count.
- **The leader refuses a replay request below its ring** (section 4, step 5) with a
  `REPLAY_REFUSED` that names the first record asked for and the first that the ring can give
  (which, on a leader that has written nothing since it started from a snapshot, is a record that
  does not exist yet). Nothing is published for the request. The reader stops asking for that
  record and says so in its log. **What a gateway then does (start again from step 3) is
  T-0513's:** until then it reads no further, as before this change, when it was not told.

### Section 2 as built

- **The entry's header has the client's sequence number** (a long at offset 20; the header is 28
  bytes, and a client block at most 1,856). FIX gives the message's `MsgSeqNum`, FIXP its sequence
  number, and a message released later from the throttle's queue its own. A request that the
  gateway made itself (cancel on disconnect, an expiry) has 0.
- **A session's logon (kind 15) and logoff (16)** carry the session's number and its
  `SenderCompID`, which is the same text as in its orders' blocks. The gateway sends the logon
  when the session is registered with its participant connected (**not yet "when it holds what the
  session is owed"**, which is T-0513's Logon), and the logoff at its disconnect, before the cancel
  on disconnect. **A session that a spare takes over offline has no logon entry until its
  participant's own Logon** (Codex's finding on the branch: the entry was sent at the takeover, and
  the replica would have trimmed the tail of a participant that was still away). A displaced
  connection's logoff is sent too, with its own number.
- **The alive entry (kind 17)** is sent by the gateway's client of a shard when it has an epoch
  there and has sent that shard no request for `market.session.alive-interval` (10 seconds). One
  whose requests wait unacknowledged (an election) still adds an alive entry each interval.
- **A replace's block (type 4)** is the order as the gateway's context holds it after the replace:
  a replace that names no peg field keeps the order's peg values. Its `ExecInst` text is the
  replace's own, and only where a replace may change `ExecInst`; else the block has the applied
  flags and no text. **A replace whose block does not fit an entry is refused** with the text of
  an order that is too long, before a check counts it. A replace from another producer than a
  gateway has no block, and the replica keeps the block that it has.
- **The counted value** is a long in the block: what the session's exposure tracker holds for the
  order after the checks, or 0 if no open-exposure limit applies.
- **A cancel's command carries the cancel's own `ClOrdID`** (it carried none): the shard copies
  it into the cancel's reports, as it does a replace's, and a refusal of a client's cancel has it,
  which sections 3 and 5 count on. A cancel that the gateway makes itself has none. The first
  run of the system tests showed that it was missing.
- **A suspended order's end (kind 13)** names the order, the reason (1 its expiry, 2 its
  client's cancel) and the `ClOrdID` of the client's cancel, which is a used one from then on. The gateway now follows a suspended good-till-date order to its expiry from
  its acceptance, and the queued expiry itself says that the order is suspended, so that a
  client's cancel that races the expiry cannot turn it into a cancel to the engine. **Its context
  stays, and nothing is sent to the client** (T-0496). An order that
  expires and is then cancelled sends two ends; the second names no record. **A client's cancel
  changes nothing of the order unless the shard takes its end entry:** the order keeps its
  `ClOrdID`, so the client's next cancel still names it and sends the end.
- **Each of these entries has one output record:** `OUT_SESSION` (9), `OUT_ALIVE` (10),
  `OUT_SUSPENDED_END` (7), each a header alone. The engine decodes none, and every reader passes
  them by (tested for the live readers, the recorder, the gap filler and the scan).

### Section 3 as built

- **The switch to a replace's block** is as designed, and is made once for an entry: the record
  keeps the log position of the replace whose block it has.
- **Used `ClOrdID`s** come from every block (a new order's, a suspended order's, a replace's) and
  from the `ClOrdID` of every report of an order that has a record, which is the request's own (a
  cancel's too). **A cancel that the engine refuses for an order that has closed is not kept:**
  its report names no record, so no session. A replace's block names its session itself, so **a
  replace that arrives after its order closed is kept as a closed order's,** from the shard's time
  at its entry.
- **The tail's rule is applied when a tail is touched** (a report is added, the session logs on or
  off, its gateway is fenced, a checkpoint is written, an answer is made), not at every entry. A
  gateway's last entry time only grows while it holds the epoch, so this gives the same tails.
  The fence's own entry is the successor's, and moves no report out; it is not counted as an entry
  of the producer at all, so that a log time that goes back after a fence costs a session that
  logs on again no report.
- **A fence record logs off the producer's sessions in that shard only.** A logoff entry that
  names another number or another gateway than the session's last logon changes nothing.
- **A suspended order's end** ends its record. One that names an order with no record, or one that
  is not suspended, changes nothing.
- **A replica that is given another retention or hold than its checkpoint was made with** does not
  start from it: it stops, and names both. A checkpoint copied from a peer is checked after it is
  installed: the replica stops the same way, and its next start refuses the same file, until its
  settings are the peers' or the file is removed.

- **Not kept: a closed order's context** *(user, 2026-12-03: "Fix four, state two", on Codex's
  second pass)*. A record ends when its order closes, and what arrives for the order afterwards
  names no record, so no session. Two kinds of report are therefore **not in a session's tail,**
  and a client whose gateway is lost within the hold of one is not sent it again:
  - **the engine's refusal of a cancel or a replace that reaches the shard after its order has
    closed** (the ordinary race of a cancel against the order's last fill). A late cancel's own
    `ClOrdID` is not kept as a used one either; a late replace's is, from its block;
  - **a bust of a fill of an order that has closed,** which is the usual case of a bust.
  To keep them, a replica would hold each closed order's session, its last `ClOrdID`s and its
  fills for the retention, in memory and in every checkpoint, for every order closed in the last
  10 minutes. That is a design of its own: T-0545.
- **A report's `ClOrdID` is kept as a used one only for a request with no block** (a cancel). A new
  order's and a replace's whole `ClOrdID` is in their block; the report carries the 64 bytes that
  the matching command holds, which for a longer `ClOrdID` would be another text. A cancel's
  `ClOrdID` longer than 64 bytes is kept as its first 64 (no decoder passes one yet, T-0508).

### A replica's answers (section 4, step 3)

- **Where:** `market.aggregation.gateway-endpoint` (the orchestrator gives each replica a third
  port for it). Aeron over UDP, not authenticated, as the checkpoint's copy is.
- **The three requests:** the heading (ready, incomplete, the retention and the hold, the place
  applied in each shard); the state as of a fence; a session's tail.
- **The state** is asked with the producer's id and each shard's fence record by its incarnation
  and number. The replica answers "not at the fence" until those are the producer's latest fence
  records that it has applied in every shard, so a replica on an abandoned stretch never answers.
  The answer is everything of that producer: its open records with their blocks, quantities,
  fills' value and both `ClOrdID`s, its used `ClOrdID`s, and its highest count over the shards.
  **It is the replica's state when it answers, not at the fence:** it holds what the asker itself
  has sent since, which the asker also has. A request that names another number of shards than
  the replica reads is refused as a bad request.
- **A tail** is asked with the session's `SenderCompID` and the asker's place in each shard, by
  its incarnation and number. The replica answers "behind" until it has reached those places in
  its own history, and then gives, for each shard, the tail's reports up to the asker's place.
  **It keeps, for each shard, the incarnation of the records that it applied** (the first record of
  each incarnation, in its checkpoint), so a replica that reads an abandoned stretch of a restored
  log does not answer, however far it has read (Codex's finding on the branch).
- **An answer is assembled on the applying thread** between two records, and sent from the
  server's thread in chunks of 32 KiB. One request is answered at a time.
- **The client is in the build** (`ReadBackClient`, in `market-aggregation`), and no gateway uses
  it yet.

### The branch's review (T-0543)

- **The stand-in, four rounds.** Round 1: changes requested. A spare's takeover was given two
  epochs, and the second fence record logged off, in the replica, the sessions that the spare had
  just logged on; a producer that opened again after a restore could apply a request twice; a
  replay that one leader refused was never asked of the next. All fixed ("Section 1 as built").
  Rounds 2, 3 and 4 (on those fixes, and on the fixes for each of Codex's two passes): approved.
- **Codex (v0.169.0, `gpt-6.2-sol`), first pass, on the approved version:** four findings, all
  taken: the grant did not tell the reader of its fence record; a session taken over offline got
  a logon entry; a suspended order's expiry could become a cancel to the engine in a race with its
  client's cancel; a tail could be answered from an abandoned stretch of a restored log.
- **Codex, second pass:** six findings. *(user: "Fix four, state two".)* Four are fixed: a report's
  64-byte `ClOrdID` kept beside a block's whole one; a suspended order's cancel that changed the
  order before its end entry was taken; a reattach's logon entry without its sequence number; a
  second order context made for each replace's block. Two are stated as losses under "Section 3
  as built", with T-0545 for them: a late refusal's and a closed order's bust's place in the
  tail. The stand-in checked the four fixes (its round 4); Codex did not review a third time.
- **The system tests' first run** found two faults before any review: a cancel's own `ClOrdID`
  never reached the log, and a fenced stop skipped the ordinary close of the FIX engine.

### The tests, by acceptance box of T-0543

| Box | Tests |
|---|---|
| 1. No epoch twice; the fence with the old process running; a fenced gateway stops | `ProducerMarksTest`, `MatchingClusteredServiceTest` (two openings in one second, a log time that stands still or goes back, a lost answer asked for again). `ClusterEpochFenceTest` on real clusters: the old client is refused while it still runs and sends, its outbox is not sent again, an idle one learns it from the output. `FencedGatewaySystemTest` over real processes: a second producer with the gateway's id opens its epoch while the gateway runs with a session logged on; the gateway logs its participant out and exits with status 71, both replicas show its session logged off since the fence record and no entry of the old gateway after it, and the gateway that the agent starts again fences the test's producer in turn |
| 2. The setting and `FENCE` are gone; no numbered request, no epoch; an answer stream for each shard | `MatchingChannelSettingsTest` (the setting stops the start). `ClusterEpochFenceTest.aProcessThatOnlyReadsOpensNoEpochAndIsNeverFenced`. `ClusterSessionEntriesTest` (two shards, one process). The fork tool: `ForkShardLogMainTest`, `MatchingClusterIncarnationTest` |
| 3. The new entries, each with a record, sent by a gateway; the client's sequence number; every reader passes them by | Cluster: `MatchingClusteredServiceTest.theNewEntriesArePassedByAndWriteOneRecordEach`, `MatchingClusterClientBlockTest` (each entry read back from a member's log, with its sequence number; the recorder, the gap filler and three members on a stream with the new records), `OutputStreamReaderTest`, `OutputRecordingScanTest`, `OutputRecorderTest`, `OutputGapFillerTest`. Gateway: `NewOrderBlocksTest`, `SessionDispatcherTest`, `ArtioFixTranslatorClientBlockTest` (a replace's block, the counted value, a suspended order's end and its expiry), `GtdExpiryMonitorTest`, `ArtioOrderEntrySessionsTest` and `ArtioMarketAcceptorBranchesTest` (logon and logoff entries, the message's `MsgSeqNum`), `FixpOrderRequestsTest` |
| 4. What a replica keeps; checkpoints equal byte for byte | `ReplacedAndFilledRecordsTest`, `ReadBackStateTest`, `ReportTailTest`, `CheckpointBytesTest` (five interleavings of two shards, a restart after every record, touched or not), `ReplicaClusterTest.aGatewayReadsItsStateBack` (two real replicas at different paces), `AggregationReplicaSystemTest` over the FIX wire |
| 5. The three answers, against the client in the build | `ReadBackAnswersTest`; `ReplicaClusterTest.aGatewayReadsItsStateBack`; `AggregationReplicaSystemTest` asks both replicas' endpoints (a fence with the right number and another incarnation is not answered) |
| 6. The leader refuses a replay below its ring | `OutputStreamTest`, `MatchingClusteredServiceTest.aReplayFromBeforeTheRingIsRefused`, `OutputStreamReaderTest.aRefusedRecordIsNotAskedForAgain`, `ClusterSessionEntriesTest.aConsumerBehindTheLeadersRingIsToldAndStopsAsking` |
| 7. Older formats are refused | Protocol 2, snapshot 5, directory 4, block 1 (`MatchingClusteredServiceTest`, `ClusterFormatAuthenticatorTest`, `ClusterDirectoryFormatTest`, `ClientBlockTest`, `ClientBlockReaderTest`); checkpoint 1 and other values (`CheckpointFileTest`, `ReplicaStartTest`, `CheckpointCopyTest`) |
| 8. Latency | `performance-targets.md`, "The epoch that the shard gives, and a replace's block — T-0543 measurements" |

### Not tested


- **The fenced stop's time.** A fenced gateway with one session connected took about 8 seconds to
  exit on the laptop (the ordinary shutdown of the FIX engine with a session to log out; the
  watchdog halts at 20 seconds, `market.artio.termination-shutdown-timeout-seconds`). Where the
  time goes was not looked into, and a participant that does not answer the Logout was not run.
- An order kept for its resend after a takeover whose first kept event is a cancel's (unit-tested
  only: `OrphanOrdersClOrdIdTest`).
- Exit status 71 on a cold spare, an admin process or the migration follower: nothing provokes it
  in the suite.
- A real replica on an abandoned stretch of a restored log (the incarnation mismatch is tested
  against a real replica with a made-up incarnation, and in unit tests).
- A fork's new incarnation that reaches no client (each of the leader's three offers refused): the
  fork's record in the output and the next connection's answer are the other two ways.
- Epochs past the int's range (the year 2094), beyond the refusal's unit test.
- A replica's answers under load, and an answer larger than a few megabytes.
- What the alive entries and the session entries cost a shard with many gateways.

## As built: sections 4, 5 and 7 (T-0513)

The user split the takeover request off before this build started ("Split off the takeover
request"): section 6 is T-0547's. What follows is where the build differs from sections 4, 5 and 7
above, or settles what they left open.

### Section 4 as built: the read-back

- **When.** Before either acceptor (FIX or binary) is bound: at a gateway's start, and, for a cold
  spare, when the binding names its host. A spare opens no epoch and reads nothing before that.
- **Choosing a replica** is as designed. A replica is asked for its heading with 2 seconds for the
  answer, and the gateway asks every replica again every 200 ms, saying so in its log every
  10 seconds. `market.session.read-back.replicas` is required: a gateway on a matching cluster that
  is given none does not start.
- **The reader of a shard's output reads nothing until it has the gateway's fence record,** and then
  reads from the record after it. *(Before this, a consumer asked the leader for the output from
  record 1, which a shard that has run for a while refuses: a restarted gateway read no further.)*
  A fence record that arrives before that is still given to the client, which judges it at its
  grant, and a fork's record is still looked at.
- **The kept events** are kept in the gateway's transport of each shard, off the heap, 192 bytes
  an event, in chunks of 4,096 that are made as they are needed, up to
  `market.session.read-back.kept-records` (1,000,000: about 190 MB for a shard).
- **The state is asked as of the fence, by its identity** (the grant now gives the client the fence
  record's incarnation). The answer is taken only if its place in each shard is at or after the
  record from which that shard's events are kept. A replica that answers "not at the fence" is
  asked again every 200 ms, and after 10 seconds, or at once if it fails or does not answer,
  another replica is chosen.
- **After the release, the kept events are taken before the stream is read again,** so that they
  drain on a busy shard, and **a release that was asked for a hold is not made for the hold that
  starts again after it.** *(Codex's findings on the branch.)*
- **An event at or before the state's place is never applied,** whenever it arrives: if the
  gateway's reader was behind the replica's place when the output was released (a hole that is
  filled later), what it then reads up to that place is dropped. *(The stand-in's finding.)*
- **When a shard's kept events are lost** (more arrive than may be kept, or the leader cannot fill
  a hole in them): what was built is dropped, that shard keeps again from its next record, and the
  state is asked for again once a replica's place covers that record. The epoch is not opened
  again. (On a shard that then goes quiet, the next record is at the latest the gateway's own
  alive entry, 10 seconds on.) **With several shards, a loss in one shard that is found after another shard was released
  stops the process** (its next start reads back): the state is one for all shards.
- **A gateway that is already serving and has a hole in a shard's output that the leader cannot
  fill stops,** with the fenced exit's status, and reads back at its next start. *Not as designed:*
  section 4 has it start again from step 3. That is built for the read-back only. Rebuilding the
  state under connected sessions and pending requests is not built: a gateway that is some 32,000
  records behind a shard is stopped, as one whose shard's log was restored is.
- **What is built from the answer:** a context for each open order from its block (terms, account,
  sender, peg values, the applied `ExecInst` flags), both `ClOrdID`s, the quantities and the fills'
  value, and whether it is suspended; the `ClOrdID` index; each session's open exposure, from the
  blocks' counted values, and the resting-order counts (a suspended order is in neither, as when it
  was taken); the good-till-date orders, which are given to the expiry monitor once the output is
  released, so that those already due are expired before any Logon, as after a restart elsewhere.
  - **A used `ClOrdID` that is not an open order's current one** (a closed order's, and one that an
    open order had before a replace) is kept for the gateway's own `ClOrdID` retention from the
    read-back on, not from its order's close: it can be refused as a duplicate for up to the
    retention longer than on the gateway before.
  - **An open order whose instrument the gateway does not know stops the read-back,** and so the
    start: the gateway does not serve with an order missing.
  - **The `ClOrdID` index is keyed as the block is,** in a running gateway too: a `ClOrdID` is
    looked up, and kept, as its text reads from a client block (a byte that the FIX decoder lost
    is `?`). So a `ClOrdID` with such a byte is found again after a gateway loss, and two texts
    that are equal in their blocks are one `ClOrdID` to Rule D-1.
  - **Two records under one `ClOrdID`** (from a gateway of an earlier build) are both built, the
    index names the later one, and the gateway says so in its log. *Not built:* the refusal of a
    request that names such a key.
  - **Rule D-1 on a running gateway is as before this task:** a cancel or a replace takes the
    order's `ClOrdID` over, and the one before it is free again there. After a gateway loss that
    earlier `ClOrdID` is a used one from the replica, and is refused for the retention. The two
    differ; the stricter one holds only after a loss.
- **The ids.** An order id's count starts above the producer's highest count in the answer, and no
  longer above the start time. **A new session's number is above every session number in the
  orders read back** (new: so that no new session shares its number, and with it its exposure
  count, with an order of the gateway before). A session's number has 16 bits, so with orders
  that stay open across very many gateway starts the numbers wrap, and a new session can then
  share one: not handled. **A gateway's own `ExecID`s are the identity of its
  fence record in shard 0, a full stop, and a count from 1** (`<20 characters>.<n>`): an output
  record's `ExecID` has no full stop.
- **The FIX store.** A gateway on a matching cluster keeps its order-entry sessions in working
  files, which are new at every start, whatever `market.persistence.session-path` says; it says so
  in its log if the setting is given.
- **The orchestrator** gives both session roles every replica's endpoint, refuses a cluster
  manifest with a session process and no replica, and starts the replicas after the members and
  before every other process. A replica declares no readiness, so "before" is the start only: the
  gateway's own wait for a ready replica does the rest.
- **Not read back,** as designed: a session's rate-limit state, the firm-wide trackers, positions
  and daily volumes (T-0522). **Nor an instrument's shard after a move** (the gateway's route is its
  configuration's until the migration agent changes it): not looked into here.

### Section 5 as built: a participant logs on

- **The numbers.** The session's first Logon since the gateway started must have `MsgSeqNum` 1,
  which a Logon with `ResetSeqNumFlag=Y` has. Any other is refused with a Logout whose text is
  "This gateway has started since your last session: log on with ResetSeqNumFlag(141)=Y and
  MsgSeqNum(34)=1". The Logon is refused where it is authenticated, after its password and its
  dialect, so the FIX engine compares no number and asks for no resend. A session counts as having
  logged on only once its waiting reports are sent: a first Logon that came to nothing is followed
  by another first Logon.
- **What the gateway knows of a session,** in memory only: whether it has logged on since the
  start, the last record of each shard that the gateway itself sent it, and whether a report of
  its orders was read since and not sent (the session is then **owed** a tail). **A report of a
  session that is logged off is not kept anywhere in the gateway.** No session is held offline on
  a matching cluster.
- **The reports that wait** are fetched from a replica when the Logon arrives, on threads of
  their own (eight, so that no Logon waits behind another's replica), with the Logon held: at a
  first Logon always, at a later one only if the session is owed. The tail is asked as of the
  gateway's place in each shard, and asked again every 2 ms while the replica is behind that
  place. **With no answer within 5 seconds of the Logon's arrival the Logon is refused** with a
  Logout whose text is "The reports that wait for this session cannot be fetched now: log on again
  shortly", also when its fetch has not had its turn yet (every thread waits for a replica).
  **With more than one replica, one request gets half of the time that is left,** so that a
  replica that is silent does not use up the Logon's time before the next one is asked, and the
  Logons that come after ask that next one first. *(Codex's finding.)*
- **A session stays owed until it is logged on with its reports sent.** A Logon that comes to
  nothing (no replica, the connection ends, a logon gate refuses it, a report is not taken) leaves
  it owed, and its next Logon fetches again. A tail is everything after the last record that the
  gateway itself sent, so fetching again repeats nothing. *(The stand-in's blocker on the branch:
  the first build counted the reports and reset the count at each Logon, so a failed Logon lost
  them.)*
- **Reports that are read while a Logon is on its way are held in the gateway,** as designed: from
  the moment the tail's place is taken until the session's reports are sent, each report of the
  session is kept as it was made (a copy of the report), up to 100,000 for a session. *(The first
  build fetched another tail in their place, up to five times, which a busy session never got
  through: the stand-in's finding.)* Past 100,000 the session is logged out with a text, and
  stays owed.
- **They are sent on the thread that routes the shards' events, between two events,** once the
  session is registered, in the output's order: first the tail's reports after the last record
  that the gateway itself sent, each made from the replica's snapshot of the order right after
  the record, with the record's `ExecID`, those at or before the gateway's fence record marked
  `PossResend=Y`; then the held reports that are after the tail's place, as they were made (all of the held ones,
  when no tail was fetched: Codex's finding). The
  engine's refusal of a client's cancel or replace is sent as an `OrderCancelReject`, marked the
  same way on a FIX session. **The logon entry** then goes to the shards.
- **They are sent 256 at a time,** with the other sessions' events routed between two batches, so
  that one session's long tail does not hold up the others' reports for its whole length. The
  session stays pending meanwhile: its own reports of those events are held, and sent after.
  *(Codex's finding. A session that does not take a report still stops the thread for up to the
  send's ten seconds, once, and is then logged out.)*
- **The sending and the logon entry are those of one Logon.** If the participant's connection
  ends and it logs on again before they are done, the work of the Logon before does nothing: it
  sends nothing more, logs nobody out, and its logon entry is not sent. A logon entry that still
  waits when its session ends is never sent, so that no entry says that a session is on which is
  gone. A session that is registered only after its connection has ended (a library that lags)
  is sent nothing, and takes nothing of the participant's next Logon. *(Codex's finding, and the
  stand-in's on its fix.)*
- **A tail belongs to one Logon.** A tail whose fetch was slow, and whose participant has logged
  on again since, is dropped: it is as of an older place. A session that is registered without
  the tail that its Logon needs (it came in on another connection than the one whose Logon is
  held), or whose reports are not all sent, **is logged out** with the text "The reports that wait for this
  session were not all sent: log on again", and stays owed: no session is logged on without its reports.
- **A report that a logged-on session does not take** (ten seconds of back-pressure, a session
  that the dialects refuse) **ends the session:** it is logged out with the text "A report could
  not be sent on this session: log on again to receive your reports", and is owed from there on.
  If the Logout is not taken either, the connection is ended without it.
  A report that the session's dialect cannot encode is passed, with an error in the log: it can
  never be sent.
- **A Logon for a participant whose session is logged on** changes nothing of that session's
  reports: the FIX engine refuses a second connection of a session, or lets it take the first
  one's place, as before.
- **Not kept: anything for a logged-off participant that is in no shard's log.** No session is
  held offline on a matching cluster, so a message that the session layer makes itself for a
  participant that is away (an RFQ message, where RFQ runs beside a cluster) is not delivered at
  its next Logon. The orchestrated cluster deployments run without RFQ. *Not looked into further.*
- **A tail's report whose order cannot be made** (its block is of another version, or its
  instrument is not known to the gateway) is not sent, and is passed: the gateway says so in its
  log.
- **FIXP sessions** keep their own reports whether or not they are connected, in a store that is
  not continued across a gateway's start. At the read-back, before the output is released, each
  configured FIXP session is given its tail from the replica, once (a read-back that starts
  again gives it only what it lacks), so its store holds what the gateway before may not have
  delivered; its client negotiates again. **On a matching cluster a FIXP session's store is kept
  in memory and is new at every start of the gateway,** whatever `market.persistence.session-path`
  says, as the FIX sessions' store is: a store reopened from a start before would let a client
  continue the old session. Each configured session is given an empty store at the start, under
  the id of all zeroes (which no client can negotiate while it is there): the read-back puts the
  tail into it, and the client's Negotiate carries it over to the store of its own id, as at any
  supersession. *(The stand-in's finding: a session has no store before its first Negotiate, so
  the first build gave the tail to nothing.)* The store's limit is
  `market.order-entry.fixp.retention.memory-max-bytes` (and `retention.max-messages`): a tail
  that does not fit, so that the store drops its oldest reports to take the newest, also stops
  the start. *(Codex's finding.)* **A tail that no replica gives in three tries, that is not given, or
  that the session's store does not take in full, stops the gateway's start:** the session's store is empty and a FIXP Logon
  fetches nothing, so without the tail its client would never get those reports. *(Codex's
  finding: the first build logged it and started.)* *Not tested over the wire.*
- **The state's own heading decides whether it is installed:** a replica that was ready and
  complete when it was chosen, and whose state says otherwise, is passed over for another
  (unless an incomplete one is allowed). *(Codex's finding.)*
- **The good-till-date orders are registered for expiry before the shards' output is released,**
  and those already due are expired then: an order's end that arrives after the release finds
  the order registered and takes its expiry away. A read-back that starts again forgets what the
  state before registered, and an expiry that the monitor's thread had taken already is neither
  sent nor queued again. *(Codex's finding: registered after the release, an order that had
  ended meanwhile was registered from the state, and could be expired though closed.)*
- **A read-back that fails stops the process,** at a gateway's start and at a spare's takeover
  alike (exit status 71 there): the spare has opened its epochs by then, so one that stayed up
  without binding would leave order entry with no gateway. Its next start reads back again.
  *(The stand-in's finding.)*
- **One thread owns what is known of a Logon and of what a session is owed:** the thread that
  routes the shards' events. The FIX engine's thread (a Logon, a connection's end), the
  library's (a session registered, a session's end), the fetch threads (a tail) and a Logon's
  time-out only hand their work to it, and it does that work in the order given, between two
  events. So **a report on its way to a session takes no lock**, and no two threads decide about
  one session: a Logon of a participant is decided only after the send before it has returned,
  so a report that is not taken ends the session that it was for, never the participant's next
  connection. A Logout that the gateway sends names its connection, and is not sent to a
  connection that took its place; a session's end counts only for the participant's registered
  session. *(Reworked on the user's decision after the review found a new race in this place in
  each of nine rounds: the first build shared this state among four threads under one monitor,
  which every report also took. Codex's findings.)* **The cost:** a Logon is decided one turn of
  that thread later, and while that thread waits on a session that does not take a report (up to
  the send's ten seconds, once) no Logon is decided.
- **Not built: a report sent again that is exactly the first.** The order's quantities, average
  price, terms and `OrigClOrdID` are the replica's right after the record, as designed. The text
  of a cancel that the gateway asked for is not sent again (the record has none), and an
  `OrderCancelReject` sent again names the order's `ClOrdID` as its `OrigClOrdID`, as stated under
  "What a client sees, and what is lost". **An expiry is sent again as a cancel:** the first
  report of a good-till-date order's end has `ExecType=C` (Expired), which the gateway before
  made of the confirmation of its own cancel; the record is a cancel's, and the report that is
  sent again has `ExecType=4`, with the same `ExecID`.

### Section 7 as built: what is removed

- **Gone from the code:** the session journal, its publisher, follower and records, the
  replication archive, the follower sessions, the routing that follows the active, the takeover's
  drain and floors, the orphan orders, and their tests.
- **`market.session.replication.*`:** a process that is given any of the eleven keys does not
  start, and names the key. No process opens the replication archive's directory or reads a journal
  recording; the directory can be deleted.
- **The rule that replication allows one FIX version** is gone: every gateway has FIX 4.4 and
  FIXT.1.1.
- **Kept:** the cold spare, which waits to be named, and the binding in etcd (section 6, T-0547).
  **The order-context log and T-0404's repair** stay for Topologies B and C until T-0526 *(user)*.
- **Topologies A, B and C are not changed:** a session there keeps its numbers, its offline
  session and its resend, as before.

### The tests, by acceptance box of T-0513

| Box | Tests |
|---|---|
| 1. A gateway with empty directories serves its open orders | `GatewayReadBackSystemTest` over the FIX wire on Topology D with two replicas: the gateway's process is killed and its agent starts it again; a cancel, a replace and a fill of the orders read back, with `OrigClOrdID`, account, expiry and filled quantity. Unit: `ReadBackInstallerTest`, `GatewayStateInstallerTest`, `GatewayReadBackTest` |
| 2. The reset, and the reports again | The same system test: a Logon at another number than 1 is refused with the Logout's text and no resend request; with the reset every report of the session arrives again with its `ExecID`, marked, in order; a participant that was logged off gets its reports; a later Logon to the same gateway continues its numbers and its reports are not marked. Unit: `WaitingReportsTest`, `GatewayLogonsTest`, the poller's and the acceptor's tests |
| 3. A known `ClOrdID` is not sent to matching again | The same system test: an open order's `ClOrdID`, a replaced one, a closed order's and a cancel's own are each refused as a duplicate, and an order sent again with `PossDupFlag=Y` whose `ClOrdID` is in the logs is neither applied nor answered, after the restart and after the takeover |
| 4. A request in no log is processed once | The same system test: an order sent again with `PossDupFlag=Y`, and a new one, whose `ClOrdID`s are in no log are each acknowledged once |
| 5. A suspended order | The same system test: a suspended good-till-date order is read back as suspended, and its cancel is its end (its record ends in both replicas). That its expiry sends matching no cancel is unit-tested (`GtdExpiryMonitorTest`, T-0543): no system test waits for an expiry |
| 6. A failover after a real crash | The same system test's second case: host-1's agent and processes are killed with sessions connected, the binding names host-2, and the spare reads back and serves |
| 7. The journal and the spare's replay are gone | The classes are gone. `MarketConfigValidatorTest`: each `market.session.replication.*` key stops the start |
| 8. No wait on the path | `performance-targets.md`, the T-0513 section |
| 9. The documents | This section, ADR 043, ADR 020, ADR 041, ADR 054, Feature 036, Feature 014, `api-contracts.md`, the settings catalog, the modules' documents, `RELEASES.md` |

## The choices, and who made them

**The user's, on 2026-12-03:**

1. **The rule: nothing that is not made from a log, and a reset after a gateway loss** ("Let's go
   with the recommendation"), with the behaviour as a setting and the client's sequence number in
   each entry for a later task. **The reset is the client's to ask for** ("Client must ask for
   it"): not chosen were a reset that the venue starts in its answer, and both.
2. "Move them to step 9": the order-context log and T-0404's repair.
3. "From the output at logon": no report is kept by a gateway for a logged-off participant.
4. "Replica keeps the reports": the report tail, and the dependency on a replica.
5. "Block on a replace, with exposure".
6. "The end entry here, replies in #496".
7. "Cut at the reset, as today".

**The user's from the first design that this one replaces,** each named on #513's checkpoint 3: the
daily reset's state "In the session mark" (no state is needed), the hold as a release by the
gateway (it is 30 seconds of the log's time in the replica), the rules for requests sent again
(the venue asks for none), and the token from etcd (the shard still gives the epoch).

**This design's, not asked** (each is reported to the user):

- Logon and logoff entries go to every shard, a fence record is a logoff, and an idle gateway
  says every 10 seconds that it is alive (section 2).
- Every start of a gateway resets its sessions, a restart on its own host too (section 4).
- A known `ClOrdID` sent again is refused as Rule D-1 refuses a duplicate today (section 5).
- FIXP sessions follow the same rule at a gateway's start (section 5).
- The rule on replacing an accepted takeover request is dropped (section 6).
- The used `ClOrdID`s are kept for 10 minutes; a fenced gateway exits; each shard's client has its
  own answer stream.

## Rejected

- **Session marks, and sequence numbers that continue** (the first design): a second store beside
  the logs, and 18 of its 33 review findings.
- **A token from etcd that decides who holds the fence** (the first design): it excludes the race
  of section 6, and needs etcd and the shards to agree for ever, an operator's step after etcd is
  rebuilt included.
- **One order of commands for the whole venue** (asked again by the user on 2026-12-03): it would
  remove what comes from several logs, and nothing of what comes from FIX's numbering or from the
  gateway. ADR 054 rejected it because it ends scaling by shard.
- **A gateway that reads the members' recordings itself:** the user's choice 4.
- **Reports kept in Artio's offline sessions:** the user's choice 3.
- **Starting with nothing when no replica answers:** a quiet loss.

## History

**The first design** (2026-12-03, commits `1854cc54` to `c1c0932d` on the task's branch) kept each
session's sequence numbers across a gateway loss. For that it had session marks (sent to the
replicas outside any log), a release of reports by the gateway, a takeover token from etcd, and
rules for the requests that a successor asked a client to send again. The stand-in reviewed it
three times (14, 11 and 3 findings) and Codex once (5). About 18 of the 33 findings, and every one
that led to a new one in the next round, were in state that is not made from a log. The user then
said that the design work was going into exceptional cases that architecture 1 was meant to make
simpler, and chose this design.

**Carried over from those reviews,** because they are about parts that this design keeps: the
read-back that outlasts the leader's ring (section 4, steps 2 and 5), a session with no open order
(step 3), busts, the `?` byte and clashes, the used `ClOrdID`s' key, a replica chosen before
anything is fenced, a suspended order's end, the market-data processes' shared producer id, a
shard's log restored under a producer, a fence record of an earlier start (Codex), and a replace's
own fills (Codex).

## Design review of this design

**Round 1 (the stand-in, 2026-12-03): changes requested.** One blocker and two major findings, all
in the new parts, each answered inside the rule:

| Finding | Where it is answered |
|---|---|
| The tail's 30 seconds ran on while a lost gateway's sessions still counted as logged on, so an outage longer than the hold lost reports | Section 3: the hold is counted on the gateway's own entries. Section 2: the alive entry |
| Reports made between a session's disconnect and its logoff record were never sent | Section 5: after the last record that the gateway sent |
| The reset at a first Logon could make Artio ask the client to resend, or answer at 1 without the reset | Section 5, step 1 |

Its smaller points are taken: logon entries again after a fork, the tail asked for at each Logon
and not carried from the read-back, a fence judged by its record's number, the settling request's
id in the binding, binding reads from etcd itself, a fenced exit and the supervisor's limit, the
tail's rule applied as each entry is applied, and the narrow loss of an old `ClOrdID`.

**Round 2 (the stand-in, 2026-12-03): changes requested.** Every finding of round 1 holds as
answered. Two new points:

| Finding | Where it is answered |
|---|---|
| A reset that the venue starts leaves the client's next number open, and a wrong one makes the FIX engine ask the client to resend | Section 5, step 1: the user's decision, "Client must ask for it" |
| The alive entry wrote no output record, so a replica could not see it | Section 2 |

Its notes are taken: the tail is fetched before the Logon is answered, what "sent" means, and a
status of its own for a fenced exit.

**Round 3 (the stand-in, 2026-12-03): approved.** Its two corrections to the text are made: the
refusal of a Logon needs a Logout with a text, which today's has not, and the tail is fetched off
the FIX engine's thread. Its notes too: every reader passes the new records by, and a Logon with
the flag and another number than 1 is refused the same way.

**Codex (v0.169.0, `gpt-6.2-sol`, 2026-12-03), on the approved design: changes requested.** Three
findings, each verified and taken, each answered from the logs:

| Finding | Where it is answered |
|---|---|
| An epoch that the shard gives can run ahead of the time, and ids that start at the epoch's value can then run into the next epoch's range | Section 1: order ids start above the producer's highest in the logs, and a gateway's own `ExecID`s hold the epoch beside a count |
| After a restore, a replica on the abandoned stretch can be past the fence's number without the fence | Section 4, step 3: the fence is asked for by its identity |
| The engine's refusal of a cancel or replace has no `ExecID`, and its reply was built from the gateway's memory of the request | Section 3: the tail holds what the reply needs |

**The stand-in on those three answers (2026-12-03):** the second is right. The first needed the
count's bits and not the whole order id, with suspended orders counted, and the third only the
refusals of a client's own request. Both are corrected above, with the producer id in a gateway's
own `ExecID` and the `OrderID` of a request that reached no log under "What is lost".

The stand-in then approved those answers (2026-12-03), with one note, taken: a gateway that opens
a new epoch itself treats it as a re-open after a fork.

**Codex's second pass (2026-12-03): three more points,** two of them about a shard's log that is
restored under a running gateway:

| Finding | Where it is answered |
|---|---|
| After a restore a running gateway holds orders and exposure of the abandoned stretch | Section 1: it stops, and reads back (R4). The re-open after a fork, and its logon entries, are gone for gateways |
| A restore can give an epoch's number again, and with it a gateway's own `ExecID`s | Section 1: they are made from a fence record's identity |
| A cancel reject sent again names the order's `ClOrdID` where the first named the request's `OrigClOrdID` | Not changed: stated under "What a client sees, and what is lost". The request's field is not in its entry, and adding a text to every cancel's entry for this case is not worth it |

The stand-in approved those answers (2026-12-03), and found the third sound as a stated loss. Its
one addition is made: how a gateway sees a restore (section 1).
