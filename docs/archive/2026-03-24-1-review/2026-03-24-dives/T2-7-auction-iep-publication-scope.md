# T2-7 Dive: Auction IEP Publication Not Confirmed In or Out of Scope

**Review date:** 2026-03-24
**Tag:** T2-7
**Reviewers:** Auction (condition 1, gap 1), Market Data (gap 3)
**Tier:** 2 — Resolve Before Feature Complete

## Issue Summary

Neither Feature 016 (Market Phases and Auctions) nor Feature 006 (Market Data) states whether Indicative Equilibrium Price (IEP) publication during auction accumulation phases is in scope for v1. The design is silent. For any implementor or client integrating against the auction workflow, this silence is ambiguous: they cannot determine whether to expect indicative prices on the market data feed during PRE_OPEN, INTRADAY_AUCTION collection, or PRE_CLOSE phases.

---

## Detailed Explanation

### What IEP Is

An Indicative Equilibrium Price (also called "indicative uncrossing price," "indicative matching price," or "IMP") is a real-time estimate, published during the order accumulation phase of an auction, of where the auction price would clear *right now* if uncrossing were to occur immediately. It is derived by running the auction's crossing algorithm (e.g., MAX_VOLUME) on the current book state and reporting the resulting price and volume as a market data event — but *not* executing any fills. Participants use IEP to adjust their orders before the window closes.

IEP is distinct from the final auction price (published after uncrossing). It is:
- Recomputed after every book change during the accumulation phase
- Published to market data subscribers in real time
- Non-binding — it changes as new orders arrive or are cancelled
- Not a fill event and does not affect `LastTradePriceCache`

### What the current design specifies

Feature 016 describes auction price publication in exactly one place: after uncrossing completes.

- Rule PH-3 step 7: "The auction price is published as a trade print to the market data feed and updates `LastTradePriceCache`."
- Rule PH-5 (INTRADAY_AUCTION uncrossing phase): "The auction price updates `LastTradePriceCache` and triggers eligible stop orders."
- Rule PH-7 (CLOSING_AUCTION): "The auction price is recorded as the official closing price… published to market data as `MDEntryType=5`."

These are all post-uncrossing events. There is no mention of IEP anywhere in Feature 016 or Feature 006. The accumulation phases (PRE_OPEN, INTRADAY_AUCTION collection, PRE_CLOSE) have no market data specification beyond the standard BookChanged (depth snapshot) publication.

### Why the silence is ambiguous

A reader of the design cannot tell whether:

1. IEP publication was **considered and deferred** — the designers evaluated it, decided it was a v2 feature, but forgot to write that down.
2. IEP publication was **never considered** — nobody thought about it, leaving a genuine specification gap.
3. IEP publication is **implicitly in scope** but no one has written the specification yet.

For implementors this matters:
- If IEP is in scope: they need to implement a polling loop that re-runs `AuctionStrategy` on each book change during the accumulation phase and publishes a `MarketDataSnapshotFullRefresh` (or new message type) with the indicative price and volume.
- If IEP is out of scope: the market data feed is simply silent about the expected clearing price during accumulation, and subscribers see only standard depth snapshots (bids/asks) with no cross-price indication.

For market data subscribers:
- Buy-side clients connecting during PRE_OPEN before an opening auction will want to know "where is this going to open?" without IEP, they must infer from the book themselves.
- This is operationally fine for many venues — but the design must say so explicitly.

---

## How Similar Systems Handle It

### LSE (London Stock Exchange)
The LSE publishes indicative equilibrium price and volume during the auction call period via a dedicated `MDEntryType=J (Imbalance)` entry in the snapshot. Updates are published after each book change. This is a hard expectation of UK equity market participants.

### Euronext
Euronext publishes the indicative matching price and volume in real time throughout the fixing session via `MarketDataIncrementalRefresh` entries with `MDEntryType=4 (Opening)`. Suppressing IEP on Euronext would violate participant connectivity expectations.

### NASDAQ Opening Cross / Closing Cross
NASDAQ publishes the Indicative Matching Price (IMP) throughout the pre-market accumulation period. This is broadcast as a separate message type (NASDAQ ITCH 5.0 `NOII — Net Order Imbalance Indicator`). Market makers rely on IMP for hedging pre-execution risk.

### CME Globex (GLOB phase)
CME publishes an indicative opening price during the Globex pre-opening phase, updated in real time as orders arrive.

### Bloomberg MTF / TSOX auctions
Bloomberg publishes indicative prices during auction collection. Dealers adjust quotes based on the indicative price before the auction closes.

### Venues that do NOT publish IEP
Some fixed-income and smaller equity venues operate "dark" auctions where no IEP is published, to prevent gaming. In these designs the silence is intentional policy and is explicitly documented.

### Key observation
The universal industry pattern is: **if IEP is omitted, it must be explicitly documented as a design choice** — because its absence is unexpected and will be noticed by any buy-side or sell-side system integrating with the auction feed.

---

## Why IEP Is Out of Scope for v1

IEP publication is architecturally non-trivial:

1. **Per-book-change recomputation:** `AuctionStrategy` must be invoked on every `BookChanged` event during the accumulation phase, not just at uncross time. The MAX_VOLUME strategy iterates over the entire price ladder — this is acceptable at uncross but potentially expensive at every order submission during a busy accumulation phase.

2. **New message type or field encoding:** IEP does not fit cleanly into the existing `MarketDataSnapshotFullRefresh` (35=W) depth snapshot. A dedicated `MDEntryType` (e.g., `4 = Opening` or `J = Imbalance`) and associated indicative volume field must be added to the wire format contract in `api-contracts.md`.

3. **Notification boundary:** the matching thread must emit an IEP-specific event after each book change during accumulation. The market data broadcaster must handle a new event type. The `DepthCache` must be extended or a separate IEP cache maintained.

4. **State machine guard:** IEP emission must be gated by the current TradingState — only emitted in PRE_OPEN, INTRADAY_AUCTION_COLLECTION, and PRE_CLOSE. A guard must prevent IEP emission in CONTINUOUS or other non-auction states.

None of these components exist in the current design. Adding them would require changes to Feature 001 (matching events), Feature 006 (market data rules), `api-contracts.md` (wire format), and Feature 016 (state machine gating). This scope is appropriate for v2.

---

## Recommendation

### Change required: single explicit statement in Feature 016

Add the following statement at the end of the auction rules section (after Rule CB-2, before Rule PH-11 or the Acceptance Criteria):

> **IEP publication is not in scope for v1.** During the order accumulation phases (PRE_OPEN, INTRADAY_AUCTION collection, PRE_CLOSE), no Indicative Equilibrium Price is published to the market data feed. Subscribers see only the standard depth snapshot (bid/ask levels) reflecting current book state. The expected auction clearing price is not broadcast until uncrossing completes and the final auction price is published per Rule PH-3 step 7 / Rule PH-5 / Rule PH-7. IEP publication (per-book-change indicative price recomputation and broadcast) is a v2 consideration requiring changes to the matching event schema, market data wire format, and AuctionStrategy invocation contract.

### Optional: corresponding note in Feature 006

Add a brief cross-reference note to Feature 006's market data publication rules:

> **Auction accumulation phases:** No Indicative Equilibrium Price (IEP) is published during PRE_OPEN, INTRADAY_AUCTION collection, or PRE_CLOSE phases. See Feature 016 for the explicit scope statement.

### No functional changes required

This is a pure documentation gap. No rules, wire formats, or acceptance criteria need to change for v1. The statement simply makes the implicit explicit.

---

## Summary of Recommended Changes

| Document | Location | Change |
|----------|----------|--------|
| `features/016-market-phases-auctions/requirements.md` | After Rule CB-2, before Acceptance Criteria | Add IEP out-of-scope statement |
| `features/006-market-data/requirements.md` | Auction-related section (after Rule D-08 or in a limitations section) | Add cross-reference note pointing to Feature 016 scope statement |
