# Feature 030 — Self-Match Prevention (SMP)

> Status: implemented (matching engine + session layer); tests added in
> Phase 1.1 of [test-coverage-plan.md](../../../test-coverage-plan.md).

## Overview

Self-Match Prevention (SMP) prevents an aggressor from matching against a
resting order that originated from the same legal entity. The exchange
configures one of three resolution modes — **CANCEL_RESTING**,
**CANCEL_AGGRESSIVE**, or **CANCEL_BOTH** — and a key — **ACCOUNT** or
**FIRM** — that decides what counts as "same entity".

This is a regulator-mandated control on most exchanges and a
participant-requested control where regulation does not require it. It
prevents wash trading, position-painting, and accidental
crossing-with-yourself for high-volume firms running multiple desks.

## Goals

- Reject same-entity matches without affecting third-party liquidity at
  the same price level.
- Be configurable per-deployment so operators can pick the resolution mode
  and detection key that match their compliance regime.
- Be cheap on the hot path: a single integer compare per resting order.
- Be deterministic and auditable: every SMP-driven cancellation produces
  a normal `ExecutionReport(150=4 ExecType=Canceled)` with a clear
  reason in tag 58.

## Detection key

Each new order carries an `accountId` (resolved from FIX tag 1 by
`AccountRegistry`) and a `firmId` (resolved from `SenderCompID` by
`ParticipantRegistry`). The configured key (`ACCOUNT` or `FIRM`)
determines which field is compared.

If either side carries a zero key, the SMP check **does not fire**. This
makes SMP a no-op for orders that omit FIX tag 1 (Account) when the
configured key is `ACCOUNT`, and a no-op for orders without a registered
firm when the configured key is `FIRM`. This is intentional and lets
operators run mixed populations during rollout.

## Resolution modes

| Mode | Resting order | Aggressor order |
|------|---------------|-----------------|
| `CANCEL_RESTING` | Cancelled | Continues to next price level / rests |
| `CANCEL_AGGRESSIVE` | Untouched | Cancelled (no rest, no further match) |
| `CANCEL_BOTH` | Cancelled | Cancelled (no rest, no further match) |

In `CANCEL_RESTING`, the aggressor proceeds through the sweep and may
still match unrelated resting orders deeper in the book or rest its
residual at its limit price.

In `CANCEL_AGGRESSIVE` and `CANCEL_BOTH`, the aggressor's sweep
terminates as soon as the first SMP-blocked order is encountered. Any
fills that already happened against unrelated orders earlier in the
sweep are kept; only the residual is cancelled.

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-SMP-01 | `CANCEL_BOTH` cancels both the resting same-account order and the aggressor; book is empty afterwards | Unit + System |
| AC-SMP-02 | `CANCEL_RESTING` cancels the resting same-account order; the aggressor continues to the next price level and fills against unrelated liquidity | Unit |
| AC-SMP-03 | `CANCEL_AGGRESSIVE` cancels the aggressor; resting same-account order is left untouched on the book | Unit |
| AC-SMP-04 | `CANCEL_BOTH` cancels both at the engine level (`OrderState` released for both, indexes cleared) | Unit |
| AC-SMP-05 | When key=`ACCOUNT`, two orders from the same firm but different accounts fill normally — SMP does not fire | Unit + System |
| AC-SMP-06 | When key=`FIRM`, two orders from the same firm but different accounts trigger SMP | Unit |
| AC-SMP-07 | Third-party resting liquidity at the same price level is unaffected by an SMP-driven cancellation; the third-party order fills normally if the aggressor still has remaining qty | Unit + System |
| AC-SMP-08 | When SMP fires mid-sweep, the aggressor's already-completed partial fills are preserved; only the unfilled residual is cancelled | Unit |
| AC-SMP-09 | When `CANCEL_RESTING` mode applies and only same-account liquidity exists at the aggressor's limit, the aggressor rests on its own side at its limit price | Unit |
| AC-SMP-10 | If either order carries `accountId == 0` (or `firmId == 0` when key=FIRM), SMP does not fire | Unit |
| AC-SMP-11 | FOK dry-run (`computeFillableQty`) excludes SMP-blocked orders so a same-account FOK is correctly cancelled when only blocked liquidity is available | Unit |
| AC-SMP-12 | SMP-cancelled orders update the aggressor's `OrderState` to `CANCELLED` and release pooled `OrderEntry`/`OrderState` instances back to their pools | Unit |

## Configuration

```yaml
market:
  matching:
    self-match-prevention: CANCEL_BOTH   # NONE | CANCEL_RESTING | CANCEL_AGGRESSIVE | CANCEL_BOTH
    self-match-prevention-key: ACCOUNT   # ACCOUNT | FIRM
```

Default in `application-topology-a.yml`: `CANCEL_BOTH` / `ACCOUNT`.

Default in production `application.yml`: not yet configured — operators
must explicitly opt in. Document the chosen mode in the deployment
runbook.

## Edge cases handled by current implementation

- **Locked book after `CANCEL_RESTING`**: when only same-account liquidity
  exists at the aggressor's limit price, the aggressor's residual rests
  on its own side at the same price as a previously cancelled resting
  order. This produces a momentarily locked book (`bid == ask` after the
  cancel), which `verifyNotCrossed` accepts (a locked book is permitted
  per Phase 0 fix; see Feature 024 — Minimum Quantity Orders).
- **Self-match across multiple price levels**: in `CANCEL_AGGRESSIVE` /
  `CANCEL_BOTH`, the aggressor terminates on the FIRST blocked level even
  if deeper levels would have unrelated liquidity. This is intentional —
  it gives the participant predictable round-trip semantics.

## Out of scope for v1

- Per-strategy SMP overrides (e.g., allow self-match for hedging desks).
- Per-instrument SMP modes.
- Reporting SMP-cancelled trades on a separate audit channel.
- SMP across the RFQ engine (RFQ has its own self-deal prevention; see
  Feature 011).
