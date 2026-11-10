# Feature 039 — Runtime Configuration Reconfiguration: Requirements

> **Status:** Designed (proving slice implemented under T-0159)
> **Depends on:** Feature 031 (Configuration Service / `AdminBroadcastChannel`),
> Feature 027 (Rate Limiting), Feature 033 (Instrument Groups).

The operator-facing capability that falls out of category (b) of the T-0159
config-delta analysis (see [`design.md`](design.md)): retune a defined set of
numeric and enumerated venue parameters **on a live venue**, without a restart,
through the existing typed-config admin surface — with the change applying
immediately to in-flight sessions and propagating to every process in a
multi-process topology.

## Rules

### Rule 1 — Live caps, no restart
Each parameter classified **(b)** in the design's inventory MUST be changeable
at runtime through `SystemConfigService.set(...)` (admin REST / FIX / JMX typed
config) and MUST take effect without a venue restart.

### Rule 2 — Immediate enforcement on active sessions
A cap change MUST apply to **already-connected** sessions on their next
affected message, not only to sessions that connect after the change. Tightening
a cap MUST NOT require the operator to disconnect clients.

### Rule 3 — Reset restores booted configuration
`RESET_CONFIG_TYPED` on a (b) key MUST restore the value the venue **booted
with** (the YAML-configured value), not an arbitrary compiled-in default.

### Rule 4 — Cross-process convergence
In Topology B/C a (b) change issued on the primary MUST propagate to every
non-primary process via the `AdminBroadcastChannel` and converge there, using
the Feature 031 pipeline (no new transport).

### Rule 5 — Validation and authorization unchanged
A (b) change MUST pass the key's ingress `Validator` (e.g. caps positive) and
the key's required `ConfigRole` before it is accepted; rejects return the
standard admin error (REST 4xx / FIX business reject / JMX exception) and land
nothing on the log. A mandatory `reason` is required, per Feature 031.

### Rule 6 — Boot-time parameters stay boot-time
Category (c) parameters (topology shape, ports, persistence/transport mode,
structural `enabled` toggles, preallocated buffer/array sizes, auth bootstrap)
MUST remain restart-only; this feature does not expose them at runtime.

### Rule 7 — Test reset reverts overrides
The system-test reset path (`TestResetService.resetAll()`) MUST revert all (b)
overrides to the booted configuration between tests so a shared context does not
leak one test's reconfiguration into the next. For true multi-process
topologies, a wire-level reset command MUST be able to drive each process's
reset (design — see design.md "Wire-level reset").

## Acceptance Criteria

- **AC-039-01** A `UPDATE_CONFIG_TYPED` admin command can change
  `rate-limit.session.capacity` / `…refill-per-second` on a running venue.
  *(Implemented, T-0159. The `rate-limit.firm.*` caps it also covered were
  removed with Feature 027's firm bucket, T-0375.)*
- **AC-039-02** The change is enforced on a session that was already logged on
  before the change. *(Implemented, T-0159 — `RateLimitSystemTest` reconfigures
  the shared, long-lived session.)*
- **AC-039-03** `RESET_CONFIG_TYPED` on a rate-limit cap restores the booted
  cap. *(Implemented — `RateLimitKeys` default = boot value; exercised by
  `TestResetService.resetAll()`.)*
- **AC-039-04** A non-positive cap is rejected at ingress and does not apply.
  *(Implemented — `RateLimitKeys` positive-int validator.)*
- **AC-039-05** In Topology B/C, a rate-limit cap change on the primary
  converges on the relay/standby via the broadcast pipeline. *(Inherited from
  Feature 031; covered for `Integer` keys today.)*
- **AC-039-06** The `topology-a-ratelimit` boot profile is removed and its tests
  run against the shared `topology-a` context. *(Implemented, T-0159.)*
- **AC-039-07** OTR threshold/action, collar width/mode, and warning threshold
  are runtime-adjustable. *(OTR threshold/action and warning threshold
  implemented, on the `DOUBLE` wire tag; collar planned — migration item 3.)*
- **AC-039-08** A wire-level venue-state reset command drives `resetAll()` on
  every process of a multi-process topology. *(Planned — design only.)*

## Configuration

| Key | Type | Default | Description |
|---|---|---|---|
| `rate-limit.session.capacity` | int | boot YAML value | Per-session token-bucket capacity |
| `rate-limit.session.refill-per-second` | int | boot YAML value | Per-session refill rate |
| `rate-limit.enabled` | boolean | boot YAML value | Feature 027 master switch (T-0375) |
| `rate-limit.session.action` | enum | boot YAML value | `REJECT` / `DROP` / `QUEUE` (T-0375) |
| `rate-limit.session.queue.max-messages`, `…queue.max-wait-millis` | int | boot YAML value | Throttle queue bounds (T-0375) |
| `rate-limit.session.disconnect.enabled` | boolean | boot YAML value | Disconnection on sustained breach (T-0375) |
| `rate-limit.session.disconnect.max-throttled`, `…disconnect.window-seconds` | int | boot YAML value | Disconnection threshold and window (T-0375) |
| `rate-limit.otr.max-ratio` | double | boot YAML value | OTR breach threshold |
| `rate-limit.otr.action` | enum | boot YAML value | `MONITOR` / `REJECT` on breach |
| `rate-limit.warning-threshold-pct` | double | boot YAML value | Bucket-utilisation warning point; `0`, or greater than 0 and less than 100 |
| `rate-limit.sessions.<sender>:<target>.<field>` | string | the session's boot override as text, or `inherit` | Per-session override of one Feature 027 field; `inherit` means the venue default (T-0375; design.md, "Per-session keys") |
| `matching.market-order-collar.width-bps` | int | boot YAML value | Market-order collar width *(planned)* |
| `matching.market-order-price-protection` | enum | boot YAML value | `NONE` / `COLLAR` *(planned)* |
| `pre-trade.max-resting-orders` | int | boot YAML value | Per-session resting-order ceiling *(planned)* |

All keys are `LIVE`; `defaultValue` is seeded from the booted YAML so RESET is a
restore-to-boot.

## Edge Cases

- **Tightening a cap below current usage** — on the next message the bucket
  keeps its tokens, capped at the new (lower) capacity, so enforcement is
  immediate and a change never refills a bucket (Feature 027 Rule RL-19,
  T-0375; T-0159's bucket refilled to the new capacity).
- **Idempotent re-apply / replay** — listeners are replay-safe; applying the
  same value twice is a no-op beyond a redundant generation bump.
- **`Double` key on a multi-process topology before the wire tag lands** —
  fail-fast at the primary (`encodeEntry` throws); never silently diverges.
- **Reset of a key never set** — no-op (overlay already absent); returns boot
  value.

## Out of Scope (v1)

- Per-account / per-firm scoped overrides of these caps (Feature 031 Phase 4+).
  Feature 027's per-session rate-limit overrides are keys of their own
  (design.md, "Per-session keys").
- Category (c) parameters (restart-only).
- Structural subsystem `enabled` toggles and OTR window size (preallocated).
- A bespoke operator UI (the surface is the existing admin REST/FIX/JMX).

## Dependencies

- **Feature 031** — typed `ConfigKey` catalog, `SystemConfigService`,
  `AdminBroadcastChannel`, `ConfigBroadcastTailer`. This feature is a consumer
  pattern on top of it.
- **Feature 027** — the rate-limit subsystem whose caps are the first migrated
  parameters.
- **Feature 033** — instrument-group effective config; the preferred path for
  group-able parameters (e.g. RFQ dealer window) over venue-wide keys.
