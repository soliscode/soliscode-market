# Feature 011 — RFQ Engine: Requirements

> See [design.md](design.md) for summary, scope, and derivation notes.
> See [../../system/constitution.md](../../system/constitution.md) S6 for related system-level success criteria.

---

## Rules

### Rule RF-FIX — FIX Protocol Version and the Wire Contract (rewritten by T-0300, ADR 047)

RFQ uses **standard FIX 4.4** on the **order-entry sessions**; there is no separate RFQ port. Each session's RFQ role (Rule RF-PR) decides which RFQ messages it may send. The messages, fields, enumerations and refusals are defined by `api-contracts.md`, "RFQ over FIX 4.4", and every value there is in the FIX 4.4 dictionary:

| Direction | Messages |
|-----------|----------|
| Requester → venue | QuoteRequest (35=R), QuoteResponse (35=AJ: hit/lift, counter, pass), NewOrderSingle (35=D, OrdType=D, accepting a quote), QuoteStatusRequest (35=a) |
| Venue → requester | QuoteStatusReport (35=AI: RFQ open, quote removed or expired, RFQ ended), QuoteRequestReject (35=AG), Quote (35=S: each dealer quote), ExecutionReport (35=8) |
| Venue → dealer | QuoteRequest (35=R: the invitation), QuoteStatusReport (35=AI: quote accepted, rejected, cancelled; the RFQ's end, to a dealer that never quoted), QuoteResponse (35=AJ, about its quote: done away, cover, expired, pass, counter), ExecutionReport (35=8) |
| Dealer → venue | Quote (35=S), QuoteCancel (35=Z), QuoteRequestReject (35=AG, reason 10 Pass: declining), QuoteStatusRequest (35=a) |

**The contract supersedes the message details of the rules below where they differ.** Rules written before ADR 047 name QuoteStatusReport as the invitation and as the carrier of counters and done-away notices, QuoteStatus 16 (Active) and 17 (Canceled) (FIX 5.0 values), a dealer's pass as a Quote with QuoteStatus 11 (not in the FIX 4.4 Quote), the requester's QuoteCancel, and a dedicated RFQ port. Their lifecycle and business rules stand; their messages are those of the contract. The roadmap's tasks (RQ-1 to RQ-18) bring each rule's text into line as they build it.

### Rule RF-TS — RFQs Follow the Order Book (T-0300, ADR 047)

An RFQ can be opened, quoted and accepted only while its instrument is in `CONTINUOUS` trading. A `QuoteRequest` for an instrument in any other state is refused with `QuoteRequestReject` (35=AG, `QuoteRequestRejectReason=2`, Exchange Closed). When the instrument leaves `CONTINUOUS` (its scheduled close, a `PRE_OPEN` or `CLOSED` break, a halt, a suspension), every open RFQ on it ends at once, and the requester and every invited dealer are told it was ended by the venue, with the reason. No RFQ or quote outlives its trading session, as no Day order does; the end-of-day run (Feature 029) has no RFQ step. Decided by the user on 2026-10-29; separate RFQ trading hours were considered and not adopted.

**As implemented (T-0303).** When an instrument leaves `CONTINUOUS` (a halt, suspension, close or break), its open RFQs end: the requester is told `QuoteStatus=6`, every dealer not done `QuoteResponse` `QuoteRespType=6` (T-0351: a dealer without a quote `QuoteStatusReport` `QuoteStatus=6`), with `Text="Instrument halted"` (a halt or suspension) or `"Instrument closed"`. A `QuoteRequest` is taken only in `CONTINUOUS`; otherwise `QuoteRequestReject` 658=2.

### Rule RF-QSR — QuoteStatusRequest Handling

`QuoteStatusRequest` (35=a) is supported as a pull-based state query for both requesters and dealers. This is required for long-duration RFQ windows (e.g. municipal bond markets, where windows may remain open for 30 minutes to several hours) where a reconnecting session must be able to immediately learn current quote state without waiting for a natural push cycle.

**Query scoping and response:**

| Request fields | Response |
|----------------|----------|
| `QuoteReqID` + `QuoteID` both present | One `QuoteStatusReport` (35=AI) for that specific quote with its current state |
| `QuoteReqID` only | One `QuoteStatusReport` per active quote on that RFQ session, reflecting current per-dealer state |
| Neither present | One `QuoteStatusReport` per active quote across all RFQ sessions owned by the requesting FIX session |
| `QuoteReqID` not found or RFQ is in terminal state | `QuoteStatusReport` (35=AI) with `QuoteStatus=9 (Quote Not Found)`, `QuoteReqID` echoed |
| RFQ exists but is owned by a different FIX session | `BusinessMessageReject` (35=j), `BusinessRejectReason=6 (NotAuthorized)` |

**State source — `RfqStateCache`:** Quote status responses are served from `RfqStateCache`, a per-RFQ readable snapshot of current quote states maintained by the `RfqProcessor` and accessible from the session layer without blocking the matching thread. `RfqStateCache` is updated by the `RfqProcessor` after each state transition; the session layer reads from it on receipt of `QuoteStatusRequest`. Because `QuoteStatusRequest` is read-only, it is not routed through the command/event log and does not alter RFQ state.

**Threading:** `QuoteStatusRequest` is handled by the I/O thread reading from `RfqStateCache`. Allocation in the response path is acceptable — this handler is not on the allocation-free hot path (NFR N-10).

**Echoed fields in response:** Each `QuoteStatusReport` response echoes `QuoteReqID` (tag 131) and `QuoteID` (tag 117) from the request. `QuoteStatus` (tag 297) reflects the current per-dealer or per-RFQ state at the time the cache was last updated.

**COUNTERED state response:** When a dealer's quote is in `COUNTERED` state and they send a `QuoteStatusRequest`, the response is `QuoteStatusReport` (35=AI) with `QuoteStatus=16 (Active)`, `Text="Counter outstanding"`. In addition, the counter price is re-echoed in `BidPx` (tag 132) and/or `OfferPx` (tag 133) exactly as it was delivered in the original counter notification (Rule NEG item 3). This allows a reconnecting dealer OMS to reconstruct full negotiation state — including the outstanding counter price — without requiring a separate resend. `RfqStateCache` must therefore store the last counter price alongside the `COUNTERED` state so it is available to the session layer on demand. **Rationale for `QuoteStatus=16` over `QuoteStatus=10`:** the quote remains live and actionable (the dealer can respond); `QuoteStatus=10 (Pending)` implies awaiting venue processing, which is incorrect here — it is the dealer who must act.

*As built (T-0357).* The answer about a countered quote is QuoteStatusReport 297=0 (FIX 4.4 has no 16), Text "Counter outstanding", to the requester and to the dealer; to the dealer it also carries the counter's price in Price (44), BidPx and OfferPx staying the quote's own. The engine answers from the RFQ's own state, as for every status request (T-0303).

**As implemented (T-0303, api-contracts "RFQ over FIX 4.4", 9; widened by T-0363 below).** The request is routed to the RFQ engine, which holds the state, rather than read from a cache: one `QuoteStatusReport` per live quote, echoing `QuoteStatusReqID` (649), `QuoteStatus=0`, with the quote's prices and sizes. A requester is reported the quotes it has been shown on its RFQs, a dealer its own live quotes. `QuoteReqID` is not a field of the FIX 4.4 QuoteStatusRequest: the instrument and `QuoteID` narrow it. An unknown instrument or QuoteID, or no live quote, is answered `QuoteStatus=9`. Gated by `market.features.quote-management` `QUOTE_STATUS_REQUEST`, now implemented.

**As built (T-0363, api-contracts "RFQ over FIX 4.4", 9).** The answer covers the session's open RFQs as well as its quotes, and what its disconnects ended, so a reconnecting session can resynchronise rather than abandon what it had open:
- Each open RFQ the session requested (`QuoteID` the RFQ's id, `QuoteStatus=0`, `ExpireTime` when quoting closes) and each live quote it was shown on one; each open RFQ it was invited to as a dealer (`QuoteStatus=0`, or `11` Pass once it passed) and its live quote on one.
- What its disconnects ended, reported on any later logon of the same CompID while the venue remembers the RFQ (ADR 044): its RFQs (`QuoteStatus=6`, `Text="Requester disconnected"`, Rule DC-1) and, with `rfq-cancel-on-disconnect` on, its quotes withdrawn (`QuoteStatus=6`, `Text="Quote withdrawn: the dealer disconnected"`, Rule DC-2), under the requester's own QuoteReqID and the dealer's own QuoteID.
- The ways of asking FIX 4.4 has: by request (`QuoteID` = the RFQ's id, `R` and digits), by quote, by instrument, or all (Symbol `[N/A]`, or no Instrument). Parties, Account and TradingSessionID are taken and do not narrow it. `SubscriptionRequestType` 0 or 1 is answered as a snapshot (later changes are sent anyway); 2 and other values are refused, `QuoteStatus=5`.
- Nothing matching: `QuoteStatus=9`, echoing the QuoteID named. No new setting.

### Rule RF-WF — RFQ Workflow Models

Two workflow models are supported. The model used for a given `QuoteRequest` is determined by whether the requester specifies a target dealer list.

| Model | Trigger | Dealers | Typical use |
|-------|---------|---------|-------------|
| **Multi-dealer** | `QuoteRequest` with no dealer list, or list with >1 entry | All eligible dealers, or the specified list | Competitive quote collection |
| **Single-dealer** | `QuoteRequest` with exactly one dealer specified | That dealer only | Bilateral negotiation |

**As implemented (T-0311, RQ-11).** The requester names dealer firms in the QuoteRequest's Parties
(inside NoRelatedSym: PartyRole 35, PartyIDSource `D`, PartyID the firm id), or names none to ask
all; a dealer is a firm, counted once however many quoting sessions it has. The requester's own firm
is never invited; a requester firm's relationships (`market.firms[*].rfq-dealer-firms`) limit whom
it may ask; the instrument's (or group's, or venue's) `dealers-per-request` minimum applies to every
request and its maximum to the firms a request names. Feature 011 design, "Dealer selection", has
the rules in full, and api-contracts "RFQ over FIX 4.4" ("Who is invited", Refusals) the wire.

### Rule RF-TM — Instrument Trading Mode

Each instrument declares a `tradingMode` in config:

| Mode | NewOrderSingle | QuoteRequest |
|------|---------------|--------------|
| `ORDER` | Accepted | Rejected (RF-1) |
| `RFQ` | Rejected | Accepted |
| `BOTH` | Accepted | Accepted |

Order book and RFQ sessions for the same instrument are **fully isolated**: resting orders do not interact with quote responses; RFQ fills do not consume order book liquidity; RFQ trade prices do not trigger CLOB stop orders (see MD-3 -- `LastTradePriceCache` is segmented by venue type).

### Rule RF-PR — Participant Roles

Each `SenderCompID` is assigned a role in `ParticipantRegistry`:

| Role | Can send QuoteRequest | Can send Quote | Notes |
|------|-----------------------|----------------|-------|
| `REQUESTER` | Yes | No | Buy-side clients |
| `DEALER` | No | Yes | Market-makers, sell-side |
| `BOTH` | Yes | Yes | Participants that can do either |

Per-instrument dealer lists restrict which `DEALER` participants may respond to RFQs for that instrument. If no per-instrument list is configured, all `DEALER` participants are eligible.

**As implemented (T-0304).** The list is the instrument's, else its group's (Feature 033), else every session whose role lets it quote (`DEALER` or `BOTH`), resolved when each RFQ opens, so a list changed at runtime (Feature 039) takes effect for the next RFQ; "Configuration" gives the order in full. A `REQUESTER`-only session is never invited, even when a list names it.

**As implemented (T-0301).** The role is a property of each order-entry session: `rfq-role` (`REQUESTER`, `DEALER` or `BOTH`, the default) on `market.firms[*].sessions[*]` and `market.sessions.list[*]`, the `rfq_role` column of `market_sessions` (migration V11), and `rfqRole` on the admin API's session endpoints (`POST /admin/firms/{firmId}/sessions`, `PATCH /admin/sessions/{senderCompId}/{targetCompId}`). A message the role does not allow is refused with `BusinessMessageReject` (35=j), `BusinessRejectReason=6` (Not Authorized), naming the role:
- a `DEALER` session may not send QuoteRequest or QuoteResponse;
- a `REQUESTER` session may not send Quote or QuoteCancel.

Who may act on a given RFQ is checked as well:
- Only the dealers invited to an RFQ may quote on it; a quote from another session is refused with QuoteStatusReport `QuoteStatus=5`, `Text="Not invited to quote on this RFQ"`. The requester is never invited to its own RFQ, even when its role is `BOTH`.
- Only the RFQ's requester may hit, counter or pass. A QuoteResponse names the quote by the venue's QuoteID, which names the RFQ too (FIX 4.4's QuoteResponse has no QuoteReqID; T-0351); a QuoteID on another session's RFQ, or another session's QuoteReqID where a client sends one, is refused as unknown (`BusinessRejectReason=1`).
- A dealer's QuoteCancel withdraws only its own quotes. A requester's QuoteCancel on its RFQ is refused (`BusinessRejectReason=6`): it ends the RFQ with QuoteResponse `QuoteRespType=6` (Pass) (ADR 047).

### Rule RF-LS — RFQ Lists (T-0355, RQ-21)

A `QuoteRequest` whose `NoRelatedSym` (146) has two or more entries is a **list**: each entry is a
line, an RFQ of its own, quoted, accepted, passed on and expired on its own, so one list may trade
with several dealers. Every rule of this feature applies to each line as to a single request, but
that a list names its dealers as a whole (LS-6).
Design: "Lists"; wire: api-contracts "RFQ over FIX 4.4", "Lists".

- **LS-1. Lines.** A list has at most `market.rfq.list.max-lines` lines (658=3 otherwise). An
  instrument appears on one line only (658=99). Each line carries its own Instrument, Side,
  OrderQty, QuoteType, ExpireTime, Account and Parties.
- **LS-2. Answers.** Each line is answered on its own: QuoteStatusReport 297=0 (QuoteID the line's
  RFQ id) or QuoteRequestReject naming the line. A refusal of the whole request is one
  QuoteRequestReject naming every line: the session's role, a duplicate QuoteReqID, too many lines,
  an instrument on two lines, a NoRelatedSym that is not the entries read, lines naming different
  dealers and too many dealers named (LS-6), and, under
  `market.rfq.list.reject-mode: WHOLE_LIST`, any line refused ("Line *k*: " and its reason). Under
  `INVALID_LINES` (the default) a refused line refuses only itself. Every check is made before any
  answer, so that a request-level refusal, the throttle or a full queue answers the request alone.
- **LS-3. Invitations.** Under `market.rfq.list.invitation: PER_LINE` (the default) each line is
  sent to its dealers as a single request is, carrying the list's id in RFQReqID (644) unless
  `market.rfq.list.per-line-list-id: NONE`. Under `WHOLE_LIST` each dealer is sent one QuoteRequest
  with the list's id and every line it is invited to, and names a line by the list's id and the
  Instrument when it quotes or passes.
- **LS-4. Timing.** A line without ExpireTime closes `market.rfq.list.quote-window-seconds` after
  the request where that is set, else as a single request on its instrument; a line's ExpireTime is
  raised to `quote-window.min-timer-seconds`, as a single request's is (T-0361), and start-up refuses a
  `list.quote-window-seconds` below it; its selection timeout
  is `market.rfq.list.selection-timeout-seconds` where set, else `market.rfq.selection-timeout-seconds`.
- **LS-5. The list's QuoteReqID** is used, as a single request's (Rule RF-D-1), once the list is
  sent to the engine; a list the session layer refuses reserves nothing. A QuoteResponse naming it
  must carry a QuoteID (BusinessMessageReject 380=5).
- **LS-6. Named dealers (T-0379).** A list names its dealers as a whole: every line names the same
  PartyRole 35 firms (in any order, a firm twice counting once), which are invited to every line,
  or none, when each line asks all. Lines that disagree refuse the list (658=99, "Lines *j* and *k*
  name different dealers"); more firms than `market.rfq.max-dealers` refuse it (658=8). The list's
  firms count once: what follows from the named firms alone refuses the list as a whole ("Line *k*: "
  and the single request's Text, *k* the first line so refused, as sent), whatever `reject-mode`
  says: a named firm the requester may not ask (no dealer firm, its own, outside its
  relationships), more firms named than a line's instrument's maximum, fewer than its minimum, or
  more than one under its FIRST_RESPONSE window (Rule W-4). What depends on the line's instrument or
  on who is logged on refuses that line as an invalid line (LS-2): a named firm with no dealer on
  the line's instrument's list, and too few of the named firms with a listed dealer logged on.

### Rule RF-D-1 — Duplicate QuoteRequest Rejection

A `QuoteRequest` (35=R) whose `QuoteReqID` (tag 131) matches an active (non-terminal) RFQ already registered in `RfqRegistry` is rejected with `QuoteRequestReject` (35=AG), `QuoteReqRejReason=99 (Other)`, `Text="Duplicate QuoteReqID — an active RFQ with this ID already exists"`. The existing RFQ is unaffected.

A `QuoteReqID` may be reused once the previous RFQ with that ID has reached a terminal state (`EXECUTED`, `EXPIRED`, or `CANCELLED`).

**As implemented (T-0301, ADR 047).** QuoteReqIDs are per session: two sessions may use the same one. A session may not use one again while the venue remembers it, the RFQ open or ended: the venue remembers the last 100,000 RFQs, with their quotes and ids, and forgets the oldest first. The refusal is `QuoteRequestReject` (35=AG), `QuoteRequestRejectReason=99`, `Text="Duplicate QuoteReqID: …"` (T-0302). The same holds for a dealer's QuoteIDs and a requester's QuoteRespIDs, which share one id space per session with its ClOrdIDs: an id the session has used as any of the three is refused as another. A dealer's QuoteIDs are the dealer's (its CompID), not one logon's: after a reconnect it may not use them again, and names the quotes that survived it (`rfq-cancel-on-disconnect` off) by them (T-0353).

**As changed (T-0310, ADR 065).** The RFQ engine, not the session layer, refuses a repeated QuoteReqID or QuoteRespID and a dealer's QuoteID used again, with the same texts, and finds the quote a dealer's QuoteCancel or QuoteStatusRequest names by the dealer's own QuoteID, even one sent just before. The session layer still checks a new order's ClOrdID against the QuoteIDs and QuoteRespIDs the session has sent. It refuses a client's id over 64 characters (`QuoteReqID (131) is longer than 64 characters`, and so on for QuoteID, QuoteRespID and QuoteStatusReqID) or with a character outside ASCII (`… must be ASCII`), as the RFQ command log holds no longer id.

### Rule RF-D-2 — Concurrent RFQ Limit Per Requester+Instrument

A `QuoteRequest` from requester session X targeting instrument Y is rejected if session X already has an active (non-terminal) RFQ for instrument Y, subject to `market.rfq.max-concurrent-rfqs-per-requester-instrument` (default: 1). Rejection uses `QuoteRequestReject` (35=AG), `QuoteReqRejReason=99`, `Text="Concurrent RFQ limit exceeded for this requester+instrument combination"`. Setting the limit to 0 disables the check.

**As implemented (T-0301, T-0302).** The limit is read and enforced by the RFQ engine. The refusal is `QuoteRequestReject` (35=AG) with `QuoteRequestRejectReason=3` (Quote Request Exceeds Limit), as api-contracts "Refusals" gives it, not 99. A full RFQ pool (`max-concurrent-rfqs`) is refused the same way with reason 99.

### Rule RF-7 — Zero Eligible Dealers Rejection

After all pre-trade validation rules pass (RF-1..RF-6), the engine invokes `DealerRouter` to resolve the set of eligible dealers for the `QuoteRequest`. If `DealerRouter` resolves zero eligible dealers — after applying the per-instrument allowlist filter and the connected-session filter — the `QuoteRequest` is rejected with `QuoteRequestReject` (35=AG), `QuoteReqRejReason=7 (NoMatchForInquiry)`, `Text="No eligible dealers are available for this instrument"`. No `RfqProcessor` is acquired from the pool; no `DEALER_INVITED` events are emitted; no window timer is armed.

This check must occur before pool acquisition so that no `RfqProcessor` slot is consumed for a request that cannot proceed. The zero-dealer condition arises when the per-instrument `dealers` allowlist is configured but none of the listed dealers are currently connected, or when no `DEALER`-role participants are connected to the RFQ port.

**As implemented (T-0302).** The engine refuses the request, and frees the slot it took at once: `QuoteRequestReject` (35=AG), `QuoteRequestRejectReason=8` (No Market for Instrument, per api-contracts "Refusals"), `Text="No eligible dealers for this instrument"`. T-0303: the connected-session filter applies: only the listed dealers that are logged on are invited, and a request when every listed dealer is logged off is refused the same way, 658=8. T-0352: with `market.rfq.no-dealer-list: REJECT`, a request on an instrument naming no dealer list is refused 658=8 with `Text="No dealer list for this instrument"`. T-0311 adds the refusals of dealer selection (658=6 for a named firm the requester may not ask; 658=8 for more firms named than the maximum, or fewer to ask than the minimum; 658=99 under W-4 for more than one firm). `quote-window.min-dealers` is the MIN_DEALER window's threshold, counting quoting sessions, not the minimum a request must reach, which is `dealers-per-request.min`, counted in firms. (With the pool already full, such a request is refused 658=99, "RFQ capacity exceeded", first.) T-0313 adds the anonymous minimum (Rule RF-AN).

### Rule RF-AN — Disclosure Models (T-0313, RQ-13)

Each RFQ is under one disclosure model, its instrument's `anonymization.strategy` resolved from the instrument, its group, then the venue (`market.rfq.anonymization.strategy`) when the RFQ opens, and kept for its life:

| Model | While quoting | On the fill |
|-------|---------------|-------------|
| `FULL_DISCLOSURE` | Each side is named to the other | Each side is named to the other |
| `POST_TRADE` | Neither side is named | Each side is named to the other |
| `ANONYMOUS` (the default) | Neither side is named | Neither side is named |

1. **Where a side is named.** In Parties (453): PartyID its firm id (the CompID of a session with no firm), PartyIDSource `D`. The requester on the dealer's invitation and the dealer's status answer about an open RFQ (PartyRole 13) and on the dealer's fill (PartyRole 17); the dealer on the Quote shown to the requester and its status answer naming a quote (PartyRole 35) and on the requester's fill (PartyRole 35). No other RFQ message names anyone (api-contracts "RFQ over FIX 4.4", "Who is named").
2. **Drop copy.** Under `ANONYMOUS`, each firm's copy of the trade (TradeCaptureReport) leaves out the other side's Account and ClOrdID.
3. **The anonymous minimum.** Under `ANONYMOUS`, a request that reaches, or names, fewer dealer firms than the instrument's `anonymization.min-dealers` (instrument, group, venue; default 1) is refused: `QuoteRequestReject` 658=8, `Text="Too few dealers for an anonymous request: k can be asked, at least m are needed"`. On a list, naming too few refuses the list (Rule LS-6); reaching too few because dealers are logged off refuses the line.
4. **A list has one model.** A list whose lines' instruments resolve to different models is refused as a whole: 658=99, `Text="Line k: lines j and k have different disclosure models"`.
5. **Settings checks.** Start-up and every instrument or group change refuse an anonymous minimum below 1 or above `max-dealers`, and one above 1 under `ANONYMOUS` with a FIRST_RESPONSE window (W-4).

### Rule RF-LC — RFQ Lifecycle

#### RFQ Session States

| State | Meaning |
|-------|---------|
| `OPEN` | `QuoteRequest` accepted; dealers invited; window is accepting quotes |
| `QUOTES_PRESENTED` | Window closed; surviving tradeable quotes forwarded to requester |
| `NEGOTIATING` | Requester sent a `COUNTER` `QuoteResponse`; awaiting dealer's updated quote |

*As built (T-0357, design "Counters").* A counter moves OPEN (under `LIVE`, on a quote shown) or QUOTES_PRESENTED to NEGOTIATING, and its end back to OPEN while quoting is open, else QUOTES_PRESENTED: a re-quote, a decline, the reply window, the countered quote withdrawn, passed or expired. NEGOTIATING ends by a trade (the dealer's accept, or a hit on another quote), the requester's pass, the venue ending the RFQ, or no tradeable quote left; the window timer does not end it. A requester's QuoteCancel is refused (ADR 047).
| `EXECUTED` | Requester accepted a quote; trade completed |
| `EXPIRED` | Window closed with zero tradeable active quotes; or all quotes withdrawn, passed, or expired |
| `CANCELLED` | Requester sent `QuoteCancel` (35=Z) or `QuoteResponse` with `QuoteRespType=PASS` |

```mermaid
stateDiagram-v2
    [*] --> OPEN : QuoteRequest received
    OPEN --> QUOTES_PRESENTED : ">=1 tradeable quote at close"
    OPEN --> EXPIRED : "0 tradeable quotes at close"
    OPEN --> EXPIRED : "all dealers terminal before timer"
    OPEN --> CANCELLED : QuoteCancel
    OPEN --> CANCELLED : PASS

    QUOTES_PRESENTED --> EXECUTED : HIT_LIFT
    QUOTES_PRESENTED --> NEGOTIATING : COUNTER
    QUOTES_PRESENTED --> CANCELLED : "PASS or QuoteCancel"

    NEGOTIATING --> QUOTES_PRESENTED : dealer updates quote
    NEGOTIATING --> QUOTES_PRESENTED : "neg timer fires, >=1 quote remains"
    NEGOTIATING --> EXECUTED : "HIT_LIFT (other dealer)"
    NEGOTIATING --> CANCELLED : "QuoteCancel or PASS"
    NEGOTIATING --> EXPIRED : "neg timer fires, 0 quotes remain"
    NEGOTIATING --> EXPIRED : "window timer fires"

    EXECUTED --> [*]
    EXPIRED --> [*]
    CANCELLED --> [*]

    OPEN : OPEN (window: W-1..W-4)
```

A requester may send `QuoteCancel` (35=Z) at any time while `OPEN`, `QUOTES_PRESENTED`, or `NEGOTIATING`, moving the RFQ immediately to `CANCELLED`. From `NEGOTIATING`, the requester may also send `QuoteRespType=Pass` to cancel, or `HIT_LIFT` against any other dealer's `ACTIVE_TRADEABLE` quote to execute immediately without waiting for the counter-response.

**Eager EXPIRED on all-dealers-terminal:** if all invited dealers reach a terminal per-dealer state (`PASSED`, `WITHDRAWN`, or `QUOTE_EXPIRED`) before the window timer fires, and no `ACTIVE_INDICATIVE` or `ACTIVE_TRADEABLE` quotes remain, the RFQ moves immediately to `EXPIRED` without waiting for the timer. The requester receives `QuoteStatusReport` (35=AI) with `Text="All dealers have passed or withdrawn"`. This prevents an RFQ from sitting in `OPEN` with no possibility of receiving quotes until the timer expires naturally.

**RFQ acceptance acknowledgement:** Upon processing a `NEW_RFQ` command, the RFQ engine emits a `QuoteStatusReport` (35=AI) to the requester with `QuoteStatus=16 (Active)` acknowledging that the RFQ has been accepted and the quote window is open. This confirms to the requester that the RFQ is live before any dealer quotes arrive. **Note:** `QuoteStatus=16` is also used for counter-price relay and COVER notification; see the `QuoteStatus=16` disambiguation table in [`api-contracts.md` §RFQ Key FIX Fields tag 297](../../system/api-contracts.md) for how clients must distinguish these by `QuoteID` presence and `Text` value (sequencing risk).

**Dealer invitation notification:** Upon processing a `NEW_RFQ` command, the RFQ engine emits a `QuoteStatusReport` (35=AI) to each invited dealer with `QuoteStatus=10 (Pending)`, `Text="Invitation to quote"`, and `QuoteReqID` (tag 131) set to the RFQ session identifier. This notifies the dealer that a quote window has opened for their response. **FIX certification note:** There is no standard FIX 4.4 "Invited" `QuoteStatus` value; `QuoteStatus=10 (Pending)` is used as the closest semantically appropriate standard value and must be documented in FIX certification materials.

#### Quote States (per-dealer, within an OPEN or NEGOTIATING RFQ)

Each dealer's participation state is tracked independently:

| State | Meaning | Transitions out |
|-------|---------|-----------------|
| `INVITED` | Dealer has been sent a `QuoteStatusReport (QuoteStatus=10 Pending)` invitation but has not yet submitted a quote or passed | → `ACTIVE_INDICATIVE` or `ACTIVE_TRADEABLE` on first `Quote` (35=S) submission; → `PASSED` on `QuoteStatus=11 (Pass)` signal; → terminal on RFQ expiry, cancellation, execution, or dealer CoD |
| `ACTIVE_INDICATIVE` | Submitted with `QuoteType=0 (Indicative)`; visible to requester but not executable | → `ACTIVE_TRADEABLE` when the dealer resubmits with `QuoteType=1` or `2` (mid-session update, subject to Rule Q-S-2); → `WITHDRAWN` on `QuoteCancel`; → terminal state on RFQ expiry, cancellation, or dealer CoD |
| `ACTIVE_TRADEABLE` | Submitted with `QuoteType=1` or `2 (Tradeable/Restricted Tradeable)`; eligible for execution | → `COUNTERED` when the requester sends a `COUNTER` referencing this quote; → `WITHDRAWN` on `QuoteCancel`; → terminal state on RFQ expiry, cancellation, or dealer CoD |
| `COUNTERED` | Dealer has received a counter from the requester; awaiting dealer's updated quote. Only one dealer per RFQ may be in `COUNTERED` state at a time. | → `ACTIVE_TRADEABLE` when the dealer replies with an updated `Quote` (35=S); → `ACTIVE_TRADEABLE` when the requester rejects the counter or the negotiation timer expires without acceptance (the dealer's quote reverts to `ACTIVE_TRADEABLE`); → `WITHDRAWN` / `EXPIRED` on dealer CoD or RFQ terminal event |
| `PASSED` | Dealer explicitly passed; excluded from this RFQ; cannot resubmit | Terminal — no further transitions |
| `WITHDRAWN` | Dealer sent `QuoteCancel` (35=Z) for this quote | Terminal — no further transitions |
| `QUOTE_EXPIRED` | Quote's `ValidUntilTime` passed: before the window closed, or after it under quote life `PAST_CLOSE` (T-0361) | Terminal — no further transitions |

**As implemented (T-0303, eager expiry).** While quoting is open, the RFQ ends as soon as every invited dealer has passed, withdrawn or let its quote expire and no quote is live. The requester is told `QuoteStatus=7`, `Text="No quotes"`; the dealers are not told again. Only the dealers logged on when the RFQ opens are invited (api-contracts, 10).

### Rule W-1 — Timer-Based Window

The window closes after `timerSeconds` seconds from when the `QuoteRequest` is received. If the requester includes `ExpireTime` (tag 126) in the request, that value overrides the global timer, capped at `market.rfq.quote-window.max-timer-seconds`. A `Quote` (35=S) arriving after the window closes is rejected with `QuoteStatusReport` (35=AI, `QuoteStatus=5 (Rejected)`, `QuoteRejectReason=0 (Other)`, `Text="Quote window has closed"`). **Note:** FIX 4.4 tag 300 value `4` = `InsufficientCredit`, not `TooLateToEnter`; the correct value for late submissions is `0 (Other)` with a descriptive `Text` field.

**As implemented (T-0303).** `ExpireTime` (126, in the `NoRelatedSym` group) sets the close for every window type, capped at `market.rfq.quote-window.max-timer-seconds` (default 120 since T-0304; was 300) from the request; the acknowledgement and the invitations carry the close. An `ExpireTime` already past is refused with `QuoteRequestReject` 658=4 (Too Late to Enter); one that is not a UTCTimestamp with 658=99. Times are on the venue's clock.

**As built (T-0361).** `market.rfq.quote-window.min-timer-seconds` (default 0, none) is the shortest window an `ExpireTime` may give dealers: one closer to the request is raised to it, as one beyond the maximum is cut to the maximum; neither is refused, and the acknowledgement's `ExpireTime` gives the close the venue set. A request without `ExpireTime` keeps the instrument's window. An `ExpireTime` already past is still refused 658=4. The minimum bounds the time the `ExpireTime` sets, not quoting itself: a FIRST_RESPONSE or MIN_DEALER window still closes early. Start-up refuses a negative minimum, one above `max-timer-seconds`, and a `list.quote-window-seconds` below it (Rule LS-4). Feature 011 design "Timers set by the requester and the dealer".

### Rule W-2 — Minimum-Dealer Threshold

The window closes immediately once `minDealerCount` dealers have submitted an `ACTIVE_TRADEABLE` quote. Indicative-only quotes (`ACTIVE_INDICATIVE`) are not counted toward the threshold; only firm, executable quotes trigger early closure. A timer acts as the outer bound; the window closes no later than the timer, even with fewer than `minDealerCount` tradeable responses.

**Startup warning — unreachable threshold:** If `market.rfq.quote-window.min-dealer-count` exceeds the number of eligible dealers for any instrument (i.e., the per-instrument `dealers` allowlist size, or the total count of `DEALER`-role participants if no per-instrument allowlist is configured), a `WARN` log entry is emitted at startup per affected instrument. This configuration is not invalid — W-2 always falls back to the window timer — but operators should be aware that the early-close threshold is effectively unreachable for that instrument and the window will always expire at the timer boundary.

**Startup warning — min-dealer-count=1 with multi-dealer instrument:** If `market.rfq.quote-window.min-dealer-count=1` is configured for any instrument whose eligible dealer count is greater than 1, a `WARN` log entry is emitted at startup: `"quote-window.min-dealer-count=1 for instrument {instrumentId} with {n} eligible dealers — W-2 will close on the first tradeable quote, equivalent to W-4 (FIRST_RESPONSE); consider using quote-window-type=FIRST_RESPONSE explicitly if single-response close is intended."` This warns operators that the window will close as soon as any single dealer responds with a tradeable quote, terminating the competitive collection process before most invited dealers have had an opportunity to respond.

**As implemented (T-0304).** The threshold is `market.rfq.quote-window.min-dealers` (default 2; `min-dealer-count` is refused at start-up naming it), per instrument or group too (Feature 033). Both warnings are logged for each instrument whose window type is `MIN_DEALER`, as "quote-window.min-dealers=…", counting its eligible dealers as "Configuration" gives them.

**Eager EXPIRED takes precedence:** The Eager EXPIRED rule (Rule RF-LC) applies in W-2 mode. If all invited dealers reach a terminal per-dealer state (`PASSED`, `WITHDRAWN`, or `QUOTE_EXPIRED`) before either the `minDealerCount` threshold or the outer timer fires, the RFQ immediately transitions to `EXPIRED`. Both the minimum-dealer threshold and the timer are superseded by the all-dealers-terminal condition.

### Rule W-3 — Requester-Controlled Close

The window remains open until the requester sends `QuoteResponse` (35=AJ) with `QuoteRespType` other than `4 (Cover)` or `6 (Pass)`, or `QuoteCancel` (35=Z). A `QuoteResponse` with `QuoteRespType=4 (Cover)` is informational only (see TE-7) and does not close the window. A maximum timer still applies as a safety bound.

**PASS takes precedence over W-3 window-close:** A `QuoteResponse` with `QuoteRespType=6 (Pass)` while `OPEN` in W-3 mode does not trigger the window-close transition. PASS is a terminal cancellation signal — it moves the RFQ directly to `CANCELLED` per Rule TE-6. The W-3 window-close logic (→ `QUOTES_PRESENTED`) does not apply when the triggering `QuoteResponse` carries `QuoteRespType=6`.

**Eager EXPIRED takes precedence:** The Eager EXPIRED rule applies in all window strategies, including W-3. If all invited dealers reach a terminal per-dealer state (`PASSED`, `WITHDRAWN`, or `QUOTE_EXPIRED`) before the requester acts, the RFQ immediately transitions to `EXPIRED` regardless of the W-3 window being open. The requester cannot act on an RFQ where no dealers remain active.

**As implemented (T-0303).** The window is open until the requester accepts or passes, capped at `max-timer-seconds` as the safety bound. Under `LIVE` presentation (the default) the requester sees each quote as it arrives and may accept one at once, which ends the RFQ; under `SEALED` it sees none before the safety bound. Set per instrument or group as the window type `REQUESTER_CLOSE` (Feature 033). Under AUTO_BEST, where the requester may not accept, the window closes at the safety bound unless every dealer is done sooner.

### Rule W-4 — First-Response (Single-Dealer Only)

Applicable only when the `QuoteRequest` targets exactly one dealer. The window closes immediately upon receipt of the dealer's `Quote` (35=S) or `PASS` signal.

W-4 is only valid when the `QuoteRequest` targets a single dealer (one entry in `NoRelatedSym` dealer list or a single-dealer RFQ). A `QuoteRequest` with W-4 that targets multiple dealers is rejected at the session layer with `QuoteRequestReject` (35=AG), `QuoteReqRejReason=99`, `Text="FIRST_RESPONSE window type requires a single-dealer RFQ"`.

**As implemented (T-0311).** The engine checks it when the RFQ opens, on the dealer firms it would invite: exactly one firm, named or because the instrument's list has one, is taken (its sessions all invited); more than one is refused as above. An ask-all request on a FIRST_RESPONSE instrument whose list spans several firms, or that has none, is therefore refused; start-up warns of such an instrument. A FIRST_RESPONSE instrument with a `dealers-per-request` minimum above 1 is refused at start-up and on every runtime change.

**As implemented (T-0379).** A request that names dealers is checked on the firms it names, before the dealers logged on: naming more than one firm is refused as above, whoever is logged on. An ask-all request is still checked on the firms it would invite. On a list, a line naming more than one firm refuses the list (Rule LS-6).

**W-4 + PASS simultaneous event:** If a PASS command from the sole dealer arrives at the exact moment the W-4 window-close condition is met (i.e., the same Quote that would trigger W-4 close is PASS'd), the Eager EXPIRED rule applies: zero `ACTIVE_TRADEABLE` quotes remain after the PASS, so both the window-close and the PASS are collapsed into a single `EXPIRED` transition. The RFQ moves directly from `OPEN` to `EXPIRED` without passing through `QUOTES_PRESENTED`. No duplicate EXPIRED event is produced.

> **Note:** W-4 + PASS (all participating dealers have passed) is processed as a single EXPIRED transition via the Eager EXPIRED rule. Both conditions contribute to the same state machine transition; no duplicate EXPIRED event is emitted.

**AUTO_BEST + W-4 interaction:** For `execution-mode=AUTO_BEST` combined with W-4 (`FIRST_RESPONSE`), receipt of the dealer's `Quote` triggers (a) window close and (b) AUTO_BEST execution in a single atomic processing step on the RFQ engine thread. There is no window during which further quotes could arrive; the first response is both the window-close trigger and the selection input.

### Rule Q-S-1 — Quote Within Window

A dealer may only submit a `Quote` (35=S) while the RFQ is `OPEN` or `NEGOTIATING`. Submission after the window closes is rejected with `QuoteStatusReport` (35=AI, `QuoteStatus=5 (Rejected)`, `QuoteRejectReason=0 (Other)`, `Text="Quote window has closed"`).

During `QUOTES_PRESENTED`, quote submissions and updates are rejected with `QuoteStatusReport` (35=AI, `QuoteStatus=5 (Rejected)`, `QuoteRejectReason=0 (Other)`, `Text="Quote window has closed"`); quotes are frozen at the values they held at window close. The `NEGOTIATING` exception applies only when the RFQ has explicitly entered that state via a `COUNTER` command.

*As built (T-0357).* While negotiating, quotes are taken from the other dealers only while quoting is still open, and from the countered dealer as its re-quote whether or not it is; "a dealer whose quote is not countered may update it during NEGOTIATING" (Q-S-2) is not built once quoting has closed.

**`QuoteRejectReason` (tag 300) values used for `QuoteStatus=5` rejections:**

| `QuoteRejectReason` | Scenario |
|---------------------|----------|
| `0 (Other)` | Dealer not in per-instrument allowlist; quote from a `REQUESTER`-only participant; quote submitted after window closes; quote submitted while `QUOTES_PRESENTED`. **Note:** tag 300 value `9 (NotAuthorizedToQuoteSecurity)` belongs to tag 658 (`QuoteRequestRejectReason`) and must not be used in `QuoteStatusReport` — use `0 (Other)` for all authorization failures per `api-contracts.md`. FIX 4.4 tag 300 value `4` = `InsufficientCredit` (not `TooLateToEnter`); this system does not emit value `4`. |
| `5 (UnknownQuote)` | Quote update references a `QuoteID` not known to this RFQ |
| `6 (DuplicateQuote)` | Dealer submits a second quote when `allow-dealer-quote-update=false` |

Dealer authorization (Rule RF-4) is re-validated at quote submission time. If a dealer's authorization was revoked between invitation and quote submission, the quote is rejected with BusinessMessageReject, Text='Dealer not authorized for this instrument'. The RFQ continues with remaining authorized dealers.

### Rule Q-S-2 — Single Active Quote Per Dealer Per RFQ

A dealer may have only one active quote per RFQ at a time. A second `Quote` from the same dealer replaces the first if `market.rfq.allow-dealer-quote-update=true`; otherwise rejected with `QuoteStatusReport` (35=AI, `QuoteStatus=5 Rejected`). A dealer who has `PASSED` cannot resubmit a quote for the same RFQ. A dealer whose quote is not in COUNTERED state (i.e., is in ACTIVE_TRADEABLE or ACTIVE_INDICATIVE) may continue to update their quote during NEGOTIATING. Quote updates from non-COUNTERED dealers are processed normally; the NEGOTIATING state imposes no restriction on active-quote dealers.

**As implemented (T-0303).** `market.rfq.allow-dealer-quote-update` (default `true`, was hard-wired off) lets a dealer's new Quote, with a new QuoteID, replace its live one. The requester is told the old quote was removed (`QuoteStatus=6`, `Text="Quote revised by the dealer"`) and shown the new one when it sees quotes.

### Rule Q-S-3 — Quote Withdrawal

A dealer withdraws a quote by sending `QuoteCancel` (35=Z). The quote moves to `WITHDRAWN`; the dealer receives `QuoteStatusReport` (35=AI) confirming the withdrawal. If no `ACTIVE_TRADEABLE` quotes remain, the RFQ moves to `EXPIRED`.

A dealer `QuoteCancel` (35=Z) during `QUOTES_PRESENTED` state is permitted. If the cancelled quote was the last `ACTIVE_TRADEABLE` quote and no other `ACTIVE_TRADEABLE` quotes remain, the RFQ transitions to `EXPIRED` immediately (the requester can no longer trade).

**Withdrawal during `NEGOTIATING` state:** A dealer `QuoteCancel` (35=Z) arriving while the RFQ is in `NEGOTIATING` state is permitted for any dealer whose quote is in `ACTIVE_TRADEABLE` or `ACTIVE_INDICATIVE` state. If, after the withdrawal, zero `ACTIVE_TRADEABLE` quotes remain outside of the `COUNTERED` dealer's quote, the RFQ transitions to `EXPIRED`. The dealer in `COUNTERED` state receives terminal cleanup per Rule TC item 1 (`QuoteStatus=7 (Expired)`); the cancelling dealer receives `QuoteStatusReport` (35=AI) confirming the withdrawal. **Note:** A dealer in `COUNTERED` state cannot cancel their own quote while in that state — the outstanding counter takes precedence. A `QuoteCancel` from the COUNTERED dealer during `NEGOTIATING` is rejected with `BusinessMessageReject` (35=j), `Text="Cannot withdraw a quote while counter is outstanding"`.

*As built (T-0357).* The countered dealer may withdraw its quote; the counter ends with it. The RFQ ends only when no tradeable quote is left, the countered one counting while it stands.

### Rule Q-S-4 — Dealer Pass

A dealer explicitly declines to quote by sending a `Quote` (35=S) with `QuoteStatus=11 (Pass)`. The dealer's state for this RFQ moves to `PASSED`. The dealer:
- Receives `QuoteStatusReport` (35=AI, `QuoteStatus=11 Pass`) confirming the pass
- Cannot resubmit a quote for this RFQ
- Is excluded from quote presentation and post-execution notifications

**As implemented (T-0303, ADR 047).** A dealer passes with `QuoteRequestReject` (35=AG), the venue's `QuoteReqID` and `QuoteRequestRejectReason=10` (Pass); another reason is refused (`BusinessMessageReject` 380=0). No message acknowledges a pass. A live quote of the dealer's is withdrawn, the requester told (`QuoteStatus=6`, `Text="The dealer passed"`) when it was shown it; a later quote is refused (`QuoteStatus=5`).

### Rule Q-S-5 — Two-Sided Quotes

Dealers may provide a two-sided quote (bid and ask) or a one-sided quote matching the side of the original request. A one-sided quote on the opposite side to the request is rejected.

For a directional (one-sided) RFQ, two-sided dealer quotes are accepted; only the price field matching the RFQ side is used; the opposite-side price is ignored at the engine level. This follows Tradeweb/MarketAxess convention.

**As implemented (T-0302).** A quote must carry the price the requester trades on: OfferPx for a buyer, BidPx for a seller, both for a two-way request. A quote without it, or with it at 0, is refused with QuoteStatusReport `QuoteStatus=5`, `Text="OfferPx is required: the requester buys"` (or `"BidPx is required: the requester sells"`, `"Both BidPx and OfferPx are required"`). An acceptance never executes at a price of 0: the engine refuses it, `Text="The quote has no price on the side the requester trades"`.

**As built (T-0312, RQ-12).** A two-way request (no Side) still needs both prices on every quote, a re-quote answering a counter included: the requester chooses its side when it accepts, by its hit's or counter's Side (54), and trades at the offer for a buy, at the bid for a sell (until T-0312 every acceptance of a two-way request traded at the bid). Feature 011 design "Two-way requests and size disclosure".

### Rule Q-S-6 — Per-Quote ValidUntilTime

**Superseded in part by T-0361:** the constraint below holds only under quote life `END_AT_CLOSE`; under `PAST_CLOSE`, the default, a `ValidUntilTime` after the close is taken (see "As built (T-0361)" below).

A dealer may include `ValidUntilTime` (tag 62) to specify when their individual quote expires. The constraint is:

```
dealerValidUntilTime <= windowCloseTime
```

If `dealerValidUntilTime > windowCloseTime`, the `Quote` is rejected with `QuoteStatusReport` (35=AI, `QuoteStatus=5 Rejected`) indicating the validity period exceeds the window.

If `dealerValidUntilTime <= windowCloseTime`, the engine tracks expiry: when the time passes, the quote moves to `QUOTE_EXPIRED` and the dealer receives `QuoteStatusReport` (35=AI) with `QuoteStatus=7 (Expired)`. If no `ValidUntilTime` is present, the quote remains active until the window closes, is withdrawn, or the dealer passes.

A dealer whose quote has reached `QUOTE_EXPIRED` state (individual quote expiry, not window close) may re-submit a new `Quote` for the same RFQ while the window remains `OPEN`. The new quote is treated as a fresh submission with a new `QuoteID`; the expired quote entry is replaced. Re-submission is only permitted in `OPEN` state; if the quote expires while the RFQ is in `QUOTES_PRESENTED` or `NEGOTIATING` state, the dealer may not re-submit — the `Quote` (35=S) will be rejected per Rule Q-S-1 as quote collection has ended.

**Tie-breaking precedence when `dealerValidUntilTime == windowCloseTime`:** The window-close event takes precedence. The quote is considered active until the window closes; the window-close processing runs first. The quote is included in the `QUOTES_PRESENTED` set as `ACTIVE_TRADEABLE` (not `QUOTE_EXPIRED`), and then expires.

**Implementation invariant** (as built, T-0361; the invariant first written here, that the window close cancels the per-quote expiry timers, was never built): timers at the same deadline fire by type, the window close before a quote expiry, so the tie keeps the quote for the close. No timer is cancelled: one that finds its quote or RFQ gone does nothing.

**`PerQuoteExpiryMonitor` events in all RFQ states:** `PerQuoteExpiryMonitor` events (`QUOTE_EXPIRED_EARLY`) are processed in all non-terminal RFQ session states: `OPEN`, `QUOTES_PRESENTED`, and `NEGOTIATING`. In `NEGOTIATING` state, the following cases apply:

- **Expiring quote is not the COUNTERED dealer's quote:** The quote moves to `QUOTE_EXPIRED`; the dealer receives `QuoteStatusReport` (35=AI) with `QuoteStatus=7 (Expired)`. The RFQ remains in `NEGOTIATING` — the countered dealer's quote is unaffected. If, after this expiry, ≥1 `ACTIVE_TRADEABLE` quote remains (excluding the COUNTERED quote), no further state change occurs. If zero `ACTIVE_TRADEABLE` quotes remain (excluding the COUNTERED quote), the window timer becomes the next natural backstop.
- **Expiring quote is the last `ACTIVE_TRADEABLE` and the targeted dealer's quote is in `COUNTERED` state:** Zero `ACTIVE_TRADEABLE` quotes remain after the expiry. The RFQ transitions to `EXPIRED`. The targeted dealer's `COUNTERED` quote receives terminal cleanup per Rule TC (the targeted dealer receives `QuoteStatusReport` with `QuoteStatus=7 (Expired)`). The RFQ does not wait for the negotiation or window timer — zero tradeable quotes means the requester has nothing to act on regardless of the counter outcome.

**As implemented (T-0303).** `ValidUntilTime` (62) is read. One already past is refused (`"ValidUntilTime (62) has passed"`), and so is one later than the RFQ's close while quoting is open (`"ValidUntilTime (62) is after the RFQ's ExpireTime"`). When it passes, the dealer is told `QuoteStatus=7`, and so is the requester if it was shown the quote. An acceptance at or after it is refused even if the timer has not fired yet. The presented quote carries it.

**As built (T-0361).** Whether a `ValidUntilTime` may fall after quoting's close is the instrument's **quote life**, `market.rfq.quote-life`, resolved instrument → group → venue when each RFQ opens and kept for its life. Under `PAST_CLOSE` (the default) it is taken: the quote ends at it, or with the RFQ if that comes first, and when it passes the dealer is told `QuoteStatus=7`, and the requester when it was shown the quote, also after the close; the RFQ ends ("All quotes expired") when no tradeable quote is left. Under `END_AT_CLOSE` one after the close while quoting is open is refused, as before T-0361. A quote's expiry timer is armed at its `ValidUntilTime` or `max-timer-seconds` ahead, whichever comes first, and armed again until the `ValidUntilTime` passes. Feature 011 design "Timers set by the requester and the dealer".

### Rule QT-1 — QuoteType Specification Policy

`market.rfq.quote-type.require-dealer-specification` (boolean, default `false`) controls whether dealers must include `QuoteType` (tag 537):

- `true`: A `Quote` omitting `QuoteType` is rejected with `QuoteStatusReport` (35=AI, `QuoteStatus=5 Rejected`); `Text="QuoteType required"`
- `false`: An absent `QuoteType` is assigned the configured default value from `market.rfq.quote-type.default-value` (one of `INDICATIVE` or `TRADEABLE`; default: `TRADEABLE`)

**Startup FATAL — INDICATIVE default + AUTO_BEST:** If `market.rfq.quote-type.default-value=INDICATIVE` and `market.rfq.execution-mode=AUTO_BEST` are configured together, `MarketConfigValidator` emits a FATAL at startup: `'execution-mode=AUTO_BEST requires at least one tradeable quote; quote-type.default=INDICATIVE means all quotes are indicative by default. AUTO_BEST will never execute. Configure quote-type.default=TRADEABLE or use execution-mode=EXPLICIT.'` This combination is rejected rather than silently degrading to a non-executing state.

If the dealer includes `QuoteType` (tag 537) explicitly in the `Quote` (35=S) message, that value takes precedence over the per-instrument or global configured default. The engine validates that the submitted `QuoteType` value is a permitted value (0=Indicative or 1=Tradeable); any other value causes the quote to be rejected with `QuoteStatusReport` (35=AI, `QuoteStatus=5`, `QuoteRejectReason=0 (Other)`).

> **Note:** If the dealer includes `QuoteType` (tag 537) explicitly in the `Quote` (35=S) message, that value takes precedence over the configured default for the instrument. The `FIXTranslator` passes the explicit `QuoteType` through to the RFQ engine without substitution.

**What the request asks for (T-0342).** A `QuoteRequest` (35=R) may carry `QuoteType` (537): 1 (Tradeable) asks for firm quotes only, and 0 (Indicative) lets dealers send indicative quotes as well. A request without it asks for what `market.rfq.quote-type.request-default` says (`TRADEABLE`, the default, or `INDICATIVE`); any other value is refused (`QuoteRequestReject`, 658=99). The invitation carries what was asked for. Under a request for tradeable quotes, a quote that is indicative, whether the dealer said so or `default-value` made it so, is refused: `QuoteStatusReport` (35=AI, `QuoteStatus=5`), `Text="Indicative quote refused: the request asked for tradeable quotes (QuoteType 1)"`. Under a request for indicative quotes it is taken, shown with `QuoteType=0`, and cannot be accepted (QT-2). Start-up warns of `default-value=INDICATIVE` with `request-default=TRADEABLE`, under which every quote without QuoteType is refused on a request that names none. Before T-0342 the request's QuoteType was not read, and an indicative quote was taken under any request.

**`QuoteType=2 (RestrictedTradeable)` scope note:** `QuoteType=2` is fully supported and treated identically to `QuoteType=1 (Tradeable)` for all matching, ranking, and execution purposes. The `Restricted` designation is forwarded to the requester in the `QuoteStatusReport` presentation so the requester can see the dealer's intended characterisation, but the RFQ engine applies no additional restrictions beyond those that apply to `QuoteType=1`.

### Rule QT-2 — Only Tradeable Quotes Are Executable

`ACTIVE_INDICATIVE` quotes are forwarded to the requester for informational purposes only. They exist only on a request that asked for indicative quotes (QT-1, T-0342). If the requester attempts to `HIT_LIFT` an indicative quote, the `QuoteResponse` is rejected with `QuoteStatusReport` (35=AI); `Text="Quote is indicative only"`.

When the window closes:
- **>=1 `ACTIVE_TRADEABLE` quote**: RFQ moves to `QUOTES_PRESENTED`; all active quotes (both types) are delivered with `QuoteType` visible
- **0 `ACTIVE_TRADEABLE` quotes**: RFQ moves to `EXPIRED`; requester receives `QuoteStatusReport`; `Text="No tradeable quotes received"`

**All-INDICATIVE expiry:** if the window timer fires and all active quotes are ACTIVE_INDICATIVE with none ACTIVE_TRADEABLE, the RFQ expires with QuoteStatusReport (35=AI, QuoteStatus=7, Text='No tradeable quotes received').

A requester `COUNTER` command targeting a quote in `ACTIVE_INDICATIVE` state is rejected with `QuoteStatusReport` (35=AI), `QuoteStatus=5 (Rejected)`, `Text="Cannot counter an indicative quote; quote must be in ACTIVE_TRADEABLE state"`.

### Rule QP-1 — Quote Ranking

When the window closes, `ACTIVE_TRADEABLE` quotes are ranked by the configured `quoteSelectionStrategy`:

| Strategy | Ranking |
|----------|---------|
| `BEST_PRICE` | Best price for the requested side; ties broken by quote submission time |
| `BEST_PRICE_AND_SIZE` | Best price first; among equal prices, largest quantity wins |
| `WEIGHTED` | Weighted composite score: `score = (priceWeight × normalizedPrice) + (sizeWeight × normalizedSize)`. Price and size are each linearly scaled to [0,1] across the current quote set; for buy-side requests, lower price scores higher (normalization is inverted). Configured via `market.rfq.quote-selection.weighted.price-weight` and `market.rfq.quote-selection.weighted.size-weight`. The WEIGHTED strategy has no per-instrument weight override; `price-weight` and `size-weight` are global settings that apply uniformly to all instruments. Operators requiring per-instrument weighting must configure separate RFQ engine instances. |

> **Note (WEIGHTED normalization timing):** `normalizedPrice` and `normalizedSize` are computed once at window close over the final quote set. Mid-window quote updates do not trigger re-scoring of previously submitted quotes. This ensures a late large-quantity quote does not retroactively penalize early small-quantity quotes on the size dimension.

> **Note (WEIGHTED + DEALER_QUANTITY size normalization):** When `quantity-matching=DEALER_QUANTITY`, `normalizedSize` is computed from each dealer's **quoted quantity**, not capped to the requested quantity. A dealer quoting 10× the requested quantity will score higher on the size dimension than a dealer quoting exactly the requested quantity, even if both would execute at the same effective fill. This is internally consistent with `DEALER_QUANTITY` semantics (the ranking reflects the dealer's willingness to trade) but may surprise operators expecting size scoring to reflect coverage of the requested quantity. Operators who want `normalizedSize` to reflect how much of the request is met should use `quantity-matching=MINIMUM` with `WEIGHTED` — under `MINIMUM`, each dealer's effective execution quantity is `min(quotedQty, requestedQty)`, so size scoring converges once a dealer covers the full request.

`ACTIVE_INDICATIVE` quotes are appended after all tradeable quotes in the ranked list.

**Zero tradeable quotes:** If zero `ACTIVE_TRADEABLE` quotes exist at window close (all quotes are `ACTIVE_INDICATIVE` or all dealers have withdrawn), the RFQ expires before QP-1 is applied. The condition `≥1 ACTIVE_TRADEABLE quote` is a precondition for `QUOTES_PRESENTED`; the window-close handler moves directly to `EXPIRED` if this condition is not met.

> **Note:** If zero `ACTIVE_TRADEABLE` quotes exist at window close, the RFQ expires before QP-1 is applied. QP-1 operates only when at least one `ACTIVE_TRADEABLE` quote exists.

### Rule QP-2 — Quote Presentation to Requester

All active quotes are forwarded as `QuoteStatusReport` (35=AI) messages, one per quote, in ranked order. Dealer identities are filtered through the configured `AnonymizationStrategy`:

| Strategy | Dealer identity in QuoteStatusReport |
|----------|--------------------------------------|
| `FULL_DISCLOSURE` | Dealer `SenderCompID` visible |
| `ANONYMOUS` | Replaced with opaque `QuoteID`; never revealed |
| `POST_TRADE` | Hidden during selection; revealed in `ExecutionReport` after trade |

Each `QuoteStatusReport` presentation message echoes the dealer's original `ValidUntilTime` (tag 62) if the dealer provided one, enabling the requester to assess quote freshness before responding. If the dealer did not include `ValidUntilTime`, the field is omitted from the presentation message.

**As implemented (T-0302, ADR 047).** The requester is shown each live quote as a `Quote` (35=S), not a QuoteStatusReport: its own QuoteReqID, the venue's QuoteID (`Q` and digits), the instrument, BidPx, OfferPx, BidSize, OfferSize, QuoteType and ValidUntilTime where the quote has one. Indicative quotes are shown with `QuoteType=0` and cannot be accepted (QT-2). The requester accepts only by the venue's QuoteID; the dealer's own QuoteID names nothing to it. Quotes are shown when quoting closes; `LIVE` presentation (each quote as it arrives) is RQ-3. T-0313 (Rule RF-AN): under `FULL_DISCLOSURE` the Quote names the dealer's firm in Parties (453), PartyRole 35, not its SenderCompID; under `ANONYMOUS` and `POST_TRADE` it names no one, and there is no opaque dealer id (the venue's QuoteID names the quote).

### Rule QP-3 — Requester Selects Any Tradeable Quote

The requester may accept any `ACTIVE_TRADEABLE` quote by its `QuoteID`, not just the best-ranked one.

### Rule TE-1 — Explicit Acceptance (EXPLICIT mode)

If `market.rfq.execution-mode=EXPLICIT` (default), the requester sends `QuoteResponse` (35=AJ) with `QuoteRespType=1 (HIT_LIFT)` referencing a `QuoteID`. The engine:

1. Verifies the quote is `ACTIVE_TRADEABLE` and `ValidUntilTime` has not passed
2. Determines the execution quantity per the `quantity-matching` policy (TE-4)
3. Executes the trade at the quoted price and the determined execution quantity
4. Sends `ExecutionReport` (35=8, `ExecType=Trade`) to both requester and winning dealer
4. Notifies non-selected dealers per TE-5

T-0308: before step 3 both sides' risk is checked (Rule RK); a refusal answers the acceptance and nothing trades.

### Rule TE-2 — Auto-Best Execution (AUTO_BEST mode)

If `market.rfq.execution-mode=AUTO_BEST`, when the window closes the system automatically executes against the top-ranked `ACTIVE_TRADEABLE` quote (T-0308: the top-ranked whose trade passes both sides' risk checks, Rule RK-7). The requester and winning dealer each receive an `ExecutionReport`. Non-selected dealers are notified per TE-5.

**`QUOTES_PRESENTED` not reached in AUTO_BEST mode:** In `AUTO_BEST` mode the RFQ transitions from `OPEN` directly to `EXECUTED` when the window closes with at least one `ACTIVE_TRADEABLE` quote. The `QUOTES_PRESENTED` state is bypassed entirely — there is no manual selection step. `QUOTES_PRESENTED` is only entered in `EXPLICIT` mode. Accordingly, the selection timer (`TE-8`), `HIT_LIFT`, `COUNTER`, `COVER`, and `PASS` from the requester are not applicable in `AUTO_BEST` mode. **If the window closes (or the Eager EXPIRED condition fires) with zero `ACTIVE_TRADEABLE` quotes, the RFQ transitions to `EXPIRED` regardless of execution mode** — `AUTO_BEST` bypasses `QUOTES_PRESENTED` but does not bypass the zero-tradeable-quotes `EXPIRED` path. For example, in W-4 mode, if the sole dealer sends a `PASS`, the Eager EXPIRED rule fires and the RFQ moves `OPEN → EXPIRED` without visiting either `QUOTES_PRESENTED` or `EXECUTED`.

**As implemented (T-0303).** AUTO_BEST executes against the best tradeable quote whenever quoting closes, under every window type. Both sides get their ExecutionReports and the other dealers their notices, as for an explicit acceptance. The requester's fill carries its QuoteReqID as ClOrdID, since it sent no QuoteResponse. The requester is shown no quote, and its own acceptance is refused.

**As built (T-0312, RQ-12).** Under AUTO_BEST nothing can choose a two-way request's side, so a request without Side is refused: QuoteRequestReject 658=99, `Text="A two-way request needs the requester's acceptance: the venue executes against the best quote (AUTO_BEST)"`. On a list it is the line's refusal (Rule LS-2). Until T-0312 it opened and traded as a sell at the best bid.

### Rule TE-3 — Quote No Longer Valid at Acceptance

If `HIT_LIFT` references a `QuoteID` in state `WITHDRAWN`, `PASSED`, or `QUOTE_EXPIRED`, the response is rejected with `QuoteStatusReport` (35=AI); `Text="Quote no longer active"`. The requester must select another quote or initiate a new RFQ.

### Rule TE-4 — Quantity Matching Policy

`market.rfq.quantity-matching` (enum, default `EXACT`) controls how quoted quantity is validated against requested quantity at both quote submission and execution time.

| Policy | Quote submission | Execution quantity | Use case |
|--------|-----------------|-------------------|----------|
| `EXACT` | Quoted quantity must equal requested quantity; quotes with a different quantity are rejected with `QuoteStatusReport` (35=AI, `QuoteStatus=5`), `Text="Quoted quantity must match requested quantity"` | Executes at the requested quantity (which equals quoted quantity) | Standardized lot sizes; dealers compete on price only |
| `DEALER_QUANTITY` | Quoted quantity may differ from requested quantity (dealer offers partial coverage or over-quotes) | Executes at the quoted quantity. The requester sees each dealer's quantity alongside their price and chooses which to accept. The requester may need to source the remainder elsewhere | Bond/credit markets with fragmented liquidity |
| `MINIMUM` | Quoted quantity may differ from requested quantity | Executes at `min(quotedQty, requestedQty)`. Over-quotes are capped at the requested quantity; under-quotes execute at the quoted quantity | FX-style venues; prevents over-execution while allowing partial coverage |

**Quote ranking interaction:** When `quantity-matching` is `DEALER_QUANTITY` or `MINIMUM` and `quoteSelectionStrategy=BEST_PRICE_AND_SIZE`, size ranking uses the effective execution quantity (i.e., the capped quantity for `MINIMUM` mode).

**AUTO_BEST interaction:** In `AUTO_BEST` mode with `DEALER_QUANTITY` or `MINIMUM`, the auto-selected best quote executes at its effective execution quantity. If the requester needs full coverage, `EXACT` mode should be used with `AUTO_BEST`.

**As built (T-0312, RQ-12).** A quote stating no size (no BidSize, OfferSize or OrderQty) is for the requested size under every policy, as api-contracts has always said; until T-0312 it was taken as 0 and refused ("Quoted quantity must match requested quantity" under `EXACT`, "Quoted quantity must be above 0" under the others). Where the instrument hides the size from dealers (`show-size-to-dealers: false`) under `EXACT`, a quote stating any size is refused, `QuoteStatus=5`, `Text="The size is not shown on this RFQ: quote without BidSize, OfferSize or OrderQty"`, the same whatever the size, so the size cannot be found by trying; under `DEALER_QUANTITY` and `MINIMUM` the dealer states the size it will trade. Status answers and the quote shown to the requester restate the sizes the dealer stated, none where it stated none. Start-up warns on an instrument hiding the size under `EXACT`.

**As built (T-0358, partial sizes; Feature 011 design "Partial sizes").**

1. **Each side on its own.** A quote's size on a side is its own BidSize or OfferSize, else its OrderQty, else none stated (the requested size). Each side the requester may take (a buy's offer, a sell's bid, both on a two-way request) is checked, ranked (`BEST_PRICE_AND_SIZE`, `WEIGHTED`) and traded on its own size; until T-0358 one size, OrderQty else the larger, stood for both sides.
2. **The minimum.** `market.rfq.min-quote-size` (per group `rfq-min-quote-size`, per instrument `rfq.min-quote-size`, resolved when the RFQ opens; 0, the default, none). Under `DEALER_QUANTITY` and `MINIMUM` a stated size below the quote's floor is refused, `QuoteStatus=5`, `Text="Quoted OfferSize n is below the minimum, f"` (BidSize, or OrderQty where the side's size is OrderQty). The floor is the minimum; with the size shown, the smaller of the minimum and the requested size, so a quote for the whole size asked is always taken. A side stating no size is never checked against it: with the size hidden, the refusal names only the minimum and the dealer's own size, and nothing tells a dealer the hidden size. A size of 0 or less sent in OrderQty or on a side the requester may take is refused, `Text="Quoted quantity must be above 0"` (a 0 was taken as no size until T-0358).
3. **The acceptance's size.** A hit's OrderQty (38), when sent, is the size traded: at most the quote's tradeable size on the side taken (the execution quantity of the table above), and at least the smaller of the minimum and that size, under every policy, `EXACT` included (the user, 2026-11-11). Refused by ExecutionReport 150=8, `Text="OrderQty (38) is above the quote's size, t"` or `"OrderQty (38) is below the minimum, f"`; the quote stays live. OrderQty of 0 or less is refused by the session layer, BusinessMessageReject 380=0, `"OrderQty (38) must be above 0"`. Without OrderQty the execution quantity of the table trades. Until T-0358 the hit's OrderQty was not read.
4. **A counter's size** is bounded the same way (Rule NEG); the dealer's accept trades it.
5. **The trade** is the size accepted on every report of it: both fills, the trade print, drop copy, positions, settlement, audit, the event feed and the best-execution record. The RFQ ends with the trade; the requester asks again for the rest.
6. Feature 004 Rule RF-5's unbuilt minimum (`rfq.min-qty`) is superseded by `min-quote-size`; RF-5's maximum and lot size are not built, so the RFQ path checks no lot size, MinQty or MaxQty.

### Rule TE-5 — Post-Execution Dealer Notification

Non-selected dealers (those with `ACTIVE_TRADEABLE` or `ACTIVE_INDICATIVE` state at execution) are notified based on config:

| Config | Message sent to non-selected dealers |
|--------|--------------------------------------|
| `market.rfq.done-away-notification=true` | `QuoteStatusReport` (35=AI) with `QuoteStatus=17 (Canceled)`, `Text="Done Away"` |
| `market.rfq.done-away-notification=false` (default) | `QuoteStatusReport` (35=AI) with `QuoteStatus=7 (Expired)` |

> **FIX certification note:** Both notification variants use `QuoteStatusReport` (35=AI). `QuoteResponse` (35=AJ) is a client-to-server message in FIX 4.4 and must not be sent by the server. When `done-away-notification=true`, `QuoteStatus=17 (Canceled)` is used — semantically correct because the dealer's quote was valid at execution time but the requester traded elsewhere; it was not expired. `QuoteStatus=7 (Expired)` is reserved for timer-based expiry only.

Dealers in `PASSED`, `WITHDRAWN`, or `QUOTE_EXPIRED` state receive no post-execution notification.

**Anonymization applied to DONE_AWAY:** As implemented (T-0313): a done-away notification names no one under any model; the winning dealer is never named to the losing dealers (what they learn is the dealer-feedback level, T-0314).

**Single-dealer RFQs:** For single-dealer RFQs, `done-away-notification=true` has no effect — there are no non-winning dealers to notify. The done-away notification is sent only to dealers whose quotes were presented but not selected; in a single-dealer RFQ, the sole dealer either wins (EXECUTED) or the RFQ expires (EXPIRED), and the dealer receives a terminal `QuoteStatusReport` in either case.

> **Note:** For single-dealer RFQs, `done-away-notification` has no effect — there are no non-winners to notify. The config key is accepted without error for single-dealer instruments but produces no notifications.

**Why `QuoteStatus=17 (Canceled)` for done-away notification:** `QuoteStatus=17` is used because the dealer's quote was active and valid at the time the requester executed with another dealer — it was not expired by a timer. `QuoteStatus=7 (Expired)` is reserved for timer-based expiry (`ValidUntilTime` elapsed or window close with no trade). Using `QuoteStatus=7` for done-away conflates two operationally distinct events and breaks dealer OMS systems that track expiry vs. done-away metrics by tag 297. `QuoteStatus=17 (Canceled)` correctly conveys "your quote was active but the trade went elsewhere." `QuoteStatus=9 (Removed From Market)` is not used because it implies the dealer actively withdrew the quote. Bloomberg TSOX and Tradeweb both use `QuoteStatus=17 (Canceled)` with a done-away text for standard FIX 4.4 done-away notifications.

**As implemented (T-0302, ADR 047).** `QuoteResponse` (35=AJ) is sent by the venue to dealers in FIX 4.4 RFQ practice, and the contract uses it (the certification note above is superseded). With `done-away-notification=true` each invited dealer that did not win is told with `QuoteResponse`, `QuoteRespType=5` (Done Away), its own QuoteID where it had a quote. With it off, a dealer with a live quote is told with QuoteStatusReport `QuoteStatus=6` (Removed from Market). T-0351: a QuoteResponse names a quote (FIX 4.4's has no QuoteReqID), so it goes only to a dealer with a quote; an invited dealer that never quoted is told the RFQ's end by QuoteStatusReport, QuoteReqID and QuoteID the venue's RFQ id, with the requester's status (6 and `Text="Done away"` when the RFQ trades). The feedback levels (`dealer-feedback`) are RQ-14.

**As built (T-0314, RQ-14; design "What losing dealers learn").** The boolean `done-away-notification` is retired (start-up refuses it) and replaced by the dealer-feedback level, `market.rfq.dealer-feedback`, per instrument, group or venue, resolved when the RFQ opens and kept for its life. The tables and notes above (QuoteStatus 17 and 7, the boolean) are superseded:

| Level | The cover dealer | Every other losing dealer with a live quote | A losing dealer with no live quote |
|-------|------------------|---------------------------------------------|------------------------------------|
| `NONE` | QuoteStatusReport, QuoteStatus 6 (Removed from Market) | the same | nothing |
| `TRADED_AWAY` (the default) | QuoteResponse, QuoteRespType 5 (Done Away), Text "Done away" | the same | QuoteStatusReport 6, Text "Done away" |
| `COVER` | QuoteResponse, QuoteRespType 4 (Cover), Text "Cover" | QuoteResponse 5 | QuoteStatusReport 6, Text "Done away" |
| `BEST` | QuoteResponse 4, Price (44) the traded price | QuoteResponse 5, Price (44) the traded price | QuoteStatusReport 6, Text "Done away" |

The cover dealer is the dealer of the best-execution record's cover quote (Rule BX-3), worked out once at the trade so the dealer told and the record agree; with no other firm quote standing there is no cover and every loser with a live quote is told 5. A dealer that is done (passed, withdrew, let its quote expire) is told nothing more. No level names the winner. Each line of a list keeps its own instrument's level.

### Rule TE-6 — Requester Pass

If the requester sends `QuoteResponse` (35=AJ) with `QuoteRespType=6 (Pass)`, the RFQ moves to `CANCELLED`. All dealers with active quotes receive `QuoteStatusReport` (35=AI) with `QuoteStatus=7 (Expired)`. No trade occurs.

A requester-initiated PASS produces `RFQ_CANCELLED` (not `RFQ_EXPIRED`). The RFQ is cancelled at the requester's explicit request; expiry is reserved for time-based termination.

**W-3 interaction:** Rule TE-6 applies in all states from which PASS is valid (`OPEN`, `QUOTES_PRESENTED`, `NEGOTIATING`), including `OPEN` state in W-3 (requester-controlled close) mode. In W-3, a PASS received while `OPEN` moves the RFQ directly to `CANCELLED` without passing through `QUOTES_PRESENTED`. The W-3 window-close trigger is not fired when the `QuoteResponse` carries `QuoteRespType=6 (Pass)` — see Rule W-3 for the explicit exclusion.

**As implemented (T-0302).** The requester is told `QuoteStatus=4` (Canceled All) and every invited dealer `QuoteResponse`, `QuoteRespType=6` (Pass); the RFQ is `CANCELLED`.

### Rule TE-7 — Cover

If the requester sends `QuoteResponse` (35=AJ) with `QuoteRespType=4 (Cover)` referencing a `QuoteID`, the engine sends `QuoteStatusReport` (35=AI) to that dealer with `Text="Cover"`. This is informational only -- no trade occurs and the RFQ remains in `QUOTES_PRESENTED`. The requester must subsequently send `HIT_LIFT` against another quote or cancel the RFQ.

The `QuoteStatusReport` sent to the covered dealer echoes `QuoteReqID` and `QuoteID`; `QuoteStatus=16 (Active)`; `Text='Cover'`. No price or quantity fields are included.

**COVER and the selection timer:** A COVER command (`QuoteRespType=4`) does not reset or pause the selection timer. If `selection-timeout-seconds` is configured and the requester sends COVER without subsequently sending HIT_LIFT, the selection timer continues counting down and will expire normally, transitioning the RFQ to EXPIRED.

> **Note:** COVER does not reset or pause the selection timer. The selection timer continues running during `QUOTES_PRESENTED` state regardless of COVER notifications.

> **Note:** If the requester previously sent a COVER notification for dealer D, and subsequently sends HIT_LIFT referencing dealer D's QuoteID, the HIT_LIFT is valid. A COVER notification does not revoke execution eligibility for the covered quote. The most recent state of the quote (as held in QuoteCollector) determines executability.

**As implemented (T-0302, ADR 047).** A requester's `QuoteRespType=4` is refused, as api-contracts "Refusals" lists (`BusinessMessageReject`, `BusinessRejectReason=0`). Cover reaches dealers only as the venue's own feedback: under dealer-feedback `COVER` and `BEST`, QuoteResponse 4 to the cover dealer when the RFQ trades (TE-5, T-0314).

### Rule TE-8 — Selection Timeout

When `market.rfq.selection-timeout-seconds` is set to a positive value, the engine starts a per-RFQ selection timer the moment the RFQ enters `QUOTES_PRESENTED`. If the timer fires before the requester sends `HIT_LIFT`, `PASS`, or `QuoteCancel`:

1. The RFQ moves to `EXPIRED`
2. The requester receives `QuoteStatusReport` (35=AI) with `Text="Selection timeout expired"`
3. All dealers with `ACTIVE_TRADEABLE` or `ACTIVE_INDICATIVE` quotes receive `QuoteStatusReport` (35=AI) with `QuoteStatus=7 (Expired)`

When `market.rfq.selection-timeout-seconds=0` (default), no selection timer is armed and the requester may hold the session in `QUOTES_PRESENTED` until individual quote `ValidUntilTime` values expire or the session disconnects.

**Selection timer lifecycle across state transitions:** The selection timer is armed on every entry to `QUOTES_PRESENTED` and must be explicitly cancelled on every exit from `QUOTES_PRESENTED`. Specifically:

- **On entry to `NEGOTIATING`:** the selection timer handle (if armed) is cancelled before the `NEGOTIATING` state is committed. A stale selection timer firing while the engine is in `NEGOTIATING` would produce a spurious `EXPIRED` transition, bypassing the negotiation flow entirely. The selection timer is not active during `NEGOTIATING`.
- **On re-entry to `QUOTES_PRESENTED` from `NEGOTIATING`:** a fresh selection timer is armed from the re-entry timestamp (see Rule NEG item 4). The timer is not resumed from its prior position — it resets to the full configured duration.
- **On exit to any terminal state (`EXECUTED`, `EXPIRED`, `CANCELLED`):** the selection timer handle (if armed) is cancelled as part of Rule TC cleanup before the RFQ session object is recycled.

**As implemented (T-0302).** The requester is told `QuoteStatus=7` (Expired) and every invited dealer `QuoteResponse`, `QuoteRespType=3` (Expired). The same holds when quoting closes with no quote, when the negotiation timeout passes, and when the last quote expires.

**As implemented (T-0303).** The selection timeout is armed when quoting closes; `market.rfq.selection-timeout-seconds` 0, the default, arms none (it used to be read as 10 s, and the timer was never armed). A refused acceptance is an ExecutionReport (`ExecType=8`, `OrdType=D`, `OrdRejReason=0`) with the QuoteRespID as ClOrdID, as api-contracts "Refusals" gives it.

### Rule TE-9 — Unsupported QuoteRespType Values

The following `QuoteRespType` (tag 694) values are not supported and are rejected by the session layer before reaching the RFQ engine:

| QuoteRespType | Name | Handling |
|---------------|------|----------|
| 3 | Expired | Rejected with `BusinessMessageReject` (35=j), `BusinessRejectReason=0 (Other)`, `Text="QuoteRespType=3 (Expired) not supported; use QuoteCancel (35=Z) to withdraw quotes"`. Quote expiry is managed server-side by the venue's window and per-quote `ValidUntilTime` timers. Dealers who wish to withdraw a quote before expiry should use `QuoteCancel` (35=Z). |
| 7 | End | Rejected with `BusinessMessageReject` (35=j), `BusinessRejectReason=0 (Other)`, `Text="QuoteRespType=7 (End) not supported"`. The RFQ lifecycle is governed by the venue's state machine; clients cannot unilaterally end the quoting process. |

**Supported inbound `QuoteRespType` values:** 1 (Hit/Lift), 2 (Counter), 4 (Cover), 6 (Pass). Value 5 (Done Away) is not used by this system in either direction — done-away notifications are sent as `QuoteStatusReport` (35=AI) per TE-5; if received inbound it is rejected with `BusinessMessageReject`. *As built (T-0302, T-0314):* the venue sends 5 (Done Away) and 4 (Cover) to losing dealers by the dealer-feedback level (TE-5); neither is taken inbound (api-contracts "Refusals").

**QuoteResponse QuoteRespType=5 handling:** The `FIXTranslator` checks `QuoteRespType` (tag 694) before forwarding a `QuoteResponse` to the RFQ engine. `QuoteRespType=5 (Expired)` is a client-side notification that the requester considers the quote expired; the `FIXTranslator` does not forward this to the RFQ engine (it is informational only and produces no state transition). Only `QuoteRespType=1 (HIT_LIFT)`, `2 (COUNTER)`, `4 (Cover)`, and `6 (Pass)` are forwarded.

> **Note:** `QuoteRespType=5` is `DoneAway` (an outbound-only value sent by the venue to non-selected dealers); `QuoteRespType=3` is `Expired`. Neither is a valid inbound value from clients — both are rejected with `BusinessMessageReject` if received. `QuoteRespType=4` is `Cover`, which is a valid inbound client message (TE-7). The `FIXTranslator` enforces these distinctions before forwarding any `QuoteResponse` to the RFQ engine.

> **Future consideration:** `QuoteRespType=3` (Expired) could be made configurable in a future version (e.g. `market.rfq.allow-dealer-initiated-expiry=true`) to support venues where dealers are permitted to declare their own quotes expired rather than using `QuoteCancel`. This is deferred -- v1 manages all quote expiry server-side.

**As implemented (T-0302, ADR 047).** A requester may send 1 (Hit/Lift), 2 (Counter) or 6 (Pass). A missing `QuoteRespType` is refused, `BusinessRejectReason=0`, `Text="QuoteRespType (694) is required"`; any other value, 5 included, is refused, `Text="QuoteRespType <n> is not supported from a requester (1, 2 or 6)"`. Nothing is taken as a hit or a pass by default.

### Rule TE-10 — Premature HIT_LIFT or COUNTER During OPEN (Non-W-3 Strategies)

In window strategies W-1 (timer), W-2 (min-dealer-threshold), and W-4 (first-response), a `QuoteResponse` (35=AJ) with `QuoteRespType=1 (HIT_LIFT)` or `QuoteRespType=2 (COUNTER)` received while the RFQ is in the `OPEN` state is rejected with `BusinessMessageReject` (35=j), `BusinessRejectReason=0 (Other)`, `Text="Quotes have not been presented — HIT_LIFT/COUNTER not permitted while OPEN"`.

Rationale: the RFQ is still collecting quotes. No `QuoteID` has been formally presented to the requester, so an acceptance attempt against an unranked, unfiltered quote set is undefined. The requester must wait for the engine to transition the RFQ to `QUOTES_PRESENTED` before executing.

Exception: in strategy W-3 (requester-controlled close), the requester's `QuoteResponse` is the mechanism by which the window closes; therefore W-3 handles `QuoteResponse` directly in `OPEN` as a state-transition trigger, not as a premature rejection. This is the sole carve-out.

*As built (T-0303, T-0357).* Under `LIVE` presentation (the default) a hit or a counter on a quote shown is taken while OPEN; under `SEALED` either is refused until quoting closes (QuoteStatusReport 297=5 "Quotes are shown when quoting closes" for a counter). A counter does not close a `REQUESTER_CLOSE` window, which runs to its cap unless the RFQ ends.

### Rule TE-10a — W-3 HIT_LIFT or COUNTER Before Any Active Quotes

In strategy W-3 (requester-controlled close), a `QuoteResponse` (35=AJ) with `QuoteRespType=1 (HIT_LIFT)` or `QuoteRespType=2 (COUNTER)` received while the RFQ is in the `OPEN` state **and `QuoteCollector` has zero active quotes** (no `ACTIVE_TRADEABLE` or `ACTIVE_INDICATIVE` quotes exist) is rejected with `BusinessMessageReject` (35=j), `BusinessRejectReason=0 (Other)`, `Text="No quotes available"`. The RFQ remains in `OPEN`; the window continues.

This rule applies before the normal W-3 window-close handling. If at least one active quote exists, the normal W-3 path applies: the `QuoteResponse` triggers window close and execution as defined in Rules W-3 and TE. This rule covers only the zero-active-quotes case, preventing the engine from reaching the `QuoteCollector` with a `QuoteID` that has never been registered.

**W-3 COUNTER with only INDICATIVE quotes (no ACTIVE_TRADEABLE quotes):** If a `QuoteResponse` with `QuoteRespType=2 (COUNTER)` is received in W-3 mode while `ACTIVE_INDICATIVE` quotes exist but zero `ACTIVE_TRADEABLE` quotes exist, the COUNTER is rejected with `BusinessMessageReject` (35=j), `BusinessRejectReason=0 (Other)`, `Text="No tradeable quotes available to counter"`. The W-3 window-close evaluation is suppressed — the RFQ remains in `OPEN` and the window continues. **Precedence rule:** COUNTER-validity checking runs before W-3 window-close evaluation; an invalid COUNTER produces no side effects. This matches the handling for HIT_LIFT against an indicative quote (Rule TE-1) and is consistent with the principle that invalid actions have no state consequences. Real-world convention (Bloomberg TSOX, Tradeweb): a counter is not permitted against an indicative-only quote set; the window remains open until a firm quote is received.

### Rule RK — Risk for Both Sides (T-0308, RQ-8)

Every RFQ trade is checked, immediately before it executes (superseding Feature 004 Rules RF-N-1, RF-N-1D, RF-N-3 and RF-N-4, never built), against the limits an order meets (Feature 018), for each side: the requester's and the dealer's own account and instrument, each limit resolved as for an order (Feature 018 Rule CFG-2; as built, an account's own limit, else the venue's). Decided with the user on 2026-11-05 (#308).

- **RK-1, the limits.** The trade's notional on the instrument's basis and multiplier (Feature 018 Rule NV-1) against `MAX_ORDER_NOTIONAL`; the side's position after the trade against `MAX_NET_LONG_POSITION`, `MAX_NET_SHORT_POSITION` and `MAX_GROSS_POSITION`; its day after the trade against `MAX_DAILY_QTY` and `MAX_DAILY_NOTIONAL`. RFQ trades already executed and not yet counted in the stores count. The open-exposure and resting-order limits do not apply: an RFQ trade leaves nothing open.
- **RK-2, the kill switch and suspension.** A firm suspended, or a kill switch on the session, firm or account, stops a requester from requesting or accepting, and a dealer from quoting: a QuoteRequest is refused by QuoteRequestReject 658=6 as before (the kill switch on the account its NoRelatedSym names now among it), a Quote by QuoteStatusReport 297=5 (`Kill switch active`, `Firm suspended`), an acceptance by ExecutionReport 150=8 with the order's OrdRejReason for a kill switch (2 by default, ADR 021). A counter trades nothing and is not checked. Feature 020 Rule KS-6 (RFQs ended and quotes withdrawn when the kill switch fires) is not built. The same is checked for both sides when the trade executes.
- **RK-3, the requester's refusal.** An acceptance whose trade breaks the requester's limits is refused by ExecutionReport 150=8, OrdRejReason 3 (the order's code for an exceeded limit, ADR 021), Text the order's (`Order notional exceeds maximum`, `Position limit exceeded`, `Daily volume limit exceeded`); nothing trades and the RFQ stays as it was.
- **RK-4, the dealer's limits.** An acceptance whose trade breaks the dealer's limits is refused by ExecutionReport 150=8, OrdRejReason 3, Text `Refused by the dealer's risk limits`; nothing trades. `market.rfq.risk.dealer-limit-refusal` says what becomes of the quote: `KEEP_QUOTE` (default) leaves it live, `WITHDRAW_QUOTE` withdraws it (RK-6). The dealer is not told of the refusal.
- **RK-5, a dealer killed or suspended.** An acceptance of the quote of a dealer that can no longer trade is, unless the requester's own check refuses it first (RK-2, RK-3: the requester's side is checked first), refused by ExecutionReport 150=8, OrdRejReason 0, Text `Quote no longer active: the dealer cannot trade`, and every live quote of that dealer (its session, firm or account, as the kill switch names) on every open RFQ is withdrawn (RK-6).
- **RK-6, a withdrawal by the venue.** The dealer is told QuoteStatusReport 297=6, Text `Withdrawn by the venue`; the requester, when it was shown the quote, as for any withdrawn quote, with the same text. An RFQ left with nothing tradeable ends, as when a dealer withdraws its last quote.
- **RK-7, AUTO_BEST.** The quotes are tried in rank order, and the first whose trade passes both sides' checks executes; a quote whose dealer is refused under RK-5 or, under `WITHDRAW_QUOTE`, RK-4 is withdrawn on the way. A requester killed or suspended stops the search. When none passes, the RFQ ends with no trade (QuoteStatus 7, as when no tradeable quote is left): the requester is told `No quote within the risk limits: ` and its own first refusal, a kill switch or suspension before a limit, or the dealer's text when it had none of its own; every dealer not done is told `No quote within the risk limits`, with no reason.

**As changed (T-0310, ADR 065 section 6; the user decided "the engine asks, the gateway answers").** The check is the requester's gateway's, made through the RFQ log. The engine holds the trade it would make, journals a check of both legs and waits for the gateway's answer, at most `market.rfq.risk.answer-timeout` (2 s); with no answer by then the trade is refused, `Risk check unavailable` (ExecutionReport 150=8 as for a limit), and under AUTO_BEST the next quote is tried. While a check is pending, the acceptance comes first: what follows it in the log on that RFQ (the held quote's cancel or update, a pass, a disconnect, the instrument closed, the RFQ's timers) waits for the answer and is then applied in order; a new acceptance or counter on the RFQ is refused, `Selection in progress`. The texts and codes above are unchanged.

### Rule BX — The Best-Execution Record (T-0309, RQ-9)

*As built (T-0309; design "The best-execution record").* For every RFQ the venue accepted, audit keeps one record of its competition, and the admin API exports it:

- **BX-1. What it holds.** The request (instrument, side, quantity, quote type, the requester's participant, firm, account, CompID and QuoteReqID); the execution mode, presentation and quote-selection strategy; the open (acceptance), quoting-closed and end times and the time in competition (end less open); the outcome (`TRADED`, `EXPIRED`, `CANCELLED`, `ENDED_BY_VENUE`, `VENUE_RESTARTED`) with the Text the requester was told; the trade; the cover; the dealers asked (sessions and firms), answering (quoted or passed), quoting and passing; each dealer invited (participant, firm, CompID, whether it quoted or passed, its first response); and every quote the venue accepted, in arrival order (a revision is a quote of its own): its venue and dealer QuoteIDs, dealer, type, prices, sizes, ValidUntilTime, when it was received and when it stopped standing, how it ended (`STANDING`, `EXECUTED`, `REPLACED`, `WITHDRAWN_BY_DEALER`, `WITHDRAWN_BY_VENUE`, `DEALER_DISCONNECTED`, `EXPIRED`, `PASSED`), and its ranks. A refused request has no record. Times are the venue time of the command that caused them.
- **BX-2. Ranks.** Each quote standing when competition ends (the trade, or the RFQ's end: firm, live, its ValidUntilTime not passed) has a price rank on each side it quotes (bids highest first, offers lowest first, ties by receipt, then arrival) and its rank under the venue's `market.rfq.quote-selection.strategy`, the order AUTO_BEST tries quotes in; ranks count standing quotes only, so the best is 1; every other quote has 0. The executed quote is ranked.
- **BX-3. The cover** is the best price, on the side the requester traded (offers for a buy, bids for a sell; on a two-way request the side it chose when it accepted, T-0312), of a standing quote other than the executed one; none without a trade, or with no other standing quote. It is captured whatever losing dealers are told (TE-5), and under `COVER` and `BEST` its dealer is the one told it was the cover: the cover is worked out once, at the trade (T-0314).
- **BX-4. The history is capped** at `market.rfq.best-execution.max-quotes` quotes: once full, a new quote takes the place of the oldest one no longer standing, so standing quotes are always listed; the record counts the quotes left out.
- **BX-5. Kept in audit**, from RFQ's recorded output where RFQ runs on its cluster (T-0617, ADR 067: Topologies B and C with persistence, every orchestrated deployment; each record once by its identity), else from the RFQ response poller's feed (bounded, dropping and counting when full); in `{market.eod.output-dir}/audit/best-execution-<date>.log` (JSON lines) or, with persistence and a database, `market_rfq_best_execution`, written once across a replay; dated by the end's trading date.
- **BX-6. Exported**: `GET /admin/rfq/{rfqId}/best-execution` (the latest complete record with the id, else the latest incomplete) and `GET /admin/rfq/best-execution?date=YYYY-MM-DD` (a page at a time); api-contracts "RFQ best-execution records".
- **BX-7. RFQs a restart ends**, and an RFQ a crash left between its end and its record, get a partial record, marked `incomplete`, with what the journal holds (requester, instrument, dealers asked, the open time when the RFQ opened under this release, the trade or end), until RQ-10 (#310) rebuilds open RFQs. Every export path shows an RFQ's complete record rather than its partial one. *(T-0310, ADR 065: every start replays the RFQ command log, so an RFQ a restart ends gets a complete record, its quotes included, and a record a crash lost is written by the replay. The venue no longer writes partial records; an export still prefers a complete one to a partial one an earlier release wrote.)* In Topology A an RFQ still open when the process stops has no record.

### Rule NEG-0 — Negotiation Disabled Rejection

If `market.rfq.allow-negotiation=false` (default), any `QuoteResponse` (35=AJ) with `QuoteRespType=2 (Counter)` received in any state is rejected with `BusinessMessageReject` (35=j), `BusinessRejectReason=0 (Other)`, `Text="Negotiation is not enabled for this venue."` The RFQ state is not changed.

**AUTO_BEST + negotiation incompatibility:** Configuring `market.rfq.execution-mode=AUTO_BEST` together with `market.rfq.allow-negotiation=true` is invalid — the process fails to start with a descriptive error message. Auto-best mode executes immediately against the top-ranked quote when the window closes, bypassing `QUOTES_PRESENTED` entirely; there is no state from which the requester can initiate negotiation. This combination must be rejected at startup, not at runtime.

**AUTO_BEST + REQUESTER_CLOSE per-instrument override check:** The `MarketConfigValidator` AUTO_BEST + REQUESTER_CLOSE validation scans both the global `quote-window-type` default and all per-instrument `quote-window-type` overrides. If any instrument is configured with `quote-window-type=REQUESTER_CLOSE` (W-3) and the execution mode resolves to AUTO_BEST for that instrument, startup is rejected.

**`done-away-notification=false` startup WARN:** When `done-away-notification=false` (the default) and the instrument is configured for multi-dealer RFQs (i.e., the dealer allowlist has more than one entry, or `min-dealer-count > 1`), `MarketConfigValidator` logs a startup WARN: `'done-away-notification=false for multi-dealer RFQ instrument {instrumentId} — non-winning dealers will not be notified of the done-away trade. This is a non-standard configuration: Bloomberg TSOX and Tradeweb both default to done-away notifications enabled. Dealer risk systems that rely on post-trade done-away messages for position reconciliation will show stale open quotes until session disconnect. Set done-away-notification=true for MiFID II RTS 27 best-execution reporting compliance.'` This does not block startup.

**`FULL_DISCLOSURE + done-away-notification=false` startup WARN:** When `anonymization.strategy=FULL_DISCLOSURE` and `done-away-notification=false` are configured together for a multi-dealer RFQ instrument, `MarketConfigValidator` logs a startup WARN: `'anonymization.strategy=FULL_DISCLOSURE with done-away-notification=false for instrument {instrumentId} — dealer identities are disclosed to the requester during selection, but non-selected dealers are not notified of the done-away trade. This creates an information asymmetry: the requester knows which dealer was not selected, but that dealer is unaware its quote lost. Consider done-away-notification=true for symmetric post-trade disclosure.'` This does not block startup.

**`POST_TRADE + done-away-notification=false` startup WARN:** When `anonymization.strategy=POST_TRADE` and `done-away-notification=false` are configured together for a multi-dealer RFQ instrument, `MarketConfigValidator` logs a startup WARN: `'anonymization.strategy=POST_TRADE with done-away-notification=false for instrument {instrumentId} — the winning dealer''s identity is revealed to the requester in the ExecutionReport after trade, but non-selected dealers receive no done-away notification and no identity information. This creates the same post-trade opacity as FULL_DISCLOSURE + done-away-notification=false: the requester has full visibility of the outcome, but non-winning dealers know nothing about the trade. Consider done-away-notification=true so that non-winning dealers can reconcile their open quote records.'` This does not block startup.

**As built (T-0314).** The three warnings above fire on `dealer-feedback=NONE` instead of `done-away-notification=false`, by each instrument's resolved level (its own, its group's, then the venue's), worded with the new key; `done-away-notification` itself is refused at start-up.

**`AUTO_BEST + DEALER_QUANTITY` startup WARN:** When `execution-mode=AUTO_BEST` and `quantity-matching=DEALER_QUANTITY`, `MarketConfigValidator` logs a startup WARN: `'execution-mode=AUTO_BEST with quantity-matching=DEALER_QUANTITY for instrument {instrumentId} — auto-execution will occur at the dealer''s quoted quantity even if less than the requested quantity, producing partial fills without requester confirmation. Consider quantity-matching=EXACT if full-quantity auto-execution is required.'` This does not block startup.

### Rule NEG — Negotiation (Optional)

*As built (T-0357, RQ-18; design "Counters", api-contracts "8. Counter").* The single counter round is
built to FIX 4.4, the contract superseding the messages below:

- **The counter** is QuoteResponse 694=2 naming a quote shown, its price in Price (44) or the side's
  own BidPx or OfferPx; on a two-way request it names the side it trades in Side (54), required
  (T-0312, RQ-12), and its price is that side's (as built by T-0357 a two-way counter was its bid with
  an OfferPx passed on as well). It is taken once quoting has closed, or under
  `LIVE` while quoting is open on a quote shown (TE-10 below does not apply to it); under `SEALED`
  only once quoting has closed. It goes to that dealer alone as QuoteResponse 694=2 (item 3's
  QuoteStatusReport is not used), with Price, Side and OrderQty (none where the size is hidden, T-0312, unless the counter is for part of the quote, T-0358), no BidPx or OfferPx. A counter's OrderQty, when sent, is at most the quote's tradeable size and at least the smaller of the minimum and that size (TE-4 as built, T-0358); the dealer's accept trades it.
- **The dealer's answers**: accept, QuoteResponse 694=1 on its own quote, which trades at the
  counter's price (item 4 offered only a re-quote); re-quote, a Quote (QuoteType 1 or 3), which returns
  the RFQ to QUOTES_PRESENTED with the new quote, accepted as any (item 4); decline, QuoteResponse 694=6,
  after which the quote stands; withdraw, QuoteCancel, allowed while countered (Q-S-3's refusal of it
  is not built); or no answer.
- **The reply window** (item 6) is `negotiation-timeout-seconds`, else the selection timeout. When it
  passes the counter ends and the quote stands (it no longer expires the RFQ); the window timer is no
  backstop, since a counter comes only once its quote is shown. While negotiating the selection timer
  is suspended, and it runs its full length again when the RFQ returns (item 4).
- **Refusals**: NEG-0 and the counter's own fields by BusinessMessageReject; a second counter while one
  is outstanding (item 2), a second to the same dealer (item 5), an indicative quote (item 1) and the
  others by QuoteStatusReport 297=5 with the counter's QuoteRespID (api-contracts "Refusals").
- **The countered dealer when another quote trades** (item 7, Rule TC item 6) is a losing dealer, told by
  the dealer-feedback level (TE-5 as built). Items 8 and 9 stand (a requester's QuoteCancel is refused,
  ADR 047; COVER is not taken from a requester at all, TE-9). Rule TC's other items: a counter never
  makes the RFQ end (items 1 and 4), and a late answer is refused by QuoteStatusReport 297=5 "No counter
  outstanding on this quote" or "The RFQ has ended".

If `market.rfq.allow-negotiation=true`:

1. The requester may send `QuoteResponse` (35=AJ) with `QuoteRespType=2 (Counter)` referencing a `QuoteID`, including a counter-price; the RFQ moves to `NEGOTIATING`. **A `COUNTER` referencing a quote in `ACTIVE_INDICATIVE` state is rejected** with `QuoteStatusReport` (35=AI, `QuoteStatus=5 Rejected`, `Text="Cannot counter an indicative quote"`); the RFQ state does not change. Indicative quotes are informational only and cannot be the target of price negotiation. The requester must counter only against `ACTIVE_TRADEABLE` quotes
2. **Only one counter may be outstanding at a time.** The `NEGOTIATING` state is singular -- the requester cannot send concurrent counters to multiple dealers. While the RFQ is in `NEGOTIATING`, any additional `COUNTER` is rejected with `BusinessMessageReject` (35=j), `Text="Counter already outstanding"`. The requester must wait for the targeted dealer to respond (or the negotiation timer to fire) before sending another counter
3. The targeted dealer receives the counter as `QuoteStatusReport` (35=AI) with `QuoteStatus=16 (Active)`, `Text="Counter"`, and the counter price in `BidPx` (tag 132) or `OfferPx` (tag 133) depending on the side of the original request. `QuoteReqID` (tag 131) and `QuoteID` (tag 117) are echoed. **FIX certification note:** `QuoteResponse` (35=AJ) is a client-to-server message in FIX 4.4; the server uses `QuoteStatusReport` (35=AI) to relay the counter-price to the targeted dealer. Using `BidPx`/`OfferPx` to carry the counter price in a `QuoteStatusReport` is non-standard but is the only valid FIX 4.4 server-to-dealer mechanism available for this purpose. `QuoteStatus=16 (Active)` signals that the dealer's quote session remains active and a counter-price has been received. **Two-sided RFQ counter price encoding:** For a two-sided (no-side, `Side` absent) RFQ, the requester's `QuoteResponse` (35=AJ) carries counter prices in both `BidPx` (tag 132) and `OfferPx` (tag 133). The engine relays both fields in the `QuoteStatusReport` to the targeted dealer — `BidPx` carries the bid counter price and `OfferPx` carries the ask counter price. If the requester populates only one side in a two-sided RFQ counter, the engine forwards whichever field is present; the absent field is omitted from the `QuoteStatusReport`.
4. The dealer responds with an updated `Quote` (35=S); the RFQ moves back to `QUOTES_PRESENTED` with the updated quote. When the RFQ re-enters `QUOTES_PRESENTED` from `NEGOTIATING`, the selection timer (`TE-8`) **resets** — a fresh timer is armed from the moment of re-entry, not resumed from where it paused. This gives the requester the full configured selection window to evaluate the updated quote. If `selection-timeout-seconds=0` (default), no timer is armed on re-entry either
5. Only one counter round per dealer is supported; a second `COUNTER` targeting the same dealer (after returning to `QUOTES_PRESENTED`) is rejected
6. **Negotiation timer:** A configurable `market.rfq.negotiation-timeout-seconds` (default: `0` = disabled) governs how long the engine waits in `NEGOTIATING`. If set to a positive value, a per-counter timer fires after that many seconds. When the negotiation timer fires, the targeted dealer's quote reverts from `COUNTERED` to `ACTIVE_TRADEABLE`. The RFQ then transitions based on the remaining quote state: **if ≥1 `ACTIVE_TRADEABLE` quote remains** (including the reverted countered dealer's quote), the RFQ moves to `QUOTES_PRESENTED` and the requester may select from the available quotes; **if zero `ACTIVE_TRADEABLE` quotes remain**, the RFQ moves to `EXPIRED` and both the requester and targeted dealer are notified. The original window timer is always the absolute backstop — if it elapses while `NEGOTIATING` (regardless of whether the negotiation timer is configured), the RFQ moves to `EXPIRED` unconditionally. **Timer mutual cancellation:** When both the selection timer (TE-8) and the negotiation timer are armed concurrently, whichever fires first must cancel the other: if the selection timer fires, the `FIRED_PENDING` synthetic command must cancel the negotiation timer handle before submitting; if the negotiation timer fires, it must cancel the selection timer handle. **Simultaneous-fire priority:** If both timers reach `FIRED_PENDING` in the same timer-batch processing cycle (i.e., both scheduled times are within the same batch tick), the **selection timer takes precedence**: the selection timer's `FIRED_PENDING` command is processed first, the RFQ transitions to `EXPIRED`, and the negotiation timer's `FIRED_PENDING` command is discarded as stale. The selection timer (terminal, EXPIRED outcome) must always prevail over the negotiation timer (non-terminal, reversion outcome) when they fire simultaneously.
7. **NEGOTIATING -> EXECUTED:** While `NEGOTIATING`, the requester may send `HIT_LIFT` against any **other** dealer's `ACTIVE_TRADEABLE` quote (i.e. a quote not targeted by the counter). The trade executes immediately; the RFQ moves to `EXECUTED`. The targeted dealer (in `COUNTERED` state) receives a terminal `QuoteStatusReport` per Rule TC item 6: if `done-away-notification=true`, `QuoteStatus=17 (Canceled)`, `Text="Done Away"`; if `done-away-notification=false`, `QuoteStatus=7 (Expired)`. The quote transitions to `WITHDRAWN`. The negotiation timer handle is cancelled before the `EXECUTED` state is committed *(T-0314: read `done-away-notification=true` as dealer-feedback `TRADED_AWAY` and `false` as `NONE`; what each level sends is TE-5 as built.)*
8. **NEGOTIATING -> CANCELLED:** While `NEGOTIATING`, the requester may cancel the RFQ at any time by sending `QuoteCancel` (35=Z) or `QuoteResponse` with `QuoteRespType=6 (Pass)`. The RFQ moves to `CANCELLED`. All dealers with active quotes (including the counter-targeted dealer) receive `QuoteStatusReport` (35=AI) with `QuoteStatus=7 (Expired)`
9. **COVER rejected while NEGOTIATING:** While `NEGOTIATING`, a `COVER` command (`QuoteRespType=4`) from the requester is rejected with `BusinessMessageReject` (35=j), `BusinessRejectReason=5 (ConditionallyRequiredFieldMissing)`, `Text="COVER not permitted while RFQ is in NEGOTIATING state"`. The RFQ state is not changed.

**COVER during NEGOTIATING:** A COVER command (`QuoteRespType=4`) from the requester while the RFQ is in `NEGOTIATING` state is rejected with `BusinessMessageReject` (see Rule NEG-9). COVER applies only to `ACTIVE_TRADEABLE` quotes presented during `QUOTES_PRESENTED` state; the dealer whose quote is currently in `COUNTERED` state does not receive a COVER notification during negotiation.

> **Note:** COVER applies only from `QUOTES_PRESENTED` state to non-countered dealers. A dealer in `COUNTERED` state during `NEGOTIATING` does not receive a COVER notification for a competing dealer's trade. The per-dealer state for the `ACTIVE_TRADEABLE` quote that received a blocked COVER notification is unchanged.

**NEGOTIATING reversion and selection timer reset:** When the RFQ reverts from NEGOTIATING to QUOTES_PRESENTED (because all counter negotiations have been abandoned or reverted), the selection timer resets to its configured duration from the reversion timestamp. Timer reset applies regardless of how many negotiation cycles have occurred.

### Rule TC — Terminal Quote Cleanup

On any EXECUTED (from `NEGOTIATING`), EXPIRED, or CANCELLED transition — regardless of the path that triggered it (window timer, negotiation timer, eager EXPIRED, selection timeout, requester disconnect, QuoteCancel, PASS, or HIT_LIFT against a different dealer while NEGOTIATING) — the RFQ engine performs cleanup of all outstanding per-dealer quote states before recycling the RFQ session object:

1. **COUNTERED state:** The targeted dealer's quote in `COUNTERED` state receives a terminal `QuoteStatusReport` (35=AI) before the RFQ is recycled. On EXPIRED, the quote transitions to `QUOTE_EXPIRED`; `QuoteStatus=7 (Expired)` is sent. On CANCELLED, the quote transitions to `WITHDRAWN`; `QuoteStatus=7 (Expired)` is sent. Any counter response received from the dealer after the EXPIRED or CANCELLED state has been committed is discarded — the RFQ engine rejects it with `BusinessMessageReject` (35=j), `Text="RFQ is no longer active"`.
2. **ACTIVE_TRADEABLE and ACTIVE_INDICATIVE states:** All dealers with quotes in `ACTIVE_TRADEABLE` or `ACTIVE_INDICATIVE` state receive a terminal `QuoteStatusReport` (35=AI). On EXPIRED, quotes transition to `QUOTE_EXPIRED`; `QuoteStatus=7 (Expired)` is sent. On CANCELLED, quotes transition to `WITHDRAWN`; `QuoteStatus=7 (Expired)` is sent.
3. **Already-terminal quotes:** Dealers whose quotes are already in `PASSED`, `WITHDRAWN`, or `QUOTE_EXPIRED` state receive no additional notification on the RFQ terminal event.
4. **Negotiation timer cancellation:** Before processing any EXPIRED transition from `NEGOTIATING` state, the negotiation timer handle (if armed) is cancelled. This prevents a stale negotiation timer fire after the EXPIRED state has been committed, which would otherwise produce a spurious `COUNTERED`-to-`ACTIVE_TRADEABLE` reversion event on an already-terminal RFQ.
5. **Notification order:** Terminal `QuoteStatusReport` messages for all affected dealers are enqueued before the `RfqEvent` (`RFQ_EXPIRED`, `RFQ_CANCELLED`, or `RFQ_EXECUTED`) is emitted. The RFQ session object is returned to the pool only after all per-dealer terminal notifications have been enqueued.
6. **EXECUTED transition from `NEGOTIATING` state:** If the RFQ transitions to `EXECUTED` while in `NEGOTIATING` state (i.e., the requester sends `HIT_LIFT` against a different dealer's `ACTIVE_TRADEABLE` quote while one dealer is in `COUNTERED` state):
   a. The negotiation timer handle (if armed) is cancelled **before** the `EXECUTED` state is committed. This prevents a stale negotiation timer fire from attempting a `COUNTERED → ACTIVE_TRADEABLE` reversion on an already-terminal RFQ.
   b. The `COUNTERED` dealer's quote transitions to `WITHDRAWN`. The dealer receives a terminal `QuoteStatusReport` (35=AI): if `done-away-notification=true`, `QuoteStatus=17 (Canceled)`, `Text="Done Away"`; if `done-away-notification=false`, `QuoteStatus=7 (Expired)`. The `done-away-notification` config governs the `QuoteStatus` because the COUNTERED dealer's situation is semantically identical to a done-away — their quote was active and valid, but the requester traded with a different counterparty. *(T-0314: read `done-away-notification=true` as dealer-feedback `TRADED_AWAY` and `false` as `NONE`; what each level sends is TE-5 as built.)*
   c. The COUNTERED dealer's terminal notification is enqueued after the winning dealer's `ExecutionReport` and before the `RfqEvent (RFQ_EXECUTED)` is emitted.
   d. Any counter response received from the COUNTERED dealer after the `EXECUTED` state has been committed is discarded — the RFQ engine rejects it with `BusinessMessageReject` (35=j), `Text="RFQ is no longer active"`.

7. **INVITED dealers (no quote submitted, no PASS sent):** Dealers who received the initial `QuoteStatusReport (QuoteStatus=10 Pending)` invitation but did not submit a quote or send a PASS before the RFQ reached a terminal state are notified on every terminal transition. On EXPIRED, the dealer receives `QuoteStatusReport` (35=AI) with `QuoteStatus=7 (Expired)`, `Text="RFQ window closed"`. On CANCELLED, the dealer receives `QuoteStatusReport` (35=AI) with `QuoteStatus=7 (Expired)`, `Text="RFQ cancelled"`. On EXECUTED, the dealer receives `QuoteStatusReport` (35=AI) with `QuoteStatus=7 (Expired)`, `Text="RFQ executed"`. This notification allows dealer OMS systems to clear the pending invitation from their blotter without accumulating unresolved invitation records. **Note:** `QuoteStatus=7 (Expired)` is used for all three terminal cases for INVITED dealers (rather than `QuoteStatus=17 (Canceled)` for EXECUTED) because the dealer never reached a state where done-away semantics apply — they had no active quote at the time of execution.

**Why COUNTERED requires explicit treatment:** The COUNTERED cleanup is the gap this rule closes. Rules NEG-6 (negotiation timer path) and NEG-8 (CANCELLED path) name specific per-dealer notifications, but the absolute window-timer EXPIRED path and the EXECUTED-via-other-dealer path do not explicitly name COUNTERED as a state requiring cleanup. Rule TC is the uniform backstop: any EXECUTED (from NEGOTIATING), EXPIRED, or CANCELLED transition, by any path, triggers the same cleanup sequence.

**As implemented (T-0303).** Every end of an RFQ is told to the requester and to every invited dealer that has not already had its answer (it passed, withdrew, or let its quote expire): its QuoteResponse names its live quote when it has one.

### Rule DC-1 — Requester Disconnect

If the requester's FIX session disconnects while an RFQ is in any non-terminal state (`OPEN`, `QUOTES_PRESENTED`, `NEGOTIATING`), the RFQ moves immediately to `CANCELLED`. All dealers with active quotes receive `QuoteStatusReport` (35=AI) with `QuoteStatus=7 (Expired)`. This triggers Rule TC cleanup.

If the requester disconnects after the RFQ has reached `EXECUTED` state, the trade is already committed. The `TradeCaptureReport` (35=AE) goes to drop copy regardless of the requester's connection state. The fill is not unwound; the requester recovers its ExecutionReport via `ResendRequest` on reconnect.

*As built (T-0307, ADR 049; T-0617, ADR 067):* the drop copy's TradeCaptureReport comes from the session layer's reader of RFQ's output (the RFQ response poller; on a matching cluster the `drop-copy` role's own reader of RFQ's output), once both legs of the trade are read, not from the engine. It goes to both firms' drop-copy sessions whether or not either party, or the drop-copy session itself, is logged on (Feature 017 Rule DC-7).

### Rule DC-2 — Dealer Disconnect (Configurable)

Each dealer FIX session has a per-session `rfq-cancel-on-disconnect` configuration (boolean, default `true`) that controls whether active quotes are automatically withdrawn on disconnect. This mirrors the order-entry `cancel-on-disconnect` configuration from [Feature 008](../008-cancel-on-disconnect/requirements.md).

**`rfq-cancel-on-disconnect=true` (default):**

On `onLogout()` for a dealer session, the session layer sends a `WithdrawAllQuotes(dealerSessionId)` `RfqCommand` to the RFQ engine via the RFQ transport. The RFQ engine processes the command as follows:

1. All quotes from this dealer in state `ACTIVE_TRADEABLE` or `ACTIVE_INDICATIVE` are moved to `WITHDRAWN`.
2. For each affected RFQ, the dealer receives `QuoteStatusReport` (35=AI) confirming the withdrawal (stored in QFJ `MessageStore` for gap-fill on reconnect).
3. If an RFQ now has zero `ACTIVE_TRADEABLE` quotes remaining:
   - From `OPEN`: the window continues; other dealers may still submit quotes. If the window closes with zero tradeable quotes, the RFQ moves to `EXPIRED`.
   - From `QUOTES_PRESENTED`: the RFQ moves to `EXPIRED` if no other tradeable quotes remain; otherwise the requester may still select from remaining quotes.
4. If the dealer was the counter-target during `NEGOTIATING`: the counter is treated as expired, the RFQ moves back to `QUOTES_PRESENTED` (if other tradeable quotes remain) or `EXPIRED` (if none remain). The requester receives `QuoteStatusReport` indicating the counter-target dealer has withdrawn.

   *As built (T-0357):* the counter ends with the withdrawal; the RFQ returns to OPEN or QUOTES_PRESENTED, or ends when no tradeable quote is left. The requester is told the quote was removed (297=6).

**`rfq-cancel-on-disconnect=false`:**

Quotes survive the dealer disconnect. The dealer's `ACTIVE_TRADEABLE` and `ACTIVE_INDICATIVE` quotes remain eligible for selection and execution. Backstops:

- **Per-quote `ValidUntilTime`** provides natural expiry for individual quotes.
- **Window timer** provides the outer bound for quotes without `ValidUntilTime`.
- **Negotiation timer** provides the backstop if the dealer is the counter-target -- the timer fires and the RFQ moves to `EXPIRED` without the dealer needing to respond.

  *As built (T-0357):* the reply window ends the counter and the quote stands; the RFQ does not expire.

If the requester sends `HIT_LIFT` against a disconnected dealer's quote, the trade executes normally. Both `ExecutionReport` messages (requester and dealer) are generated. The dealer's report is stored in the QFJ `MessageStore` and delivered via standard FIX `ResendRequest` gap-fill when the dealer reconnects.

### Rule DC-3 — Logon Gating for RFQ Sessions

When `rfq-cancel-on-disconnect=true`, the session layer registers a `PendingWithdrawAll` entry on disconnect, analogous to the order-entry `PendingCancelAll` registry. A reconnecting dealer's Logon is rejected until all `WithdrawAllQuotes` events have been processed, preventing the new session from submitting quotes for RFQs that are still resolving withdrawals from the previous session.

When `rfq-cancel-on-disconnect=false`, no Logon gating is applied. The dealer reconnects immediately and may submit new quotes. Existing quotes from the previous session remain active under their original `QuoteID`s.

**As implemented (T-0303).**
- **DC-1:** the requester's disconnect ends its open RFQs (`QuoteStatus=6` and `QuoteResponse` 6, `Text="Requester disconnected"`), and their engine slots are freed.
- **DC-2:** `rfq-cancel-on-disconnect` is a per-session setting (YAML `market.firms[*].sessions[*]`, `market.sessions.list[*]`; JDBC column `rfq_cancel_on_disconnect`, migration V12; `rfqCancelOnDisconnect` on the admin session endpoints), default `true`. A dealer's disconnect withdraws its live quotes; the requester is told (`QuoteStatus=6`, `Text="Quote withdrawn: the dealer disconnected"`) when it was shown them. Not on a displacement (the participant has logged on again). A session registered while its participant was away (held offline at start-up; until T-0513 also taken over offline by a spare, T-0269, which is removed) and handed to the participant's logon as a new session object is not a displacement: its next disconnect withdraws as this rule says (T-0342). With the setting off, the quotes stay live until their ValidUntilTime or the RFQ's end.
- **DC-3:** the dealer's logon is refused until the engine reports the withdrawal done, at most 10 s, so that a lost report cannot lock the dealer out. A session the membership removes has its quotes withdrawn too; a re-logon that displaces a session keeps them, since the participant is back.
- A dealer's RFQ ExecutionReport made while it is away is kept on its session held offline and fetched by its resend request at its next logon, as order reports are (T-0237).
- A dealer that is not logged on is not invited to RFQs opened meanwhile.

### Rule MD-1 — Trade Print on Execution

When an RFQ executes, the RFQ engine posts an `RfqTradeEvent` to a dedicated SPSC queue (RFQ engine → market-data thread). The market-data thread consumes this event and updates `DepthCache.lastPx` and `lastQty` (when `LAST_TRADE` is enabled) and `totalVolume`, `highPx`, `lowPx`, `openPx` (when `SESSION_STATS` is enabled), then triggers a snapshot re-encode and dispatch for any subscribers on the affected instrument. See Feature 006, §RFQ Trade Print Delivery for the full field mapping, queue lifecycle, and interaction with the `SESSION_STATS` group.

*As built (T-0307, ADR 049 §5):* the engine, once per trade and only while it holds its lease, puts the print into a pre-allocated single-producer channel that the market-data event pump drains, as matching's trades reach it. The print goes to every market-data output: the FIX feed (35=X, 269=2, 278 the RFQ trade id, 270, 271, and the RFQ mark; a full-refresh subscriber is sent a snapshot ending with it), the SBE feed (`TradeReport.mechanism` RFQ, schema version 3) and the relay to the market-data processes of Topologies B and C. The mark is the venue's to set: `market.market-data.rfq-trade-mark.field` (MDMkt 275 by default, TradingSessionSubID 625, TradeCondition 277, or none) and `.value` (default `RFQ`); a snapshot's last-trade entry carries it too. The aggressor side is the requester's. The depth cache's last-trade and session statistics are not updated (session statistics are not published on the live path for any trade). A full channel drops the print and counts it; the trade stands. A print is not replayed after a restart, and a leg repaired at start-up (Rule RS) is not printed. The channel is sized by `market.market-data.rfq-fill-queue-capacity`, rounded up to a power of two.

### Rule MD-2 — Quote Privacy

Quote prices and dealer identities are never published to the market data feed.

*As built (T-0307):* the print carries the instrument, the RFQ trade id, price, quantity, the requester's side as aggressor and the time; nothing of the quotes, the quote ids, the dealer or the requester. Publishing the trade's direction is not a breach: an order-book print shows its aggressor too.

### Rule MD-3 — Last Trade Price Update

The executed RFQ price updates the **RFQ venue slot** in `LastTradePriceCache` for the instrument. `LastTradePriceCache` is segmented by venue type: CLOB fills update the CLOB slot; RFQ fills update the RFQ slot. The CLOB stop-order trigger mechanism (`checkTriggers`) reads only the CLOB slot, so RFQ executions never trigger CLOB stop orders. Pre-trade price band checks and market-data last-trade publications use whichever slot was most recently updated (the cache tracks a single `lastUpdateSource` per instrument).

*As built (T-0307):* the RFQ response poller updates the RFQ slot once per trade, with the trade's price, when it has read both legs. The order-book slot is written by the outbound poller; the cache keeps its entries in a copy-on-write map, so the order path reads it without a lock. The last price is not rebuilt at a restart, as for order-book fills.

### Rule RS — RFQ Across a Restart (T-0306, ADR 048)

**As built (T-0306, RQ-6).** RFQ's commands and events are sequenced and journaled as matching's are:

- **Since T-0617 (ADR 067) no Chronicle RFQ log remains.** Wherever RFQ persists (Topologies B and C with persistence, every orchestrated deployment) its command log is RFQ's cluster log and its events are the cluster's recorded output (ADR 066); the gateway's response poller reads that output from its first record, and its reported position, a record number, is kept in `session-position` in the gateway's RFQ directory (`<event-log-path>-rfq`, or `market.rfq.cluster.gateway-dir`). ExecIDs and trade ids come from the output record's identity; the venue's QuoteRespIDs to dealers are `R<n>-N<record number>`. A gateway's RFQ directory holding `commands` or `events` (an earlier release's) refuses the start, naming it. The two bullets that follow describe Topology A's in-memory numbering and journal, and the releases before T-0614.
- **The RFQ command log.** The RFQ engine numbers every command it takes (the clients' messages, timer expiries, sessions up and down, instruments opened and closed, the restart), gap-free from 1, and logs it with the venue time before applying it. With persistence (`market.persistence.enabled`, Topology B/C) it is a Chronicle queue, `<event-log-path>-rfq/commands`, and the numbering continues across restarts; in Topology A the numbering is in memory.
- **The RFQ event journal.** Every event the engine decides is written to `<event-log-path>-rfq/events` (Topology A: an in-memory ring) and never dropped; the session layer reads it from its own position, kept in `<event-log-path>-rfq/session-position`, never past a report still waiting for its participant's session. Every event names its target's participant: since T-0310 (ADR 065) its RFQ participant number, which the engine gives each CompID the first time a logon names it, in log order, and journals; the same for a CompID while the RFQ directories are kept.
- **ExecIDs and the trade id.** An RFQ ExecutionReport's ExecID (17) is the decimal of `(1 << 62) | (0x3FFF << 48) | position`, the event's journal position in the RFQ journal's own stream of the derived-ExecID space (ADR 045). Both legs of a trade carry one trade id in SecondaryExecID (527; FIX 4.4's ExecutionReport has no TradeReportID), `(15 << 59) | (seqNo << 20) | n`, from the number of the command that executed (the fill-id form with shard 15, RFQ's; matching's shards are 0 to 14). The venue's QuoteRespIDs to dealers are `R<n>-N<position>`.
- **Durable ids** (T-0310, ADR 065). The engine gives the RFQ id, quote id and response reference from counters a replay of its log rebuilds, so no id is used twice. The clients' own ids travel in the command log's entries and are journaled as context records, which the session layer reads from the journal's start at every start, so reports about earlier RFQs carry them. (The session layer's RFQ context log, `<event-log-path>-rfq/context`, is gone.) A restored RFQ belongs to no session of the new run; its requester is known by participant number.
- **An RFQ open at a restart** (`market.rfq.restart.open-rfqs`, user, 2026-11-03). `END` (default): the engine reads its journal at start-up and, by one logged command applied before any other, ends each RFQ that was open (accepted, not ended or traded), Text "Venue restarted": the requester is told by QuoteStatusReport 297=6 under its own QuoteReqID, QuoteID the RFQ's id, and every dealer it invited by QuoteStatusReport about the RFQ (297=6), whether or not it had a live quote. `REBUILD` (T-0310): the RFQs open go on; their requesters and dealers are known by participant number, no disconnect rule is applied (the venue restarted, not the participant), and their timers are armed again, so a deadline that passed while the venue was down fires at once and an RFQ can end before its participants log on again. `REBUILD` needs persistence: it is refused at start-up in Topology A. *RFQ's trade prints (Rule MD-1) on RFQ's cluster come from RFQ's output (T-0617, ADR 067): gateway 1's response poller prints them where market data runs in its process (Topology B's relays receive them from its primary pump), and an orchestrated `market-data-primary` reads RFQ's output itself; each trade is printed once, never while a reader catches up.* *On RFQ's cluster (T-0614, ADR 066; Topologies B and C with persistence, and every orchestrated deployment) a restart of the cluster or the loss of its leader ends no RFQ; the setting says what a **gateway's** restart does to its participants' sessions: `END` applies Rules DC-1 to DC-3 to each ("Requester disconnected" to the requester and every dealer invited; its dealers' quotes withdrawn), `REBUILD` clears them without the rules and is refused with more than one gateway. A lost gateway's dealers' quotes stand until it, or its spare, starts again (#618).*
- **At start-up**, before logons are taken, everything the last run journaled and did not send is sent to the participants' sessions held offline (T-0237), the restart's notices among it: the participant receives them by its resend at logon, PossDup Y. A QuoteStatusRequest after the restart reports what the restart, and earlier disconnects, ended while the venue remembers the RFQ (T-0363).
- A trade done before the restart stands. An acceptance the engine never took (lost with the process) is answered by its RFQ's end.
- **Every start replays the command log** (T-0310, ADR 065), from its start, comparing every event it makes with the journal's, byte for byte, writing none. A difference, or events in the journal past the replay's end, refuse the start, naming the command; the journal is not changed. Events the last run logged a command for but did not journal are written, unprinted. Then the start command is logged, with the run's settings, and applied in either mode.
- **RFQ directories of another release are refused** (T-0310): the command log and journal carry their schema version, and a release that changes what the engine decides or journals raises it. The operator moves the directories away; ids then start again, and RFQs open then are lost with no notice.

### Rule RH-01 — RFQ Sequencer

**As built (T-0306, ADR 048):** there is no separate RFQ sequencer process; the RFQ engine numbers and logs its commands itself (Rule RS), as matching's shard does. The standby (RH-02 onwards) is RQ-10 (#310).

A dedicated RFQ sequencer instance (separate from the matching-layer sequencer) sits between the session layer and the RFQ engine; it assigns monotonic sequence numbers to `RfqCommand`s and owns the durable RFQ command log.

### Rule RH-02 — Standby Log Tailing

In Topology B/C, both primary and standby `RfqEngine` processes tail the same RFQ sequencer log via `SequencerLogTransport`; the standby maintains a complete, up-to-date `RfqRegistry` but routes all produced events to a null sink until it acquires the RFQ-layer lease.

### Rule RH-03 — Primary Timer Synthetic Commands

In the primary role, when a timer fires (quote window close, per-quote `ValidUntilTime` expiry) the primary submits a synthetic `RfqCommand` to the RFQ sequencer and advances the RFQ or quote state on receipt of that command from the log.

### Rule RH-04 — Standby Timer Handling

In the standby role, when a timer fires the standby marks the timer as `FIRED_PENDING` and does not submit a synthetic command; it waits for the primary's synthetic command to arrive in the log before advancing state.

### Rule RH-05 — Failover Timer Promotion

On lease acquisition (standby promoted to primary), any timers in `FIRED_PENDING` state have their synthetic commands submitted to the RFQ sequencer immediately before processing further log entries; duplicates are idempotent via the `RfqProcessor` state machine.

### Rule RH-06 — Timer Deadline Recording

Every timer deadline (window close time, per-quote `ValidUntilTime`) is recorded in the RFQ sequencer log as an absolute epoch timestamp at the time the timer is set; the standby re-arms its timers from these timestamps, eliminating any wall-clock dependency on standby start time.

### Rule RH-07 — Standby Pre-Established Connections

The standby RFQ engine pre-establishes outbound `Transport<RfqEvent>` connections to all session layer endpoints at standby startup; on lease acquisition event routing begins immediately with no connection setup delay.

### Rule RH-08 — Lease Namespace

The RFQ-layer lease key is namespaced separately from the matching-layer lease (e.g. `market/rfq/lease/shard-0`); the same `LeaseManager` interface and `EtcdLeaseManager` implementation are used.

### Rule RH-09 — Rolling Update Pre-Condition

Before a planned RFQ handoff can be initiated, a warm RFQ standby must be running and confirmed to be within the configured lag bound; all in-flight `RfqRegistry` sessions on the standby must be consistent with the primary's state.

### Rule RH-10 — Rolling Update Timer Flush

On planned RFQ handoff, the primary submits synthetic commands for any `FIRED_PENDING` timers before releasing the lease, ensuring no timer event is lost at the handoff boundary.

### Rule RH-11 — Client Connection Continuity

FIX 4.4 client connections (dealers and requesters) remain intact throughout a planned RFQ engine update; no FIX Logout is sent and no session state is disrupted.

### Rule RH-12 — Unplanned Failover

On unplanned failover (primary crash), FIX 4.4 clients experience a TCP disconnect bounded by the etcd lease TTL; reconnection follows standard FIX sequence number resynchronisation; all in-flight RFQ sessions that had been replicated to the standby are preserved.

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-RFQ-01 | QuoteRequest on ORDER-mode instrument -> `QuoteRequestReject` (35=AG) | System: `RfqMessagesSystemTest.aRequestForAnInstrumentThatTakesNoRfqsIsAQuoteRequestReject` |
| AC-RFQ-02 | QuoteRequest on RFQ-mode instrument from REQUESTER -> RFQ enters OPEN | System: `RfqMessagesSystemTest.aDealerToClientRfqEndToEnd` |
| AC-RFQ-03 | QuoteRequest from DEALER-only participant -> `QuoteRequestReject` | System: `RfqAuthorizationSystemTest.aDealerOnlySessionCannotRequestQuotes` |
| AC-RFQ-04 | Quote from a REQUESTER-only session -> `BusinessMessageReject` (35=j, 380=6) (ADR 047; was: QuoteStatusReport 297=5) | System: `RfqAcceptanceSystemTest.aRequesterOnlySessionMayNotQuote` |
| AC-RFQ-05 | Quote from a dealer not invited to the RFQ -> `QuoteStatusReport` (35=AI, `QuoteStatus=5 Rejected`) | System: `RfqAuthorizationSystemTest.anUninvitedDealerCannotQuote` |
| AC-RFQ-06 | Quote submitted within open window -> `QuoteStatusReport` (35=AI, `QuoteStatus=0 Accepted`) sent to dealer | System: `RfqMessagesSystemTest.aDealerToClientRfqEndToEnd` |
| AC-RFQ-07 | Quote submitted after quoting closes -> `QuoteStatusReport` (35=AI, `QuoteStatus=5`, `Text="Quote window has closed"`) | System: `RfqAcceptanceSystemTest.aQuoteAfterQuotingHasClosedIsRefused` |
| AC-RFQ-08 | RFQ messages accepted on the FIX 4.4 order-entry sessions by session role, as `api-contracts.md` "RFQ over FIX 4.4" specifies (ADR 047; was: on a dedicated RFQ port) | System: `RfqAuthorizationSystemTest`, `RfqMessagesSystemTest` |
| AC-RFQ-09 | Timer-based window (W-1): closes after configured seconds; quotes are shown as they arrive (`LIVE`) or when quoting closes (`SEALED`) | System: `RfqLifecycleSystemTest.underSealedQuotesAreShownWhenQuotingCloses`, `RfqSystemTest.rfqTimeoutWithNoResponsesExpired` |
| AC-RFQ-10 | W-1: requester's ExpireTime overrides default timer (within max-timer-seconds cap) | System: `RfqLifecycleSystemTest.theRequestsExpireTimeClosesQuotingAndIsCappedAtFourSeconds` |
| AC-RFQ-11 | W-1: requester's ExpireTime exceeds max-timer-seconds -> capped at maximum | System: `RfqLifecycleSystemTest.theRequestsExpireTimeClosesQuotingAndIsCappedAtFourSeconds` |
| AC-RFQ-12 | Min-dealer window (W-2): closes when N dealers have submitted ACTIVE_TRADEABLE quotes; INDICATIVE-only quotes do not count; timer acts as outer bound | System: `RfqMinDealerWindowSystemTest.rfqMinDealerWindowStrategyPicksBestSubset`, `TopologyCRfqMinDealerWindowSystemTest`; indicative quotes not counted: Unit (`MinDealerWindowStrategyTest`) |
| AC-RFQ-13 | Requester-controlled window (W-3): stays open until the requester accepts or passes, capped at `max-timer-seconds` | System: `RfqLifecycleSystemTest.underW3QuotingStaysOpenPastTheTimerUntilTheRequesterAccepts`, `RfqAcceptanceSystemTest.underW3QuotingClosesAtMaxTimerSeconds` |
| AC-RFQ-13a | W-3 mode: requester passes (QuoteRespType=6) while OPEN -> RFQ CANCELLED; requester told 297=4, every dealer QuoteResponse 694=6 (ADR 047) | System: `RfqAcceptanceSystemTest.underW3TheRequestersPassEndsTheRfq` |
| AC-RFQ-13b | Non-W-3 mode: requester passes while OPEN -> RFQ CANCELLED; requester told 297=4, every dealer QuoteResponse 694=6 | System: `RfqAcceptanceSystemTest.theRequestersPassEndsTheRfqAndEveryDealerIsTold`, `RfqSystemTest.rfqCancellationByInitiator` |
| AC-RFQ-14 | First-response window (W-4): closes on the first quote; more than one dealer firm is refused 658=99 (T-0311) | System: `RfqAcceptanceSystemTest.underW4TheFirstQuoteClosesQuoting` |
| AC-RFQ-15 | Dealer submits second quote (update allowed): second replaces first | System: `RfqLifecycleSystemTest.aRevisionReplacesTheQuoteTheRequesterWasShown` |
| AC-RFQ-16 | Dealer submits second quote (update not allowed): rejected with QuoteStatusReport | System: `RfqAutoBestSystemTest.aRevisionIsRefusedWhenRevisionsAreOff` |
| AC-RFQ-17 | Dealer sends QuoteCancel (35=Z): quote moves to WITHDRAWN; QuoteStatusReport sent | System: `RfqLifecycleSystemTest.aDealerWithdrawsOneQuoteAndBothSidesAreTold`, `RfqAuthorizationSystemTest.aDealersQuoteCancelWithdrawsOnlyItsOwnQuoteAndTheWinnerGetsItsFill` |
| AC-RFQ-18 | Dealer passes with `QuoteRequestReject` (35=AG, 658=10) (ADR 047; was: a Quote with QuoteStatus=11); it takes no further part, and is not acknowledged | System: `RfqLifecycleSystemTest.whenEveryDealerPassesTheRfqEndsAtOnce` |
| AC-RFQ-19 | Passed dealer attempts to resubmit: rejected with QuoteStatusReport | System: `RfqAcceptanceSystemTest.aDealerThatPassedMayNotQuote` |
| AC-RFQ-20 | Window closes; 0 ACTIVE_TRADEABLE quotes: RFQ moves to EXPIRED | System: `RfqSystemTest.rfqTimeoutWithNoResponsesExpired`, `TopologyCRfqSystemTest.rfqTimeoutWithNoResponsesExpired` |
| AC-RFQ-21 | `require-dealer-specification=true`: Quote without QuoteType -> QuoteStatusReport rejection | Unit: `RfqQuoteTypeDefaultTest.requiringTheTypeRefusesAQuoteWithout` (T-0304) |
| AC-RFQ-22 | `require-dealer-specification=false`, `default=TRADEABLE`: absent QuoteType -> TRADEABLE | System: `RfqQuoteTypeSystemTest` |
| AC-RFQ-23 | `require-dealer-specification=false`, `default=INDICATIVE`: absent QuoteType -> INDICATIVE | System: `RfqAcceptanceSystemTest.underAnIndicativeDefaultAQuoteWithoutQuoteTypeIsIndicative` |
| AC-RFQ-23a | QuoteRequest with QuoteType 0, or without it under `request-default=INDICATIVE`: the invitation carries 537=0, an indicative quote is taken and shown with 537=0, and cannot be accepted; a QuoteType other than 0 or 1 is refused 658=99 (QT-1, T-0342) | Unit: `RfqProcessorTest.aRequestForIndicativeQuotesTakesThemAndShowsThemAsIndicative`, `ArtioFixTranslatorRfqTest.aQuoteRequestsQuoteTypeIsCarriedAndAnUnknownOneIsRefused`; System: `RfqQuoteTypeSystemTest`, `RfqAcceptanceSystemTest.underAnIndicativeDefaultAQuoteWithoutQuoteTypeIsIndicative` |
| AC-RFQ-23b | QuoteRequest with QuoteType 1, or without it (default `request-default=TRADEABLE`): the invitation carries 537=1 and an indicative quote is refused 297=5 (QT-1, T-0342) | Unit: `RfqProcessorTest.aRequestNamingNoQuoteTypeAsksForTradeableQuotesAndRefusesAnIndicativeOne`; System: `RfqQuoteTypeSystemTest.underARequestNamingNoQuoteTypeOrTradeableAnIndicativeQuoteIsRefused` |
| AC-RFQ-24 | Requester accepts an INDICATIVE quote -> refused with an ExecutionReport reject (150=8) (api-contracts Refusals) | System: `RfqQuoteTypeSystemTest`, `RfqAcceptanceSystemTest.underAnIndicativeDefaultAQuoteWithoutQuoteTypeIsIndicative` |
| AC-RFQ-25 | Window closes with >=1 TRADEABLE and >=1 INDICATIVE quote: TRADEABLE ranked first | Unit (`BestPriceStrategyTest`): ranking is internal; under `LIVE` quotes are shown as they arrive |
| AC-RFQ-26 | Dealer includes ValidUntilTime <= window close -> quote accepted | System: `RfqAcceptanceSystemTest.aValidUntilTimePastTheCloseIsRefused` |
| AC-RFQ-27 | Dealer includes ValidUntilTime > window close -> QuoteStatusReport rejection, under quote life `END_AT_CLOSE` (T-0361; under `PAST_CLOSE`, the default, it is taken: AC-RFQ-177) | System: `RfqAcceptanceSystemTest.aValidUntilTimePastTheCloseIsRefused`, `.aValidUntilTimePastTheCloseIsTakenUnderPastClose` |
| AC-RFQ-28 | Quote expires before window close (ValidUntilTime): QuoteStatusReport Expired to dealer | System: `RfqLifecycleSystemTest.aQuotePastItsValidUntilTimeExpiresAndCannotBeAccepted` |
| AC-RFQ-29 | All TRADEABLE quotes expire before window close -> RFQ moves to EXPIRED | System: `RfqAcceptanceSystemTest.whenTheLastQuoteExpiresAndNoDealerIsLeftTheRfqEnds` |
| AC-RFQ-29a | PerQuoteExpiryMonitor fires while NEGOTIATING: expiring quote is not the COUNTERED dealer's -> quote moves to QUOTE_EXPIRED; RFQ remains NEGOTIATING | Built (T-0357): Unit: `RfqEngineCounterTest.anotherQuoteExpiringLeavesTheRfqNegotiating` |
| AC-RFQ-29b | PerQuoteExpiryMonitor fires while NEGOTIATING: expiring quote is the last ACTIVE_TRADEABLE and countered dealer is in COUNTERED state -> RFQ transitions to EXPIRED; countered dealer receives terminal QuoteStatusReport (Rule TC) | Built differently (T-0357, design "Counters"): the countered quote is still tradeable, so the RFQ stays NEGOTIATING until the dealer answers or the reply window passes. Unit: `RfqEngineCounterTest.theCounteredQuoteAloneKeepsTheRfqNegotiating` |
| AC-RFQ-30 | BEST_PRICE strategy: buy RFQ; dealer B ask=10.03 ranked above dealer A ask=10.05 | System: `RfqAutoBestSystemTest.theVenueExecutesAgainstTheBestQuoteWhenQuotingCloses`; Unit (`BestPriceStrategyTest`) |
| AC-RFQ-31 | ANONYMOUS strategy: no message names the dealer to the requester, or the requester to the dealer | System: `RfqSystemTest.rfqQuoteAnonymization`, `TopologyCRfqSystemTest.rfqQuoteAnonymization` |
| AC-RFQ-32 | POST_TRADE strategy: identity hidden in QuoteStatusReport; revealed in ExecutionReport (T-0313: no one named on the invitation, the Quote or the status answers; the dealer on the requester's fill, PartyRole 35, the requester on the dealer's, PartyRole 17) | System: `RfqDisclosureSystemTest`; Unit: `RfqEngineDisclosureTest` |
| AC-RFQ-33 | EXPLICIT mode: HIT_LIFT on TRADEABLE quote -> ExecutionReport to both parties | System: `RfqMessagesSystemTest.aDealerToClientRfqEndToEnd`, `RfqSystemTest.rfqCreateRespondSelectExecuteHappyPath` |
| AC-RFQ-34 | EXPLICIT mode: acceptance of a withdrawn quote -> ExecutionReport reject (150=8) (api-contracts Refusals) | System: `RfqAcceptanceSystemTest.anAcceptanceOfAWithdrawnQuoteIsRefused` |
| AC-RFQ-35 | AUTO_BEST mode: top-ranked TRADEABLE quote auto-executed at window close | System: `RfqAutoBestSystemTest.theVenueExecutesAgainstTheBestQuoteWhenQuotingCloses` |
| AC-RFQ-36 | Under dealer-feedback `TRADED_AWAY` (T-0314; was `done-away-notification=true`): non-selected dealers receive `QuoteResponse` (35=AJ) with `QuoteRespType=5 (Done Away)` naming their own quote (ADR 047; was: QuoteStatusReport 297=17) | System: `RfqSystemTest.rfqDoneAwayResponseHandled`, `TopologyCRfqSystemTest.rfqDoneAwayResponseHandled`, `RfqMessagesSystemTest.aDealerToClientRfqEndToEnd` |
| AC-RFQ-37 | `done-away-notification=false`: non-selected dealers receive QuoteStatusReport Expired | Superseded by AC-RFQ-148 (T-0314): under `NONE` a dealer with a live quote is told `QuoteStatus=6` |
| AC-RFQ-38 | Winning dealer receives only ExecutionReport; not a DONE_AWAY notification | System: `RfqAcceptanceSystemTest.theRequesterAcceptsANonBestQuoteAndOnlyTheLoserIsToldDoneAway`, `RfqSystemTest.rfqDoneAwayResponseHandled` |
| AC-RFQ-39 | Requester passes -> RFQ CANCELLED; requester told 297=4, every dealer QuoteResponse 694=6 | System: `RfqAcceptanceSystemTest.theRequestersPassEndsTheRfqAndEveryDealerIsTold` |
| AC-RFQ-40 | Requester's QuoteCancel while OPEN -> `BusinessMessageReject` (380=6); a requester ends its RFQ by passing (ADR 047) | System: `RfqSystemTest.rfqCancellationByInitiator`, `TopologyCRfqSystemTest.rfqCancellationByInitiator` |
| AC-RFQ-41 | Requester's QuoteCancel while QUOTES_PRESENTED -> `BusinessMessageReject` (380=6) (ADR 047) | System: `RfqAcceptanceSystemTest.aRequestersQuoteCancelOnceQuotesArePresentedIsRefused`; while OPEN, `RfqSystemTest.rfqCancellationByInitiator` |
| AC-RFQ-42 | Requester sends COVER (QuoteRespType=4) -> `BusinessMessageReject` (380=0); the RFQ goes on (ADR 047: cover is the venue's feedback to dealers, RQ-14) | System: `RfqAcceptanceSystemTest.aRequestersCoverExpiredOrEndIsRefusedAndTheRfqGoesOn` |
| AC-RFQ-43 | Negotiation enabled: COUNTER -> dealer updates quote -> requester HIT_LIFT -> trade | Built (T-0357): the dealer re-quotes, the requester accepts the re-quote. Unit: `RfqEngineCounterTest.aReQuoteReplacesTheCounteredQuoteAndIsShownWithTheCountersReference`; System: `RfqCounterSystemTest.aCounterReQuotedIsShownWithTheCountersQuoteRespIdAndTheReQuoteIsAccepted` |
| AC-RFQ-44 | Negotiation: second COUNTER targeting same dealer -> rejected | Built (T-0357): QuoteStatusReport 297=5 "A dealer is countered once per RFQ". Unit: `RfqEngineCounterTest.refusalsOfACounterGoToTheRequesterWithItsCountersReference`; System: `RfqCounterSystemTest.aCounterDeclinedLeavesTheQuoteStandingAndTheRequestOpenForAnotherQuote` |
| AC-RFQ-45 | Negotiation timer elapses while NEGOTIATING -> RFQ EXPIRED; both parties notified | Built differently (T-0357, Rule NEG item 6): the counter ends and the quote stands; the RFQ returns to QUOTES_PRESENTED (or OPEN), both sides told 297=0 "Counter expired: the quote stands". Unit: `RfqEngineCounterTest.theReplyWindowEndsTheCounterTellsBothSidesAndReArmsTheSelectionTimer`; System: `RfqCounterSystemTest.aCounterLeftToTheReplyWindowEndsAndBothSidesAreToldTheQuoteStands` |
| AC-RFQ-46 | RFQ trade print published to market data feed; quote prices not published | Not built: the trade print, RQ-7 (#307) |
| AC-RFQ-47 | RFQ executed price updates RFQ venue slot in LastTradePriceCache; CLOB slot unchanged | Unit |
| AC-RFQ-48 | RFQ trade on a BOTH-mode instrument does not affect the resting order book (and so triggers no CLOB stop order) | System: `RfqAcceptanceSystemTest.anRfqTradeLeavesTheBookAlone` |
| AC-RFQ-49 | Multi-dealer RFQ: requester selects non-best tradeable quote -> trade at that price | System: `RfqAcceptanceSystemTest.theRequesterAcceptsANonBestQuoteAndOnlyTheLoserIsToldDoneAway` |
| AC-RFQ-50 | Every dealer passes (as the sole dealer of a W-4 RFQ does) -> RFQ EXPIRED at once, requester told 297=7 "No quotes" | System: `RfqLifecycleSystemTest.whenEveryDealerPassesTheRfqEndsAtOnce` |
| AC-RFQ-51 | While NEGOTIATING, requester sends HIT_LIFT against a non-countered dealer's ACTIVE_TRADEABLE quote -> trade executes; RFQ EXECUTED; targeted dealer receives QuoteStatusReport | Built (T-0357): the countered dealer is a losing dealer, told by the dealer-feedback level (TE-5 as built). Unit: `RfqEngineCounterTest.theCounteredQuoteCannotBeHitButAnotherCanWhileNegotiating` |
| AC-RFQ-52 | While NEGOTIATING, requester sends QuoteCancel -> RFQ CANCELLED; targeted dealer and all active-quote dealers notified | Built differently (ADR 047): a requester's QuoteCancel is refused (BusinessMessageReject 380=6); it ends its RFQ by Pass, AC-RFQ-53 |
| AC-RFQ-53 | While NEGOTIATING, requester sends QuoteRespType=Pass -> RFQ CANCELLED; same notifications as QuoteCancel | Built (T-0357): Unit: `RfqEngineCounterTest.theRequesterPassingDuringACounterEndsTheRfqAndTellsEveryDealer` |
| AC-RFQ-54 | `negotiation-timeout-seconds` set, fires, and zero `ACTIVE_TRADEABLE` quotes remain after counter dealer's quote reverts -> RFQ EXPIRED; both requester and targeted dealer notified | Built differently (T-0357): the countered quote stands when the reply window passes, so a tradeable quote is always left; the RFQ returns (AC-RFQ-54a) |
| AC-RFQ-54a | `negotiation-timeout-seconds` set, fires, and ≥1 `ACTIVE_TRADEABLE` quote remains (including the reverted counter dealer's quote) -> RFQ transitions to `QUOTES_PRESENTED`; requester receives updated quote presentation; targeted dealer receives `QuoteStatusReport` indicating counter expired | Built (T-0357): the requester and the dealer are told QuoteStatusReport 297=0 "Counter expired: the quote stands" about the quote, not shown it again (it is unchanged). Unit: `RfqEngineCounterTest.theReplyWindowEndsTheCounterTellsBothSidesAndReArmsTheSelectionTimer` |
| AC-RFQ-55 | Window timer fires while NEGOTIATING (negotiation timer disabled or still running) -> RFQ EXPIRED unconditionally | Built differently (T-0357, design "Counters"): a counter comes only after its quote is shown, so the window closing during one (under `LIVE`) closes quoting and the RFQ stays NEGOTIATING; the bound is the reply window. Unit: `RfqEngineCounterTest.quotingClosingDuringACounterLeavesTheRfqNegotiatingUntilTheCounterEnds` |
| AC-RFQ-55a | Window timer fires while NEGOTIATING -> dealer in COUNTERED state receives terminal QuoteStatusReport (35=AI) QuoteStatus=7 before RFQ_EXPIRED event is emitted (Rule TC) | Built differently (T-0357): as AC-RFQ-55, nothing ends. Unit: `RfqEngineCounterTest.quotingClosingDuringACounterLeavesTheRfqNegotiatingUntilTheCounterEnds` |
| AC-RFQ-55b | Window timer fires while NEGOTIATING -> negotiation timer handle is cancelled before EXPIRED state is committed; no spurious quote-reversion event after RFQ is terminal (Rule TC) | Built (T-0357): a reply timer carries the countered quote and a selection timer its generation; a stale one does nothing. Unit: `RfqEngineCounterTest.aReplyTimerForACounterThatHasEndedDoesNothing`, `theReplyWindowEndsTheCounterTellsBothSidesAndReArmsTheSelectionTimer` |
| AC-RFQ-56 | Dealer responds to counter after negotiation timer has fired -> rejected with QuoteRequestReject | Built differently (T-0357, api-contracts Refusals): QuoteStatusReport 297=5 "No counter outstanding on this quote" about the dealer's quote. Unit: `RfqEngineCounterTest.anAnswerWithNoCounterOutstandingIsRefusedAboutTheDealersQuote` |
| AC-RFQ-57 | `selection-timeout-seconds` set and fires while QUOTES_PRESENTED -> RFQ EXPIRED; requester told 297=7, Text="Selection timeout expired"; every dealer QuoteResponse 694=3 | System: `RfqLifecycleSystemTest.theSelectionTimeoutEndsAnRfqTheRequesterLeftAlone` |
| AC-RFQ-58 | `selection-timeout-seconds=0` (default): requester may hold QUOTES_PRESENTED indefinitely without a timeout firing | System: `RfqSystemTest.rfqWithNoSelectionTimeoutTheRequesterMayHoldTheQuotes`; Unit |
| AC-RFQ-59 | Requester disconnects while OPEN -> RFQ CANCELLED; every dealer QuoteResponse 694=6, Text="Requester disconnected" (DC-1) | System: `RfqLifecycleSystemTest.theRequestersDisconnectEndsItsRfqAndTheDealersAreTold` |
| AC-RFQ-60 | Dealer disconnects while OPEN, `rfq-cancel-on-disconnect=true` -> its quote withdrawn; the requester told 297=6; the dealer is away and not told (api-contracts 10) (DC-2) | System: `RfqLifecycleSystemTest.aDealersDisconnectWithdrawsItsQuoteAndItLogsOnAgain` |
| AC-RFQ-60a | A session registered while its dealer was away, handed to the dealer's logon as a new session object, is not a displacement: the dealer's next disconnect withdraws its quotes (DC-2, T-0342) | Unit: `ArtioMarketAcceptorRfqTest.aSessionRegisteredAwayReplacedByANewObjectAtTheLogonIsNotDisplaced` |
| AC-RFQ-61 | Dealer disconnects while QUOTES_PRESENTED, CoD=true, sole TRADEABLE dealer -> quote withdrawn; RFQ EXPIRED | System: `RfqAcceptanceSystemTest.theSoleDealersDisconnectAfterTheCloseEndsTheRfq` |
| AC-RFQ-62 | Dealer disconnects while QUOTES_PRESENTED, CoD=true, other TRADEABLE dealers remain -> quote withdrawn; requester may still select remaining quotes | System: `RfqAcceptanceSystemTest.aDealersDisconnectAfterTheCloseLeavesTheOtherQuotes` |
| AC-RFQ-63 | Dealer disconnects while QUOTES_PRESENTED, CoD=false -> quote survives; requester HIT_LIFT -> trade executes; dealer receives ExecutionReport on reconnect via gap-fill | System: `RfqLifecycleSystemTest.aDealerAwayWithCancelOnDisconnectOffKeepsItsQuoteAndGetsItsFillOnReturn` |
| AC-RFQ-64 | Counter-target dealer disconnects while NEGOTIATING, CoD=true -> counter expired; RFQ returns to QUOTES_PRESENTED (or EXPIRED if no other tradeable quotes) | Built (T-0357): Unit: `RfqEngineCounterTest.theCounteredDealerGoingDownWithdrawsItsQuoteAndEndsTheCounter` |
| AC-RFQ-65 | Counter-target dealer disconnects while NEGOTIATING, CoD=false -> negotiation timer fires -> RFQ EXPIRED | Built differently (T-0357): the reply window ends the counter and the quote stands (AC-RFQ-45). Unit: `RfqEngineCounterTest.theReplyWindowEndsTheCounterTellsBothSidesAndReArmsTheSelectionTimer` |
| AC-RFQ-66 | Dealer reconnect after CoD=true: Logon refused until its withdrawals are processed, at most 10 s (DC-3) | System: `RfqLifecycleSystemTest.aDealersLogonIsRefusedWhileTheLogonGateIsShut`; Unit (`ArtioMarketAcceptorRfqTest`) |
| AC-RFQ-67 | Superseded (api-contracts 10): no RFQ notice other than an ExecutionReport is kept for a participant that is away, so withdrawal confirmations are not resent | System: `RfqAcceptanceSystemTest.aDealerBackSoonAfterLeavingIsNotToldOfAnRfqThatEndedWhileItWasAway`; Unit (`ArtioRfqResponsePollerTest.aNoticeForATargetThatIsAwayIsNotKeptButAnExecutionReportIs`, `RfqEventPublisherTest.aDealerThatIsAwayIsSentOnlyItsExecutionReports`, `RfqLifecycleTest.aDealerIsAwayFromItsDisconnectUntilItsNextLogon`) |
| AC-RFQ-68 | Dealer reconnect after CoD=false: Logon not gated; dealer may immediately submit new quotes | System: `RfqLifecycleSystemTest.aDealerAwayWithCancelOnDisconnectOffKeepsItsQuoteAndGetsItsFillOnReturn`; Unit (`ArtioMarketAcceptorRfqTest`) |
| AC-RFQ-69 | WithdrawAllQuotes and window-close for the same RFQ processed sequentially; no duplicate state transitions | Unit |
| AC-RFQ-70 | Inbound QuoteResponse with QuoteRespType=3 (Expired) -> BusinessMessageReject; RFQ state unchanged | System: `RfqAcceptanceSystemTest.aRequestersCoverExpiredOrEndIsRefusedAndTheRfqGoesOn` |
| AC-RFQ-71 | Inbound QuoteResponse with QuoteRespType=7 (End) -> BusinessMessageReject; RFQ state unchanged | System: `RfqAcceptanceSystemTest.aRequestersCoverExpiredOrEndIsRefusedAndTheRfqGoesOn` |
| AC-RFQ-72 | Inbound QuoteResponse with QuoteRespType=5 (Done Away) -> BusinessMessageReject; value is outbound-only | System: `RfqMessagesSystemTest.doneAwayFromTheRequesterIsRefusedNotTakenAsAPass` |
| AC-RFQ-73 | While NEGOTIATING, requester sends COUNTER to a different dealer -> BusinessMessageReject; RFQ remains NEGOTIATING | Built differently (T-0357, api-contracts Refusals): QuoteStatusReport 297=5 "Counter already outstanding". Unit: `RfqEngineCounterTest.refusalsOfACounterGoToTheRequesterWithItsCountersReference` |
| AC-RFQ-74 | `quantity-matching=EXACT`: dealer quotes different quantity -> QuoteStatusReport rejected | System: `RfqAcceptanceSystemTest.aQuoteForAnotherQuantityIsRefused` |
| AC-RFQ-75 | `quantity-matching=EXACT`: dealer quotes matching quantity -> quote accepted | System: `RfqAcceptanceSystemTest.aQuoteForAnotherQuantityIsRefused`, `RfqMessagesSystemTest.aDealerToClientRfqEndToEnd` |
| AC-RFQ-76 | `quantity-matching=DEALER_QUANTITY`: dealer quotes less than requested -> accepted; execution at quoted quantity | Unit: `RfqSettingsBehaviourTest.dealerQuantityTradesTheQuotesSizeOnBothSides` (T-0304) |
| AC-RFQ-77 | `quantity-matching=DEALER_QUANTITY`: dealer quotes more than requested -> accepted; execution at quoted quantity | Unit: `RfqSettingsBehaviourTest.dealerQuantityTradesAnOverQuoteAtItsSize` (T-0304) |
| AC-RFQ-78 | `quantity-matching=MINIMUM`: dealer quotes more than requested -> accepted; execution capped at requested quantity | Unit: `RfqSettingsBehaviourTest.minimumCapsAnOverQuoteAtTheRequestedQuantity`; System: `RfqSettingsSystemTest.anOverQuoteIsTakenAndTradesTheRequestedQuantity` (T-0304) |
| AC-RFQ-79 | `quantity-matching=MINIMUM`: dealer quotes less than requested -> accepted; execution at quoted quantity | Unit: `RfqSettingsBehaviourTest.minimumTradesAnUnderQuoteAtItsSize` (T-0304) |
| AC-RFQ-80 | `quantity-matching=MINIMUM` + `AUTO_BEST`: auto-selected quote executes at `min(quotedQty, requestedQty)` | Unit: `RfqSettingsBehaviourTest.underMinimumAutoBestRanksSizesCappedAtTheRequest` (T-0304) |
| AC-RFQ-81 | Under `SEALED` the requester is shown no QuoteID before quoting closes, so it can accept none; under `LIVE` (the default) a quote may be accepted while quoting is open (api-contracts 4; was: HIT_LIFT while OPEN refused under W-1) | System: `RfqLifecycleSystemTest.underSealedQuotesAreShownWhenQuotingCloses`, `RfqLifecycleSystemTest.underW3QuotingStaysOpenPastTheTimerUntilTheRequesterAccepts`; the engine's refusal: Unit (`RfqLifecycleTest.underSealedNoQuoteCanBeAcceptedBeforeQuotingCloses`) |
| AC-RFQ-82 | As AC-RFQ-81, under W-2 | System: `RfqAcceptanceSystemTest.underSealedAndW2QuotesAreShownWhenTheMinimumHaveQuoted` |
| AC-RFQ-83 | As AC-RFQ-81, under W-4 | System: `RfqAcceptanceSystemTest.underSealedAndW4TheFirstQuoteIsShownAsItClosesQuoting` |
| AC-RFQ-84 | Requester sends COUNTER while OPEN (W-1 strategy) -> BusinessMessageReject; RFQ remains OPEN | Built differently (T-0357): under `LIVE` a counter on a quote shown is taken while OPEN, as a hit is; under `SEALED` QuoteStatusReport 297=5 "Quotes are shown when quoting closes". Unit: `RfqEngineCounterTest.underLiveACounterMayComeWhileQuotingIsOpenAndReturnsTheRfqToOpen`, `underSealedACounterBeforeQuotingClosesIsRefused` |
| AC-RFQ-85 | Dealer sends a Quote update while QUOTES_PRESENTED -> `QuoteStatusReport` 297=5 "Quote window has closed" (ADR 047; was: QuoteRequestReject); the quote is unchanged | System: `RfqAcceptanceSystemTest.aQuoteAfterQuotingHasClosedIsRefused`, `RfqMinDealerWindowSystemTest.rfqMinDealerWindowStrategyPicksBestSubset` |
| AC-RFQ-86 | Dealer sends a new Quote while QUOTES_PRESENTED -> `QuoteStatusReport` 297=5 "Quote window has closed" (ADR 047) | System: `RfqAcceptanceSystemTest.aQuoteAfterQuotingHasClosedIsRefused` |
| AC-RFQ-87 | `RfqProcessorPool` exhausted: `QuoteRequestReject` (35=AG) emitted with `QuoteReqRejReason=99` and `Text="RFQ capacity exceeded"` (exact string) | System: `RfqAutoBestSystemTest.aRequestBeyondTheVenuesCapacityIsRefused`; Unit ([`RfqEngineEndToEndTest.shouldRejectQuoteRequestWhenProcessorPoolExhausted`](../../../../market-rfq/src/test/java/com/soliscode/market/rfq/RfqEngineEndToEndTest.java), [`RfqProcessorPoolDispatchTest.shouldRejectFurtherRequestsWhenPoolFullySaturatedAndNoneTerminal`](../../../../market-rfq/src/test/java/com/soliscode/market/rfq/RfqProcessorPoolDispatchTest.java)) |
| AC-RFQ-88 | `MarketConfigValidator` rejects startup with FATAL if `execution-mode=AUTO_BEST` and `quote-type.default-value=INDICATIVE` are configured together | Unit: `RfqSettingsValidatorTest.autoBestWithAnIndicativeDefaultIsRefused` (T-0304) |
| AC-RFQ-89 | `dealer-feedback=NONE` (T-0314; was `done-away-notification=false`) with a multi-dealer instrument (allowlist > 1 entry or `min-dealer-count > 1`): `MarketConfigValidator` emits a startup WARN containing the instrument ID; startup succeeds | Unit: `RfqSettingsValidatorTest.dealerFeedbackNoneOnAMultiDealerInstrumentWarnsNamingIt` (T-0304, T-0314) |
| AC-RFQ-89a | `quote-window-type=MIN_DEALER` and `min-dealer-count=1` for an instrument with eligible dealer count > 1: `MarketConfigValidator` emits a startup WARN containing the instrument ID and eligible dealer count; startup succeeds | Unit: `RfqSettingsValidatorTest.aMinDealerThresholdOfOneWithSeveralDealersWarnsCountingEveryDealerWhenNoListIsGiven` (T-0304) |
| AC-RFQ-89b | `anonymization.strategy=POST_TRADE` and `dealer-feedback=NONE` (T-0314; was `done-away-notification=false`) for a multi-dealer instrument: `MarketConfigValidator` emits a startup WARN containing the instrument ID; startup succeeds | Unit: `RfqSettingsValidatorTest.dealerFeedbackNoneWithPostTradeOrFullDisclosureWarnsOfThatToo` (T-0304, T-0314) |
| AC-RFQ-90 | `execution-mode=AUTO_BEST` with `quantity-matching=DEALER_QUANTITY`: `MarketConfigValidator` emits a startup WARN containing the instrument ID; startup succeeds | Unit: `RfqSettingsValidatorTest.autoBestWithDealerQuantityWarns` (T-0304) |
| AC-RFQ-91 | QuoteStatusRequest naming the instrument (FIX 4.4 has no QuoteReqID on it) -> one QuoteStatusReport per live quote of the session's and, since T-0363, one per open RFQ of the session's (as requester or invited dealer), each echoing QuoteStatusReqID | System: `RfqLifecycleSystemTest.aStatusRequestReportsTheLiveQuotesAsEachSessionKnowsThem` |
| AC-RFQ-92 | QuoteStatusRequest with valid QuoteReqID + QuoteID -> single QuoteStatusReport for that specific quote with current state | System: `RfqLifecycleSystemTest.aStatusRequestReportsTheLiveQuotesAsEachSessionKnowsThem` |
| AC-RFQ-93 | QuoteStatusRequest with no filter fields -> QuoteStatusReport for every active quote across all RFQ sessions for the requesting FIX session | System: `RfqAcceptanceSystemTest.aStatusRequestWithoutFiltersCoversEveryRfqAndAnUnknownQuoteIsNotFound` |
| AC-RFQ-94 | QuoteStatusRequest naming a QuoteID or instrument the session does not know, or matching no open RFQ, live quote or disconnect record of the session's (T-0363) -> QuoteStatusReport 297=9, QuoteStatusReqID and the QuoteID named echoed, nothing of another session's RFQ | System: `RfqAcceptanceSystemTest.aStatusRequestWithoutFiltersCoversEveryRfqAndAnUnknownQuoteIsNotFound`, `RfqLifecycleSystemTest.aStatusRequestReportsTheLiveQuotesAsEachSessionKnowsThem` |
| AC-RFQ-95 | QuoteStatusRequest naming another session's QuoteID -> QuoteStatusReport 297=9: ids are the session's own, so it names nothing (ADR 047; was: BusinessMessageReject 380=6) | System: `RfqAcceptanceSystemTest.aStatusRequestWithoutFiltersCoversEveryRfqAndAnUnknownQuoteIsNotFound` |
| AC-RFQ-95a | T-0363: QuoteStatusRequest in standard FIX 4.4 for every instrument (Symbol `[N/A]`), by the RFQ's id, by quote and by instrument -> the session's open RFQs (297=0, ExpireTime) and live quotes; to a dealer its invitations (0, or 11 once passed) and its quote; another session's QuoteID 297=9 | System: `RfqQuoteStatusSystemTest.aStatusRequestIsAnsweredForEachWayFix44AsksWithTheSessionsOwnOnly`; Unit: `RfqLifecycleTest.aStatusRequestIsNarrowedToOneRfqOneQuoteOrOneInstrument`, `RfqLifecycleTest.aDealersInvitationIsReportedOpenOrPassedOn`, `ArtioFixTranslatorRfqTest.aStatusRequestTakesEveryWayFix44Asks` |
| AC-RFQ-95b | T-0363: after a requester's reconnect, QuoteStatusRequest -> its RFQs the disconnect ended (297=6, "Requester disconnected", its own QuoteReqID) and its RFQs open since | System: `RfqQuoteStatusSystemTest.afterARequestersReconnectTheAnswerShowsWhatIsOpenAndWhatTheDisconnectEnded`; Unit: `RfqLifecycleTest.afterAReconnectTheRequesterIsToldWhatItsDisconnectEnded`, `ArtioRfqResponsePollerTest.aStatusReportNamesTheIdsTheParticipantKnowsOnANewLogon` |
| AC-RFQ-95c | T-0363: after a dealer's reconnect with `rfq-cancel-on-disconnect` on, QuoteStatusRequest -> its quotes the disconnect withdrew (297=6, "Quote withdrawn: the dealer disconnected", its own QuoteID); with it off, the quote reported live | System: `RfqQuoteStatusSystemTest.afterADealersReconnectTheAnswerShowsTheQuoteItsDisconnectWithdrew`; Unit: `RfqLifecycleTest.afterAReconnectADealerIsToldItsQuoteWasWithdrawnAndWhatIsStillOpen`, `RfqLifecycleTest.withCancelOnDisconnectOffADealersQuoteIsReportedLiveAfterAReconnect` |
| AC-RFQ-95d | T-0363: what a disconnect ended is reported while the venue remembers its RFQ (ADR 044), not after; SubscriptionRequestType 2 or an unknown value -> 297=5 | Unit: `RfqLifecycleTest.whatADisconnectEndedIsReportedWhileTheVenueRemembersItsRfq`, `ArtioFixTranslatorRfqTest.aStatusRequestTakesEveryWayFix44Asks`; System: `RfqQuoteStatusSystemTest.aStatusRequestIsAnsweredForEachWayFix44AsksWithTheSessionsOwnOnly` |
| AC-RFQ-96 | QuoteRequest when none of the instrument's eligible dealers is logged on -> `QuoteRequestReject` (35=AG, 658=8 No Market for Instrument), `Text="No eligible dealers for this instrument"` (api-contracts Refusals) | System: `RfqAcceptanceSystemTest.aRequestNoLoggedOnDealerCanAnswerIsRefused` |
| AC-RFQ-96a | T-0352: an instrument naming no dealer list, `no-dealer-list: EVERYONE` (default) -> every logged-on `DEALER` or `BOTH` firm session but the requester is invited, a dealer logging on later included for the next RFQ | System: `RfqSettingsSystemTest.anInstrumentNamingNoListIsQuotedByEveryDealerLoggedOnButNotTheRequester`, `.aDealerLoggingOnLaterIsInvitedToTheNextRfqOnAnInstrumentNamingNoList` |
| AC-RFQ-96b | T-0352: an instrument naming no dealer list, `no-dealer-list: REJECT` -> `QuoteRequestReject` 658=8, `Text="No dealer list for this instrument"`, no invitation, while dealers are logged on; a listed instrument is unaffected | System: `RfqNoDealerListRejectSystemTest` |
| AC-RFQ-97 | The requester can accept only by a QuoteID it was shown; any other -> BusinessMessageReject 380=1 (Unknown ID), "Unknown QuoteID", BusinessRejectRefID the QuoteRespID, and the RFQ goes on (api-contracts Refusals; was: W-3 HIT_LIFT with no quotes -> BusinessMessageReject) | System: `RfqAcceptanceSystemTest.anAcceptanceNamingAnUnknownQuoteIdIsRefused` |
| AC-RFQ-98 | `done-away-notification=true` (T-0314: dealer-feedback `TRADED_AWAY`; the notice as TE-5 as built): requester sends HIT_LIFT against non-countered dealer while NEGOTIATING → RFQ EXECUTED; COUNTERED dealer receives `QuoteStatusReport` (35=AI, `QuoteStatus=17 (Canceled)`, `Text="Done Away"`); COUNTERED dealer's quote transitions to `WITHDRAWN`; negotiation timer cancelled before EXECUTED committed | Built (T-0357) as TE-5 as built: the countered dealer is told as any losing dealer, QuoteResponse 694=5 under `TRADED_AWAY`. Unit: `RfqEngineCounterTest.theCounteredQuoteCannotBeHitButAnotherCanWhileNegotiating` |
| AC-RFQ-99 | `done-away-notification=false` (T-0314: dealer-feedback `NONE`; the notice as TE-5 as built): requester sends HIT_LIFT against non-countered dealer while NEGOTIATING → RFQ EXECUTED; COUNTERED dealer receives `QuoteStatusReport` (35=AI, `QuoteStatus=7 (Expired)`); COUNTERED dealer's quote transitions to `WITHDRAWN`; negotiation timer cancelled before EXECUTED committed | Built (T-0357) as TE-5 as built: under `NONE` the countered dealer is told only that its quote was removed, as any losing dealer (`RfqEngineDealerFeedbackTest`) |
| AC-RFQ-100 | T-0306: an RFQ trade over a restart of a venue with persistence -> both fills carry one trade id (SecondaryExecID 527); ExecIDs from the RFQ event journal: a resend after the restart gives the same ExecIDs, and the next RFQ (with an RFQ id above the last run's) gets ExecIDs and a trade id no earlier report had | System: `RfqRestartSystemTest.anRfqTradesExecIdsAreStableAcrossARestartAndNoLaterReportReusesOne`; Unit: `RfqRestartTest.bothLegsOfATradeCarryOneTradeIdFromTheExecutingCommandsNumber`, `RfqRestartSessionTest.anExecutionReportsExecIdIsItsJournalPositionAndTheTradeIdIsSecondaryExecId`, `ChronicleRfqStoresTest` |
| AC-RFQ-101 | T-0306: an RFQ open at a restart, `restart.open-rfqs` END (default) -> ended "Venue restarted": the requester QuoteStatusReport 297=6 under its own QuoteReqID, each invited dealer 297=6 about the RFQ, by resend at logon; a QuoteStatusRequest after logon reports it; the next RFQ has a new id; an RFQ that traded or ended before is not told again | System: `RfqRestartSystemTest.anRfqOpenAtARestartIsEndedAndTheRequesterAndTheDealerAreTold`; Unit: `RfqRestartTest`, `RfqRestartSessionTest.atStartUpWhatTheLastRunJournaledIsSentToEachParticipantsSessionByParticipantId` |
| AC-RFQ-102 | T-0306: every RFQ command numbered and logged with the venue time before it is applied, the numbering continuing across restarts; T-0310: the venue's RFQ ids continue from the replayed log, the clients' ids from the journal's context records; the reported position never passes a report still pending; `restart.open-rfqs` an unknown value refused at start-up, REBUILD without persistence too | Unit: `RfqRestartTest.everyCommandIsNumberedAndLoggedWithTheVenueTimeBeforeItIsAppliedContinuingFromTheLog`, `RfqRestartSessionTest.theStartTakesInTheContextThenDeliversFromReported`, `RfqRestartSessionTest.theReportedPositionNeverPassesAReportStillPendingAndMovesOnOnceItIsSent`, `RfqSettingsValidatorTest.restartOpenRfqsEndStartsRebuildNeedsPersistenceAndOthersAreRefused` |
| AC-RFQ-103 | T-0311: a request naming dealer firms (Parties, PartyRole 35) invites only their dealers logged on, every session of each; an SEF-style "RFQ to 3" naming three firms invites them | System: `RfqDealerSelectionSystemTest.anRfqToThreeNamingThreeFirmsInvitesTheirDealersOnly`, `.aRequestNamingFirmsInvitesThoseFirmsOnly`; Unit: `RfqDealerSelectionTest` |
| AC-RFQ-104 | T-0311: a request naming none invites every eligible dealer but the requester's own firm's; the maximum doesn't limit it | System: `RfqDealerSelectionSystemTest.askingAllInvitesEveryDealerButTheRequestersOwnFirm`; Unit: `RfqDealerSelectionTest.theMaximumDoesNotLimitAskingAll` |
| AC-RFQ-105 | T-0311: more firms named than the instrument's maximum -> 658=8, "More dealers named (n) than this instrument's maximum (m)"; than `max-dealers` -> 658=8 before the QuoteReqID is taken | System: `RfqDealerSelectionSystemTest.namingMoreFirmsThanTheMaximumIsRefused8`; Unit: `ArtioFixTranslatorRfqTest.namingMoreFirmsThanTheVenuesMaximumIsRefused8` |
| AC-RFQ-106 | T-0311: fewer dealer firms to ask than the minimum, by naming too few or by named firms logged off -> 658=8, "Fewer dealers than this instrument's minimum (m): k can be asked" | System: `RfqDealerSelectionSystemTest.anRfqToThreeNamingTwoFirmsIsRefused8`, `.anRfqToThreeWithANamedFirmLoggedOffIsRefused8` |
| AC-RFQ-107 | T-0311: naming the requester's own firm, a firm not on the instrument's list, or one outside the requester firm's relationships -> 658=6, "Dealer firm f may not be asked" | System: `RfqDealerSelectionSystemTest.namingTheRequestersOwnFirmIsRefused6`, `.namingAFirmNotOnTheInstrumentsListIsRefused6`, `.namingAFirmOutsideTheRelationshipsIsRefused6` |
| AC-RFQ-108 | T-0311: a requester firm with relationships asking all invites only the related firms' dealers | System: `RfqDealerSelectionSystemTest.askingAllUnderRelationshipsInvitesOnlyTheRelatedFirms` |
| AC-RFQ-109 | T-0311: a malformed named dealer (PartyIDSource not D, a PartyID that is no firm id, a PartyRole missing, a field before its PartyID) -> 658=99 naming the field, before the QuoteReqID is taken | System: `RfqDealerSelectionSystemTest.aNamedDealerWithAnotherPartyIdSourceIsRefused99`; Unit: `ArtioFixTranslatorRfqTest.aMalformedNamedDealerIsRefused99BeforeItsQuoteReqIdIsTaken`, `QuoteRequestPartiesReaderTest` |
| AC-RFQ-110 | T-0311 (W-4): under FIRST_RESPONSE one named firm is taken and a request reaching more than one firm refused 658=99 | System: `RfqDealerSelectionSystemTest.underFirstResponseOneNamedFirmIsTakenAndAskingAllIsRefused99` |
| AC-RFQ-111 | T-0311: the bounds resolve instrument -> group -> venue and change at runtime for the next RFQ; a change leaving an instrument's min above its max, a max above `max-dealers`, a value below 1, or a FIRST_RESPONSE window with a min above 1 is refused, and so is the same at start-up | System: `RfqDealerSelectionSystemTest.aRuntimeChangeOfTheGroupsMinimumAppliesToTheNextRfq`, `.anInstrumentsOwnMaximumIsKept`, `.aRuntimeChangeOfAnInstrumentsMaximumAppliesToTheNextRfq`; Unit: `RfqSettingsValidatorTest`, `InstrumentGroupConfigurationTest.rfqDealerBoundsCheckFailsStartUpOnAnInstrumentRestoredOutsideTheBounds`, `RfqDealerBoundsCheckTest`, `AdminInstrumentRfqDealerBoundsTest` |
| AC-RFQ-112 | T-0307 (RQ-7, ADR 049 §6): an RFQ trade -> one TradeCaptureReport (35=AE) to each side's firm's drop-copy session: 828=0, 829=2 (`market.drop-copy.trd-sub-type.rfq`), 880 and 527 the trade id (the ExecutionReports' SecondaryExecID), 571 the drop copy's own increasing counter, 552=2 with OrderIDs `R<n>-1` / `R<n>-2` and each side's Account; an order-book report 829=1 and 880 its fill id, 880 off for an auction fill, 829 off at -1; a configured drop-copy session gets the reports made before its first logon, and after a clean logout, at its next logon | System: `RfqDownstreamSystemTest.anRfqTradeReachesTheReportsDropCopyMarketDataVolumeAuditAndSettlement`; Unit: `ArtioTradeCaptureReportBuilderDropCopyTest.buildMarksTheMechanismAndTheSharedIds`, `.buildLeavesOff880ForAnAuctionFillAnd829WhenSetToMinus1`, `RfqTradeDownstreamTest.theDownstreamCopiesTheTradeToDropCopyVolumePositionsAndTheRfqLastPrice`, `DropCopyDispatcherTest.aHeldSessionQueuesReportsBeforeItsFirstLogonAndItsLogonBindsThem`, `.aCleanLogoutKeepsTheQueueForTheNextLogon`, `.theResetHoldsTheConfiguredSessionsAgain` |
| AC-RFQ-113 | T-0307 (MD-1, MD-2, ADR 049 §5, §8): an RFQ trade -> a trade print (35=X 269=2, 278 the trade id, 270, 271) marked 275=RFQ by default, or 625 / 277 / none by `market.market-data.rfq-trade-mark.field`; a snapshot's last-trade entry carries the mark; no QuoteID, no MDEntryOriginator; the SBE feed's `TradeReport.mechanism` RFQ; the relay sends it in a frame type of its own, which a relay of the previous release skips | System: `RfqDownstreamSystemTest.anRfqTradeReachesTheReportsDropCopyMarketDataVolumeAuditAndSettlement`; Unit: `MdFixAcceptorBridgeTest.onRfqTradeDispatchesATradePrintMarkedMdMktRfqByDefault`, `.onRfqTradeCarriesTheConfiguredMarkAndOrderBookTradesNone`, `.onRfqTradeIsTheLastTradeOfSnapshotsWithItsMark`, `Fix44StandardPluginTest.rfqTradePrintCarriesTheMarkAfterTheSizeAsMdMkt` (and `_asTradingSessionSubId`, `_asTradeCondition`, `rfqTradePrintWithNoMarkIsAnOrdinaryTradeEntry`, `snapshotLastTradeEntryCarriesTheRfqMark`), `Fix50Sp2StandardPluginTest.rfqTradePrintBodyCarriesTheMarkLikeFix44`, `SbeDefaultPluginTest.onTradeRfqEmitsTradeReportWithMechanismRfqAtTheEndOfTheBlock`, `RfqTradePrintChannelTest`, `MdEventPumpTest.rfqTradePrintsAreDrainedAfterTheEventChannelToOnRfqTrade`, `RelayMatchingEventPublisherTest.rfqTradeIsPublishedAsAnRfqTradeFrameWhileTheLeaseIsHeld`, `MatchingEventCodecTest.rfqTradeSubTypeIsNoneThePreviousReleaseKnows` |
| AC-RFQ-114 | T-0307: an RFQ trade counts in the daily volume and position of each side's own account (the Account on its QuoteRequest or Quote), so a later order meets its MAX_DAILY_QTY / MAX_DAILY_NOTIONAL with it | System: `RfqDownstreamSystemTest.anRfqTradeReachesTheReportsDropCopyMarketDataVolumeAuditAndSettlement`; Unit: `RfqTradeDownstreamTest.theDownstreamCopiesTheTradeToDropCopyVolumePositionsAndTheRfqLastPrice` |
| AC-RFQ-115 | T-0307 (MD-3): an RFQ trade sets the instrument's RFQ last-price slot, never the order-book slot stop triggers read | System: `RfqDownstreamSystemTest.anRfqTradeReachesTheReportsDropCopyMarketDataVolumeAuditAndSettlement`; Unit: `RfqTradeDownstreamTest.theDownstreamCopiesTheTradeToDropCopyVolumePositionsAndTheRfqLastPrice` |
| AC-RFQ-116 | T-0307 (ADR 049 §4, §9): every trade has one audit trade record per side, RFQ legs (`RFQ`, ExecType 2, the trade id, the RFQ id as order, the leg's account, instrument, side, price, quantity, time, trading date) and order-book fills, busts and corrections; in Topology B read durably from the journals and written once across a restart; in A and C fed by the pollers, dropped and counted when the feed is full | System: `RfqDownstreamSystemTest.anRfqTradeReachesTheReportsDropCopyMarketDataVolumeAuditAndSettlement` (Topology A, file); `TopologyBRfqDownstreamSystemTest.anRfqTradeIsSettledAuditedOnceAndFedFromTheJournalAcrossARestart` (Topology B, the audit file across a restart, each leg once); Unit: `AuditTradeRecorderTest`, `AuditFeedTest`, `AuditStoresTest`, `TradeRecordsTest`, `ManifestHostResolverTest.onOneHostTheAuditRoleRecordsFromMatchingsQueueAndTheSessionProcessDoesNot`, `.withNoAuditRoleTheSessionProcessRecords` |
| AC-RFQ-117 | T-0307 (ADR 049 §2): the end of day sends the RFQ engine an EOD_CUT after matching's (since T-0523, with matching's `CLOSE_DAY`, after the RFQ cuts of any earlier dates it lacks; ADR 061 section 3); the settlement file of the date holds both sides' RFQ trades on their accounts with the order book's, dated by the RFQ cut; RFQ trades journaled before the first start of T-0307 are not settled | System: `RfqDownstreamSystemTest.anRfqTradeReachesTheReportsDropCopyMarketDataVolumeAuditAndSettlement`; `TopologyBRfqDownstreamSystemTest.anRfqTradeIsSettledAuditedOnceAndFedFromTheJournalAcrossARestart` (from the RFQ journal across a restart); Unit: `EodProcessorTest.aSecondSourceIsSettledInTheSameFileToItsOwnCut`, `.aRerunAfterOneSourcesCutReadsThatCutAgainAndTheOtherToItsMarker`, `.aSourcesFloorKeepsItsEarlierEventsOutEvenForAMissedDate`, `.aFloorOnceRecordedIsKeptAndZeroForAnEmptyJournal`, `EodControllerTest.aSecondSourcesMarkerIsAwaitedAndItsTradesAreInTheFile`, `.aSecondSourcesMissingMarkerFailsTheRun`, `RfqRestartTest.theEndOfDayCutIsLoggedAndJournaledAndEndsNoRfq` |
| AC-RFQ-118 | T-0307 (ADR 049 §7; since T-0617 the source is RFQ's output, `shard-15`, AC-RFQ-198): the event feed reads the RFQ journal (`rfq-events`): each leg a `trades` row (`mechanism` RFQ, `rfqEventSeqNo`, `tradeId`, `rfqId`, `quoteId`, version 3); `trade-stats` counts each RFQ trade once, per mechanism, across a resume between the legs and a reset of one source | System: `TopologyBRfqDownstreamSystemTest.anRfqTradeIsSettledAuditedOnceAndFedFromTheJournalAcrossARestart`; Unit: `TradeStatsProjectionTest.anRfqTradesLegsAreTwoTradeRecordsWithTheirFields`, `.anRfqTradeCountsOnceAndOtherRfqEventsAreIgnored`, `.aFeedResumedBetweenAnRfqTradesLegsDoesNotCountTheSecond`, `.anRfqJournalResetClearsOnlyTheRfqPart`, `.theRowCombinesBothMechanismsLastByTradeTime`, `VenueSourcesContractTest.rfqEventsDecodesChronicleRfqEventJournalEntriesWithTheJournalsIndexes`, `VenuePathsTest` |
| AC-RFQ-119 | T-0307 (ADR 049 §3): each RFQ ExecutionReport carries Account (1), the account its side named (QuoteRequest inside NoRelatedSym, or Quote), and TransactTime (60) / TradeDate (75) from the time the trade executed, the same on both reports; a journal entry written before T-0307 reads as account 0, time 0 | System: `RfqDownstreamSystemTest.anRfqTradeReachesTheReportsDropCopyMarketDataVolumeAuditAndSettlement`; Unit: `RfqTradeDownstreamTest.aTradesReportStatesItsOwnTimeAndAccount`, `RfqRestartTest.aTradesLegsCarryEachSidesAccountAndTheExecutingCommandsTime`, `RfqEventPublisherTest.aFillsLegsCarryTheirAccountsAndTheCommandsTime`, `RfqCodecsTest.anEventWrittenUnderVersion9WithTextReadsWholeAccountAndTime0`, `ChronicleRfqStoresTest.theEventJournalReadsAVersion9EntryWithItsTextBesideANewOne` |
| AC-RFQ-120 | T-0307 (ADR 049 §3): a journal ending in a trade's requester leg alone gets the dealer's leg at the restart (T-0310: written by the start's replay, unprinted), before anything else reads the journal; a leg whose partner does not follow is not copied downstream, and the poller's reported position stays before a leg whose partner is unread | Unit: `RfqRestartTest.theEventsOfACommandLoggedButNotAllJournaledAreWrittenAtTheStartUnprinted`, `RfqTradeDownstreamTest.aLegWithoutItsPartnerIsNotCopied`, `.theReportedPositionStaysBeforeALegWhosePartnerIsUnread` |
| AC-RFQ-121 | T-0308 (Rule RK-1, RK-3): an acceptance whose trade's notional exceeds the requester's MAX_ORDER_NOTIONAL, or that would take its position or day past its limits, is refused with ExecutionReport 150=8, OrdRejReason 3 and the order's Text; nothing trades, and the requester may then accept another quote | System: `RfqRiskSystemTest.anAcceptanceOverTheRequestersNotionalIsRefused3NothingTradesAndACheaperQuoteIsThenAccepted` (the notional); Unit: `RfqPreTradeRiskTest.positionsAreCheckedOnTheSideEachTakes`, `.dailyVolumeOverTheRequestersLimitIsRefused` (position and day), `RfqProcessorRiskTest` |
| AC-RFQ-122 | T-0308 (Rule RK-1, RK-4): an acceptance whose trade would break the dealer's limits is refused with OrdRejReason 3, Text "Refused by the dealer's risk limits"; nothing trades; the quote stays live under `KEEP_QUOTE` and is withdrawn under `WITHDRAW_QUOTE` | System: `RfqRiskSystemTest`; Unit: `RfqProcessorRiskTest` |
| AC-RFQ-123 | T-0308 (Rule RK-1): the trade's notional follows the instrument's price basis and multiplier (Feature 018 Rule NV-1) | System: `RfqRiskSystemTest`; Unit: `RfqPreTradeRiskTest` |
| AC-RFQ-124 | T-0308 (Rule RK-1): an RFQ trade executed and not yet counted in the stores counts toward the next check | Unit: `RfqPreTradeRiskTest.aTradeInFlightCountsBeforeItIsInTheStoresAndOnceAfter`, `.aTradeSettledBetweenTheTwoReadsStillCountsBecauseTheTallyIsReadFirst`, `RfqTradesInFlightTest`, `RfqProcessorRiskTest.aTradeIsCountedInFlightWithBothSidesAccountsBeforeItsFirstEvent` |
| AC-RFQ-125 | T-0308 (Rule RK-2): a killed or suspended firm can neither request (658=6), quote (297=5) nor accept (150=8, OrdRejReason 2) | System: `RfqRiskSystemTest`; Unit: `ArtioFixTranslatorRfqTest`, `RfqPreTradeRiskTest` |
| AC-RFQ-126 | T-0308 (Rule RK-5, RK-6): accepting the quote of a dealer killed after quoting is refused (OrdRejReason 0), and its live quotes on every open RFQ are withdrawn (297=6 to the dealer) | System: `RfqRiskSystemTest`; Unit: `RfqProcessorRiskTest` |
| AC-RFQ-127 | T-0308 (Rule RK-7): under AUTO_BEST the best quote whose trade passes both sides' checks executes; with none, the RFQ ends with no trade and the requester is told why | System: `RfqRiskSystemTest`; Unit: `RfqProcessorRiskTest` |
| AC-RFQ-128 | T-0309 (Rule BX-1): every RFQ that opened has one record, journaled when it is released, with every quote in arrival order (a revision replacing the dealer's previous), the dealers asked and answering, the times and the time in competition, and the clients' ids; a refused request has none; nothing is journaled without the lease | System: `RfqBestExecutionSystemTest.anRfqsCompetitionIsKeptAndExportedWithEveryQuoteTheCoverAndTheDealers`; Unit: `RfqEngineBestExecutionTest.oneRecordPerReleasedRfqJournalOnlyWithTheRfqsIdsAndItsEnd`, `.aRefusedRequestHasNoRecord`, `.withoutTheLeaseNothingIsJournaled`, `RfqProcessorBestExecutionTest.theDealersInInvitationOrderWithFirmsParticipantsAndResponsesAndTheCounts`, `.aRevisionIsAQuoteOfItsOwnThatReplacesTheDealersPreviousListedInArrivalOrder`, `.eachWayAQuoteEndsIsRecordedWithItsTime`, `.eachOutcomeWithTheTextTheRequesterWasTold` |
| AC-RFQ-129 | T-0309 (Rule BX-2): standing quotes are ranked on each side by price (ties by receipt, then arrival) and by the venue's strategy, over standing quotes only; a live quote past its ValidUntilTime is expired at it and unranked | System: `RfqBestExecutionSystemTest.anRfqsCompetitionIsKeptAndExportedWithEveryQuoteTheCoverAndTheDealers`; Unit: `RfqProcessorBestExecutionTest.aBuyRanksBothSidesTiesByReceiptThenArrivalTheCoverIsTheBestOtherOfferAndLiveAcceptanceLeavesNoClose`, `.underBestPriceAndSizeTheStrategyRankPutsTheLargerSizeFirstThePriceRanksByReceipt`, `.underWeightedBySizeOnlyTheStrategyRankFollowsTheSize`, `.underBestPriceEqualPricesKeepTheirArrivalOrder`, `.aQuotePastItsValidUntilTimeWhoseTimerHasNotFiredIsExpiredAtItUnrankedAndNeverTheCover`, `BestExecutionLogTest`, `QuoteSelectorTest` |
| AC-RFQ-130 | T-0309 (Rule BX-3): the cover is the best other standing price on the traded side, for a buy, a sell and a two-way request, under EXPLICIT and AUTO_BEST, whatever dealers are told; none without a trade | System: `RfqBestExecutionSystemTest.anRfqsCompetitionIsKeptAndExportedWithEveryQuoteTheCoverAndTheDealers`, `.anRfqThatExpiresIsKeptWithNoQuoteNoTradeAndNoCover`, `RfqAutoBestSystemTest.theVenueExecutesAgainstTheBestQuoteWhenQuotingCloses`; Unit: `RfqProcessorBestExecutionTest.theCoverIsCapturedWhateverLosingDealersAreTold`, `.aSellTheCoverIsTheBestOtherBid`, `.aTwoWayRequestsCoverAndStrategyRankAreOnTheSideTheRequesterTook`, `.aTwoWayRequestBoughtIsCoveredByTheBestOtherOffer` (T-0312), `.withoutATradeThereIsNoCoverButTheRanksStillShowTheBestAndThePassIsCancelled`, `.autoBestExecutesTheBestThatPassesRiskTheRiskWithdrawnQuoteIsRecordedAndUnranked` |
| AC-RFQ-131 | T-0309 (Rule BX-4): a full history drops the oldest quote no longer standing, never a standing one, and counts it; start-up refuses `max-quotes` below `max-dealers` or above 1,024, and `max-dealers` above 1,024 | Unit: `BestExecutionLogTest.whenFullANewQuoteTakesTheOldestSlotNoLongerStandingNeverAStandingOneAndTheDropIsCounted`, `RfqSettingsValidatorTest` |
| AC-RFQ-132 | T-0309 (constitution N-10): capturing, ranking and journaling a record allocate nothing on the RFQ consumer, but for the engine's participant lookup (`participantByTarget`, a boxed map, as every event's participant stamping is: a known gap outside this task); encoding it allocates nothing | Unit: `BestExecutionAllocationTest`, `RfqBestExecutionAllocationTest` |
| AC-RFQ-133 | T-0309 (design "SBE, and readers a release behind"): the record travels after an ordinary RfqEvent entry of type 15, which a 0.1.29 reader decodes and ignores; it round-trips at its caps; each entry reports its schema version | Unit: `RfqBestExecutionCodecTest`, `ChronicleRfqStoresTest`, `InMemoryRfqEventJournalTest` |
| AC-RFQ-134 | T-0309 (Rule BX-5): audit keeps the record from the durable journal at its position (written once across a replay, in files and in the table) or from the poller's feed (dropping and counting when full), with the clients' ids and the trading date; a record too long for the table is kept without its quotes; the poller never sends a record and feeds it to audit | System: `TopologyBRfqDownstreamSystemTest.anRfqTradeIsSettledAuditedOnceAndFedFromTheJournalAcrossARestart`; Unit: `BestExecutionAuditTest`, `ArtioRfqResponsePollerTest.aBestExecutionRecordIsNeverSentAndReachesTheListenersLiveAndAtStartUp` |
| AC-RFQ-135 | T-0309 (Rule BX-6): the admin API exports one RFQ's record (404 when none, 400 for a bad id) and a date's, a page at a time (400 for a bad date or page, 500 when the store cannot be read) | System: `RfqBestExecutionSystemTest`; Unit: `AdminRfqRestControllerTest`, `BestExecutionAuditTest` |
| AC-RFQ-136 | T-0309 (Rule BX-7), T-0310: a start under END journals a complete record for each RFQ it ends, and the replay writes a record a crash lost; every export path prefers an RFQ's complete record | System: `RfqRestartSystemTest.anRfqOpenAtARestartIsEndedAndTheRequesterAndTheDealerAreTold`; Unit: `RfqEngineBestExecutionTest.aStartUnderEndJournalsACompleteRecordForEachRfqItEnds`, `.aRecordLostWithTheProcessIsWrittenByTheStartsReplay`, `.aStandbyJournalsNothingAtItsStart`, `BestExecutionAuditTest.anIncompleteRecordIsHiddenBehindItsCompleteOneInEveryExportPath`, `.aCompleteRecordReplacesAnIncompleteOneInTheTable` |
| AC-RFQ-137 | T-0355 (Rule LS-1, LS-2): a QuoteRequest of several NoRelatedSym entries, encoded with the standard FIX 4.4 dictionary, is taken as a list, each line answered on its own; an invalid line is refused without refusing the others (`INVALID_LINES`), or refuses the list (`WHOLE_LIST`); too many lines and an instrument on two lines refuse the list | System: `RfqListSystemTest`; Unit: `ArtioFixTranslatorRfqListTest`, `RfqEngineListTest` |
| AC-RFQ-138 | T-0355 (Rule LS-3): dealers are invited to a list and quote any subset of its lines, one Quote a line, by the line's id with RFQReqID the list's (`PER_LINE`) or by the list's id and the Instrument (`WHOLE_LIST`, one QuoteRequest a dealer) | System: `RfqListSystemTest`; Unit: `ArtioRfqResponsePollerTest` |
| AC-RFQ-139 | T-0355: each line's quotes are accepted, passed on and expired independently; two lines of one list trade with two different dealers, losing dealers told done away line by line; each line's trade is on market data and ExecutionReports as a single request's, and an open list ends at the close | System: `RfqListSystemTest` |
| AC-RFQ-140 | T-0355 (Rule LS-4): the list's quote window and selection timeout, and its most lines, are settings (`market.rfq.list.*`), in the settings metadata with their defaults, refused at start-up out of range | System: `RfqListSystemTest`; Unit: `RfqSettingsValidatorTest`, `RfqEngineListTest` |
| AC-RFQ-141 | T-0355: a list command is kept in the RFQ command log (schema 12) and an older entry still reads; an event's group fields round-trip and an older entry reads them as 0; deciding a list allocates nothing beyond what opening each line as a single request does (no copy of the command a line) | Unit: `RfqCodecsTest`, `ChronicleRfqStoresTest`, `RfqEngineListTest` |
| AC-RFQ-142 | T-0379 (Rule LS-6): a list whose lines name the same two of three dealer firms, encoded with the standard FIX 4.4 dictionary, invites only those firms' dealers to every line, and they quote; a list naming none asks all; lines naming different firms, or some none, refuse the list (99); a firm named twice or in another order counts once | System: `RfqListDealerSelectionSystemTest`; Unit: `ArtioFixTranslatorRfqListTest` |
| AC-RFQ-143 | T-0379 (Rule LS-6): the list's firms count once: the venue's maximum, a firm outside the relationships or the requester's own, a line's instrument's maximum, minimum and Rule W-4 refuse the list as a whole under `INVALID_LINES`; a firm not on one line's instrument's list refuses that line only; an ask-all list decides by line | System: `RfqListDealerSelectionSystemTest`; Unit: `RfqEngineListTest`, `ArtioFixTranslatorRfqListTest` |
| AC-RFQ-144 | T-0313 (Rule RF-AN 1): under each model, the Parties (453) on every message each side gets follow the model: under `FULL_DISCLOSURE` the requester's firm on the invitation and the dealer's status answer (PartyRole 13), the dealer's firm on the Quote and the requester's status answer (35) and on the requester's fill (35), the requester on the dealer's fill (17); under `POST_TRADE` only the fills; under `ANONYMOUS` none; no other message names anyone | System: `RfqDisclosureSystemTest`; Unit: `RfqEngineDisclosureTest`, `ArtioRfqResponsePollerPartiesTest` |
| AC-RFQ-145 | T-0313 (Rule RF-AN 3): an `ANONYMOUS` request reaching fewer dealer firms than the instrument's anonymous minimum is refused (658=8, "Too few dealers for an anonymous request: ..."), one reaching it opens; the minimum does not apply under the other models; on a list, naming too few refuses the list, a line short of logged-on dealers itself | System: `RfqDisclosureSystemTest`; Unit: `RfqEngineDisclosureTest` |
| AC-RFQ-146 | T-0313 (Rule RF-AN 4): a list mixing models is refused as a whole (658=99); a `FULL_DISCLOSURE` `WHOLE_LIST` invitation names the requester in every entry | System: `RfqDisclosureSystemTest`; Unit: `RfqEngineDisclosureTest` |
| AC-RFQ-147 | T-0313 (Rule RF-AN 2, 5): the model and the anonymous minimum are settings of the venue, a group and an instrument, changeable at runtime for the next RFQ; start-up and every change refuse an out-of-range minimum; under `ANONYMOUS` each firm's drop copy leaves out the other side's Account and ClOrdID; RfqEvent schema 13 carries the counterparty and an older entry reads it as no one | System: `RfqDisclosureSystemTest`; Unit: `RfqDisclosureCheckTest`, `ArtioTradeCaptureReportBuilderDropCopyTest`, `RfqCodecsTest` |
| AC-RFQ-148 | T-0314 (TE-5): under each dealer-feedback level each losing dealer is told as TE-5's as-built table says: `NONE` QuoteStatusReport 6 only (nothing to a dealer that never quoted), `TRADED_AWAY` QuoteResponse 5, `COVER` 4 to the cover dealer and 5 to the others, `BEST` the same with Price (44) the traded price; a dealer that never quoted is told QuoteStatusReport 6 "Done away" under every level but `NONE` | System: `RfqDealerFeedbackSystemTest`; Unit: `RfqEngineDealerFeedbackTest`, `ArtioRfqResponsePollerTest` |
| AC-RFQ-149 | T-0314 (TE-5, BX-3): the cover dealer is the record's cover: the best other firm standing quote on the side traded, ties to the first received; the best when the requester takes a worse quote, or when AUTO_BEST passes over it for the dealer's limits; none with no other firm quote, when every loser is told 5 | System: `RfqDealerFeedbackSystemTest.underCoverTheRequesterTakingTheSecondBestMakesTheBestTheCover`; Unit: `RfqEngineDealerFeedbackTest`, `BestExecutionLogTest`, `RfqProcessorBestExecutionTest.theDealerToldItWasTheCoverIsTheRecordsCover` |
| AC-RFQ-150 | T-0314: the level is a setting of the venue, a group and an instrument (`dealer-feedback`, `rfq-dealer-feedback`, `rfq.dealer-feedback`; admin `rfqDealerFeedback`), resolved when the RFQ opens and kept for its life, changeable at runtime for the next RFQ; `done-away-notification` is refused at start-up | System: `RfqDealerFeedbackSystemTest`; Unit: `RfqDealerFeedbackResolutionTest`, `RfqDealerFeedbackFieldsTest`, `RfqSettingsValidatorTest`, `PropertiesBindingTest`, `AdminInstrumentRfqDealerFeedbackTest` |
| AC-RFQ-151 | T-0357: a counter (QuoteResponse 694=2, its price in Price, or the side's own BidPx or OfferPx) on a quote shown goes to that dealer only, as QuoteResponse 694=2 with Price, Side, OrderQty and Text "Counter" (T-0312: a two-way counter names its side and is one price); its QuoteRespID is echoed on every report about it | Unit: `RfqEngineCounterTest.aCounterOnABuyGoesToTheCounteredDealerAloneWithItsPriceSideAndSize`, `aCounterOnASellCarriesItsBidAndATwoWayCounterTheOnePriceOfItsSide`, `ArtioFixTranslatorRfqTest.aCountersPriceIsItsPriceOrItsSidesOwnFieldAndItsQuoteRespIdIsRegistered`, `ArtioRfqResponsePollerCounterTest`; System: `RfqCounterSystemTest.aCounterAcceptedTradesAtItsPriceAndTheOtherDealerIsToldDoneAway`, `aTwoWayCounterNamesItsSideAndIsPassedOnAsThatSidesPriceAlone` |
| AC-RFQ-152 | T-0357: the dealer accepts (QuoteResponse 694=1 on its own quote): the trade at the counter's price, the requester's fill echoing its counter's QuoteRespID and the dealer's its accept's, the other dealers told by the dealer-feedback level | Unit: `RfqEngineCounterTest.theDealerAcceptingTradesAtTheCountersPriceAndTheOthersAreToldDoneAway`, `ArtioFixTranslatorRfqTest.theDealerAcceptsOrDeclinesByAQuoteResponseNamingItsOwnQuote`; System: `RfqCounterSystemTest.aCounterAcceptedTradesAtItsPriceAndTheOtherDealerIsToldDoneAway` |
| AC-RFQ-153 | T-0357: the dealer re-quotes (a Quote, QuoteType 1 or 3): it replaces the countered quote, the requester shown it with its counter's QuoteRespID and free to accept it; QuoteType 3 outside a counter, and an indicative re-quote, are refused | Unit: `RfqEngineCounterTest.aReQuoteReplacesTheCounteredQuoteAndIsShownWithTheCountersReference`, `aReQuoteIsTakenWhateverAllowDealerQuoteUpdateSaysAndAnIndicativeOneIsRefused`, `quoteType3OutsideACounterIsRefusedAndOtherDealersMayNotQuoteOnceQuotingClosed`; System: `RfqCounterSystemTest.aCounterReQuotedIsShownWithTheCountersQuoteRespIdAndTheReQuoteIsAccepted` |
| AC-RFQ-154 | T-0357: the dealer declines (QuoteResponse 694=6): the counter ends, its quote stands, the request stays open and another quote may be accepted | Unit: `RfqEngineCounterTest.theDealerDecliningLeavesItsQuoteStandingAndTheRfqPresented`; System: `RfqCounterSystemTest.aCounterDeclinedLeavesTheQuoteStandingAndTheRequestOpenForAnotherQuote` |
| AC-RFQ-155 | T-0357 (Rule NEG-0): with negotiation off a counter is refused by BusinessMessageReject 380=0; a counter missing its price, or with a price or side that does not agree, likewise | Unit: `ArtioFixTranslatorRfqTest.withNegotiationOffACounterIsRefusedByBusinessReject`, `aCounterMissingItsPriceOrWithADisagreeingPriceOrSideIsRefusedByBusinessReject`; System: `RfqSettingsSystemTest.aCounterIsRefusedWhenNegotiationIsOff` |
| AC-RFQ-156 | T-0357: a line of a list is countered and answered as a single request is; the other lines are untouched | System: `RfqCounterSystemTest.aLineOfAListIsCounteredAsASingleRequestIs` |
| AC-RFQ-157 | T-0357: the reply window is `negotiation-timeout-seconds`, else the selection timeout; start-up takes a positive value, refuses a negative one, and warns with negotiation on and both 0 | Unit: `RfqEngineCounterTest.withNoReplyWindowOfItsOwnACounterGetsTheSelectionTimeouts`, `RfqSettingsValidatorTest.aNegotiationTimeoutIsTakenAndANegativeOneRefused`, `negotiationWithNeitherAReplyWindowNorASelectionTimeoutWarns` |
| AC-RFQ-158 | T-0357: an accept is checked by the risk check at the counter's price; a refusal ends the counter, neither side told the other's reason, a blocked dealer's quote withdrawn | Unit: `RfqEngineCounterTest.anAcceptTheRequestersRiskRefusesTellsTheDealerANeutralTextAndEndsTheCounter`, `anAcceptABlockedDealerMakesWithdrawsItsQuoteAndNeverTellsTheRequesterWhy`, `ArtioFixTranslatorRfqTest.aKilledDealersAcceptIsRefusedAboutItsQuote` |
| AC-RFQ-159 | T-0357: a dealer's answer is told from a requester's response by its QuoteID; a QuoteID both readings resolve is refused unless a QuoteReqID settles it; a dealer-only session may answer | Unit: `ArtioFixTranslatorRfqTest.aQuoteIdBothReadingsResolveIsRefusedUnlessAQuoteReqIdSettlesIt`, `aDealerMayAnswerOnly1Or6AndOnlyWithItsRfqsQuoteReqId`, `aDealerOnlySessionMayAnswerACounter` |
| AC-RFQ-160 | T-0357: a QuoteStatusRequest answer about the countered quote carries Text "Counter outstanding", and to the dealer the counter's price in Price (44) | Unit: `RfqEngineCounterTest.aStatusAnswerAboutTheCounteredQuoteSaysSoAndGivesTheDealerTheCountersPrice`, `ArtioRfqResponsePollerCounterTest.theDealersStatusAnswerAboutItsCounteredQuoteCarriesTheCountersPrice` |
| AC-RFQ-161 | T-0312 (RQ-12): a two-way request (no Side) is quoted on both sides; the requester buys at the offer or sells at the bid by its hit's Side (54); each fill's Side is the side taken, the dealer's the other; the trade print, risk check and downstream carry it | Unit: `RfqEngineTwoWayTest.aTwoWayRequestAsksForBothPricesAndTheRequesterBuysAtTheOffer`, `.aTwoWayRequestSoldTradesAtTheBid`, `RfqProcessorRiskTest.aTwoWayRequestIsCheckedOnTheSideTheRequesterTakesAndTheRequestersFirmFromItsRequest`, `ArtioFixTranslatorRfqTest.aHitOnATwoWayRequestNamesItsSideWhichTheCommandCarries`; System: `RfqTwoWaySystemTest.aTwoWayRequestIsQuotedOnBothSidesAndTheRequesterBuysAtTheBestOffer`, `.aTwoWayRequestIsSoldAtTheBestBid` |
| AC-RFQ-162 | T-0312: a two-way hit or counter without Side is refused (BusinessMessageReject 380=5), one with another value 380=0; a one-way hit naming the other side 380=0; a refused hit leaves no side behind; a refused acceptance's ExecutionReport carries the Side the hit named | Unit: `ArtioFixTranslatorRfqTest.aHitOnATwoWayRequestWithoutASideOrWithAnotherIsRefused`, `.aHitOnAOneWayRequestMayLeaveSideOutButAnotherSideIsRefused`, `RfqEngineTwoWayTest.aTwoWayHitNamingNoSideIsRefused`, `.aRefusedAcceptanceCarriesTheSideTheHitNamed`, `RfqProcessorRiskTest.aTwoWayHitRefusedForRiskLeavesNoSideBehind`; System: `RfqTwoWaySystemTest.aTwoWayHitWithoutASideIsRefused`, `.aHitNamingTheOtherSideOfAOneWayRequestIsRefused` |
| AC-RFQ-163 | T-0312: a two-way counter names its side and its price is that side's; it reaches the dealer as Price and Side alone, and the dealer's accept trades that side; a re-quote answering it needs both prices; the dealer's status answer about it carries Side with the counter's Price | Unit: `RfqEngineCounterTest.aCounterOnASellCarriesItsBidAndATwoWayCounterTheOnePriceOfItsSide`, `.aTwoWayCounterNamingNoSideIsRefused`, `RfqEngineTwoWayTest.aTwoWayCounterAcceptedTradesTheSideItNamed`, `.aDealersStatusAnswerAboutItsCounteredQuoteGivesTheCountersSide`, `ArtioFixTranslatorRfqTest.aCounterOnATwoWayRequestNamesItsSideAndCarriesThatSidesPriceAlone`, `.withNegotiationOffATwoWayCounterIsRefusedForNegotiationFirst`, `ArtioRfqResponsePollerTwoWayTest.aTwoWayCounterPassedOnIsOnePriceAndItsSide`, `.aDealersStatusAnswerAboutItsCounteredQuoteGivesTheCountersSide`; System: `RfqTwoWaySystemTest.aTwoWayCounterNamesItsSideAndTradesThatSide`, `RfqCounterSystemTest.aTwoWayCounterNamesItsSideAndIsPassedOnAsThatSidesPriceAlone` |
| AC-RFQ-164 | T-0312 (Rule TE-2): under AUTO_BEST a two-way request is refused (658=99), alone and as a line of a list | Unit: `RfqEngineTwoWayTest.underAutoBestATwoWayRequestIsRefused`; System: `RfqAutoBestSystemTest.aTwoWayRequestIsRefusedUnderAutoBest` |
| AC-RFQ-165 | T-0312: whether dealers see the size is a setting of the venue, a group and an instrument (`show-size-to-dealers`, `rfq-show-size-to-dealers`, `rfq.show-size-to-dealers`; admin `rfqShowSizeToDealers`), resolved when the RFQ opens and kept for its life; the invitation carries OrderQty only where it is shown (a whole-list invitation line by line); a counter passed on carries none where it is hidden | Unit: `RfqEngineTwoWayTest.anInstrumentHidingTheSizeFlagsItsInvitations`, `.aWholeListInvitationFlagsOnlyTheLinesThatHideTheSize`, `.anRfqKeepsTheSizeDisclosureItOpenedUnder`, `.aCounterPassedOnWithTheSizeHiddenCarriesNoSize`, `ArtioRfqResponsePollerTwoWayTest.anInvitationHidingTheSizeHasNoOrderQty`, `.aWholeListInvitationLeavesOrderQtyOutOfTheLinesHidingTheSize`, `RfqShowSizeResolutionTest`, `RfqShowSizeFieldsTest`, `AdminInstrumentRfqShowSizeTest`, `PropertiesBindingTest`, `RfqDealerPolicyTest`; System: `RfqTwoWaySystemTest.theSizeIsShownOrHiddenByTheInstrumentItsGroupOrTheVenue` |
| AC-RFQ-166 | T-0312 (Rule TE-4): a quote without a size is for the requested size under every policy; with the size hidden under `EXACT` a stated size is refused with one Text whatever the size; under `DEALER_QUANTITY` a dealer states its size | Unit: `RfqSettingsBehaviourTest.aQuoteWithoutASizeIsForTheRequestedSizeUnderEveryPolicy`, `RfqEngineTwoWayTest.withTheSizeHiddenUnderExactAnyStatedSizeIsRefusedAlike`, `.withTheSizeHiddenUnderDealerQuantityADealerStatesItsSize`; System: `RfqTwoWaySystemTest.withTheSizeHiddenADealerQuotesWithoutOneAndTheTradeIsAtTheRequestedSize` |
| AC-RFQ-167 | T-0312: status answers and the quote shown restate the sizes the dealer stated, none where it stated none; under `BEST` a QuoteResponse 4 or 5 carries Side (54) with the traded price; neither Side is written for an entry journaled before schema 15 | Unit: `RfqEngineTwoWayTest.statusAnswersAndTheQuoteShownRestateTheStatedSizes`, `ArtioRfqResponsePollerTwoWayTest.aStatusAnswerAndAQuoteShownCarryTheSizesStated`, `.aNoticeCarryingTheTradedPriceNamesTheSideTraded`, `RfqEngineDealerFeedbackTest.aTwoWayRequestsCoverIsOnTheSideTheRequesterTook` |
| AC-RFQ-168 | T-0312 (Rule BX-3): the best-execution record's `tradeSide` is the side the requester took (the admin API's `trade.side`); the cover and the strategy rank of a traded RFQ are on that side; a partial record takes it from the requester's journaled fill and keeps the request's true size under hidden size; an entry before schema 15 reads none | Unit: `RfqProcessorBestExecutionTest.aTwoWayRequestsCoverAndStrategyRankAreOnTheSideTheRequesterTook`, `.aTwoWayRequestBoughtIsCoveredByTheBestOtherOffer`, `RfqEngineBestExecutionTest.theCrashRulesPartialRecordOfATwoWayRequestTakesTheSideFromTheRequestersFill`, `RfqEngineTwoWayTest.aRestartsPartialRecordOfAnRfqHidingItsSizeHasTheRequestedSize`, `RfqCodecsTest`, `RfqBestExecutionCodecTest` |
| AC-RFQ-169 | T-0312: a runtime change of an instrument's size disclosure applies to the next RFQ; start-up warns on an instrument hiding the size under `EXACT` | Unit: `RfqSettingsValidatorTest`; System: `RfqTwoWaySystemTest.aRuntimeChangeOfAnInstrumentsSettingAppliesToTheNextRfq` |
| AC-RFQ-170 | T-0358 (TE-4): under `DEALER_QUANTITY` or `MINIMUM` a quote for less than the size asked, down to the minimum, is taken and shown at its size; one below the minimum is refused naming the field; a quote for the whole size asked is taken though below the minimum with the size shown; a size of 0 or less refused | Unit: `RfqEnginePartialSizeTest.aQuoteForLessThanAskedDownToTheMinimumIsTakenAndShown`, `.aQuoteBelowTheMinimumIsRefusedNamingTheField`, `.aQuoteForTheWholeSizeIsTakenThoughBelowTheMinimum`, `.aSizeSentAtZeroOrLessIsRefused`; System: `RfqPartialSizeSystemTest` |
| AC-RFQ-171 | T-0358: with the size hidden the floor is the minimum alone, and a quote stating no size is for the whole request and trades it | Unit: `RfqEnginePartialSizeTest.withTheSizeHiddenAQuoteStatingNoSizeTradesTheRequestedSize` |
| AC-RFQ-172 | T-0358: each side is checked, shown, ranked and traded on its own size; a side's own size wins over OrderQty; under `EXACT` each side the requester may take must be the requested size | Unit: `RfqEnginePartialSizeTest.aTwoWayQuoteOfUnequalSidesIsShownAndTradedAtEachSidesSize`, `.aSidesOwnSizeWinsOverOrderQty`, `.underExactEachSideIsCheckedOnItsOwn`, `.aTwoWayQuoteWithOneSideBelowTheMinimumIsRefused`, `BestPriceAndSizeStrategyTest`; System: `RfqPartialSizeSystemTest` |
| AC-RFQ-173 | T-0358: an acceptance for at most the quoted size, and at least the minimum, trades that size (both fills, the trade print, the best-execution record), under every policy; one for more, or below the minimum, is refused and the quote stays live; without OrderQty the tradeable size trades; OrderQty 0 or less refused by BusinessMessageReject | Unit: `RfqEnginePartialSizeTest.anAcceptanceForLessTradesThatSize`, `.anAcceptanceForMoreIsRefusedAndTheQuoteStaysLive`, `.anAcceptanceBelowTheMinimumIsRefused`, `.anAcceptanceWithoutOrderQtyTradesTheTradeableSize`, `.underExactTheRequesterMayTakeLess`, `ArtioFixTranslatorRfqTest`; System: `RfqPartialSizeSystemTest` |
| AC-RFQ-174 | T-0358 (NEG): a counter for part of the quote is passed on with its size, with the size hidden too, and the dealer's accept trades it; one for more is refused | Unit: `RfqEnginePartialSizeTest.aCounterForPartIsTradedAtItsSize`, `.aCounterForTheWholeQuoteCarriesNoSizeHidden`, `.aCounterForMoreIsRefused`; System: `RfqPartialSizeSystemTest` |
| AC-RFQ-176 | T-0361 (W-1): a request's ExpireTime closer than `min-timer-seconds` is raised to it, one beyond `max-timer-seconds` cut to it, one between kept; the acknowledgement's ExpireTime gives the close; a request without ExpireTime keeps the instrument's window; a list's line is raised alike | Unit: `RfqEngineClientTimersTest`, `QuoteWindowManagerTest`; System: `RfqClientTimersSystemTest` |
| AC-RFQ-177 | T-0361 (Q-S-6): under quote life `PAST_CLOSE` a ValidUntilTime after the close is taken, the quote shown and accepted after the close (under `SEALED` too); when it passes both sides told 297=7 and the RFQ ends when none is left; under `END_AT_CLOSE` refused 297=5 | Unit: `RfqEngineClientTimersTest`; System: `RfqClientTimersSystemTest`, `RfqAcceptanceSystemTest` |
| AC-RFQ-178 | T-0361: the quote life resolves instrument, group, venue when the RFQ opens and is kept for its life; a list's lines keep their own; a runtime change applies to the next RFQ; start-up refuses a window minimum below 0, above the maximum or above a list's window | Unit: `RfqEngineClientTimersTest`, `RfqQuoteLifeResolutionTest`, `RfqSettingsValidatorTest`; System: `RfqClientTimersSystemTest` |
| AC-RFQ-179 | T-0361: a quote's expiry timer is armed at most `max-timer-seconds` ahead and armed again until its ValidUntilTime; timers at one deadline fire the window close first (Q-S-6's tie) | Unit: `RfqEngineClientTimersTest`, `RfqTimerCommandPublisherTest` |
| AC-RFQ-175 | T-0358: the minimum resolves instrument, group, venue when the RFQ opens and is kept for its life; a list's lines keep their own; AUTO_BEST takes no quote below it; a remembered quote's status answer gives each side's size; start-up refuses a negative minimum | Unit: `RfqEnginePartialSizeTest.anRfqKeepsTheMinimumItOpenedUnder`, `.aListsLinesKeepTheirOwnMinimums`, `.autoBestTakesNoQuoteBelowTheMinimum`, `.aRememberedQuotesStatusAnswerGivesEachSidesSize`, `RfqMinQuoteSizeResolutionTest`, `RfqSettingsValidatorTest`; System: `RfqPartialSizeSystemTest` |
| AC-RFQ-180 | T-0310 (ADR 065 §5): every start replays the RFQ command log against the journal, writing nothing that matches; a difference, or a journal longer than the replay, refuses the start; each run replays under its own start command's settings | Unit: `RfqRestartTest.aStartReplaysTheLogAgainstTheJournalWritingNothingPrintingNothingAndArmingNothing`, `.anEventThatDiffersFromTheJournalsRefusesTheStartNamingTheCommand`, `.aJournalHoldingEventsPastTheReplaysEndRefusesTheStart`, `.eachRunReplaysUnderItsOwnStartCommandsSettingsWhateverTheNextRunSets`; every `RfqEngine*Test` replayed by `RfqReplayExtension`; `RfqRecordedReplayTest` (the version guard) |
| AC-RFQ-181 | T-0310 (ADR 065 §5): under `restart.open-rfqs` REBUILD an RFQ open at a restart goes on, its timers armed again (a deadline past fires at once), no disconnect rule applied, and trades under its own id | System: `RfqRestartSystemTest.underRebuildAnRfqOpenAtARestartGoesOnAndTradesUnderItsOwnId`; Unit: `RfqRestartTest.underRebuildTheOpenRfqsGoOnWithTheirTimersArmedAgainAndNoDisconnectRuleApplied`, `.aDeadlineHeldIsAppliedOnceAndAStaleOrRepeatedExpiryIsPassedOverAfterARebuild`, `.aStartClearsTheRunBeforesSessionsAndDealersOnlineInBothModes` |
| AC-RFQ-190 | T-0614 (ADR 066): RFQ runs on a cluster with a replicated log: a request, a quote and a selection are acknowledged only once a majority of RFQ's members has them | Integration: `RfqClusterTest.commandsAreAcknowledgedOnlyByAMajority`; Unit: `RfqClusteredServiceTest` |
| AC-RFQ-191 | T-0614: after the loss of RFQ's leader (planned or not) open RFQs go on: a window expires at its deadline on the new leader, an acknowledged quote trades, the participants' sessions stay logged on | System: `RfqClusterSystemTest.whenRfqsLeaderIsStoppedOpenRfqsGoOn`, `.whenRfqsLeaderIsKilledOpenRfqsGoOn`; Integration: `RfqClusterTest.theLeaderLostWithAnOpenRfq` |
| AC-RFQ-192 | T-0614: a restart of the whole RFQ cluster restores the open RFQs from its log (and snapshot) with their timers, and one then trades | System: `RfqClusterSystemTest.aRestartOfTheWholeRfqClusterRestoresTheOpenRfqs`; Integration: `RfqClusterTest.everyMemberRestartedWithAnOpenRfq` |
| AC-RFQ-193 | T-0614: a gateway's restart under `END` ends its requesters' RFQs by Rule DC-1 ("Requester disconnected", every dealer invited told) and withdraws its dealers' quotes; under `REBUILD` they go on | System: `RfqRestartSystemTest`; Unit: `RfqEngineClusterTest` |
| AC-RFQ-194 | T-0614: with several gateways, each delivers RFQ messages to its own participants only and answers its own risk legs, the requester's leg deciding first | Unit: `RfqRestartSessionTest.aGatewayDeliversOnlyToItsOwnParticipants`, `RfqRiskAnswersTest.eachGatewayAnswersItsOwnLegs`, `RfqEngineClusterTest` |
| AC-RFQ-195 | T-0614: an RFQ request too long for RFQ's log is refused before it is sent | Unit: `ArtioMarketAcceptorBranchesTest.anRfqRequestTooLongIsRefusedBeforeItIsSent` |
| AC-RFQ-196 | T-0617 (ADR 067 §§2, 7): RFQ's Chronicle command log and journal are gone; the gateway's response poller reads RFQ's output in one pass from the first record, split at its reported position (a record number); a gateway directory holding `events` or `commands`, `market.rfq.cluster.journal-path` and `market.event-feed.rfq-event-log-path` refuse the start | Unit: `RfqOutputEventsTest`, `RfqRestartSessionTest.theStartIsOnePassSplitAtTheReportedPosition`, `RfqGatewayDirTest`, `RfqChronicleLogsGoneTest`, `RfqOutputSettingsTest.theJournalsSettingRefusesTheStart` |
| AC-RFQ-197 | T-0617 (ADR 067 §§4, 5): audit (trades and best execution, by identity) and settlement read RFQ's output, every record once across a restart and a new log | Unit: `RfqAuditSourceTest`, `BestExecutionAuditTest`, `RfqSettlementRecordsTest`; Integration: `RfqConsumersFromTheOutputIT` |
| AC-RFQ-198 | T-0617 (ADR 067 §8): the event feed reads RFQ's output as source `shard-15`, its `trades` rows keyed `<incarnation hex>:15:<command>:<n>`, its cold start resetting RFQ's part of `trade-stats` only | Unit: `RfqFeedSourceTest`, `RfqOutputSettingsTest`, `TradeStatsProjectionTest` |
| AC-RFQ-199 | T-0617 (ADR 067 §§3, 9, 11): market data prints each RFQ trade once wherever it runs, none while catching up; the `drop-copy` role and a one-host `audit` role run beside `rfq-member`, and an RFQ trade reaches each firm's drop-copy session once | Unit: `MarketDataRfqPrintsTest`, `DropCopyRfqReaderTest`, `ManifestValidatorTest.dropCopyRunsBesideRfq`, `.rfqRunsBesideAOneHostAuditRole`, `ManifestHostResolverTest` |
| AC-RFQ-200 | T-0617 (ADR 067 §§6, 10): `EOD_CUT` carries a venue command id, applied once and reported by `VENUE_COMMAND_TAKEN`; the owed cuts wait for RFQ's settlement source to catch up; the aggregation replicas count RFQ legs under producer 0 with the leg's notional basis, left out of publications and read-backs | Unit: `RfqClusteredServiceTest.aDayCutIsAdmittedOnceByItsVenueCommandId`, `VenueCommandSenderTest`, `EndOfDayRunTest.theRfqCutsWaitForTheSourceToCatchUp`, `RfqEngineSnapshotTest`, `RfqOutputFieldsCodecTest`, `RfqTotalsTest`; Integration: `ReplicaRfqClusterTest` |
| AC-RFQ-182 | T-0310 (ADR 065 §6, Rule RK): a trade is checked by the requester's gateway through the log; each verdict applied, a timeout refused "Risk check unavailable"; while pending the acceptance comes first, later effects wait and are applied in order, a new acceptance or counter refused "Selection in progress"; an `EOD_CUT` waits for the selections under way | Unit: `RfqEngineRiskTest`, `RfqEngineRiskSelectionTest`, `RfqRiskAnswersTest`; System: `RfqRiskSystemTest`, `RfqRiskAutoBestSystemTest` |
| AC-RFQ-183 | T-0310 (ADR 065 §4): the engine refuses a repeated QuoteReqID or QuoteRespID and a reused QuoteID, and finds a dealer's quote by its own QuoteID; the session layer refuses a client's id over 64 characters or not ASCII, and a ClOrdID equal to a QuoteID or QuoteRespID the session sent | Unit: `RfqEngineReplayTest.aDealersQuoteidUsedAgainIsRefusedAndAQuoterespidUsedAgainToo`, `.aCancelAndAStatusRequestFindTheDealersQuoteByItsOwnQuoteid`, `.aQuotereqidIsTheSessionsANewLogonStartsAfresh`; `RfqIdsTest.aClientsIdTooLongOrNotAsciiIsRefused`, `.anIdASessionSentIsUsedInRfq` |
| AC-RFQ-184 | T-0310 (ADR 065 §2): no command to the engine is dropped for a full queue but a client's: a timer, a session's logon or logoff, a risk answer, an instrument command and `EOD_CUT` are kept and offered again in order; a client's RFQ command is refused "Venue busy" while its session commands are kept | Unit: `RfqCommandOutboxTest`, `RfqTimerCommandPublisherTest`, `RfqRiskAnswersTest.aFullQueueKeepsTheAnswerWithoutWaiting`, `ArtioMarketAcceptorBranchesTest.aClientCommandWaitsBehindAKeptSessionCommand` |

**Verification (T-0305, RQ-5).** Each criterion observable over FIX names the system test that checks it. A criterion written before ADR 047 is restated as api-contracts "RFQ over FIX 4.4" gives it ("was: …" keeps the old wording). A criterion whose behaviour no task has built yet names the roadmap item that builds it; "Unit" alone means the behaviour is internal to the engine. The six end-to-end scenarios once deferred (Phase 9: happy path, anonymization, timeout with no responses, cancellation by the initiator, min-dealer window, done-away) are `RfqSystemTest` and `TopologyCRfqSystemTest` (through `RfqScenarios`) and `RfqMinDealerWindowSystemTest`, each checking message content; none is disabled.

## Configuration

As built (T-0304, RQ-4): every key below is read, or, where marked, refused at start-up naming the key. Start-up also refuses the contradictions and logs the warnings of the rules above ("Start-up validation", below). The generated settings catalog, `docs/tech-design/reference/settings.md`, lists every key the venue reads.

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.rfq.enabled` | boolean | `false` | Deprecated alias: `true` adds `RFQ` to `market.features.quote-management`, which is what turns RFQ on (with the `rfq-active` role). |
| `market.rfq.fix-port` | — | — | **Retired by ADR 047**: RFQ runs on the order-entry sessions. Refused at start-up, as is `market.artio.session.rfq-port`. |
| `market.rfq.quote-window.default-type` | `TIMER`, `MIN_DEALER`, `REQUESTER_CLOSE`, `FIRST_RESPONSE` | `TIMER` | Default quote window strategy; an instrument (`market.instruments[].rfq.quote-window-type`) or its group overrides it |
| `market.rfq.quote-window.timer-seconds` | positive integer | 30 | Timer-based window duration (was 15 before T-0304) |
| `market.rfq.timer-batch-size` | positive integer | 50 | Maximum number of RFQ timers (window, selection, quote expiry) the timer thread fires per tick; the rest fire on the next ticks, in deadline order. Caps burst processing so that a large batch of simultaneous expirations does not monopolize the timer thread. |
| `market.rfq.quote-window.max-timer-seconds` | positive integer | 120 | Hard cap on requester-supplied ExpireTime, and the safety bound of the requester-closed window (was 300 before T-0304) |
| `market.rfq.quote-window.min-timer-seconds` | 0 or more, at most `max-timer-seconds` | `0` (none) | T-0361 (W-1 as built): the shortest window an ExpireTime may give; a closer one is raised to it. Venue only, read at start-up. |
| `market.rfq.quote-window.min-dealers` | positive integer | 2 | Minimum tradeable dealer threshold for W-2 (was 1 before T-0304). The name `min-dealer-count`, used elsewhere in this document, is refused at start-up naming this key. |
| `market.rfq.quote-type.require-dealer-specification` | boolean | `false` | Whether dealers must include QuoteType tag; `true` refuses a Quote without it (`QuoteStatus=5`, `Text="QuoteType required"`) |
| `market.rfq.quote-type.default-value` | `INDICATIVE`, `TRADEABLE` | `TRADEABLE` | Default QuoteType when absent and not required |
| `market.rfq.quote-type.request-default` | `INDICATIVE`, `TRADEABLE` | `TRADEABLE` | What a QuoteRequest without QuoteType asks for; under `TRADEABLE` an indicative quote is refused (QT-1, T-0342) |
| `market.rfq.quote-selection.strategy` | `BEST_PRICE`, `BEST_PRICE_AND_SIZE`, `WEIGHTED` | `BEST_PRICE` | Quote ranking strategy |
| `market.rfq.quote-selection.weighted.price-weight` | 0.0–1.0 | required when strategy=WEIGHTED | Weight assigned to price in the WEIGHTED composite score; must be present when strategy=WEIGHTED |
| `market.rfq.quote-selection.weighted.size-weight` | 0.0–1.0 | required when strategy=WEIGHTED | Weight assigned to size in the WEIGHTED composite score; must be present when strategy=WEIGHTED |
| `market.rfq.anonymization.strategy` | `FULL_DISCLOSURE`, `ANONYMOUS`, `POST_TRADE` | `ANONYMOUS` | The venue's disclosure model (Rule RF-AN, T-0313); a group's `rfq-anonymization-strategy` and an instrument's `rfq.anonymization-strategy` override it |
| `market.rfq.anonymization.min-dealers` | 1 to `max-dealers` | 1 | The fewest dealer firms an `ANONYMOUS` request must reach (Rule RF-AN 3, T-0313); a group's `rfq-anonymization-min-dealers` and an instrument's `rfq.anonymization-min-dealers` override it |
| `market.rfq.execution-mode` | `EXPLICIT`, `AUTO_BEST` | `EXPLICIT` | Trade execution mode. `AUTO_BEST` is incompatible with `quote-window-type=REQUESTER_CLOSE` (W-3) — startup fails if this combination is configured globally or per-instrument |
| `market.rfq.max-concurrent-rfqs` | positive integer | 1024 | Pre-allocated pool of `RfqProcessor` instances; bounds maximum concurrent RFQ sessions. On exhaustion, `NEW_RFQ` is rejected with `QuoteRequestReject` (`QuoteReqRejReason=99`, `Text="RFQ capacity exceeded"`) |
| `market.rfq.max-dealers` | positive integer, at most 1,024 | 64 | The most dealers one RFQ invites (T-0309: refused at start-up above 1,024, the most a best-execution record lists) |
| `market.rfq.expiry-batch-size` | positive integer | 50 | Maximum number of quote expirations (ValidUntilTime) the timer thread fires per tick. Expirations beyond the limit remain at the head of the priority queue and are processed on the next tick (50 ms later). Prevents a simultaneous mass-expiry event from flooding the RFQ queue. Increase for high-dealer-count venues where many quotes may expire simultaneously; decrease if timer-thread latency spikes are observed under mass expiry. |
| `market.rfq.max-concurrent-rfqs-per-requester-instrument` | non-negative integer | 1 | Maximum concurrent active RFQs a single requester session may have for the same instrument. 0 disables the check. Excess requests are rejected with `QuoteRequestReject` (35=AG), `QuoteReqRejReason=99`, `Text="Concurrent RFQ limit exceeded for this requester+instrument combination"` |
| `market.rfq.quantity-matching` | `EXACT`, `DEALER_QUANTITY`, `MINIMUM` | `EXACT` | Quantity matching policy (TE-4) |
| `market.rfq.allow-dealer-quote-update` | boolean | `true` | Whether dealers can update existing quotes |
| `market.rfq.no-dealer-list` | `EVERYONE`, `REJECT` | `EVERYONE` | T-0352: what a QuoteRequest gets on an instrument that names no dealer list (nor its `rfq_dealer_allowlist` rows, nor its group): `EVERYONE` invites every dealer logged on; `REJECT` refuses it, `QuoteRequestReject` (35=AG) 658=8, `Text="No dealer list for this instrument"`. With `REJECT`, start-up warns of each RFQ instrument naming no list |
| `market.rfq.allow-negotiation` | boolean | `false` | Enable single-round counter-quote negotiation. Off, a counter is refused by BusinessMessageReject 380=0, "Negotiation is not enabled for this venue" (Rule NEG-0, as built by T-0357) |
| `market.rfq.restart.open-rfqs` | `END`, `REBUILD` | `END` | T-0306 (ADR 048): what a restart does with an RFQ that was open. `END`: it ends, "Venue restarted" (Rule RS). `REBUILD` (T-0310, ADR 065): the RFQs open go on after the start's replay (Rule RS). T-0614 (ADR 066): on RFQ's cluster, what a gateway's restart does to its sessions (`END`: the disconnect rules; `REBUILD`: one gateway only). No effect without persistence (Topology A), where `REBUILD` is refused at start-up. |
| `market.rfq.risk.answer-timeout` | a duration above 0 | `2s` | T-0310 (ADR 065, Rule RK): how long the engine waits for the requester's gateway to answer a trade's risk check; then the trade is refused, `Risk check unavailable`. |
| `market.rfq.risk.dealer-limit-refusal` | `KEEP_QUOTE`, `WITHDRAW_QUOTE` | `KEEP_QUOTE` | T-0308 (Rule RK-4): what an acceptance refused for the dealer's limits does to its quote: leaves it live, or withdraws it. |
| `market.rfq.best-execution.max-quotes` | `market.rfq.max-dealers` to 1,024 | the larger of 64 and `max-dealers` | T-0309 (Rule BX-4): the quotes an RFQ's best-execution record lists; refused at start-up outside its range. |
| `market.audit.best-execution-feed-capacity` | power of two, 256 or more | 4096 | T-0309 (Rule BX-5): the best-execution records the RFQ response poller's feed to audit holds, where the RFQ journal is not durable (Topology A, and C without persistence); there, refused at start-up unless a power of two of at least 256 (elsewhere not read). |
| `market.rfq.recovery-timeout-seconds` | positive integer (0 = disabled) | 0 | **Not built: refused at start-up until RQ-10 (#310).** Maximum time in seconds the RFQ engine waits for command log replay to complete during recovery. If the timeout elapses before `lastAppliedRfqSeqNo` reaches the log tail, the process logs FATAL and exits. Setting to 0 disables the timeout (RFQ engine waits indefinitely for replay to complete). Should be set to a positive value in production; analogous to `market.persistence.matching-recovery-timeout-seconds`. |
| `market.rfq.negotiation-timeout-seconds` | integer, 0 or more | 0 | The dealer's reply window on a counter; when it passes the counter ends and the quote stands. 0 takes the selection timeout's (a list's own for its lines); with both 0 there is none, and start-up warns (T-0357) |
| `market.rfq.selection-timeout-seconds` | integer (0 = disabled) | 0 | Max seconds in QUOTES_PRESENTED before forced EXPIRED. `selection-timeout-seconds` must be greater than or equal to `negotiation-timeout-seconds`; if `selection-timeout-seconds < negotiation-timeout-seconds`, `MarketConfigValidator` emits a WARN at startup: `'selection-timeout-seconds < negotiation-timeout-seconds: a COUNTER initiated near the selection timeout may expire before the negotiation timer fires, leaving the counter-target dealer without an explicit rejection notification'`. **Specific race scenario:** When `selection-timeout-seconds < negotiation-timeout-seconds`, a requester may initiate a counter near the end of the selection window. The selection timer fires (RFQ → EXPIRED) before the negotiation timer fires. The targeted dealer's quote remains in COUNTERED state with no cleanup transition, because the RFQ is EXPIRED and no state machine handler reverts COUNTERED quotes. The dealer does not receive a QuoteStatusReport (QuoteStatus=7 Expired) for the COUNTERED quote, producing a dealer-side open position against a trade that never executed. Operators must set `selection-timeout-seconds > negotiation-timeout-seconds + buffer`. |
| `market.rfq.dealer-feedback` | `NONE`, `TRADED_AWAY`, `COVER`, `BEST` | `TRADED_AWAY` | What losing dealers learn when the RFQ trades (TE-5 as built, T-0314; `api-contracts.md`, "What losing dealers learn"). Per group (`rfq-dealer-feedback`) and instrument (`rfq.dealer-feedback`, admin `rfqDealerFeedback`) too. Replaces `done-away-notification`. |
| `market.rfq.quote-presentation` | `LIVE`, `SEALED` | `LIVE` | When the requester sees quotes: each as it arrives and executable at once, or all when quoting closes (ADR 047). Per instrument and group too. |
| `market.rfq.show-size-to-dealers` | boolean | `true` | Whether the invitation carries the quantity, OrderQty (38) (T-0312, RQ-12). Per group (`rfq-show-size-to-dealers`) and instrument (`rfq.show-size-to-dealers`, admin `rfqShowSizeToDealers`) too, resolved when each RFQ opens. Start-up warns on an instrument hiding it under `quantity-matching: EXACT`. |
| `market.rfq.quote-life` | `PAST_CLOSE`, `END_AT_CLOSE` | `PAST_CLOSE` | T-0361 (Q-S-6 as built): whether a quote's ValidUntilTime may fall after quoting's close. Per group (`rfq-quote-life`) and instrument (`rfq.quote-life`, admin `rfqQuoteLife`) too, resolved when each RFQ opens. |
| `market.rfq.min-quote-size` | 0 or more, a whole number | `0` (none) | T-0358 (TE-4 as built): the smallest size a quote may state below the size asked, and an acceptance or counter take. Per group (`rfq-min-quote-size`) and instrument (`rfq.min-quote-size`, admin `rfqMinQuoteSize`) too, resolved when each RFQ opens. Start-up refuses a negative value. |
| `market.rfq.dealers-per-request.min`, `.max` | integers, 1 or more; `max` at most `max-dealers` | `1`, `market.rfq.max-dealers` | T-0311: the fewest dealer firms a request must reach, named or not, and the most it may name. Per group (`market.instrument-groups.groups[].rfq-dealers-per-request-min`, `-max`) and instrument (`market.instruments[].rfq.dealers-per-request-min`, `-max`) too, group-able fields (Feature 033) changeable at runtime. |
| `market.firms[].rfq-dealer-firms` | list of firm ids | none (any dealer) | T-0311: the dealer firms the firm's sessions may ask; on the JDBC source the `market_firm_rfq_dealer_firms` table. Start-up refuses an id no firm has, or the firm's own. |
| `market.rfq.list.max-lines` | 1 to 300 | 50 | T-0355 (Rule LS-1): the most lines an RFQ list may have; 1 refuses every list (658=3) |
| `market.rfq.list.reject-mode` | `INVALID_LINES`, `WHOLE_LIST` | `INVALID_LINES` | T-0355 (Rule LS-2): whether an invalid line refuses only itself or the whole list |
| `market.rfq.list.invitation` | `PER_LINE`, `WHOLE_LIST` | `PER_LINE` | T-0355 (Rule LS-3): one invitation a line, or one a dealer for the list |
| `market.rfq.list.per-line-list-id` | `RFQ_REQ_ID`, `NONE` | `RFQ_REQ_ID` | T-0355 (Rule LS-3): under `PER_LINE`, whether each invitation carries the list's id in RFQReqID (644) |
| `market.rfq.list.quote-window-seconds` | 1 to `quote-window.max-timer-seconds` | unset | T-0355 (Rule LS-4): when a line without ExpireTime closes; unset, as a single request on its instrument |
| `market.rfq.list.selection-timeout-seconds` | 0 or more | unset | T-0355 (Rule LS-4): a line's selection timeout; unset, `selection-timeout-seconds`; 0, none |
| `market.artio.engine.receiver-buffer-size`, `market.artio.engine.session-buffer-size` | 16,384 to 1,048,576 | 16,384 | T-0355: the largest FIX message the order-entry engine reads and a session sends (Artio's buffers); a list must fit. Start-up refuses a `max-lines` whose whole-list QuoteRequestReject (160 bytes a line) or, under `invitation: WHOLE_LIST`, invitation (352 bytes a line) would not fit the session buffer less 2 KB, and warns when lines of 256 bytes would not fit the receiver buffer |
| `market.rfq.id-retention` | — | — | **Retired by T-0304**, refused at start-up: a session's RFQ ids stay reserved while the venue remembers their RFQ, its most recent RFQs (ADR 044). |
| `market.rfq.done-away-notification` | — | — | **Retired by T-0314**: start-up refuses it, naming `dealer-feedback` (`true` is `TRADED_AWAY`, `false` is `NONE`). |
| `market.sessions[].rfq-cancel-on-disconnect` | boolean | `true` | Per-dealer-session: withdraw quotes on disconnect |
| `market.instruments[].trading-mode` | `ORDER`, `RFQ`, `BOTH` | `ORDER` | Per-instrument trading mode. **An RFQ instrument must set `RFQ` or `BOTH`:** under `ORDER` every QuoteRequest is refused (RF-1; `QuoteRequestReject` 658=2, `Text="Instrument does not support RFQ trading mode"`), and under `RFQ` every order is refused. Named in the settings list's `market.instruments` fields (T-0354) |
| `market.instruments[].rfq.quote-window-type` | `TIMER`, `MIN_DEALER`, `REQUESTER_CLOSE`, `FIRST_RESPONSE` | (group, then venue default) | Per-instrument window strategy override (bound by T-0304) |
| `market.instruments[].rfq.dealers` | list of SenderCompIDs | (see below) | Per-instrument dealer allowlist; `rfqDealers` through `PATCH /admin/instruments/{id}` changes it at runtime |
| `market.instrument-groups.groups[].rfq-dealers` | list of SenderCompIDs | (see below) | The group's dealer list (Feature 033); the group's `rfqDealers` through the admin API changes it at runtime (Feature 039) |
| `market.market-data.rfq-trade-mark.field` | `MD_MKT`, `TRADING_SESSION_SUB_ID`, `TRADE_CONDITION`, `NONE` | `MD_MKT` | T-0307 (MD-1): the field that marks an RFQ trade print and a snapshot's RFQ last-trade entry: MDMkt (275), TradingSessionSubID (625), TradeCondition (277), or none |
| `market.market-data.rfq-trade-mark.value` | printable ASCII, no spaces, not empty | `RFQ` | T-0307: the mark's value. Refused at start-up otherwise |
| `market.market-data.rfq-fill-queue-capacity` | positive integer | 0 (taken as 1024) | The RFQ engine's print channel to market data, rounded up to a power of two (read since T-0307) |
| `market.drop-copy.trd-sub-type.order-book` | integer, -1 or more | 1 | T-0307: TrdSubType (829) of an order-book trade's TradeCaptureReport; -1 leaves it off. Below -1 refused at start-up |
| `market.drop-copy.trd-sub-type.rfq` | integer, -1 or more | 2 | T-0307: the same for an RFQ trade |
| `market.audit.record` | boolean | `true` | T-0307: whether this process writes audit trade records; the orchestrator sets it so that one process of a venue does |
| `market.audit.feed-capacity` | power of two, 1,024 or more | 65536 | T-0307: the records the pollers' feed to audit holds (Topologies A and C); refused at start-up otherwise |
| `market.event-feed.rfq-event-log-path` | — | — | **Gone (T-0617, ADR 067)**: was the RFQ journal the event feed read. Refused at start-up, naming `market.rfq.output.*` |
| `market.rfq.output.hosts`, `.base-port`, `.host`, `.replay-endpoint`, `.aeron-dir` | | none: RFQ's output not read | T-0617 (ADR 067 §1): RFQ's cluster for a process that reads its output and is not a gateway (the event feed, the `audit` role, `market-data-primary`, `drop-copy`, `aggregation-replica`); the orchestrator sets them |
| `market.rfq.cluster.gateway-dir` | directory | `<event-log-path>-rfq` | T-0617: the gateway's RFQ directory (its `session-position`); replaces `market.rfq.cluster.journal-path`, which is refused |
| `market.audit.rfq.record` | boolean | `false` | T-0617: the one-host `audit` role records RFQ's trades and best execution from RFQ's output (the orchestrator sets it) |

**Which dealers an RFQ reaches (T-0304).** Resolved when each RFQ opens, so a list changed at runtime takes effect for the next RFQ: the instrument's own list; else the instrument's rows of the `rfq_dealer_allowlist` table (when `market.config.source=JDBC`); else its group's list; else, by `market.rfq.no-dealer-list` (T-0352), every dealer — every session whose RFQ role is `DEALER` or `BOTH` (the default), under `market.firms[*].sessions` or `market.sessions.list` — with `EVERYONE` (the default), or none with `REJECT`, which refuses the request (658=8, `Text="No dealer list for this instrument"`). An empty list counts as none. Of these, only dealers logged on are invited (a dealer logging on while the venue runs is invited to the RFQs opened after its logon), never the requester itself, and never a `REQUESTER`-only session. T-0311: of these, a request naming dealer firms reaches only theirs, a request naming none every firm the requester firm's relationships allow; never the requester's own firm; filled firm by firm up to `max-dealers` sessions; within `dealers-per-request` and Rule W-4 (design, "Dealer selection").

**Start-up validation (T-0304).** Refused (FATAL), naming the settings: `execution-mode=AUTO_BEST` with `quote-type.default-value=INDICATIVE` (AC-RFQ-88, QT-1), with `allow-negotiation=true` (NEG-0), or with `REQUESTER_CLOSE` as the venue's default window or an instrument's (W-3, naming each); `quote-selection.strategy=WEIGHTED` without both weights or with one outside 0.0–1.0 (QP-1); a non-zero `negotiation-timeout-seconds`; and each key above marked retired or not built. Warned, per instrument whose trading mode is `RFQ` or `BOTH`, without stopping the venue: `done-away-notification=false` on a multi-dealer instrument, and with `FULL_DISCLOSURE` or `POST_TRADE` (AC-RFQ-89, AC-RFQ-89b); `AUTO_BEST` with `DEALER_QUANTITY` (AC-RFQ-90); a MIN_DEALER threshold above the instrument's eligible dealers, or of 1 with several (W-2, AC-RFQ-89a); and `selection-timeout-seconds < negotiation-timeout-seconds`. An instrument's eligible dealers, for the warnings, are its own list, else its group's, else every configured session whose RFQ role lets it quote. T-0311 adds, refused: a `dealers-per-request` bound below 1, a maximum above `max-dealers`, an instrument (whatever its trading mode) whose resolved minimum is above its maximum, or under FIRST_RESPONSE above 1, and a `rfq-dealer-firms` id no firm has or the firm's own; warned: an RFQ instrument whose minimum exceeds the dealer firms it could reach, and a FIRST_RESPONSE RFQ instrument whose list spans several firms or that has none. The FATAL and WARN rules apply only when RFQ is enabled.

## Edge Cases

- QuoteRequest for ORDER-mode instrument: rejected (RF-1) before reaching the RFQ engine
- No dealers respond before timer expiry: RFQ moves to `EXPIRED`; requester receives `QuoteStatusReport`
- All dealers pass or withdraw before window closes: RFQ moves to `EXPIRED`
- All submitted quotes are INDICATIVE at window close: RFQ moves to `EXPIRED`; `Text="No tradeable quotes received"`
- All TRADEABLE quotes expire (ValidUntilTime) before window closes: RFQ moves to `EXPIRED`; `Text="All tradeable quotes expired"`
- Dealer submits quote for an RFQ they were not invited to: rejected with `QuoteRequestReject`; `QuoteReqRejReason=5 (Not authorized)`
- Window closes simultaneously with an arriving quote: quote rejected; window-close event takes precedence
- Auto-best: tie at identical price and size: resolved by quote submission time (earlier wins)
- Requester disconnects before accepting: RFQ moves to `CANCELLED`; dealers with active quotes notified (DC-1)
- Dealer disconnects while OPEN, CoD=true: quote withdrawn; if sole TRADEABLE dealer, window continues but closes with 0 tradeable quotes -> EXPIRED (DC-2)
- Dealer disconnects while OPEN, CoD=false: quote survives; dealer receives withdrawal/fill reports on reconnect via gap-fill
- Dealer disconnects while QUOTES_PRESENTED, CoD=true: quote withdrawn; if no TRADEABLE quotes remain, RFQ moves to EXPIRED; otherwise requester selects from remaining (DC-2)
- Dealer disconnects while QUOTES_PRESENTED, CoD=false: quote remains ACTIVE_TRADEABLE; requester may HIT_LIFT; ExecutionReport delivered to dealer on reconnect
- Counter-target dealer disconnects while NEGOTIATING, CoD=true: counter treated as expired; RFQ moves to QUOTES_PRESENTED (or EXPIRED if no other tradeable quotes) (DC-2)
- Counter-target dealer disconnects while NEGOTIATING, CoD=false: negotiation timer provides backstop; timer fires -> RFQ EXPIRED
- Dealer reconnects after CoD=true withdrawal: Logon gated by PendingWithdrawAll until all withdrawals processed; dealer receives QuoteStatusReport withdrawals via gap-fill (DC-3)
- Dealer reconnects after CoD=false disconnect; quote was executed while disconnected: dealer receives ExecutionReport via FIX ResendRequest gap-fill
- Two dealers disconnect simultaneously, CoD=true, both had TRADEABLE quotes: both quotes withdrawn; if no TRADEABLE quotes remain across any dealer, RFQ moves to EXPIRED
- Single-dealer W-4: dealer passes -> RFQ moves to `EXPIRED` immediately
- Dealer attempts to resubmit after PASS: rejected; `QuoteStatusReport` (35=AI) with `Text="Already passed on this RFQ"`
- Dealer ValidUntilTime equals window close time: accepted; quote is active until the window closes (inclusive)
- Dealer ValidUntilTime > window close time: under quote life `END_AT_CLOSE`, quote rejected with `QuoteStatusReport` (35=AI, `QuoteStatus=5`) indicating validity exceeds window; under `PAST_CLOSE` (the default, T-0361), taken, expiring at it
- QuoteType absent; `require-dealer-specification=true`: quote rejected; `QuoteStatusReport` (35=AI, `QuoteStatus=5`) with `Text="QuoteType required"`
- QuoteType absent; `require-dealer-specification=false`: `market.rfq.quote-type.default-value` applied
- Indicative quote on a request for tradeable quotes (537=1, or absent under `request-default=TRADEABLE`): rejected; `QuoteStatusReport` (35=AI, `QuoteStatus=5`) (T-0342)
- Requester sends HIT_LIFT against an INDICATIVE quote: rejected; `QuoteStatusReport` with `Text="Quote is indicative only"`
- PASS sent by dealer who previously had an ACTIVE quote: both the active quote and the dealer's participation are removed in one atomic step
- Requester sends COVER then HIT_LIFT for another quote: COVER is informational only; HIT_LIFT proceeds normally against any ACTIVE_TRADEABLE quote
- Any dealer-feedback level but `NONE`: winning dealer receives DONE_AWAY by mistake: winning dealer only receives `ExecutionReport`; TE-5 excludes the winner from every notice
- RFQ trade on BOTH-mode instrument: executes independently; order book unaffected
- Negotiation timer (`negotiation-timeout-seconds`) elapses while NEGOTIATING: RFQ moves to `EXPIRED`; both requester and targeted dealer notified
- Window timer elapses while NEGOTIATING (negotiation timer disabled or still running): window timer is absolute backstop; RFQ moves to `EXPIRED` regardless
- While NEGOTIATING, requester sends HIT_LIFT against non-countered dealer's quote: trade executes immediately; RFQ moves to `EXECUTED`; targeted dealer receives `QuoteStatusReport`
- While NEGOTIATING, requester sends QuoteCancel (35=Z): RFQ moves to `CANCELLED`; targeted dealer and all dealers with active quotes notified
- While NEGOTIATING, requester sends QuoteRespType=Pass: RFQ moves to `CANCELLED`; same notifications as QuoteCancel
- While NEGOTIATING, requester sends a second COUNTER to a different dealer: rejected with `BusinessMessageReject`; only one counter outstanding at a time
- Inbound QuoteResponse with QuoteRespType=3 (Expired): rejected with `BusinessMessageReject`; quote expiry is server-managed (TE-9)
- Inbound QuoteResponse with QuoteRespType=7 (End): rejected with `BusinessMessageReject` (TE-9)
- Inbound QuoteResponse with QuoteRespType=5 (Done Away): rejected with `BusinessMessageReject`; value 5 is outbound-only (TE-9)
- `EXACT` mode: dealer quotes quantity different from requested: quote rejected with `QuoteStatusReport` (TE-4)
- `DEALER_QUANTITY` mode: dealer quotes less than requested, requester accepts: executes at quoted quantity; requester sources remainder elsewhere
- `DEALER_QUANTITY` mode: dealer quotes more than requested, requester accepts: executes at quoted quantity (full dealer amount)
- `MINIMUM` mode: dealer quotes more than requested, requester accepts: executes at requested quantity (capped)
- `MINIMUM` mode: dealer quotes less than requested, requester accepts: executes at quoted quantity
- Dealer responds to counter after negotiation timer fires (but before window timer): counter response arrives after `EXPIRED` state; rejected with `QuoteRequestReject`
- Selection timer (`selection-timeout-seconds`) elapses while QUOTES_PRESENTED: RFQ moves to `EXPIRED`; requester notified with `Text="Selection timeout expired"`; all active-quote dealers notified
- Selection timeout and all quotes individually expired before it fires: the last `QUOTE_EXPIRED` event already moved RFQ to `EXPIRED`; selection timer is cancelled

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [004 -- Pre-Trade Checks](../004-pre-trade-checks/) | RFQ pre-trade validation rules (RF-1..RF-6) integrated into shared `PreTradeValidator` pipeline |
| [005 -- FIX Session](../005-fix-session/) | RFQ on the FIX 4.4 order-entry sessions (ADR 047); shared `ParticipantRegistry` and `InstrumentStateStore` |
| [006 -- Market Data](../006-market-data/) | RFQ trade print published to market data feed; quote prices remain private |
| [008 -- Cancel-on-Disconnect](../008-cancel-on-disconnect/) | Dealer `rfq-cancel-on-disconnect` mirrors order-entry CoD pattern; `PendingWithdrawAll` Logon gating |
| [009 -- Persistence](../009-persistence/) | RFQ sequencer log; standby log tailing; snapshot and recovery |
| [012 -- Matching HA](../012-matching-ha/) | RFQ-layer lease management; warm standby pattern |
