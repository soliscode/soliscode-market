# Agent: Auction Phase Validator

## Purpose

Review the market-phase state machine and auction (call-auction / uncrossing) design for correctness and completeness. Validate that every phase transition is fully specified, that the uncrossing algorithm produces the correct equilibrium price, that order eligibility rules are applied consistently across phases, and that the system handles edge cases in the auction process (no-uncross, multiple equilibrium prices, carry-over orders).

## Documents to Read (in order)

### Reference Documents (read first)

1. `.ai/references/state-machines/order-lifecycle.md` — order states and valid transitions
2. `.ai/skills/fix-protocol/references/enumerations.md` — OrdType, TimeInForce, TradingSessionID enumerations

### Design Documents

3. `docs/system-design/system/constitution.md` — scope, NFRs, anti-patterns
4. `docs/system-design/system/domain-model.md` — order types, TimeInForce, trading states
5. `docs/system-design/system/architecture.md` — phase-transition control flow, threading model
6. `docs/system-design/features/016-market-phases-auctions/requirements.md` — full phase rules and acceptance criteria
7. `docs/system-design/features/016-market-phases-auctions/design.md` — uncrossing algorithm, phase state machine implementation
8. `docs/system-design/features/001-clob-matching-engine/requirements.md` — CLOB rules during CONTINUOUS phase
9. `docs/system-design/features/004-pre-trade-checks/requirements.md` — I-1 (instrument state) and I-2 (market phase compatibility) rules
10. `docs/system-design/features/002-order-lifecycle/requirements.md` — order cancellation on phase transitions
11. `docs/system-design/features/006-market-data/requirements.md` — indicative price publication during auction

## Review Checklist

### 1. Phase State Machine

- [ ] All trading phases are enumerated: PRE_OPEN, OPENING_AUCTION, CONTINUOUS, INTRADAY_AUCTION, CLOSING_AUCTION, CLOSED (and any others). Are there missing phases (e.g., POST_CLOSE, PRE_CLOSE)?
- [ ] Every valid phase transition is documented: which transitions are permitted, which are forbidden, and what triggers each transition (time-based, manual admin command, or circuit-breaker event)?
- [ ] Is the phase state stored per-instrument or globally? Can different instruments be in different phases simultaneously?
- [ ] Who controls phase transitions? Admin command? Scheduled timer? Both? Is there a priority if a timer fires while a manual command is in flight?
- [ ] Is there a documented "locked" period around phase transitions during which new orders are rejected while the transition completes?

### 2. Order Eligibility by Phase

- [ ] For each phase, which order types are accepted? At minimum, document: Limit, Market, Stop, IOC, FOK, GTC, GTD.
- [ ] Is a market order rejected during PRE_OPEN / OPENING_AUCTION (when no reference price exists)?
- [ ] Are IOC/FOK orders accepted during auction phases? (Typically rejected — they cannot rest in the auction book.)
- [ ] Are GTC orders retained across phase transitions? What about GTD orders expiring during a closed period?
- [ ] Does the pre-trade check I-2 (market phase compatibility) enumerate every order-type/phase combination with explicit ACCEPT or REJECT?

### 3. Uncrossing Algorithm

- [ ] Is the equilibrium price algorithm documented? Standard rule: the price that maximises executed volume; if tied, the price closest to the previous close (or midpoint of the tied range); if still tied, the higher price.
- [ ] Is the algorithm correct for all edge cases:
  - No crossing (bid book max < ask book min) — result is no trade?
  - Exactly one equilibrium price — standard case?
  - Multiple prices yield equal max volume — tie-breaking rule applied?
  - All orders on one side only — no trade, orders carry over?
- [ ] Does the uncrossing algorithm produce a single trade price for all matched orders in the call, or per-match prices?
- [ ] Are unmatched orders after uncrossing left as resting limit orders (carry into CONTINUOUS), cancelled, or handled by TIF?
- [ ] Is the uncrossing allocation-free? (The hot-path constraint applies here too.)

### 4. Indicative Price Publication

- [ ] During the auction accumulation phase, is an indicative equilibrium price published to market data subscribers?
- [ ] Is the indicative price recomputed on every order arrival/cancel, or on a polling interval?
- [ ] Is the indicative price clearly marked as "indicative" (not a trade) in the FIX market data message? Which FIX field carries this distinction?
- [ ] Is there a minimum order quantity before an indicative price is published (to avoid publishing a price from a single tiny order)?
- [ ] What happens to the indicative price publication if the auction results in no trade (no crossing)?

### 5. Phase Transition Notifications

- [ ] Does the system send a FIX notification to connected clients when a phase transition occurs? Which message type?
- [ ] Does the market data adapter publish an instrument-status message on phase change?
- [ ] Is there a documented behaviour for orders in-flight (submitted but not yet processed) when the phase changes?

### 6. Interaction with Stop Orders

- [ ] Are stop orders accepted during auction phases?
- [ ] If a stop order is resting and the phase transitions to OPENING_AUCTION, does the stop remain in the stop list or is it cancelled?
- [ ] The uncrossing algorithm produces a trade price. Does that price trigger stop orders that were waiting for the opening print? If so, are the triggered stops processed before or after the phase transition to CONTINUOUS?

### 7. Interaction with Pre-Trade Checks

- [ ] Does rule I-1 (instrument trading state) block orders correctly in CLOSED state? Is CLOSED distinct from SUSPENDED for pre-trade purposes?
- [ ] Does rule I-2 enumerate auction-specific order type restrictions? If not, is it documented as a gap?
- [ ] After an uncrossing trade, do the resulting fills update risk accumulators (N-1..N-4) normally?

### 8. Configuration and Observability

- [ ] Is the schedule for each phase transition configurable (per-instrument or globally)?
- [ ] Is there a config key for the auction window duration?
- [ ] Are phase transitions logged/audited? Is there a counter for total uncrossed volume per auction?
- [ ] Is there a documented behaviour when a phase-transition timer fires outside trading hours (e.g., server restarts late)?

## Output Format

### Status

Begin the report with a status line:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — The auction phase state machine, uncrossing algorithm, and phase-transition rules are complete, consistent, and algorithmically correct. Ready for implementation.

**APPROVED WITH CONDITIONS** — Minor gaps with clear resolutions that do not affect uncrossing correctness or phase-transition safety. Proceed once each condition is addressed. Immediately follow the status line with:

```
## Conditions
1. [File, rule/AC, scenario, recommended resolution]
```

**BLOCKED** — A required phase transition is undefined, the uncrossing algorithm has an unresolved tie-breaking gap, an order type has no documented eligibility in one or more phases, or a phase transition could silently discard orders. Design must be updated before implementation. Immediately follow the status line with:

```
## Blocking Issues
1. [File, rule/AC, why blocking, recommended fix]
```

An issue is **blocking** if: a phase transition is unreachable or has no documented trigger; the uncrossing algorithm produces an ambiguous result for a reachable input; an order type accepted during accumulation has no documented fate on transition; or a stop-order cascade triggered by the opening print has no defined sequencing.

An issue is a **condition** if: an edge case (e.g., empty auction book) is undocumented but has an obvious safe default; a configuration parameter lacks a documented default; or an optional notification is absent.

### Detail Sections

After the status (and Conditions / Blocking Issues if present), include:

**Well-Specified Areas** — phase rules, transitions, and uncrossing logic that are fully and unambiguously specified.

**Gaps / Ambiguities** — for each issue:
- Location (file and rule/AC number)
- The specific scenario unspecified or ambiguous
- Most likely intended behaviour
- Recommended clarification wording

**Algorithm Analysis** — assessment of the uncrossing algorithm against standard exchange practice (NYSE, Euronext, Nasdaq opening cross).

**Interaction Risks** — phase-stop interaction, pre-trade rule gaps, or indicative-price anomalies.
