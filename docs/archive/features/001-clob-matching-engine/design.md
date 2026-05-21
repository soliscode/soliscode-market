# Feature 001 — CLOB Matching Engine: Design

## Summary

The CLOB (Central Limit Order Book) matching engine is the first implementation of the `MatchingEngine` interface. It maintains two sorted price-level structures — bids (highest price first) and asks (lowest price first) — and matches incoming orders against resting orders using strict price-time priority. Each instrument has its own independent engine instance; single-threaded access is guaranteed by `InstrumentProcessor`.

## Scope

**In scope:**
- Price-time priority algorithm and data structure
- Multi-level sweep within a single `submit()` call
- Fill price determination
- Cancel/replace time priority behaviour (configurable)
- Self-match prevention (configurable)
- Fill event granularity
- Market order handling: no-liquidity behaviour (configurable) and price-protection collar (configurable)
- Crossed-book invariant enforcement

**Out of scope:**
- Stop order activation and triggered order re-entry (see [../007-stop-order-trigger/](../007-stop-order-trigger/))
- IOC and FOK order handling (see [../003-ioc-fok-orders/](../003-ioc-fok-orders/))
- FIX message translation (see [../005-fix-session/](../005-fix-session/))
- Order lifecycle state machine (see [../002-order-lifecycle/](../002-order-lifecycle/))

## Derivation Notes

This spec was derived through Q&A with the system owner. Key decisions:

| Question | Answer | Rationale |
|----------|--------|-----------|
| Fill price: resting or aggressive? | Resting order's price | Universal convention on all major exchanges; no market variance |
| Multi-level sweep in one call? | Yes | Standard continuous CLOB behaviour; every major exchange sweeps all available levels |
| Cancel/replace priority | Configurable: `RESET_ON_ANY_CHANGE` or `PRESERVE_ON_DECREASE_ONLY` | Different venues differ; PRESERVE is CME/NYSE convention; RESET is simpler |
| Self-match prevention | Configurable: `NONE`, `CANCEL_AGGRESSIVE`, `CANCEL_RESTING`, `CANCEL_BOTH`; detection key configurable: `ACCOUNT` (default) or `FIRM` | Different venues offer different SMP options (CME, NASDAQ); `FIRM` key aligns matching-layer SMP with session-layer WT-1 for firm-level wash trade prevention |
| Fill event granularity | One event per resting order matched | Universal exchange practice; required for correct FIX execution reports |
| Crossed-book guard | Fail-fast | Internal safety net; should never fire in correct operation |
| OrderState pool exhaustion policy | Configurable (`REJECT` / `THROW`); default `REJECT` | `REJECT` keeps the matching thread alive and delivers a clean rejection to the client; `THROW` halts the instrument and forces operator intervention — appropriate when silent rejection is operationally unacceptable |
| OrderEntry allocation | Pool, not per-order `new` | Resting order records are short-lived but frequently created/destroyed; a pool eliminates hot-path allocation without complexity |
| ArrayDeque allocation per price level | Pool, not per-level `new` | Active price levels are bounded in practice; a pre-allocated pool of queues is simple and sufficient |
| Price-level map allocation | `SortedLongKeyMap` (pre-allocated sorted array) | Replaces `TreeMap` to eliminate the last hot-path allocation source; O(log N) insert via binary search + `System.arraycopy`, O(1) best-price access, cache-friendly sequential iteration for depth traversal; N < ~500 active levels in practice; lives in `market-api` with no domain dependencies |
| Market order no-liquidity | Configurable: `CANCEL`, `HOLD`, `REJECT_IF_EMPTY` | Most venues cancel; some hold; REJECT_IF_EMPTY also seen |
| Market order price protection | Configurable: `NONE` or `COLLAR` (% width from reference) | NYSE/CME offer collars; some venues have none |

## Implementation Approach

- `ClobMatchingEngine` is instrument-scoped: one instance per instrument
- Bids: `SortedLongKeyMap<ArrayDeque<OrderEntry>>`, key = `Long.MAX_VALUE - price` for descending price order using the map's natural ascending sort. **Prices are assumed non-negative**; a negative price would cause `Long.MAX_VALUE - price` to overflow, producing incorrect ordering. Pre-trade validation should reject `price ≤ 0` for limit orders (P-1 tick-size check rejects `price=0` when `tick-size > 0`; a separate `price > 0` guard is recommended for completeness)
- Asks: `SortedLongKeyMap<ArrayDeque<OrderEntry>>`, key = price ascending
- The `submit()` return value should be a pre-allocated reusable list field; cleared on entry and added to during the sweep to avoid per-call allocation. **Exception safety:** if `submit()` throws (e.g. crossed-book invariant violation), the contents of the return list are undefined and must not be consumed by callers. The list is cleared at the start of each `submit()` call, not in a `finally` block — a thrown exception indicates a fatal invariant violation that halts the instrument, so partial results are irrelevant
- **Sweep `highPx`/`lowPx` tracking:** During a multi-level sweep, `ClobMatchingEngine` tracks the highest and lowest fill prices in two `long` fields (`sweepHighPx`, `sweepLowPx`), reset at the start of each `submit()`. `InstrumentProcessor` reads these after `submit()` returns to pass to `StopList.checkTriggers(highPx, lowPx)`. For single-fill sweeps, both values equal the fill price. For non-filling submissions (e.g. a resting limit order), both values are `Long.MIN_VALUE` (sentinel — no trigger check needed). See [../007-stop-order-trigger/design.md](../007-stop-order-trigger/design.md).
- Configurable behaviours (cancel-replace priority, SMP mode, no-liquidity mode, price protection) are injected as constructor parameters into `ClobMatchingEngine`
- Empty price-level cleanup: after every resting order is consumed, check if its `ArrayDeque` is empty and remove the `SortedLongKeyMap` entry immediately (returns the `ArrayDeque` to the pool)
- The crossed-book check after every `submit()` is O(1): compare `bids.firstKey()` and `asks.firstKey()` (both O(1) on `SortedLongKeyMap`), and only when both sides are non-empty
- SMP check: when `SMP = NONE`, the `account` and `firmId` fields are carried but never read; the branch is eliminated by the JIT. When `self-match-prevention-key = FIRM`, the `firmId` field is used for detection instead of `account`
- **`OrderManager` pool:** pre-populated at startup with `market.matching.order-state-pool-size` `OrderState` instances (default = `market.pre-trade.max-resting-orders`, fallback 10,000). Pool entries are claimed on `submit()` and returned on fill, cancel, or expiry — zero allocation on the matching thread during normal operation. Startup validates `pool-size ≥ max-resting-orders`; process fails to start if violated. On exhaustion, behaviour is controlled by `market.matching.pool-exhaustion-policy` (`REJECT` default, `THROW` alternative) — see Rule 11 in requirements.md.
- **`OrderEntry` pool:** `ClobMatchingEngine` maintains a pre-allocated pool of `OrderEntry` value objects (the resting-order records stored inside each price-level `ArrayDeque`). A pool entry is claimed when an order is placed on the book and returned when the order is fully filled, cancelled, or expired. Pool size matches `market.matching.order-state-pool-size`. This eliminates per-resting-order allocation on the hot path.
- **`ArrayDeque` pool:** The number of active price levels is bounded in practice (instruments rarely sustain more than a few hundred levels simultaneously). `ClobMatchingEngine` maintains a pre-allocated pool of `ArrayDeque<OrderEntry>` instances. A queue is claimed from the pool when a new price level is created and returned to the pool when the level is removed (i.e., after its last resting order is consumed and the `TreeMap` entry is removed). This eliminates per-level allocation on the hot path.
- **`SortedLongKeyMap` (resolved):** Replaces `TreeMap` as the price-level map. `SortedLongKeyMap<V>` is a generic, domain-free data structure in `market-api` backed by a pre-allocated parallel array pair (`long[]` keys, `V[]` values). It uses binary search for lookup (O(log N)) and `System.arraycopy` for insert/remove (O(N) shift, acceptable for N < ~500 active levels). `firstKey()` and sequential iteration are O(1) and cache-line-friendly — directly benefiting depth traversal for `BookChanged`. No heap allocation occurs after construction. The class has no matching-engine or domain imports and is independently testable.
