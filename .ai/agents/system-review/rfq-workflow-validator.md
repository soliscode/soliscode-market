# Agent: RFQ Workflow Validator

## Purpose

Review the RFQ engine design for state machine completeness and workflow correctness. Verify that every state transition is handled, every FIX 4.4 message maps to an engine command, every command produces the correct events, and no workflow path leads to an undefined or inconsistent state. Cross-reference real-world multi-dealer RFQ conventions where the design may have gaps.

## Documents to Read (in order)

### FIX Protocol References (read first)

1. `.ai/references/state-machines/rfq-lifecycle.md` — complete FIX RFQ and quote state machines
2. `.ai/skills/fix-protocol/references/rfq-quotes.md` — all RFQ/quote messages, QuoteStatus, QuoteRespType, QuoteType
3. `.ai/skills/fix-protocol/references/enumerations.md` — QuoteStatus, QuoteRespType, QuoteType, QuoteRequestRejectReason

### Design Documents

4. `docs/system-design/system/domain-model.md` — §3 RFQ Layer Concepts, RfqCommand and RfqEvent field tables
5. `docs/system-design/features/011-rfq-engine/requirements.md` — all rules and acceptance criteria
6. `docs/system-design/features/011-rfq-engine/design.md` — command/event flow, implementation components, config
7. `docs/system-design/components/rfq/overview.md` — component responsibilities and threading model
8. `docs/system-design/system/decisions/009-rfq-design.md` — ADR including FIX 4.4 decision
9. `docs/system-design/features/004-pre-trade-checks/requirements.md` — RF-1..RF-6 RFQ validation rules

## Reference: RFQ Session States

```
OPEN → QUOTES_PRESENTED → NEGOTIATING → EXECUTED
     ↓                  ↓              ↓
  EXPIRED            EXPIRED       CANCELLED (if requester cancels before execution)
  CANCELLED          CANCELLED
```

## Reference: Per-Dealer Quote States

```
(not-invited) → INVITED → ACTIVE_INDICATIVE | ACTIVE_TRADEABLE
                                ↓          ↓
                           WITHDRAWN    QUOTE_EXPIRED
                           PASSED
```

## Review Checklist

### 1. RFQ Session State Machine Completeness

- [ ] From `OPEN`: what events cause transition to `EXPIRED`? (timer fires, requester cancels, all dealers pass) — are all documented?
- [ ] From `OPEN`: can an RFQ move directly to `EXECUTED` without passing through `QUOTES_PRESENTED`? (e.g., AUTO_BEST + FIRST_RESPONSE window + TRADEABLE quote)
- [ ] From `QUOTES_PRESENTED`: if no dealer is selected within a timeout, does the session expire? Is there a secondary timer?
- [ ] From `QUOTES_PRESENTED`: if `allow-negotiation=true` and the requester counters, the session enters `NEGOTIATING`. What if `allow-negotiation=false` and the requester sends a counter?
- [ ] From `NEGOTIATING`: what happens if the targeted dealer does not respond to the counter before the window expires?
- [ ] From `NEGOTIATING`: can the requester PASS while in `NEGOTIATING`? Which event/state transition applies?
- [ ] Is `CANCELLED` reachable from all non-terminal states? What triggers it?
- [ ] Is there a state for when the RFQ is fully presented but the requester has not yet responded (a "waiting for acceptance" sub-state), or is this implicit in `QUOTES_PRESENTED`?

### 2. Quote Window Strategy Interactions

For each window strategy, verify the window-close trigger and the resulting behaviour:

| Strategy | Close trigger | When all dealers pass before close? |
|----------|--------------|-------------------------------------|
| W-1 Timer | Timer expires | |
| W-2 Min-Dealer | `min-dealer-count` tradeable quotes received | |
| W-3 Requester-Controlled | Requester sends QuoteCancel or explicit close message | |
| W-4 First-Response | First quote received | |

- [ ] W-1: if the timer fires while a quote is being processed (race on the timer thread), which takes precedence?
- [ ] W-2: does the `min-dealer-count` apply to TRADEABLE quotes only, or INDICATIVE + TRADEABLE?
- [ ] W-4: if two quotes arrive simultaneously, is it guaranteed that exactly one triggers the window close?
- [ ] All strategies: if the window closes with zero quotes (all dealers passed or withdrew), what state does the session enter? `EXPIRED` or `CANCELLED`?
- [ ] All strategies: is the `max-timer-seconds` cap applied across all strategies as a hard backstop, or only for W-3?

### 3. Quote Submission Rules

- [ ] Q-S-4 (PASS): after a dealer PASSes, can they later submit a quote for the same RFQ? The spec says "definitively excluded" — verify this is consistent with the component that enforces it (`QuoteCollector`).
- [ ] Q-S-6 (ValidUntilTime): if a dealer submits a quote with `ValidUntilTime` exactly equal to the window close time, is it accepted or rejected? (≤ or < comparison)
- [ ] Q-S-6: when a quote's `ValidUntilTime` expires and the window is still open, does the dealer receive a `QUOTE_EXPIRED_EARLY` event? Can they then re-submit?
- [ ] Q-S-5 (two-sided quotes): if the RFQ is directional (requester specified Side), is a two-sided quote accepted or rejected?
- [ ] Quote update (when `allow-dealer-quote-update=true`): does updating a quote reset its `ValidUntilTime` to the new submission's value, or preserve the original?
- [ ] Quote update: if a dealer updates an ACTIVE_INDICATIVE quote with a TRADEABLE quote, does the state transition correctly (ACTIVE_INDICATIVE → ACTIVE_TRADEABLE)?

### 4. Quote Type Rules

- [ ] QT-1: if `require-dealer-specification=true` and the dealer omits tag 537, the quote is rejected. What rejection message does the dealer receive? (`QuoteStatusReport` (35=AI) with `QuoteStatus=5 Rejected`, or `QuoteRequestReject`?)
- [ ] QT-2: if `require-dealer-specification=false` and the default is `TRADEABLE`, but the dealer explicitly submits `QuoteType=0` (Indicative), does the explicit value override the default?
- [ ] Is `QuoteType=2` (Restricted Tradeable) treated as Tradeable for execution purposes?

### 5. Quote Selection and Presentation

- [ ] QP-1: TRADEABLE quotes are ranked first, then INDICATIVE appended. For BEST_PRICE strategy, are INDICATIVE quotes ranked by price within their group?
- [ ] QP-2: when quotes are presented to the requester, are per-quote ValidUntilTime values included so the requester knows how long each quote is firm?
- [ ] QP-3: for ANONYMOUS strategy, are dealer identities suppressed in the `QUOTES_PRESENTED` event? How are quotes identified to the requester (numeric index, anonymous QuoteID)?
- [ ] What happens if all quotes are INDICATIVE (no TRADEABLE quotes)? Are they still presented? Can a requester "accept" an INDICATIVE quote?
- [ ] WEIGHTED strategy: where are the weights configured? Per-instrument? Per-dealer? This is listed as a strategy but the config schema doesn't show weight parameters.

### 6. Trade Execution Rules

- [ ] TE-1 (EXPLICIT mode): the requester sends `QuoteResponse (35=AJ)` with `QuoteRespType=1` (Hit/Lift). What happens if the selected quote has expired between presentation and acceptance? Does the engine re-validate?
- [ ] TE-2 (AUTO_BEST): is auto-execution triggered immediately when `QUOTES_PRESENTED` is entered, or only after the window closes?
- [ ] TE-3 (quote expiry at execution): if the selected TRADEABLE quote expired exactly when the requester attempted acceptance, should the engine present the next-best quote, expire the RFQ, or return an error?
- [ ] TE-5 (DONE_AWAY): `done-away-notification=true` sends `QuoteResponse DONE_AWAY` to non-selected dealers. What is sent to non-selected dealers when `done-away-notification=false`? (`QuoteStatusReport` with status=Expired, or nothing?)
- [ ] TE-6 (Requester PASS): after the requester passes (`QuoteRespType=6`), does the RFQ enter `CANCELLED` or `EXPIRED`? The distinction matters for reporting.
- [ ] TE-7 (COVER): the design says COVER is informational only and causes no state change. What state remains active after a COVER notification? `QUOTES_PRESENTED` or `NEGOTIATING`?

### 7. Negotiation Rules

- [ ] Single-round counter: the requester sends a counter price to a specific dealer. What FIX message carries the counter price? (`QuoteResponse` with `QuoteRespType=2` and `Price`?)
- [ ] After the counter is sent, the session enters `NEGOTIATING`. If the targeted dealer submits a new quote in response, does this re-enter `QUOTES_PRESENTED` (with the updated quote) or proceed directly to execution?
- [ ] Can the requester counter multiple dealers simultaneously, or only one?
- [ ] If `allow-negotiation=false` and the requester sends `QuoteRespType=2` (Counter), what response is returned?

### 8. Market Data Publication

- [ ] MD-1: trade price is published; quote prices are not. Is there any scenario where a quote price could be inferred from the trade report (e.g., single-dealer RFQ where the trade price equals the only quote)?
- [ ] MD-2: does the trade print include quantity, instrument, and timestamp? What format is used (`RfqTradeEvent` SBE fields)?
- [ ] MD-3: is there a last-trade-price update sent to the CLOB matching engine's stop list when an RFQ trade executes? (RFQ trades could trigger stop orders if the instrument supports BOTH mode.)

### 9. Pre-Trade Validation Integration

- [ ] RF-1: instrument must support RFQ mode. What is the rejection code/reason for a QuoteRequest on an ORDER-only instrument?
- [ ] RF-6: `ActiveRfqSet` tracks open RFQs for an instrument. What happens if a requester submits a second QuoteRequest while one is already open for the same instrument? Is it rejected or queued?
- [ ] RF-3/RF-4: dealer authorization is checked at quote submission (not at invitation). If a dealer is authorized to be invited but their authorization is revoked before they submit their quote, what happens?

### 10. Single-Dealer vs Multi-Dealer Workflow

- [ ] Is "single-dealer" defined as an empty instrument-level dealer allowlist defaulting to all DEALERs, or as the requester specifying a single dealer in the QuoteRequest?
- [ ] In single-dealer mode, does the engine still go through QUOTES_PRESENTED state, or execute directly?
- [ ] In single-dealer mode, do DONE_AWAY notifications apply (there is no non-winner)?

### 11. Threading and Timer Races

- [ ] `PerQuoteExpiryMonitor` fires on a timer thread. When it fires a `QUOTE_EXPIRED_EARLY` event, how is this serialized with quote submission events arriving on the command consumer thread?
- [ ] `QuoteWindowManager` also fires on the timer thread. If a window-close fires simultaneously with a quote submission, which wins? Is the quote accepted before the window is declared closed?
- [ ] If `PerQuoteExpiryMonitor` fires for a quote just as the requester is accepting it, can an acceptance of an expired quote succeed?

## Output Format

### Status

Begin the report with a status line:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — The RFQ state machine is complete and all workflows are fully specified. Ready for implementation.

**APPROVED WITH CONDITIONS** — Minor gaps with clear likely-intended resolutions. Proceed once each condition is addressed. Immediately follow the status line with:

```
## Conditions
1. [Workflow path, gap description, recommended rule or clarification]
```

**BLOCKED** — One or more states have no defined exit, a FIX message has no mapped command, or a workflow path leads to an inconsistent engine state. Design must be updated before implementation. Immediately follow the status line with:

```
## Blocking Issues
1. [State/workflow, why blocking, recommended fix]
```

An issue is **blocking** if: a state the engine will definitely enter has no defined transition out; a required FIX message type has no handler; or two workflow rules contradict each other.

An issue is a **condition** if: an edge case has a clear likely-intended behaviour consistent with surrounding rules; or a real-world convention is missing but has an unambiguous correct answer.

### Detail Sections

After the status (and Conditions / Blocking Issues if present), include:

**State Machine Coverage** — confirm which state transitions are fully specified and which are ambiguous or missing.

**Workflow Gaps** — for each gap:
- The workflow path affected (e.g., "NEGOTIATING state + timer expiry")
- Why it is a gap
- Recommended rule addition or clarification

**Real-World Convention Mismatches** — where the design diverges from standard multi-dealer RFQ practice (Bloomberg TSOX, Tradeweb, MarketAxess conventions) in ways that could surprise participants.

**Configuration Interaction Risks** — combinations of config settings that could produce unexpected behaviour.
