# Feature 029 — End-of-Day Processing: Requirements

> See [design.md](design.md) for design decisions and approach.

---

## Derivation Notes

| Decision | Choice | Rationale |
|----------|--------|-----------|
| EOD processor placement | A: Dedicated `market-eod` module — reads trade records from the event log or audit store; fully isolated; clean module boundary enforcing single-responsibility. | Keeps EOD computation completely off the critical path; the matching layer is unaffected. Isolation also allows independent scaling, restart, and versioning of the EOD pipeline without touching any other module. |
| Administrative-cut snapshot strategy | A: Inject a synthetic `EOD_CUT` marker command into the sequencer log at cut time. The EOD processor tails the event log and processes all trade events up to the marker, then runs settlement. | Makes the business-day boundary a first-class durable event, enabling deterministic replay of settlement calculations. The cut position is recoverable from the log if the EOD process crashes mid-run. No distributed snapshot protocol is required. |
| Position store ownership during EOD | A: EOD reads fills directly from the audit store / event log and independently computes settlement positions. Authoritative for settlement purposes, independent of risk store state, handles applied bust/corrections correctly. | The session-layer `PositionStore` is a risk accumulator, not a settlement ledger. Settlement must account for all busts and corrections applied during the day, which are recorded in the event log. Independent recomputation from the immutable log is deterministic and auditable. |
| DailyVolumeStore and PositionStore reset timing | B: Reset triggered by a configured reset time independent of trading state (e.g., `market.eod.reset-time`). Works for both 24/7 and scheduled-close markets. Decouples risk accumulator lifecycle from settlement pipeline progress. | For 24/7 markets there is no `CLOSED` transition to signal reset. A configured wall-clock time provides a stable, predictable reset boundary that operators can align with the administrative cut. Decoupling from settlement pipeline progress means a slow settlement run does not delay risk accumulator resets for the next day. |
| Settlement file format and delivery | A: Write a **net position summary** (one row per `(accountId, instrumentId)`) to a configurable output directory with a pluggable format (default CSV). Operator is responsible for onward delivery to their back-office or bilateral clearing counterparty. For trade-level CCP clearing, operators use the drop copy stream (Feature 017). CCP network submission is deferred to v2. | Clearing protocols vary across counterparties; a file drop is the lowest common denominator and avoids coupling the exchange to a specific clearing network. The net position summary is appropriate for bilateral clearing arrangements and end-of-day reconciliation. Individual trade records are already delivered in real time via drop copy (Feature 017, `TradeCaptureReport` 35=AE). |
| Day order cancellation at administrative cut | A: Cancel Day (and GTD-past-expiry) orders at the administrative cut time via a synthetic `CancelAll(Day)` command injected into the sequencer log. Semantically correct; consistent with the scheduled-close `CancelAll` mechanism in Feature 016. | Routing through the sequencer log ensures the cancellation is applied at a deterministic log position, relative to all other commands. This prevents a Day order from surviving into the next business day in the matching layer's order book. Consistent with how Feature 016 Rule PH-8 cancels orders at `POST_CLOSE` expiry. |
| Bust/correction during EOD window | B: EOD takes a snapshot at cut time (`EOD_CUT` marker position). Busts arriving before the settlement file is written are applied to the running computation. After the settlement file is written, any bust/correction for a same-day trade produces a separate correction record flagged for manual handling. | Busts processed before the file is written can be folded in without any change to the settlement pipeline. After the file is written, retroactive changes require a manual correction record rather than modifying the already-produced file, preserving the immutability of written settlement outputs. |

---

## Rules

### Rule EOD-1 — Two Trigger Modes

End-of-day processing is triggered by one of two modes, configured independently per instrument group or globally:

| Mode | Trigger | Trading Impact |
|------|---------|----------------|
| **Scheduled close** | Instrument transitions from `POST_CLOSE` to `CLOSED` (Feature 016 Rule PH-8) | Trading has already stopped; EOD processing begins immediately after the `CLOSED` transition |
| **Administrative cut** | A configured wall-clock time (`market.eod.admin-cut-time`) fires while the instrument remains in `CONTINUOUS` | Trading continues uninterrupted; EOD processes a point-in-time snapshot anchored at the cut position in the sequencer log |

Both modes produce the same settlement output format and follow the same pipeline stages. The difference is solely in how the cut position is established and whether trading continues during settlement.

**As implemented (T-0248).** The venue has its own timer for the administrative cut: `market.eod.trigger: ADMIN_CUT` with `market.eod.admin-cut-time` (Rule EOD-1a, "Three triggers"). The scheduled close is `market.eod.trigger: SCHEDULE`; the key `market.eod.trigger-mode` named in earlier versions of this rule is retired.

### Rule EOD-1a — The End-of-Day Run and Its Triggers, As Implemented (T-0238, ADR-040)

Until T-0238 nothing started end of day in a running venue: the run and the reset were called only by tests. Day orders stayed in the book across the close, the daily volume counters were never reset, and no settlement file was written.

**One run per business date.** End of day is one operation, `EndOfDayRun`, for a business date `D`:

1. cancel every resting Day order (`CANCEL_ALL_DAY`; GTC and later-dated GTD orders stay, Feature 004 Rules TIF-1 and TIF-2), then mark the end of `D` in the matching event stream (`EOD_CUT`, Rule EOD-2, T-0247),
2. run the settlement cut for `D` (Rules EOD-2 to EOD-7), where settlement is configured (`market.eod.output-dir`),
3. reset the daily volume counters (Rule EOD-8; since T-0307 they count RFQ trades too, per account),
4. move each instrument that is outside its trading hours to `PRE_OPEN`, for its next trading day (Rule EOD-16); `CLOSED → PRE_OPEN` is the only way out of `CLOSED`, and the next open goes on from there (Feature 016 Rule PH-1). A halted or suspended instrument stays so (T-0250, Feature 016 Rule PH-9): the move is marked as the schedule's. An instrument whose `break-state` is `CLOSED` (Feature 016 Rule PH-16, T-0291) is not moved: it stays `CLOSED` until its next open,
5. record `D` as completed.

**The business date of a session that opens the evening before (T-0291).** `D` is the trading date of the session that ended (Feature 016 Rule PH-16): a Treasury session from Sunday 18:30 to Monday 17:30 ends business date Monday, and its end of day runs after 17:30 on Monday, before Monday evening's open. Its trades are Monday's in the settlement file, as in `TradeDate (75)`.

Before T-0523: a run for a date already completed, or for an earlier date, did nothing and answered "already completed". The record of the last completed date was one small file (`end-of-day.last`) in `market.eod.state-dir`; if that was not set and persistence was enabled it was kept in a directory `end-of-day` beside the snapshot directory; otherwise it was kept in memory, and a restart started afresh. A run that failed part-way (the cancel not taken, settlement throwing) was not recorded and could be started again: each step is harmless when repeated.

**As implemented (T-0523, ADR 061): the run without a saved date.** The record of the last completed date is gone (`end-of-day.last`, `EndOfDayLedger`, `market.eod.state-dir`: setting the key stops the venue at start-up, naming it), and so are step 3 and step 5 above. Each matching shard keeps the last date it closed in its own state (and its snapshot). The run has two jobs that do not depend on each other: closing a date in every shard, which the shards decide, and settling every date that every shard has closed, which settlement decides from its own files.

- *The close.* Step 1 is one venue command, `CLOSE_DAY(D)` (command type 9, `D` as `yyyymmdd` in `price`, Rule EOD-2), sent to every shard; the run's venue-wide `CANCEL_ALL_DAY` is gone (the per-instrument cancel at each instrument's close, under the schedule's trigger, stays). A shard that has closed `D` or a later date changes nothing and answers a `DAY_CLOSED` record with outcome *already*. A shard behind it cancels the Day orders of each of its instruments and closes every date up to `D` that it had not closed, in one record that names both ends (outcome *closed*). A shard that has never closed a date takes a *start* as its starting point and cancels nothing (outcome *started*); the run sends a start at start-up inside trading hours and with the administrative cut, the two cases where the ledger recorded a starting point.
- *The outcome.* The run waits for every shard's `DAY_CLOSED` of its command, matched by the command's id, for up to `market.eod.close-timeout` (30 s), and answers `COMPLETED` (some shard closed `D`; after the move to `PRE_OPEN` and once the settlement catch-up succeeds), `ALREADY_COMPLETED` (every shard had closed `D`: no Day order is cancelled, no daily volume and no session's sequence numbers are reset), `STARTED` (every shard took `D` as its starting point; nothing to settle), `WAITING` (a shard has not answered in time; HTTP 202 over REST, naming the shards; the command stays queued, and the move and the settlement catch-up follow when the last shard reports) or `FAILED`. So end of day cannot run again for a date that every shard has reported, whatever the process remembers. While a run for `D` is waiting, a trigger for `D` sends nothing and an operator's run for `D` answers `WAITING` again. What the run knows of each shard comes from that shard's latest `DAY_CLOSED` record only, in memory; `C`, the latest date every shard has closed, is not known until every shard has answered once after the process starts (the start-up's run makes them answer).
- *Catching up is one record.* Start-up and the schedule's trigger run the latest trading day that has ended; a shard that missed several dates closes them all in one record. Settlement then settles each trading date up to `C` that has no settlement file in `market.eod.output-dir`, from the latest of the shards' first settled dates (the trading day after a shard's starting point, or else its first close date), oldest first, and stops at the first that fails. The trades of the missed dates are the first missed date's and the other dates' files are empty, as before (Rule EOD-11). The close is never held back by settlement: a failing date no longer stops the later dates' Day-order cancels. An operator's run for a later date settles the days between it and the last close as one range (the first date has the trades): run each trading day's end of day to keep each date's trades on its own.
- *Retries.* A settlement that fails answers `FAILED` and is retried by the next trigger, operator's run or start-up, without a close that changes anything. **The files in `market.eod.output-dir` are settlement's record of what is settled:** a file moved out has its date, and every later one, settled again at the next trigger.
- *The RFQ cuts* (below) go with each close, at once, without waiting for a reply; before them the run sends the RFQ cut of every trading date after the RFQ source's latest marker date and before `D`, oldest first, and one that the RFQ engine does not take stops the rest.
- *Daily volumes* are reset at each shard's `DAY_CLOSED` with outcome closed, from the record, in every gateway and in the aggregation replica (Rule EOD-8); the run resets none.
- *The move to `PRE_OPEN`* (step 4) is done once in a run that closed a date, and at start-up whatever the close answered.
- *The triggers' guard.* The administrative cut's check and the schedule's trigger send no close for a date that every shard is at or past (a starting point included), and run the settlement catch-up only while some date that every shard has closed is unsettled. The timed task is named `end-of-day/run/<trigger>/closed-by-every-shard-<date>`; its "behind" counts the trading days after `C` up to the latest that has ended ("not known yet" until every shard has answered) and says how many closed dates are unsettled.
- *On a matching cluster* the run is in gateway 1 (ADR 057 section 5); the other gateways have no run and follow the shards' records. A gateway 1 lost mid-way is replaced (by its spare, or itself restarted), which first sends the outstanding `CLOSE_DAY` from its read-back, with its old id, to the shards that lack it, then runs its start-up; no operator is needed.

**The triggers.**

| Trigger | When | Configuration |
|---------|------|---------------|
| The schedule | Each instrument's Day orders are cancelled when that instrument's trading day ends (its post-close end, on a trading day of the calendar). When every instrument's trading day has ended, the run for that date starts. An instrument halted or suspended at its post-close end counts as closed: its day ends although it stays halted (T-0250, Feature 016 Rule PH-9; before, it never reported `CLOSED`, and the venue's end of day did not run). | `market.eod.trigger=SCHEDULE` (default) |
| The administrative cut (T-0248) | At `market.eod.admin-cut-time` (`HH:mm`) on each trading day of the venue's calendar, in the venue's time zone (`market.trading-schedule.timezone`) and on the venue clock, the run for that date starts, while the instruments keep trading: the cut at `HH:mm` on `D` ends business date `D`, and what trades after it is the next trading day's. It is for a market that never closes. A poll every `market.eod.admin-cut-check-interval-ms` (default 60000) starts it, so within that of the time. A cut missed while the venue was down is caught up at start-up and by the poll, oldest first, once per business date (ADR-040 "Catch up"); a venue with no end of day on record starts from the last cut that passed. The timed task `end-of-day/run/ADMIN_CUT/...` gives the next cut. The schedule's trigger is off. | `market.eod.trigger=ADMIN_CUT`, `market.eod.admin-cut-time` (required with it; missing or not `HH:mm` stops the venue at start-up, naming the key) |
| An operator | At any time, for any date: `POST /admin/end-of-day[?businessDate=YYYY-MM-DD]` (admin command `END_OF_DAY`, audited like every admin mutation). Without a date it is for the latest trading day that has ended. An outside scheduler uses the same call. | always available; the only trigger with `market.eod.trigger=MANUAL` |
| Start-up | If the last completed date is earlier than the latest trading day that has ended for every instrument, every trading day after it up to that one is run when the venue has started, oldest first, each with its own cut and file (ADR-040 "Catch up"; T-0254: before, only the latest was run, and the first missed day's fills were settled under its date). A venue with no record at all, started inside trading hours, records that day as its starting point and runs nothing; started outside trading hours, it runs the end of day of the day that just ended. Since T-0523: one close for the latest trading day that has ended, sent as a start inside trading hours; the shards decide what it closes (above). | follows the shards' dates (before T-0523, the record above) |

**Continuous trading (T-0256, Feature 016 Rule PH-15).** An instrument in continuous mode has no trading day that ends. The schedule's trigger and the start-up trigger wait on the instruments that follow the daily schedule only, and a continuous instrument's `CLOSED` (an operator's) is not an end of day. So:

- *A venue whose instruments all trade continuously* has an end of day only when an operator runs one, or (T-0248) at its administrative cut with `market.eod.trigger: ADMIN_CUT`. Without a date it is for the venue-zone calendar date at the time of the run. It cancels Day orders, runs the settlement cut and resets the daily counters, and moves no instrument: they keep trading. Day orders live until then.
- *A venue with both kinds* has its end of day when every daily instrument's trading day has ended, as before. The run is venue-wide: it cancels the Day orders of every instrument and resets every counter. The continuous instruments are not moved, and keep trading.

**Where it runs.** In the session layer's process (profile `session-active`): the daily volume counters and the settlement are there. It learns that an instrument closed from the instrument's `PHASE_CHANGE` to `CLOSED` (or, for one held halted at its post-close end, the `PHASE_CHANGE` that says its trading day has ended, T-0250), which reaches the session layer whichever process runs the trading scheduler (ADR-040 rule 2.3). A `CLOSED` reported before the instrument's trading day has ended by its schedule (an operator closing it mid-session, or the closing uncross before the post-close end) is not an end of day. Nor is one reported after a later session has opened: it belongs to that session. The operator's command is taken by the admin API of the same process; an admin API in another process answers "no target".

**The settlement cut, as implemented (T-0246).** Step 2 of the run settles the business date `D` from the venue's fills, busts and corrections (Rules EOD-4 to EOD-6):

- *Where they are read on a matching cluster (T-0599, ADR 062).* Settlement has one source for each shard: the shard's output, read from a member's recording of it (by the aggregation replica's rule: a follower whose archive answers) from the recording's first record, at every start of gateway 1 and its spare's takeover. Each fill carries its account, instrument and side, which the engine writes into it; nothing comes from the order-context store. A shard's fills are its date's by its own `DAY_CLOSED` records, whatever the other shards did. Settlement waits for its readers to catch up after a start, then settles what is owed. A shard whose recording starts after the records a date needs fails that date (the run answers `FAILED`, naming the shard), and never writes part of a day. `market.eod.replay-endpoint` is required there (ADR 062, "Settings").
- *Where they are read off a cluster.* A matching event names an order and nothing else about it, so each fill, bust and correction is joined with the session layer's order context for its account, instrument and side. With persistence enabled the events are read from the matching event log, and the order contexts are restored from their own log, so settlement gives the same answer after a restart and counts the fills of a period in which the session layer was down. Without persistence they are the events the session layer receives, kept in memory for as long as the process runs. An order entered with no `Account` (tag 1), or one the venue does not know, is account `0`.
- *Which events are `D`'s (T-0599, ADR 062 section 1).* In each source, a date's events start after the day-end record that ends the trading day before it and end at the record that ends `D`: a shard's `DAY_CLOSED` with outcome closed (it ends the dates after the shard's previous date up to its own; its first close, its own date alone), or an RFQ marker. The run waits for every source's record (at most 30 seconds; otherwise the run fails and can be started again), while trading goes on and what it does after the record is the next date's. A record that ends several dates gives the first its events and the others none. **Nothing is saved but the files:** the records give the same answer after any restart or takeover, so a run interrupted and started again writes the same file, whatever has traded since. A day before the first settled date bounds nothing: the first settled date starts after the latest date with a file, or at the source's start. (Before T-0599 each date's cut was committed as `watermark_<D>_<shard>.txt` before its file; before T-0247 there was no marker.)
- *Busts and corrections.* One for a fill of `D` is applied. One for a fill settled on an earlier date is not taken out of `D`'s positions (Rule EOD-9 covers it).
- *The file.* `settlement_<D>_<shard>.csv` (Rule EOD-6; shard `0`): one row for each account and instrument with activity, ordered by account and instrument, with the instrument's symbol. A row's settlement date is the instrument's lag (`market.instruments[*].eod.settlement-lag-days`, default 2) in trading days of the venue's calendar after `D`. The rows are followed by the trailer of Rule EOD-6.
- *A failure.* If the file cannot be written, the run fails and the date stays unsettled: it is settled again at the next trigger.

**RFQ trades, as implemented (T-0307, ADR 049 §2).** Where RFQ runs, settlement has two sources and writes one file per date:

- *The RFQ cut.* After matching's `EOD_CUT` (since T-0523, its `CLOSE_DAY`; above), step 1 sends the RFQ engine an `EOD_CUT` of its own (RFQ command 13, the business date `yyyymmdd` in its quantity), logged and numbered like every RFQ command. The engine writes an `EOD_CUT` event (14) to the RFQ event journal and changes no RFQ. If the RFQ engine does not take it (its queue full), the run fails ("the RFQ end-of-day marker was not taken; try again") and can be started again. Since T-0617 (ADR 067) the cut carries a venue command id of the sending gateway, RFQ's cluster admits it once (a repeat writes nothing) and reports it (`VENUE_COMMAND_TAKEN`), and the marker carries the id; the run sends no RFQ cut until RFQ's settlement source has read RFQ's output to its end (up to `market.eod.close-timeout`, then the run fails and the next trigger sends it).
- *Where RFQ trades are read.* Each `TRADE_EXECUTED` leg is a fill of the leg's own account (the Account on its QuoteRequest or Quote), with the RFQ trade id as its fill id and the RFQ as its order. On RFQ's cluster (T-0617, ADR 067: Topologies B and C with persistence, every orchestrated deployment) they are read from RFQ's recorded output, from its first record, positions being record numbers (the RFQ event journal, `<event-log-path>-rfq/events`, is gone); in Topology A, from the legs and cuts the session layer's RFQ reader keeps in memory. Busts and corrections do not apply to RFQ trades.
- *Which RFQ trades are `D`'s (T-0599).* As for fills, from the RFQ source's own markers: a marker ends the dates after the highest date of any marker before it, up to its own (the source's first marker, its own date alone; a marker not above every earlier one, a re-run's, ends nothing). So a refused cut sent with the next date's gives its date both days' RFQ trades up to it, and the next date none. Nothing is saved.
- *One file.* The RFQ trades are in `settlement_<D>_0.csv` with the order book's fills: an account's position in an instrument counts both.
- *RFQ trades journaled by 0.1.28* have no account: a leg read at a schema version below 10 is left out, with a warning (T-0599; until then a floor file, `floor_15.txt`, kept them out).

**Settlement modes, as implemented (T-0253, Rules EOD-5, EOD-12, EOD-13).** Each instrument is settled `EOD_BATCH` (the default) or `CONTINUOUS`: `market.eod.settlement-mode` for the venue, `market.instruments[*].eod.settlement-mode` for one instrument. A value that is neither stops the venue at start-up, naming its key. There is one file per business date, `settlement_<D>_<shard>.csv`, and each fill is in exactly one:

- an `EOD_BATCH` instrument's fills are in the file of the date they traded, each row with the date plus the instrument's lag as its settlement date;
- a `CONTINUOUS` instrument's fills are in the file of the date they mature (their trade date plus the lag, in trading days), whatever date they traded on, with that date as settlement date. Their busts and corrections up to that date's cut are applied. A fill's trade date is the business date whose cut closed it out.
- Should a date still get no run, the `CONTINUOUS` fills maturing on it are in the next file, so none is left out. Since T-0254 every missed trading day is run, so this is a backstop.

**Catching up (T-0254; since T-0523 one close and a settlement catch-up, above).** Start-up and the schedule's trigger run every trading day the record is behind, oldest first, and stop at the first that fails (the next trigger resumes there). The events after the last cut are the first missed day's: right when the venue was down on the days after it. The matching events carry no date, so a venue that traded through several days without an end of day (a run that kept failing, or `market.eod.trigger: MANUAL` with no operator run) has that backlog settled on the first of them, and the days after have empty files. The timed task `end-of-day/run/...` says, after what its last run did, `up to date` or `behind: N trading day(s) not run`.

The continuous settlement scan of T-0246 (`continuous-settlement-<date>.csv`, every minute) is retired with its keys `market.eod.continuous-settlement-enabled` and `market.eod.continuous-settlement-interval-ms`; setting either stops the venue at start-up, naming it. With it on, every fill was reported twice.

**Not implemented, and how the venue differs from the rules below:**

- *Steps 3 and 4 of the next-day open sequence* (Rule EOD-16): GTC re-validation and the stop list scan (#245).

### Rule EOD-2 — EOD_CUT Marker Injection

At the administrative cut time (or immediately upon `CLOSED` transition for scheduled close), a synthetic `EOD_CUT` marker command is injected into the sequencer log for each affected matching shard. The marker carries:

| Field | Description |
|-------|-------------|
| Business date | The calendar date this EOD run covers (UTC date at cut time) |
| Instrument scope | All instruments covered by this sequencer shard, or a specific subset if per-instrument EOD dates differ |
| Cut timestamp | Nanosecond wall-clock time at which the marker was generated |

The `EOD_CUT` marker is an ordered log entry that establishes the definitive cut position: all fill events at log positions before the marker belong to the closing business day; all events after the marker belong to the next business day. The sequencer is the sole writer of this marker, consistent with its role as sole writer of all commands. The matching layer treats the marker as an opaque pass-through and does not act on it.

**As implemented (T-0247).** There is no separate injection port: the end-of-day run (Rule EOD-1a) sends `CANCEL_ALL_DAY`, then `EOD_CUT` (command type 9, the business date `yyyymmdd` in its `price`), through the same matching command path as every order, so both are numbered and written to the command log like any command.

- *In the matching layer.* An `EOD_CUT` changes nothing in the book. It emits one event, `EventType.EOD_CUT` (7), through the first instrument's processor, to the event log and the session layer's event stream, after every event of the commands before it. The event's `fillPrice` is the business date, `eventSeqNo` and `leavesQuantity` the command's sequence number, `orderId` 0. During a replay of the command log at recovery it is not emitted again, like every event. A venue with no instrument emits none.
- *Shards.* `EOD_CUT` is venue-wide: with the matching cluster's several shards (Topology D) each gets it and emits its own marker, and a date ends at the last shard's (a shard's fills between its own marker and the last shard's are then the date's; each fill is still in exactly one date).
- *Readers.* Readers of orders skip it (`EventType.isExecutionReport`); the session layer gives it to the settlement capture only. Settlement reads it as the date's end (Rule EOD-1a, "Which events are `D`'s"); the cut position recorded for the date is the marker's position in the settlement event source, and the marker carries its command's sequence number.
- The marker carries no cut timestamp; the matching layer's time of emission is in its `executionTimestampNs`.

**As implemented (T-0523, ADR 061).** `EOD_CUT` and the run's `CANCEL_ALL_DAY` before it are replaced by one venue command, `CLOSE_DAY` (command type 9: the business date `yyyymmdd` in `price`, 1 in `quantity` for a start, the venue command id in `orderId`), and the marker by the event `DAY_CLOSED` (type 7). Each shard keeps the last date it closed (`closedDate`) in its state and snapshot, and applies `CLOSE_DAY(D)` in log order: at or before `closedDate` it changes nothing (outcome already); after it, it cancels the Day orders of each of its instruments and sets `closedDate` to `D` (outcome closed, one record for every date it had not closed); a start on a shard that never closed a date sets `closedDate` and cancels nothing (outcome started). Every shard writes one `DAY_CLOSED` for every `CLOSE_DAY` it applies, with or without instruments (on a cluster with session 0 to its output; off a cluster to its event stream, not again at a replay), carrying the command's date, `closedDate` before and after, the outcome and the venue command id (`api-contracts.md`). Only an outcome closed ends a day, for every reader: settlement (a date ends, for each shard, at the first closed record whose range covers it, or at the shard's started record), the daily volumes (Rule EOD-8), the gateways' daily sequence reset and the aggregation replica's report tails. On a matching cluster a repeat with the same id is passed over by the shard's venue marks and writes nothing. The rest of this rule is as before for settlement until T-0599.

### Rule EOD-3 — CancelAll(Day) at Administrative Cut

Immediately before injecting the `EOD_CUT` marker, the EOD controller injects a synthetic `CancelAll(Day)` command into the sequencer log.

The scope of `CancelAll(Day)` depends on the `market.sessions.gtc-carry-over` configuration:

| `gtc-carry-over` | Orders cancelled by `CancelAll(Day)` |
|-----------------|--------------------------------------|
| `true` (default) | All resting orders with `TimeInForce=Day`; all resting orders with `TimeInForce=GTD` whose expiry date is on or before the cut date. **GTC orders are excluded** and remain resting in the book across the business-day boundary |
| `false` | All resting orders with `TimeInForce=Day`; all resting orders with `TimeInForce=GTC` (functionally equivalent to Day in this mode); all resting orders with `TimeInForce=GTD` whose expiry date is on or before the cut date |

The `true` default matches the FIX 4.4 specification of `TimeInForce=GTC` ("Good Till Cancelled", not "Good Till End-of-Day") and the convention of major equity venues (NYSE, Nasdaq, LSE all carry GTC across days by default). Operators that prefer GTC-as-Day semantics — for example, single-day-session venues without overnight risk infrastructure — set `gtc-carry-over=false` explicitly. See [ADR-019](../../system/decisions/019-gtc-carry-over-default.md) for the full rationale.

**Stop list inclusion:** `CancelAll(Day)` includes stop list orders in `RESTING` (`PENDING_TRIGGER`) state with the applicable `TimeInForce` values. A Day-TIF stop order that has not triggered by cut time is cancelled from the stop list; the participant receives an `ExecutionReport` (35=8, `ExecType=4 Cancelled`, `Text="Day stop order cancelled at EOD"`). This is consistent with the principle that `TimeInForce=Day` governs the order's lifetime regardless of which data structure holds it. Stop list orders in `TRIGGERED_PENDING` or `REMOVED` state are not affected by this sweep (see TRIGGERED_PENDING treatment below).

**TRIGGERED_PENDING stops at EOD:** A stop order in `TRIGGERED_PENDING` state has already submitted its synthetic `MatchingCommand` to the sequencer before `CancelAll(Day)` is injected. Because the sequencer assigns monotonic sequence numbers in submission order, the triggered stop's command (sequence `S`) precedes `CancelAll(Day)` (sequence `S+N`) in the log. The matching engine applies the triggered stop's command first — the resulting market or limit order enters the CLOB book — and `CancelAll(Day)` then cancels it as a Day book order. No special handling for `TRIGGERED_PENDING` stops is required beyond ensuring `CancelAll(Day)` uses the same sequencer injection path. **Race condition exclusion:** the sequencer injection lock prevents concurrent submission of the triggered stop's synthetic command and `CancelAll(Day)` within a single JVM process; in Topology B/C where the matching process and EOD controller are separate processes, the sequencer serializes them at the injection API boundary.

The sequence of injected commands at cut time is:
1. `CancelAll(Day)` — cancels orders per the scope table above (including RESTING stop list orders)
2. `EOD_CUT` — marks the log position as the cut boundary

Both commands are injected atomically into the same shard's sequencer log (assigned consecutive sequence numbers). This ensures the cancellations are applied before the cut boundary is established.

**As implemented (T-0523, ADR 061):** one command does both: a `CLOSE_DAY` that closes a date in a shard cancels the Day orders (time in force `DAY`) of each of its instruments and then writes the shard's `DAY_CLOSED` (Rule EOD-2); one that closes nothing cancels nothing. Good-till-date orders stay with the session layer's expiry (Feature 004 Rule TIF-2), and nothing reads `gtc-carry-over` (T-0600).

**FIX delivery of cancellations:** The matching layer produces a `CancelledEvent` for each order cancelled by `CancelAll(Day)`. The session layer processes these events via the standard event-log catch-up path (Feature 014, Rule SL-03) and delivers an `ExecutionReport` (35=8) with `ExecType=4 (Cancelled)`, `OrdStatus=4 (Cancelled)`, and `Text="Day order cancelled at EOD"` to each connected participant session that owns a cancelled order. Participants whose FIX session is not currently connected at cut time will receive the `ExecutionReport` messages via standard FIX sequence-number gap-fill (`ResendRequest`) on reconnect, served from the QFJ `MessageStore`.

**GTD orders cancelled by `CancelAll(Day)` that are past their `ExpireTime`** receive `ExecType=4 (Cancelled)` — not `ExecType=C (Expired)`. This is intentional: these orders are cancelled by the EOD `CancelAll(Day)` sweep, not by the intraday `GtdExpiryMonitor`. The `Text` field distinguishes the cause: `"Day order cancelled at EOD"` for Day-TIF orders; `"GTD order cancelled at EOD"` for past-expiry GTD orders. The natural intraday GTD expiry path (fired by `GtdExpiryMonitor`) continues to use `ExecType=C (Expired)`. Participants that track order lifecycle by `ExecType` value should treat both `ExecType=4` and `ExecType=C` as order termination; the `Text` field is the authoritative source of the specific termination reason.

**PRE_OPEN re-validation (gtc-carry-over=true only):** When the instrument transitions to `PRE_OPEN` at next-day open, the session layer re-validates all resting GTC orders against:
- Current price band limits (Rule P-3 — orders outside the new day's band are cancelled with `ExecType=Expired`)
- Participant authorization (Rule A-2 — orders for sessions whose symbol authorization has been revoked are cancelled)
- Instrument state (Rule TM-1 — orders for instruments whose trading mode no longer permits ORDER entry are cancelled)

Re-validation is applied to resting CLOB book orders only; GTC orders in the stop list survive without re-validation (their trigger price is independent of today's price band).

### Rule EOD-4 — Settlement Position Computation

The EOD processor independently computes settlement positions by reading fill events from the event log (Topology B/C) or from the audit store (when the event log is not directly accessible). It scans all fill events and bust/correction events for the business day up to and including the `EOD_CUT` marker position:

1. For each fill event: add the fill quantity to the gross traded quantity for the instrument; accumulate buy-side and sell-side filled quantities per account.
2. For each bust event: reverse the original fill's contribution from the running totals.
3. For each correction event: reverse the original fill's contribution and apply the corrected fill's values.

The settlement position for each `(accountId, instrumentId)` pair is:
- `netPosition = longQty - shortQty` where `longQty` is total buy fills and `shortQty` is total sell fills, after all applicable busts and corrections
- `grossTraded = longQty + shortQty`

This computation is performed from raw event log data, independent of the session-layer `PositionStore`, to ensure accuracy even when the `PositionStore` has been reset or administratively adjusted.

### Rule EOD-5 — Settlement Modes

Two settlement modes are supported and independently configurable:

| Mode | Description | Trigger |
|------|-------------|---------|
| **EOD batch** | Settlement calculations run once at EOD for all trades in the completed business day. All fills from the business day are included in a single settlement run. | `EOD_CUT` marker processed |
| **Continuous (rolling)** | Each fill carries its own settlement date (T+N from execution date, where N is a per-instrument configuration). Settlement processing runs continuously, resolving fills as their settlement date matures. | Scheduled daily job checks for fills whose settlement date equals today |

Both modes can be active simultaneously for different instruments. The settlement mode is a per-instrument configuration choice, independent of the trigger mode.

In **EOD batch** mode, all fills executed on the business day (up to the `EOD_CUT` position) are included in the settlement file for that day.

In **continuous (rolling)** mode, each fill record carries a computed settlement date (`executionDate + settlementLagDays`). The EOD processor, running daily, collects all fills whose settlement date equals the current business date and produces a settlement file for those fills only.

**As implemented (T-0253).** Both modes are written into the one end-of-day file of each business date: see Rule EOD-1a, "Settlement modes". The trigger is the end-of-day run for both; there is no separate daily job.

### Rule EOD-6 — Settlement File Generation

The EOD processor writes one settlement file per business day per shard, to the configured output directory. The file is produced only after all fill and bust/correction events up to the `EOD_CUT` position have been processed. The settlement file is not written incrementally; it is written atomically by writing to a temporary file and renaming it to the final path.

**Network filesystem caveat:** atomic rename (`Files.move` with `ATOMIC_MOVE`) is guaranteed on local POSIX filesystems. On network filesystems (NFS, SMB), atomicity is not guaranteed and the rename may be non-atomic or fail. Operators deploying to network filesystems must use a local staging path and copy-then-verify rather than atomic rename.

**Default CSV format:** one row per `(accountId, instrumentId)` with the following columns:

| Column | Description |
|--------|-------------|
| `businessDate` | The calendar date of the EOD run (ISO-8601, e.g. `2026-03-20`) |
| `accountId` | Integer account identity |
| `instrumentId` | Integer instrument identity |
| `symbol` | Human-readable instrument symbol |
| `longQty` | Total buy-side filled quantity |
| `shortQty` | Total sell-side filled quantity |
| `netQty` | `longQty - shortQty` |
| `grossTraded` | `longQty + shortQty` |
| `settledFillCount` | Number of fills included in this settlement |
| `settlementDate` | The settlement value date (may differ from business date in continuous mode) |

The settlement file format is pluggable. The default implementation writes CSV. A custom format may be registered by providing an alternative implementation. The format is selected by `market.eod.settlement-format` (default `CSV`).

**File naming convention:** `settlement_{businessDate}_{shardId}.{format-extension}` (e.g., `settlement_2026-03-20_0.csv`)

**File integrity:** the settlement file includes a trailer record with: (1) total record count, (2) a `ControlSum` quantity checksum. The file format is: N data records followed by a TRAILER record with fields: `RecordCount=N`, `ControlSum=<sum>`. Downstream systems must validate `RecordCount` and `ControlSum` before processing.

**As implemented (T-0252).** In the CSV format the trailer is the last line of the file: `TRAILER,RecordCount=N,ControlSum=S`, where `N` is the number of data rows (the header is not counted) and `S` is defined below. A file with no data rows has the header and `TRAILER,RecordCount=0,ControlSum=0`. The corrections file (`corrections-<date>.csv`, Rule EOD-9) has no trailer, and keeps its name. (There are no cut files since T-0599.)

**Files written before T-0252.** The settlement file was named `settlement-<businessDate>.csv` and had no trailer. Those files are left as they are and are not looked for: a date is settled if the file under the new name exists. A settlement run for a date that was settled before the upgrade (an operator's run for a past date, or a cut started again) therefore writes a second file for that date, under the new name. An operator who upgrades a venue with settlement history should not re-run those dates, or should move the old files aside first.

`ControlSum` is defined as `sum(abs(netQty))` across all data rows — a unitless quantity total. It is not a notional value (price × quantity), because instruments in the same shard may be denominated in different currencies or have different price scales, making a single cross-instrument notional sum meaningless. The quantity checksum provides a simple integrity guard against truncated or duplicated rows without requiring a reference price.

> **Scope boundary — net position summary only:** The settlement file is a **net position summary**, not a trade-level clearing file. It contains one row per `(accountId, instrumentId)` pair with aggregated quantities for the business day; it does not contain individual trade records, execution prices, trade IDs, counterparty identifiers, or settlement instruction details. This file is suitable for: (1) end-of-day position reconciliation, (2) daily risk and compliance reporting, (3) bilateral clearing arrangements where a clearing counterparty accepts net positions by explicit agreement.
>
> **Trade-level clearing data:** Operators requiring individual trade records for CCP clearing submission must use the drop copy stream (Feature 017). The `TradeCaptureReport` (35=AE) messages delivered via drop copy carry individual fill details (price, quantity, execution timestamp, trade ID) and constitute the trade-level data source for clearing in v1. Submission of individual trade records to a CCP network is out of scope for v1; see design.md §Scope.

### Rule EOD-6a — Settlement File Scope and Delivery

The settlement file is a **net position summary** and is not a clearing submission artifact. CCP clearing network submission is out of scope for v1. Delivery of the settlement file to clearing counterparties, back-office systems, or regulators is the operator's sole responsibility. The EOD module writes the file to the configured output directory and takes no further action; no delivery acknowledgement is tracked by the system.

Regulatory transaction reporting (e.g., MiFIR Article 26 T+1 NCA reporting) is likewise out of scope for v1. Operators building T+1 reporting pipelines should use the real-time drop copy stream (Feature 017, `TradeCaptureReport` 35=AE), which delivers individual fill details in real time and constitutes the trade-level data source for clearing in v1.

### Rule EOD-7 — Pluggable Settlement Format

The settlement file format is provided by a pluggable interface. Implementations receive the computed settlement position records and write them to a provided output stream. The format interface decouples the position computation from the wire format. The output stream target is determined by the output directory configuration; the format implementation does not control file naming or directory structure.

### Rule EOD-8 — DailyVolumeStore and PositionStore Reset

Both `DailyVolumeStore` and `PositionStore` (Feature 018) are reset at the configured reset time `market.eod.reset-time`, independent of trading state and independent of settlement pipeline completion:

- `DailyVolumeStore` is reset to zero for all `(accountId, instrumentId)` and `(firmId, instrumentId)` pairs. This replaces the market-open reset defined in Feature 018 Rule DV-2 for deployments where `market.eod.reset-time` is configured. Both reset paths produce identical results; they differ only in trigger.
- `PositionStore` is **not** automatically reset by EOD. Positions are cumulative across trading days per Feature 018 Rule PS-1. Operators may reset positions via the administrative position reset command (Feature 018 Rule RL-ADMIN-2) when required by their clearing workflow. The cumulative nature is intentional: N-3 position limit headroom at next-day open reflects closing positions from the prior business day, giving participants an accurate view of their remaining capacity.

The `market.eod.reset-time` configuration is optional. When absent, the existing `DailyVolumeStore` reset behavior from Feature 018 Rule DV-2 (triggered at market open) remains active.

**As implemented (T-0248).** There is no separate reset time: `DailyVolumeStore` is reset by each end-of-day run (Rule EOD-1a, step 3), whatever starts it; with the administrative cut that is a daily wall-clock event. `market.eod.reset-time` was never read and is retired: setting it stops the venue at start-up, naming it.

**As implemented (T-0523, ADR 061).** The run resets no daily volume. They are reset at each shard's `DAY_CLOSED` with outcome closed, from the record: every gateway's `DailyVolumeStore` removes the rows of that shard's instruments (every row off a cluster, where one shard holds every instrument), and the aggregation replica removes the shard's rows, so the read-back after a gateway start already has the reset. Nothing else resets them: `TradingScheduler.runEndOfDayReset` and the follower gateway's reset at the cut no longer do. A repeated close (outcome already) or a starting point resets no volume.

### Rule EOD-9 — Bust Handling During EOD Window

The EOD processor distinguishes two time windows relative to the settlement file write:

**Before the settlement file is written (pre-snapshot window):** Any bust or correction event for a same-day fill that arrives in the event log before the EOD processor has written the settlement file is included in the running computation. The EOD processor reads the event log sequentially; busts and corrections are applied to the accumulating position totals as they are encountered, exactly as described in Rule EOD-4.

**After the settlement file is written (post-snapshot window):** Any bust or correction for a same-day fill that is recorded in the event log after the settlement file has been written produces a separate correction record. This correction record is written to the configured output directory with a distinct filename (`settlement_{businessDate}_{shardId}_correction_{correctionSeqNo}.csv`). The correction record is flagged with `requiresManualHandling=true` and carries the fill identity, original settlement values, corrected values, operator identity, and correction timestamp. The settlement file itself is not modified.

The EOD processor maintains a durable watermark recording the event log position up to which it has committed computation for the current business day. The bust/correction synchronization point is this watermark: if the watermark equals or exceeds the `EOD_CUT` position and the settlement file has been written, subsequent busts for same-day fills produce correction records rather than modifying the written file.

**As implemented (T-0599, ADR 062).** There is no watermark: the synchronization point is the settlement file. A bust after a date's file is written goes to the corrections file (`corrections-<D>.csv`); one before it is in the date's events. No bust or correction can be made on a matching cluster until T-0537.

### Rule EOD-10 — EOD Module Isolation

The EOD processor runs in a dedicated module (`market-eod`) that:

- Depends only on `market-api` (domain types and event schemas) and the audit store interface; it does not depend on `market-session`, `market-matching`, `market-sequencer`, `market-transport`, or any framework annotations.
- Reads from the event log (Topology B/C) via the standard log tailer interface, or from the audit store if the event log is not directly accessible.
- Writes only to the settlement output directory and the correction record directory; it does not write to the sequencer log, the event log, or any matching-layer or session-layer data store.
- Communicates its intent to inject `EOD_CUT` and `CancelAll(Day)` commands by calling the sequencer's command injection API, not by writing directly to the log. (As implemented, T-0247: the session layer's end-of-day run sends both through the matching command path; `market-eod` only finds the marker, through `EodCutLocator`. Since T-0523 the one command is `CLOSE_DAY` and the marker each shard's `DAY_CLOSED`, Rule EOD-2; since T-0599 `market-eod` finds each date's records from the sources' day-end records, `DayEnds`, and `EodCutLocator` is gone.)

### Rule EOD-11 — EOD_CUT Marker Recovery

The `EOD_CUT` marker is durable in the sequencer log. If the EOD processor crashes after the marker is injected but before the settlement file is written, it resumes from its durable watermark on restart and continues processing events from that position. The `EOD_CUT` marker is encountered again during replay; the processor recognizes the marker for the current business date and continues the settlement computation from the watermark without re-processing events before the watermark.

Duplicate settlement file writes are prevented by the atomic rename: if the settlement file already exists at the target path, the EOD processor logs a WARN and does not overwrite it. Operators must manually remove the existing file if a re-run is required.

**As implemented (T-0247).** Once per business date is the end-of-day run's ledger (Rule EOD-1a); a run that did not complete is started again by the next trigger or at start-up, and sends `CANCEL_ALL_DAY` and `EOD_CUT` again. The date's events end at its **first** marker after the previous date's cut: a marker sent again after a restart is ignored for that date, and the events between the two are the next date's. A date whose cut is already recorded is settled up to that cut, whatever markers came since. Tests: `EodCutSettlementTest`, `EodControllerTest`.

**As implemented (T-0523, ADR 061).** There is no ledger. A close cannot be applied twice for a date: each shard refuses to close a date at or before the one it has closed, and answers already. The dates to settle are found from two durable things: the shards' dates (`C`, the latest date every shard has closed, and their first settled dates) and the settlement files in `market.eod.output-dir`. Every trading date up to `C` with no file is settled, oldest first, at the next trigger, operator's run or start-up (Rule EOD-1a), so a run that did not complete is finished by any of them. **The files are settlement's record of what is settled:** moving a file out of `market.eod.output-dir` (housekeeping after downstream has taken it) makes its date, and every later one, be settled again at the next trigger. A date ends, for each shard, at the first `DAY_CLOSED` with outcome closed whose range covers it, or at the shard's started record; a date whose previous date's committed cut is at a record whose range also covers it has that same position as its cut, so the later dates of one record are empty and no trade is read twice. An RFQ marker for a date ends every unsettled date up to it (a date takes the first marker after the previous date's cut whose date is at or after it). Tests: `EodCutSettlementTest.oneCloseOfThreeDatesGivesTheFirstTheTradesAndTheOthersNothing`, `EodCutSettlementTest.aStartOrAnAlreadyIsNoCut`, `EndOfDayRunTest`.

**As implemented (T-0599, ADR 062).** Nothing is saved but the files: no cut is recorded, and a date's events are found from its day-end records each time (Rule EOD-1a). A date whose file is moved out is settled again only while every record its file needs is still held; an in-memory source (Topology A, and every shard on a matching cluster) lets go of a settled date's records once a later date is settled and its `CONTINUOUS` fills have matured, and such a date then counts as settled. Tests: `SettlementFromTheOutputIT`, `EodCutSettlementTest`, `EodProcessorSettlementModeTest.aDateWhoseRecordsWereLetGoCountsAsSettled`, `DayEndIndexTest`.

### Rule EOD-12 — Continuous Settlement Mode: T+N Processing

In continuous (rolling) settlement mode, the EOD processor runs a daily settlement resolution job. For each fill whose `settlementDate` equals the current business date:

1. The fill is included in today's rolling settlement file.
2. If the fill has been busted before the settlement file is written, it is excluded from the settlement file (the bust is already applied per Rule EOD-4).
3. If a fill's settlement date falls on a non-business day (weekend or configured holiday), it matures on the next configured business day. A business day is a trading day of the venue's trading calendar (Feature 016 Rule PH-14): there is one calendar, not a separate settlement one.

The settlement lag `N` is configured per instrument via `market.instruments[*].eod.settlement-lag-days`. The default is 2 (T+2). It is counted in business days: T+2 from a Friday is the Tuesday after, or the Wednesday if the Tuesday is a closed date (T-0246; it was documented as calendar days and not read from configuration at all).

### Rule EOD-13 — Multiple Instruments with Different Settlement Dates

When a shard contains instruments with different settlement lag values (or different settlement calendars), the EOD processor handles each instrument's settlement independently:

- The `EOD_CUT` marker establishes the cut position for all instruments in the shard simultaneously.
- For EOD batch mode instruments: all fills up to the cut are included regardless of individual instrument settlement lag.
- For continuous mode instruments: fills are grouped by their computed `settlementDate`; only fills maturing today are included in today's settlement file; future-dated fills are deferred to their settlement date.
- A single settlement file may contain rows for multiple instruments with different settlement value dates (when mixed modes are in use); the `settlementDate` column distinguishes them.

As implemented (T-0253): so it is. Tested at system level by `PersistenceRestartSystemTest.mixedSettlementModesEachFillIsSettledOnceInItsModesFile` (AC-EOD-19).

### Rule EOD-14 — Recovery During System Restart

If the system restarts during an EOD run (after the `EOD_CUT` marker is in the log but before the settlement file is written), the EOD processor resumes from its last committed watermark. The event log provides all events in order from the watermark forward. The processor re-accumulates position totals from the watermark to the `EOD_CUT` position and completes the settlement file as normal.

Two distinct crash sub-cases are handled at restart, both checked before accumulation begins:

**Sub-case A — crash before `EOD_CUT` injection** (i.e., `CancelAll(Day)` was injected at sequence N but `EOD_CUT` at N+1 was not): detected by the EOD controller by scanning the command log for the `EOD_CUT` marker at the expected sequence position. If absent, the controller re-injects both `CancelAll(Day)` and `EOD_CUT` at new sequence numbers. The watermark is not consulted for this sub-case — no accumulation pass could have started without a confirmed `EOD_CUT` sequence number. The re-injection is idempotent: Day orders already cancelled by the prior `CancelAll(Day)` are no longer in the book; a second `CancelAll(Day)` applied to an empty Day order set is a no-op per Feature 009 Rule P-02.

**Sub-case B — crash after `EOD_CUT` injection but before settlement file write**: detected by the EOD processor by finding the settlement file absent at the final path. The processor resumes from its durable watermark (if present) or replays from the start of the business day if the watermark is also absent.

**As implemented (T-0247).** No scan of the command log is needed: the run is simply started again.

- *Sub-case A* (stopped after the cancel, before the marker reached the event stream; or the `EOD_CUT` is in the command log but its marker never reached the event log): the run started again sends both again. The second `CANCEL_ALL_DAY` finds no Day order; the new marker ends the date, and the events up to it, including those made while the venue was down or after the restart, are the date's.
- *Sub-case B* (stopped after the marker, before the cut was recorded): the run started again sends a second marker; the date still ends at its first. Stopped after the cut was recorded, before the file: the date is settled up to the recorded cut. (Since T-0599 no cut is recorded: the date ends at its day-end record, found again after the restart.)

**As implemented (T-0523, ADR 061).** The run started again (by the next trigger, an operator or start-up) sends `CLOSE_DAY` again. A shard that applied the first changes nothing and answers already (on a cluster, a resend with the same id is passed over and writes nothing); a shard that never got it closes the date then. On a cluster a gateway 1 that stopped part-way is replaced by its next instance, which first sends the outstanding `CLOSE_DAY` from its read-back to the shards that lack it. The settlement catch-up then settles every date that every shard has closed and that has no file (Rule EOD-11); the date still ends, for each shard, at its first record that closes it.

The recovery check for CancelAll(Day) queries the command log (not the event log). The command log entry for CancelAll(Day) is a BulkCancelCommand with Scope=DAY. The matching engine's idempotency guard (P-02) prevents re-execution of this command if it is found in the command log during recovery.

### Rule EOD-16 — Next-Day Open Sequence

After EOD processing completes, the system enters PRE_OPEN for the next business day. The sequence is:

1. `DailyVolumeStore` reset for all instruments
2. GTD order expiry scan (cancels any GTD orders whose `ExpireTime` has passed). GTD cancellation execution reports do not update `DailyVolumeStore`; consistent with Feature 018 Rule OE-1 which credits fills only.
3. GTC order re-validation against new-day price limits and collar configurations
4. Stop list scan to validate TRIGGERED_PENDING orders (cancel any whose trigger conditions are no longer valid)
5. TradingState transition to PRE_OPEN for all instruments
6. `OpenOrderTracker` re-initialised from the recovered `OrderContextStore` (Feature 018 Rule OE-2). This reflects any GTC orders that survived re-validation and any resting orders carried over from before the EOD cut.

This sequence must complete before the FIX acceptor begins accepting new orders for the next day.

**As implemented (T-0238):** steps 1 and 5 are part of the end-of-day run (Rule EOD-1a). Step 2 is not a step of the run: good-till-date orders due before the next open are expired by the session layer when their instrument closes, as `Expired`, and caught up at recovery (Feature 004 Rule TIF-2, T-0236/T-0242). Step 6 is not needed: the `OpenOrderTracker` follows the `Cancelled` events of the Day orders as they are cancelled and holds what is open at every moment. Steps 3 and 4 are **not implemented** (#245). The run does not hold back the FIX acceptor: orders are taken in `PRE_OPEN` as the phase rules allow. Step 5 is skipped for an instrument whose `break-state` is `CLOSED` (T-0291): it waits for its next open in `CLOSED`, and orders for it are refused until then. Since T-0523 step 1 is not the run's: the daily volumes are reset at each shard's `DAY_CLOSED` (Rule EOD-8).

**Scheduled-close markets:** the next-day PRE_OPEN transition time is governed by the `TradingScheduler` (Feature 016); no additional minimum wait is imposed by the EOD module. **24/7 markets** using administrative cut mode: the instrument remains in `CONTINUOUS` throughout EOD processing; no PRE_OPEN transition is required after an administrative cut. Steps 1–6 still execute at `market.eod.reset-time`; the FIX acceptor continues to accept orders without interruption.

### Rule EOD-15 — Observability

The EOD processor exposes the following metrics and log events:

| Metric / Event | Type | Description |
|----------------|------|-------------|
| `eod.run.started` | Log (INFO) | Emitted when an EOD run begins, with business date, trigger mode, and cut timestamp |
| `eod.cut.injected` | Log (INFO) | Emitted when `EOD_CUT` and `CancelAll(Day)` markers are injected into the sequencer log |
| `eod.settlement.fills-processed` | Counter | Number of fill records accumulated in the current run |
| `eod.settlement.busts-applied` | Counter | Number of bust events applied during the current run |
| `eod.settlement.corrections-applied` | Counter | Number of correction events applied during the current run |
| `eod.settlement.file.written` | Log (INFO) | Emitted when the settlement file is written successfully, with file path and row count |
| `eod.correction-record.written` | Log (WARN) | Emitted for each post-snapshot bust/correction that produces a manual correction record |
| `eod.run.completed` | Log (INFO) | Emitted when the full EOD run completes, with elapsed time |
| `eod.run.failed` | Log (ERROR) | Emitted on EOD pipeline failure with error detail |

---

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-EOD-01 | Scheduled-close trigger: when instrument transitions to `CLOSED`, the EOD processor begins its run; a settlement file is produced in the configured output directory before the next business day's `PRE_OPEN` | Integration |
| AC-EOD-02 | Administrative-cut trigger: at `market.eod.admin-cut-time`, `CancelAll(Day)` and `EOD_CUT` marker commands are injected into the sequencer log; trading continues on instruments in `CONTINUOUS` | Integration |
| AC-EOD-03 | `EOD_CUT` marker appears in the sequencer log at a position that is strictly after the `CancelAll(Day)` command for the same cut | Integration |
| AC-EOD-04 | All resting Day orders are absent from the order book after the matching layer applies the `CancelAll(Day)` command | Integration |
| AC-EOD-04b | `gtc-carry-over=false`: all resting GTC orders are absent from the order book after `CancelAll(Day)` | Integration |
| AC-EOD-04c | `gtc-carry-over=true`: all resting GTC orders remain in the order book after `CancelAll(Day)` and survive into the next business day | Integration |
| AC-EOD-05 | All resting GTD orders whose expiry date is on or before the cut date are cancelled by the `CancelAll(Day)` command | Integration |
| AC-EOD-05a | Session layer delivers `ExecutionReport` (35=8, `ExecType=4 Cancelled`, `OrdStatus=4 Cancelled`) to connected participant sessions for each order cancelled by `CancelAll(Day)`; `Text="Day order cancelled at EOD"` for Day-TIF orders; `Text="GTD order cancelled at EOD"` for past-expiry GTD orders cancelled by the sweep; participants not connected at cut time receive the `ExecutionReport` via gap-fill on reconnect | Integration |
| AC-EOD-28 | Day-TIF stop order in `RESTING` (`PENDING_TRIGGER`) state at EOD cut time is cancelled by `CancelAll(Day)`; participant receives `ExecutionReport` (35=8, `ExecType=4 Cancelled`, `Text="Day stop order cancelled at EOD"`); stop is removed from the StopList | Integration |
| AC-EOD-29 | `TRIGGERED_PENDING` Day stop at EOD cut time: the stop's synthetic command sequence number is lower than `CancelAll(Day)`'s sequence number; the resulting book order (market or limit) is cancelled by `CancelAll(Day)`; participant receives `ExecutionReport` (`ExecType=4 Cancelled`) for the triggered order; no duplicate cancellation events are produced | Integration |
| AC-EOD-26 | `gtc-carry-over=true`: GTC orders failing PRE_OPEN price band re-validation are cancelled with `ExecType=Expired` before Logon is admitted | Integration |
| AC-EOD-27 | `gtc-carry-over=true`: GTC orders passing all PRE_OPEN re-validation checks remain resting with their original time priority | Integration |
| AC-EOD-06 | Settlement file contains one row per `(accountId, instrumentId)` pair with a non-zero fill count; rows with zero activity are omitted | Integration |
| AC-EOD-07 | Settlement file `longQty` and `shortQty` match the sum of fill quantities from the event log for the business day, after applying all busts and corrections up to the `EOD_CUT` position | Integration |
| AC-EOD-08 | A bust event recorded before the settlement file is written reduces the `longQty` or `shortQty` in the settlement output; the busted fill is not counted | Integration |
| AC-EOD-09 | A bust event recorded after the settlement file is written produces a separate correction record file; the original settlement file is not modified | Integration |
| AC-EOD-10 | Correction record file contains `requiresManualHandling=true`, original settlement values, corrected values, operator identity, and correction timestamp | Integration |
| AC-EOD-11 | Settlement file is written atomically (temporary file then rename); a partially written file is never observed at the final path | Integration + System[^eod11] |
| AC-EOD-12 | Settlement file format defaults to CSV; all required columns are present with correct values | Integration |
| AC-EOD-13 | Custom settlement format registered via `market.eod.settlement-format`: settlement file is written in the custom format, not CSV | Integration |
| AC-EOD-14 | `DailyVolumeStore` reset occurs at `market.eod.reset-time` independent of settlement pipeline completion; risk counters are zero immediately after reset | Integration |
| AC-EOD-15 | EOD processor crash after `EOD_CUT` injection but before settlement file write: on restart, processor resumes from watermark, re-accumulates correctly, and produces the settlement file without duplicating events before the watermark (T-0599: from the day-end records; no watermark; `SettlementFromTheOutputIT`) | Integration |
| AC-EOD-16 | 24/7 instrument (never transitions to `CLOSED`): administrative-cut mode produces a complete settlement file covering fills up to the cut position; continuous trading resumes without interruption | Integration |
| AC-EOD-17 | Continuous (rolling) settlement mode: fill with settlement lag T+2 appears in the settlement file two business days after execution, not on the execution day | Integration |
| AC-EOD-18 | Continuous mode: a fill whose settlement date falls on a configured holiday is deferred to the next configured business day | Integration |
| AC-EOD-19 | Two instruments with different `settlement-lag-days` in the same shard: their fills appear in different daily settlement files corresponding to their respective settlement dates | Integration |
| AC-EOD-20 | Settlement position is computed from the event log independently of the session-layer `PositionStore`; a prior administrative `PositionStore` reset does not affect settlement output | Integration |
| AC-EOD-21 | `market-eod` module has no compile-time dependency on `market-session`, `market-matching`, `market-sequencer`, or `market-transport` | Code review |
| AC-EOD-22 | EOD run does not block or slow the matching thread; matching throughput is unaffected during an active settlement computation | Integration |
| AC-EOD-23 | `eod.settlement.file.written` log event emitted with correct file path and row count on successful completion | Integration |
| AC-EOD-24 | `eod.run.failed` log event emitted on pipeline failure; prior settlement file (if any) is not modified | Integration |
| AC-EOD-24b | On I/O error during settlement file write, `eod.run.failed` is emitted and no partial file is observable at the final settlement path (the temp-then-rename pattern ensures partial writes remain at the temp location and are discarded on the next attempt) | Integration |
| AC-EOD-25 | System restart during EOD run: `CancelAll(Day)` already applied; re-injection on restart is a no-op for the matching layer (no duplicate cancellations) | Integration |

[^eod11]: System: `EndOfDaySystemTest.settlementFileWrittenAtomicRename` —
    drives the live `EodController` bean from a fully wired Topology A Spring
    context, asserts the settlement file appears at the configured output
    directory and the temp file is gone after the atomic rename. The
    `EodEventSource` is currently a no-op stub in `EodConfiguration`, so the
    written file contains zero records; the test exercises the in-process
    pipeline up to and including `Files.move(... ATOMIC_MOVE)`.

## Phase 6.2 deferral — remaining EOD system tests

The following Phase 6.2 system tests from the test-coverage plan are
**deferred** because the production wiring they would exercise is missing:

- `eodCutDayOrdersCancelledGtcSurvive` — `EodController.runAdminCut` does not
  call any matching-layer `CancelAll(Day)` path.
  [`EodController.runNextDayInit`](../../../../market-eod/src/main/java/com/soliscode/market/eod/EodController.java)
  is documented as "implemented by market-app's EodResetScheduler", and no
  such scheduler exists in `market-app`.
- `closingPriceStoreUpdated` — `ClosingPriceStore` is updated only by
  `AuctionManager.runAuction(..., isClosingAuction=true)` (Feature 016), and
  there is no production driver that emits a closing-auction state transition
  via `InstrumentProcessor.handleStateTransition` (see the Feature 016
  Phase 6.1 deferral note for details). The EOD pipeline does not write
  closing prices.
- `dailyVolumeStoreResetAtResetTime` — `DailyVolumeStore` lives in
  `market-session` but is not wired into any EOD-driven path. There is no
  Spring bean / scheduler in `market-app` that calls `DailyVolumeStore.reset`
  on a schedule keyed off `market.eod.reset-time`.
- `correctionRecordPostSnapshotBust` — depends on Phase 7.2
  (post-snapshot bust/correction record file generation) which has not yet
  shipped.

The Topology A `EodConfiguration` provided a no-op `EodEventSource` and a
no-op `SequencerInjectionPort`, so even the parts of the pipeline that DID
exist (`EodProcessor.run` accumulation loop) could not consume real fills. (Since T-0246
the source is real, and T-0247 removed the injection port: the `EOD_CUT` goes through the
command path; since T-0523 it is `CLOSE_DAY`, which also cancels the Day orders.)
When the topology-A in-process EOD event source and the day-order cancel
fan-out land, the deferred tests should be added.

---

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.eod.trigger` | `SCHEDULE`, `MANUAL`, `ADMIN_CUT` | `SCHEDULE` | What starts the end-of-day run (Rule EOD-1a). `SCHEDULE`: every instrument's trading day has ended. `MANUAL`: only the admin command. `ADMIN_CUT`: the administrative cut at `market.eod.admin-cut-time`, while trading goes on (T-0248). The admin command works with every value. (T-0238) |
| `market.eod.state-dir` | — | — | **Retired by T-0523** (ADR 061): setting it stops the venue at start-up, naming it. The last date closed is in each matching shard's state; `end-of-day.last` is gone. (Added by T-0238.) |
| `market.eod.close-timeout` | duration | `30s` | How long an end-of-day run waits for every shard's `DAY_CLOSED` before it answers `WAITING` (Rule EOD-1a; T-0523). |
| `market.eod.trigger-mode` | — | — | **Retired by T-0248** (never read): setting it stops the venue at start-up. Use `market.eod.trigger`. |
| `market.eod.admin-cut-time` | `HH:mm`, in the venue's time zone | required with `trigger=ADMIN_CUT` | The time of the administrative cut on each trading day (Rule EOD-1a; T-0248). Ignored with another trigger. |
| `market.eod.admin-cut-check-interval-ms` | integer | `60000` | How often the venue checks whether an administrative cut is due (T-0248). |
| `market.eod.reset-time` | — | — | **Retired by T-0248** (never read): setting it stops the venue at start-up. The daily volume counters are reset at each shard's close (Rule EOD-8; by the end-of-day run before T-0523). |
| `market.eod.settlement-mode` | `EOD_BATCH`, `CONTINUOUS` | `EOD_BATCH` | Settlement mode (Rules EOD-1a, EOD-5). May be overridden per instrument via `market.instruments[*].eod.settlement-mode`. Any other value stops the venue at start-up. (T-0253: read) |
| `market.eod.settlement-format` | `CSV`, or custom identifier | `CSV` | Settlement file format. Custom formats registered by providing a pluggable format implementation. |
| `market.eod.output-dir` | filesystem path | required | Directory to which settlement files are written. Must be writable by the EOD process. |
| `market.eod.correction-output-dir` | filesystem path | same as `output-dir` | Directory to which post-snapshot bust/correction records are written. Defaults to the same directory as settlement files. |
| `market.instruments[*].eod.settlement-mode` | `EOD_BATCH`, `CONTINUOUS` | inherits global `settlement-mode` | Per-instrument settlement mode override. (T-0253: read) |
| `market.instruments[*].eod.settlement-lag-days` | integer >= 0 | `2` | Number of business days (trading days of the venue's calendar) from trade date to settlement date (T+N). Used for the settlement date of the end-of-day file's rows and for the day a fill matures in continuous settlement. (T-0246) |
| `market.eod.continuous-settlement-enabled`, `market.eod.continuous-settlement-interval-ms` | — | — | **Retired by T-0253**: setting either stops the venue at start-up. A `CONTINUOUS` instrument's fills are in the end-of-day file of the date they mature (Rule EOD-1a). |
| `market.trading-calendar.*` | see Feature 016 Rule PH-14 | Monday to Friday, no closed dates | The venue's trading calendar is the business calendar for settlement dates: a settlement date that falls on a day that does not trade is moved to the next trading day (T-0240, ADR-040). The key `market.eod.business-calendar`, which this table used to list, was never read and does not exist. |
| `market.sessions.gtc-carry-over` | boolean | `true` | When `true` (default), GTC orders survive the business-day boundary; PRE_OPEN re-validation is applied at next-day open. When `false`, GTC orders are cancelled at EOD cut alongside Day orders (GTC = Day). The `true` default matches FIX 4.4 GTC semantics and industry convention (NYSE/Nasdaq/LSE). Must be consistent with the TradingScheduler configuration and `cancel-on-disconnect` settings. See [ADR-019](../../system/decisions/019-gtc-carry-over-default.md). |

---

## Edge Cases

- **Bust arriving before the settlement file is written:** The EOD processor reads the event log sequentially. If a `BustTrade` event for a same-day fill is encountered before the `EOD_CUT` position is reached and before the settlement file is written, the bust is applied to the running computation (Rule EOD-9). The fill's contribution is removed from `longQty` or `shortQty`. The settlement output reflects the net position after the bust.

- **Bust arriving after the settlement file is written:** The settlement file is immutable once written. The EOD processor detects that the settlement file exists (before T-0599 also that its watermark was past the `EOD_CUT` position). It writes a separate correction record flagged for manual handling (Rule EOD-9). The original file is not modified. The clearing counterparty must be notified via the operator's out-of-band correction process.

- **24/7 market with no `CLOSED` transition:** The instrument never transitions to `CLOSED`. The administrative-cut trigger (`market.eod.trigger-mode=ADMIN_CUT`; as implemented, T-0248: `market.eod.trigger=ADMIN_CUT` with `market.eod.admin-cut-time`) must be used. At the configured cut time, the `CancelAll(Day)` and `EOD_CUT` marker commands are injected; the instrument remains in `CONTINUOUS` throughout. The EOD processor computes settlement from the event log up to the `EOD_CUT` position while the matching engine continues processing subsequent commands (Rule EOD-1).

- **Multiple instruments with different settlement dates (T+N):** Different settlement lag values produce different settlement value dates per instrument. In continuous mode, fills mature on different calendar days. The EOD processor groups fills by settlement date and produces settlement file content for each settlement date encountered. The settlement date column distinguishes rows belonging to different value dates within the same run (Rule EOD-13).

- **EOD triggered during system restart/recovery:** If the system was restarted mid-EOD run, the EOD processor finds the date's events again from its day-end records (T-0599; before, it resumed from its durable watermark). The `EOD_CUT` marker is already in the log. The processor re-scans from the watermark to the `EOD_CUT` position, re-accumulates without re-processing events before the watermark, and completes the settlement file (Rule EOD-14). The atomic rename prevents partial files from being observed at the final path.

- **Clock skew at cut time:** The `EOD_CUT` marker carries the nanosecond wall-clock time at which the marker was generated. If clock skew exists between the EOD controller and the sequencer, the marker's `cutTimestamp` reflects the EOD controller's clock. This timestamp is informational; the definitive boundary is the log position of the `EOD_CUT` marker, not the timestamp value. Log position is immune to clock skew.

- **Empty business day (no fills executed):** The settlement file is still produced but contains no data rows. An INFO log event records zero fills processed. This is a valid outcome for instruments with no trading activity. The empty business day marker file is written per-shard (not per-instrument). A shard with no trades produces a single empty-day marker file. Instruments within a shard do not produce individual empty-day files.

- **Shard contains instruments with mixed trigger modes:** Not supported. All instruments in a shard share the same `EOD_CUT` marker. Per-instrument trigger-mode differences are resolved by assigning instruments with different trigger requirements to different shards (via the instrument-to-shard assignment in config).

- **Settlement file already exists at the target path (re-run scenario):** The EOD processor logs a WARN and does not overwrite the file. The operator must manually remove or rename the existing file before triggering a re-run. This prevents silent overwriting of a settlement file that may already have been delivered to the clearing counterparty.

- **Continuous mode: fill maturity date falls on a non-business day:** The settlement date is the next trading day of the venue's trading calendar (`market.trading-calendar.*`). With no calendar configured, Monday to Friday are business days.

---

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [016 — Market Phases and Auctions](../016-market-phases-auctions/requirements.md) | Scheduled-close trigger relies on the `POST_CLOSE → CLOSED` transition (Rule PH-8); `CancelAll(Day)` at cut is consistent with Rule PH-8's order cancellation at end of POST_CLOSE. **Closing price publication** (official closing price derived from the closing auction uncrossing price, daily OHLCV statistics, VWAP) is a Feature 016 / market data layer responsibility and is not in scope for the EOD module. |
| [018 — Pre-Trade Risk Limits](../018-pre-trade-risk-limits/requirements.md) | `DailyVolumeStore` reset at `market.eod.reset-time` supersedes or complements the market-open reset in Rule DV-2; Rule RL-ADMIN-2 and RL-ADMIN-3 are available for post-settlement position and volume adjustments |
| [022 — Trade Bust / Correction](../022-trade-bust-correction/requirements.md) | Bust and correction events in the event log must be folded into settlement computation (pre-snapshot) or produce manual correction records (post-snapshot); synchronization point between EOD and bust processor defined in Rule EOD-9 |
| [028 — Order Audit Trail](../028-order-audit-trail/requirements.md) | The audit store is an alternative source of fill and bust/correction records when the event log is not directly accessible to the EOD processor; the `AuditEventConsumer` watermark and idempotent upsert model apply |
| [010 — Sequencer](../../system/decisions/010-sequencer.md) | The sequencer is the sole writer of the durable command log; the EOD controller injects `EOD_CUT` and `CancelAll(Day)` commands via the sequencer's command injection API, not by writing directly to the log |
| [005 — Persistence and Recovery](../../system/decisions/005-persistence-recovery.md) | The event log (owned by the matching layer) is the primary source of fill events for EOD computation in Topology B/C; the EOD processor tails the event log via the standard log tailer interface |
| [021 — Operator Admin API](../021-operator-admin-api/requirements.md) | The administrative-cut trigger may also be invoked manually via the operator admin API (in addition to the scheduled wall-clock trigger); the admin API routes the cut command to the EOD controller |

> **Test profile note (gtc-carry-over default flip):** Existing F-029 system tests (and any downstream test that asserts the canonical GTC-cancelled-at-EOD behaviour) were authored against the prior `false` default. Those tests must override the configuration to `gtc-carry-over: false` in their test profile to remain valid. Tests asserting the new canonical "GTC survives EOD" behaviour (AC-EOD-04c) run under the default and require no override. This is implementation work, flagged here so it is not lost during the doc-to-code stage.

## Change Log

| Date | Change | Driver |
|------|--------|--------|
| 2026-05-04 | Flipped `market.sessions.gtc-carry-over` default from `false` to `true`; updated Rule EOD-3 scope table and Configuration table accordingly; added FIX-spec / industry-convention rationale and ADR-019 cross-reference; added test-profile note flagging that pre-existing system tests need an explicit `gtc-carry-over: false` override. | T-0025 (F-035 design review T1-4) |
| 2026-10-12 | Settlement dates use the venue's trading calendar; `market.eod.business-calendar` (never implemented) removed from the configuration table. Before, weekends were skipped and no holiday could be configured. Unit: `BusinessCalendarTest`, `ContinuousSettlementJobTest.should_deferFill_pastAHolidayOfTheTradingCalendar` (AC-EOD-18) | T-0240 (ADR-040) |
| 2026-10-12 | Rule EOD-1a (new): the end-of-day run and its triggers as implemented. One run per business date (Day-order cancel, settlement cut, volume reset, `PRE_OPEN`), started by the schedule, by an operator (`POST /admin/end-of-day`, admin command `END_OF_DAY`) or at start-up for a missed day; a durable record of the last completed date. Before, nothing started end of day in a running venue. States what of Rules EOD-1/2/4–6/11/14/16 is not implemented. Configuration: `market.eod.trigger`, `market.eod.state-dir`. Unit: `EndOfDayRunTest`, `EndOfDayLedgerTest`, `EndOfDayAdminTransportTest`, `CancelAllDayScopeTest`, `AdminCommandRouterTest`, `AdminRestControllerTest`. System: `EndOfDayTriggerSystemTest`, `PersistenceRestartSystemTest.endOfDay_runsOncePerBusinessDate_…` | T-0238 (ADR-040) |
| 2026-10-13 | T-0246: the settlement file has content. Rule EOD-1a: the settlement cut as implemented (fills, busts and corrections read from the matching event log with persistence, from the matching event stream without; each joined with its order's account, instrument and side; a date's events delimited by recorded cuts, so that a run started again writes the same file; settlement date by instrument lag in trading days). The "not implemented" note on the file's content is removed. `market.instruments[*].eod.settlement-lag-days` is read; continuous settlement runs only where enabled and includes a fill on the day it matures only. System: `SettlementSystemTest`, `PersistenceRestartSystemTest.settlementReadsTheEventLogAndARunStartedAgainAfterARestartWritesTheSameFile`, `PersistenceRestartSystemTest.continuousSettlement_maturesAFillOnItsSettlementDate_pastADayTheVenueIsClosed`. |
| 2026-10-14 | T-0254: Rule EOD-1a, catching up. Start-up and the schedule's trigger run every missed trading day, oldest first, each with its own cut and file; a failing day stops the catch-up; the timed task says whether the venue is behind. Unit: `EndOfDayRunTest`. System: `PersistenceRestartSystemTest.aVenueStartedDaysLaterCatchesUpEachMissedDayInOrderEachWithItsOwnFile` |
| 2026-10-14 | T-0253: settlement modes. `market.eod.settlement-mode` and `market.instruments[*].eod.settlement-mode` are read; an `EOD_BATCH` instrument's fills are in the file of the date they traded, a `CONTINUOUS` instrument's in the file of the date they mature (user decision: one file per date, Rule EOD-13); no fill is in two files or none. The continuous settlement scan and its file and keys are retired. Unit: `EodProcessorSettlementModeTest`, `PropertiesBindingTest`, `MarketConfigValidatorTest`. System: `PersistenceRestartSystemTest.mixedSettlementModesEachFillIsSettledOnceInItsModesFile` |
| 2026-10-16 | T-0250: Rule EOD-1a. An instrument held halted or suspended at its post-close end counts as closed for the schedule's trigger (its Day orders are cancelled, its day has ended) and stays halted; the run's move to `PRE_OPEN` leaves it halted, and so does the end-of-day reset. Before, a halted instrument never reported `CLOSED`, so the venue's end of day did not run by the schedule, and the reset lifted the halt. Unit: `EndOfDayRunTest`, `TradingSchedulerCalendarTest`, `ArtioOutboundEventPollerGtdExpiryTest`. System: `HaltAcrossTheScheduleSystemTest`. |
| 2026-10-14 | T-0256: Rule EOD-1a, continuous trading. A continuous instrument has no trading day that ends: the schedule's and the start-up triggers wait on the daily instruments only, and a venue that is all continuous has an end of day by operator only, for the venue-zone calendar date by default. A run moves no continuous instrument. Unit: `ContinuousTradingModeTest`. System: `ContinuousTradingModeSystemTest`. |
| 2026-10-13 | T-0252: the settlement file is named `settlement_{businessDate}_{shardId}.csv` and ends with the trailer of Rule EOD-6 (`TRAILER,RecordCount=N,ControlSum=S`); the continuous settlement file has the trailer too. Files under the earlier name `settlement-{businessDate}.csv` are ignored (user decision). Rule EOD-1a no longer lists the trailer and the name as differences. Unit: `CsvSettlementFormatTest`, `EodProcessorCutTest`; system: `SettlementSystemTest`, `EndOfDayTriggerSystemTest`, `PersistenceRestartSystemTest`. |
| 2026-10-22 | T-0247 (user decision: keep the marker, through the command path). The end-of-day run sends `CANCEL_ALL_DAY` then `EOD_CUT` (business date in `price`) through the matching command path; the matching layer emits one `EventType.EOD_CUT` event per shard, not again on replay; settlement ends a date at its first marker after the previous cut (the last shard's, with several), waiting for it up to 30 s. Rule EOD-1a's "not implemented" note on the marker is removed; Rules EOD-2, EOD-11 and EOD-14 say how it is implemented and recovered. `SequencerInjectionPort`, `InjectionResult` and `EodController.recoverOnStartup` are removed. Unit: `EodCutMarkerTest`, `EodCutSettlementTest`, `EodControllerTest`, `EndOfDayRunTest`, `ArtioOutboundEventPollerGtdExpiryTest`. |
| 2026-10-22 | T-0248 (user decisions: the venue's own timer; `reset-time` removed). `market.eod.trigger: ADMIN_CUT` with `market.eod.admin-cut-time`: the end-of-day run starts at the cut on each trading day, in the venue's zone on the venue clock, while trading continues; missed cuts are caught up once per business date; the timed task gives the next cut. `SchedulingConfiguration.checkEodAdminCut` drives it. `market.eod.trigger-mode` and `market.eod.reset-time` are retired (they stop the venue at start-up). Rule EOD-1a's "not implemented" note on the administrative cut is removed; Rules EOD-1, EOD-8 and the configuration table say how it works. Unit: `EndOfDayAdminCutTest`, `MarketConfigValidatorTest`. System: `ContinuousTradingModeSystemTest`. |
| 2026-12-06 | T-0523 (ADR 061, ADR 054 step 5's first half; user decision: settlement owns its catch-up). End of day is one venue command, `CLOSE_DAY(D)` (command type 9), for every matching shard; each shard keeps the last date it closed and answers `DAY_CLOSED` (event type 7) with outcome closed, already or started; a shard behind closes every date up to `D` in one record and cancels its Day orders once. `EOD_CUT` (command and event), the run's venue-wide `CANCEL_ALL_DAY`, `EndOfDayLedger`, `end-of-day.last` and `market.eod.state-dir` are gone; `market.eod.close-timeout` (30 s) is new. The run answers `COMPLETED`, `ALREADY_COMPLETED`, `STARTED`, `WAITING` (HTTP 202) or `FAILED`; settlement settles each date up to the latest every shard has closed that has no file, from the shards' first settled date, and the files are settlement's record. Daily volumes are reset at each shard's close, from its record, and nowhere else. Rules EOD-1a, EOD-2, EOD-3, EOD-8, EOD-11, EOD-14 and EOD-16 and the configuration table say how. Unit: `CloseDayTest`, `VenueCommandServiceTest`, `VenueCommandClusterTest`, `VenueCommandsTest`, `VenueCommandSenderTest`, `EndOfDayRunTest`, `EodCutSettlementTest`, `MarketConfigValidatorTest`, `ArtioOutboundEventPollerOfflineTest`. System: `PersistenceRestartSystemTest`, `EodResetSystemTest`, `TopologyCEodResetSystemTest`. |
| 2026-12-06 | T-0599 (ADR 062, ADR 054 step 5's second half). Settlement reads every shard's output between two closes: on a matching cluster one source for each shard, read from a member's recording of its output from the first record, each fill with the account, instrument and side the engine wrote into it. Each source's dates are found from its own day-end records; nothing is saved but the files (`watermark_<D>_<shard>.txt` and `floor_<shard>.txt` are gone). An RFQ marker ends the dates after the marker before it. RFQ legs of 0.1.28 are left out by their schema version. Settlement files are allowed with several gateways (gateway 1 writes them). `market.eod.replay-endpoint`, `archive-response-endpoint` and `egress-endpoint` are new. |
