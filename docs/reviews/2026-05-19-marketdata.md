# Design Review: Market Data — 2026-05-19

> Reviewer: docs/archive/ai-tooling/agents/system-review/market-data-validator.md
> Focus: F-038 cut-over (`docs/system-design/features/038-fix-market-data-plugins/cutover.md` + design.md §7)

## Market Data Validator — F-038 Cut-Over Review

**Status: APPROVED WITH CONDITIONS**

---

### Conditions (must be resolved before the cut-over proceeds to Stage 2 / production)

**C-1 — Probe scratch-buffer allocation contract is under-specified (§4 / §4.4)**

cutover.md §4.4 asserts that the probe "does no allocation (reuses the scratch `body_f026` buffer in the dispatcher's existing per-plugin buffer pool)." This claim is not fully grounded:

- design.md §4.4.1 specifies exactly **one dispatcher-held buffer per loaded plugin**, used for that plugin's own `encodeBody*` call. There is no second buffer in the per-plugin pool described there for the probe's `body_f026` path.
- If the probe invokes `DeltaEncoder.encode` / `SnapshotEncoder.encode` into a separate buffer, that buffer must either (a) be an additional pre-allocated buffer in the dispatcher — which is not described in design.md §4.4.1 — or (b) be a separate fixed allocation owned by the probe component itself.
- The phrase "per-plugin buffer pool" is misleading: design.md §4.4.1 describes a single buffer reference per plugin, not a pool.
- This is a gap because the probe runs on the matching dispatch thread (§4.1 step 2), and the allocation-free invariant (FMP-5 / Constitution §3 N-03) applies there. If `body_f026` is not pre-allocated at boot, the probe path silently breaks the allocation-free constraint during the soak window.

**Required fix:** cutover.md must explicitly state where the `body_f026` scratch buffer is allocated (boot-time, by the probe's own init path), how it is sized (same 8 KB default as the plugin buffer per design.md §4.4.1), and confirm it is held for the lifetime of the probe (not per-event). The phrase "per-plugin buffer pool" must either be corrected or cross-referenced to a described structure.

**C-2 — RptSeq continuity across disable/re-enable is claimed but the coalesce DELTA→SNAPSHOT upgrade path is not verified for the re-enable direction**

cutover.md §3 (rollback drill step 4) asserts "`RptSeq` continues monotonically (since the source — `DepthCacheEntry.lastSequenceNumber()` — is unchanged)." This is correct for the disable direction: F-026's `DeltaEncoder` reads the same `DepthCacheEntry.lastSequenceNumber()` source per design.md §7.2.

However, §3.1 introduces a complication in the re-enable direction: when the subsystem is re-enabled after a disable, plugin-extension coalesce slots "may carry stale bytes from before the disable." The document states "the first event after re-enable rebuilds the slot fresh (Rule IMD-08's upgrade pathway always re-encodes from the depth cache)." But there is a gap: if the coalesce slot was in DELTA state at the moment of disable (a subscriber had a pending `35=X` in the slot), the re-enable path would coalesce the plugin slot to a fresh SNAPSHOT — emitting a `35=W` with the current `RptSeq` to a subscriber that expected the next `35=X`. This is a valid re-sync point (full refresh re-baselines the subscriber), but the subscriber would observe a gap (`35=X` never arrived for the event that was in the slot at disable time, followed by a `35=W` with a higher `RptSeq`). cutover.md's rollback drill (step 6, "verify `RptSeq` continuity") does not differentiate between a clean enable path (no pending DELTA slots) and the case where one or more subscribers had pending DELTA slots at the moment of re-enable.

**Required fix:** The rollback drill in §5.3 must explicitly state how the `RptSeq` continuity check handles subscribers whose incremental slots were in DELTA state at the moment of disable. Either: (a) confirm that the `35=W` on re-enable is the expected recovery mechanism and the exit criterion allows for one gap-induced re-subscription per affected subscriber, or (b) specify that the drill must be run only after all pending DELTA slots have been drained (i.e., all subscribers are up to date before the disable). Without this, "verify `RptSeq` continuity" is ambiguous.

**C-3 — Mapping-table mutation semantics and their interaction with `market.md-fix.enabled` on the rollback path are inconsistent**

cutover.md §2 says: "Mapping table mutations have no effect on in-flight sessions … A live mapping change therefore propagates by reconnect." The rollback table row "Migrate session X back to F-026" specifies: "Remove `format-id` mapping; set `compat-default=false`; trigger reset. Logon fails with `INVALID_DIALECT_CONFIG` per DIA-2, falling back to F-026's pre-strangler path."

But design.md §7.4 step 2 (the fastest rollback path) says: "Set `market.md-fix.enabled=false` to immediately disable the entire FIX MD plugin subsystem." Once F-026's pre-strangler encoder classes are removed (post-MIG-5), step 2 is the **only** remaining rollback path. cutover.md §3's mapping-table row for "Migrate session X back to F-026" implies that removing a mapping + triggering a reset will route the session back to F-026's pre-strangler encoder on the next logon. This is correct only while MIG-5 preconditions are **not** yet met (pre-strangler classes still in the build). cutover.md does not state this precondition, creating potential confusion about which rollback path is valid at which stage.

**Required fix:** cutover.md §3's rollback table should note that the "Remove format-id mapping → DIA-2 → F-026 pre-strangler path" row is only valid while Rule MIG-5 preconditions are not yet satisfied (i.e., F-026's `DeltaEncoder` / `SnapshotEncoder` are still in the build). In Stage 3 (after MIG-5), that row is no longer valid — only the `market.md-fix.enabled=false` path remains. This bounds which rollback mechanism the operator must use at each stage.

---

### Well-Specified Areas

**Strangler-fig cut seam (design.md §7.1):** The body-encoder-only seam is correctly identified. The cut at `DeltaEncoder.encode` / `SnapshotEncoder.encode` is the right boundary: it separates "what tags appear" (dialect-specific, plugin-owned) from "who gets it and when" (platform-owned). The F-006 serialize-once invariant (Rule D-06) is explicitly preserved by the two-stage encode model. No DepthCache access pattern changes; `DepthCache` is still updated by `BookChangeConsumer` before any encode is invoked.

**Subscription state ownership:** cutover.md §3's core claim — that subscription state does not need to be migrated because the cut is body-encoder-only — is correct and consistent with design.md §5.2. `MarketDataFIXAcceptor.activeSubscriptions` / `SubscriptionRegistry` remains platform-side. The F-038 plugin runtime is invoked only to encode body bytes; it does not own or mutate subscription membership. The §5.5 (Stage 3) production default does not involve any SubscriptionRegistry migration. This is well-specified.

**At-logon-only binding semantic (§2):** The at-logon-only resolution model is clearly stated and the consequence (live mapping changes propagate only on reconnect) is spelled out with appropriate operator guidance. The rationale — avoiding dispatcher-side locking on the matching dispatch thread — is sound.

**`market.md-fix.enabled=false` as the fastest rollback path:** The property that full subsystem disable is mid-session-effective (no reconnect required) and preserves `activeSubscriptions` is well-stated in §3 and correctly cross-referenced to design.md §7.4. The mechanism — dispatcher bypasses the plugin path on the next outbound encode — is consistent with design.md §7.4 step 2.

**Live-load probe divergence taxonomy (§4.2):** The four-bucket classification (IDENTICAL, MIG-2 jitter, STRUCTURAL, TAG-DRIFT) is correct and complete relative to the MIG-2 non-deterministic field list. The sentinel-substitution approach for MIG-2 fields before comparison is sound. Gating the default-flip on zero STRUCTURAL / TAG-DRIFT counts across the full staging soak is the right bar.

**Rollout phasing (§5):** The four-stage progression (dev → staging soak → production canary → production default) is well-sequenced. The mandatory rollback drill (§5.3) before production entry is appropriate. The canary session selection criteria (non-critical client, representative instrument set, operator-controlled) are operationally sensible. The compat-default-to-explicit-mapping transition in Stage 3 correctly sequences after Stage 2 validation.

**RptSeq sourcing in the disable direction:** cutover.md §5.3 step 4 correctly identifies that `DepthCacheEntry.lastSequenceNumber()` is the `RptSeq` source for both the plugin path and F-026's pre-strangler path. Since the source is unchanged by the enable/disable flag, `RptSeq` monotonicity is preserved across the disable transition. This satisfies SUB-6.

---

### Gaps Found

**G-1 — The probe shape doubles encode cost on the matching dispatch thread during soak; the per-plugin buffer used for `body_f026` is unattributed (see C-1 above)**

This is the C-1 condition restated as a gap: the claim that the probe is allocation-free is architecturally load-bearing (it allows the probe to run in production during the soak tail, §5.3 step 4), but the buffer lifecycle for `body_f026` is not specified in either cutover.md or design.md.

**G-2 — No specification of what happens to in-flight `PENDING_SNAPSHOT` subscriptions under `market.md-fix.enabled=false`**

cutover.md §3.1 addresses coalesce slot state (plugin-extension path becomes unreachable) but does not address `PENDING_SNAPSHOT` state. Design.md §4.4.2 specifies that the dispatcher skips sessions in `PENDING_SNAPSHOT` state for incremental fan-out and delivers the initial snapshot via the matching dispatch thread. If `market.md-fix.enabled=false` is set mid-subscribe (between the `InitialSnapshotRequest` being enqueued and the dispatcher processing it), the dispatcher may skip the plugin-path `encodeSnapshotFullRefreshBody` invocation. The subscription would remain stuck in `PENDING_SNAPSHOT` indefinitely (no `35=W` delivered, per design.md §4.4.2 failure handling). cutover.md should state whether this scenario is possible and, if so, how the operator detects and clears it (e.g., whether the session-timeout machinery or the operator must disconnect the affected session).

**G-3 — No minimum probe-window duration requirement for the production soak tail**

§5.5 Stage 3 specifies the probe is gradually rolled back "during the first week post-flip, then sampled (1 in 10 sessions), then disabled entirely at the end of the soak." The document does not specify how long the "sampled" phase must run before disabling entirely. The soak tail is operationally significant: it is the last window in which STRUCTURAL / TAG-DRIFT can be caught before the probe is gone and sub-scope F (F-026 encoder removal) is filed. A minimum calendar duration for the sampled phase (analogous to the 5-day minimum for staging and 3-day minimum for canary) should be specified.

**G-4 — Rollback drill exit criteria do not specify behaviour when multiple plugins are loaded**

§5.3's rollback drill is written assuming a single plugin (`fix.4.4.standard`). In Stage 3 (production default), the venue may have multiple plugins loaded (e.g., an overlay plugin for a specific counterparty). The drill procedure does not describe how to verify that the `market.md-fix.enabled=false` flip correctly reverts **all** plugin paths, not just the standard plugin's. The exit criterion ("verify `RptSeq` continuity, subscription count equality, no subscriber-side error reports") should explicitly include sessions bound to overlay plugins if any are active.

---

### Cross-Feature Inconsistencies

**X-1 — cutover.md §3 refers to "§5.5 substrate's `SubscriptionRegistry`" but no §5.5 exists in the design.md cited structure**

The review prompt refers to "the §5.5 substrate's `SubscriptionRegistry` is untouched by the cut." cutover.md does not have a §5.5 SubscriptionRegistry reference; Stage 3 is §5.5 in cutover.md. This appears to be a reference to design.md §5.2.1 (`SubscriptionRegistry` concurrency contract), which is the platform-shared component. For clarity: the review prompt's reference to "§5.5 substrate" likely means the Stage 3 production default in cutover.md or design.md's component map. The actual `SubscriptionRegistry` concurrency contract is design.md §5.2.1. The cut is body-encoder-only and the `SubscriptionRegistry` is confirmed untouched — this is consistent across both documents.

**X-2 — cutover.md's rollback drill does not cross-reference Rule MIG-5 preconditions**

As noted in C-3: Rule MIG-5 (requirements.md) defines when F-026's pre-strangler classes may be removed. cutover.md §5.5 Stage 3 completion ("once Stage 3 closes, T-0108 sub-scope F is filed") triggers the sub-scope that removes F-026's encoders, which collapses the rollback space. cutover.md should explicitly state that the MIG-5 preconditions must be verified before sub-scope F is filed, or cross-reference requirements.md Rule MIG-5. This avoids the rollback collapse happening before the soak window confirms stability.

**X-3 — F-006 Rule D-06 (serialize-once) and F-038's two-stage encode: relay path not addressed in cutover.md**

F-006 §9 (relay architecture) specifies that the primary encodes once and publishes pre-encoded bodies to relay processes. design.md §7.2 notes that the relay-channel `DELTA` frame protocol (F-026 Rule IMD-12) is untouched by F-038. However, cutover.md does not mention relay deployments at any stage. In Topology B/C deployments using a relay tree, the probe's tee would run inside `MdFixEventDispatcher` on the primary; relays would receive and fan out the plugin-path bytes. There is no relay-specific exit criterion in any stage. If any venue deployment uses relay mode during the cut-over, the probe's comparison is valid (it compares pre-wire-path body bytes, relay simply fans out), but an operator could mistake relay-path latency metrics for plugin-path latency regressions. A note in §5.2 or §6 acknowledging relay deployments and confirming probe validity in relay mode would complete the coverage.

---

### Configuration Gaps

**CFG-1 — No specification of the `body_f026` scratch buffer's config key**

design.md §4.4.1 exposes `market.md-fix.<formatId>.max-body-bytes` (inferred from the sizing description) as the knob for the plugin's buffer size. If the probe needs a separate buffer for F-026's encoder output, its size should either inherit the same config key or have its own. cutover.md §4 does not specify a config key for the scratch buffer capacity. Given that F-026's `SnapshotEncoder` output is bounded by the same depth configuration as the plugin's output, the probe buffer can safely reuse the same sizing formula — but this must be stated explicitly.

**CFG-2 — No alert threshold specified for `md.fix.subsystem.enabled` flip during a trading window**

cutover.md §6 lists `md.fix.subsystem.enabled` changes as "info, audit." Given that this flag flip is the only mid-session-effective rollback and affects all sessions immediately, an info-level alert may be insufficient for production. The rollout playbook should specify whether an ops-team acknowledgement gate is required before the flag can be flipped during open trading hours, or whether the audit trail alone is sufficient. This is an operational completeness gap, not a design correctness issue.
