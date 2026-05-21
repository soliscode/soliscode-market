# Design Review: Market Data — 2026-05-18

> Reviewer: .ai/agents/system-review/market-data-validator.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. [SUB-6 / missing, RptSeq consistency when `BookDelta` and `BookChanged` are mixed, confirm dispatcher reads the same sequence number regardless of which event type triggered the encode]
2. [missing, initial-snapshot race between subscribe-time snapshot delivery and in-flight `BookDelta` encoding not explicitly ordered by the design]
3. [missing, slow-subscriber coalescing on the FIX MD plugin path: the strangler-fig preserves F-026's Rule IMD-08 slot machinery, but the design does not state that the coalescing slot upgrade (DELTA→SNAPSHOT) reads `DepthCache` via `DepthCacheSnapshotProvider` rather than from the raw `BookDelta` buffer — confirm this is preserved post-strangler]
4. [DIA-1 / missing, the `market.md-fix.migration.f026-compat-default` compat flag applies only when `BeginString=FIX.4.4`, but this constraint is stated only in the Edge Cases section, not in Rule MIG-4 itself — close the gap so Rule MIG-4 and the config table are consistent]
5. [missing, the halt-broadcast path (`BookChanged` with frozen book state, Rule IMD-09 / IMD-10) is not listed among the triggers for `encodeSnapshotFullRefreshBody` in §4.4 — the method signature comment says "halt / EOD broadcast" but the triggering event is a `BookChanged` from the matching layer; clarify whether the dispatcher treats this as a `BookChanged` event or as a distinct `HaltEvent` type]
6. [OBS-2 / missing, the "exactly once per qualifying window" semantics for `MD-PLUGIN-DEGRADED` stated in the Edge Cases section are not codified in Rule OBS-2 — the rule says "three consecutive failures … MUST raise" without specifying that subsequent in-window failures must not re-fire the event]
7. [missing, the `SubscriptionRegistry` is declared a shared platform component (SUB-1) but the existing F-026 `SubscriptionRegistry` owns per-subscriber coalesce slots and MDReqID tracking; the design states these are "untouched," yet the registry must now also carry plugin-local state (SUB-2); the design should explicitly state which fields of `SubscriptionRegistry` are owned by the platform layer vs. the plugin-local state slot]

---

## Blocking Issues

None.

---

## Well-Specified Areas

**Plugin SPI scope boundary (D1 resolution).** The translation-only surface is precisely drawn: plugins own body encoding (`encodeBody` family) and per-session framing (`frameForSession`), while session machinery, subscription registry, entitlement checks, and fan-out dispatch are platform-owned. The rationale in §3 is clearly traced to FMP-4 and SUB-1. No ambiguity remains between plugin responsibilities and platform responsibilities.

**Two-stage encode architecture (§4.4 + §4.5).** The body-once / frame-per-session split is well-motivated and correctly identifies the O(N plugins) vs. O(N subscribers) cost reduction. The allocation-free constraint on the matching dispatch thread (FMP-5) is correctly scoped: body encode on the matching thread must be allocation-free; framing on writer threads may allocate. This mirrors F-026 Rule D-06's serialize-once invariant and extends it cleanly to the multi-plugin world.

**Overlay composition algorithm (§6).** The six-step merge algorithm is precise: extendsBase resolution, overlay-of-overlay rejection, duplicate-overlay rejection, per-tag conflict detection, message-extension validation, and new-message-type addition. EXT-4 conflict detection falls naturally out of the merge step rather than being a runtime defensive check. The worked example (`fix.4.4.acme-2025`) makes the mechanism concrete and verifiable.

**Boot-time fail-fast for all structural errors.** Rules FMP-3, EXT-2, EXT-4, EXT-5, EXT-6, DIC-2, DIC-3, DIC-6, DIA-3, DIA-7 all require boot failure rather than degraded operation. The boot sequence diagram (§8.5) correctly sequences discovery → identity validation → dictionary merge → safe-proxy wrapping → dialect-config validation → plugin start, so each failure point produces a clear error before any session is accepted. This is strictly better than F-026's existing approach of silent operational degradation.

**`SafePluginProxy` isolation guarantee (§5.1 / §9).** Every plugin is wrapped in a uniform proxy that intercepts all SPI methods, catches exceptions, increments the per-plugin sliding-window counter, and emits `MD-PLUGIN-DEGRADED` via `AdminBroadcastChannel`. The zero-length body return on exception correctly produces a `RptSeq` gap visible to the subscriber (who then re-subscribes), rather than an incorrect or partial message. This isolates plugin failures from the matching thread and from other plugins (FMP-6).

**Per-session dialect resolution (DIA-1 through DIA-7).** The explicit SenderCompID → formatId config mapping with deterministic fail-fast semantics is the right approach: no heuristic BeginString matching, no Logon-payload guessing, no last-wins ambiguity. DIA-4 and DIA-5 (BeginString and ApplVerID checks at Logon) close the gap where a valid SenderCompID mapping could be routed to a wrong-version plugin.

**RptSeq consistency (SUB-6 and Rule IMD-06).** Sourcing all per-instrument sequence numbers from `DepthCacheEntry.lastSequenceNumber()` (T-0104) for all plugins, both FIX MD and SBE, ensures a session on `fix.4.4.standard` and a session on `fix.4.2.standard` subscribed to the same instrument observe the same per-instrument counter. This is correctly stated in Rule SUB-6, in the design note for the two-stage dispatcher (§3 derivation table), and in §7.2 (F-026 strangler "untouched" list).

**F-026 strangler scope (§7).** The seam is identified precisely at the `MdMessageEncoder` body-encoder boundary. Per-session FIX framing, MDReqID substitution, pending-slot coalesce machinery, writer thread pool, and entitlement model are all explicitly listed as untouched. The parity verification protocol (AC-4 wire-diff, MIG-2 non-deterministic-field enumeration) is detailed and verifiable.

**Subscription idempotency, authorization, and lifecycle.** SUB-4 (duplicate subscribe is no-op), SUB-5 (authorization is plugin-agnostic and uses F-026's entitlement model), SUB-3 (no subscription persistence), and the Edge Cases table cover all normal lifecycle paths.

**Observability surface.** Per-plugin error counter (OBS-1), degraded admin event (OBS-2), loaded-plugins actuator endpoint (OBS-3), lifecycle log lines (OBS-4), dialect-resolution Logon log lines (OBS-5), and performance targets (§10) together constitute a complete operator visibility surface. The metric naming convention `md.fix.plugin.errors{formatId=X,schemaVersion=Y}` is consistent with F-037's `md.plugin.errors{plugin=X}` convention (modulo the `schemaVersion` dimension addition, which is appropriate since F-038 adds multi-version plugins).

**Relationship to F-037 SBE plugins.** The two-parallel-SPIs decision (D5 resolution) is correctly reasoned: the SBE shape (broadcast, stateless, plugin-owns-channel, once-encoded) and the FIX shape (per-session, session-stateful, platform-owns-channel, body-once + frame-per-session) are fundamentally different; a unified SPI would require a `MdSbeChannelBinding` abstraction stretched across Aeron multicast and per-subscriber TCP. Keeping SPIs parallel doubles surface area but halves per-SPI complexity. CO-1 from F-037 (FIX MD stays unchanged) is superseded by F-038's strangler-fig plan, which is the correct disposition.

**Dictionary load timeout (DIC-6).** The configurable boot-timeout on dictionary parse + overlay merge prevents unbounded boot stall from a pathological plugin. The default of 30 s is generous relative to any reasonable XML parse time; it exists as a safety valve. This is more precise than F-037's equivalent (F-037 has no dictionary at all, so the analogous risk does not exist there).

**Configuration table completeness.** The nine configuration parameters in requirements.md cover: master enable/disable, per-plugin enable/disable, per-session dialect mapping, migration compat flag, degraded-event threshold and window, inbound validation strictness, dictionary load timeout, and plugin-private config namespace. All parameters have documented defaults and descriptions.

---

## Gaps Found

### Gap 1 — RptSeq source ambiguity for mixed BookDelta / BookChanged streams

**Rule:** SUB-6, IMD-06 (F-026)
**Scenario:** F-026 Rule IMD-02 states that the matching layer emits a `BookDelta` *in place of* (not in addition to) a `BookChanged` for each book-changing operation. The per-instrument sequence counter is shared between both event types. F-038 design §7.2 says "RptSeq sourcing from `DepthCacheEntry.lastSequenceNumber()` (T-0104) — Untouched." However, the two-stage dispatcher in §4.4 calls `encodeSnapshotFullRefreshBody` for `BookChanged` events and `encodeIncrementalRefreshBody` for `BookDelta` events. The design does not explicitly state that both paths read the same `DepthCacheEntry.lastSequenceNumber()` counter, or whether for `BookDelta`-triggered encode the dispatcher reads the sequence number from the `BookDelta` event buffer directly (as F-026 does) vs. re-reading the `DepthCacheEntry`. If these two sources can diverge during the seq-lock retry on `DepthCacheEntry`, a plugin could stamp a stale `RptSeq`.

**Subscriber impact:** A subscriber on `fix.4.2.standard` could receive `RptSeq=N` for an event that `fix.4.4.standard` delivered as `RptSeq=N+1` if the two plugins read the sequence number from different sources at different moments. This violates Rule SUB-6.

**Recommended fix:** §4.4 should state explicitly: "For `BookDelta`-triggered body encodes, `RptSeq` is read from the `BookDelta` event's own sequence number field (which is the per-instrument counter at emission time, guaranteed current); for `BookChanged`-triggered body encodes, `RptSeq` is read from `DepthCacheEntry.lastSequenceNumber()` post-apply. In both cases the dispatcher passes `RptSeq` to the plugin as part of the event argument, not as a side-channel read — guaranteeing that all plugins for a given event receive the same value." This is likely the intended behaviour but must be made explicit.

---

### Gap 2 — Initial-snapshot delivery ordering relative to in-flight plugin body encodes

**Rule:** IMD-04 (F-026), §8.3 data-flow (F-038)
**Scenario:** Rule IMD-04 and §8.3 of F-038 state that on subscribe, the platform calls `plugin.encodeSnapshotFullRefreshBody(snapshotEvent, buf)` for the initial snapshot and then schedules framing on the writer thread. F-026 Rule IMD-04 step 4 says "No delta is delivered to a newly subscribed incremental subscriber until the initial snapshot has been sent." F-038 design §8.3 shows `requestImmediateSnapshot` → `encodeSnapshotFullRefreshBody` → `schedule frame` on writer thread. However, the `MdFixEventDispatcher` is also calling `encodeIncrementalRefreshBody` on the matching dispatch thread concurrently with the subscribe flow, which runs on a session thread. If a `BookDelta` event arrives and the dispatcher schedules a frame for the session's writer thread before the subscribe-path snapshot frame reaches the same writer thread, the subscriber receives a `35=X` before the initial `35=W`.

**Subscriber impact:** The subscriber's `RptSeq` baseline is not established before the first delta arrives. It must immediately gap-recover via re-subscription, which defeats the initial-snapshot guarantee.

**Recommended fix:** The design should state that the subscription record in `SubscriptionRegistry` is marked `PENDING_SNAPSHOT` until the initial snapshot frame is acknowledged by the writer thread, and that the dispatcher skips scheduling incremental frames for sessions in `PENDING_SNAPSHOT` state. This sequencing invariant is implied by F-026 but must be made explicit in F-038 because the dispatcher is now a separate new component.

---

### Gap 3 — Coalescing slot upgrade reads DepthCache via which mechanism?

**Rule:** IMD-08 (F-026), §7.2 (F-038 "pending-slot coalesce machinery — Untouched")
**Scenario:** F-026 design §"Slow-Subscriber Coalescing Degradation" states that on coalesce the writer-thread I/O path encodes a fresh `35=W` from the current `DepthCache` state. F-038 says this machinery is "untouched." The issue is that the body encoder for the coalesced snapshot must now go through the plugin's `encodeSnapshotFullRefreshBody` method rather than F-026's old `MdMessageEncoder.encodeSnapshotFullRefresh`. The design does not explicitly state how the coalesce machinery invokes the plugin for the coalesced snapshot body — whether it calls the plugin's SPI method via `SafePluginProxy`, or whether F-026's pre-strangler encoder is still invoked directly in the coalesce path (leaving a code path that bypasses the plugin, violating FMP-1).

**Subscriber impact:** If the coalesce path still invokes F-026's pre-strangler encoder for the `35=W` body, the reference FIX 4.4 plugin's `encodeSnapshotFullRefreshBody` is bypassed for coalesced snapshots, potentially producing different wire bytes from what `fix.4.4.standard` would produce. For overlay sessions (e.g., `fix.4.4.acme-2025`), the coalesced snapshot would be missing overlay tags.

**Recommended fix:** §7.2 should add a row to the "untouched" table noting: "Pending-slot coalesce machinery — coalesce-triggered `35=W` encode now routes through the bound plugin's `encodeSnapshotFullRefreshBody` via the `MdFixEventDispatcher` / `SafePluginProxy` path, not through a direct `MdMessageEncoder` invocation. This is the one place where 'untouched machinery' must still be wired to the new body-encode path."

---

### Gap 4 — MIG-4 compat flag constraint not codified in the rule text

**Rule:** MIG-4, DIA-1
**Scenario:** Rule MIG-4 states: "Dialect resolution MUST default unmapped 4.4 SenderCompIDs to `fix.4.4.standard` ONLY when an explicit migration-compat config flag is enabled." The phrase "unmapped 4.4 SenderCompIDs" implies the default applies only to sessions whose `BeginString` is `FIX.4.4`. However, the rule body does not say "4.4" — the rule title does but the normative text says "unmapped 4.4 SenderCompIDs" informally. The Edge Cases section is more explicit: "when `market.md-fix.migration.f026-compat-default=true` and the session's BeginString is `FIX.4.4`." If the compat flag were inadvertently applied to a `FIX.4.2` or `FIXT.1.1` session whose SenderCompID is unmapped, those sessions would be routed to `fix.4.4.standard` (a `BeginString=FIX.4.4` plugin), which would then fail DIA-4 (`BEGINSTRING_MISMATCH`). The outcome is correct (Logon reject) but the route to that outcome is confusing and may trip up implementors.

**Subscriber impact:** None at runtime (DIA-4 catches it). Risk is implementation confusion: an implementor reading only Rule MIG-4 might apply the compat default to any unrecognised session, not just `FIX.4.4` sessions.

**Recommended fix:** Add to Rule MIG-4: "The compat default MUST apply only to sessions whose incoming `BeginString` is `FIX.4.4`; sessions with any other `BeginString` MUST be rejected per Rule DIA-2 regardless of the compat flag." Remove the implicit narrowing from the Edge Cases table into the rule text.

---

### Gap 5 — Halt/EOD broadcast triggering event type not specified in SPI §4.4

**Rule:** IMD-09, IMD-10 (F-026); §4.4 (F-038)
**Scenario:** §4.4 lists `encodeSnapshotFullRefreshBody` as triggered by "`BookChanged` from matching layer, or subscribe-time snapshot, or halt / EOD broadcast." F-026 Rule IMD-09 and IMD-10 state that halt and EOD are delivered as `MarketDataSnapshotFullRefresh (35=W)` triggered by a `BookChanged` event with frozen / empty book state. The design implies halt/EOD uses `BookChanged` as its wire trigger. However, F-026 design §"Phase Interactions" says the matching layer emits `BookChanged` on halt, whereas `SecurityStatusBody` (35=f) is a separate event for phase transitions. The distinction matters for F-038: `encodeSnapshotFullRefreshBody` and `encodeSecurityStatusBody` are separate SPI methods. If halt uses `BookChanged` → `encodeSnapshotFullRefreshBody`, the plugin body includes the book depth snapshot but no `SecurityTradingStatus` (unless the `TRADING_STATUS` field group is active and the plugin encodes it as a separate `35=f`). The design does not specify what the dispatcher calls on halt: one `encodeSnapshotFullRefreshBody`, one `encodeSecurityStatusBody`, or both.

**Subscriber impact:** If a plugin's `encodeSnapshotFullRefreshBody` does not know the halt event is a halt (it just sees a `BookChanged`), the plugin cannot encode `SecurityTradingStatus` in the snapshot body even if the `TRADING_STATUS` field group is active. This would regress F-026's AC-MD-52 / AC-MD-53 behaviour.

**Recommended fix:** §4.4 should explicitly list halt/EOD as follows: "A `BookChanged` event representing an instrument halt or EOD is delivered to `encodeSnapshotFullRefreshBody` with an event argument that includes a `haltReason` or `securityTradingStatus` field. The platform passes the SecurityStateEvent to `encodeSecurityStatusBody` separately for the `35=f` notification; `encodeSnapshotFullRefreshBody` delivers the frozen / empty depth snapshot in the same dispatch cycle." Or, if the design intends halt to not invoke `encodeSnapshotFullRefreshBody` (only `encodeSecurityStatusBody`), that must be stated explicitly.

---

### Gap 6 — OBS-2 "exactly once per qualifying window" not in rule text

**Rule:** OBS-2
**Scenario:** The Edge Cases section says: "failures older than the window age out. Three failures within the window raise `MD-PLUGIN-DEGRADED` exactly once per qualifying window — the event does not re-fire on every subsequent failure in the same window." Rule OBS-2's normative text says only: "Three consecutive failures from the same plugin within a 1-second sliding window MUST raise an admin event." If an implementor reads only the rule, they may fire the event on failure 3, 4, 5, ... within the same window, creating an event storm on a persistently degraded plugin.

**Subscriber impact:** None for subscribers. Operator impact: admin event spam when a plugin is in sustained failure.

**Recommended fix:** Add to Rule OBS-2: "The event MUST NOT fire again for the same plugin until the sliding window containing the qualifying breach expires and a subsequent window breach occurs (i.e., at most once per 1-second window per plugin)."

---

### Gap 7 — SubscriptionRegistry ownership boundary for coalesce slots and MDReqID tracking

**Rule:** SUB-1, SUB-2; §7.2 (untouched list)
**Scenario:** SUB-1 says the shared registry is platform-owned, keyed by `(session, instrumentId)`. SUB-2 says plugins may attach plugin-local extension state to each record. §7.2 says F-026's "pending-slot coalesce machinery" and "MDReqID substitution at frame time" are untouched. These two pieces of state (coalesce slot, MDReqID) currently live inside F-026's `SubscriptionRegistry` or `MarketDataFIXAcceptor`. After the strangler, if the registry is extracted as a shared platform component (SUB-1), these fields must follow it — but the design does not state whether coalesce slots and MDReqID fields are "platform state" (on the shared record) or "plugin-local state" (SUB-2 extension slot). This matters because: (a) MDReqID is dialect-agnostic and belongs in the platform record; (b) coalesce slot contents (the encoded body bytes) are dialect-specific — a `35=W` body from `fix.4.4.acme-2025` is not interchangeable with one from `fix.4.4.standard`. If one coalesce slot is shared across dialects, the coalesced body would be from the wrong encoder.

**Subscriber impact:** If a session bound to `fix.4.4.acme-2025` receives a coalesced `35=W` body that was encoded by `fix.4.4.standard` (because the coalesce slot holds the platform's encoded body rather than the plugin's), the subscriber will receive a snapshot missing overlay tags 5001/5002. This is a correctness issue for overlay sessions under back-pressure.

**Recommended fix:** §7.2 or §5.2 should explicitly state: "The coalesce slot is plugin-scoped (one slot per `(session, instrumentId, plugin)` triple, not per `(session, instrumentId)` alone). MDReqID is platform-scoped (one value per `(session, instrumentId)`). The `SubscriptionRegistry` shared record carries `MDReqID` and the base subscription metadata; the plugin-local extension state slot (SUB-2) is the storage location for the coalesce slot and dialect-specific subscription parameters."

---

## Cross-Feature Inconsistencies

**F-037 Rule CO-1 vs. F-038 strangler.** F-037 Rule CO-1 states "The existing `MarketDataFIXAcceptor` + Rule-IMD-08 slot machinery is not modified by this feature. SBE MD runs as a parallel subsystem." F-038's strangler migrates `MarketDataFIXAcceptor`'s body encoder to the plugin path. This is not a conflict — F-037 was written when F-026 was the sole FIX MD path; F-038 supersedes CO-1 for F-026. However, F-037's requirements document should note the dependency: once F-038 Phase 1 completes, CO-1's premise is no longer accurate. This should be flagged in F-037's requirements as "see F-038 MIG-1" rather than left as a silent inconsistency.

**F-026 Rule IMD-12 (relay DELTA frame) and F-038.** F-038 design §7.2 lists "Pending-slot coalesce machinery, writer pool, MDReqID substitution" as untouched. It does not mention whether the relay channel protocol (IMD-12 DELTA frame type `0x05`) is also untouched. Because F-038's `MdFixEventDispatcher` is a new component that routes events to plugins before they reach the writer pool, it is possible that the dispatcher's interaction with the relay's frame-type protocol is not fully specified. The design should confirm that relay DELTA frame emission is still driven by the existing writer-pool path (not by the dispatcher), and that the relay's per-subscriber boolean flag and coalescing rules are unaffected by the multi-plugin architecture.

**F-013 MDA-05 and F-038 SUB-3.** F-013 MDA-05 says "Subscription state is not replicated between primary and standby." F-038 SUB-3 says "Subscriptions MUST NOT be persisted across venue restarts in v1." These are consistent but F-038's dependencies table lists F-014 (Session-Layer Recovery) as "interacts-with — once plugins own subscription state, the HA model must replicate that state on failover. Out of scope for v1; flagged for downstream impact." This is correctly flagged but the dependency should also be recorded in F-013's requirements as a forward-reference, since F-013's MDA-05 will need to be revisited when F-038 plugin-local subscription state is added to the HA replication scope.

**F-006 D-06 (serialize-once) and F-038 per-session framing.** F-006 Rule D-06 says "Snapshot body… is encoded once per book change; per-session FIX framing… is applied at write time." F-038 §4.4 and §4.5 extend this correctly: body is encoded once per plugin per event; framing is applied once per `(session, plugin)` pair. There is no inconsistency in principle, but F-006's D-06 language ("once per book change") should be read as "once per plugin per book-changing event" in the F-038 context. This is not an error in F-038 but worth noting for readers who implement from F-006.

---

## Configuration Gaps

The F-038 configuration table is complete relative to the rules. There are three items worth noting:

**No equivalent to `market.market-data.pool-size` or buffer-size for plugin body-encode buffers.** F-037 has `market.md-sbe.default-plugin.encode.buffer-bytes` (default 8192). F-038 §4.4 states that body-encode methods write into a "caller-supplied buffer" but the design does not document who owns that buffer, how it is sized, or whether it is configurable. For a 10-level `35=W` body at FIX 4.4 tag overhead (~50–70 bytes per level entry × 10 levels = ~600–700 bytes), 8192 bytes is likely sufficient, but the default and configuration key should be documented. This is a condition, not a blocking issue, because the mechanism (pre-allocated, caller-supplied buffer) is stated.

**No `market.md-fix.migration.f026-compat-default` expiry or removal reminder.** The compat flag is documented as a "one-shot migration affordance" but there is no configuration key or documentation field indicating it should be removed after migration. An annotation or doc note alongside the config entry ("remove once all SenderCompIDs have explicit `format-id` mappings") would reduce the risk of it being left permanently enabled.

**`market.md-fix.plugins.<formatId>.config.*` namespace is opaque.** This is documented as "Reserved namespace for plugin-private configuration. Opaque to the venue; passed to the plugin at registration." There is no documentation of how the plugin receives this config (method name, type), which makes the SPI definition incomplete for third-party authors. This should be addressed in the Phase 4 third-party plugin guide (FMP-8 / §12 Phase 4) and a forward-reference note added to the config table.
