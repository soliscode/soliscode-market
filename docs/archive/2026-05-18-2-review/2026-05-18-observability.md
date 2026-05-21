# Design Review: Observability — 2026-05-18

> Reviewer: .ai/agents/system-review/observability-reviewer.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **[OBS-1 / Naming] `md.fix.plugin.errors` uses dot-notation with no `.total` suffix — inconsistent with the established counter convention.** Every other counter in the F-010 catalogue ends in `.total` (e.g., `matching.fills.total`, `session.messages.received.total`, `queue.outbound.overflow.total`). The proposed name `md.fix.plugin.errors` breaks this pattern and will confuse dashboard and alert queries. Recommended fix: rename to `md.fix.plugin.errors.total` in requirements Rule OBS-1, design §5.2, sequence diagram §8.4, and acceptance criterion AC-20.

2. **[OBS-1 / Naming] Subsystem prefix is `md.fix` while existing subsystems use single-word prefixes (`matching.*`, `session.*`, `queue.*`, `book.*`).** The two-segment prefix is not wrong in isolation but it is new — no existing metric family uses a dotted-subsystem prefix structure like `md.fix.*`. The naming rule in F-010 §Metric Naming describes a three-level hierarchy `<subsystem>.<object>.<measurement>[.<unit>]`; `md.fix.plugin.errors` puts the plugin as the fourth segment. A name like `mdfix.plugin.errors.total` preserves the single-segment subsystem pattern. This is a readability/consistency condition, not a blocker.

3. **[OBS-2 / Threshold rationale] The `MD-PLUGIN-DEGRADED` alert threshold (3 failures within 1 second) has no documented rationale.** F-010's alert rules all include a `Rationale` column explaining why the threshold is set at its specific value. The 3-failure/1-second setting is the default for the configurable parameters `market.md-fix.plugin-degraded.consecutive-failures` and `market.md-fix.plugin-degraded.window-seconds`, but neither the requirements nor the design explain why 3 and 1 second are the right defaults — why not 1 failure (fire immediately), or 10 failures, or a 5-second window? Without rationale, operators tuning these values have no guidance. Recommended fix: add a rationale note to Rule OBS-2 and to the Configuration table row for these two parameters — for example: "3 failures within 1 second is chosen to suppress transient one-off exceptions (e.g., a brief NullPointerException during startup warm-up) while flagging a plugin that is reliably failing on every encode call at production event rates."

4. **[OBS-2 / Event payload] `MD-PLUGIN-DEGRADED` payload `(formatId, schemaVersion, errorCount)` lacks operator-actionable context.** The admin event carries only the failure count but not:
   - The exception type / message of the most-recent failure (operators cannot tell from the event alone whether the plugin is throwing `NullPointerException`, `BufferOverflowException`, or `UnsupportedOperationException`).
   - The matching-layer event type that triggered the failure (e.g., was it `encodeIncrementalRefreshBody` or `encodeSnapshotFullRefreshBody`?).
   - The `instrumentId` at which the failure occurred (useful for isolating whether a plugin fails only on a specific instrument).
   Without these, an operator who receives the admin event must manually grep structured logs to identify the root cause. Recommended fix: extend the payload to `(formatId, schemaVersion, errorCount, lastExceptionType, lastExceptionMessage, lastEventType)`. `instrumentId` is optional but advisable. Add this to Rule OBS-2 and AC-19.

5. **[OBS-3 / Cardinality] Per-plugin error counter tags `(formatId, schemaVersion)` have bounded but undocumented cardinality.** For a venue with five loaded plugins the counter family produces at most 5 time-series — well within Prometheus TSDB limits — but the design does not document this bound. F-010 Rule O-06 documents the sessionId cardinality bound (`SenderCompID`) explicitly. F-038 should add an analogous note in requirements Rule OBS-1 and design §5.2 stating: "Plugin count is bounded by the number of discovered `ServiceLoader` registrations; in practice ≤ 20 per venue deployment. The `(formatId, schemaVersion)` tag pair produces at most one time-series per loaded plugin."

6. **[OBS-3 / Missing metric] No counter for `MD-PLUGIN-DEGRADED` event emissions.** The `SafePluginProxy` emits the admin event and increments the per-plugin error counter (OBS-1), but there is no metric counting how many times the DEGRADED threshold has been crossed per plugin. An operator watching metrics dashboards has no time-series signal for "has this plugin degraded (crossed the threshold) N times since startup" — only "has it had M individual errors." These are different: a plugin that consistently throws 2 errors per second never crosses the threshold but is still misbehaving. A plugin that has crossed the threshold 10 times since boot is a different concern from one that crossed it once. Recommended fix: add a counter `md.fix.plugin.degraded.total{formatId=X,schemaVersion=Y}` that increments once per qualifying window (i.e., once per `MD-PLUGIN-DEGRADED` event emission) in Rule OBS-1 and design §5.1.

7. **[OBS-4 / Missing metric] No per-session subscription count gauge.** The problem statement called out OBS-3 through OBS-5 as areas of concern, and the requirements do define dialect-resolution log lines (OBS-5) and the plugin discovery surface (OBS-3), but there is no metric for the number of active subscriptions per plugin or per session. For operators monitoring whether load is balanced across plugins, whether a single plugin is overloaded, or whether a specific session has accumulated more subscriptions than expected, there is no gauge to consult. Recommended fix: add `md.fix.subscriptions.active{formatId=X}` (gauge, tagged by formatId) to the OBS rules — either as OBS-3 (extending the discovery surface) or as a new OBS-6. A per-session variant tagged by `sessionId` is optional but would replicate the cardinality concerns noted below.

8. **[Cardinality / Per-session metrics risk] No per-session metrics are defined by F-038, which is intentionally safe — but the shared `session.*` counters from F-010 (`session.messages.received.total`, `session.messages.sent.total`, `session.orders.rejected.total`, etc.) already tag by `sessionId`. If F-038 later adds per-session metrics (e.g., a per-session subscription count from condition 7 above), it must follow F-010 Rule O-06's constraint that `sessionId = SenderCompID`, not a per-TCP-connection handle. This is not a gap in F-038 today, but the design should add an explicit callout in the OBS section noting that any future per-session metric added by FIX MD plugin tooling MUST inherit the `sessionId = SenderCompID` stability constraint from F-010 Rule O-06. Without this, the risk exists that a future implementer tags per-session plugin metrics by an ephemeral session handle.

9. **[Missing metric] No dictionary-load timing metric (OBS-5 gap from the problem statement brief).** The problem statement audit brief specifically identified "OBS-3 through OBS-5: per-session subscription metrics, per-dialect inbound/outbound counters, dictionary-load timing" as areas to check. Dictionary-load timing appears only in DIC-6's `load-timeout-seconds` enforcement — there is no metric for how long each plugin's dictionary actually took to load. For post-deployment debugging (slow boot, near-timeout dictionary merges), operators have no time-series or structured log field to consult. Recommended fix: emit a structured log line at INFO level upon each successful dictionary load with field `loadDurationMs` (or similar) — this does not require a metric gauge (boot is one-shot), but the field should appear in the Rule OBS-4 structured log specification for successful plugin load events. The current OBS-4 requirement only says "emit a structured log line at INFO level naming `formatId`, `schemaVersion`, and `extendsBase`" — add `loadDurationMs` as a required field on that line.

10. **[Missing metric / Trace context] No metric or log field for per-dialect inbound/outbound message counters.** The problem statement brief listed "per-dialect inbound/outbound counters" as an OBS item to verify. The F-010 catalogue has `session.messages.received.total` and `session.messages.sent.total` tagged by `sessionId`, but no per-formatId breakdown. Since each session is bound to exactly one plugin (Rule DIA-6), an operator could in principle aggregate these session counters by looking up each session's dialect in the `md.fix.plugins` actuator endpoint — but this requires a join across metrics and config, which is operationally awkward. Recommended fix: add a note in Rule OBS-1 (or a new OBS rule) that per-formatId inbound/outbound message aggregates are derivable from existing `session.*` metrics by grouping sessions by their resolved `formatId`; OR add dedicated `md.fix.inbound.messages.total{formatId=X}` and `md.fix.outbound.messages.total{formatId=X}` counters to avoid the join dependency. The former (derivable) avoids counter duplication but requires Prometheus recording rules or Grafana transforms; the latter is simpler for operators.

11. **[Trace context / Encode body → frame split] No explicit trace-context propagation design across the `encodeBody` / `frameForSession` split.** The two-stage encode architecture (body once on the matching dispatch thread, frame per session on writer threads) means a single matching event fans out across multiple threads. If a plugin error occurs in `frameForSession`, the structured log entry (from the `SafePluginProxy`) will reflect a writer-thread context, not the matching-thread context. The `event` fields for such errors may be missing or wrong for `instId`, `orderId`, etc., because those values exist in the `bodyBytes` buffer but are not decoded by the error-logging path. Recommended fix: clarify in the design §9 error-handling table what fields the `SafePluginProxy` logs when `frameForSession` throws — at minimum `formatId`, `schemaVersion`, `sessionId`, and the exception. This is a design clarification condition, not a blocking gap, because the matching-thread body-encode errors (which are the higher-frequency path) do log in the correct context.

12. **[Alert rules] No alert rule for sustained `md.fix.plugin.errors.total` growth.** The F-010 alert rules table (design.md) does not include an entry for the new F-038 per-plugin error counter. If a plugin is silently accumulating errors at a rate that never crosses the 3-within-1-second threshold (e.g., 1 error every 2 seconds for hours), `MD-PLUGIN-DEGRADED` never fires, but the plugin is degraded. Recommended fix: add an alert rule to the F-010 alert rules table (or to F-038 requirements OBS section) of the form: "`md.fix.plugin.errors.total` rate > 0 sustained for ≥ 3 consecutive reporting intervals → page on-call; rationale: a plugin accumulating errors at a sub-threshold rate is silently dropping MD events to all bound sessions."

---

## Naming Findings

**F-038-N1 — Missing `.total` suffix on `md.fix.plugin.errors`.**
Every other accumulating counter in the F-010 catalogue ends in `.total`. The proposed name `md.fix.plugin.errors` (used in OBS-1, Rule text, design §5.2, diagram §8.4, and AC-20) is missing this suffix. Correct form: `md.fix.plugin.errors.total`.

**F-038-N2 — Novel two-segment subsystem prefix `md.fix`.**
All existing subsystem prefixes are single-word: `matching`, `session`, `queue`, `book`. The new prefix `md.fix` introduces a compound namespace that is not documented as a convention extension. If retained, the F-010 naming rules (requirements.md) should be updated to explicitly acknowledge `md.fix` as the approved MD subsystem prefix namespace. If not retained, a single-word prefix like `mdfix` or `marketdata` would be consistent with the existing pattern.

**F-038-N3 — No naming inconsistency with tag keys.**
The `formatId` and `schemaVersion` tag keys used in F-038 are consistent with F-037's `(formatId, schemaVersion)` identity surface. No issues found.

---

## Cardinality Assessment

**`(formatId, schemaVersion)` tag pair** — bounded by the number of loaded plugins. In practice 1–20 per venue. No cardinality risk. Not documented in F-038; see Condition 5.

**`sessionId` tag (inherited from F-010 session metrics)** — F-010 Rule O-06 defines `sessionId = SenderCompID`, which is a stable string (not a per-TCP-connection handle). F-038 does not introduce any new `sessionId`-tagged metrics in its current form. Risk: future additions. See Condition 8.

**Plugin-local subscription state** — not expressed as a metric tag in F-038. The shared `SubscriptionRegistry` (SUB-1) does not expose per-subscription metrics in F-038's current OBS rules. No cardinality concern today, but the absence of the subscription-count gauge (Condition 7) is a functional gap rather than a cardinality safety concern.

**`MD-PLUGIN-DEGRADED` admin event fan-out** — the event is emitted once per qualifying window, not once per error. No cardinality or flooding concern.

---

## Catalogue Gaps

**Gap 1 — Dictionary load duration not logged (OBS-4).** See Condition 9. Impact: operators cannot diagnose slow boot or near-timeout dictionary merges after deployment. Priority: low (boot is one-shot; the timeout config provides an indirect bound).

**Gap 2 — No `MD-PLUGIN-DEGRADED`-emission counter metric.** See Condition 6. Impact: operators cannot distinguish "plugin had one bad second six months ago" from "plugin degrades every hour." Priority: medium.

**Gap 3 — No subscription-count gauge per plugin.** See Condition 7. Impact: operators cannot detect a plugin approaching its practical session-fan-out ceiling or diagnose uneven load across dialects. Priority: medium.

**Gap 4 — Per-dialect inbound/outbound counters not directly surfaced.** See Condition 10. Impact: operators must join metrics with config to get per-dialect message volumes. Priority: low if recording rules are practical; medium if operator tooling is expected to be metrics-native.

**Gap 5 — `SafePluginProxy` error log fields on `frameForSession` failure not specified.** See Condition 11. Impact: operator log correlation for framing-phase errors may be incomplete. Priority: low (body-encode errors are more frequent and well-specified).

No gaps found in the base F-010 metric catalogue relative to F-038's concerns: the relevant counters (`session.messages.received.total`, `session.messages.sent.total`, `session.disconnects.total`) already cover the session-level signal.

---

## Rejection Code Audit

F-038 does not introduce new rejection codes. The existing F-010 rejection code catalogue covers the Logon-reject reasons F-038 introduces (`INVALID_DIALECT_CONFIG`, `DIALECT_NOT_LOADED`, `BEGINSTRING_MISMATCH`, `APPLVERID_MISMATCH`) — but these are FIX session-level `Text` strings, not `rejCode` structured field values. They do not need entries in the `rejCode` catalogue because they are emitted in `Logout` messages (session-layer text), not in `ExecutionReport` `rejCode` fields.

The `35=Y MarketDataRequestReject` reject path (SUB-5, AC-15) delegates to the plugin's `encodeMdRequestReject` for dialect-correct bytes, but the canonical reason enum driving it is platform-side and matches the existing entitlement model from F-026. No new `rejCode` entries are needed.

No phantom codes or missing code entries found specific to F-038.

---

## Alert Rule Assessment

**Gap A1 — No alert rule for sustained per-plugin error accumulation below the degraded threshold.** See Condition 12. A plugin throwing one exception every 2 seconds never triggers `MD-PLUGIN-DEGRADED` but is still silently dropping MD events for all its bound sessions. This is a meaningful blind spot: the operator receives no on-call page, no admin event, and — absent an alert rule — no dashboarded signal that could prompt investigation. This is categorised as a condition (not blocking) because the `md.fix.plugin.errors.total` counter is visible via Prometheus and operators could manually configure an alert on it; the design simply does not prescribe such an alert.

**Gap A2 — `MD-PLUGIN-DEGRADED` threshold defaults lack rationale.** See Condition 3. Without rationale, operators cannot confidently tune the thresholds for their environment (high-frequency venue vs. low-frequency venue have very different per-second error budgets).

**Existing alert rules in F-010 are not regressed by F-038.** The `queue.outbound.overflow`, `queue.inbound.overflow.total`, `pool.exhausted`, `matching.snapshot.skips.total`, and `matching.standby.lag.sequences` rules remain valid and unaffected.

**Alert routing** — F-038 describes `MD-PLUGIN-DEGRADED` as an admin event delivered via `AdminBroadcastChannel`, not as a Prometheus alert rule. The design's open question §11 correctly flags that delivery semantics need confirmation at implementation time. This is the appropriate place for that concern.

---

## Design-Level Recommendations

1. **Add to requirements.md Rule OBS-1:** Rename counter to `md.fix.plugin.errors.total`; add the `md.fix.plugin.degraded.total{formatId,schemaVersion}` counter for DEGRADED event emissions; document the bounded cardinality of the `(formatId, schemaVersion)` tag pair (≤ 20 per venue).

2. **Add to requirements.md Rule OBS-2:** Add threshold-rationale text; extend `MD-PLUGIN-DEGRADED` payload to include `lastExceptionType`, `lastExceptionMessage`, `lastEventType` (and optionally `instrumentId`).

3. **Add to requirements.md Rule OBS-4 (plugin lifecycle log):** Mandate `loadDurationMs` field on the INFO line emitted for each successfully loaded plugin.

4. **Add to design.md §9 error-handling table:** Add a row for "Plugin throws during `frameForSession`" specifying exactly which structured log fields `SafePluginProxy` emits (at minimum `formatId`, `schemaVersion`, `sessionId`, exception class, exception message).

5. **Add to design.md §5.2 or a new OBS section:** Document the `md.fix.subscriptions.active{formatId}` gauge and note the `sessionId = SenderCompID` stability constraint for any future per-session metric added by F-038 or downstream features.

6. **Add to F-010 design.md Alert Rules table:** Add the sustained per-plugin error accumulation alert rule (`md.fix.plugin.errors.total` rate > 0 for ≥ 3 intervals → page), with rationale referencing the sub-threshold silent-drop risk.

7. **Add to F-010 naming rules (requirements.md Metric Catalogue preamble or design.md):** Document `md.fix.*` as the approved namespace for FIX MD plugin metrics, establishing the precedent for future `md.sbe.*` or other MD subsystem namespaces.
