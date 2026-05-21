# Dive: T2-5 — Market Data Subscription Completeness Gaps

**Date:** 2026-03-15
**Source:** 2026-03-14 synthesis report, T2-5
**Reviewers that flagged it:** marketdata (Conditions 4–7, Gaps 4–7), consistency (Condition 11)

---

## Five Distinct Gaps

T2-5 bundles five separate completeness issues. Four are documentation gaps with minimal implementation impact; one (subscription limits) requires a new rule and two config keys.

---

### Gap 1 — HALTED/SUSPENDED Instrument Subscription Behaviour Unspecified

**Where:** Feature 006 `requirements.md`, Rule D-04 and Edge Cases section.

**The scenario:** A FIX participant sends `MarketDataRequest (V)` for instrument AAPL. AAPL is currently HALTED (e.g., regulatory halt). The `DepthCache` for AAPL exists and contains the last-known book state; no new `BookChanged` events arrive while the halt persists.

**What the spec currently says:** D-04 describes subscription, unsubscribe, reconnect, and idempotency. It is silent on the trading state of the subscribed instrument. Rule D-13 says `TRADING_STATUS` is sourced from instrument state-change events; AC-MD-28 says a phase transition triggers a snapshot re-encode. But nothing says what to do at subscription time when the instrument is already halted.

**The implementation question:** Should a subscription to a halted instrument be:
- (a) Accepted, with the frozen `DepthCache` snapshot sent immediately (same as AC-MD-01)?
- (b) Rejected with `MarketDataRequestReject (Y)`?

Option (b) would be unusual and counterproductive. Participants must be able to watch books during halts for the halt-lift transition. A rejection would force clients to retry after the halt lifts, which they cannot do reliably without a separate trading-status feed.

The correct answer is (a), but it must be specified explicitly so that:
1. The `DepthCache` entry is not cleared on halt (it is a frozen snapshot, not an invalid state).
2. The snapshot sent on subscription includes `TRADING_STATUS=Halted` if `TRADING_STATUS` is in the configured field groups.
3. Implementers don't invent option (b) independently.

---

### Gap 2 — No Subscriber Notification on Phase Transitions When TRADING_STATUS Not Configured

**Where:** Feature 006 `requirements.md`, Edge Cases section.

**The scenario:** An operator configures `market.market-data.fields = [DEPTH]` (no `TRADING_STATUS`). Instrument AAPL transitions from CONTINUOUS to HALTED. The market-data thread receives a phase-change event.

**What the spec currently says:** AC-MD-29 states: "If no enabled field group requires a given event source (fill or phase-change), the corresponding event queue is not created." This means when `TRADING_STATUS` is absent from the field groups, the phase-change event queue does not exist and phase transitions do not trigger any snapshot activity.

**The gap:** This behavior is correct and intentional, but it is not documented as an explicit edge case. An operator who configures `fields=[DEPTH]` and does not read AC-MD-29 carefully would not know that their subscribers receive zero notification when an instrument halts.

**The operational risk:** A participant watching a DEPTH-only feed sees the book freeze after the last pre-halt cancel-on-disconnect sweeps complete, with no explicit indication that the instrument is halted. The orders disappear from the book (cancelled by CoD or halt sweep), but no `TRADING_STATUS` field explains why. This is not a bug — it is the logical consequence of the field group configuration — but it needs to be documented.

---

### Gap 3 — MarketDataRequestReject (35=Y) Absent from api-contracts.md Outbound Table

**Where:** `docs/system-design/system/api-contracts.md`, FIX Protocol Messages section.

**The scenario:** A subscriber sends `MarketDataRequest (V)` for symbol `UNKNOWN`. The system responds with `MarketDataRequestReject (35=Y)`. This is documented in AC-MD-03 and `Feature 006`, but the message type `Y` is absent from the outbound FIX Protocol Messages table in `api-contracts.md`.

**Why this matters:** `api-contracts.md` is the external API reference. Any client integration team building against this document needs to handle `35=Y`. The absence means:
1. Client implementations may not handle `MarketDataRequestReject` at all.
2. The key fields (MDReqID tag 262, MDReqRejReason tag 281) are undocumented.
3. The `MDReqRejReason` enumeration values are undocumented.

**Additionally:** The "Market Data Subscription" Protocol Interactions entry currently says:
> `Error: FIX BusinessMessageReject (MsgType=j) if not supported on this session type`

This is partially correct but incomplete. Two distinct error paths exist:
- Unknown symbol → `MarketDataRequestReject (35=Y)` with `MDReqRejReason=0 (Unknown Symbol)`
- MarketDataRequest received on port A (order-entry port) → `BusinessMessageReject (35=j)` with `BusinessRejectReason=3 (UnsupportedMessageType)`

These are different messages from different causes. The Protocol Interactions entry only documents the second path.

---

### Gap 4 — RFQ FIX Messages Absent from api-contracts.md FIX Protocol Messages Table

**Where:** `docs/system-design/system/api-contracts.md`, FIX Protocol Messages section.

**The scenario:** A participant implements an RFQ client integration by reading `api-contracts.md`. The inbound and outbound FIX message tables contain only CLOB order-entry and market-data messages. All six RFQ-specific FIX message types are absent:

**Inbound (currently absent):**
- `R | QuoteRequest` — initiates an RFQ session
- `S | Quote` — dealer submits a quote
- `AJ | QuoteResponse` — requester accepts/counters/passes a quote
- `Z | QuoteCancel` — cancels an outstanding quote or RFQ

**Outbound (currently absent):**
- `AI | QuoteStatusReport` — confirms or rejects a dealer's quote; reports trade execution to both parties
- `AG | QuoteRequestReject` — rejects a `QuoteRequest` that cannot be initiated

**Key RFQ fields that are undocumented in the Key FIX Fields table:**
- Tag 131: QuoteReqID (identifies the RFQ session)
- Tag 117: QuoteID (identifies a specific dealer quote)
- Tag 693: QuoteRespID (identifies a QuoteResponse)
- Tag 297: QuoteStatus (0=Accepted, 5=Rejected, used in QuoteStatusReport)
- Tag 300: QuoteRejectReason (used in QuoteStatusReport when status=5; 4=TooLateToEnter is key)
- Tag 537: QuoteType (1=Tradeable, 0=Indicative)

The RFQ Lifecycle, Quote Submission, and Quote Acceptance sections in the Protocol Interactions section partially cover the flow but reference these message types without them appearing in the tables.

---

### Gap 5 — No Subscription Count Limits

**Where:** Feature 006 `requirements.md`, Rule D-04, Configuration section.

**The scenario:** A single FIX session subscribes to all 500 configured instruments simultaneously, then subscribes again (duplicate requests idempotently handled). A second scenario: one `MarketDataRequest` message includes 200 symbols in a `NoRelatedSym` group.

**Why this matters:**
1. **Per-session subscription count:** Each subscription creates a `SubscriptionRegistry` entry. At 1000 subscribers × 500 instruments = 500,000 entries, the registry becomes a memory pressure concern. More importantly, fan-out cost on each snapshot scales with active subscriptions.
2. **Per-request symbol count:** A single `MarketDataRequest` with 500 `NoRelatedSym` entries creates 500 subscriptions in one message. This is a parsing/processing spike and a resource exhaustion vector.

**Current state:** Neither limit is specified. No reject path is defined for over-limit cases. The word "subscription" appears only in the context of individual subscribe/unsubscribe events.

---

## How Other Systems Handle This

### Gap 1 — HALTED Instrument Subscriptions

**CME MDP 3.0 (FIX/FAST market data):** Security Definition messages mark instruments that are Pre-Open, Halted, or Closed. Subscriptions to any instrument are always accepted regardless of trading state. The subscriber receives the current state snapshot immediately. Halt events are delivered as `SecurityStatus` (35=f) messages, which are separate from the order book feed. If a subscriber is already subscribed when a halt occurs, they receive the halt message automatically.

**NASDAQ ITCH 5.0 / NYSE XDP:** The feed is continuous and unconditional — all instruments are always in the feed. Trading Halt messages are delivered as dedicated message types. A new subscriber does not "subscribe" at all in these direct feeds; they receive the full feed from the moment they connect.

**Tradeweb / MarketAxess (dealer-to-client RFQ platforms):** Market data subscriptions for instruments in pre-trade halt are accepted. The subscriber receives the last known state. A status field indicates the instrument is not available for trading.

**Bloomberg B-PIPE:** Subscriptions to halted securities are accepted and return the last field values. The `TRADING_STATUS` field delivers `"HALT"` value. Bloomberg explicitly documents: "A subscription will always succeed; the field values reflect the current market state."

**Universal pattern:** Accept subscriptions for halted instruments. Return frozen state. Include trading status if in the configured field set. Never reject a subscription for a halted instrument — that creates a negative feedback loop where clients must track halt states before subscribing.

### Gap 2 — No Notification When TRADING_STATUS Not Configured

**Bloomberg / Refinitiv REDI:** Both systems document explicitly that each field subscription is independent. If you do not subscribe to `TRADING_STATUS`, you will not receive trading status updates. This is stated in the API reference as an explicit caveat: "Subscribers to price-only fields do not receive halt notifications."

**CME MDP 3.0:** Security status messages are delivered on a separate channel from the order book feed. An operator who does not subscribe to the security status channel receives no halt notifications. CME explicitly documents this in their MDP3 specification as a design choice requiring operators to subscribe to both channels for full state.

**LSE Millennium Exchange:** The trading status message is part of a separate `Security Status` message group. Venues that do not request this message group from the interface do not receive halt notifications.

**Pattern:** This behavior (silence when field not configured) is standard and correct. The only gap is documentation.

### Gap 3 — MarketDataRequestReject (35=Y)

**Every major exchange** documents `35=Y` in their FIX interface specification, including:
- CME Globex FIX: documents `MDReqID`, `MDReqRejReason` (0=Unknown Symbol, 1=Duplicate MDReqID, 4=Unsupported SubscriptionRequestType, 5=Unsupported MarketDepth, 8=Unsupported AggregatedBook), and `Text`
- ICE Trading Systems FIX: same field set; adds `MDReqRejReason=11 (InstrumentNotTradable)` for halted instruments (but this is ICE-specific; standard FIX uses `Text` to distinguish)
- NYSE Pillar FIX: `MDReqRejReason` values limited to 0, 1, and 5 in their implementation

**FIX 4.4 standard tag 281 `MDReqRejReason` enumeration:**
- 0 = Unknown Symbol
- 1 = Duplicate MDReqID
- 4 = Unsupported SubscriptionRequestType
- 5 = Unsupported MarketDepth
- 6 = Unsupported MDUpdateType
- 7 = Unsupported AggregatedBook
- 8 = Unsupported MDImplicitDelete
- 9 = Unsupported MDEntryType
- 10 = Unsupported TradingSessionID
- 11 = Unsupported Scope
- 12 = Unsupported OpenCloseSettleFlag
- 13 = Unsupported MDEntrySize
- 99 = Other

For this system, only `0 (Unknown Symbol)` is initially relevant, as the only documented reject case is AC-MD-03.

### Gap 4 — RFQ FIX Messages

**Bloomberg STP/EMSX (electronic execution FIX spec):** All FIX message types are listed in a single flat table at the start of the FIX interface reference — both inbound and outbound, for all features. RFQ-specific messages are in the same table as CLOB messages, with a "Session Type" column indicating which port each applies to.

**MarketAxess API Documentation:** RFQ messages (QuoteRequest, Quote, QuoteStatusReport, etc.) are listed in a dedicated "RFQ FIX Messages" section alongside a standard "Order Entry FIX Messages" section. Both sections share a common format.

**ICE FIX Interface:** All message types — order entry, market data, and RFQ — appear in one comprehensive message catalog, with each entry showing: MsgType, Name, Direction, applicable Session, and required fields.

**Pattern:** All major venues include all FIX message types in the primary API reference table — not just the "main" order-entry messages. RFQ messages are not treated as a second-class annex.

### Gap 5 — Subscription Count Limits

**NASDAQ OMX FIX Interface:** Maximum 100 symbols per `MarketDataRequest`. Reject with `MarketDataRequestReject (Y)`, `MDReqRejReason=99 (Other)`, `Text="Too many symbols in request"`. Maximum subscriptions per session: 500.

**ICE Trading Systems:** Maximum of 50 `NoRelatedSym` entries per `MarketDataRequest`. Per-session subscription limit: 200 instruments. Exceeding either produces `35=Y` with `MDReqRejReason=5`.

**CME MDP 3.0:** No per-message symbol limit (the feed uses channels, not per-symbol subscriptions). A subscriber cannot send a `MarketDataRequest` with >1 symbol per message (1:1 request-to-symbol model).

**LSE Millennium Exchange:** Unlimited symbols per `MarketDataRequest`; however, per-session active subscription count is bounded by system resources and documented as "contact exchange operations for limits." Not a defined protocol error.

**Bloomberg B-PIPE:** Rate limiting on subscription requests (max N subscriptions per second per session), but no hard cap on total subscriptions. Over-limit subscriptions are queued and processed asynchronously.

**Pattern:** Limits vary widely. The near-universal minimum is: (a) document the existence of a per-session limit, (b) define the reject message when the limit is exceeded, (c) make the limit configurable. An unconfigured limit (default = unlimited) is an acceptable v1 default, but the config key and reject path must be specified.

---

## Recommendations

### Gap 1 — HALTED Instrument Subscriptions

**Add a prose note to Rule D-04:** "Subscriptions to instruments in any trading state (including HALTED and SUSPENDED) are accepted. The subscriber receives the current `DepthCache` snapshot immediately per AC-MD-01. If `TRADING_STATUS` is in the configured field groups, the snapshot includes `SecurityTradingStatus (tag 326)` reflecting the halted state."

**Add an edge case:** "Subscription to a HALTED or SUSPENDED instrument: subscription accepted; current (frozen) DepthCache snapshot delivered immediately; no further snapshots until a book or phase-change event occurs."

No new ACs are needed — AC-MD-01 already covers this; the prose note removes the ambiguity.

### Gap 2 — TRADING_STATUS Not Configured

**Add an edge case:** "TRADING_STATUS not in configured field groups: phase-change events do not trigger snapshot re-encode; subscribers receive no notification of phase transitions via the market data feed. Operators requiring halt notifications must include `TRADING_STATUS` in `market.market-data.fields`. This is a consequence of AC-MD-29 (no phase-change queue created when not needed)."

No rule or AC changes needed — the behavior is already correct and documented via AC-MD-29. This is documentation only.

### Gap 3 — MarketDataRequestReject in api-contracts.md

Three changes:

1. **Add `Y | MarketDataRequestReject | Reject of a MarketDataRequest subscription` to the outbound FIX table** in `api-contracts.md`.

2. **Document key fields** for `MarketDataRequestReject`:
   - Tag 262: `MDReqID` — echo of the requesting `MDReqID`
   - Tag 281: `MDReqRejReason` — `0=Unknown Symbol`; `99=Other` (e.g. subscription limit exceeded)
   - Tag 58: `Text` — human-readable rejection reason

3. **Fix the Market Data Subscription Protocol Interactions error entry.** It currently says "Error: FIX BusinessMessageReject (MsgType=j) if not supported on this session type." This needs to be two entries:
   - `Error (unknown symbol):` `MarketDataRequestReject (35=Y)`, `MDReqRejReason=0`, `Text="Unknown symbol"`
   - `Error (wrong port):` `BusinessMessageReject (35=j)`, `BusinessRejectReason=3`, `Text="MarketDataRequest not supported on order entry port"`

### Gap 4 — RFQ FIX Messages in api-contracts.md

1. **Extend the Inbound FIX table** to include RFQ messages (with a note indicating they apply to the RFQ port only):
   - `R | QuoteRequest | Initiate an RFQ session (requester)`
   - `S | Quote | Submit a quote for an active RFQ (dealer)`
   - `AJ | QuoteResponse | Accept, counter, or pass a presented quote (requester)`
   - `Z | QuoteCancel | Cancel an outstanding quote or RFQ`

2. **Extend the Outbound FIX table** to include RFQ messages:
   - `AI | QuoteStatusReport | Quote submission confirmation/rejection; trade execution notification (RFQ port)`
   - `AG | QuoteRequestReject | Rejection of a QuoteRequest that cannot be initiated (RFQ port)`

3. **Add key RFQ fields to a new "RFQ Key FIX Fields" subsection:**
   - Tag 131: QuoteReqID
   - Tag 117: QuoteID
   - Tag 693: QuoteRespID
   - Tag 297: QuoteStatus (0=Accepted, 5=Rejected in QuoteStatusReport)
   - Tag 300: QuoteRejectReason (4=TooLateToEnter in QuoteStatusReport when status=5)
   - Tag 537: QuoteType (0=Indicative, 1=Tradeable)
   - Tag 115: OnBehalfOfCompID (used for anonymisation in multi-dealer RFQ)

### Gap 5 — Subscription Count Limits

**Add Rule D-20 to Feature 006 requirements.md:**

"If `market.market-data.max-subscriptions-per-session` is configured, the `SubscriptionRegistry` rejects a subscribe request that would cause the session's active subscription count to exceed this limit. Rejection: `MarketDataRequestReject (35=Y)`, `MDReqRejReason=99`, `Text="Subscription limit exceeded"`.

If `market.market-data.max-symbols-per-request` is configured, a `MarketDataRequest` with more `NoRelatedSym` entries than this limit is rejected. Rejection: `MarketDataRequestReject (35=Y)`, `MDReqRejReason=99`, `Text="Too many symbols in request"`.

Both limits are optional; unconfigured = no limit (default)."

**Add two config keys to Feature 006 Configuration table:**
- `market.market-data.max-subscriptions-per-session` | integer | (not configured) | Maximum concurrent subscriptions per session; absent = unlimited
- `market.market-data.max-symbols-per-request` | integer | (not configured) | Maximum symbols per MarketDataRequest; absent = unlimited

**Add two ACs:**
- AC-MD-50: Subscription request that would exceed `max-subscriptions-per-session` → MarketDataRequestReject (Y), MDReqRejReason=99, Text contains "Subscription limit"
- AC-MD-51: MarketDataRequest with more NoRelatedSym entries than `max-symbols-per-request` → MarketDataRequestReject (Y), MDReqRejReason=99

---

## Recommendation Summary

| Gap | Action | Files to change |
|-----|--------|----------------|
| Gap 1 — HALTED subscription | Add prose note to Rule D-04; add explicit edge case | `features/006-market-data/requirements.md` |
| Gap 2 — TRADING_STATUS not configured | Add explicit edge case | `features/006-market-data/requirements.md` |
| Gap 3 — MarketDataRequestReject absent | Add `Y` to outbound table; add key fields; fix Protocol Interactions error entry | `system/api-contracts.md` |
| Gap 4 — RFQ FIX messages absent | Add R, S, AJ, Z to inbound table; add AI, AG to outbound table; add RFQ key fields subsection | `system/api-contracts.md` |
| Gap 5 — No subscription limits | Add Rule D-20; add two config keys; add AC-MD-50, AC-MD-51 | `features/006-market-data/requirements.md` |

All changes are documentation/requirements only. No design decisions are open; the correct behavior is unambiguous in each case. None of the changes require modifications to other feature files.
