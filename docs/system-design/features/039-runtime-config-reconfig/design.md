# Feature 039 — Runtime Configuration Reconfiguration: Design

> **Status:** Designed (proving slice implemented under T-0159)
> **Source:** system-test boot-churn analysis (2026-06-06); T-0158 (Fix A) /
> T-0159 (Fix B). Builds on Feature 031 (Configuration Service /
> `AdminBroadcastChannel`) and Feature 027 (Rate Limiting).

## Summary

A class of venue parameters — rate-limit caps, OTR thresholds, market-order
collar width, RFQ dealer-window durations, feature-catalog toggles — are read
**once at boot** from YAML and captured as `final` fields, so the only way to
change them is to restart the venue. This feature makes the **numeric and
enumerated** members of that class **runtime-adjustable** through the existing
Feature 031 typed-config admin pipeline (`SystemConfigService` →
`AdminBroadcastChannel` → per-process apply), so an operator can retune them on
a live venue and so the system-test suite can collapse ~10 boot-time YAML
profiles onto one shared `topology-a` context that reconfigures between test
groups instead of rebooting.

The dominant approach is **a shared, mutable settings holder that the consuming
component reads live**, fed by a `ConfigChangeListener` on a typed `ConfigKey`.
This is the same shape Feature 031 already uses for risk limits
(`RiskConfigReloader`), generalised to consumers whose state is captured at
construction (token buckets) by adding a generation counter that lets those
consumers re-initialise on a change.

The **proving slice** (T-0159) implements this end-to-end for the per-session
and per-firm rate-limit caps and retires the `topology-a-ratelimit` profile.

## Scope

**In scope (this feature):**

- Runtime adjustment of the **category (b)** parameters below via the Feature
  031 typed-config pipeline, with cross-process propagation for Topology B/C.
- A wire-level admin reset command exposing `TestResetService.resetAll()` for
  true multi-process topologies (design; in-process reset already exists).
- The incremental retirement of the boot-time system-test YAML profiles that
  exist only to carry a category-(b) delta.

**Out of scope:**

- Category (c) parameters (topology shape, ports, persistence mode, transport
  type, OTR window size, structural `enabled` toggles) — inherently boot-time.
- Per-account / per-firm scoped overrides of these caps (Feature 031 Phase 4+).
- A general operator UI; the surface here is the existing admin REST/FIX/JMX
  typed-config command set plus the new keys.

## Config-delta inventory and (a)/(b)/(c) classification

The system-test suite carries ~14 distinct Spring context configs. The table
below inventories the deltas that distinguish the overlay profiles from the
base `topology-a` / `topology-c-primary` config, and classifies each:

- **(a)** already runtime-adjustable (typed `ConfigKey` / instrument-group
  effective config exists today),
- **(b)** feasible to make runtime-adjustable via `AdminBroadcastChannel`,
- **(c)** inherently boot-time (cannot change without a process restart).

| Profile (topology-a / -c) | Config delta (YAML keys) | Class | Notes |
|---|---|---|---|
| `*-ratelimit` | `rate-limit.session.{capacity,refill-per-second}`, `rate-limit.firm.{capacity,refill-per-second}` | **(b)** | **Implemented (T-0159).** Caps held in `RateLimitSettings`, exposed as `RateLimitKeys`. |
| `*-ratelimit` / `*-otr-reject` | `rate-limit.otr.max-ratio`, `rate-limit.otr.action` | **(b)** | Ratio is a `double` / action an enum → needs a `DOUBLE` wire tag (see Propagation) and a `RateLimitChecker` live-read. Migration item 2. |
| `*-ratelimit` | `rate-limit.warning-threshold-pct` | **(b)** | `double`; live-read in `RateLimitChecker`. Migration item 2. |
| `*-ratelimit` / `*-otr-reject` | `rate-limit.otr.window-seconds` | **(c)** | Structural: the OTR ring-buffer array size. |
| `*-ratelimit` | `rate-limit.enabled`, and Feature 027's action, queue, disconnection and per-session keys | **(b)** | Designed in the Feature 027 revision of 2026-10-17: the throttle is wired whatever the switch says, and the switch is read on each message (Feature 027 design, "Wiring and the Master Switch", "Runtime Keys"). Was (c), gating whole-subsystem bean creation. `rate-limit.firm.enabled` is removed with the firm bucket. |
| `*-collar` | `matching.market-order-price-protection`, `matching.market-order-collar.{reference,width-bps}` | **(b)** | Read live in `ClobMatchingEngine`; mutation applies on the matching thread via a settings holder. Migration item 3. |
| `*-peg` | `matching.peg.*` (enabled-types, offset-mode, reference/phase actions, cascade depth) | **(b)** / **(c)** | Numeric `reprice-cascade-depth-limit` is (b); the structural `peg.enabled` + enabled-types set is (c)-ish. Migration item 5. |
| `*-min-dealer` | `rfq.quote-window.{default-type,min-dealers,timer-seconds}`, `rfq.done-away-notification` | **(b)** | Already partially adjustable via **instrument-group effective config** (Feature 033) → lean toward **(a)** for the per-group path. Migration item 4. |
| `*-incremental` / `*-backpressure` | `market-data.incremental.*`, `pre-trade.max-resting-orders`, `matching.order-state-pool-size` | **(b)** / **(c)** | Incremental MD toggles + buffer sizes are mostly (c) (preallocated). `pre-trade.max-resting-orders` is a candidate (b). |
| `*-admin-rest` | `admin.rest.{api-key,principal-name,roles}` | **(c)** | Auth/bootstrap; boot-time by policy. |
| `*-execinst-allow` / `*-fully-restricted` | `market.features.*` (feature-catalog toggles) | **(b)** | Feature 034 catalog is loaded once into a `final MarketFeatureSet`; making select toggles (b) needs a mutable feature set + reload. Migration item 6. |
| `*-staged-auction` / mass-cancel / etc. | session CompID wiring, auction phase fixtures | **(c)** | Session/topology fixtures, not config deltas. |
| topology-b / -c base | `topology`, `transport.type`, `persistence.*`, ports, Aeron channels | **(c)** | The irreducible per-topology boots. |

**Already (a) today:** the eight `RiskKeys` (`risk.max-*`) and the
instrument-group effective-config fields of Feature 033 (schedule, RFQ
window/dealers, price band, risk limits, session eligibility). Profiles that
differ only by a Feature-033-group-able field should migrate to the
instrument-group admin path rather than a new venue-wide key.

## Admin-command surface for category (b)

Category (b) reuses the Feature 031 typed-config command set unchanged — no new
`AdminCommandType` values are required for the caps themselves:

- **Write:** `UPDATE_CONFIG_TYPED` (wire 41) carries one `AdminBroadcastFrame`
  entry per key. `RESET_CONFIG_TYPED` (wire 42) reverts a key to its
  `defaultValue`.
- **Entry points:** the existing admin REST `PUT /config/{key}` (extended to
  the typed path), admin FIX, and JMX — all route through
  `SystemConfigService.set/reset(...)`.
- **New keys** (the schema *is* the catalog, per ADR 015):

| Key | Type | Mutability / TakesEffect | Role | Status |
|---|---|---|---|---|
| `rate-limit.session.capacity` | Integer | LIVE / IMMEDIATE | VENUE_OPERATOR | **done** |
| `rate-limit.session.refill-per-second` | Integer | LIVE / IMMEDIATE | VENUE_OPERATOR | **done** |
| `rate-limit.firm.capacity` | Integer | LIVE / IMMEDIATE | VENUE_OPERATOR | **done** |
| `rate-limit.firm.refill-per-second` | Integer | LIVE / IMMEDIATE | VENUE_OPERATOR | **done** |
| `rate-limit.otr.max-ratio` | Double | LIVE / IMMEDIATE | VENUE_OPERATOR | planned |
| `rate-limit.otr.action` | Enum | LIVE / IMMEDIATE | VENUE_OPERATOR | planned |
| `rate-limit.warning-threshold-pct` | Double | LIVE / IMMEDIATE | VENUE_OPERATOR | planned |
| `matching.market-order-collar.width-bps` | Integer | LIVE / PER_ORDER | RISK_ADMIN | planned |
| `matching.market-order-price-protection` | Enum | LIVE / PER_ORDER | RISK_ADMIN | planned |
| `pre-trade.max-resting-orders` | Integer | LIVE / IMMEDIATE | VENUE_OPERATOR | planned |

### The settings-holder + generation pattern

The reusable mechanism (implemented for rate-limit caps):

1. A module-local mutable holder (`RateLimitSettings`) owns the live values as
   `volatile` fields plus a monotonic **generation** counter; every setter
   bumps the generation.
2. The consuming object reads the value live on its hot path. When its own
   captured state must re-initialise on a change (token buckets hold a
   `tokens` balance), it records the generation it last observed and, on
   seeing a newer one, re-initialises (refills to the new capacity) before
   applying normal logic. This gives **immediate enforcement on already-active
   sessions** (not just sessions created after the change) and a
   **deterministic post-change state**.
3. A reloader (`RateLimitConfigReloader`) subscribes a `ConfigChangeListener`
   per key and copies the new effective value into the holder. Listeners fire
   synchronously on the command-draining thread (REST thread in A, broadcast
   tailer thread in B/C).
4. Keys are built **per boot from the YAML values** so their `defaultValue`
   equals the booted configuration — a `RESET_CONFIG_TYPED` therefore restores
   exactly what the venue started with. (The legacy long-keyed `ConfigProvider`
   baseline bridge only carries `Long` reads, so non-`Long` keys cannot rely on
   it; boot-seeded defaults are the clean substitute.)

## Cross-process propagation (Topology B/C)

Propagation is **inherited from Feature 031** with no new transport: a
`set/reset` on the primary publishes an `AdminBroadcastFrame` record to the
`AdminBroadcastChannel` (Chronicle Queue); each non-primary process's
`ConfigBroadcastTailer` drains it and calls `applyReplayed(...)`, which fires
the same `ConfigChangeListener` (with `ChangeSource.REPLAY`) that updates that
process's holder. Each process therefore converges to the same caps.

`Integer` / `Boolean` / `Enum` / `String` keys already encode on the wire
(`AdminBroadcastFrame.TypeTag`). The only wire gap is **`Double`** (OTR ratio,
warning threshold, future fractional caps): add a `TypeTag.DOUBLE` (mirroring
`LONG`: 8-byte little-endian + `encodeDouble`/`asDouble`) and a `Double` branch
in `CommandLogSystemConfigService.encodeEntry` and the tailer decode. Until
then, the `Double` rate-limit keys are functional **in-process (Topology A)**
but must not be pushed cross-process. The proving slice avoids the gap entirely
by typing the session/firm caps as `Integer`.

### Wire-level reset for multi-process reset (`resetAll`)

`TestResetService.resetAll()` is an in-process Spring bean; Topology A and the
single-JVM test harness call it directly. True multi-process topologies (B/C)
cannot reach a peer process's beans, so a wire-level reset is needed for
cross-process test isolation:

- **Design:** a new `RESET_VENUE_STATE` admin command (sequenced, state-mutating)
  broadcast on the `AdminBroadcastChannel`; each process runs a small handler
  that invokes its local `TestResetService.resetAll()` (gated by
  `market.testing.reset-enabled`, so it is inert in production). The primary
  fans it out; relay/standby apply on their tailer thread.
- **Status:** designed, not implemented in the proving slice (Topology A needs
  only the in-process path). The rate-limit typed-config reset *is* implemented
  and already propagates cross-process via the Feature 031 pipeline, so the
  rate-limit caps reset correctly on B/C today; the wire-level `resetAll`
  covers the *non-config* state (books, positions, kill-switches) for B/C.

## Migration order (profiles → runtime reconfig)

Retire profiles incrementally; each step keeps the suite green and removes one
boot per run (compounding on T-0158's "one boot per config"):

1. **`topology-a-ratelimit` → shared `topology-a` (DONE, T-0159).** Session/firm
   caps via `RateLimitKeys`; `RateLimitSystemTest` reconfigures at runtime;
   `TestResetService` reverts between tests. Proving slice.
2. **OTR / warning (`topology-a-otr-reject`).** Add `DOUBLE` wire tag; make
   `RateLimitChecker` read `otr.max-ratio` / `otr.action` / warning live from
   the settings holder; migrate `OtrRejectSystemTest`.
3. **Collar (`topology-a-collar`).** Settings holder read on the matching
   thread in `ClobMatchingEngine`; migrate `CollarSystemTest`.
4. **Min-dealer (`topology-a-min-dealer`).** Prefer the **instrument-group**
   effective-config path (Feature 033) — already (a); migrate
   `RfqMinDealerWindowSystemTest`.
5. **Peg (`topology-a-peg`).** Numeric cascade-depth via a key; structural
   peg-type set stays boot-time (so this profile may only shrink, not vanish).
6. **Feature-catalog toggles (`*-execinst-allow`, `*-fully-restricted`).**
   Requires a mutable `MarketFeatureSet` + reload; largest blast radius, do
   last.
7. Apply the same Topology-C migrations (`topology-c-*` overlays) once the
   Topology-A equivalents are proven and the `DOUBLE` wire tag + wire-level
   reset have landed.

Profiles that carry only (c) deltas (topology shape, ports, persistence,
auth) are **not** migrated — they remain the irreducible per-topology boots
that T-0158 already minimised to one each.

## Error handling

| Condition | Behaviour | Rationale |
|---|---|---|
| `set` a (b) key with a non-positive value | Ingress `Validator` rejects (`OUT_OF_RANGE`); REST 4xx / FIX business reject; nothing lands on the log | Caps must be positive; matches `RiskKeys` validators |
| `set` a (c) parameter (no `ConfigKey` exists) | No key to target → not addressable; restart-only by construction | The catalog *is* the runtime-mutable schema (ADR 015) |
| `reset` a (b) key | Reverts to boot-seeded `defaultValue`; holder updated; consumers re-initialise on next generation bump | Restores booted config exactly |
| Listener throws while applying | Caught + logged by `InMemorySystemConfigService.fireListeners`; mutation still considered applied; other listeners still fire | Feature 031 contract; replay-safe |
| `Double` key pushed cross-process before `TypeTag.DOUBLE` lands | `encodeEntry` throws `IllegalArgumentException` at the primary (fail-fast) | Prevents silent divergence; gates migration item 2 on the wire change |

## Open questions

- Should the OTR `max-ratio` use a scaled `Long` instead of adding a `DOUBLE`
  wire tag? (Leaning no — `DOUBLE` is a small, honest, reusable extension that
  also serves warning-threshold and any future fractional cap.)
- Should `RESET_VENUE_STATE` be a distinct command or a parameter on an
  existing admin reset? (Leaning distinct, test-gated, to keep production
  surface minimal.)
- For min-dealer and other Feature-033-group-able fields, prefer the
  instrument-group admin path over venue-wide keys to avoid duplicate surfaces.
