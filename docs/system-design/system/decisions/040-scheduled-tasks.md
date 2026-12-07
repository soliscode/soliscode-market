# ADR 040 — Scheduled tasks: component-owned timers under common rules, a trading calendar, and an operator-triggerable end of day

> **Changed by [ADR 061](061-venue-commands-and-close-day.md) (T-0523, the first half of [ADR 054](054-shard-log-only-truth.md)'s step 5; built 2026-12-06).** End of day is one command for every shard, `CLOSE_DAY`, and no process saves a business date: the end of day's catch-up is guarded by the shards' dates (each shard keeps the last date it closed and refuses to close it again), not by a ledger, and settlement settles every date that every shard has closed and that has no file. The calendar, the triggers and the run stay in the session process, as below.

**Status:** Accepted (2026-10-11) — decided by the user on #239. Implemented in part: the
trading calendar from the config files (#240) and the misfire policies, the session-layer close
expiry and task visibility (#242) and end of day (#238) are done; the database calendar (#241)
is not. See "Implementation". Amends the end-of-day trigger in
Feature 029 and the schedule description in `architecture.md` §4.

## Context

The venue does timed work in four ways, each owned by the component that needs it:

| Mechanism | What it runs | Where |
|-----------|--------------|-------|
| `TradingScheduler` (one single-thread executor) | Per-instrument schedule boundaries: open, opening uncross, pre-close, closing uncross, post-close end, intraday auctions | `market-app`, profile `admin-active` |
| Dedicated monitor threads | Good-till-date expiry (`GtdExpiryMonitor`), RFQ quote windows and per-quote expiry | `market-session`, `market-rfq` |
| Deadlines carried in commands | Auction uncross deadline and freeze windows, computed by the scheduler and checked by the matching thread when a command arrives | `market-matching` |
| Spring `@Scheduled` polls | Continuous settlement scan, end-of-day check, once a real minute | `market-app`, profile `session-active` |

Two things already hold everywhere. A timer never changes the book itself: it sends a command
through the normal inbound path, so the matching thread stays single-threaded per instrument
and timed actions are in the command log. And business timers read the venue clock
(`VenueClock`, T-0218).

What does not hold:

- **End of day has no trigger.** `TradingScheduler.runEndOfDayReset()` and
  `EodController.runScheduledClose` / `runAdminCut` are called only by tests. The
  `@Scheduled` end-of-day check writes a log line. On a venue left running across a close,
  Day orders stay in the book, daily volume limits are never reset and no settlement file is
  written (#238).
- **There is no trading calendar.** Boundaries fire every day at their local time, weekends
  and holidays included. `market-eod` has its own `BusinessCalendar` (weekends, plus a holiday
  set that nothing fills) used only for settlement dates. "The next open" in the
  good-till-date close rule (F-004 Rule TIF-2, T-0236) is the next day's open time.
- **What happens to a missed timer is decided case by case.** A schedule boundary that passed
  while the venue was down, or that the clock was moved past, is skipped. Overdue
  good-till-date orders are caught up (T-0236). End of day has no rule. None of this is
  written down as policy.
- **A timed action can be wired to a process that does not own the state.** The
  good-till-date close expiry of T-0236 is called by `TradingScheduler` (`admin-active`), but
  the expiry monitor it calls lives in `session-active`. Where those are separate processes
  the call finds no monitor and the close expiry does not happen.

## Decision

1. **Timers stay with the component that owns them.** There is no central timer service and
   time is not sequenced through the command log. The four mechanisms above remain. What
   changes is that they follow the common rules of point 2, consult one trading calendar
   (point 4) and that end of day gets a trigger (point 5).
   - *Rejected for now:* **sequenced time** — timer events or clock ticks written to the
     command log, with the matching layer firing deadlines from logged time only (the Aeron
     Cluster / LMAX pattern). It is the only option that makes timed behaviour deterministic
     under replay and identical on a standby, and the architecture's use of the command log as
     the source of truth points that way. It is also the largest change: a new command type,
     the matching layer must stop reading the wall clock (it reads `System.nanoTime()` for the
     auction freeze windows today), and every timer moves. Re-open it when one of these
     happens: (a) a standby or a replay is shown to reach a different state from the primary
     because of a timed action; (b) hot-standby matching (ADR-026/028) needs timers to fire on
     the standby without a session layer; (c) a regulator or an incident review requires the
     exact firing time of a timed action to be reproducible from the log.
   - *Rejected:* **one timer service** holding every timed task. It would give one
     implementation of clock-adjust and catch-up logic and one place to see what is armed,
     but it is a refactor of working code for consistency alone, and it adds a component that
     must fail over with the session layer. The rules of point 2 get most of the consistency.

2. **Every timed task follows the same rules.**
   1. *It acts by sending a command* through the normal inbound path (matching transport,
      admin broadcast, sequencer injection). It never touches a book, a store or a session
      directly from the timer thread.
   2. *The command is idempotent*, or carries what makes it so (a business date, an order id,
      a target state). Firing it twice is harmless.
   3. *It is fired in the process that owns the state it needs.* A task that needs the
      session layer's state runs in the session layer, driven if necessary by an event that
      reaches it (a `PHASE_CHANGE`), not by a call from another role's timer.
   4. *A business timer waits in venue time* and takes clock adjustments into account
      (`toRealNanos` / `realNanosUntil`, re-arming on `onAdjust`, or re-reading the clock at
      least every 250 ms). FIX session timers, leases, I/O timeouts and rate-limit windows
      stay on real time (T-0218).
   5. *It consults the trading calendar* (point 4) if it is tied to a trading day.
   6. *It has a stated misfire policy* (point 3).
   7. *It can be seen*: the next time it will fire and the outcome of the last firing are
      exposed (metric or actuator), so that "nothing triggers it" is visible without reading
      the code.

3. **Each task has one of three misfire policies**, applied when the venue starts, and when
   the venue clock is moved, after the time the task was due:

   | Policy | Meaning |
   |--------|---------|
   | **Catch up** | The action is still wanted, however late. Fire it once, now. |
   | **Reconcile** | The individual action is not replayed. The task brings its subject to the state the schedule gives for the present moment. |
   | **Skip** | The action is not wanted late. Arm it for its next occurrence. |

   | Task | Policy | What that means |
   |------|--------|-----------------|
   | Schedule boundaries (trading states) | Reconcile at start-up; Skip when the clock is moved | At start-up each instrument is put into the state its schedule and the calendar give for now (for example `CLOSED` after the post-close end, or on a non-trading day). An auction whose time has passed is not run late; entering a matching state over a crossed book is handled by ADR-039. A clock adjustment keeps today's behaviour: boundaries moved past are not fired. |
   | Good-till-date expiry at the order's own time | Catch up | As now: overdue orders are expired at recovery, before logons (F-009 Rule P-20). |
   | Good-till-date expiry at the close | Catch up | If the instrument is found past its close at start-up, the close expiry runs then. |
   | End of day (close, settlement) | Catch up, once per business date | At start-up (and by the schedule's trigger) one `CLOSE_DAY` is sent for the latest trading day whose end-of-day time has passed; a shard that missed several dates closes them all in one record, and settlement then settles every date that every shard has closed and that has no settlement file, oldest first; the first takes the events since the last cut (T-0254, T-0523). Guarded by the shards' dates (ADR 061), so a restart on the same day closes nothing again: every shard answers already. Daily volumes are reset at each shard's close, not by the run. Its timed task says whether it is behind. |
   | Auction uncross deadline and freeze windows | Skip | They belong to an auction call; a call that was not opened has no deadline. |
   | Settlement scan and other polls | Catch up | A poll does its work whenever it next wakes. |
   | RFQ quote windows and quote expiry | Unchanged | Not in the scope of this ADR. |

   An instrument in continuous mode (T-0256, Feature 016 Rule PH-15) has none of the
   schedule's tasks: no boundary is armed, nothing is reconciled to a schedule (it is put in
   `CONTINUOUS` at start), no close expires its good-till-date orders, and it takes no part
   in the end of day's schedule and start-up triggers. Its good-till-date expiry at the
   order's own time is as above.

4. **There is one trading calendar.**
   - **What it says.** For a date in the venue's time zone: is it a trading day, and if so,
     does it open and close at its usual times. It is built from a weekly pattern (default
     Monday to Friday), a list of closed dates, and a list of **special sessions**: a date
     with the time the market opens that day, the time it closes, or both, each earlier or
     later than usual. From that: the next and the previous trading day, the next open of an
     instrument, and an instrument's schedule for a given date. It is venue-wide.
     Per-instrument-group calendars are not in this decision; the model leaves room for them
     (a calendar can later be named by an instrument group).
   - **A special close** names one time, the close: the moment of the closing uncross. Each
     instrument keeps its own lead and tail around it: its pre-close starts as long before the
     special close as it normally starts before the instrument's own close, and its post-close
     ends as long after. So one entry ("24 December closes at 13:00") moves every instrument,
     and instruments with different auction lengths keep them.
   - **A special open** names one time, the open: the moment continuous trading starts. Each
     instrument's opening-side boundaries (pre-open, the opening auction call and its uncross)
     move by the same amount as its open, so the opening auction keeps its length. One entry
     ("2 January opens at 11:00") moves every instrument.
   - **Either way:** intraday auctions that would fall before the day's open or at or after
     its pre-close are not held. On any date every instrument's open must be earlier than its
     pre-close; an entry that breaks this is refused. Everything tied to the open or the close
     follows without its own rule: the auctions and their uncross deadlines, "the next open"
     in the good-till-date close rule, the good-till-date expiry at the close, and the
     end-of-day trigger.
   - **Who uses it.** The trading scheduler (no boundaries on a non-trading day, instruments
     stay `CLOSED`; the boundaries of a day with a special session are armed at their
     moved times), the pre-trade "market open" check through the states the scheduler sets,
     "the next open" in the good-till-date close rule and in the `max-gtd-days` limit if that
     is later counted in trading days, the end-of-day trigger (trading days only), and
     settlement dates. `market-eod`'s `BusinessCalendar` is replaced by it: a venue has one
     answer to "is this a business day", with the settlement lag still counted on top.
   - **Where it lives.** A `TradingCalendar` interface in `market-api`, an in-memory
     implementation in `market-refdata`, wired by `market-app`, like the other reference data.
   - **Where it is loaded from** follows `market.config.source`, as instruments, groups and
     membership do:
     - `YAML`: from the config files (`market.trading-calendar.*`: weekly pattern, closed
       dates, special sessions). Fixed for the life of the process; a change needs a restart.
     - `JDBC`: from the database (new Flyway tables). It **can be changed without a
       restart**: an operator changes it through the admin API, the change is published on
       the admin broadcast channel, every process applies it from there, the primary writes
       it through to the database, and the scheduler re-arms. This is the path instrument
       groups and membership already use (`CommandLog…Service`, `…BroadcastTailer`,
       `…JdbcDualWriter`); the calendar adds nothing new to it.
     - *Rejected:* picking up rows edited directly in the database (polling, or a notify
       channel). Every process would have to poll, they would see the change at different
       moments, and the change would not be in the admin audit trail. A direct edit takes
       effect at the next restart.
   - **Which changes are allowed.**
     - *Closed dates and the weekly pattern:* for dates after today in the venue's time zone.
       A change to today or to the past is refused: closing the market during a trading day
       is what the halt and market-close admin commands are for, and past dates are history
       that settlement has used.
     - *A special session:* for dates after today, and **for today** while the side being
       changed has not started. Today's close may be set, moved or removed as long as no
       instrument has reached its pre-close, under either the close in force or the new one.
       Today's open may be set, moved or removed as long as no instrument has reached its
       first opening-side boundary, under either the open in force or the new one. A venue
       that has to open late or trade longer after an outage, or stop early, decides that on
       the day. Once an auction call on that side has begun, the time is not moved; from then
       on it is the halt and market-state commands again.
     - Every change is an audited admin command.

5. **End of day is one idempotent command with two triggers.**
   - **The command** runs end of day for a business date: cancel Day orders, cut, settle,
     reset the daily counters, and prepare the next trading day. It is guarded by the business
     date: a second run for a date already completed does nothing and says so.
   - **Triggered by the schedule by default**: on a trading day, after the last instrument's
     post-close end. `market.eod.trigger = SCHEDULE | MANUAL` turns that off for venues that
     want an operator or an outside scheduler (cron, the orchestrator) to start it.
   - **Triggered by an operator at any time** through the admin API, with the audit record the
     other admin commands have. The same call is what an outside scheduler uses.
   - Where instruments close at different times, Day orders of an instrument are cancelled
     when that instrument closes; the cut and settlement wait for the last one.
   - *As implemented (#238):* the run lives in the session layer's process (`EndOfDayRun`); the
     schedule's trigger is the instruments' `PHASE_CHANGE` to `CLOSED`, by rule 2.3. The
     business-date guard is a small durable record of the last completed date, not a marker in
     the command log. Feature 029 Rule EOD-1a has the detail. T-0247: the run also marks the
     date's end in the command log and the event stream (`EOD_CUT`, sent after the Day-order
     cancel through the matching command path), and settlement reads up to that marker; the
     guard is still the record, and a run started again sends the marker again (Feature 029
     Rules EOD-2, EOD-11, EOD-14).
     T-0523 (ADR 061): the record and the marker are gone. The run sends one `CLOSE_DAY` to
     every shard, each shard keeps the last date it closed and answers `DAY_CLOSED`, and the
     guard is the shards' dates.
   - *Rejected:* an outside scheduler as the only trigger. The venue would not complete its
     own trading day without another system being up.

## Consequences

- The scheduler, the expiry monitor and end of day change behaviour at start-up: a venue
  started on a holiday, or after its close, comes up `CLOSED` instead of in the state it was
  configured to start in, and a venue restarted after missing an end of day runs it. System
  tests that start a venue and trade at once run on the fixed test clock (a Monday mid-session
  in UTC), which stays a trading day; tests that need a non-trading day set one.
- Timed behaviour is still not reproducible from the command log alone: the commands are
  logged, the decision to send them is not. A replay does not re-fire timers; it replays the
  commands they sent. This is the price of not adopting sequenced time.
- "The next open" becomes the next trading day's open. A good-till-date order dated Friday
  expires at Friday's close; one dated Saturday or Sunday now also expires at Friday's close,
  since it could not trade again before its expiry.
- The good-till-date close expiry moves into the session layer (rule 2.3): it is driven by the
  instrument's `PHASE_CHANGE` to `CLOSED`, which reaches the session layer in every topology,
  instead of by a call from the scheduler's process.
- A day's boundaries are no longer the same every day: the scheduler arms each day's
  boundaries from that day's schedule, and re-arms when the calendar changes, including a
  change to today's open or close.
- A session may open on the evening before its trading date (T-0291, Feature 016 Rule PH-16).
  Each time of a schedule is placed on a date: the open on the day before the trading date
  when `opens-previous-day` is set, every other time on the trading date. The scheduler, the
  next open, the end of day, good-till-date expiry and drop copy's trade date all read the same
  trading date, and the calendar is consulted for trading dates, not for the calendar day a
  boundary falls on. An instrument without auctions has two boundaries a day, its open and its
  close, and one whose break state is `CLOSED` is not moved to `PRE_OPEN` by the end of day.
- One more reference-data entity follows the admin-broadcast path, with its REST endpoints,
  tailer, dual writer and Flyway migration.

## Implementation

| Task | Scope |
|------|-------|
| #240 | Trading calendar: the model (closed dates and special sessions: a moved open, a moved close), loading from the config files, and its users (scheduler, next open, end-of-day and settlement dates) |
| #241 | Trading calendar from the database, changeable without a restart through the admin API, including a special open or close for today |
| #242 | Misfire policies: start-up reconciliation of trading states, catch-up of the close expiry, the close expiry driven from the session layer, and visibility of every timed task |
| #238 | End of day: the idempotent command, the schedule trigger and the operator trigger |
| #256 | Continuous trading mode: an instrument, or a venue, with no schedule and no scheduled tasks |
| #254 | End of day: every missed trading day caught up, in order |
| #291 | Sessions that open the evening before, without auctions, with a configurable break state; the trading date for TradeDate, good-till-date and settlement |

## Related

ADR-005 (persistence), ADR-010 (sequencer), ADR-026 (orchestration), ADR-039 (entering a
matching state over a crossed book), Feature 004 Rules TIF-1/TIF-2, Feature 009 Rule P-20,
Feature 016 (market phases), Feature 029 (end of day), Feature 039 (runtime configuration),
`docs/tech-design/reference/venue-clock.md`.
