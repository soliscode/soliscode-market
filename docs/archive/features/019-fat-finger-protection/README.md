# Feature 019 — Fat-Finger Protection

**Status:** Subsumed by [Feature 004 — Pre-Trade Checks](../004-pre-trade-checks/requirements.md).

Fat-finger protection (per-order notional cap: `price × quantity ≤ maxOrderNotional`) is fully covered by Rule N-1 (step 20) in Feature 004. See:

- Rule N-1 in [004/requirements.md](../004-pre-trade-checks/requirements.md) — covers limit orders, market orders with collar pricing, and all edge cases
- Config key: `market.pre-trade.max-order-notional`
- Acceptance criteria: AC-PT-54 through AC-PT-57a

This feature number is retired and will not have separate design or implementation documents.
