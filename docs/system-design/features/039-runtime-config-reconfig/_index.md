# Feature 039 — Runtime Configuration Reconfiguration

Makes a defined set of numeric and enumerated venue parameters
(rate-limit caps, OTR thresholds, market-order collar, RFQ dealer-window,
selected feature-catalog toggles) **runtime-adjustable on a live venue**
through the existing Feature 031 typed-config admin pipeline, instead of
requiring a venue restart. The change applies immediately to in-flight
sessions and propagates to every process in a multi-process topology via
`AdminBroadcastChannel`.

Operationally this gives operators live reconfiguration of parameters that
previously needed a restart. For the system-test suite it lets ~10 boot-time
YAML profiles collapse onto the shared `topology-a` context that reconfigures
between test groups (extending T-0158's "one boot per config" to "one boot per
topology"), since each retired profile existed only to carry a runtime-able
config delta.

| Document | Purpose |
|----------|---------|
| [requirements.md](requirements.md) | Rules 1–7 + acceptance criteria (AC-039-01…08) + configuration + edge cases |
| [design.md](design.md) | Config-delta inventory with (a)/(b)/(c) classification, the admin-command surface for category (b), the settings-holder + generation pattern, cross-process propagation, the wire-level `resetAll` design, and the profile→runtime migration order |

## What this feature delivers

- **The settings-holder + generation pattern** — a shared mutable holder the
  consumer reads live, fed by a `ConfigChangeListener` on a typed `ConfigKey`,
  with a generation counter so consumers whose state is captured at
  construction (token buckets) re-initialise on a change. Gives immediate
  enforcement on already-active sessions and deterministic post-change state.
- **Boot-seeded keys** so `RESET_CONFIG_TYPED` restores the booted config
  (works around the long-only legacy `ConfigProvider` baseline bridge).
- **No new transport** — cross-process propagation is inherited from
  Feature 031 (`AdminBroadcastChannel` / `ConfigBroadcastTailer`).

## Status

**Designed; proving slice implemented (T-0159).** The per-session and per-firm
rate-limit caps are runtime-adjustable end-to-end, the `topology-a-ratelimit`
boot profile is retired, and `RateLimitSystemTest` runs against the shared
`topology-a` context with runtime reconfig + reset. Remaining category-(b)
parameters (OTR/warning/collar/feature toggles), the `TypeTag.DOUBLE` wire
extension, and the wire-level `RESET_VENUE_STATE` command for multi-process
test isolation are the documented migration backlog.

## Related

- Feature 031 (Configuration Service / `AdminBroadcastChannel`) — the pipeline
  this builds on.
- Feature 027 (Rate Limiting) — first migrated subsystem.
- Feature 033 (Instrument Groups) — preferred path for group-able parameters.
- T-0158 (system-test fork affinity — one boot per config) — the predecessor
  whose end-state this realises.
