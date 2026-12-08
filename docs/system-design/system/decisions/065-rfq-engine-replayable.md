# ADR 065 — The RFQ engine replayable from its command log: the logged time, timers from the log, an RFQ's settings in its entry, participants and the clients' ids from the log, and risk asked of the gateway

**Status:** Accepted and built (T-0310, step 7a of [ADR 054](054-shard-log-only-truth.md); 2026-12-07). Where the
build differs from the text, "As built" says so.
The user decided, on #310: the work is split three ways (this ADR is step 7a; RFQ on a cluster of its own is T-0614,
step 7b; the handoff at a phase change is T-0613, step 7c); RFQ's pre-trade risk is decided **in the gateway, before
the log**, built as **"Engine asks, gateway answers"** (section 6); Topologies B and C will run a one-member RFQ
cluster (T-0614). Everything else was decided without asking (the user's rule: take the safest option and report it)
and is listed under "The choices".

Amends [ADR 048](048-rfq-command-log-and-event-journal.md) (sections 1, 4, 5 and 8) and
[ADR 049](049-rfq-trades-downstream.md) (the risk check at a trade).

> **Changed by [ADR 066](066-rfq-on-a-cluster.md)** (T-0614, ADR 054 step 7b; built 2026-12-08): on a cluster the log is the cluster's, the command number and log time the shard's (`applyLogged`), timers the cluster's (keyed, a fresh correlation id per arming), the start command applies the run's settings only, a gateway's new epoch is a `SESSIONS_CLEARED` step, risk is answered per leg, and the snapshot is the engine's state (`RfqSnapshots`), checked by a round trip after every engine test.

## Context

ADR 048 gave RFQ a command log, numbered by the engine, and an event journal. Its section 8 lists what a replay still
needs. The code map of 2026-12-07 (comments on #310) found each of them, and more:

- **The clock.** The engine stamps each command with the venue clock and logs the stamp (`RfqEngine.onCommand`), but
  it then reads the clock again while applying: a quote's `ValidUntilTime` (refused when passed, its expiry timer's
  deadline, re-armed or expired on a timer), the `expiredAt` checks of a hit, a counter and its acceptance, the
  quote-expiry sweep before `AUTO_BEST`, every window strategy's deadline, the window manager's minimum and cap,
  and the selection and negotiation deadlines. `venueStartTimeMs`, stamped in every best-execution record, is the
  clock at wiring.
- **Timers.** Deadlines go to a `PriorityBlockingQueue`; the `rfq-timer` thread sends a `TIMER_EXPIRY` command for
  each one due, and drops it when the inbound queue is full. The command carries no deadline. The engine keeps a
  window's and a quote's deadline in its state, but not a selection's or a negotiation's.
- **Live settings.** When an RFQ opens the engine reads, through `RfqDealerPolicy` and the instrument → group →
  venue resolver (which changes at run time): the disclosure model, the dealer feedback, whether size is shown,
  the minimum quote size, the quote life, the most and fewest dealers, the anonymous minimum, the single-dealer
  window, the presentation, the window type, its duration and minimum dealers, and the instrument's dealer list.
  It reads each dealer's firm and whether a firm deals from the session registry, live, and the dealer
  relationships loaded at start-up. Twenty-odd venue settings (timeouts, the selection strategy, capacities,
  negotiation, the quantity policy) are fixed for a run but may change between runs.
- **Identities.** Requesters are keyed by a session number that restarts at 1 in every run. Dealers are keyed by a
  dealer id (`0x10000000` plus the order of first use, in a map that is not kept), and a participant id comes from a
  file in each gateway (`ParticipantIdAllocator`), which differs between gateways (T-0614 has several). The RFQ id,
  quote id, list ids and acceptance references are counters in the session layer's `RfqIds`, continued across
  restarts by replaying the session layer's RFQ context log, which also keeps the clients' own ids
  (`QuoteReqID`, the dealer's `QuoteID`, `QuoteRespID`) that the response poller echoes.
- **Risk.** At a hit, a counter's acceptance and each `AUTO_BEST` candidate, the engine calls `RfqPreTradeRisk`
  (market-session), which reads the kill switch, membership, limits, positions, daily volume and the trades in
  flight, all held and changed in the gateway. A blocked dealer's verdict sweeps every live quote against the
  kill switch, live.
- **Order.** `forEachLive` iterates an Agrona hash map, whose order depends on its capacity (a setting).
- **Starts.** Under `END`, the start reads the event journal to find what was open and ends it; `REBUILD` is
  refused. A start mid-trade repairs a lone leg by scanning the command log.

A replicated service (T-0614) applies the same log on every member and must reach the same state and events on
each, and a whole-cluster restart restores from the log. None of the above allows it.

## Decision

### 1. The time is the logged time

- Every decision the engine makes while applying a command reads **the command's logged time** (`timeMs`, stamped
  once when the command is logged), never a clock: the eleven clock reads of the apply path become
  `commandTimeMs`, and `QuoteWindowManager`, the window strategies and the two timeout monitors take `nowMs` as an
  argument instead of holding a clock.
- `venueStartTimeMs` is the logged time of the run's start command (section 5).
- What stays on a clock: the timer thread's firing (section 2) and the trade reporter's log throttle, neither of
  which decides anything the log does not record.
- **A replay prints no trade** to market data (`RfqTradeReporter`), nor do the events a start writes (section 5), as
  the lone-leg repair does not today.

### 2. Timers are deadlines in the state, and expiries in the log

- **Every deadline is a function of logged values:** the arming command's logged time and the settings the RFQ
  holds (sections 3 and 5), so a replay sets the same deadlines. The processor keeps the selection deadline with its
  generation, and the negotiation deadline with the countered quote, beside the window's and each quote's.
- **`TIMER_EXPIRY` carries its deadline** (`expireTimeMs`) and is applied only when it matches a deadline the RFQ
  still holds (as the selection generation and countered quote are checked today); any other is passed over. A
  quote's expiry compares the quote's `ValidUntilTime` with the command's logged time.
- **No command to the engine is dropped for a full queue** but a client's, which is refused "venue busy" as today:
  a due timer, a session's logon or logoff (section 4), a risk answer (section 6), an instrument closed or opened
  (types 9 and 11) and `EOD_CUT` are kept by their sender and offered again at its next pass, in order; the sender
  never blocks on the queue. (Today each of them can be dropped with a warning.) **Order on the library thread:** while
  it holds kept session commands, a client's RFQ command from that thread is refused "venue busy" rather than sent
  ahead of them, so the engine never sees a session's request before its logon, nor after its logoff.
- **Re-arming:** after a replay (section 5) the engine walks its state and schedules every deadline it holds; one
  already past fires at the timer thread's next pass, in deadline order. A replay itself schedules nothing. Under
  `REBUILD` a deadline that passed while the venue was down fires at once, so an RFQ can end before its participants
  log on again (the documents say so).

### 3. An RFQ's settings travel in its entry

- **The gateway resolves the facts an RFQ opens under** and carries them in the `QUOTE_REQUEST` entry (for a list,
  in each line): the thirteen per-instrument values listed in the context, the instrument's dealer list (the dealers'
  CompIDs, or "every dealer", or "no list"), and for each dealer firm the request names or the list holds, whether it
  is a dealer firm and whether the requester's firm may ask it (the relationships). **The engine still decides and
  refuses** from those facts, as today ("More dealers named than this instrument's maximum", "Dealer firm … may not be
  asked", the list-versus-line refusal of T-0379); it calls no resolver.
- **The facts about a participant travel in its logon:** `SESSION_UP` is sent for every session that may use RFQ
  (requesters too, not only dealers as today) and carries the participant's CompID, its firm, whether the firm deals,
  and its account, as the session registry holds them at the logon. The engine keeps them until the session's
  `SESSION_DOWN` or the next start (section 5).
- **"Every dealer" stays the engine's:** the dealers online, from the logons in the log, filtered by the requester's
  relationship policy, which every entry carries whatever the request names: "unrestricted" when the venue has no
  relationships for the requester's firm, or else the set of dealer firms it may ask, which may be empty (then no
  dealer is invited, and the request is refused "No eligible dealers for this instrument" as today, RF-7; AC-RFQ-108
  for which dealers are invited).
- **The RFQ keeps what it opened under:** besides the per-instrument values, the processor captures at open the
  venue settings that act on an open RFQ (negotiation allowed, quote updates allowed, the selection timeout and
  strategy, the dealer-limit action), so an RFQ that lives across a start (`REBUILD`) keeps them.
- **The venue's settings for the run travel in the start command** (section 5): every setting that decides anything
  (the timeouts and their horizons, the window minimum and maximum, negotiation, the quantity policy, the execution
  mode, the quote type rules, the selection strategy and its weights, the capacities, the list settings, quote
  updates, the remembered RFQs, dealer-session tracking, the dealer-limit action). A replay applies each run's
  settings from that run's start command. The engine's setters are called only by the start command; tests set
  settings before the first command or through an entry.

### 4. Participants and ids come from the log

- **A participant is its CompID.** The engine numbers each CompID the first time a logon names it, in log order,
  from 1 (the **RFQ participant number**); the number keys its requesters, dealers, the ended-RFQ records (T-0363)
  and every event's target. The first time it numbers a CompID it journals a `PARTICIPANT` record (number and
  CompID, never sent). The session number stays the run's handle for a live session, and the engine maps it to the
  participant from the session's logon. The dealer id (`DEALER_ID_BASE`), the dealer-id map and the RFQ use of
  `ParticipantIdAllocator` go. The participant id in best-execution records (the audit table, the admin `/rfq`
  export) becomes the RFQ participant number: a caller-visible change, in `RELEASES.md`.
- **The engine gives the ids**, from counters in its state that a replay rebuilds: the RFQ id (a list's id and its
  lines' RFQ ids from the same counter, as today, so no RFQ has a list's id), the quote id and the response reference.
  They stay consecutive, so "the remembered RFQs" and the invitation rotation (`floorMod(rfqId, firms)`) keep their
  meaning, and they never repeat while the RFQ directories are kept.
- **The clients' own ids travel in the entries** (`QuoteReqID`, the dealer's `QuoteID`, `QuoteRespID`,
  `QuoteStatusReqID`, at most 64 bytes each, as variable-length fields), and **the engine resolves and checks them**:
  it keeps the client ids it has seen with today's scopes (a `QuoteReqID` and a `QuoteRespID` for each session, which
  a new logon starts afresh, ADR 048 section 4; a dealer's `QuoteID` for each participant, T-0353; as many as the
  remembered RFQs), refuses a repeated `QuoteReqID` or `QuoteRespID` and a reused `QuoteID` with today's refusals,
  and finds the quote a dealer's `QuoteCancel` or a status request names by the dealer's own id. A command that refers
  to a venue id (`R<n>`, a venue quote id) carries it as today.
- **One id space per session** (requirements, "ClOrdID"): the engine cannot see `ClOrdID`s, so the gateway keeps, on
  the library thread, the `QuoteID`s and `QuoteRespID`s each session has sent it (as many as the remembered RFQs), and
  a new order's `ClOrdID` is checked against them and against the ids the poller has read from the `RFQ_CONTEXT`
  records (a dealer's `QuoteID`s of earlier logons and runs, while the RFQ is remembered), as `RfqIds.isUsed` checks
  today; the other direction is checked as today. That set is the gateway's only RFQ id state that does not come from the journal; it lasts one run, as the
  session's scope does.
- **Context records:** before the first event that echoes a client id, the engine journals an `RFQ_CONTEXT` record
  (never sent): the command's number, the venue id it gave (if any), the client's id and the participant; a refused
  command has one too, so that the refusal echoes the client's id. The response poller builds what it echoes from
  those records, read from the journal; `RfqIds` keeps only what the poller needs to build messages.
- **The poller's start reads the context from the journal's start:** before it delivers anything, it reads the
  journal from its first record to its end and takes in every `PARTICIPANT` and `RFQ_CONTEXT` record, delivering
  nothing and answering no risk check; then it delivers from its `reported` position as ADR 048 section 2 says. A
  notice or fill after `reported` so finds its participant and the client id it echoes, however long before its
  context records are. (The journal is read from its start at every start already, by the engine's start until now.)
- **The RFQ context log goes** (`<event-log-path>-rfq/context`, `RfqContextLog`, the context replay at start-up).

### 5. A start replays the log, checks it against the journal, then ends or keeps what was open

- **Every start replays the command log from its start** into a new engine, with the events it would write
  compared with the journal's, one by one, and not written. Each start command in the log applies that run's
  settings (section 3) and what it decided.
- **The check:** an event the replay makes must equal, byte for byte, the journal's event at the same place. A
  difference refuses the start, naming the command and the event; the journal is not changed. A replay that runs past
  the journal's end (the last run stopped after logging a command and before journaling all its events) writes the
  missing events, unprinted. This replaces the lone-leg repair. **When the replay ends, the journal must have ended
  too:** events left in the journal past the last command's refuse the start (the log lost commands whose events
  were reported).
- **Across releases:** the RFQ schema version is raised by every release that changes what the engine decides or
  journals, and a command log or journal of another version refuses the start, naming the directory to move away (the
  venue's rule before 1.0.0: never misread old data). Moving it away starts the counters again, so ids repeat across
  that move, and the RFQs open then are lost with no notice to their participants, as on `master` after a format
  change; it now follows every release that changes RFQ's behaviour. A recorded log and journal, kept as test data,
  replayed by a unit test, fails a release that changes them without raising the version. Upgrades while trading are T-0530's (ADR 054
  decision 11).
- **The start command** (`VENUE_RESTARTED`, type 12, now logged at every start, the first included) carries the
  run's settings and the mode of `market.rfq.restart.open-rfqs`. In both modes it first **clears what belongs to the
  run before**, without applying the disconnect rules: the sessions online and the dealers online, and the map from
  session numbers to participants (the new run numbers its sessions from 1). Then:
  - **`END`** (the default, unchanged for clients): each RFQ still open in the replayed state ends, "Venue
    restarted", with the events ADR 048 section 5 lists.
  - **`REBUILD`** (built): the open RFQs go on, and their requesters and dealers are known by participant number.
    The disconnect rules (DC-1, a dealer's withdrawal) are not applied: the venue restarted, not the participant.
    Events for a participant who is not logged on reach it as ADR 048 section 2 says. Timers are re-armed (section 2).
- **Order:** the registry's walks that write events (`forEachLive` and the rest) go in RFQ id order, so the event
  order does not depend on a capacity.

### 6. Risk: the engine asks, the gateway answers (*user*)

- **The engine holds the trade it would make.** At a hit, a counter's acceptance or an `AUTO_BEST` candidate it works
  out both legs (price, side, size, participant, firm, account) as today, puts the RFQ in a `RISK_PENDING` state with
  them and a **check id** (`(command number << 16) | n`, `n` counting the checks one command asks), journals a
  `RISK_CHECK` record (never sent to a client), and arms a risk timer (`market.rfq.risk.answer-timeout`, 2 s).
- **The requester's gateway answers.** The response poller reads the record and checks both legs with
  `RfqPreTradeRisk` (the kill switch, suspension, limits, the trades in flight), on its own thread, where positions and
  daily volume are updated. It sends a `RISK_ANSWER` command: the check id, the verdict (`PASS`, `REQUESTER_*`,
  `DEALER_BLOCKED`, `DEALER_LIMIT`), the refusal's text and, for `DEALER_BLOCKED`, the blocked scope (the session's
  participant, the firm or the account, as the kill switch names it). On `PASS` it counts the trade in flight under the
  check id. It never blocks on the engine's queue (section 2).
- **Every way a check ends is journaled:** a `RISK_RESOLVED` record (check id, outcome: traded, refused, ended)
  whenever a pending check ends, by the answer, the timeout, the RFQ's end or a start; after a trade, it follows both
  legs, so the in-flight count is released only once the poller has counted the trade. The poller releases the
  in-flight count on it, whatever the outcome; the trade's legs carry the check id.
- **The engine applies the answer** in log order: `PASS` executes the held trade; a refusal takes today's refusal
  path (the acceptance or counter refused with the text, the dealer's quote withdrawn on `DEALER_BLOCKED` or under the
  dealer-limit action). **The effects that waited are applied next** (below), and only then, if the RFQ can still
  trade, `AUTO_BEST` goes on to its next candidate, after sweeping the quotes expired at the answer's logged time,
  which asks again; an instrument closed, a requester gone or an RFQ ended while it waited leaves no next candidate. On `DEALER_BLOCKED` the engine withdraws every live quote inside the blocked scope on every
  RFQ (Rule RK-5), from the firm and account of each dealer's logon and each quote. An answer for a check that is not
  pending, or a second answer, is passed over.
- **While pending, the RFQ's acceptance comes first.** Everything after the acceptance in the log that acts on the
  pending RFQ waits for the answer and is applied right after it, in log order, at its own logged time: the held
  quote's cancel or update, the dealer's disconnect or cancel of all as far as the held quote goes, the requester's
  pass or disconnect (DC-1), the instrument closed or halted, the RFQ's timers (the selection, window, negotiation and
  the held quote's expiry). The engine keeps every one of them on the RFQ, in log order (each is answered when it is
  applied, as it would have been). A new acceptance or counter answer on the pending RFQ is refused, "Selection in progress";
  other quotes are cancelled, updated and expired as usual. The held quote's expiry was judged at the acceptance's
  logged time. So a `PASS` trades what the requester accepted; a refusal leaves the RFQ as it would have been, with its
  waiting effects then applied (a selection deadline already past fires then).
- **The day's cut waits for the selections before it.** An `EOD_CUT` applied while any RFQ is selecting (a check
  pending, or an `AUTO_BEST` search under way) is held: its marker is journaled when the last selection under way at
  the cut has ended, traded or not, after every candidate it tries, so a trade selected before the cut is journaled
  before its marker and settles on its date (ADR 062 dates RFQ legs by journal position). A selection the engine would
  start while a cut is held enters the pending state at once (its legs worked out, its expiry judged at the
  acceptance's logged time, later effects on its RFQ waiting as above), and its check is asked when the marker is
  written (its `RISK_CHECK` record and its risk timer then, not at its pending entry); so no trade selected after the cut is journaled before it, and its acceptance still comes first. The wait is bounded by the risk timeout times the candidates a search tries.
- **The timeout** refuses the trade, "Risk check unavailable", as the outcome of a gateway that is not answering, and
  applies the waiting effects.
- **The engine reads no risk store.** `RfqRiskCheck` leaves the engine; `RfqTradesInFlight` stays in the gateway, keyed
  by check id.

### 7. Topology A

Topology A has no command log: the same engine runs with an in-memory journal, the risk question and answer go through
its in-memory queues, and nothing survives a restart (`REBUILD` refused there, as today). The poller keeps reading the
journal while an answer waits for room (section 2), so the journal's writer, which waits only while the poller is a
whole ring behind, cannot wait on the poller while the poller waits on the engine.

## The choices (made without asking; the safest option)

- **`END` stays the default.** `REBUILD` changes what clients see at a restart; it is a setting until T-0614, which
  restores from the log on a cluster.
- **A difference at the replay check refuses the start** rather than falling back to `END`: an engine whose state
  differs from what it told the participants must not go on. The operator can move the RFQ directories away.
- **A release that changes the engine's decisions raises the RFQ schema version** (section 5), rather than replaying
  earlier runs under rules they did not run under: the venue's rule before 1.0.0.
- **The gateway resolves an RFQ's facts, the engine decides** (section 3): a decision before the log (ADR 054
  decision 3) without moving the engine's refusals, and no copy of reference data inside the replicated service.
- **The engine resolves the clients' ids** (section 4), rather than the gateway from what it reads back: the gateway's
  checks would see a quote or a request only after the poller read it.
- **Every start replays the whole log.** RFQ's logs are small and are never pruned (ADR 044); the start's cost grows
  with them, and a snapshot is T-0614's (the cluster snapshots RFQ's service).
- **While pending, the acceptance comes first** (section 6): the requester's acceptance was first in the log, so a
  later cancel, disconnect or timer does not undo a trade that passes.

## Test plan

| Box | Tests |
|---|---|
| 1. Same events and state from a replay | Unit (market-rfq): every `RfqEngine*Test` scenario (the classes driving the engine through commands: `RfqEngine{BestExecution, ClientTimers, Counter, DealerFeedback, Disclosure, EndToEnd, ListDealers, List, PartialSize, TwoWay}Test`, `RfqLifecycleTest`, `RfqMessagesTest`, `RfqRestartTest`, `RfqAuthorizationTest`; `RfqDealerSelectionTest` opens RFQs on a processor, with no engine and no log, so it is not replayed) runs with a recording log; a JUnit extension replays the log into a new engine after each test and compares every event, byte for byte, and a digest of the state (the registry by RFQ id, the deadlines held, the participants and their client ids, the ended records, the counters, the pending checks). `RfqProcessor*Test` drive a processor without a log and are covered through the engine's. Unit: a setting changed between two runs does not change the first run's replay. |
| 2. Timers | Unit: deadlines from the logged time; a stale or repeated expiry passed over; a full queue keeps a timer, a session command, a risk answer, an instrument command and `EOD_CUT`; a client's command refused "venue busy" while a session command is kept; re-arming after a replay, a past deadline fired once. Unit: the recorded log and journal (test data) replay to the same events (the version guard). |
| 3. Settings in the entry | Unit: a resolver changed while an RFQ is open changes nothing for it, before or after a replay; the engine's refusals from the entry's facts; an "every dealer" request under each relationship policy (unrestricted, a set, an empty set) invites the same dealers on replay; codec round-trips of the new fields. |
| 4. Identities | Unit: participant numbers in log order, requesters included; the `PARTICIPANT` and `RFQ_CONTEXT` records; a repeated `QuoteReqID` and `QuoteRespID` and a reused `QuoteID` refused by the engine; a cancel by the dealer's own id sent straight after its quote; a `QuoteReqID` used again after a new logon accepted; a `ClOrdID` equal to a `QuoteID` just sent refused by the gateway; the poller's echoes from the records; the context log's classes gone. System: `RfqRestartSystemTest` (ids stable, none repeated across a restart). |
| 5. Risk | Unit: each verdict; the check id unique when one command asks several; `AUTO_BEST` candidates in turn with expiries swept; each effect that waits while pending (held quote's cancel and update, two updates and a cancel then an update, each answered in order, dealer and requester disconnect, instrument closed, each timer); a repeated or late answer; the timeout; an instrument halted while an `AUTO_BEST` candidate is pending, then a refusal: no second candidate; acceptance → `EOD_CUT` → `PASS`, the legs before the marker, and a check after the cut held behind it; cut held, a hit on another RFQ, a cancel of that quote, the marker, `PASS`: the trade stands and the cancel is answered after it; an `AUTO_BEST` search under way at the cut whose first candidate is refused and second passes, its legs before the marker; the blocked scope's quotes withdrawn (session, firm, account); the in-flight count released on every `RISK_RESOLVED`; a full engine queue in Topology A. System: `RfqRiskSystemTest`, `RfqRiskAutoBestSystemTest` unchanged in what clients see. |
| 6. `REBUILD` | Unit: a journal longer than the replay refuses the start; the poller's start takes in context records before `reported` and delivers from it. Unit: restored RFQs, timers re-armed, no disconnect rules, the run's sessions and online dealers cleared in both modes. System: `RfqRestartSystemTest` restarts the venue under `REBUILD` with an open RFQ that then trades; under `END` as today. |
| 7. Documents | ADR 048, ADR 049, Feature 011, `api-contracts.md`, the RFQ module's documents, the settings catalog, `RELEASES.md`. |

## As built (T-0310, 2026-12-07)

Built as the sections above say, with these departures and details:

- **Section 2.** The response poller's thread offers again, at each of its passes, the commands kept by every
  sender that runs no loop of its own (the library thread's session commands, the risk answers, the venue's
  instrument and end-of-day commands); the timer thread keeps its own due timers and offers them again at its
  own next pass. A risk timer is not cancelled when its check ends: a stale expiry is passed over (its check
  id and deadline no longer pending).
- **Section 3.** The window types' logic lives in the window manager, from the window the entry carries;
  the window strategy classes are kept only as fallbacks for tests that drive a processor without an entry's
  terms (`PerInstrumentWindowStrategy` is deleted). An instrument's dealer list is carried sorted by CompID,
  so dealers are invited in CompID order (before, in the order their dealer ids were given). `SESSION_UP`
  carries account 0: the session registry holds no account for a session, which names its account on each
  message.
- **Section 4.** A session that sends a command with no logon before it gets a participant numbered from
  `#<session>` (deterministic, journaled as a `PARTICIPANT`); in a running venue every session's logon is
  logged first, so only tests reach it. Every QuoteResponse (but one refused for a repeated QuoteRespID) and
  every status request is given a response reference. Ids the gateway has not read from the journal (a
  dealer's QuoteID sent just before, a venue id it never saw) reach the engine, and the client sees the
  engine's refusal or "nothing found" answer. The QuoteID each QuoteStatusRequest named travels in its
  entry as sent (a venue id too), and the engine journals it in a context record of its own
  (`CLIENT_ID_STATUS_QUOTE_ID`, under the request's reference), so that a "nothing found" answer echoes it;
  a dealer's QuoteCancel naming a QuoteID it never sent has a refused command's context record, so that its
  answer echoes that QuoteID. The `QuoteID`s and `QuoteRespID`s of the one id space stay the only gateway
  state not from the journal. The RFQ decoders keep 65 bytes of a
  client's id, so that a longer one is refused ("… is longer than 64 characters") rather than cut; a non-ASCII
  one is refused too ("… must be ASCII").
- **Section 5.** The version guard's recorded data is two files of codec-framed entries (each its length, then
  its bytes as the RFQ codecs write them), not Chronicle directories.
- **Section 6.** A risk timeout counts as a requester-side refusal ("Risk check unavailable", as a limit),
  so `AUTO_BEST` goes on to its next candidate. More effects wait while a check is pending than the section
  lists: the held dealer's pass, the held quote withdrawn by the venue (its dealer blocked by another
  check's answer), and quoting closed by a quote received (a `FIRST_RESPONSE` or `MIN_DEALER` window). A
  second `EOD_CUT` applied while one is held is queued behind it; their markers are written in order when
  the selections end. So the dating this section promises does not hold for overlapping cuts: a selection
  begun between the two is deferred behind both markers and settles after the second (T-0614). A dealer's withdrawal on disconnect of a held quote waits too, and so does its
  `WITHDRAWALS_DONE` (Rule DC-3's logon gate stays shut, at most its 10 s): it is journaled when the last
  withdrawal that waited is applied, or its RFQ ends at an `END` start. An RFQ open across a `REBUILD`
  keeps the execution mode it opened under (section 3), for its automatic selection and its selection
  timer. The clients' ids are forgotten by their RFQ id (indexed by it), not in the order they were sent.
- **Test plan, box 1.** The state digest shows whether an RFQ holds a quote selector, not which one.

## Consequences

- One more trip through the log for every RFQ trade (the risk question and answer), measured on the laptop.
- The RFQ command log grows: entries carry an RFQ's facts, dealer CompIDs and the clients' ids.
- A start replays the whole command log; its time grows with the log until T-0614's snapshots.
- The RFQ schema version changes; RFQ's old directories are refused, as every format change before 1.0.0, and so is
  every later release that changes the engine's decisions.
- The participant id in best-execution records is the RFQ participant number.
- T-0614 runs this engine as a clustered service: the log is the cluster's, the start command a cluster entry, the
  timers the cluster's, the risk answer a gateway's entry.

## Rejected

- **The gateway checks risk on its own** (the user's first choice, replaced): the gateway knows no trade's price, side
  or size; it would copy the engine's price and size rules.
- **The engine checks against totals and blocks entered in its log:** the behaviour of today, but a feed of totals
  into RFQ's log (T-0614's ground, not this step's).
- **Keeping participant ids from `ParticipantIdAllocator`:** a file in each gateway, different on each (T-0614).
- **Ids from command numbers:** not consecutive, so the remembered-RFQ window and the invitation rotation would change
  meaning, and a list's lines would need a second id space.
- **The clients' ids on every event,** rather than context records: every event grows by four strings.
- **The gateway checks the clients' ids from what it read back:** it learns them only after the poller reads them.
- **Restarting from a journal scan (`END` as today) and replaying only for `REBUILD`:** two ways to learn what was
  open; one replay with a check serves both.
