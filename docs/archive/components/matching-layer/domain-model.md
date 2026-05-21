# Matching Layer — Domain Model

## Order State (matching-layer view)

The matching layer maintains a minimal order state record per order (pre-allocated pool):

| Field | Description |
|-------|-------------|
| `status` | Working, filled, or cancelled |
| `leavesQty` | Remaining open quantity |
| `cumQty` | Total filled quantity |
| `sessionId` | Used to route events back to the correct session SPSC and to support cancel-on-disconnect |

The matching layer does not maintain `clOrdId`, account, text, or any FIX-specific fields. Those live in `OrderContext` in the session layer.

## OrderEntry (order book record)

Each resting limit order in the book is represented as an `OrderEntry`:

| Field | Description |
|-------|-------------|
| `orderId` | Internal order identity |
| `price` | Fixed-point × 10,000 |
| `quantity` | Current resting quantity |
| `entryNanos` | Monotonic nanosecond timestamp when the order entered the book; determines FIFO priority within a price level |

`entryNanos` is set when the order enters the book (not when the `NewOrderSingle` was received by the session layer). Cancel/replace may reset `entryNanos` depending on the configured priority mode.

## Order Book Structure

```
bids: SortedLongKeyMap<ArrayDeque<OrderEntry>>
  key = Long.MAX_VALUE - price   (ascending key = descending price order)
  value = FIFO queue of OrderEntries at that price level

asks: SortedLongKeyMap<ArrayDeque<OrderEntry>>
  key = price                    (ascending key = ascending price order)
  value = FIFO queue of OrderEntries at that price level
```

When a price level's queue becomes empty, its `SortedLongKeyMap` entry is removed immediately and the `ArrayDeque` is returned to the pool (no empty-level tombstones).

## Stop List Structure

Stop and stop-limit orders rest in the stop list (not the order book) until triggered:

| Field | Description |
|-------|-------------|
| `orderId` | Internal order identity |
| `stopPrice` | Trigger price (fixed-point × 10,000) |
| `orderType` | Stop (converts to market on trigger) or StopLimit (converts to limit on trigger) |
| `limitPrice` | For StopLimit orders: the limit price to use after trigger |
| `side` | Buy or sell |
| `quantity` | Original quantity |

The stop list is checked after every fill. For buy stops: triggered when `lastTradePx ≥ stopPrice`. For sell stops: triggered when `lastTradePx ≤ stopPrice`.

## Command Sequence Numbers

Every `MatchingCommand` carries a monotonic sequence number assigned by the session layer. The matching layer tracks `lastAppliedSeqNo`. During crash recovery replay, any command with `seqNo ≤ lastAppliedSeqNo` is skipped (idempotency guard).

## Snapshot Format

One file per instrument, named `snapshot-{instrumentId}-{logPosition}.bin`:

- **Header:** instrument identity + command-log position at snapshot time
- **Order book data:** all resting `OrderEntry` records (bids and asks) with price, quantity, orderId, entryNanos
- **Stop list data:** all resting stop orders with stopPrice, orderType, limitPrice, side, quantity, orderId

The `SnapshotLoader` selects the file with the largest log position for each instrument.
