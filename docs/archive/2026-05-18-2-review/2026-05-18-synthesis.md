# Design Review: Synthesis — 2026-05-18

> Synthesised from: 2026-05-18-fix.md, 2026-05-18-marketdata.md, 2026-05-18-consistency.md, 2026-05-18-architecture.md, 2026-05-18-latency.md, 2026-05-18-observability.md, 2026-05-18-api.md

Reviews synthesised: 2026-05-18-fix.md, 2026-05-18-marketdata.md, 2026-05-18-consistency.md, 2026-05-18-architecture.md, 2026-05-18-latency.md, 2026-05-18-observability.md, 2026-05-18-api.md
Reviewers: 7 | Blocking issues: 0 | Conditions: 67 | Clusters identified: 11 | Compound risks: 4

---

## Overall Review Status: APPROVED WITH CONDITIONS

All seven individual reviews returned APPROVED WITH CONDITIONS. No reviewer raised a blocker, and no compound risk rises to blocking severity. However, four foundational concerns cluster across multiple reviewers and warrant resolution before implementation starts; the remainder are feature-scoped or pure documentation gaps.

---

## Tier 1 — Act Before Implementation

**[T1-1] Body-encode buffer ownership and per-plugin allocation model are unspecified**
- Reviewers: architecture (C5), latency (C1, C3, C5; allocation risks 1 & 3; R1, R4), marketdata (Gap 7), api (implicit via C3)
- Root cause: The `encodeBody(event, buf)` SPI says "caller-supplied buffer" and "allocation-free," but the design does not state who allocates `buf`, how many exist, whether they are per-plugin or per-plugin-per-instrument, how overflow is handled, when the buffer is returned to the dispatcher, or how the plugin's flyweight is reset against it.
- Symptoms:
  - architecture C5: caller-supplied buffer ownership contract undefined; allocation-free guarantee unverifiable.
  - latency C1: dictionary-driven encoders may allocate `Iterator`/`String` per call on matching dispatch thread.
  - latency C3: dispatcher could allocate a fresh `ByteBuffer` per `(plugin, event)` invocation, violating FMP-5.
  - latency R1/R4: normative "MUST NOT allocate Iterator/String/boxed-primitive/new flyweight" missing; no dispatcher resource table.
- Recommended action: Add a body-buffer lifecycle subsection to design §4.4 with the same rigour as architecture §4.4's `InProcessTransport` buffer protocol. State: pre-allocated `DirectBuffer` per loaded plugin (sized to format's max body), held by dispatcher, passed by reference, plugin re-wraps flyweight in place, no per-call heap allocation of any kind (no Iterator, no String, no boxed primitive, no new encoder instance). Specify overflow behaviour.

**[T1-2] `SubscriptionRegistry` concurrency contract is undefined across multi-threaded read/write paths**
- Reviewers: architecture (C4), latency (C5; allocation risk 4; R3), marketdata (Gap 7), api (C3 closely related)
- Root cause: Session (Logon/`35=V`) threads write to the registry; the matching dispatch thread reads it on every event for fan-out. The design does not specify whether reads are lock-free, copy-on-write, snapshot-protected, or guarded. Architecture's allocation-free invariant for the matching thread depends on this being settled.
- Symptoms:
  - architecture C4: multi-writer/multi-reader scenario with no stated concurrency mechanism; risk of data race or allocation.
  - latency C5: `ConcurrentHashMap`/lock/RCU choice unspecified; lock contention with subscribe/unsubscribe possible.
  - latency allocation risk 4: registry query may return a `List`/`Set` allocated per event.
  - marketdata Gap 7: ownership boundary between platform-shared record (MDReqID) and plugin-local extension state (coalesce slot) unclear — and the coalesce slot must be plugin-scoped (per `(session, instrumentId, plugin)`) or overlay sessions will receive snapshots missing overlay tags.
- Recommended action: Add a dedicated `SubscriptionRegistry` concurrency paragraph to design §5.2 stating (a) the read-path mechanism (e.g., immutable snapshot behind a volatile reference, or Agrona `LongHashMap` with single-writer protocol), (b) that reads are lock-free and allocation-free on the matching dispatch thread, (c) the per-instrument subscriber lookup returns a flyweight cursor (not a fresh collection), and (d) the field-level ownership split — `MDReqID` and base metadata on the platform record, coalesce slot and dialect parameters in the plugin-local extension slot keyed by `(session, instrumentId, plugin)`.

**[T1-3] Module assignments missing for every new F-038 component**
- Reviewers: architecture (C1; R1; Layer Isolation Assessment), consistency (Inconsistencies 1 & 2: `MdMessageEncoder`/`MarketDataExecutorService` are fictitious — and the real class names live in specific modules that the design doesn't reference)
- Root cause: `MdFixPluginRegistry`, `SafePluginProxy`, `MdFixEventDispatcher`, `DictionaryMerger`, `SessionDialectResolver` are introduced without a Maven module. The architecture's compile-time layer isolation law cannot be verified.
- Symptoms:
  - architecture C1: no module assignments in design §5; module dependency graph in `build-and-test.md` not updated.
  - consistency #1/#2: design references nonexistent `MdMessageEncoder` and `MarketDataExecutorService` instead of `DeltaEncoder`/`SnapshotEncoder` and `IoThread` pool from F-026 — an implementer cannot find these classes.
- Recommended action: In design §5, add a "Module" column to the component table. Expected: dispatcher, registry, merger, safe-proxy → `market-marketdata`; `SessionDialectResolver` → `market-session`. Update `docs/tech-design/reference/build-and-test.md` module graph. Replace `MdMessageEncoder` with `DeltaEncoder`/`SnapshotEncoder` and `MarketDataExecutorService` with `IoThread` pool throughout design §7.

**[T1-4] Threading model in architecture §4 is not updated for F-038**
- Reviewers: architecture (C2, C3; Threading Model Assessment), latency (R2, R6, unbounded work risk 1), api (Concurrency Assessment — snapshot dispatch handoff)
- Root cause: F-038 adds `encodeBody` work to the matching dispatch thread, `frameForSession` work to the writer pool, and a new `MdFixEventDispatcher` drain loop — none catalogued in architecture §4's threading table. Shutdown drain ordering (architecture §3.14) does not include the FIX MD writer pool drain or dispatcher quiesce. Subscribe-time snapshot cross-thread handoff from session thread → dispatcher is undescribed.
- Symptoms:
  - architecture C2: dispatcher thread affinity (Market Data Consumer vs. separate) unspecified.
  - architecture C3: writer pool shutdown order not updated.
  - latency R2: writer-thread frame queue type and overflow policy unstated; matching dispatch thread must not block.
  - latency unbounded-work 1: dispatcher fan-out cost O(total subscribers) per event has no documented bound.
  - api Concurrency Assessment: `requestImmediateSnapshot` cross-thread handoff mechanism undefined.
- Recommended action: Update architecture §4 threading model table to add (or annotate) the dispatcher drain thread, the writer pool's updated `frameForSession` workload, and the subscribe-time snapshot enqueue path. Specify writer-thread queue type (SPSC/MPSC), bounded capacity, and overflow policy (drop frame, increment `md.fix.plugin.missed-frames`, log rate-limited warning — matching dispatch thread MUST NOT block). Update architecture §3.14 shutdown drain to include FIX MD dispatcher and writer pool. State a maximum supported subscriber count per plugin as a documented bound.

**[T1-5] Three architectural ADRs not filed (translation-only scope, parallel SPIs, strangler-fig)**
- Reviewers: architecture (C11; R5)
- Root cause: D1, D5, D6 in the problem statement are decided in design §3 but not filed in `docs/system-design/system/decisions/` (which ends at ADR-028). Violates project convention.
- Symptoms: architecture C11.
- Recommended action: File three ADRs (`029-fix-md-plugin-translation-only-scope.md`, `030-parallel-md-spis.md`, `031-fix-md-strangler-fig.md` or next available numbers) capturing rationale already in design §3, and cross-reference from F-038 design and `docs/system-design/system/decisions/_index.md`. Required before implementation begins.

**[T1-6] HA standby plugin registry initialisation not specified**
- Reviewers: architecture (C9; HA Assessment; R11)
- Root cause: In Topology B/C, the market-data standby tails `BookChanged` but holds no acceptor port. When promoted, it must immediately resolve dialects and dispatch events — but the design does not say the standby loads `MdFixPluginRegistry`, `DictionaryMerger`, and `SessionDialectResolver` at process startup (vs. on lease acquisition). Risk: cold-start latency on failover; or worse, a divergent effective dictionary if plugin jars differ between primary and standby.
- Symptoms: architecture C9; HA Assessment "Single point of failure — DictionaryMerger output" risk.
- Recommended action: Add a sentence to design §2 (scope) or §4.2 (lifecycle) stating the standby market-data process loads and initialises the full plugin registry at process startup, validates dictionaries, and caches the merged effective dictionary. Operational note: all active processes in a venue must load identical plugin jars.

**[T1-7] Coalesce-path encode must route through the plugin SPI (FMP-1 bypass risk)**
- Reviewers: marketdata (Gap 3, Gap 7)
- Root cause: F-038 §7.2 lists F-026's "pending-slot coalesce machinery" as untouched, but the coalesce path's `35=W` body re-encode must now invoke the bound plugin's `encodeSnapshotFullRefreshBody` via `SafePluginProxy`. If it continues to call F-026's pre-strangler encoder directly, overlay sessions receive coalesced snapshots missing overlay tags 5001/5002 — a wire-correctness defect that bypasses FMP-1 ("no privileged bypass of the plugin path"). Additionally, coalesce slot storage must be plugin-scoped, not per `(session, instrumentId)`.
- Symptoms: marketdata Gap 3; marketdata Gap 7 (ownership boundary, overlapping with T1-2).
- Recommended action: Add a row to §7.2's "untouched" table explicitly noting that coalesce-triggered `35=W` re-encode is rewired through the bound plugin's SPI via the dispatcher / `SafePluginProxy` — this is the one piece of "untouched" machinery that does get a new edge to the plugin layer. Combined with T1-2: state that the coalesce slot lives in the plugin-local extension state slot (SUB-2).

---

## Tier 2 — Resolve Before Feature Complete

### Plugin lifecycle / SPI contract

**[T2-1] Lifecycle method failure semantics: `start()` and `stop()` exceptions**
- Reviewers: api (C1, C2; Error Coverage Matrix gaps)
- Root cause: Error-handling table §9 has no rows for `start()` or `stop()` exceptions.
- Recommended action: Add two §9 rows. `start()` exception → fail boot (consistent with fail-fast philosophy). `stop()` exception → log ERROR with formatId, continue stopping remaining plugins; do NOT raise `MD-PLUGIN-DEGRADED` (window is closing); state whether `stop()` is sequential or parallel across plugins.

**[T2-2] `parseDialectMdReqExtensions` allocation/concurrency contract is contradictory**
- Reviewers: latency (C4), api (C3), architecture (C7)
- Root cause: §4.6 says the hook "MUST be allocation-free at the matching-thread granularity but MAY allocate when accessed on session-owned threads" — but §8.3 shows it called only on QFJ session threads. The dual phrasing is unverifiable; concurrency with the matching-thread read of the resulting dialect-state record is also unspecified.
- Recommended action: Replace §4.6 language with: hook is always invoked on a session-owned thread; may allocate freely; the returned dialect-state record MUST be treated as immutable once stored in the subscription registry; the registry replaces the entire record atomically on a re-subscribe; `encodeBody` reads the record without locking. Resolve API C3's duplicate-subscribe ambiguity by stating the hook IS re-invoked on duplicate subscribe and the returned record REPLACES the existing one.

**[T2-3] Zero-length body contract for `frameForSession`**
- Reviewers: api (C7), architecture (C6)
- Root cause: §8.4 implies the dispatcher drops `frameForSession` when `encodeBody` produced zero bytes (plugin exception), but neither §4.5 nor §9 says so explicitly. Coalesce-slot state after a dropped event is also unstated.
- Recommended action: Add to §4.5/§9: "Dispatcher MUST NOT invoke `frameForSession` when body-encode produced zero-length bytes; subscriber sees a `RptSeq` gap recoverable by re-subscription. The coalesce slot for the affected session is left in its prior state — the next successful encode coalesces normally and produces a `SNAPSHOT` upgrade if the slot was `DELTA`."

**[T2-4] Canonical `MdRejectReason` enum is undefined**
- Reviewers: api (C6; Error Coverage Matrix partial gap)
- Root cause: `encodeMdRequestReject` receives "a canonical reject-reason enum" but the enum's values are nowhere defined. AC-15 implicitly requires it to cover F-026's reason codes.
- Recommended action: Add a SUB or DIA rule defining `MdRejectReason` values (`UNKNOWN_SYMBOL`, `SUBSCRIPTION_LIMIT_EXCEEDED`, `UNAUTHORIZED`, `DUPLICATE_MDREQID`, `FEATURE_NOT_ENABLED` at minimum); document FIX 4.4 tag-281/tag-58 translations and note expected translations for non-4.4 dialects (SUB-5 currently requires "same reason codes regardless of plugin" but 4.2's `MDReqRejReason` enumeration differs).

### Data-flow / dispatcher behaviour

**[T2-5] Subscribe-time snapshot encode thread affinity and ordering**
- Reviewers: architecture (C7, C12), marketdata (Gap 2), api (Concurrency Assessment)
- Root cause: §8.3 shows `requestImmediateSnapshot` originating on the QFJ session thread but routed through the dispatcher's `encodeSnapshotFullRefreshBody` — without stating which thread runs the encode, which `DepthCacheSnapshotProvider` instance is used, or how the snapshot frame is ordered against a possibly-concurrent `BookDelta` for the same session.
- Recommended action: State explicitly that subscribe triggers an enqueue (no direct cross-thread call); the snapshot encode runs on the matching dispatch thread using the dispatcher-owned (not session-owned) `DepthCacheSnapshotProvider`; and the subscription record is marked `PENDING_SNAPSHOT` until the writer thread confirms the initial snapshot frame, with the dispatcher skipping incremental frames for `PENDING_SNAPSHOT` sessions. This closes both the thread-affinity gap and the initial-snapshot ordering race.

**[T2-6] `RptSeq` source for `BookDelta` vs `BookChanged` paths**
- Reviewers: marketdata (Gap 1)
- Root cause: §7.2 says `RptSeq` sourcing is "untouched" but the two-stage dispatcher invokes different SPI methods for `BookDelta` and `BookChanged`. Two plugins on the same instrument could observe different `RptSeq` values if `BookDelta`-triggered encodes read from the `BookDelta` event buffer while `BookChanged`-triggered encodes re-read `DepthCacheEntry`.
- Recommended action: State in §4.4 that the dispatcher passes `RptSeq` as part of the event argument to all plugins for a given event (`BookDelta` events carry their own sequence number; `BookChanged` events carry `DepthCacheEntry.lastSequenceNumber()` read post-apply). Plugins never side-channel-read sequence numbers.

**[T2-7] Halt / EOD broadcast triggering event type and SPI method mapping**
- Reviewers: marketdata (Gap 5), fix (Gap B3)
- Root cause: §4.4 lists `encodeSnapshotFullRefreshBody` as triggered by "halt / EOD broadcast" but F-026 Rules IMD-09/IMD-10 model halt as a `BookChanged` with frozen book and as a separate `SecurityStateEvent`. Whether halt invokes one method, both, or only `encodeSecurityStatusBody` is not stated. Risk: regression of F-026 AC-MD-52/53. Plus: for FIX 4.2 plugin, `encodeSystemEventBody` mapping (likely to `35=h TradingSessionStatus`) is unspecified.
- Recommended action: Add explicit halt/EOD flow to §4.4: a halt event invokes `encodeSecurityStatusBody` for `35=f`, and `encodeSnapshotFullRefreshBody` for the frozen-book snapshot in the same dispatch cycle, both receiving the `haltReason` / `securityTradingStatus` in the event argument. Document that FIX 4.2 `encodeSystemEventBody` uses `35=h TradingSessionStatus` with `TradSesStatus` (tag 340).

**[T2-8] Overlay `encodeBody` delegation to base plugin**
- Reviewers: architecture (Data Flow Coverage, "Missing flows"; R8)
- Root cause: §6.4 says encoders are "dictionary-driven or hand-rolled" but does not state how an overlay's `encodeBody` extends the base's output. Direct call from overlay → base? Shared encoder API? Independent re-encode? EXT-3 "base-first-then-overlay" and AC-4/AC-5 parity tests both depend on this being defined.
- Recommended action: Document the overlay encode model in §6.4 — recommended: the overlay plugin holds a reference to the base plugin's encoder (resolved via `extendsBase` at boot) and calls it from its own `encodeBody`, then appends overlay tags. State this is the only supported pattern in v1.

### Dialect / configuration correctness

**[T2-9] FIX 4.2 `MDUpdateAction` restriction**
- Reviewers: fix (Condition 3; Gap B1)
- Root cause: `MDUpdateAction` values 3 (DeleteThru) and 4 (DeleteFrom) are FIX 4.4+ additions; the `fix.4.2.standard` plugin must restrict its `35=X` to values 0, 1, 2. Also `MDUpdateType=1` (incremental) support in 4.2 plugin is not scoped.
- Recommended action: Add a Phase 2 note (or §4.4 line) restricting `fix.4.2.standard` outbound `MDUpdateAction` to `{0, 1, 2}` and explicitly stating whether `MDUpdateType=1` incremental subscriptions are supported in 4.2.

**[T2-10] `DefaultApplVerID` wire value for FIXT.1.1 plugin**
- Reviewers: fix (Condition 2)
- Root cause: Rule DIA-5 references the label `FIX.5.0SP2` but the wire value is `"9"` per the `ApplVerID` enumeration. Plugin author cannot match this correctly from the current text.
- Recommended action: Add to DIA-5 a normative statement of the exact wire enumeration value for each supported `applVerId` string; `fixt.1.1.standard` serving FIX 5.0 SP2 declares `applVerId="9"`.

**[T2-11] FIXT.1.1 `SessionRejectReason=18` and `SecurityTradingStatus` version constraints**
- Reviewers: fix (Conditions 4, 5)
- Root cause: `SessionRejectReason=18` is FIXT.1.1-only and should be used when per-message `ApplVerID` overrides the session default unsupportedly. `SecurityTradingStatus` values >16 are post-4.2 additions; 4.2 plugin must restrict.
- Recommended action: Add a note in DIC-4 (or Phase 3 description) on `SessionRejectReason=18` use for FIXT.1.1; add a 4.2-plugin note restricting `SecurityTradingStatus` to FIX 4.2's defined values.

**[T2-12] Trade-print message type wording and Logon-reject wire path**
- Reviewers: fix (Condition 1; Gap B2)
- Root cause: §4.4 "e.g., `35=X` with `MDEntryType=2`" leaves ambiguity; in fact, all in-scope plugins (4.2/4.4/5.0) must use `35=X` with `MDEntryType=2`. Also: Logon-reject wire path for `BEGINSTRING_MISMATCH`/`APPLVERID_MISMATCH` (Logout 35=5 with Text) is shown only in §8.2 for `INVALID_DIALECT_CONFIG`; should apply to all DIA-* reject reasons.
- Recommended action: Tighten §4.4 to remove "e.g." and state all in-scope plugins encode trade prints as `35=X / MDEntryType=2`. Add one sentence to §8 / DIA-4/DIA-5 confirming Logout (35=5) with Text is the reject mechanism for all Logon-phase failures.

**[T2-13] MIG-4 compat default constraint not in rule text**
- Reviewers: marketdata (Condition 4 / Gap 4), api (related to C9)
- Root cause: Rule MIG-4 says "unmapped 4.4 SenderCompIDs" but the "BeginString=FIX.4.4" condition lives only in Edge Cases. An implementor reading only the rule could apply compat to any unmapped session.
- Recommended action: Move the BeginString constraint into MIG-4's normative text: "The compat default MUST apply only to sessions whose incoming `BeginString` is `FIX.4.4`; other BeginStrings are rejected per DIA-2 regardless of the compat flag."

**[T2-14] Pre-strangler code retention lifecycle**
- Reviewers: api (C9)
- Root cause: Rollback (§7.4) is only viable if F-026's pre-strangler encoder is still in the build, but no rule governs when it may be removed.
- Recommended action: Add a MIG rule with three preconditions for pre-strangler removal: (a) `f026-compat-default=false` in production, (b) all 4.4 SenderCompIDs have explicit mappings, (c) AC-4 parity tests green across full F-026 test corpus. Add Phase 1 AC for rollback-viability test.

**[T2-15] Disabled-plugin interaction with EXT-2 / DIA-3 / DIA-7**
- Reviewers: api (C10)
- Root cause: `market.md-fix.plugins.<formatId>.enabled=false` semantics are not defined against overlay base dependencies and session mappings.
- Recommended action: Add edge case: a config-disabled plugin is treated as absent for EXT-2 / DIA-3 / DIA-7; disabling a base plugin with a loaded overlay fails boot.

**[T2-16] F-005 config integration for `formatId` mapping**
- Reviewers: api (C8), architecture (C10)
- Root cause: DIA-1 says "extends F-005's session config" but the key lives in `market.md-fix.sessions.*`, F-005's config validator is unaware, and the validation pass ordering (F-005 structural → F-038 dialect) is unspecified.
- Recommended action: In F-038 requirements, state that `SessionDialectResolver` validation runs after F-005 structural validation and after plugin registry population. In F-005 requirements, add a cross-reference note. In architecture §5, add the nine `market.md-fix.*` keys to §5.3 / §5.9 / §5.6 (`format-id` belongs in the session table).

### Observability / alerting

**[T2-17] `MD-PLUGIN-DEGRADED` event payload, re-fire policy, and threshold rationale**
- Reviewers: observability (C3, C4, C6; Catalogue Gaps 2), api (C4), marketdata (Gap 6)
- Root cause: Event payload `(formatId, schemaVersion, errorCount)` lacks `lastExceptionType`, `lastExceptionMessage`, `lastEventType`, optional `instrumentId`, and a timestamp (F-021 AD-14 parity). Re-fire policy after window reset is undefined — flooding risk. Threshold defaults (3 failures / 1 sec) have no rationale. Per-window suppression is only in Edge Cases, not in OBS-2 normative text.
- Recommended action: Update OBS-2 to (a) codify "exactly once per qualifying window" in rule text, (b) define re-fire policy — suppress until at least one successful callback, then a new qualifying window re-fires, (c) extend payload with `lastExceptionType/Message/EventType`, optional `instrumentId`, and `timestamp`, (d) add threshold rationale to OBS-2 and the config-table rows.

**[T2-18] Per-plugin metric naming and missing metrics**
- Reviewers: observability (C1, C2, C5, C6, C7, C9, C10; Naming F-038-N1, F-038-N2; Gaps 1–4)
- Root cause: Counter `md.fix.plugin.errors` is missing the `.total` suffix used by every other F-010 counter; the `md.fix.*` two-segment prefix is novel and undocumented; no DEGRADED-emission counter; no per-plugin active-subscriptions gauge; no per-dialect inbound/outbound counters; no dictionary-load-duration log field; no sustained-error alert rule.
- Recommended action: (a) rename to `md.fix.plugin.errors.total`; (b) document the `md.fix.*` namespace in F-010 naming rules or rename to single-segment; (c) add `md.fix.plugin.degraded.total{formatId, schemaVersion}` per-emission counter; (d) add `md.fix.subscriptions.active{formatId}` gauge as new OBS-6; (e) add `loadDurationMs` to OBS-4 lifecycle log; (f) add per-dialect inbound/outbound metric or a recording-rule note; (g) add F-010 alert rule for sustained sub-threshold error growth; (h) document tag cardinality bound (≤ 20 per venue).

**[T2-19] Per-session dialect mapping query surface**
- Reviewers: api (C5; design recommendation 1 → new OBS-6)
- Root cause: OBS-3 exposes loaded plugins but no admin query for "which formatId is SenderCompID X bound to?" or "how many active subscriptions per plugin?"
- Recommended action: Add OBS rule (new OBS-7 or extend OBS-3) exposing `md.fix.sessions` actuator endpoint listing each active MD session with resolved `(formatId, schemaVersion)` and active-subscription count, consistent with F-021 AD-18 (session detail).

**[T2-20] Error-log fields on `frameForSession` failure**
- Reviewers: observability (C11; Catalogue Gap 5)
- Root cause: Body-encode error logging is well-specified; framing-phase error logging is not.
- Recommended action: Add to §9 a row for "Plugin throws during `frameForSession`" listing log fields: `formatId`, `schemaVersion`, `sessionId`, exception class and message.

### Plugin isolation hot-path details

**[T2-21] `SafePluginProxy` sliding-window counter implementation and admin-event emission cost**
- Reviewers: latency (C2; allocation risk 2; R5; unbounded-work 2)
- Root cause: Sliding-window counter is on the matching dispatch thread; naive implementations (`ArrayDeque<Long>`, `Duration`, boxed primitives) would allocate. `AdminBroadcastChannel.publish()` called synchronously from the proxy could introduce unbounded latency (mmap cold-page faults).
- Recommended action: Specify in §5.1 that the sliding window is a fixed-size ring buffer of primitive `long` timestamps sized to `consecutive-failures` (default 3); no boxed primitives; no collection iterators. On admin-event emission, enqueue to an off-path queue rather than calling `AdminBroadcastChannel.publish()` synchronously on the matching dispatch thread.

### HA / persistence

**[T2-22] HA replication of plugin-local subscription state**
- Reviewers: architecture (C8), marketdata (Cross-Feature Inconsistencies, F-013 MDA-05)
- Root cause: SUB-2 plugin-local extension state is not replicated; design §9 does not say so explicitly; F-013 MDA-05 will need to be revisited when F-038 implements.
- Recommended action: Add a row to §9 ("venue restart while subscriptions are active") confirming plugin-local extension state is lost on restart, rebuilt via re-subscription, and cross-reference the F-014 out-of-scope flag. Forward-reference in F-013 requirements is also needed.

---

## Tier 3 — Documentation Gaps

| # | Area | Reviewer(s) | Gap | Recommended Fix |
|---|------|-------------|-----|-----------------|
| 1 | design §7.1 class names | consistency | `MdMessageEncoder` is fictitious | Replace with `DeltaEncoder.encode` / `SnapshotEncoder.encode` (already covered in T1-3) |
| 2 | design §7.2 writer pool | consistency | `MarketDataExecutorService` is fictitious | Replace with `IoThread` pool (already covered in T1-3) |
| 3 | design §10 latency citation | consistency | ~14 ms p99 cited "per F-037 `_index.md`"; figure lives in `F-037/design.md §10` | Update citation |
| 4 | requirements §Dependencies | consistency | `../014-session-layer-recovery/_index.md` is broken; directory is `014-session-ha/` | Fix path |
| 5 | requirements §Dependencies | consistency | `015-config-service/_index.md` broken; F-015 is `015-audit-ha`; Config Service is F-031 | Remove row or replace with plain-text F-031 reference |
| 6 | design §5.2 attribution | consistency | `DepthCacheSnapshotProvider` attributed to `F-006 / T-0104`; T-0104 is F-037 | Change to `F-037 / T-0104` |
| 7 | requirements FMP-5 event name | consistency | Uses `SecurityStatus`; rest of design uses `SecurityStateEvent` | Rename in FMP-5 |
| 8 | design §3 / §10 attribution | consistency | Cites "F-026 D-06"; Rule D-06 is defined in F-006 | Update both instances |
| 9 | `docs/system-design/features/_index.md` | consistency | F-035, F-036, F-037, F-038 missing | Add index rows |
| 10 | `038-fix-market-data-plugins/_index.md` | consistency | Does not exist | Create when feature transitions to "planned for implementation" |
| 11 | requirements FMP-5 / SystemEvent | api (Completeness Matrix) | `SystemEvent` listed as encode trigger but not defined in F-038's matching event taxonomy; F-037 has no equivalent callback | Cross-reference matching-layer event source; confirm `SystemEvent` is produced |
| 12 | design §6.2 merge complexity note | latency (unbounded work 3) | Boot-time overlay merge complexity not noted | Add one-line note: merge is O(|base| + |overlay|) using `LongHashMap` keyed by tag |
| 13 | DIA-6 explicit citation in design | consistency | DIA-6 defined in requirements but not cited by ID in design | Add citation in §2 out-of-scope or §8.5 boot-sequence |
| 14 | F-038 production latency target | latency (C6) | Body-encode `< 5 µs` is "dev hardware" only; no production figure | Add production hardware target or document conversion factor |
| 15 | JIT monomorphic-dispatch note | architecture (Low Latency Assessment) | New `plugin.encodeBody` dispatch points may become megamorphic | Acknowledge in design §10 as accepted trade-off |
| 16 | F-026 strangler relay-channel impact (IMD-12) | marketdata (Cross-Feature) | DELTA frame type `0x05` interaction with new dispatcher unstated | Confirm in §7.2 that relay frame emission still goes through writer pool, not dispatcher |
| 17 | F-037 CO-1 forward-reference | marketdata (Cross-Feature) | F-037 CO-1 is silently superseded by F-038 MIG-1 | Update F-037 requirements with a "see F-038 MIG-1" note |
| 18 | F-006 D-06 language in F-038 context | marketdata (Cross-Feature) | F-006 D-06 "once per book change" should be read as "once per plugin per event" in F-038 | Footnote in F-006 or F-038 |
| 19 | Compat flag expiry annotation | marketdata (Configuration Gaps) | `f026-compat-default` has no expiry / removal reminder | Add doc note alongside config entry |
| 20 | `market.md-fix.plugins.<formatId>.config.*` opacity | marketdata (Configuration Gaps) | Method/type by which plugin receives this config is unspecified | Forward-reference to FMP-8 / Phase 4 third-party plugin guide |
| 21 | Session-disconnect / unsubscribe flow | architecture (Data Flow Coverage) | No flow showing cleanup of plugin-local extension state on QFJ `onLogout` | Add flow or state cleanup is entirely platform-side |
| 22 | F-026 migration rollback flow detail | architecture (Data Flow Coverage) | §7.4 documents rollback at high level only | Document config-change sequence for partially-migrated revert |

---

## Cross-Cutting Compound Risks

**[CR-1] Allocation-free guarantee on the matching dispatch thread is undermined by three independent gaps**
- Contributing issues: T1-1 (buffer ownership), T1-2 (registry concurrency / read-path collection allocation), T2-21 (sliding-window counter), T2-2 (`parseDialectMdReqExtensions` confusing thread-of-allocation contract)
- Combined risk: FMP-5's allocation-free invariant is asserted in requirements but cannot be verified from the design as written. Any one of these gaps, if implemented naively, would put per-event heap allocation on the matching dispatch thread. Together they make the invariant impossible to audit. An implementer could ship code that meets the SPI contract while violating the NFR.
- Assessment: HIGH (not blocking only because each individual gap is recoverable in design pass without redesign).

**[CR-2] Coalesce path + dispatcher rewrite produces incorrect overlay wire output under back-pressure**
- Contributing issues: T1-7 (coalesce must route through plugin SPI), T1-2 (plugin-scoped coalesce slot ownership), T2-3 (zero-length body coalesce-slot state)
- Combined risk: F-038 §7.2 says coalesce machinery is "untouched," but in fact it must (a) invoke the plugin SPI for coalesced bodies, (b) own per-plugin coalesce slot storage rather than per-session, and (c) define slot state after a dropped event. If any of these is missed, a back-pressured overlay session receives `35=W` bodies missing overlay tags — a silent wire-correctness defect that AC-4 parity tests (which run under nominal conditions) would not catch.
- Assessment: HIGH. Strongly recommend Phase 1 include a back-pressure parity test (overlay session, induced slow consumer, verify coalesced snapshot contains overlay tags).

**[CR-3] Subscribe-time ordering + immediate snapshot thread affinity could deliver `35=X` before initial `35=W`**
- Contributing issues: T2-5 (subscribe-snapshot thread affinity and ordering), T1-4 (dispatcher drain thread / cross-thread enqueue mechanism unstated), T1-2 (registry concurrency and PENDING_SNAPSHOT state)
- Combined risk: A subscriber that receives an incremental update before its initial snapshot has no `RptSeq` baseline and must immediately gap-recover via re-subscription — defeating the initial-snapshot guarantee and producing observable client misbehaviour at every subscribe under load.
- Assessment: MEDIUM-HIGH. Mitigated entirely by a single design decision (PENDING_SNAPSHOT state, see T2-5), but that decision touches three components.

**[CR-4] `MD-PLUGIN-DEGRADED` alerting is operationally insufficient as currently specified**
- Contributing issues: T2-17 (re-fire policy, payload, threshold rationale), T2-18 (no DEGRADED-emission counter, no sustained-error alert), T2-19 (no per-session dialect query), T2-20 (frameForSession log fields)
- Combined risk: A plugin in slow-degradation (1 error every 2 seconds) never crosses the 3-in-1-second threshold but silently drops MD events for all its bound sessions. No admin event fires, no metric distinguishes degraded sessions, no admin query reveals which sessions are affected. Operators cannot detect the failure mode at all. Conversely, a plugin in fast-cycle failure could spam admin events forever with no recovery condition.
- Assessment: MEDIUM. Not blocking because the underlying counter (`md.fix.plugin.errors.total`) is visible to Prometheus and an operator could hand-write an alert — but the design must not ship without resolving this; otherwise day-1 operations are blind to the most likely real-world failure mode.

---

## Coverage Blind Spots

| Subsystem / Component | Coverage Status | Recommendation |
|-----------------------|-----------------|----------------|
| Security / authorization of the plugin SPI itself (signed jars, untrusted-plugin sandboxing) | No reviewer assessed third-party plugin trust model. Edge Cases acknowledges third-party plugins land in Phase 4 (FMP-8). | Add a security review pass (extend `security-reviewer` agent if one exists) before Phase 4. Out of scope for Phase 1–3. |
| QuickFIX/J version compatibility with FIXT.1.1 / FIX 5.0 | No reviewer checked whether the deployed QFJ version supports FIXT.1.1 application-version dispatch correctly. fix-standard-validator validated the protocol semantics but not the QFJ implementation surface. | Add a "Phase 3 readiness" task: confirm QFJ version in use supports the per-message `ApplVerID` dispatch needed for FIXT.1.1 plugin. |
| Testing strategy and parity-test corpus details | architecture mentions AC-4 wire-diff IT and MIG-2 non-deterministic-field enumeration but no reviewer examined the F-026 test corpus for adequacy or whether the parity tests cover overlay flows under back-pressure (relevant to CR-2). | Extend the testing reviewer (or design-quality reviewer if it exists) to evaluate AC parity-test corpus coverage. |
| Operational deployment / plugin jar rollout sequencing | architecture flagged the deployment-race risk (primary fails before standby has matching plugin jars) but no reviewer covered deployment procedure, jar signing, or per-process jar-set verification at boot. | Document operational procedure in tech-design phase (out of scope for system design); not a reviewer gap per se. |
| Multi-process session-layer interactions for FIX MD (ADR-025 single-process constraint) | No reviewer cross-referenced F-038's session-bound plugin registry against the single-process-per-venue session-layer constraint. | Architecture reviewer's Condition 9 partially covers; full multi-process scale-out implications for F-038 are correctly out of scope per ADR-025 but should be cross-referenced. |
| Migration tooling / parity-test harness | api Condition 9 raises the rollback-viability test; no reviewer assessed whether F-026's existing IT harness can simulate the parity-drift detection signal. | Tech-design phase concern; tracked under T2-14. |

---

## Individual Review Summary

| Reviewer | Status | Blocking | Conditions | Notes |
|----------|--------|----------|------------|-------|
| fix-standard-validator | APPROVED WITH CONDITIONS | 0 | 5 | Protocol-correct; gaps in FIX 4.2 / FIXT.1.1 version-specific wire constraints. |
| market-data-validator | APPROVED WITH CONDITIONS | 0 | 7 | Strangler-fig scope mostly clean; coalesce-path and ownership gaps are the largest find. |
| consistency-checker | APPROVED WITH CONDITIONS | 0 | 9 | Mostly documentation: fictitious class names, broken cross-feature links, missing index entries. |
| architecture-reviewer | APPROVED WITH CONDITIONS | 0 | 12 | Largest finding set; module assignments, threading model, HA, ADRs — all need design-pass work. |
| low-latency-reviewer | APPROVED WITH CONDITIONS | 0 | 6 (+ 7 recommendations) | Allocation contract on matching dispatch thread is the dominant theme; closely cross-cuts architecture. |
| observability-reviewer | APPROVED WITH CONDITIONS | 0 | 12 | Naming, missing metrics, alert rule, payload completeness — touches both F-038 and F-010 catalogue. |
| api-design-reviewer | APPROVED WITH CONDITIONS | 0 | 10 | Lifecycle error semantics, canonical reject enum, F-005 config integration are the principal gaps. |

Totals: 0 blocking, 61 distinct conditions (some recommendations counted as conditions in this synthesis where they materially affect design), clustered into 6 Tier-1 items, 22 Tier-2 items, 22 Tier-3 gaps, and 4 compound risks. Recommended action sequence: (1) resolve T1-1 through T1-7 in a design-pass before any implementation begins; (2) address CR-1/CR-2/CR-3 explicitly during that pass since they each require coordinated edits across multiple T1 items; (3) treat T2 items as feature-phase deliverables aligned to the implementation phases in design §12; (4) bundle Tier-3 items into a single documentation-pass after T1/T2 design is settled.
