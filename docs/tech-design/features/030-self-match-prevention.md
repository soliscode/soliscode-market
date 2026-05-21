# Tech Design — Feature 030: Self-Match Prevention

> Source: docs/system-design/features/030-self-match-prevention/requirements.md,
> docs/tech-design/reference/java-conventions.md

## Summary

SMP is implemented entirely inside `market-matching/ClobMatchingEngine`
(detection + resolution) and `market-matching/OrderManager` (state
release). The session layer participates only by populating
`MatchingCommand.accountId` (from FIX tag 1 via `AccountRegistry`) and
`MatchingCommand.firmId` (from `SenderCompID` via `ParticipantRegistry`).

The mode (`SelfMatchPrevention`) and key (`SelfMatchPreventionKey`) are
constructor-injected into `ClobMatchingEngine` from
`MatchingConfiguration` at startup. They are immutable for the lifetime
of the engine; runtime change is out of scope for v1.

## Affected modules

| Module | Class | Role |
|--------|-------|------|
| `market-api` | `MatchingCommand`, `OrderEntry` (resting view) | carry `accountId`, `firmId` |
| `market-matching` | `SelfMatchPrevention` (enum), `SelfMatchPreventionKey` (enum) | configuration types |
| `market-matching` | `ClobMatchingEngine.isSmpBlocked` | detection |
| `market-matching` | `ClobMatchingEngine.sweepOppositeBook` | resolution loop and aggressor termination |
| `market-matching` | `ClobMatchingEngine.processLimitOrder` / `processMarketOrder` / `processFokOrder` | emit aggressor cancel after sweep when `aggressorCancelledBySmp` is set |
| `market-matching` | `ClobMatchingEngine.computeFillableQty` | FOK dry-run skips SMP-blocked liquidity |
| `market-matching` | `OrderManager.mergeAndUpdateState` | release aggressor and passive `OrderState`s on `Cancelled` events emitted by SMP |
| `market-app` | `MatchingConfiguration.resolveSelfMatchPrevention` | YAML→enum mapping |

## Acceptance Criteria Mapping

| AC ID | Criterion | Implementation Point |
|-------|-----------|----------------------|
| AC-SMP-01 | `CANCEL_BOTH` cancels both sides | `sweepOppositeBook` SMP branch + `processLimitOrder.aggressorCancelledBySmp` emission; `OrderManager.mergeAndUpdateState` releases both states |
| AC-SMP-02 | `CANCEL_RESTING` cancels resting only; aggressor advances | `sweepOppositeBook` SMP branch — `iter.remove()` then `continue` (no `breakOuter`) |
| AC-SMP-03 | `CANCEL_AGGRESSIVE` cancels aggressor; resting untouched | `sweepOppositeBook` SMP branch — sets `aggressorCancelledBySmp=true` and `breakOuter=true` without removing the resting entry |
| AC-SMP-04 | `OrderState`s released for both | `OrderManager.mergeAndUpdateState` (main branch + passive branch CANCELLED handler) |
| AC-SMP-05 | ACCOUNT key — different accounts pass through | `ClobMatchingEngine.isSmpBlocked` — `aggressiveKey != restingKey` returns false |
| AC-SMP-06 | FIRM key blocks across accounts in same firm | `isSmpBlocked` — `smpKey == FIRM` selects `firmId` for both sides |
| AC-SMP-07 | Third-party resting liquidity unaffected | `sweepOppositeBook` continues iteration when SMP `continue`s past a blocked entry; only `CANCEL_AGGRESSIVE`/`CANCEL_BOTH` terminate the sweep |
| AC-SMP-08 | Aggressor partial fills preserved when SMP fires mid-sweep | `processLimitOrder` emits `Cancelled(leavesQty=remaining)` after sweep return — `remaining` is post-fill |
| AC-SMP-09 | Aggressor rests on its own side when only blocked liquidity exists at limit | `sweepOppositeBook` returns the unfilled quantity unchanged after `CANCEL_RESTING`; `processLimitOrder` then `restOrder`s the residual |
| AC-SMP-10 | Zero key disables SMP for that order | `isSmpBlocked` early return: `return aggressiveKey != 0 && aggressiveKey == restingKey;` |
| AC-SMP-11 | FOK dry-run skips SMP-blocked orders | `computeFillableQty` calls `isSmpBlocked` and `continue`s on a hit, leaving the blocked qty out of the fillable total |
| AC-SMP-12 | Pool releases on SMP cancel | `OrderManager.releasePassiveState` (new helper); aggressor branch in `mergeAndUpdateState` calls `statePool.release` and `removeFromIndex` |

## Data flow

1. FIX `NewOrderSingle` arrives at `SessionHandler.handleOrder`.
2. `FIXTranslator.translateNewOrderSingle` reads tag 1 and resolves
   `accountId` via `AccountRegistry.resolve`. The `ParticipantRegistry`
   provides `firmId` from the SenderCompID. Both are placed on the
   `MatchingCommand` via `commandFactory.newOrder(... accountId, firmId, ...)`.
3. Command is dispatched to the matching shard.
4. `OrderManager.processNewOrder` claims an `OrderState` and stores
   `accountId` / `firmId` on it; on resting, `restOrder` copies the same
   into the new `OrderEntry`.
5. `ClobMatchingEngine.sweepOppositeBook` calls `isSmpBlocked` on each
   resting candidate. On a hit, it cancels the resting (modes
   `CANCEL_RESTING`/`CANCEL_BOTH`) and/or sets `aggressorCancelledBySmp`
   and breaks (modes `CANCEL_AGGRESSIVE`/`CANCEL_BOTH`).
6. After sweep returns, `processLimitOrder` / `processMarketOrder` /
   `processFokOrder` checks `aggressorCancelledBySmp` and emits a
   `Cancelled` event for the aggressor with `leavesQty = remaining`.
7. `OrderManager.mergeAndUpdateState` sees the `Cancelled` event with
   `event.orderId() == state.orderId()` in the aggressor branch, marks the
   state `CANCELLED`, removes it from indexes, and releases the
   `OrderState` to the pool.
8. The same merge loop processes the resting `Cancelled` event (passive
   branch) and releases the resting `OrderState` via
   `releasePassiveState`.
9. `InstrumentProcessor.routeEvent` routes both `Cancelled` events to
   their respective sessions; the session response poller delivers them
   to `SessionHandler.processExecReport`, which builds and sends a FIX
   `ExecutionReport(150=4)` to the participant.

## Configuration

```yaml
market:
  matching:
    self-match-prevention: CANCEL_BOTH    # NONE | CANCEL_RESTING | CANCEL_AGGRESSIVE | CANCEL_BOTH
```

The key (`ACCOUNT` vs `FIRM`) is currently hard-coded to `ACCOUNT` in
`MatchingConfiguration` at line 139:
```java
smp, SelfMatchPreventionKey.ACCOUNT,
```
A future change should make this YAML-driven (`market.matching.self-match-prevention-key`).

## Phase 0 fixes that enabled SMP

1. **`CANCEL_BOTH` previously cancelled only the resting side.** The
   sweep loop's SMP branch was missing the aggressor-cancellation path
   for `CANCEL_BOTH`. Fixed by combining the aggressor-termination logic
   so that `CANCEL_AGGRESSIVE || CANCEL_BOTH` both set
   `aggressorCancelledBySmp=true` and `breakOuter=true`.
2. **`CANCEL_AGGRESSIVE` previously rested the aggressor's residual.**
   The sweep would break out, but `processLimitOrder` would still
   `restOrder` the unfilled qty. Fixed by adding the
   `aggressorCancelledBySmp` check before the rest call.
3. **Resting `OrderState` was not released on SMP cancel.** Only the
   `OrderEntry` was returned to the pool; the matching-layer
   `OrderState` lingered, inflating live order count and confusing
   subsequent cancel-all targets. Fixed by adding a `Cancelled` branch to
   the passive-side handler in `mergeAndUpdateState`.

## Test points

See [`030-self-match-prevention-tests.md`](030-self-match-prevention-tests.md).
