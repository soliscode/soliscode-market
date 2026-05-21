# Matching Layer — Domain Model

> Component-specific domain concepts, entities, and state.

---

## 1. Entities

### Order State (matching-layer view)

The matching layer maintains a minimal order state record per order (pre-allocated pool):

| Field | Type | Description |
|-------|------|-------------|
| `status` | OrderStatus | Working, filled, or cancelled |
| `leavesQty` | long | Remaining open quantity |
| `cumQty` | long | Total filled quantity |
| `sessionId` | int | Used to route events back to the correct session SPSC and to support cancel-on-disconnect |

**Invariants:**
- The matching layer does not maintain `clOrdId`, account, text, or any FIX-specific fields. Those live in `OrderContext` in the session layer.

### OrderEntry (order book record)

Each resting limit order in the book is represented as an `OrderEntry`:

| Field | Type | Description |
|-------|------|-------------|
| `orderId` | long | Internal order identity |
| `price` | long | Fixed-point x 10,000 |
| `quantity` | long | Current resting quantity |
| `entryNanos` | long | Monotonic nanosecond timestamp when the order entered the book; determines FIFO priority within a price level |

**Invariants:**
- `entryNanos` is set when the order enters the book (not when the `NewOrderSingle` was received by the session layer)
- Cancel/replace may reset `entryNanos` depending on the configured priority mode

### Order Book Structure

```
bids: SortedLongKeyMap<ArrayDeque<OrderEntry>>
  key = Long.MAX_VALUE - price   (ascending key = descending price order)
  value = FIFO queue of OrderEntries at that price level

asks: SortedLongKeyMap<ArrayDeque<OrderEntry>>
  key = price                    (ascending key = ascending price order)
  value = FIFO queue of OrderEntries at that price level
```

**Invariants:**
- When a price level's queue becomes empty, its `SortedLongKeyMap` entry is removed immediately and the `ArrayDeque` is returned to the pool (no empty-level tombstones)

### Stop List Structure

Stop and stop-limit orders rest in the stop list (not the order book) until triggered:

| Field | Type | Description |
|-------|------|-------------|
| `orderId` | long | Internal order identity |
| `stopPrice` | long | Trigger price (fixed-point x 10,000) |
| `orderType` | OrderType | Stop (converts to market on trigger) or StopLimit (converts to limit on trigger) |
| `limitPrice` | long | For StopLimit orders: the limit price to use after trigger |
| `side` | Side | Buy or sell |
| `quantity` | long | Original quantity |

**Invariants:**
- The stop list is checked after every fill
- For buy stops: triggered when `lastTradePx >= stopPrice`
- For sell stops: triggered when `lastTradePx <= stopPrice`

## 2. State Machines

### Stop Order Lifecycle

```mermaid
stateDiagram-v2
    [*] --> RESTING
    RESTING --> TRIGGERED_PENDING: fill triggers stop price
    TRIGGERED_PENDING --> REMOVED: synthetic command submitted (primary) or arrives in sequencer log (standby)
```

| From | To | Trigger | Guard | Action |
|------|----|---------|-------|--------|
| RESTING | TRIGGERED_PENDING | Fill event where lastTradePx crosses stopPrice | Buy: `lastTradePx >= stopPrice`, Sell: `lastTradePx <= stopPrice` | Primary: submit synthetic command to sequencer; Standby: suppress submission |
| TRIGGERED_PENDING | REMOVED | Synthetic command applied | — | Order enters order book as market or limit order |

## 3. Commands and Events

### Commands (Inbound)

| Command | Description | Key Fields |
|---------|-------------|------------|
| `SequencedCommand` | Command from the sequencer log with monotonic sequence number | `seqNo`, original payload bytes |

### Events (Outbound)

| Event | Description | Key Fields |
|-------|-------------|------------|
| `MatchingEvent` (fill/status) | Fill or status change event sent to per-session SPSC queues | Event type, `orderId`, `lastQty`, `lastPx`, etc. |
| `BookChanged` | Order book depth snapshot sent to off-critical-path queues | `instrumentId`, bid/ask levels |
| `PriceReference` | Price reference event (templateId=3) for best-opposite price tracking | `instrumentId`, best bid/ask prices |

## 4. Relationships

### Command Sequence Numbers

Every `MatchingCommand` carries a monotonic sequence number assigned by the session layer. The matching layer tracks `lastAppliedSeqNo`. During crash recovery replay, any command with `seqNo <= lastAppliedSeqNo` is skipped (idempotency guard).

### Snapshot Format

One file per instrument, named `snapshot-{instrumentId}-{logPosition}.bin`:

- **Header:** instrument identity + command-log position at snapshot time
- **Order book data:** all resting `OrderEntry` records (bids and asks) with price, quantity, orderId, entryNanos
- **Stop list data:** all resting stop orders with stopPrice, orderType, limitPrice, side, quantity, orderId

The `SnapshotLoader` selects the file with the largest log position for each instrument.

| Local Entity | Relationship | External Entity | Notes |
|-------------|-------------|----------------|-------|
| `OrderEntry.orderId` | references | Session layer `orderId` | Same identity; session layer assigns, matching layer uses |
| `Order State.sessionId` | references | Session layer `sessionId` | Used to route events back to the correct session SPSC queue |
| `MatchingEvent` | consumed by | Session layer `ExecutionReportBuilder` | Translated to FIX `ExecutionReport` |
| `BookChanged` | consumed by | Market Data `BookChangeConsumer` | Used to update `DepthCache` |
| `PriceReference` | consumed by | Session layer `BestPriceCache` | Used for `BEST_OPPOSITE` price band checks |
