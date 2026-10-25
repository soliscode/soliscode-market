# Design Review: Observability — 2026-05-19

> Reviewer: docs/archive/ai-tooling/agents/system-review/observability-reviewer.md
> Focus: F-038 cut-over (`docs/system-design/features/038-fix-market-data-plugins/cutover.md` §4 + §6)

## Review Status: APPROVED WITH CONDITIONS

---

### Conditions

**C-1 (Naming — `md.fix.parity.observations` and `md.fix.parity.divergence` missing `.total` suffix)**
Both are counters. The established project convention, documented in F-010's catalogue and confirmed in the implemented `MdFixMetrics.java` (`md.fix.plugin.errors.total`, `md.fix.plugin.degraded.total`, `md.fix.plugin.missed-frames.total`), requires a `.total` suffix on all counters. These two names break that convention.
- `md.fix.parity.observations` → `md.fix.parity.observations.total`
- `md.fix.parity.divergence` → `md.fix.parity.divergence.total`

**C-2 (Naming — `md.fix.resolver.logons` missing `.total` suffix)**
Same issue. This is a counter (never decremented; accumulates since boot). Rename to `md.fix.resolver.logons.total`.

**C-3 (Alert severity under-calibrated — `md.fix.subsystem.enabled` flip is INFO, but it is the only mid-session-effective rollback path)**
cutover.md §2 explicitly identifies the subsystem-flag flip as the "fastest rollback path" and §5.3 drills it as the emergency rollback procedure. An operator who flips this flag mid-trading-window is either executing a controlled rollback drill or responding to a production incident. Classifying the alert as `info, audit` means no one is paged; the flip goes unnoticed until the audit log is reviewed after the fact. Given that the flag affects every in-flight subscriber simultaneously and is the signal that a rollback is underway, this should be at minimum `warn` (ticket) — or `critical` (page on-call) during a declared soak window. Upgrade the threshold to `warn` with a note that the runbook escalates to `critical` if the flip occurs outside a declared maintenance window.

**C-4 (Actuator endpoint key naming inconsistency — `observations_total` in `/actuator/md-fix-parity` vs. camelCase convention in `md.fix.plugins` / `md.fix.sessions`)**
The existing actuator contributors (`MdFixPluginsInfoContributor`, `MdSessionsInfoContributor`) use camelCase keys (`formatId`, `schemaVersion`, `activeSubscriptions`, `loadDurationMs`). The proposed `/actuator/md-fix-parity` JSON uses `snake_case` keys (`observations_total`, `window_start`, `last_structural`, `last_tag_drift`). These two conventions cannot coexist in the same actuator surface without confusing operator tooling and dashboard authors. Rename: `observationsTotal`, `windowStart`, `lastStructural`, `lastTagDrift`.

**C-5 (Alert gap — no alert for `md.fix.resolver.logons{outcome=reject, rejectReason=INVALID_DIALECT_CONFIG}`, `BEGINSTRING_MISMATCH`, or `APPLVERID_MISMATCH`)**
cutover.md §6 alerts on `DIALECT_NOT_LOADED` but ignores the other three reject reasons. `BEGINSTRING_MISMATCH` and `APPLVERID_MISMATCH` at production rates are equally indicative of a misconfigured session or a client regression. Either extend the existing alert to cover all `outcome=reject` combinations (simplest and most operationally useful), or add individual thresholds for the remaining `rejectReason` values with the same severity as `DIALECT_NOT_LOADED`.

---

### Detail Sections

#### Naming Findings

| Metric | Current name | Issue | Recommended fix |
|---|---|---|---|
| `md.fix.parity.observations` | counter | Missing `.total` suffix (F-010 convention) | `md.fix.parity.observations.total` |
| `md.fix.parity.divergence` | counter | Missing `.total` suffix | `md.fix.parity.divergence.total` |
| `md.fix.resolver.logons` | counter | Missing `.total` suffix | `md.fix.resolver.logons.total` |
| `md.fix.dispatcher.encode.duration` | timer | Correct — no `.total` on timers | No change |
| `md.fix.dispatcher.events.total` | counter | Correct | No change |
| `md.fix.subsystem.enabled` | gauge | Correct — gauges do not take `.total` | No change |

The `md.fix.*` two-segment subsystem prefix was already approved in requirements.md Rule OBS-1.

#### Cardinality Assessment

All tag dimensions are bounded and safe:

| Tag | Values | Assessment |
|---|---|---|
| `bucket` on `parity.observations` | `identical`, `mig2_jitter`, `structural`, `tag_drift` (4) | Safe |
| `bucket` on `parity.divergence` | `structural`, `tag_drift` (2) | Safe |
| `formatId` | Loaded plugin count, ≤ 20 per venue | Safe |
| `msgType` | FIX 4.4 MD message types: W, X, Y, f, h (5 max) | Safe |
| `outcome` | `bound`, `reject` (2) | Safe |
| `rejectReason?` | 4 values | Safe; optional tag means absent on `outcome=bound` rows |
| `severity` | `warn`, `critical` (2) | Safe |

No high-cardinality risk. The `rejectReason?` optional tag is safe provided the absent case is handled consistently (tag omitted rather than set to `""` or `null`).

One subtle concern: `md.fix.resolver.logons` carries both `formatId` and `outcome` + `rejectReason?`. On `outcome=reject` cases where the session's `formatId` is unknown (e.g., `INVALID_DIALECT_CONFIG`), the `formatId` tag value is undefined. If it defaults to a synthetic value like `"unknown"`, cardinality remains bounded. If it defaults to the raw config string (which could be arbitrary user input), it becomes unbounded. Must be resolved in the implementation spec.

#### Catalogue Gaps

**Gap 1 — Probe-disabled vs. probe-enabled-with-zero-divergence are indistinguishable from metrics alone.**
§5.5 (Stage 3) describes gradually rolling back the probe. While the probe is disabled, `md.fix.parity.observations` (pending rename) stops incrementing. An operator cannot tell from the counter alone whether zero new observations means "probe disabled" or "probe running and seeing perfect parity." The `/actuator/md-fix-parity` endpoint's `enabled` field closes this gap at query time, but a scraping Prometheus instance that only watches counters will see silence. Consider: add a `probe_enabled` label on the `md.fix.parity.observations` counter; or document explicitly in the runbook that the actuator endpoint is the authoritative probe-status signal.

**Gap 2 — No metric for the probe's sampling fraction during Stage 3 "1 in 10 sessions" mode.**
cutover.md §5.5 describes a partial-sampling phase. If the probe fires only for a sampled subset of sessions, the `observations` counter rate drops by ~90%. Without a metric exposing the current sampling fraction, operators cannot distinguish a sampling-rate change from a drop in event traffic. A gauge `md.fix.parity.probe.sample.fraction` should be emitted when the probe is in partial-sampling mode.

**Gap 3 — F-026 encoder removal (sub-scope F) removes the probe's structural divergence counter.**
cutover.md §7.3 confirms the probe is removed in sub-scope F. The `md.fix.parity.*` metrics (all of them) disappear at that point. Dashboards and alert rules that reference them will silently go stale. The sub-scope F task (when filed) should include a step to retire the alert rules and dashboard panels for `md.fix.parity.*`. This should be noted explicitly under §7.3 or §6.

#### Rejection Code Audit

The four `rejectReason` values on `md.fix.resolver.logons` (`INVALID_DIALECT_CONFIG`, `DIALECT_NOT_LOADED`, `BEGINSTRING_MISMATCH`, `APPLVERID_MISMATCH`) are correctly derived from DIA-2..DIA-5. No new entries needed in F-010's `rejCode` catalogue — these are session-layer Logout text tokens, not `ExecutionReport rejCode` fields.

Only `DIALECT_NOT_LOADED` has a corresponding alert threshold. See C-5 above.

#### Alert Rule Assessment

| Alert | Severity | Assessment |
|---|---|---|
| `parity.divergence{bucket=tag_drift} > 0` → critical | Correct — tag-set drift is a structural wire-format regression | No change |
| `parity.divergence{bucket=structural} > 0` → warn | Correct — value drift on an otherwise correct tag set | No change |
| `resolver.logons{outcome=reject, rejectReason=DIALECT_NOT_LOADED} > 0` → warn | Partially correct — `BEGINSTRING_MISMATCH` and `APPLVERID_MISMATCH` are not covered (C-5) | Extend coverage |
| `subsystem.enabled` changes during trading window → info | Under-calibrated (C-3) | Upgrade severity |

**Missing alert:** there is no alert on `md.fix.dispatcher.encode.duration` exceeding a threshold. During the soak, encode-latency regression is one of the four Stage 1 exit criteria (§5.2 criterion 4). An alert on encode latency P99 exceeding the F-026 baseline ± tolerance would provide an automated stop-the-rollout signal.

#### Design-Level Recommendations

1. **`md.fix.parity.divergence{bucket=structural}` threshold is set to `> 0` → warn.** Consider documenting a rate-based threshold for `warn` (e.g., `> 0 in a 5-minute window`) and reserving the raw `> 0` threshold for `critical`. Operators should be prepared for alert fatigue during the staging soak if the MIG-2 sentinel parser has any imprecision.

2. **`/actuator/md-fix-parity` is a standalone endpoint, not integrated into `/actuator/info`.** Consider adding a minimal `md.fix.parity` key to `/actuator/info` (just `enabled` and `windowStart`) as a discovery pointer.

3. **Probe thread budget is not metrified.** §4.1 describes a "bounded-buffer reporter running on a dedicated thread." If the bounded buffer fills, observations are dropped silently. A `md.fix.parity.probe.buffer.drops.total` counter would allow operators to detect this condition during the soak.
