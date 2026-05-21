# F-038 cut-over playbook — operationalizing the strangler-fig

> **⚠️ ARCHIVED 2026-05-20 — deferred, not applicable to current state.**
>
> This document was drafted on 2026-05-19 as sub-scope A of T-0108 under the
> assumption that F-038 was a strangler-fig migration of an in-production F-026
> FIX MD path. On 2026-05-20 the underlying assumption was challenged: the
> venue is **not in production** — there are no live subscribers receiving
> F-026-encoded bytes today. Without a production receiving F-026 output, the
> elaborate rollback safety net this document specifies (live-load parity
> probe, staged rollout, mandatory rollback drills, Rule MIG-5 sequencing) is
> over-engineering. A bug in F-038 is recovered by "fix and redeploy", same
> as any greenfield bug.
>
> T-0108 was rewritten as a much smaller **default-activation** task: set
> `market.md-fix.enabled=true` as the configured default, reconcile a few
> doc/code drifts, file F-026 encoder removal as a follow-up. See
> [BOARD.md](../../../BOARD.md) and [BOARD-DONE.md](../../../BOARD-DONE.md)
> for the current T-0108.
>
> **Worth keeping for future reference:**
> - §2 (Per-session dialect binding semantics) — the at-logon-only resolution
>   model and its consequences are unchanged regardless of production state.
> - §3 (Subscription handoff) — the "no subscription state to migrate"
>   analysis is structural to F-038's body-encoder-only cut and applies any
>   time the cut is exercised.
> - §4 (Live-load parity probe) — the divergence taxonomy (IDENTICAL, MIG-2
>   jitter, STRUCTURAL, TAG-DRIFT) and the actuator-endpoint shape are reusable
>   if a production cut-over for a different feature ever needs a probe.
>
> **Not worth keeping:**
> - §5 (four-stage rollout) — designed around a production audience that
>   doesn't exist.
> - §5.3 (rollback drill) — the drill proves a kill switch protects subscribers
>   we don't have.
> - §6 alert thresholds tuned for soak-window operations.
> - §7 sub-scope sequencing (F-026 encoder removal can happen whenever).
>
> The replacement T-0108 is at most a single session of work. Implementations
> referencing this archived file should consult the surviving design.md §7
> instead; the cut-over decisions there (per-session binding via
> `SessionDialectResolver`, `f026-compat-default` flag as one-shot
> affordance, body-encoder seam) are still correct.

---

> **Companion to** [`design.md`](design.md). Closes design gaps and operational
> playbook items not settled in the original design. Owned by task **T-0108**.

## 1. What this document is

The F-038 design (`design.md` §7) decides *how* the strangler-fig works: the cut
is body-encoder-only at the `DeltaEncoder` / `SnapshotEncoder` seam; per-session
dialect binding flows through `SessionDialectResolver.resolveAtLogon`; rollback
is a five-step config sequence gated by Rule MIG-5. T-0106 shipped the runtime
implementing those decisions, **dormant by default**
(`market.md-fix.enabled=false`).

This document closes the three gaps the original design left open for an
operational cut-over:

1. **Subscription handoff** — what happens to in-flight subscriptions when a
   session's dialect binding is changed.
2. **Live-load wire-parity probe** — beyond `Fix44StandardPluginWireParityTest`'s
   offline-corpus check, how do we observe parity under production-shaped load.
3. **Rollout playbook** — sequencing across dev / staging / prod, monitoring
   surface, soak windows, early-termination criteria.

It does **not** re-decide:
- Cut-over strategy (per-session, via `format-id` mappings; see `design.md` §7).
- Rollback steps (see `design.md` §7.4 — five-step sequence).
- Wire-parity AC (covered by `Fix44StandardPluginWireParityTest` and the
  back-pressure scenario in `design.md` §7.3).
- The body-encoder cut seam (`design.md` §7.1).
- Per-session vs per-instrument routing (settled as per-session by FMP-4 + MIG-3).

## 2. Per-session dialect binding semantics

A load-bearing simplification: **dialect resolution runs at logon only**
([`SessionDialectResolver#resolveAtLogon`][resolver]). The resolver reads from
the live `senderCompId → formatId` map, picks the dialect, and binds it into the
session's `SubscriptionRegistry` entry. The dispatcher reads that bound
`formatId` on every outbound encode for the session's subscriptions; the live
mapping table is **never re-consulted mid-session**.

Consequences for the cut-over:

- **Mapping table mutations have no effect on in-flight sessions.** Calling
  `SessionDialectResolver.addMapping(SenderCompID, formatId)` mid-session
  changes the table; the next logon for that `SenderCompID` picks up the new
  binding. Existing sessions remain bound to the dialect they were resolved to
  at their own logon.
- **A live mapping change therefore propagates by reconnect.** An operator that
  wants to migrate a live session from F-026's encoder to a plugin (or back)
  must induce a reconnect — either by waiting for the natural session lifecycle
  (heartbeat-driven gap recovery, scheduled session reset, client-side reconnect)
  or by issuing an operator-driven logout.
- **`market.md-fix.enabled=false` is the only mid-session-effective override.**
  Disabling the subsystem entirely bypasses the dispatcher; the next outbound
  encode for *every* session falls back to F-026's `DeltaEncoder` /
  `SnapshotEncoder` regardless of per-session bindings. This is the **fastest
  rollback path** (`design.md` §7.4 step 2) and is the property the rollout
  playbook in §5 relies on.

The resolution semantic above is a *design choice* — `resolveAtLogon` could
have been written to re-resolve on every event. The at-logon-only model was
chosen because (a) the per-session binding is part of the FIX session's static
identity from the venue's perspective, and (b) re-resolving per event would
require dispatcher-side locking against the mapping table that we don't want
on the matching dispatch thread.

[resolver]: ../../../../market-session/src/main/java/com/soliscode/market/session/dialect/SessionDialectResolver.java

## 3. Subscription handoff

Because the cut is body-encoder-only, **there is no subscription state to
migrate**. F-026's `MarketDataFIXAcceptor.activeSubscriptions` remains the
single source of truth for "which session is subscribed to which instrument";
the F-038 plugin runtime is invoked only to encode body bytes for each session's
existing subscriptions. The mid-session handoff scenarios discussed in T-0108's
risk register collapse as follows:

| Operator intent | Mechanism | Subscription state |
|---|---|---|
| Migrate session X from F-026 → F-038 | Add `format-id` mapping; trigger a session reset (or wait for client reconnect). Logon re-resolves to F-038. | `activeSubscriptions` preserved across the reconnect by F-026's existing per-session subscribe-on-logon behaviour (the client re-issues `35=V` after logon; the platform re-establishes the subscription on the new binding). |
| Migrate session X back to F-026 | Remove `format-id` mapping; set `compat-default=false`; trigger reset. Logon fails with `INVALID_DIALECT_CONFIG` per DIA-2, falling back to F-026's pre-strangler path. | Same as above — re-subscription on the new logon. |
| **Full subsystem disable** (emergency) | Set `market.md-fix.enabled=false`. Effective immediately for the next outbound encode of every session. | **No reconnect required.** `activeSubscriptions` is preserved; body encoders revert to F-026's `DeltaEncoder` / `SnapshotEncoder` on the next event for each subscription. |

The third row is the property that lets the rollback drill in §5.3 succeed
without subscriber disconnect.

### 3.1 What about coalesce slots and pending body bytes?

`design.md` §7.2 calls out that the coalesce slot's bytes are
*plugin-extension-state* keyed by `(session, instrumentId, plugin)`. When the
subsystem is disabled, those slots become unreachable — the dispatcher path is
gone, so no coalesce state is read or mutated. F-026's own coalesce machinery
(separate state) continues to drive the writer slot, and the next `35=W`
upgrade is built from F-026's `DeltaEncoder` output.

When the subsystem is re-enabled, the plugin-extension coalesce state may carry
stale bytes from before the disable. The first event after re-enable rebuilds
the slot fresh (Rule IMD-08's upgrade pathway always re-encodes from the depth
cache, never replays prior plugin-extension bytes). No stale-byte hazard.

## 4. Live-load wire-parity probe

`Fix44StandardPluginWireParityTest` (AC-4) verifies parity offline against a
curated event corpus. The corpus exercises every message type and a small set
of back-pressure scenarios but cannot reach the long tail of production
conditions: bursty traffic, slow consumers across a heterogeneous fleet,
clock skew between matching and writer threads, NIC-level send buffer
saturation, and per-session writer-pool slot contention.

The cut-over playbook in §5 depends on a **live-load wire-parity probe** that
runs continuously in dev and staging (and during a tail of the production
soak), captures the F-026 and F-038 body bytes for the same matching event,
and reports divergence per `(sessionId, MDReqID)`.

### 4.1 Probe shape

The probe is a *tee-style observer* installed inside `MdFixEventDispatcher`'s
dispatch path. When the probe is active:

1. The dispatcher invokes the plugin's `encodeBody*` to produce `body_plugin`
   (the bytes that will be sent on the wire).
2. The dispatcher *also* invokes F-026's `DeltaEncoder.encode` /
   `SnapshotEncoder.encode` on the same event to produce `body_f026` — into a
   separate scratch buffer, never sent to a subscriber.
3. The probe's diff classifier compares `body_plugin` against `body_f026`
   tag-by-tag and emits a `ParityObservation` to a bounded-buffer reporter
   running on a dedicated thread.

The probe is opt-in (`market.md-fix.parity-probe.enabled=true`, default
`false`) — it costs one extra body encode per dispatch and is not on the
critical path in production after the soak completes.

### 4.2 Divergence taxonomy

The classifier categorises every observation into one of four buckets:

| Bucket | Definition | Acceptable | Action |
|---|---|---|---|
| **IDENTICAL** | Byte-for-byte equal | Yes | Tally only |
| **MIG-2 jitter** | Only the fields enumerated in `design.md` §7.3 differ (`SendingTime`, `MsgSeqNum`, `BodyLength`, `CheckSum`, `SenderCompID`, `TargetCompID`) and each differs by an MIG-2-permitted rule | Yes | Tally only |
| **STRUCTURAL** | Tag set is the same; values for non-MIG-2 fields differ | No | Per-observation log + counter; cut-over default-flip is gated on the counter being zero across the staging soak window |
| **TAG-DRIFT** | Tag set differs (a tag present in one body is absent from the other, or extra tags appear) | No | Per-observation log + counter + immediate alert |

The classifier walks both bodies with the FIX 4.4 dictionary. MIG-2 fields are
substituted with a sentinel before comparison so that timestamp drift, sequence
number drift, and checksum recomputation diffs do not register as STRUCTURAL.

### 4.3 Reporter surface

The probe exposes the following on `/actuator/md-fix-parity`:

```
{
  "enabled": true,
  "observations_total": 1_234_567,
  "identical": 1_234_500,
  "mig2_jitter": 67,
  "structural": 0,
  "tag_drift": 0,
  "window_start": "2026-05-20T09:00:00Z",
  "last_structural": null,
  "last_tag_drift": null
}
```

A `structural > 0` or `tag_drift > 0` counter increments raises a Micrometer
alert (`md.fix.parity.divergence` with `severity` and `bucket` tags). The
operator runbook (§5) treats either condition as a **stop-the-rollout** signal.

### 4.4 Probe performance budget

The probe doubles the body-encode cost per event but does no allocation
(reuses the scratch `body_f026` buffer in the dispatcher's existing per-plugin
buffer pool). Acceptable for dev + staging; disabled in production except
during the soak tail. Final removal of the probe is part of T-0108
sub-scope F (the F-026 encoder removal task) because the probe depends on
F-026's encoders being callable.

## 5. Rollout playbook

The rollout proceeds in four stages: **dev** (continuous), **staging soak**
(multi-day calendar), **production canary** (a single venue / cluster /
session subset), and **production default**. Each stage has its own
preconditions, monitoring criteria, and early-termination triggers.

### 5.1 Stage 0 — dev (continuous, opt-in)

- `market.md-fix.enabled=true` enabled in every dev environment that runs the
  full reactor.
- `market.md-fix.parity-probe.enabled=true` enabled by default so the
  divergence counter is visible on every dev `/actuator/md-fix-parity`.
- `Fix44StandardPluginWireParityTest` runs every reactor test build. CI
  failures here block any cut-over progression.
- Any committed change touching `market-marketdata.fixmd` or
  `market.marketdata.encoder` triggers a manual probe run on a representative
  event corpus.

**Exit criteria for Stage 0:** the live-load probe (§4) reports zero
STRUCTURAL or TAG-DRIFT counts across a one-week window of dev usage.

### 5.2 Stage 1 — staging soak

- `market.md-fix.enabled=true` in staging.
- `market.md-fix.parity-probe.enabled=true` in staging.
- Staging runs a representative event stream (replay of a recent production
  trading session OR a synthetic full-trading-day stream — both options are
  acceptable; the doc author defers to the operations team's existing staging
  workload). Calendar duration: **minimum 5 full trading days** including at
  least one option expiry / index reweight day to exercise bursty traffic.
- Per-session bindings populated for the staging session inventory.
- Compat-default flag remains `false` in staging to surface any missing
  mappings as logon failures (DIA-2) rather than silent fallback.

**Exit criteria for Stage 1:**
1. Live-load probe `structural` and `tag_drift` counters are zero across the
   full soak window.
2. At least one rollback drill (§5.3) completed successfully during the soak.
3. No regression in F-026's existing IT corpus.
4. `md.fix.dispatcher.*` and `md.fix.plugin.*` Micrometer metrics show
   subscriber-side latency comparable to F-026's pre-strangler baseline
   (`design.md` §10 performance targets).

### 5.3 Stage 1.5 — rollback drill (mandatory before production)

Verifies the property-flip rollback path works on a live trading window in
staging without subscriber disconnect.

**Procedure:**
1. Confirm staging is running with `market.md-fix.enabled=true` and at least
   one subscriber session is bound to `fix.4.4.standard`.
2. Capture pre-drill state: subscriber `MDReqID` count, `RptSeq` watermarks
   per subscription.
3. Flip `market.md-fix.enabled=false` via runtime config push (no restart).
4. Observe: next outbound `35=W` / `35=X` to each subscriber is encoded by
   F-026's `DeltaEncoder` / `SnapshotEncoder`; `RptSeq` continues monotonically
   (since the source — `DepthCacheEntry.lastSequenceNumber()` — is unchanged).
   No session logout; no subscriber-side gap-recovery flow.
5. Wait ≥ 30 seconds; flip `market.md-fix.enabled=true`. Plugin path resumes.
6. Capture post-drill state; verify `RptSeq` continuity, subscription count
   equality, no subscriber-side error reports.

**Exit criteria:** all six steps complete with no subscriber-visible
discontinuity. Repeat at minimum once per week during the soak.

### 5.4 Stage 2 — production canary

A *single session* on production is bound to `fix.4.4.standard` while the
rest of the venue continues on F-026's pre-strangler path. Selection criteria
for the canary session:
- Non-critical client (test session, market-making heartbeat session, or an
  internal venue session whose downtime would not affect revenue).
- Subscribes to a representative instrument set (covers both common and
  long-tail symbols).
- Operator-controlled (the venue operations team can disconnect / reset on
  their own schedule).

`market.md-fix.parity-probe.enabled=true` remains active.

Duration: **minimum 3 production trading days**, including at least one
end-of-day / opening rotation.

**Exit criteria:**
- Probe `structural` and `tag_drift` counts remain zero.
- The canary client reports no decode failures or content discrepancies.
- Latency for the canary session is within ± 5% of the F-026 baseline measured
  on the same instrument set.

### 5.5 Stage 3 — production default

`market.md-fix.enabled=true` is the venue default. Per-session `format-id`
mappings are populated for every 4.4 SenderCompID. The compat-default flag
is initially set `true` to catch any session whose mapping was missed in the
config push; once `mappingTable()` is verified to cover all live
SenderCompIDs, the flag is set `false` (matching the design.md §7.4 steady
state).

`market.md-fix.parity-probe.enabled` is gradually rolled back as confidence
builds: enabled for the first week post-flip, then sampled (1 in 10
sessions), then disabled entirely at the end of the soak.

**Exit criteria for Stage 3:**
- Every 4.4 SenderCompID has an explicit `format-id` mapping.
- `compat-default=false`.
- Probe `structural` and `tag_drift` counts remain zero for one full week
  post-flip.

Once Stage 3 closes, **T-0108 sub-scope F is filed** as a separate task: F-026
encoder removal (deletes `MarketDataFIXAcceptor`'s `DeltaEncoder` /
`SnapshotEncoder` paths). The probe (§4) is also removed in that task because
it depends on F-026's encoders being callable.

## 6. Monitoring + alerts

Metrics emitted during the cut-over:

| Metric | Type | Tags | Purpose |
|---|---|---|---|
| `md.fix.parity.observations` | counter | `bucket={identical,mig2_jitter,structural,tag_drift}` | Total observations classified by the probe |
| `md.fix.parity.divergence` | counter | `bucket={structural,tag_drift}`, `formatId`, `severity={warn,critical}` | Non-acceptable divergences only; alert source |
| `md.fix.dispatcher.encode.duration` | timer | `formatId`, `msgType` | Per-plugin body-encode latency |
| `md.fix.dispatcher.events.total` | counter | `formatId`, `msgType` | Throughput of plugin dispatches |
| `md.fix.resolver.logons` | counter | `outcome={bound,reject}`, `formatId`, `rejectReason?` | Logon-time resolution outcomes |
| `md.fix.subsystem.enabled` | gauge | — | 1 if `market.md-fix.enabled=true`, else 0 |

Alert thresholds:

- `md.fix.parity.divergence{bucket=tag_drift} > 0` → **critical**, page on-call.
- `md.fix.parity.divergence{bucket=structural} > 0` → **warn**, ticket.
- `md.fix.resolver.logons{outcome=reject, rejectReason=DIALECT_NOT_LOADED} > 0`
  → **warn**, ticket (indicates a mapping config error).
- `md.fix.subsystem.enabled` changes during a trading window → **info**, audit.

Dashboard panels (Grafana, location TBD by operations):
- Parity counters over time, stacked by bucket.
- Per-`formatId` encode latency histogram.
- Logon outcome breakdown by `formatId` and `rejectReason`.
- A binary timeseries of `md.fix.subsystem.enabled` against subscriber count
  per dialect (so a flip is visible against the population it affected).

## 7. Open items / risks / next tasks

### 7.1 Open items left to implementation

- **Probe location decision.** §4.1 places the probe inside
  `MdFixEventDispatcher`. An alternative is a post-encode tee in F-026's
  `IoDispatcher` (closer to the wire, more comprehensive but harder to
  retrofit). Sub-scope B implementation decides.
- **MIG-2 sentinel substitution.** §4.2's divergence classifier substitutes
  MIG-2 fields with sentinels before comparison. The exact sentinel format and
  the parser that recognises MIG-2 fields per FIX 4.4 dictionary is an
  implementation detail for sub-scope B.
- **Probe disable mechanism in production.** `market.md-fix.parity-probe.enabled`
  is a runtime config flag; sub-scope C verifies the flag's runtime toggle
  works end-to-end without subscriber disconnect.

### 7.2 Residual risks

| Risk | Likelihood | Impact | Mitigation |
|---|---|---|---|
| Probe-induced latency regression on the dispatch path | Low | Medium (subscriber-visible) | Probe is opt-in; not enabled in production after the soak |
| MIG-2 sentinel parser misclassifies a real drift as jitter | Low | High (silent parity gap) | Sub-scope B tests include negative cases — synthetic drifts injected into MIG-2 fields verify the classifier still flags them via the non-MIG-2-field check |
| `market.md-fix.enabled` flag flip race against the matching dispatch thread | Low | Medium (one event encoded by mixed paths) | The flag is read by the dispatcher per event; the dispatcher is single-threaded on the matching dispatch thread. The volatile read of the flag is monotonic — a flip is observed atomically. Verified by an existing IT (T-0106's `MdFixRegistryBootFailureIT` exercises mid-test flag changes). |
| Per-session mapping changes during a session's lifetime | Low | Low (effect deferred to next logon) | At-logon-only resolution semantic (§2). Operators are documented to expect this. Monitoring on `md.fix.resolver.logons` shows the new binding taking effect on reconnect. |
| Rollback gate condition not detected promptly | Medium | High (subscribers see drift before disable) | Alert thresholds in §6 fire on the first `tag_drift` or `structural` count. On-call runbook (sub-scope D) wires the alert to a paging channel. |

### 7.3 Next tasks (filed after T-0108)

- **Sub-scope F (F-026 encoder removal)** — filed once Stage 3 soak completes.
  Removes `MarketDataFIXAcceptor`'s `DeltaEncoder` / `SnapshotEncoder` paths,
  the parity probe (§4), and the `market.md-fix.migration.f026-compat-default`
  flag itself. After this task, the rollback path collapses to "disable
  entire subsystem" (`design.md` §7.4 steady-state).
- **Phase 2 (FIX 4.2 plugin)** — independent of T-0108. Can begin once
  Stage 2 (production canary) closes, since the canary stabilizes the F-038
  plumbing for new plugins to build against.

## 8. Change log

### 2026-05-19 — Initial draft (T-0108 sub-scope A)

- Cross-referenced design.md §7.4 for pre-decided cut-over design.
- §2 documented the at-logon-only dialect binding semantic.
- §3 resolved the subscription handoff question: no migration needed
  (body-encoder-only cut); operator-initiated reconnect is the propagation
  mechanism for mapping changes; full subsystem disable is the only
  mid-session-effective override.
- §4 specified the live-load wire-parity probe (tee shape, divergence
  taxonomy, reporter surface).
- §5 documented the four-stage rollout (dev / staging / canary / default)
  with explicit exit criteria.
- §6 cataloged metrics and alert thresholds.
- §7 listed open implementation decisions, residual risks, and successor
  tasks.
