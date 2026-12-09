# ADR 064 — Drop copy is a role of its own, partitioned by firm, that reads every shard's recorded output

**Status:** Accepted and built (T-0606, the second half of step 6 of [ADR 054](054-shard-log-only-truth.md);
2026-12-07). Where the build differs from the text, "As built" says so.
The user decided, on #606: drop copy is a role of its own, partitioned by firm (section 2); drop copy supports
both of real venues' recovery patterns, chosen by a setting, and the sequence-number pattern is split off to
T-0611 (section 4); the output carries what a report needs, in the narrower version (section 1); and a drop-copy
role with RFQ on a matching cluster is refused until T-0310 (section 6). Everything else was decided without asking
(the user's rule: take the safest option and report it) and is listed under "The choices".

> **Changed by [ADR 067](067-rfq-consumers-read-the-output.md)** (T-0617, ADR 054 step 7b-2; built 2026-12-09): the refusal of the `drop-copy` role beside `rfq-member` (section 6) is lifted: the role reads RFQ's trades from RFQ's recorded output with a reader of its own (one pass from the first record, no place kept), and accepts Logons once both readers have caught up. Each side's firm comes from its CompID.

## Context

- **Drop copy today** (Feature 017; read on 2026-12-07). In each gateway, `TradePairingCoordinator` pairs a trade's
  two fills in the order the outbound poller reads them, passing over a fill whose order has no firm first (so a
  firm-0 leg leaves the other leg to pair with the next trade's), and takes each side's `ClOrdID`, account and
  `ExecInst` from the gateway's `OrderContextStore`. `DropCopyDispatcher` puts the report in a queue for each
  drop-copy session (`market.drop-copy.queue-size`, 4,096), which drops a report when full and loses everything at
  a crash. `TradeReportID` (571) comes from a counter that starts at 1 with the process, and a new one is taken for
  each recipient and each retry. `PossResend` and `PossDupFlag` are never set. The drop-copy Artio engine keeps no
  message store, so a ResendRequest cannot be answered with the real messages. `CumQty`, `LeavesQty` and
  `OrdStatus`, which DC-20 lists, are not sent.
- **ADR 057** refuses drop copy while a deployment has more than one gateway: a trade's legs can be on two
  gateways.
- **ADR 063** built the reader rules for consumers of the output (each shard's recording read from a follower;
  R4 ahead of a fork; R8 behind the kept output), and put audit and settlement's readers in gateway 1. The user
  pointed out on #606 that one process reading every shard is a ceiling for the venue, and that drop copy there
  would make it worse. Audit's move out of gateway 1 is T-0610.
- **A fill in the output** carries the order id, side, account id, session, instrument, fill id, price and
  quantities, and an empty 64-byte `ClOrdID` slot. Its execution time is 0: the engine stamps a time only on
  auction fills, and a gateway's ExecutionReport takes its `TransactTime` from the gateway's clock. A report also
  needs each side's `ClOrdID`, `ExecInst` and firm. The engine has the incoming order's in its command (but a
  triggered stop's or a re-evaluated all-or-none order's command is made by the engine with none), and the resting
  order's firm, but not the resting order's `ClOrdID` or `ExecInst` flags.
- **Real venues** (researched on #606): sequence-number recovery at the session level (CME Drop Copy: a
  ResendRequest answered with `PossDupFlag=Y`, 2,500 messages a request, a 48-hour window; SoupBinTCP: the client
  logs in with the next number it wants), or a trade-capture subscription (CME STP FIX: TradeCaptureReportRequest
  from a start time; to recover, the client subscribes again from a minute before its last trade and drops the
  repeats). In both, the client holds its position and the venue keeps a window of history.

## Decision

### 1. The output carries what a report needs *(user: "b, the narrower version")*

- **The engine keeps, with each order for its whole life, its current `ClOrdID` and its `ExecInst` flags,** beside
  the firm it already keeps: in the order's state, and in a stop's entry while it waits. They are set from the
  order's command, copied into the commands the engine makes itself (a triggered stop, a re-evaluated all-or-none
  order, a woken peg), and set again by every cancel/replace path, the one that changes only the quantity in place
  included.
- **Each fill record carries the order's `ClOrdID`, `ExecInst` flags and firm,** for both legs, from what the engine
  keeps, auction fills included (read before an auction's fill lets the order's state go). The `ClOrdID` goes in
  the record's existing slot. The flags take a byte of padding, and the firm a new field (the record grows from 156
  to 160 bytes). The same fills carry them off a cluster, where the engine is the same.
- **Each fill record carries its execution time, in real epoch nanoseconds:** the engine stamps every fill, as it
  does auction fills. On a cluster the stamp is the log entry's time (the cluster clock, epoch time), the same on
  every member, so the members' records stay equal. Off a cluster the engine's clock is `System.nanoTime()`, which
  has no epoch, so the engine gets an epoch source for the stamp, and keeps its clock for what it times today.
  The stamp is real time, not venue time: a reader converts it to venue time with the venue clock's settings
  (`market.clock.*`), as section 3 does. Audit and settlement read the same records and gain the time.
- **Nothing is allocated for it on the order path.** The `ClOrdID` is held as bytes, in a 64-byte slot of each
  pooled order state and stop entry made at start; the command and the event give and take it as bytes (new
  byte accessors beside today's `String` ones, which allocate), and the codec copies bytes, as the cluster's echo
  of a command's `ClOrdID` does today.
- **The snapshot carries the new fields** (each resting order's and stop's `ClOrdID` and flags), so a member that
  starts from a snapshot writes the same fill records as one that replayed the log.
- **Account is sent by name for a registered account,** looked up by the fill's account id in membership. An
  unregistered account's text, only in the client block, is not sent. (Not taken: the account text in the book
  and the output, or none of this, with drop copy reading the client blocks from the log.)
- **This bends ADR 054's rule that client data stays out of the engine, for these two fields,** by the user's
  choice. The constitution's line on the matching payload says so.
- **The cost on the matching hop is measured on the laptop before anything else is built** (as T-0519 did:
  the cluster hop at 5,000 orders a second, busy-spinning, before and after), and recorded in
  `performance-targets.md`. A cost the user would not accept stops the task before the rest is built.
- **The cluster's format version goes from 5 to 6, and the snapshot's version up by one:** new cluster
  directories, as every step so far. Old directories are refused, never misread.

### 2. The drop-copy role, partitioned by firm *(user)*

- **A process of its own, `drop-copy`** (a role in the orchestrator's manifest and a profile in `market-app`), with
  no order-entry sessions and no gateway beans. It runs the drop-copy port (an Artio engine and library with a
  session handler of its own, which accepts only drop-copy sessions), membership and instrument reference data,
  and one reader of every shard's output. It loads membership at start and follows runtime changes as a gateway
  does (the admin broadcast), so accounts and drop-copy sessions added later are known.
- **Partitions.** Each instance names its partition and the firms it serves (`market.drop-copy.partition`,
  `market.drop-copy.firms`); the manifest gives both. A firm is in at most one partition. Firm 0 (every session
  outside `market.firms`) is in none: a partition with firm 0 is refused, and so is a drop-copy session of firm 0
  at Logon on the role, since its reports would mix unrelated clients (AC-DC-22). A drop-copy session whose
  firm is not its partition's is refused at Logon, as a session at the wrong port is (DC-3). A drop-copy session
  is not assigned to a gateway: the gateway checks of ADR 057 pass over drop-copy sessions. Adding a partition is
  configuration: the manifest moves firms to it.
- **Each partition runs two instances, and either serves.** The role holds nothing that is not read from the
  output (section 3), so the two need no fence and no binding: each reads the output and serves the sessions
  that log on to it. The client is given both addresses, as real venues give a primary and a backup. A session
  that logs on to both at once gets the same reports twice, with the same ids. This is how "an active and a
  spare" is built here.
- **It reads every shard from followers** by ADR 063's rule 1 (`OutputFollower`, driven from the role's own reader
  thread), the output alone, without the log. The orchestrator gives it the members, shards, ports and a replay
  endpoint of its own, as it gives the aggregation replicas. Each instance is one more reader of every shard, so a
  partition adds two (ADR 063 rule 6).
- **Ready, and logons, only once caught up.** An instance accepts Logons, and reports ready to the orchestrator,
  once its reader has reached the end of every shard's recording after its start (DC-10's gating).
- **On a matching cluster, drop copy runs only in this role.** A gateway with `market.drop-copy.enabled` on a
  cluster is refused at start, naming the role.

### 3. The reports, kept for a window

- **A trade is the two fill records of one command that carry the same fill id,** paired whatever their firms.
  Both are in one shard's output, so their order is the log's, whatever the gateways. The first is the
  aggressor's; in an auction, which has no aggressor, the buy leg comes first and stands in for it. A trade is
  kept if either side's firm is one of the partition's, and a trade with a side of no firm (firm 0) is reported
  like any other. The firm decides where a report goes; no report carries a firm, as before.
  Records that are not fills are passed over (control acks, `PRICE_REFERENCE`, market data). Off a cluster, the
  pairing is the same, by instrument and fill id, so legs of two matching threads that interleave on the outbound
  stream pair right.
- **A report's ids.** On a cluster, `TradeReportID` (571) is made from the first leg's record identity (its log
  incarnation, shard, command number and `n`), the same for every recipient and every time it is sent, and
  `ExecID` (17) is that leg's `ExecID`, as on its ExecutionReport. Off a cluster, where there is no identity, 571
  is the fill id and 17 the same text. 571 is unique but no longer rises one by one (DC-13, AC-DC-16 change).
- **A report's times.** `TransactTime` (60) is the record's execution time (section 1) converted to venue time
  by the venue clock's settings, which the role reads as every process of the venue does (`market.clock.*`), so a
  venue with an offset or scaled clock reports venue time. It is the time of the execution, not the time a gateway
  made its ExecutionReport (whose `TransactTime` is the gateway's clock when it makes it): the two differ by the
  gateway's delay, and for a fill just before a date change their `TradeDate`s can differ (stated, not changed). Like every other process of a
  venue of several processes, the role needs `market.clock.anchor` when the clock has a start or a rate other than
  1 (`settings.md`), or the two instances of a partition would differ. `TradeDate` (75) is the trading
  date of the report's instrument at that venue time, by the venue's trading dates, as an ExecutionReport's. The
  conversion uses the venue clock's settings as they are when the report is made: a venue clock adjusted while
  trading (a simulator's or a test's) moves the reports made after it, and an instance that starts after the
  adjustment makes the earlier reports again with the new settings, so one 571 can carry two `TransactTime`s.
  That is an exceptional event, filed (T-0607's comment); the guarantees here are for a venue clock that is not
  adjusted while trading.
- **The window, with one date bound for every instrument** *(as built; the design had a time bound)*.
  Instruments change date at different times, so the window is not kept by each instrument's dates. Its
  earliest date is one date for every instrument: the earliest current trading date among the instruments, and
  before it the `market.drop-copy.replay-days` − 1 newest earlier dates that have reports kept (default 2: the
  current date and the one before; at least 2, so a report read just after its instrument has rolled to the next
  date is still kept). Only dates with reports count, so a weekend or a holiday is no gap. A report is let go once
  its `TradeDate` is before that date, whatever its instrument, and the date moves on only as the earliest
  current date does. So "the earliest date and time kept", which the News and the AQ name, is true of every
  instrument: a request from that time or later is covered for all of them (a unit test with two instruments that
  change date at different times). The size is about `replay-days` dates of the firms' trades, plus the largest
  gap between two instruments' date changes, about 250 bytes a report; it is measured in the system test and
  stated in `settings.md`.
- **At start** each shard is read from its first record kept (ADR 063 rule 3), reports outside the window are
  passed over, and the instance says, at `INFO`, where each shard started. With the default retention (all
  output kept), a start reads every shard's whole output, and the time it takes and the load on the followers grow
  with the venue's age, until a starting place for readers (T-0604). A shard's reader that stops (R4 ahead of a
  fork, R8 behind the kept output) stops as audit's does, and `market.output.resume-after-fork` applies as for
  audit (ADR 063 rule 4).
- **Each session gets only its own firm's trades,** on every path: live, the default subscription and a
  request's snapshot. A trade is sent to a session only if one of the trade's two firms is the session's; the
  partition's other firms' trades in the window are passed over for it (AC-DC-22). A test checks that a firm
  sharing a partition gets none of another firm's trades on any of the three paths.
- **Sending.** Each logged-on session has a place in the window, and one sender thread sends each session's next
  reports in turn, as the consumer thread does today. A send refused for back-pressure is tried again; nothing is
  dropped. A slow session falls behind and loses nothing, until its place's report has left the window: it is
  then sent a Logout whose text says how many reports it was behind and the earliest date kept (R8, told).

### 4. Recovery: a trade-capture subscription *(user: both patterns, by a setting; pattern 1 is T-0611)*

- **`market.drop-copy.recovery`** chooses how a session recovers. Its one value here is `subscription`; T-0611
  adds `sequence`.
- **At Logon a session starts at 1** (`ResetSeqNumFlag=Y` is accepted, as now; no message store), and gets a
  **default subscription**: every report whose `TradeDate` is its instrument's current trading date or later
  (`market.drop-copy.default-subscription`: `current-date`, the default, or `none`), then every report as it is
  read (DC-5).
- **The session is told where it stands.** Right after the Logon, the venue sends a News message (35=B) whose
  text says what the default subscription covers and the earliest date and time kept, and that a
  TradeCaptureReportRequest recovers anything since then. A client that was away across a date change and asks
  for nothing has been told what it gets (AC2).
- **A TradeCaptureReportRequest (35=AD)** with `TradeRequestType` 0 (all trades) asks for the reports from the start
  it names: a `TransactTime` or `TradeDate` in its `NoDates` group, or the window's start without one.
  - **The start is moved back by `market.drop-copy.recovery-margin`** (default 1 minute of venue time), as CME STP asks its
    clients to do by themselves. The shards are read independently, so when a client has a report of 15:59 from one
    shard, a slower shard's report of 15:58 can still be unread; a request from 15:59 would miss it. With the
    margin it is sent (and marked); the client drops what it already has by 571. A shard read more than the margin
    behind another is an exceptional event (a follower lost or slow), filed (T-0607's comment).
  - `SubscriptionRequestType` 0 is a snapshot: the reports the instance has read when the request arrives, from the start on; it is these that
    the AQ counts and that end with `LastRptRequested` Y. A report of an earlier time that a slower shard's reader
    reads after the request is not in the snapshot: it comes as the session's live reports do (marked, by the rule
    below, and with the request's 568 under type 1), so nothing is lost (a unit test with a shard read late). 1 is the
    snapshot and the updates: after the snapshot, every report the session gets carries the request's
    `TradeRequestID` (568), until a request of type 2 with that id ends it. Ending it ends the tagging and a snapshot
    still being sent; the session's live reports go on, as they do without any request (DC-5; `api-contracts.md`
    says so). A new request replaces the last.
  - It is answered with a TradeCaptureReportRequestAck (35=AQ): accepted, with the number of reports in the
    snapshot, or rejected with a text naming the earliest date and time kept when the start the client gave is
    older than the window (R8, told). The start moved back by the margin is then held at the window's start, so a
    request with no dates, or from the earliest time the venue names, or from within the margin of it, is accepted
    and sent from the first report kept (a unit test for each). The snapshot's reports carry its `TradeRequestID`, and the last one
    `LastRptRequested` (912) Y. Other request types and filters are refused in the AQ; filters are T-0412's.
  - A TradeCaptureReportRequest is the one application message a drop-copy session may send (DC-2 changes).
- **`PossResend=Y`** marks a report when `record execution time < start + market.drop-copy.resend-margin`, where
  `start` is the instance's real clock (epoch) at the session's Logon, or at the request that asked for the
  report, and the margin defaults to 1 second. Both times are real time, before any conversion to venue time. A
  report made up to a margin after the Logon may have been sent by the other instance, or by this one before it
  restarted, while the client was moving; it is marked. Marking a new report near the Logon does no harm. Later
  reports are not marked. A report's ids are always the same, so a client drops a repeat by 571.
- **What a client gets.** A partition instance killed while trades are made: at the client's next Logon, to either
  instance, it gets every report of the current date again, marked, and every later report live. A client away
  across a date change is told at Logon, and sends a request from its last report's time, within the window; the
  venue moves the start back by the recovery margin.

### 5. Off a matching cluster

- **Topologies A, B and C keep drop copy in the session process,** on the same pairing, window and sender (section
  3), fed from the gateway's outbound poller: one gateway sees every trade there, and the fill records now carry
  the `ClOrdID`, flags, firm and time, so the pairing no longer reads `OrderContextStore`. RFQ's trades go in as
  today (`RfqTradeDownstream`). The window is in memory: a restart of the process loses it, as these topologies lose
  other state. Their persistent paths go in step 9 (T-0526).
- **The memory queue is gone in every topology:** `DropCopyDispatcher`'s queues, `TradePairingCoordinator`,
  `TradeReportIdGenerator`, `market.drop-copy.queue-size` and the unused `market.drop-copy.store-path`.

### 6. What is refused, and what is lifted

- **Lifted:** ADR 057's refusal of drop copy with more than one gateway (`GatewayCountCheck`). The system test of
  section 7 runs with two gateways and trades between their sessions.
- **Refused, by the manifest validator:**
  - the drop-copy role on a deployment with no matching cluster (it reads the shards' output);
  - the drop-copy role with an RFQ role on a matching cluster, naming T-0310 *(user)*: RFQ's trades are in no
    shard's output until step 7, which lifts it;
  - a firm in two partitions, a partition with no firms, and firm 0 in a partition.
- **Refused at start:** a gateway with drop copy on a matching cluster (section 2).

### 7. Tests

| Acceptance | Test |
|---|---|
| Fed from the output, queue gone; the serving process killed while trades are made, every report after its restart, repeats `PossResend=Y` with their ids | A system test on an orchestrated cluster with two gateways and one drop-copy partition of two instances: trades between sessions of both gateways; the instance the client is on is killed while trades are made and started again; at its Logon the client has every report, each once by 571, the repeats marked and with the same 571 and 17, and both sides' `ClOrdID`, account, firm and a real `TransactTime`. The same with the client moving to the other instance |
| A slow or away client loses nothing without being told | The same test: a client logged off while trades are made gets them at Logon, after the News message; a TradeCaptureReportRequest from a start older than the window is rejected, naming the earliest kept; unit tests of the window: a slow session's place leaving it ends the session with the text |
| ADR 057's refusal lifted | The system test above (two gateways), and the validators' unit tests: several gateways accepted with the role; the refusals of section 6 |

Also unit tests for the engine (each fill carries both sides' `ClOrdID`, flags, firm and time: a plain order, a
replace in place and by re-resting, a triggered stop, an all-or-none order re-evaluated, a woken peg, an auction),
the snapshot (a member restored from a snapshot writes the same fill records as one that replayed), the record's
encoding, the pairing (a firm-0 side, then another trade; interleaved legs off a cluster), the window's dates (with an offset venue clock), the
request's answers and the marking.

## As built (T-0606)

Where the build departs in detail from the decision above:

- **`TradeReportID` (571) and `ExecID` (17) are one text on a cluster:** the first leg's `ExecID`,
  `VenueIds.execId(incarnation, shard, recordNumber)`, the same as the aggressor fill's ExecutionReport
  `ExecID`. It is made from the record's identity as section 3 says, in the form an ExecutionReport already uses,
  rather than a second form for 571. Off a cluster both are the fill id; an RFQ trade's (off a cluster) are `R`
  and its trade id, so they cannot meet a fill id.
- **The window is bounded by a date, not a time** (section 3 as amended): the earliest current trading date
  among the instruments, and the `replay-days` − 1 newest earlier dates of kept reports before it, so a weekend
  is no gap. A report is let go once its `TradeDate` is before that date.
- **Logons wait for the reader.** The role accepts Logons only once its reader has reached the end of every
  shard's recording after its start, and reports ready to the orchestrator only then (section 2).
- **The engine's fields:** `OrderState` keeps the order's `ClOrdID` bytes (a 64-byte slot) and `ExecInst` flags;
  `OrderManager` stamps each fill, both legs, with them, the firm and the time (`MatchingClock.epochNanos()`: the
  log entry's time on a cluster, the wall clock off one). The `MatchingEvent` SBE record grows from 156 to 160
  bytes (`execInstFlags` at 150, `firmId` at 156; schema version 18). `ClusterProtocol.FORMAT_VERSION` 6, cluster
  directory format 8, cluster snapshot version 10, venue snapshot version 6.
- **The orchestrator:** the role `drop-copy` (`RoleSpec.DROP_COPY`); a host's `dropCopy: { partition, firms, port }`
  in the manifest; the replay port at `aeronBasePort` + 3800 + the instance's index, and its admin broadcast
  reader at `aeronBasePort` + 3850 + 4 × the index. The validator refuses, besides section 6's list, a host with
  the role and no `dropCopy` or no firms, and a partition whose instances name different firms. A gateway
  (`session-active`) with `market.drop-copy.enabled` on a matching cluster is refused at start by
  `GatewayCountCheck`.
- **The code:** `DropCopyPairer`, `DropCopyWindow`, `DropCopyService`, `DropCopyReport` and
  `DropCopySessionHandler` (`market-session`); `DropCopyRoleConfiguration` and `DropCopyRoleReader`
  (`market-app`), and `DropCopyConfiguration` rewritten for the gateways off a cluster. `DropCopyDispatcher`,
  `DropCopySessionState`, `DropCopyConsumerThread`, `TradePairingCoordinator` and `TradeReportIdGenerator` are
  gone.
- **The settings** (`market.drop-copy.*`): `replay-days` (2, at least 2), `resend-margin` (1 s),
  `recovery-margin` (1 min), `default-subscription` (`current-date` or `none`), `recovery` (`subscription`;
  T-0611 adds `sequence`), `partition`, `firms`, `replay-endpoint`, `archive-response-endpoint`,
  `egress-endpoint` and `aeron-dir`. `queue-size` and `store-path` are retired.

**The measurement** (section 1; `performance-targets.md`, "Drop copy's fields on fills — T-0606
measurements"): the cluster hop on the laptop, three members as three processes, busy-spinning, master against
the branch, four runs each. The fields cost nothing seen at p50 and p90 at 1,000 and 5,000 orders a second, and
nothing more is allocated on the matching thread. The p99 and the tails were noisy on both trees, and nothing is
concluded from them.

- **The partition keeps only its firms' trades** (the stand-in's review of the branch): a trade is kept in the
  role's window only if one of its two firms is the partition's; a gateway off a cluster keeps every trade.
- **No lock on a gateway's outbound path:** the pairer's thread (the role's reader, or a gateway's outbound poller off
  a cluster) hands each report to the sender thread through a lock-free queue; only the sender thread keeps the
  window, lets reports go and sends. A report that arrived before a Logon is in the window before that Logon's place.
- **A request's snapshot is the reports it counted:** their places are taken when the request is applied; one let go
  of before it is sent (a date that left the window meanwhile) is passed over, and once the rest are sent the
  session gets a second TradeCaptureReportRequestAck (`TradeRequestStatus` 1, completed) saying how many. Answers
  wait in order: a second request's answer does not replace the first's.
- **After Codex's review of the branch:** logons, requests and paired trades reach the sender thread through one
  ordered queue, so a report and a Logon or request never change places; the window's earliest date bounds what is
  kept and what a request may ask for, not what a session is sent (a report a shard read late, older than the window,
  is sent like any other); a request with any field but its id, type, subscription type and dates is refused (a
  filter this venue does not apply); the News and a refusal name the earliest trading date kept and say that a
  request with that `TradeDate` recovers every report kept (instruments change date at different times, so no single
  time is named); a BusinessMessageReject refused for back-pressure is sent again (the message is given again).
- **The aggregation replica** passes over fills when it records a request's echoed `ClOrdID`: a fill now carries its
  order's own, which is no request's echo.
- **What the tests show, and what they do not:**
  - Unit tests: the engine's fills for a plain order, a replace in place and by resting again, a triggered stop, an
    all-or-none order re-evaluated and an auction (`FillCarriesItsOrderTest`), and an order state's `ClOrdID` and
    flags through a snapshot. **Not tested:** a woken peg's fills (its entry and state are reused, so it keeps
    them), and a member restored from a snapshot writing the same fill records as one that replayed (the state's
    fields are shown to round-trip; the cluster's determinism tests cover the rest of the output).
  - `DropCopyServiceTest`: pairing whatever the firms, each session's own firm, `PossResend`, the News, a request's
    answers, snapshot and refusals (filters, types, unreadable or old starts), a start at the earliest kept time and
    within the margin of it, a shard read late, type 1 and 2, the default subscription off, a slow session, a
    partition's firms, a snapshot's shortfall, two requests, a reset.
  - `DropCopyRoleSystemTest`: two gateways, one partition of two instances; the instance killed and restarted; every
    report once, the repeats marked with their ids; the other instance the same ids, marked; a request from before
    the window refused. The test's orders carry no Account, so the account's name is shown by the unit tests only.
  - **The window's size was not measured;** about 250 bytes a report is an estimate.

## The choices (made without asking, reported)

- The two instances of a partition both serve, with no fence (section 2), since the role keeps nothing.
- The window is in memory, 2 trading dates by default, rebuilt at start from the first record kept.
- A session's default subscription is the current trading date, and a News message at Logon says so.
- A request's start is moved back by a recovery margin of 1 minute; type 1 tags the updates with its 568.
- `PossResend` marks by the record's real time against the Logon or request plus a margin of 1 second.
- The fill's stamp is real epoch time; drop copy converts it to venue time.
- `replay-days` at least 2; firm 0 is in no partition.
- 571 from the first leg's record identity, the same for both firms; 17 that leg's `ExecID`; off a cluster, the
  fill id for both.
- The engine stamps a time on every fill (needed for `TransactTime`, the dates and the marking).
- Off a cluster, drop copy stays in the session process, in memory.

## Consequences

- The engine keeps about 70 bytes more for each order and waiting stop, a fill record is 4 bytes longer and has a
  time, and the snapshot holds the new fields. Measured before the rest is built (section 1).
- Drop copy on a cluster no longer depends on any gateway, and scales by moving firms between partitions. Each
  partition adds two readers of every shard on the followers.
- A report's `TradeReportID` is no longer a rising number, an unregistered account is no longer sent, a
  drop-copy session of firm 0 is refused on the role, the reports
  of the current date are sent again at each Logon by default, and drop copy in a gateway on a cluster is refused.
  `RELEASES.md` says so.
- `ResendRequest` cannot recover a gap until T-0611; with `subscription`, a gap is recovered by a request.
- Changed documents: ADR 054 (step 6 done), ADR 057 (the refusal lifted), ADR 063 (drop copy's reader), the
  constitution's line on the matching payload; Feature 017 (DC-2, DC-3, DC-5, DC-7, DC-10, DC-13, DC-15, DC-17,
  DC-18, DC-19a, AC-DC-13, AC-DC-16); `api-contracts.md` (571, sessions not logged on, AD, AQ, News, `PossResend`);
  `settings.md` (the new keys and the retired ones); `RELEASES.md`; the module designs under `docs/tech-design/`.

## Not done here

- Sequence-number recovery (T-0611). Filters, and order activity (35=8, 35=9) in drop copy (T-0412). `CumQty`,
  `LeavesQty` and `OrdStatus` on each side, which DC-20 lists and drop copy has never sent (noted on T-0412). RFQ
  trades on a cluster (T-0310). Audit and settlement out of gateway 1 (T-0610). A starting place for readers
  (T-0604). Busts and corrections in drop copy on a cluster come with T-0537, which puts them in the output.
