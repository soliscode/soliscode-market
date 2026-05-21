# Dive: T1-2 — GTC Lifetime Contradiction

> Review date: 2026-03-24
> Issue: T1-2 from `docs/reviews/2026-03-24-synthesis.md`
> Resolution: GTC carry-over is now configurable (Option C applied)

---

## The Contradiction in Full

The synthesis identified a conflict between two documents:

| Document | Statement |
|----------|-----------|
| `domain-model.md` (TimeInForce Values table) | `GTC \| 1 \| Good Till Cancelled \| Cancelled at market close (same as Day in this market)` |
| `glossary.md` | `GTC \| ... in this market, functionally identical to Day (cancelled at market close)` |
| Feature 029 Rule EOD-3 | `CancelAll(Day)` cancels `TimeInForce=Day` and `TimeInForce=GTD` (past-expiry) orders — **GTC not mentioned** |

The synthesis reviewer read this as "GTC should carry over to the next business day, and the domain model is wrong." On closer examination the picture is more nuanced.

---

## What the Design Actually Said (Before This Fix)

GTC = Day was a **deliberate design decision** in three places:

- **ADR-008**: "GTC and Day orders are indistinguishable in system behaviour; the distinction is client-intent signalling only. No overnight resting orders."
- **risks.md TD-001**: "GTC and Day are functionally identical; GTC is client-intent signalling only; no overnight resting orders." Priority: Low.
- **domain-model.md**: "Cancelled at market close (same as Day in this market)"

The real gap was that, even accepting GTC = Day as a valid design choice for many deployments, the `CancelAll(Day)` scope in Rule EOD-3 did not mention GTC — leaving GTC orders un-cancelled in administrative-cut mode (24/7 instruments where `TradingScheduler` never fires a session-close `CancelAll`).

---

## Two Cancellation Mechanisms

| Mechanism | When it fires | Cancels GTC? |
|-----------|--------------|:---:|
| `CancelAll(sessionId)` — TradingScheduler at market close (ADR-008) | Scheduled-close mode, when instrument transitions to POST_CLOSE | Yes (cancels all orders for the session) |
| `CancelAll(Day, sessionId)` — TradingScheduler at market close (gtc-carry-over=true) | Same as above but filtered | No (GTC excluded) |
| `CancelAll(Day)` — EOD controller at cut time (Rule EOD-3) | Admin-cut and scheduled-close mode | Was unspecified; now configurable |

In **scheduled-close mode** with the old behavior, GTC was cancelled by mechanism 1 before EOD ran. In **administrative-cut mode**, mechanism 1 never fires — GTC orders could survive the business-day cut. This is the concrete bug.

---

## How Similar Systems Handle GTC

### Equities Exchanges (NYSE, NASDAQ, LSE)
GTC orders are **exchange-held** — they persist across sessions and business days. On disconnect, the order remains in the book. At next-day open, the exchange re-validates resting GTC orders against new circuit breaker limits, corporate actions, and authorization. Time priority is preserved from original submission. This is the standard for equity limit-order books.

### MTFs and Dark Pools (IEX, Turquoise)
Many cancel all orders at session close to avoid stale-order risk. GTC = Day is a legitimate choice for lit books that want clean daily slates and simpler session management.

### FX ECNs (EBS, Refinitiv)
No daily close; GTD is standard; GTC is rare. End-of-week rollover may cancel open orders.

### Futures (CME Globex, Eurex)
GTC orders survive nightly maintenance windows; margin and position limits are re-checked at open.

### Key takeaway
For single-session scheduled-close markets, GTC = Day is defensible and common. For 24/7 markets or multi-session venues, carry-over GTC is standard. Both are valid — the choice should be configurable per deployment.

---

## Resolution: Option C — Configurable GTC Policy

**New config key: `market.sessions.gtc-carry-over` (boolean, default `false`)**

When `false` (default): existing behavior preserved — GTC = Day, same cancellation at EOD and at market close.
When `true`: GTC orders survive the business-day boundary.

### Behavior Matrix

| `cancel-on-disconnect` | `gtc-carry-over` | On session disconnect | At market close / EOD cut |
|------------------------|------------------|-----------------------|---------------------------|
| `true` (default) | `false` (default) | GTC cancelled (same as Day) | GTC cancelled (same as Day) |
| `true` | `true` | GTC cancelled on disconnect | GTC survives to next day |
| `false` | `false` | GTC survives disconnect | GTC cancelled at close |
| `false` | `true` | GTC survives disconnect | GTC survives to next day |

The bottom-right cell (`cancel-on-disconnect: false`, `gtc-carry-over: true`) is the full exchange-held GTC pattern used by equities exchanges.

### Mechanism Changes (gtc-carry-over=true)

1. **TradingScheduler at market close**: Instead of `CancelAll(sessionId)` (which cancels all orders), sends `CancelAll(Day, sessionId)` — a filtered variant that cancels Day and past-GTD orders for that session, leaving GTC orders resting. When `gtc-carry-over=false`, the existing full `CancelAll(sessionId)` is sent.

2. **EOD `CancelAll(Day)` command** (Rule EOD-3): When `gtc-carry-over=true`, the matching layer's handling of `CancelAll(Day)` excludes GTC orders. When `gtc-carry-over=false`, GTC is included (= Day behavior).

3. **PRE_OPEN re-validation**: When `gtc-carry-over=true`, the session layer re-validates all resting GTC orders at next-day PRE_OPEN against current price band limits, participant authorization, and instrument state. GTC orders failing re-validation are cancelled with `ExecType=Expired`. This prevents stale orders from resting at prices that are no longer within the new day's trading limits.

### Not Changed

- CoD behavior when `cancel-on-disconnect: true` (GTC still cancelled on disconnect in that config).
- IOC/FOK behavior (unchanged — always resolved within the matching call).
- GTD behavior (unchanged — cancelled at or before the expiry date/time).
- Time priority of surviving GTC orders (preserved from original submission).

---

## Files Changed

| File | Change |
|------|--------|
| `docs/system-design/system/domain-model.md` | GTC lifetime: configurable (Day when gtc-carry-over=false, survives EOD when true) |
| `docs/system-design/system/glossary.md` | GTC entry: update with configurable lifetime |
| `docs/system-design/system/decisions/008-session-layer-design.md` | Update GTC decision to document configurable policy |
| `docs/system-design/system/risks.md` | TD-001: resolved — carry-over is now configurable |
| `docs/system-design/features/029-end-of-day-processing/requirements.md` | Rule EOD-3: add gtc-carry-over condition; add config key; add AC |
| `docs/system-design/features/008-cancel-on-disconnect/requirements.md` | Add gtc-carry-over interaction note; update edge cases and AC |
