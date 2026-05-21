# Agent: FIX Standard Validator

## Purpose

Validate all FIX protocol usage in the design for correctness against the FIX 4.2 and FIX 4.4 standards. This covers two complementary domains:

1. **Protocol correctness** — message type codes (MsgType, tag 35), field tag numbers, field optionality, value enumerations, and version-specific availability.
2. **Session correctness** — session state management, message sequencing, error handling, heartbeat/timeout mechanics, orderId encoding, Cancel on Disconnect, and ExecutionReport sequencing for complex order flows.

Flag any message, tag, or value that is incorrect, misattributed to the wrong FIX version, or missing from the design. Flag any session-layer behaviour that could result in incorrect sequence numbers, lost messages, or broken order context.

## Documents to Read (in order)

### FIX Protocol References (read first)

1. `.ai/skills/fix-protocol/references/version-overview.md` — version differences, BeginString, ApplVerID, FIXT 1.1 vs FIX 4.4 session
2. `.ai/skills/fix-protocol/references/session-layer.md` — all session messages and fields (Logon, Logout, Heartbeat, TestRequest, ResendRequest, SequenceReset, Reject, BusinessMessageReject)
3. `.ai/skills/fix-protocol/references/order-management.md` — order messages, ExecutionReport, valid ExecType/OrdStatus combinations
4. `.ai/skills/fix-protocol/references/rfq-quotes.md` — all RFQ and quote messages
5. `.ai/skills/fix-protocol/references/enumerations.md` — all field value enumerations with version notes, SessionRejectReason, BusinessRejectReason
6. `.ai/references/state-machines/order-lifecycle.md` — complete order state machine, ClOrdID uniqueness rules, PendingNew/PendingCancel/PendingReplace rules

### Design Documents

7. `docs/system-design/system/api-contracts.md` — FIX message tables, wire format, TextCodec
8. `docs/system-design/system/domain-model.md` — order types, states, FIX mappings
9. `docs/system-design/features/005-fix-session/requirements.md` — FIX 4.2 session management rules
10. `docs/system-design/features/002-order-lifecycle/requirements.md` — OrdStatus, ExecType, OrdRejReason mappings
11. `docs/system-design/features/001-clob-matching-engine/requirements.md` — fill event details (fields on fill reports)
12. `docs/system-design/features/003-ioc-fok-orders/requirements.md` — IOC/FOK execution report sequences
13. `docs/system-design/features/011-rfq-engine/requirements.md` — FIX 4.4 RFQ messages and states
14. `docs/system-design/features/011-rfq-engine/design.md` — RFQ command/event flow and FIX 4.4 message list
15. `docs/system-design/features/008-cancel-on-disconnect/requirements.md` — CoD rules
16. `docs/system-design/features/017-drop-copy/requirements.md` — Drop Copy / TradeCaptureReport delivery rules
17. `docs/system-design/features/017-drop-copy/design.md` — Drop Copy session wiring and fan-out design
18. `docs/system-design/system/decisions/008-session-layer-design.md` — QuickFIX/J session design, orderId encoding
19. `docs/system-design/system/decisions/009-rfq-design.md` — FIX 4.4 dedicated port decision
20. `docs/tech-design/reference/framework-patterns.md` — QuickFIX/J patterns, Spring Boot wiring

## Reference: FIX 4.2 Messages Used

| MsgType | Name | In Scope |
|---------|------|----------|
| 35=D | NewOrderSingle | Order entry |
| 35=F | OrderCancelRequest | Cancel |
| 35=G | OrderCancelReplaceRequest | Cancel/replace |
| 35=8 | ExecutionReport | All order events |
| 35=9 | OrderCancelReject | Cancel/replace reject |
| 35=0 | Heartbeat | Session |
| 35=1 | TestRequest | Session |
| 35=2 | ResendRequest | Session |
| 35=3 | Reject | Session |
| 35=4 | SequenceReset | Session |
| 35=5 | Logout | Session |
| 35=A | Logon | Session |

## Reference: FIX 4.4 Messages Used (RFQ port)

| MsgType | Name | In Scope |
|---------|------|----------|
| 35=R | QuoteRequest | Requester initiates RFQ |
| 35=S | Quote | Dealer submits/updates quote; QuoteStatus=11 for PASS |
| 35=Z | QuoteCancel | Dealer withdraws quote |
| 35=AI | QuoteStatusReport | Engine acknowledges quote (and all other RFQ state notifications) |
| 35=AI | QuoteStatusReport | State notifications to requester and dealers |
| 35=AJ | QuoteResponse | Requester accepts, counters, passes, or covers |
| 35=AG | QuoteRequestReject | Engine rejects a QuoteRequest |
| 35=8 | ExecutionReport | Trade report to requester and winning dealer |

## Review Checklist

### Part A: Protocol Correctness

#### A1. MsgType Values

- [ ] Verify all `35=X` values used in the design match the correct FIX version.
- [ ] Confirm none of the FIX 4.4 message types (35=AI, 35=AJ, 35=AG, 35=Z, 35=b) are referenced as FIX 4.2 messages.
- [ ] Check that `35=R` (QuoteRequest) is listed as FIX 4.2 unavailable and FIX 4.4 only.
- [ ] Verify `35=b` is lower-case 'b' (MassQuoteAcknowledgement), not upper-case 'B' (News). Note: individual quote acknowledgement uses `QuoteStatusReport (35=AI)`, not `35=b`.
- [ ] Verify `35=Z` is QuoteCancel in FIX 4.4 (it is AllocationInstruction in some versions — confirm the version mapping is correct).

#### A2. ExecutionReport Fields (tag 35=8)

Key fields that must be verified for correct tag numbers and allowed values:

| Field | Tag | FIX 4.2 Values |
|-------|-----|----------------|
| ExecType | 150 | 0=New, 1=PartialFill, 2=Fill, 4=Cancelled, 5=Replaced, 8=Rejected |
| OrdStatus | 39 | 0=New, 1=PartialFill, 2=Filled, 4=Cancelled, 5=Replaced, 8=Rejected |
| OrdRejReason | 103 | 0=Broker/exchange, 1=Unknown symbol, 3=OrderExceedsLimit, 5=Unknown Order, 99=Other |
| CxlRejReason | 102 | 0=TooLate, 1=UnknownOrder, 2=BrokerOption, 3=PendingCancelOrReplace |
| OrdType | 40 | 1=Market, 2=Limit, 3=Stop, 4=StopLimit |
| TimeInForce | 59 | 0=Day, 1=GTC, 3=IOC, 4=FOK |
| ExecTransType | 20 | 0=New (required in FIX 4.2; removed in FIX 4.4) |

- [ ] Does every `ExecutionReport` definition in the design include `ExecTransType=0` (tag 20)? This field is **required** in FIX 4.2 but removed in 4.4.
- [ ] Are all `OrdRejReason` codes used in the design valid FIX 4.2 values?
- [ ] Does the design use `ExecType=6` (PendingCancel) for asynchronous cancel workflows? If so, is it needed?
- [ ] Are `LeavesQty` (tag 151) and `CumQty` (tag 14) present on every ExecutionReport?
- [ ] Is `LastPx` (tag 31) and `LastQty` (tag 32) included on fill reports? (These are required for `ExecType=1/2`.)

#### A3. NewOrderSingle Fields (tag 35=D)

- [ ] Is `ClOrdID` (tag 11) validated as the client-assigned order identifier?
- [ ] Is `OrdType` (tag 40) required on NOS?
- [ ] Is `Side` (tag 54) values 1=Buy and 2=Sell verified?
- [ ] Is `Price` (tag 44) required for Limit and StopLimit orders?
- [ ] Is `StopPx` (tag 99) required for Stop and StopLimit orders?
- [ ] Is `TransactTime` (tag 60) present and validated for future skew (pre-trade rule T-2)?
- [ ] Is `Account` (tag 1) included for SMP detection?

#### A4. QuoteRequest Fields (FIX 4.4, tag 35=R)

- [ ] Is `QuoteReqID` (tag 131) the RFQ session identifier?
- [ ] Is `Symbol` (tag 55) or `SecurityID` (tag 48) used for instrument identification?
- [ ] Is `Side` (tag 54) used for directional RFQs, or is it optional (two-sided)?
- [ ] Is `OrderQty` (tag 38) used for the notional size?
- [ ] Is `ExpireTime` (tag 126) used for requester-specified window close?
- [ ] Is `QuoteRequestType` (tag 303) used? Value 1=Manual, 2=Automatic.

#### A5. Quote Fields (FIX 4.4, tag 35=S)

- [ ] Is `QuoteID` (tag 117) the dealer-assigned quote identifier?
- [ ] Is `QuoteReqID` (tag 131) present to correlate to the RFQ session?
- [ ] Is `QuoteType` (tag 537) used? Values: 0=Indicative, 1=Tradeable, 2=RestrictedTradeable.
- [ ] Is `QuoteStatus` (tag 297) used for PASS? Value 11=Pass per FIX 4.4 — confirm it is used (not 9=QuoteNotFound).
- [ ] Is `ValidUntilTime` (tag 62) used for per-quote expiry?
- [ ] Are `BidPx`/`OfferPx` (tags 132/133) or `Price` (tag 44) used for quote pricing?

#### A6. QuoteResponse Fields (FIX 4.4, tag 35=AJ)

- [ ] Is `QuoteRespID` (tag 693) the response identifier?
- [ ] Is `QuoteRespType` (tag 694) used? Values: 1=Hit/Lift, 2=Counter, 4=Cover, 5=DoneAway, 6=Pass.

  > **Note**: The design uses `QuoteRespType=6` for Requester PASS and `QuoteRespType=4` for COVER. Verify:
  > - 4=Cover (requester designates backup, no trade)
  > - 5=DoneAway (requester executed elsewhere)
  > - 6=Pass (requester passes entirely)

- [ ] Is `QuoteID` (tag 117) present to identify which quote is being responded to?
- [ ] Is `Price` (tag 44) used for counter-quote pricing?

#### A7. QuoteStatusReport Fields (FIX 4.4, tag 35=AI)

- [ ] Is `QuoteID` (tag 117) present?
- [ ] Is `QuoteStatus` (tag 297) used to convey state? Key values:
  - 0=Accepted, 7=Expired, 11=Pass, 16=Active, 17=Canceled
- [ ] Does the design use `QuoteStatus=7` (LostSale) for DONE_AWAY notifications to non-selected dealers, or `QuoteRespType=5`? (These serve different purposes — confirm the correct FIX field is used.)

#### A8. QuoteRequestReject Fields (FIX 4.4, tag 35=AG)

- [ ] Is `QuoteReqID` (tag 131) echoed back?
- [ ] Is `QuoteRequestRejectReason` (tag 658) used? Values: 1=UnknownSymbol, 2=Exchange, 3=QuoteRequestExceedsLimit, 4=TooLateToEnter, 5=InvalidPrice, 99=Other.

#### A9. Version Segregation

- [ ] Are there any FIX 4.4 tag numbers or message types referenced in the FIX 4.2 order entry path?
- [ ] Are there any FIX 4.2-only fields (e.g., `ExecTransType` tag 20) referenced in the FIX 4.4 RFQ path?
- [ ] Is the port separation (FIX 4.2 order entry port, FIX 4.4 RFQ port) documented consistently across all relevant files?

### Part B: Session Correctness

#### B1. Session Lifecycle

- [ ] Is the `Logon` (35=A) → `Logout` (35=5) sequence fully specified?
- [ ] Is `ResetSeqNumFlag=Y` (tag 141) handled in `Logon`? (Triggers sequence number and ClOrdID registry reset per pre-trade rule D-1)
- [ ] Is the `TestRequest` (35=1) / `Heartbeat` (35=0) exchange for liveness detection documented?
- [ ] What happens if a `Heartbeat` is not received within the configured `HeartBtInt` (tag 108)? Is a `TestRequest` sent? How many missed heartbeats before disconnect?
- [ ] Is the `Reject` (35=3) message used for invalid messages (malformed FIX, unknown MsgType)? What `SessionRejectReason` (tag 373) values are used?
- [ ] Does the `Logon` (35=A) handler document the `ResetSeqNumFlag` (tag 141) behaviour for the ClOrdID registry reset (pre-trade rule D-1)?
- [ ] Is `HeartBtInt` (tag 108) in `Logon` documented?
- [ ] Is the `TestRequest` (35=1) / `Heartbeat` (35=0) exchange for liveness monitoring documented?

#### B2. Message Sequencing

- [ ] Is the `ResendRequest` (35=2) / `SequenceReset` (35=4) gap-fill mechanism documented?
- [ ] When a message is replayed (due to a `ResendRequest`), are duplicate-detection checks (D-1) skipped for replayed messages?
- [ ] Is the `PossDupFlag` (tag 43) handled on incoming messages?
- [ ] When the server sends a `ResendRequest` for a gap in incoming sequence numbers, what is the timeout before declaring the gap unresolvable and forcing a disconnect?

#### B3. Order Context Store

- [ ] The `OrderContextStore` holds session context keyed by orderId. The orderId encodes sessionId in the upper 16 bits. Verify:
  - Maximum 65,535 sessions supported (16-bit sessionId)
  - Maximum orderId space per session (48-bit order counter)
  - Is there a check for orderId overflow?
- [ ] When a session disconnects and reconnects with a new sessionId, are old orderId entries from the previous session cleaned up? What triggers the cleanup?
- [ ] For `OrderCancelReplaceRequest`: the new order gets a new ClOrdID but the same sessionId. Is the context updated atomically?
- [ ] Is `OrderContextStore` accessed only from the session layer thread, or is it accessed from the matching layer callback thread? If cross-thread, is there a documented synchronization mechanism?

#### B4. Cancel on Disconnect

- [ ] When a FIX session disconnects, are all resting orders for that session identified and cancelled? How are they identified (by sessionId embedded in orderId, or by a separate session→orderList index)?
- [ ] Is Cancel on Disconnect applied to stops resting in the stop list, or only to orders in the CLOB?
- [ ] If Cancel on Disconnect is in progress and the client reconnects, are the cancellations still applied or halted?
- [ ] Does Cancel on Disconnect produce `ExecutionReport` messages with `ExecType=Cancelled`? Are they sent to the newly reconnected session or dropped?

#### B5. FIX 4.2 vs FIX 4.4 Session Separation

- [ ] Is it documented that the two QuickFIX/J `Acceptor` instances share no session state?
- [ ] Can a client connect to the FIX 4.4 port and send `NewOrderSingle` (35=D) messages? What is the rejection response?
- [ ] Can a client connect to the FIX 4.2 port and send `QuoteRequest` (35=R) messages? What is the rejection response?
- [ ] Are the heartbeat intervals (`HeartBtInt`) for the two sessions independently configurable?

#### B6. ExecutionReport Sequencing for Complex Order Flows

- [ ] For a multi-fill sweep (e.g., IOC fills 3 resting orders), what is the exact `ExecType` / `OrdStatus` sequence? Confirm: `New → PartialFill (×2) → Fill` for 3 complete fills.
- [ ] For a stop order that triggers and then fills: `New (accepted) → New (re-entry) → Fill`. Is the re-entry `New` report sent via the same FIX session as the original acceptance?
- [ ] For cancel/replace: `PendingReplace → Replaced` vs `PendingReplace → CancelReject`. Is `PendingReplace` state used (FIX 4.2 `OrdStatus=6`)?
- [ ] For cancel: is `PendingCancel` (OrdStatus=4 pending, via ExecType=6) used, or does the session go directly to `Cancelled`?

#### B6b. Drop Copy (Feature 017)

- [ ] Is the Drop Copy session a standard FIX session (QuickFIX/J Acceptor) on a separate port, or a non-standard connection?
- [ ] Which message type carries the drop copy? Verify `TradeCaptureReport` (35=AE) tag number and required fields: `TradeReportID` (tag 571), `ExecType` (tag 150), `LastPx` (tag 31), `LastQty` (tag 32), `Side` (tag 54), `TransactTime` (tag 60).
- [ ] Is `TradeCaptureReport` available in FIX 4.2, or is a FIX 4.4 session required for drop-copy sessions? (35=AE was introduced in FIX 4.3 — confirm version assignment.)
- [ ] Does the drop copy include all ExecutionReports, or only fills (`ExecType=1/2`)? Which events are excluded?
- [ ] Is the Drop Copy fan-out on the critical path (blocking) or off-path (async queue)? Document the backpressure strategy if async.
- [ ] If a drop-copy session is disconnected and reconnects, does it receive a replay of missed execution reports? Via ResendRequest or a separate snapshot mechanism?
- [ ] Is there a maximum number of simultaneous Drop Copy sessions?
- [ ] Are Drop Copy sessions subject to the same rate limits (R-1, R-2) as order entry sessions, or are they receive-only with no inbound message rate concern?

#### B7. Error Handling

- [ ] What is the `OrdRejReason` sent for each pre-trade validation failure? Is there a complete mapping from each rule (P-1, Q-1, I-1, etc.) to an `OrdRejReason` code?
- [ ] For `Business Message Reject` (35=j): when is this used vs `ExecutionReport` with `ExecType=Rejected`?
- [ ] Is there a documented response to `NewOrderSingle` for an unknown `OrdType` (e.g., `OrdType=9` which does not exist)?
- [ ] What happens if the matching engine returns an error (e.g., `RfqEvent(QUOTE_REJECTED)`) — is this translated to a FIX rejection, or does the session layer crash?

## Output Format

### Status

Begin the report with a status line:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — All FIX protocol references and session behaviours are correct and complete. Ready for implementation.

**APPROVED WITH CONDITIONS** — Minor issues with clear corrections that do not affect wire-level behaviour or session connectivity. Proceed once each condition is addressed. Immediately follow the status line with:

```
## Conditions
1. [File, section, issue, recommended fix]
```

**BLOCKED** — One or more errors would cause wire-level failure or session breakage. Design must be corrected before implementation. Immediately follow the status line with:

```
## Blocking Issues
1. [File, section, issue, correct value per FIX standard, why blocking]
```

An issue is **blocking** if: a MsgType code or tag number is wrong (counterparties would reject the message); a required field on an ExecutionReport or session message is absent; a FIX 4.4 message is referenced as FIX 4.2; a session lifecycle state has no defined transition; the orderId encoding could produce collisions or overflow without a documented guard; the sequence-number gap-fill mechanism is absent or incorrect; or Cancel on Disconnect could silently fail to cancel orders.

An issue is a **condition** if: a field is present but with a suboptimal default value; an optional field that is best-practice to include is absent; a naming inconsistency exists that does not affect wire format; an optional session field is undocumented but not required for correctness; a sequencing path is underspecified but has a clear standard FIX behaviour; or a configuration parameter lacks a documented default.

### Detail Sections

After the status (and Conditions / Blocking Issues if present), include:

**Part A: Protocol Correctness**

- **Correct References** — FIX message types and tags confirmed accurate.
- **Errors Found** — for each error: file and section, the incorrect value used, the correct value per FIX standard, the FIX version and tag number authority.
- **Missing Fields** — required FIX fields absent from the design's message definitions.
- **Version Misattributions** — any message or tag incorrectly assigned to the wrong FIX version.

**Part B: Session Correctness**

- **Correctly Specified** — session behaviours that are complete and correct.
- **Gaps Found** — with file, section, the gap, and recommended addition.
- **Sequencing Risks** — scenarios where the specified message sequence could confuse a well-behaved FIX client.
