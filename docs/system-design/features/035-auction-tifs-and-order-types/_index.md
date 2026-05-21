# Feature 035 — Auction TIFs and Order Types

Adds the auction-specific time-in-force values (`OPG`, `CLO`) and the four auction-only order types (`MOO`, `LOO`, `MOC`, `LOC`) to the venue's order taxonomy, and finishes wiring `GTC` so it survives session disconnect/reconnect, process restart, and the EOD `CANCEL_ALL_DAY` reset. Introduces a per-instrument `AuctionPendingQueue` for STAGED entry policy, two independent venue freeze knobs for the cancel/new-order windows before each uncross, the production `TradingScheduler` (closes F-016 Phase 6.1), a new internal `PHASE_CHANGE` event for keeping session-side caches current, and the senderCompID-keyed `OrderContextStore` ownership model for cross-session GTC. `TifFeature.GTX` is explicitly out of scope.

| Document | Purpose |
|----------|---------|
| [requirements.md](requirements.md) | Rules (TIF/OT/WIRE/POL/QUE/FRZ/GTC/CAT/SCH/OBS) and ACs (currently 56 — count grew from 49 with the T1-1..T1-7 design-review sweep) |
| [design.md](design.md) | Components, derivation notes (D1–D13), data flows, error handling, scheduler integration, defence-in-depth observability |

**Architectural origin:** [`ADR 018 — Auction Pending Queue and Entry Policy`](../../system/decisions/018-auction-pending-queue-and-entry-policy.md). Paired with [`ADR 019 — GTC Carry-Over Default`](../../system/decisions/019-gtc-carry-over-default.md) (default flip surfaced during this feature's design review).

**Status:** in progress under BOARD task **T-0025**. Design-review T1-1..T1-7 fixes applied 2026-05-04; implementation pending.

**Cross-feature edits driven by this feature** (performed by separate agents):
- F-029 — `market.sessions.gtc-carry-over` default flips from `false` to `true`.
- F-016 — Rule PH-11 gains MOO/LOO/MOC/LOC rows and the cancel-precedence rule; Phase 6.1 (production state-transition driver) closes out as a deliverable of T-0025.
- F-004 — P-1 / P-2 / P-3 (tick-size, absolute price bounds, price band) get a unified applicability gate consulting the new `OrderType.requiresParticipantPrice()` flag.

**v2 follow-ups tracked on the BOARD:**
- T-0054 — venue-config rejection-code mapping (currently this feature hard-codes the FIX-spec mapping: `OrdRejReason=11` for coherence/price-presence violations, `OrdRejReason=4` for phase / freeze rejections, `CxlRejReason=99` for cancel rejections).
