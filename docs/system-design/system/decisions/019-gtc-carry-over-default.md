# Decision 019 — GTC Carry-Over Default

## Decision

The venue configuration knob `market.sessions.gtc-carry-over` defaults to **`true`** as of this ADR. Resting orders with `TimeInForce=GTC` are preserved across the end-of-day `CANCEL_ALL_DAY` boundary by default. Venues that explicitly want EOD-cancel behaviour for GTC must opt out by setting `gtc-carry-over: false`.

This is a default flip relative to the original [Feature 029 — End of Day Processing](../../features/029-end-of-day-processing/_index.md) draft, which defaulted to `false`. No new configuration surface is introduced; only the default value of an existing knob changes.

See also [ADR 018](018-auction-pending-queue-and-entry-policy.md), the auction-pending-queue ADR that pairs with [Feature 035](../../features/035-auction-tifs-and-order-types/_index.md), the feature in which the GTC carry-over question was finally settled.

## Consequences

### For participants

- A GTC order submitted today resides in the book tomorrow without participant action.
- Participants familiar with major equities venues (NYSE, Nasdaq, LSE) experience the platform as behaving the way they already expect.
- Cancellation of a GTC order at end of day requires an explicit `OrderCancelRequest`; no implicit EOD wipe will do it for them.

### For venue operators

- Venues that previously relied on the `false` default for GTC EOD-cancel behaviour must now opt in explicitly. The change is a single line in their YAML.
- Operator visibility into long-lived GTC orders is unchanged — the existing audit and admin surfaces continue to expose them.
- The risk of a GTC order resting "forever" on a thinly-monitored instrument is now a venue-policy responsibility, not a default-on safety net. Venues that need the safety net can re-enable EOD cancel behaviour explicitly.

### For tests

- Existing F-029 tests that assert EOD-cancel behaviour for GTC under the default profile must be updated to either (a) override `market.sessions.gtc-carry-over: false` explicitly in their test profile, or (b) be reframed as "cancellation under explicit opt-out". The test rewrite is mechanical.

### For Feature 035

- Rule GTC-3 / AC-043 in F-035 carries the wording "GTC orders are preserved across the EOD `CANCEL_ALL_DAY` boundary" without conditional language. The behaviour is unconditional under the new default.

## Rationale

### FIX-spec semantic

The FIX 4.4 specification defines `TimeInForce=GTC` as **Good Till Cancel** — explicitly *not* Good Till End-of-Day. A platform that cancels GTC orders at EOD by default contradicts the literal name of the order type. The previous `false` default required participants to mentally translate "GTC" as "GTC unless this particular venue happens to cancel it overnight," which is a foot-gun.

### Industry convention

NYSE, Nasdaq, LSE, CME, Eurex — every major venue carries GTC orders across days by default. A platform that chooses the opposite default puts participants at risk of being surprised by a behaviour they have no other reason to expect. Principle of least surprise applies.

### Operationally low-risk

The change does not introduce any new code path, only flips a default value. The runtime behaviour is already implemented and tested under the explicit `true` profile; the implementation effort is one default-value change in the YAML schema and the corresponding Spring binding. Venues that need the prior behaviour can opt in to it with a one-line configuration change.

### Symmetric with the platform's other "preserve by default" defaults

The platform already preserves matching-side state across crash recovery via `MatchingRecoveryCoordinator` and session-side `OrderContext` via `EventLogCatchUpReader.catchUp()` — both default-on. EOD preservation of GTC is the natural extension of the same principle: state that a participant explicitly asked to be kept is kept by default.

## Implementation

- The behaviour change is a single default-value flip in the YAML schema and the corresponding Spring binding for `market.sessions.gtc-carry-over`. From `false` to `true`.
- `OrderManager.cancelAllByTimeInForce(TimeInForce)` already filters by TIF, so under the new default GTC is naturally preserved without any code change in the cancel path.
- F-029's `EndOfDayService` calls `cancelAllByTimeInForce(DAY)` — also unchanged.
- Test profiles that previously implicitly relied on the `false` default must explicitly set `market.sessions.gtc-carry-over: false`.

## Deferred

- **Per-instrument or per-instrument-group override of `gtc-carry-over`.** v1 is venue-wide. If a venue eventually needs to differentiate carry-over policy by instrument class, the existing Feature 033 (Instrument Groups) infrastructure can layer it without further ADR work.
- **Operator alert when long-lived GTC orders accumulate beyond a threshold.** Operational nicety, not a correctness requirement.

---

**Cross-references**

- [ADR 018 — Auction Pending Queue and Entry Policy](018-auction-pending-queue-and-entry-policy.md) — the paired ADR for Feature 035; the GTC carry-over default flip surfaced during that feature's design review.
- [Feature 029 — End of Day Processing](../../features/029-end-of-day-processing/_index.md) — owns the `market.sessions.gtc-carry-over` knob; the default flip is reflected in that feature's documentation by a separate edit.
- [Feature 035 — Auction TIFs and Order Types](../../features/035-auction-tifs-and-order-types/_index.md) — Rule GTC-3 / AC-043 reference this ADR.
