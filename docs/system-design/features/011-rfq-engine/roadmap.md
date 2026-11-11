# RFQ roadmap (T-0299)

What the venue needs to mimic most existing RFQ markets, in the order to build it. Written on
2026-10-29 from two research notes:

- [the market survey](research/2026-10-29-rfq-market-survey.md): dealer-to-client fixed income
  (Tradeweb, Bloomberg, MarketAxess), swap execution facilities (CFTC Part 37), FX (FXall, 360T,
  FXGO), listed-derivative and block RFQ (Eurex EnLight, CME, Cboe, ETF RFQ, Deribit, Paradigm),
  and the regulatory and post-trade side;
- [the code audit](research/2026-10-29-rfq-code-audit.md): Feature 011 rule by rule against the
  code of release 0.1.24.

In parallel, the simulator project builds an RFQ market simulation: requesters and dealers as
external FIX clients. It drives the venue from outside, as it did for the Treasury work. Each item
below says what the simulator can drive and check.

## Where RFQ stands

On the FIX wire today, one RFQ in EXPLICIT mode, with a TIMER or MIN_DEALER window, on one
instrument, can be opened, sent to the configured dealers, quoted, hit with a QuoteID the requester
learns out of band, or left to expire. Most of Feature 011 exists only inside the engine, or not
at all.

- **Nothing checks who may do what.** Any session's QuoteCancel cancels any RFQ; a dealer can hit
  or cancel the requester's RFQ; quotes are taken from sessions that were not invited; QuoteReqIDs
  share one map across all sessions.
- **The winning dealer's fill goes astray** under the default anonymization: it is sent to an id
  derived from the quote, which can be another participant's.
- **A one-sided quote can execute at price 0.**
- **The requester is never shown the quotes**, dealers can't price the invitation (no instrument,
  side or size), rejects are ExecutionReports instead of QuoteRequestReject (35=AG), and several
  QuoteStatus codes are wrong.
- **AUTO_BEST sends no reports**, and under a TIMER window it never executes.
- **An RFQ trade reaches nothing downstream**: not the command log or event journal, audit,
  settlement, drop copy, the trade print, the event feed, daily volume or risk limits. All RFQ
  state is in memory; ExecIDs come from `System.nanoTime()`.
- **Configuration doesn't do what it says**: about 14 documented keys are not read, and several
  behaviours are hard-coded against the documented defaults.
- **5 of Feature 011's 108 acceptance criteria are checked over FIX**, and those tests mostly check
  that a message arrived, not what it says.

## What "most RFQ markets" needs

Every market surveyed runs one flow: a request to N dealers, quotes for a limited time, the
requester accepts one, fills to both sides, the other dealers told, the trade reported and cleared.
Markets differ along a dozen axes: how many dealers and who picks them, disclosed or anonymous,
one-way or two-way, firm or indicative quotes, how acceptance works, what losing dealers learn,
single instrument or package or list, the price convention, and whether the order book takes part.

The **core** (Phases 1–3) is what a venue needs to run the basic form of nearly every one of them.
The **extensions** (Phases 4–6) each unlock one market family. The phases are ordered so that each
one leaves the venue usable, and the simulator has something real to drive from Phase 1 on.

```mermaid
flowchart LR
    P0["Phase 0: the RFQ wire contract"] --> P1["Phase 1: a correct RFQ on the wire"]
    P1 --> P2["Phase 2: RFQ trades are venue trades"]
    P2 --> P3["Phase 3: the core market models"]
    P3 --> P4["Phase 4: fixed-income breadth"]
    P3 --> P5["Phase 5: FX and streaming"]
    P3 --> P6["Phase 6: specialized markets and post-trade"]
```

## Phase 0: the RFQ wire contract

**RQ-0. The rules of engagement for RFQ over FIX.** One document, in `api-contracts.md`, that
both this venue and the simulator build against: each flow message by message (request, invitation,
quote, presentation, acceptance, fills, notices to the other dealers, cancels, rejects), the fields
and enumerations of each, and the reject reasons. Built by T-0300 as `api-contracts.md`, "RFQ
over FIX 4.4", with ADR 047: the FIX 4.4 dictionary covers the core without extension tags (named
dealers are Parties with PartyRole 35), so extensions wait for the phases that need them. With an ADR recording the decisions below (see "Decisions").

- *Why first:* the simulator writes its actors against the contract, not against today's
  behaviour, and every later item is checked against it.
- *Simulator:* reviews the contract; builds its requester and dealer actors to it.

## Phase 1: a correct RFQ on the wire

The basic dealer-to-client RFQ, working end to end over FIX. This phase takes in #292 (all but its
journaling box, which is RQ-6) and #298.

**RQ-1. Who may do what.**
- QuoteReqIDs per session; a duplicate refused (RF-D-1); concurrent RFQs per requester and
  instrument capped (RF-D-2).
- Only the requester may hit, counter, pass or cancel its RFQ; only invited dealers may quote;
  a dealer's QuoteCancel withdraws its own quote.
- Participant roles (RF-PR) enforced.
- The client's QuoteReqID and QuoteID echoed back; IDs alphanumeric as FIX allows.
- Each report goes to its owner's session whatever the anonymization strategy; anonymization only
  hides identities from the other side.

**RQ-2. The messages a client can use.**
- The invitation carries the instrument (Symbol, SecurityID), Side, OrderQty, QuoteType policy and
  the expiry, so a dealer can price it.
- The requester gets an acknowledgement, and is shown each quote: bid and offer, sizes, QuoteType,
  ValidUntilTime and QuoteID. `RfqEvent` (SBE) carries both sides; counters carry both prices.
- QuoteRequestReject (35=AG) with a reason for a refused request, including no eligible dealers
  (RF-7) and a full pool.
- QuoteStatus codes as FIX defines them; QuoteRespType handled as TE-9 specifies (a missing 694
  refused, not taken as a hit).
- A quote's sides checked against the request: a one-sided quote cannot execute on its empty side.
- ExecutionReports with Symbol, SecurityID, Side, OrderQty, LastQty, LastPx, TransactTime,
  TradeDate (the trading date, T-0291), the requester's reference, and a stable OrderID.

**RQ-3. The lifecycle as specified.**
- Dealer pass; quote update and withdrawal (rescind one quote, or cancel); ValidUntilTime; the
  request's ExpireTime with the venue's cap.
- The selection timeout; expiry as soon as every dealer is done; the requester-closed window (W-3).
- AUTO_BEST under every window, with reports to both sides and notices to the others.
- Every invited dealer and the requester told when an RFQ ends.
- A requester's disconnect cancels its RFQs; a dealer's withdraws its quotes (DC-1, DC-2), and the
  logon gate (DC-3).

**RQ-4. Configuration that does what it says.** The hard-coded behaviours become settings with the
documented defaults (negotiation off, quote update allowed, the timers and caps, the quantity
policy, the WEIGHTED weights); the documented keys that are not read are bound or retired; start-up
validation (Feature 011's FATAL and WARN rules); the dealer list follows the instrument group
(Feature 033) and can change at runtime (Feature 039).

**RQ-5. Feature 011 checked on the wire.** System tests that check message content, not arrival:
the six deferred "Phase 9" scenarios, anonymization (identities absent where they must be, present
where they must be), AUTO_BEST, done-away, rejects. #298 fixed along the way.

*Simulator, Phase 1:* one requester and three to five auto-quoting dealers on one instrument
(UST10Y). Checks the invitation's content, the presented quotes, the hit, both fills, the other
dealers' notices, and every reject; adversarial actors (a dealer that cancels someone else's RFQ,
a stale quote, an accept racing a withdrawal) must be refused.

## Phase 2: RFQ trades are venue trades

**RQ-6. RFQ through the sequencer and the event journal (ADR).** RFQ commands and events are
sequenced and journaled as matching's are (ADR 010, ADR 045): SBE codecs for `RfqCommand` and
`RfqEvent`, ExecIDs derived from the journal, one trade id shared by both sides, the RFQ id
durable. The ADR decides what a restart does with an open RFQ (rebuild it from the log, or end it
with a notice to everyone).

**RQ-7. Downstream.** An RFQ trade reaches audit trade records, end-of-day settlement (its trading
date, T+N), drop copy (ExecutionReport and TradeCaptureReport), the market-data trade print and
last price without revealing quotes (MD-1 to MD-3), the event feed, and the daily volume.

**RQ-8. Risk for both sides.** Built by T-0308 (Feature 011 Rule RK). At acceptance, the requester's and the dealer's limits are checked
on the instrument's notional (price basis and multiplier, T-0289); the kill switch, suspension and
the venue's limits apply to RFQ as to orders.

**RQ-9. The best-execution record.** Built by T-0309 (Feature 011 Rule BX). For each RFQ: every quote with its timestamps and rank, the
cover price (always captured, whether or not dealers are shown it), the number of dealers asked and
answering, the time in competition. Kept in audit and exportable through the admin API.

**RQ-10. RFQ under HA.** The RH rules: the standby tails the RFQ log, timers survive a failover,
clients' sessions continue (Topology B and C). After RQ-6.

*Simulator, Phase 2:* restarts the venue mid-RFQ and after trades; checks the settlement file, drop
copy and the trade print for RFQ trades, and ExecIDs stable across the restart; a requester over
its notional limit is refused.

## Phase 3: the core market models

With these, the venue can run the basic form of the dealer-to-client, SEF, FX RFQ and exchange
block RFQ markets.

**RQ-11. Dealer selection.** Built by T-0311. The requester names its dealers (Parties, PartyRole 35), or
asks all; a minimum and maximum number of dealers per instrument or group (the SEF "RFQ to 3" for
Made-Available-to-Trade swaps, configurable since the rule is under review); per-requester dealer
relationships (allowlists).

**RQ-12. Two-way requests and size disclosure.** Built by T-0312 (Feature 011 design "Two-way
requests and size disclosure"). A request without Side asks for a two-way market; the requester
names its side when it accepts, by its hit's or counter's Side (54), and a two-way request is
refused under AUTO_BEST. The request's size is shown to dealers, or not, per instrument, group or
venue (`show-size-to-dealers`).

**RQ-13. Disclosure models.** Built by T-0313 (Feature 011 Rule RF-AN). Disclosed both ways,
anonymous with a minimum number of responders, or revealed after the trade; per instrument or
group. A side is named by its firm in Parties (453); a list has one model.

**RQ-14. What losing dealers learn.** Built by T-0314 (Feature 011 Rule TE-5 as built). None,
traded away, the cover, or the traded price, by `dealer-feedback` per instrument, group or venue;
the cover dealer is the best-execution record's (RQ-9), the cover captured either way.

**RQ-15. Acceptance by order.** A NewOrderSingle with OrdType=D (previously quoted) and the QuoteID
accepts a quote, as FXall and 360T do, besides QuoteResponse; the race between an acceptance and a
withdrawal decided by sequence.

**RQ-16. Rules-based auto-execution.** Execute the best quote when at least N quotes arrived and it
is within a tolerance of a reference price (Tradeweb AiEX, MarketAxess Auto-X). Needs a reference
price per instrument: the CLOB's mid or last trade, an admin-set price, or a composite.

**RQ-17. RFQ with the order book.** The requester is shown the book's firm resting orders with the
first quote and may execute against them as against the quotes (CFTC §37.9(a)(3)); per instrument,
off by default.

**RQ-18. Negotiation.** Built by T-0357, with #318 folded in (Feature 011 Rule NEG as built, design
"Counters"). One counter round, off by default: the requester counters a quote shown (QuoteResponse
694=2; a two-way counter carries both prices), and the dealer accepts (694=1, the trade at the counter's
price), re-quotes, declines (694=6) or lets the reply window pass, the quote standing. More rounds only if
a market needs them (Bloomberg, EnLight).

**RQ-19. Blocks and reporting flags.** Size thresholds per instrument (block, large in scale) and
the flags they set on trade reports and drop copy (deferral, size cap). The reporting adapters
themselves are Phase 6.

*Simulator, Phase 3:* SEF-style RFQ to three with resting orders shown; an anonymous RFQ with too
few responders refused; an AiEX-style requester; a fishing requester that never trades; a dealer
quoting outside the tolerance.

## Phase 4: fixed-income breadth

**RQ-20. Packages.** A multi-leg RFQ at one net price: Treasury switches and rolls, curve trades,
spread strategies. Shares the leg model with #31 (multi-leg orders).

**RQ-21. List RFQ.** Built by T-0355. N independent lines in one request (credit, ETF; Tradeweb
takes up to 200), each quoted, accepted and filled on its own; dealers invited line by line or once
for the list, and an invalid line refusing itself or the list, by settings (design "Lists"). Named
dealers on the list as a whole built by T-0379; dealer count, list name, batches and a per-request
reject mode are #380.

**RQ-22. Portfolio trading.** One dealer prices a whole basket at one net level; the venue splits
it into per-line trades.

**RQ-23. Yield and spread quoting.** Quotes in yield or in spread to a benchmark, converted to a
price at execution ("spotting"), from the instrument's reference data (T-0294: coupon, maturity).

*Simulator, Phase 4:* a Treasury switch, a 20-line credit list, a portfolio, a spread-quoted
corporate bond.

## Phase 5: FX and streaming

**RQ-24. Request for stream.** Dealers stream firm quotes on one request until it is cancelled or
expires; the requester trades on any of them. Replaces the old design task #18; relates to #32
(MassQuote).

**RQ-25. Last look.** A dealer confirm step with a hold time that is measured and capped, a reject
reason, and the statistics a client is owed (FX Global Code, Principle 17).

**RQ-26. FX products.** Forwards, swaps and NDFs: two settlement dates and quantities, forward
points, two-stage pricing (forward first, spot later; NDF fixing). Needs FX instruments, which the
instrument model does not have yet.

*Simulator, Phase 5:* an RFS subscriber with streaming LPs; a last-look LP with a configurable hold
and reject rate.

## Phase 6: specialized markets and post-trade

- **RQ-27. All-to-all.** Any member may respond, the venue as matched principal between anonymous
  sides (MarketAxess Open Trading, Tradeweb all-to-all), with a requester rating shown to
  responders.
- **RQ-28. Several makers fill one request**, with partial fills (crypto block RFQ: Deribit).
- **RQ-29. A broadcast RFQ answered with orders into the book** (CME style).
- **RQ-30. A hedge leg** attached to an options RFQ.
- **RQ-31. Allocations** before and after the trade, with LEI and UTI per allocation.
- **RQ-32. Clearing and STP adapters**: FICC for U.S. Treasuries (cash trades must be centrally
  cleared from 2026-12-31; the date is to be confirmed), a DCO for swaps.
- **RQ-33. Trade-reporting adapters**: TRACE (within 60 minutes for Treasuries), APA, SDR, with the
  deferrals of RQ-19.

## Not on the roadmap

- **Quote publication before the trade for EU non-equity RFQ.** The MiFIR review removed it; only
  ETF (equity) RFQ keeps pre-trade rules.
- **MassQuote for market makers (#32)** on its own; RQ-24 takes what it needs.
- **RFQ latency targets (#74)**: measured once Phase 2 makes RFQ trades go through the journal.

## Tasks

Filed on 2026-10-29: one task per item for Phases 0 to 3, and one per phase for Phases 4 to 6, each to be split into tasks once the core is done.

| Item | Task | Blocked by |
|------|------|------------|
| RQ-0 | #300 RFQ wire contract | — |
| RQ-1 | #301 RFQ: who may do what | #300 |
| RQ-2 | #302 RFQ messages a client can use | #300 |
| RQ-3 | #303 RFQ lifecycle as specified | #300 |
| RQ-4 | #304 RFQ configuration that does what it says | #300 |
| RQ-5 | #305 Feature 011 checked on the wire | #301, #302, #303 |
| RQ-6 | #306 RFQ through the sequencer and the event journal | #302 |
| RQ-7 | #307 RFQ trades downstream | #306 |
| RQ-8 | #308 RFQ risk for both sides | #301 |
| RQ-9 | #309 RFQ best-execution record | #306 |
| RQ-10 | #310 RFQ under HA | #306 |
| RQ-11 | #311 RFQ dealer selection | #305 |
| RQ-12 | #312 RFQ two-way requests and size disclosure | #305 |
| RQ-13 | #313 RFQ disclosure models | #305 |
| RQ-14 | #314 What losing dealers learn | #305 |
| RQ-15 | #315 RFQ acceptance by order | #305 |
| RQ-16 | #316 RFQ rules-based auto-execution | #305 |
| RQ-17 | #317 RFQ with the order book | #305, #307 |
| RQ-18 | #318 RFQ negotiation as specified (built by #357) | #305 |
| RQ-19 | #319 RFQ blocks and reporting flags | #305, #307 |
| Phase 4 | #320 RFQ fixed-income breadth | #305, #307 |
| Phase 5 | #321 RFQ FX and streaming | #305, #307 |
| Phase 6 | #322 RFQ specialized markets and post-trade | #305, #307 |

## Existing issues

| Issue | Place in the roadmap |
|-------|----------------------|
| #292 RFQ messages a FIX client can use | closed, replaced by RQ-1, RQ-2, RQ-3 (#301 to #303) and RQ-6 (#306), which carry its boxes |
| #298 Flaky RfqQuoteTypeSystemTest | closed, replaced by RQ-5 (#305) |
| #31 Cross and multi-leg orders | shares the leg model with RQ-20 (Phase 4, #320) |
| #32 MassQuote | partly RQ-24 (Phase 5, #321) |
| #18 Request for Stream, design | to be replaced by RQ-24 (Phase 5, #321); open until that phase is split |
| #74 RFQ latency targets | after Phase 2 |

## Decisions

Taken by the user on 2026-10-29:

1. **Standard FIX 4.4 RFQ messages to clients.** QuoteRequest (35=R) to dealers, Quote (35=S) to
   the requester, QuoteRequestReject (35=AG), QuoteResponse (35=AJ) and QuoteCancel (35=Z) as FIX
   defines them, with a few FIX 5.0 SP2 tags as documented extensions (named dealers,
   RespondentType, QuoteRespType 7 and 8), as FXall and Bloomberg do. QuoteStatusReport (35=AI)
   keeps its FIX role: the status of a request or a quote. This settles #292's open question.
   (T-0300 found the core needs no extension tags; ADR 047.)
2. **RFQ runs on order-entry sessions**, as the code does today, governed by each session's role
   (requester, dealer or both). The dedicated RFQ port is retired from Feature 011's design.
3. **Fixed income first after the core**: Phase 4, then FX (Phase 5), then the specialized markets
   (Phase 6).
4. **What a restart does with an open RFQ** is a setting (user, 2026-11-03; ADR 048):
   `market.rfq.restart.open-rfqs`, `END` (default, built by #306) or `REBUILD` (refused until #310).
5. **Quote presentation is configurable** (2026-10-29): `LIVE`, each quote shown as it arrives,
   or `SEALED`, all shown when quoting closes; per instrument, group or venue, default `LIVE`.

## Working with the simulator

- **The contract first.** RQ-0 is shared with the simulator before any Phase 1 code. The simulator
  writes its actors to it; where the venue differs from the contract, that is a venue defect.
- **Known defects.** Until Phase 1 lands, the simulator will see the defects listed in "Where RFQ
  stands"; they need not be reported again. Anything else is reported as before (the Treasury
  survey, M-19), and filed.
- **Releases.** Each phase's tasks merge as they finish; the simulator sees them when the user runs
  `/release`. Each item's simulator checks are its acceptance from outside.
