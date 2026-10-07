# ADR 038 — Refused cancel and cancel/replace requests on the matching event

**Status:** Accepted (2026-10-07) — implemented by T-0219 (#219).

## Context

A participant's cancel or cancel/replace request passes through the session layer to the
matching engine. Until T-0219 the engine had no way to say "I did not apply this request":

- A request for an order it no longer held (filled, cancelled or expired while the request was
  in flight) was **ignored**. No event was emitted, so the participant got no reply, the order
  kept the request's `ClOrdID`, and a pending-replace flag could stay set.
- A cancel refused during an auction's cancel freeze was reported with the same event as a
  rejected new order (`REJECTED`). The session sent an execution report saying the order was
  rejected and released its exposure, although the order was still resting.
- A cancel/replace was never refused at all: an order-type change or a quantity at or below
  the filled quantity was applied, and a replace was admitted in states that gate new orders.

The `MatchingEvent` carried nothing to tell a refused request from a rejected new order, and no
reason.

## Decision

1. **A refusal marker on the event (user decision).** `MatchingEvent` gains two fields:
   `refusedCommandType` (0, or the command type of the refused cancel or cancel/replace) and
   `refusalReason` (a `RefusalReason` value). A refusal is an event with `execType = REJECTED`
   and a non-zero refused command type. It means: the request was not applied and **nothing
   about the order changed**.
   - *Rejected alternatives:* new exec types (every consumer of exec type would need the new
     values, and the reason still needs a field); inferring the refusal in the session from the
     order's flags and the event's `ClOrdID` (the flags are cleared by unrelated events, and a
     rejected new order can carry them).
2. **Layout.** The two fields occupy the two bytes that were padding after `eventSeqNo` in the
   SBE message, so the block length is unchanged; the schema version goes from 3 to 4. In the
   event log they are two trailing bytes after the fill id. A record written before this change
   reads as "not a refusal" in both.
3. **Checks in the session and in matching (user decision).** The session rejects at once what
   it can judge (order-type change, quantity not above the filled quantity, order already
   cancelled, expired or rejected, a request already pending), with the request in hand to
   echo. Matching refuses, **before any change to the book**, what only it can judge (the order
   is no longer open, an auction freeze or uncrossing, the price-level limit) and repeats the
   session's checks as a backstop.
4. **Rollback in the session.** Accepting a request changes the order's context before the
   request is forwarded (its `ClOrdID`, peg and `ExecInst` values, the exposure the
   replacement's pre-trade check added). The context records that as a pending request. On a
   refusal the session puts all of it back and answers the participant with an
   `OrderCancelReject`; the same rollback serves a request that could not be queued.
5. **Venue-generated cancels.** A refused mass-cancel, cancel-on-disconnect or
   cancel-if-not-best cancel has no pending request. Nothing is sent for the order, and the
   mass-cancel and cancel-all bookkeeping is completed as for a confirmed cancel so neither
   waits for a confirmation that will not come.
6. **Cancel/replace state gating is one venue-wide setting (user decision).**
   `market.matching.cancel-replace-state-gating` (default `true`): a cancel/replace is refused
   wherever a new order is (halted, suspended, uncrossing, the auction freeze windows). `false`
   admits a replace in every state. It is not per instrument.

## Consequences

- Every cancel and cancel/replace a participant sends is answered: with its confirmation, or
  with an `OrderCancelReject` whose reason and text name the cause (`api-contracts.md`,
  "OrderCancelReject content").
- **Consumers of `REJECTED` must check the marker.** Updated in this change: the session's
  execution-report path (a refusal never produces an execution report), `ExposureReleaseHandler`
  (a refusal releases nothing), and the event feed's trade-stats projection (a refusal is not
  the end of an order and not a trade record).
- **Compatibility.** Old records decode as before. A reader built before this change ignores
  the two bytes (padding in SBE, unread trailing bytes in the event log) and would treat a
  refusal as a rejected order; every process of a venue must therefore run the same build, as
  ADR-036 already requires for dialect plugins.
- **Threading.** The rollback runs on the outbound event thread, so
  `OrderContextStore.updateClOrdId` and the restore are synchronized. Both are on the cancel
  and cancel/replace paths only.
- **Behaviour changes a participant can see:** a cancel/replace that changes the order type,
  or leaves no quantity above the filled quantity, is now rejected (it was confirmed); a
  request against a cancelled or expired order is rejected as too late (it got no reply); a
  cancel in an auction freeze is answered with an `OrderCancelReject` (it was an execution
  report with `ExecType=Rejected`); a cancel/replace while an instrument is halted is refused
  by default.

## Related

- F-002 (order lifecycle) Rule 7; F-035 (auction freeze) AC-034…036; F-001 AC-CLOB-26.
- T-0214 (#214): the content of the `OrderCancelReject`.
- ADR-005 / ADR-010: the event log the marker is written to.
