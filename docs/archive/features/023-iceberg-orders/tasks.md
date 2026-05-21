# Feature 023 — Iceberg / Hidden Orders: Tasks

## Phase 1 — Domain Model and Wire Format

### Task 1.1 — Extend OrderState with iceberg fields
**Module:** `market-matching`
- Add `displayQty` (long), `hiddenQty` (long), `isIceberg` (boolean) to `OrderState`
- Initialize on order creation from `MatchingCommand.displayQty`
- `isIceberg = displayQty > 0 && displayQty < totalQty`
- `hiddenQty = totalQty - displayQty` (for iceberg orders)
- Unit test: OrderState creation for iceberg and non-iceberg orders

### Task 1.2 — Extend MatchingCommand with displayQty field
**Module:** `market-api`
- Add `displayQty` field (signed 64-bit integer) to `MatchingCommand`
- Update SBE schema: new field after `quantity`, total size 56 bytes
- Update `SbeCodec` encoder/decoder
- Update `TextCodec`: add `dispQty` to `NewOrder` and `CancelReplace` field mappings
- Unit tests: encode/decode round-trip for iceberg and non-iceberg commands

### Task 1.3 — Update OrderEntry usage convention
**Module:** `market-matching`
- Document that `OrderEntry.quantity` represents the displayed clip for iceberg orders
- No structural change to `OrderEntry` needed
- Verify pool sizing accounts for iceberg orders (one `OrderEntry` per iceberg, not per clip)

## Phase 2 — Session Layer: Validation and FIX Translation

### Task 2.1 — Extract display quantity from FIX messages
**Module:** `market-session`
- `FIXTranslator`: extract tag 1138 (`DisplayQty`); fallback to tag 210 (`MaxFloor`)
- If neither present, set `displayQty = 0`
- If `displayQty >= totalQty`, set `displayQty = 0` (treat as regular order)
- Encode `displayQty` into `MatchingCommand`
- Unit tests: tag 1138 precedence over 210, both absent, displayQty >= totalQty

### Task 2.2 — Iceberg pre-trade validation
**Module:** `market-session`
- Reject iceberg + Market/IOC/FOK combinations with `OrdRejReason=0`
- Reject `displayQty < min-display-qty` with `OrdRejReason=3`
- Look up per-instrument `min-display-qty` with global fallback
- Unit tests: each rejection case, valid iceberg accepted

### Task 2.3 — Extend OrderContext and ExecutionReportBuilder
**Module:** `market-session`
- Add `displayQty` to `OrderContext`
- `ExecutionReportBuilder`: include `MaxFloor` (tag 210) on outbound `ExecutionReport` for iceberg orders
- Verify `LeavesQty` and `CumQty` reflect total order quantity
- Unit tests: ExecutionReport contains tag 210 for iceberg, omits for regular

## Phase 3 — Matching Engine: SAME_PRIORITY Mode

### Task 3.1 — Implement iceberg refill in submit()
**Module:** `market-matching`
- After a resting `OrderEntry` is fully consumed (quantity → 0), check `OrderState.isIceberg && hiddenQty > 0`
- Compute `clipSize = min(displayQty, hiddenQty)`; decrement `hiddenQty`
- Set `entry.quantity = clipSize`; assign new `entryTimestamp`
- Remove entry from current queue position; append to tail of price level
- Sweep continues — refilled clip is eligible if price still crosses
- Unit tests: single refill, multiple refills in one sweep, final stub, exhaustion

### Task 3.2 — Iceberg fill event generation
**Module:** `market-matching`
- Fill events report against the total order (cumQty, leavesQty based on totalQty)
- Refill does not generate a separate event
- Verify correct cumQty/leavesQty across multiple clips
- Unit tests: fill events across refill boundaries

### Task 3.3 — Iceberg cancel handling
**Module:** `market-matching`
- Cancel of an iceberg cancels both displayed clip and hidden reserve
- `leavesQty` in the cancel event = remaining displayed + hidden
- Unit test: cancel mid-iceberg, cancel after partial fill

## Phase 4 — Matching Engine: DISPLAY_FIRST Mode

### Task 4.1 — Implement deferred refill for DISPLAY_FIRST
**Module:** `market-matching`
- When a clip is consumed in `DISPLAY_FIRST` mode, do not immediately refill
- Mark order as "pending refill" in `OrderState`
- After all displayed orders at the price level are exhausted (or aggressive order done), refill pending icebergs
- Refilled clips go to tail of price level
- Continue matching if aggressive order has remaining qty
- Unit tests: displayed orders fill before hidden reserve; deferred refill triggers correctly

### Task 4.2 — DISPLAY_FIRST edge cases
**Module:** `market-matching`
- Only iceberg hidden qty at a price level (no other displayed) → hidden qty eligible immediately
- Multiple icebergs pending refill at same price → refill in FIFO order of original entry
- Aggressive order partially fills displayed, then runs out of qty → no refill triggered (clip not fully consumed)
- Unit tests for each case

## Phase 5 — Cancel/Replace for Iceberg Orders

### Task 5.1 — Price change on iceberg cancel/replace
**Module:** `market-matching`
- Remove displayed clip from old price level
- Recalculate: `hiddenQty = newTotalQty - cumQty - displayQty`
- Place new clip at tail of new price level
- Unit test: price change resets everything

### Task 5.2 — Display quantity change (configurable priority)
**Module:** `market-matching`
- Read `iceberg-display-change-priority` config
- `RESET`: remove clip, recalculate hidden, re-insert at tail
- `PRESERVE`: update clip quantity in place, recalculate hidden, preserve queue position
- Validate new displayQty ≥ min-display-qty
- Unit tests: RESET mode, PRESERVE mode

### Task 5.3 — Hidden quantity change (configurable priority)
**Module:** `market-matching`
- Read `iceberg-hidden-change-priority` config
- `RESET`: remove clip, update hiddenQty, re-insert at tail
- `PRESERVE`: update hiddenQty, preserve displayed clip's queue position
- Validate `newTotalQty ≥ cumQty + displayQty`
- Unit tests: RESET mode, PRESERVE mode, rejection when newTotalQty too small

## Phase 6 — Stop-Limit Iceberg

### Task 6.1 — Iceberg activation on stop trigger
**Module:** `market-matching`
- When `StopList` triggers a stop-limit iceberg, `OrderManager` creates the resting order with iceberg state
- First clip: `min(displayQty, totalQty - cumQty)`
- Hidden: `totalQty - cumQty - firstClipSize`
- Place first clip at tail of price level
- Unit tests: stop-limit iceberg triggers correctly, first clip sized correctly

## Phase 7 — Configuration and Wiring

### Task 7.1 — Add iceberg configuration properties
**Module:** `market-session`, `market-matching`
- `market.matching.iceberg-priority` (enum: `SAME_PRIORITY`, `DISPLAY_FIRST`)
- `market.matching.iceberg-display-change-priority` (enum: `RESET`, `PRESERVE`)
- `market.matching.iceberg-hidden-change-priority` (enum: `RESET`, `PRESERVE`)
- `market.matching.min-display-qty` (integer, default 1)
- `market.instruments[*].min-display-qty` (integer, per-instrument)
- Inject into `ClobMatchingEngine` and `PreTradeValidator`

### Task 7.2 — Startup validation
**Module:** `market-session`
- `min-display-qty` must be ≥ 1; fail to start otherwise
- Per-instrument `min-display-qty` overrides global

## Phase 8 — Persistence and Recovery

### Task 8.1 — Extend snapshot format for iceberg state
**Module:** `market-matching`
- Include `displayQty`, `hiddenQty` in `OrderState` snapshots
- On recovery, rebuild iceberg orders with correct displayed clip and hidden reserve
- Unit test: snapshot/restore round-trip for iceberg orders

## Phase 9 — Integration Tests

### Task 9.1 — End-to-end iceberg order test
- Submit iceberg limit order via FIX
- Verify `ExecutionReport` New with `MaxFloor` set
- Submit aggressive orders that consume clips and trigger refills
- Verify fill reports with correct `CumQty`/`LeavesQty` against total
- Verify `BookChanged` shows only displayed quantity
- Covers AC-ICE-01, AC-ICE-02, AC-ICE-06, AC-ICE-07, AC-ICE-23

### Task 9.2 — Multi-refill sweep test
- Submit iceberg with `displayQty=10, totalQty=100`
- Submit aggressive order with qty=55
- Verify 6 clips consumed (5 full refills + partial 6th), correct fill events
- Covers AC-ICE-04

### Task 9.3 — DISPLAY_FIRST mode integration test
- Submit regular limit order and iceberg at same price
- Submit aggressive order
- Verify regular order fills first, then iceberg clips
- Covers AC-ICE-15, AC-ICE-16

### Task 9.4 — Cancel/replace integration test
- Submit iceberg, let it partially fill
- Cancel/replace with price change → verify full reset
- Cancel/replace with display qty change → verify configurable behavior
- Covers AC-ICE-17, AC-ICE-18, AC-ICE-19

### Task 9.5 — Iceberg crossed-book fuzz test
- Property-based test: random sequence of iceberg and regular order operations
- Verify no crossed book after any operation
- Covers AC-ICE-27
