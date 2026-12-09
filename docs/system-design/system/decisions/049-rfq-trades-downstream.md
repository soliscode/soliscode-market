# ADR 049 — RFQ trades downstream: every consumer reads the RFQ event journal, the end of day cuts it too, the trade event names its account and time, and the marks are the venue's to set

> **Changed by [ADR 067](067-rfq-consumers-read-the-output.md)** (T-0617, ADR 054 step 7b-2; built 2026-12-09): outside Topology A every consumer of RFQ trades reads RFQ's recorded output, not the RFQ event journal, which is gone with `<event-log-path>-rfq/events`: the response poller, audit and best execution, settlement, the event feed (source `shard-15`), drop copy, market data's prints and the aggregation replicas. The end of day's `EOD_CUT` carries a venue command id. Topology A keeps the in-memory journal.

> **To be changed by [ADR 054](054-shard-log-only-truth.md) (accepted 2026-12-01, not built).** It changes where consumers read RFQ trades: RFQ's output (steps 6 and 7, T-0524 and T-0614), and the end-of-day cut of RFQ's journal (step 5, T-0523). Until that merges, this ADR describes the venue as it is.

> **Changed by [ADR 065](065-rfq-engine-replayable.md) (T-0310, ADR 054 step 7a; built 2026-12-07).** Before an RFQ trade executes, the engine holds it and journals a `RISK_CHECK`; the requester's gateway (the RFQ response poller) checks both legs and answers through the log, and a `RISK_RESOLVED` record follows every check (after a trade, both legs), on which the poller releases the trade's in-flight count. Section 2: an `EOD_CUT` applied while a selection is under way is held until it ends, so a trade selected before the cut is journaled before its marker. Section 3's lone-leg repair is replaced by the start's replay, which writes the events the last run logged a command for but did not journal. The rest stands.

**Status:** Accepted (2026-11-04, T-0307, RQ-7 of the RFQ roadmap; proposed 2026-11-03). Decisions 4 (its scope), 6, 7, 8 and 9 and the lone-leg repair (§3) were
taken by the user (#307, 2026-11-03 and 04); the rest were made in T-0307. Builds on ADR 045 (the event
journal) and ADR 048 (RFQ's command log and event journal). Amends ADR 037 (a fifth source).

## Context

An RFQ trade reaches its two parties as ExecutionReports and nothing else (the 2026-10-29 code
audit, Q2; the T-0307 code map):

- **Audit, settlement, the event feed** read matching's event journal only. RFQ has its own journal
  since ADR 048 (`<event-log-path>-rfq/events`; Topology A an in-memory ring), a separate queue
  because matching's readers decode every frame as matching's.
- **Drop copy, daily volume and positions** are driven from the outbound poller by matching's
  fills joined to their order contexts. An RFQ trade has no order context.
- **The market-data trade print** comes from the matching thread through a single-producer channel.
  `RfqTradeReporter` is built with a null queue; `LastTradePriceCache.updateRfq` has no caller.
- **Audit trade records are written for no trade at all.** `AuditEventConsumer` is built with an
  event source of `() -> null` in every topology and nothing starts it; its record hard-codes the
  instrument and side as 0.
- **The trade event is thin.** Each of the two `TRADE_EXECUTED` events (one per leg, the same trade
  id, written one after the other by the command that executed) names its target's side, participant,
  instrument, price, quantity, RFQ, quote and trade id. It has no account and no time: the
  ExecutionReport takes TransactTime and TradeDate from the clock when it is built, so a resend can
  differ.
- **Settlement dates fills by position.** A fill belongs to the date of the first `EOD_CUT` marker
  after it in matching's journal (T-0246, T-0247; since T-0523, ADR 061, each shard's first `DAY_CLOSED`
  record whose range covers the date). A position in RFQ's journal says nothing about
  matching's markers.

## Decision

### 1. Every consumer reads RFQ trades from the RFQ event journal

No consumer gets RFQ trades through matching. Each one that needs them reads the RFQ event journal
as it reads matching's, or is told by the RFQ response poller, the journal's reader in the session
layer:

| Consumer | How it gets RFQ trades | Thread |
|----------|------------------------|--------|
| Audit trade records | its own reader of the RFQ journal, besides matching's, where they are on disk (B); else the pollers' feed (A, C; §4) | `audit-consumer` |
| Settlement | with persistence, a reader of the Chronicle RFQ journal opened by each end-of-day run; without, an in-memory capture the RFQ response poller fills | end-of-day run / poller |
| Drop copy | the RFQ response poller, from the trade's two legs | poller (the dispatcher's queues take several producers) |
| Daily volume, positions | the RFQ response poller, per leg | poller |
| Last trade price (MD-3) | the RFQ response poller, once per trade | poller |
| Market-data trade print (MD-1) | the RFQ engine, through a single-producer channel the MD event pump drains | engine → `md-event-pump` |
| Event feed | a fifth Chronicle source, the RFQ journal | `event-feed` (its own process) |

The trade print is the one that comes from the engine, as MD-1 specifies and as matching's comes
from the matching thread: market data is told once, live, and not again at a restart. The rest
read the durable record, or the poller that reads it, so that a restart neither loses nor invents
a trade for them (audit fed by the pollers excepted, §4).

### 2. The end of day cuts the RFQ journal

The end-of-day run sends `EOD_CUT` to the RFQ engine (a new `RfqCommandType`, logged and numbered
like every command) after matching's, with the same business date. (T-0523, ADR 061 section 3:
matching's command is now `CLOSE_DAY`; the RFQ cut goes with each close, and before it the RFQ cut
of every trading date after the RFQ source's latest marker date, oldest first. An RFQ marker for a
date ends every unsettled date up to it, ADR 061 section 6.) The engine writes an `EOD_CUT`
event to its journal, journal-only (the poller skips it, as it skips `ENDED_RECORD`). Settlement
dates an RFQ trade exactly as it dates a fill: by the first cut after it in its own journal. Each
journal has its own committed cuts (`settlement` watermark files per source: matching's as today,
RFQ's under shard 15, the shard the RFQ trade id already reserves), and one end-of-day run settles
both into **one** settlement file per date: an account's position in an instrument counts its RFQ
trades and its order-book fills together. *(T-0599, [ADR 062](062-settlement-from-the-output.md): no
cut is committed and there is no floor: each source's dates are found from its own markers, a marker
ending the dates after the marker before it; a leg 0.1.28 journaled is left out by its schema
version.)*

### 3. The trade event carries each leg's account and the execution time

`TRADE_EXECUTED` gains:

- `accountId`: the leg's own account, the venue's id for the Account (1) the requester sent on its
  QuoteRequest or the dealer on its Quote, resolved as an order's is (unknown or absent: 0).
  `RfqCommand` carries the account on those two commands.
- `transactTimeMs`: the venue time logged with the command that executed (ADR 048 §1). The
  ExecutionReport's TransactTime and TradeDate, the drop copy, audit and the event feed all use it,
  so every copy of a trade states one time, in every run.

Both are added to the SBE `RfqEvent` and `RfqCommand` blocks of schema version 10 (not yet
released, T-0311). A journal entry has no message header and an `RfqEvent`'s text follows its block,
so every `RfqEvent` entry written from now on starts with `0xFF` (no event type) and its schema
version; an entry without them is a 0.1.28 one, read at block length 96 and version 9, its new fields
null (account 0, time 0: the poller then takes the clock, as before). `RfqCommand` has no var-data and
is read by its length into a zeroed buffer, as T-0311 does.

A crash between a trade's two appends leaves the requester's leg alone at the journal's end (ADR 048
writes them one by one). With persistence, the engine's start-up read journals the dealer's leg from
the logged QUOTE command that leg names, before anything else reads the journal, so every consumer,
and the dealer, gets both. *(T-0310, ADR 065 section 5: replaced. The start replays the command log
and writes, unprinted, every event past the journal's end, the lone leg's partner among them.)*

### 4. Audit trade records are built, for every trade, in every topology (user)

`AuditEventConsumer` is replaced by one recorder thread that writes one trade record per side, for
fills, busts and corrections: mechanism (`ORDER_BOOK` or `RFQ`), ExecType, trade id (the fill id, or
the RFQ trade id), order id, account, instrument, side, price, quantity, transact time, trading date,
and the source and position it came from. It reads each mechanism's executions from one of two
sources:

- **a queue on disk it tails**, with a durable position nothing waits for: matching's event log or,
  orchestrated, the matching transport's Chronicle events queue; the RFQ journal. This is Topology B.
  With a `DataSource` the record and its position share one transaction, so a restart resumes and a
  replay writes nothing twice; without, the position follows each flushed batch, and a crash may
  repeat one batch's lines, each naming its position;
- **a feed from the session process's pollers**, a bounded pre-allocated queue that drops and counts
  when full, never making the order path or a journal's writer wait (constitution §4 law 4). This is
  Topology A, where nothing outlives the process, and Topology C, where nothing durable records
  matching's output yet: a crash there loses the records still queued. Durable audit in C is #367
  (user decision, 2026-11-04): it records matching's output stream and lets audit resume from a
  position.

RFQ does not run in an orchestrated (`ROLE_DRIVEN`) deployment yet (no RFQ transport is wired
there), so there the recorder records order-book trades only; RFQ on the orchestrated topologies
comes with T-0614 (ADR 054 step 7b; #310 was split, 2026-12-07). A first start with no kept position starts at the queue's end. An orchestrated `audit` role with no
queue to tail logs a WARN and records nothing; the session process records.

### 5. Market data: a second channel into the pump, and one listener method

The MD event pump drains a second single-producer channel, written by the RFQ engine thread, and
calls a new `MatchingEventListener.onRfqTrade` (price, quantity, trade id, the requester's side as
aggressor, time) on the broker. FIX (through the Feature 038 plugins), SBE and the relay publisher
implement it, so the print reaches the relay processes of Topologies B and C, in a frame type of its
own, which a relay of the previous release skips rather than print as an order-book trade. The engine prints only
while it holds its lease, as it journals. Nothing about the
quotes or the dealer is in it (MD-2). A full channel drops the print and counts it (the trade stands;
every other consumer still has it).

### 6. Drop copy marks the mechanism (user)

Every TradeCaptureReport carries TrdType (828) 0 and TrdSubType (829), a venue-defined value for its
mechanism: settings `market.drop-copy.trd-sub-type.order-book` (default 1) and `.rfq` (default 2),
`-1` leaving 829 off. TrdMatchID (880) is the id both sides share: an RFQ trade's trade id (also in
SecondaryExecID, 527, as on both its ExecutionReports, ADR 048 §3) or an order-book trade's fill id.
TradeReportID (571) stays the one increasing counter of every report (Feature 017 Rule DC-13; the user
revised the earlier "571 = the trade id" on 2026-11-04, since the RFQ trade id would make it fall).

A configured drop-copy session gets its reports whether or not it has logged on since the venue
started (Rule DC-7, both mechanisms; user, 2026-11-04): every configured `DROP_COPY` session has a
held subscription from start-up, which its logon binds and flushes, and which a clean logout no
longer discards (it keeps its queue until the next logon). Before, one existed only from a session's
logon to its logout.

### 7. RFQ trades are in the event feed's `trades` stream (user)

The `trades` rows gain `mechanism` (`ORDER_BOOK` or `RFQ`). An RFQ row's dedup key is
`rfqEventSeqNo`, its RFQ journal index (matching's rows keep `eventSeqNo`; the two indexes overlap
numerically, so they are never mixed), and it carries `tradeId`, `rfqId` and `quoteId`.
`trade-stats` counts RFQ trades once each, keeping its figures per source so that the feed's
per-source reset and replay neither erase nor double-count the other's. Record version 3. ADR 037 rule 4 is amended: `srcSeq` is
per source, so a consumer orders and deduplicates on it within one source.

### 8. The trade print's RFQ mark is the venue's to set (user)

FIX 4.4's TradeCondition (277) has no value for an RFQ or negotiated trade. Real venues mostly show
the segment a trade came from (ISO 10383 segment MICs, MiFID II's market-mechanism flag), so the
mark is configurable: `market.market-data.rfq-trade-mark.field` (`MD_MKT`, the default, as
MDMkt 275; `TRADING_SESSION_SUB_ID`, 625; `TRADE_CONDITION`, 277; `NONE`) and `.value` (default
`RFQ`). Order-book prints are unchanged. The SBE feed's `TradeReport` gains `mechanism` (schema
version 3, added at the end: version-2 decoders skip it).

### 9. Audit is built for order-book trades too (user)

The audit box of RQ-7 cannot be met while no trade record is written, so this ADR's audit path
covers order-book fills, busts and corrections as well, not RFQ alone, in every topology (§4).

## Consequences

- RFQ trades are in audit, the settlement file, drop copy, the trade print and last price, the event
  feed and daily volume, each from the durable journal or once, live, for market data.
- Every audit trade record now exists; the table gains columns (a migration) and the file's line
  gains fields. A write that fails is retried and its position never moves past it. In Topologies A and C a crash can lose the records the pollers' feed still holds
  (#367 makes C durable).
- One RFQ command more per end of day; settlement waits for both markers.
- An RFQ trade's TransactTime is the time it executed, not when its report was built; a resend
  repeats it.
- A restart that re-reads RFQ events the poller had handled but not yet reported (after an
  ExecutionReport still pending) may send a TradeCaptureReport again, with a new TradeReportID and
  the same TrdMatchID, and count those trades in daily volume again, as for order-book fills.
- A drop-copy session not yet logged on gets its reports at its logon, for both mechanisms, up to its
  queue's size.
- The first start after the upgrade settles and audits RFQ trades from then on, not those 0.1.28
  journaled (they have no account).
- Daily volume and positions are not rebuilt at a restart, as for order-book fills.
- Market data is not told again at a restart: a print lost with the process is not replayed, as
  for matching.
- `LastTradePriceCache`, `DailyVolumeStore` and `PositionStore` get a second writer thread; their
  maps become copy-on-write (a lock on a miss only), so the order path reads them without a lock.
- RFQ on the orchestrated cluster stays T-0614 (#310 was split, 2026-12-07).

## Rejected

- **Report RFQ trades into matching** (a matching command that writes them into matching's journal,
  as an exchange's trade-entry service does). One stream for every consumer, but the RFQ trade would
  be written twice, by two engines, needing an exactly-once hand-off across two logs; matching's hot
  path, stop triggers (MD-3) and every fill consumer would have to tell the two apart.
- **A settlement file of RFQ's own** (`settlement_<date>_15`). Simpler, but an account's position in
  an instrument would be split across two files.
- **Dating RFQ trades by their time** instead of a cut. A trade after an early end of day would
  disagree with the order book's fills of the same moment.
- **Pairing in each consumer from the poller's routed messages.** Legs are routed per session, one
  may wait for an offline session; consumers pair them by trade id from the journal instead.
