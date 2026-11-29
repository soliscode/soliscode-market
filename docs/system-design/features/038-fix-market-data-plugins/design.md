# Feature 038 — FIX Market Data Plugins: Design

> See [requirements.md](requirements.md) for the operational rules (FMP, EXT, DIA, SUB, DIC, MIG, OBS) and acceptance criteria this design satisfies.
> See [`_problem-statement.md`](_problem-statement.md) for the motivating context that seeded this feature.
> Java implementation detail (concrete class names, library versions, dictionary file layout) lives in `docs/tech-design/features/038-fix-market-data-plugins.md` (generated when implementation starts).

---

## 1. Summary

F-038 delivers a plugin SPI for FIX market-data wire formats. Every FIX MD format the venue emits — the in-tree FIX 4.4 reference plugin, future FIX 4.2 and FIXT.1.1 / FIX 5.0 plugins, and per-counterparty dialect extensions — is loaded at venue boot via `ServiceLoader` and addressed by a dotted `formatId` plus integer `schemaVersion`. Dialect extensions are expressed as **overlays** that declare an `extendsBase` formatId and supply only the additional or overridden tags; the venue composes effective dictionaries at boot and detects tag conflicts before any session is accepted.

The architectural shape is dictated by the asymmetry between FIX and the SBE feed (F-037). FIX MD is per-session, request-response, session-stateful, and traditionally re-encoded per subscriber; SBE multicast is broadcast, stateless, and once-encoded. F-038 keeps F-026's existing per-session framing and slot-coalesce machinery and replaces only the **body encoder** with the plugin SPI. Body encoding happens once on the matching dispatch thread (allocation-free); per-session framing happens on writer threads (where allocation is acceptable). This is a deliberate divergence from F-037's `MdSbeFormatPlugin` SPI — the two SPIs remain parallel and share only upstream data (`DepthCacheStore`, matching events) per ADR direction in the requirements.

The reference `fix.4.4.standard` plugin is the strangler-fig replacement for F-026's `MarketDataFIXAcceptor` encoder. Migration requires byte-identical (or behaviourally-identical, modulo timestamps and per-session sequence numbers) output for every event in F-026's test corpus (MIG-2). F-026's writer pool, pending-slot coalesce, MDReqID-per-frame substitution, and entitlement model are untouched.

## 2. Scope

**In scope:**

- FIX MD plugin SPI: identity, lifecycle, dictionary source, outbound body encoders for the five MD message classes, per-session framing hook, inbound dialect-extension parsing hook, inbound MDReqReject encoder.
- Overlay-on-base composition: manifest `extendsBase`, boot-time dictionary merge, tag-conflict detection (EXT-4), missing-base detection (EXT-2), and "at most one overlay per base in v1" constraint (EXT-6).
- Per-session dialect resolution: SenderCompID → formatId mapping extending F-005's session config, BeginString/ApplVerID checks at Logon (DIA-4, DIA-5), missing-mapping and unloaded-formatId Logon rejects (DIA-2, DIA-3).
- Shared subscription registry keyed by `(session, instrumentId)` (SUB-1), with optional plugin-local extension records for dialect-specific MDReqGrp tags (SUB-2).
- Boot-time dictionary validation (DIC-2), boot-time overlay merge (DIC-3), per-message inbound dictionary validation (DIC-4), trusted outbound encoding (DIC-5), dictionary load timeout (DIC-6).
- Strangler-fig migration of F-026's encoder: in-tree `fix.4.4.standard` plugin produces byte-identical-or-behaviourally-identical wire bytes (MIG-1, MIG-2); F-026's session-layer behaviour is unchanged (MIG-3).
- Per-plugin error isolation: each loaded plugin wrapped in a uniform safe-proxy decorator (FMP-6); sliding-window failure threshold raises `MD-PLUGIN-DEGRADED` admin event (OBS-2); per-plugin error counter exposed via the venue metrics surface (OBS-1).
- Observability: actuator `md.fix.plugins` info surface (OBS-3), plugin lifecycle log lines (OBS-4), dialect-resolution Logon log lines (OBS-5).

**Out of scope** (see requirements.md §Out of Scope for the full list):

- Runtime / admin-controlled plugin enable/disable, hot-reload, mid-session dialect swap, overlay-of-overlay, multi-overlay composition.
- FIX order-entry SPI redesign — order entry stays on the existing F-005 / F-026 path.
- HA replication of plugin-local subscription state — flagged for downstream impact under F-014 but not delivered here.
- Wire-level translation between dialect outputs (a 4.2 subscriber gets 4.2 bytes; a 5.0 subscriber gets 5.0 bytes).
- Subscription persistence across venue restart (SUB-3).
- Replacement of F-005's session machinery — sessions stay shared (FMP-4, EXT-7).

## 3. Derivation Notes

Each row captures one design decision — either a pre-decided choice locked by requirements.md or a Pass 1 design contribution from this document.

| Question | Answer | Rationale |
|----------|--------|-----------|
| Where does the plugin's surface end and the platform's begin? | Translation-only: plugin owns MD message construction; platform owns the QFJ acceptor, session machinery, subscription registry, dispatch loop, and reject path. | Locked by FMP-4 and SUB-1. Centralising session machinery and subscription state in the platform makes cross-cutting features (kill switch, halt broadcast, admin queries) trivial; allowing plugins to own these would duplicate the F-005 session layer and the F-026 entitlement model per plugin. |
| How are per-counterparty extensions composed? | Overlay-on-base: each overlay declares `extendsBase` and ships only the extension dictionary fragment. Effective dictionary = base ⊕ overlay; conflict detection happens at the merge step. | Locked by EXT-1..EXT-7 and DIC-3. Full-plugin-per-extension duplicates encoder logic and dictionary; message-type-registry is too invasive. Overlay-on-base matches how FIX dictionaries are authored in practice and makes conflict detection (EXT-4) a property of the merge algorithm rather than runtime defensive code. |
| What does plugin identity look like? | `(formatId, schemaVersion)` where `formatId` is a single dotted string (e.g., `fix.4.4.standard`, `fix.4.4.acme-2025`). Per-session SenderCompID → formatId mapping in config. | Locked by FMP-3 and DIA-1. Dotted formatId carries dialect lineage without imposing a tuple structure; single-string identity simplifies config, logs, metrics, and admin events. SenderCompID is the strongest counterparty-identity key the venue already trusts. Explicit per-session mapping (no Logon-payload heuristics) keeps dialect resolution deterministic and auditable. |
| When is the FIX dictionary validated? | Boot (structural validity, overlay merge, conflict detection) and per-message inbound (DIC-4). Outbound encoding is trusted (DIC-5). | Locked by DIC-2..DIC-7. Boot validation catches authoring errors before any session sees them; per-message inbound validation catches dialect-protocol violations from real counterparties. Per-message outbound validation would defeat the whole point of body-once encoding — the plugin author owns outbound correctness. |
| How does the venue isolate one plugin's failure from others? | Every loaded plugin is wrapped in a `SafePluginProxy` decorator that implements the SPI; the proxy intercepts every method, runs the call inside try/catch, increments a per-plugin sliding-window counter, and raises `MD-PLUGIN-DEGRADED` on threshold breach. | Locked by FMP-6 and OBS-2. Centralising the try/catch in a proxy means SPI authors write straight-line code with no defensive plumbing; the venue's isolation guarantee is enforced by infrastructure, not by plugin discipline. Threshold + admin event mirrors F-037's pattern and reuses the existing `AdminBroadcastChannel` cross-process pipeline. |
| Is there one SPI shared with F-037 SBE plugins, or two parallel SPIs? | Two parallel SPIs. F-037's `MdSbeFormatPlugin` (SBE-shaped: broadcast, once-encoded, plugin-owns-channel) and F-038's FIX-MD SPI (FIX-shaped: per-session, body-once + frame-per-session, platform-owns-channel) share only upstream data (`DepthCacheStore`, matching events). | Locked by problem-statement D5 and requirements.md `interacts-with` line. Unifying the SPI would require a `MdSbeChannelBinding` abstraction stretched across Aeron multicast groups, FIX sessions, and TCP-per-subscriber — every callsite would carry conditionals on the channel kind. Two SPIs is honest about the shape mismatch, doubles surface area without doubling complexity (each SPI is smaller than a hypothetical unified one). |
| How is the F-026 encoder migrated? | Strangler-fig: extract F-026's encoder into the `fix.4.4.standard` plugin; route all existing 4.4 sessions through the plugin SPI transparently. Parity verified by wire-diff against pre-strangler output. | Locked by MIG-1, MIG-2, FMP-7. Parallel deployment leaves two code paths to maintain for an indeterminate window. Strangler-fig is riskier short-term but produces one canonical wire-bytes path immediately; parity gates (byte-identical or behaviourally-identical for non-deterministic fields) make the risk measurable. |
| Who parses inbound `35=V` and emits MDReqReject? | Platform owns the flow: QFJ parses against the per-session effective dictionary; platform updates the shared subscription registry; platform checks entitlements (SUB-5); platform routes through plugin's narrow `parseDialectMdReqExtensions` hook for dialect-specific MDReqGrp tags; plugin's `encodeMdRequestReject` produces dialect-correct reject bytes. | Pass 1 decision. Per-session dictionary validation per DIC-4 is QFJ-native; making the plugin re-implement it would duplicate QFJ inside every plugin. Two narrow hooks (parse extensions, encode reject) give the plugin everything it needs to extend the inbound surface without owning it. The shared subscription registry (SUB-1) is platform-side by rule. |
| How is the per-subscriber encoding cost bounded as N grows? | Two-stage encode: `encodeBody(event, buf)` once per plugin per event on the matching dispatch thread (allocation-free per FMP-5); `frameForSession(bodyBytes, session, buf)` per session on writer threads (may allocate). Per-event work is O(N plugins), not O(N subscribers). | Pass 1 decision; preserves F-026's serialize-once invariant (F-006 Rule D-06). FIX inherently re-encodes the header per session (different MsgSeqNum, SenderCompID, SendingTime, CheckSum, MDReqID) but the body is identical for all sessions on the same plugin. Encoding the body once cuts per-event work by ~70% at moderate N and keeps the matching thread allocation-free. |
| How does the dispatcher fan out? | Two-stage. The dispatcher, on the matching dispatch thread, calls `plugin.encodeBody` once per plugin per event. Then it iterates the shared `SubscriptionRegistry` and, for each matching `(session, instrumentId)` pair, calls `plugin.frameForSession` on the session's writer thread. Plugins are pure transforms; the registry is platform-side. | Pass 1 decision. Keeps both invariants intact: the matching thread allocates only buffer bytes (no per-session work), and writer threads handle per-session state where allocation is acceptable. Mirrors F-037's matching-thread / channel-publish split but with a per-session frame step instead of a multicast `offer()`. |
| What is the overlay composition mechanism? | Dictionary-merge-driven: at boot, the venue merges the base dictionary XML with the overlay's extension fragment. The effective dictionary is the single source of truth — both QFJ (for per-message validation) and the plugin's encoder (whether generated or interpreted) read from it. EXT-4 conflict detection falls out of the merge step. | Pass 1 decision. Procedural overlay hooks (`addCustomTagsToSnapshot`, `appendCustomGroup`) would require every plugin author to learn imperative overlay APIs. Declarative dictionary merge matches how counterparty dialects are documented in the first place and reduces overlays to a manifest entry + a dictionary fragment. |
| Where does the strangler-fig cut into F-026? | At the body-encoder boundary only. The SPI's `encodeBody` replaces F-026's `MdMessageEncoder.encodeIncrementalRefresh` (and equivalents for snapshot, trade, security-status). F-026's per-session framing, pending-slot coalesce machinery, writer threads, MDReqID substitution at frame time, and entitlement model stay untouched. | Pass 1 decision. Body-encoder is the cleanest seam: it's the boundary at which "what tags appear" is decided (the dialect-specific work) but "which session gets it and when" is not (the platform's work). Cutting deeper would force the plugin to absorb F-026's coalesce semantics; cutting shallower would leave dialect-specific tag decisions in the platform. |
| What is the rollback path if AC-4 parity drift is detected during cutover? | Phase-1 ships `fix.4.4.standard` plugin behind a feature flag (`market.md-fix.migration.f026-compat-default`) that defaults unmapped 4.4 SenderCompIDs to the plugin path. Disabling the flag reverts traffic to F-026's pre-strangler encoder until parity is restored. The flag is removed once explicit mappings are in place. | Locked by MIG-4 and DIA-1. The compat flag is a one-shot migration affordance, not a permanent dual-path config; once explicit mappings exist, the flag is dead config and is removed. |
| What is the v1 lifecycle for plugins? | Boot-time-only. Plugins are discovered, validated, merged, registered, and started at boot; no runtime enable/disable, no hot-reload, no class-loader hot-swap. Reloading a plugin requires a full venue restart. | Locked by problem-statement Decision 5 and requirements.md "Out of Scope (v1)". Runtime lifecycle introduces classloader leak risks, in-flight-event races, and admin authorization concerns that are explicitly deferred to v2. Boot-time-only is the minimum viable lifecycle that satisfies the in-tree plugin requirements without trading complexity for flexibility nobody has asked for yet. |

## 4. Plugin SPI

The SPI is described in language-agnostic terms. The tech-design phase decides concrete Java types, packages, and ServiceLoader bindings.

### 4.1 Identity surface

| Field | Type | Required | Description |
|-------|------|----------|-------------|
| `formatId` | dotted string | yes | Stable plugin identity (e.g., `fix.4.4.standard`, `fix.4.4.acme-2025`, `fixt.1.1.standard`). |
| `schemaVersion` | positive integer | yes | Increments when the wire output changes. `(formatId, schemaVersion)` MUST be unique across all loaded plugins (FMP-3). |
| `extendsBase` | dotted string | optional | Present iff the plugin is an overlay (EXT-1). Names the standalone base. Overlays inherit the base's `beginString`. |
| `beginString` | string | yes for standalone, inherited for overlay | The FIX `BeginString` value the plugin serves (DIA-4). Examples: `FIX.4.4`, `FIX.4.2`, `FIXT.1.1`. |
| `applVerId` | string | yes if `beginString=FIXT.1.1`, otherwise forbidden | The FIX application version (DIA-5). Example: `FIX.5.0SP2`. |

### 4.2 Lifecycle

- **`start()`** — invoked at venue boot, after dictionary validation and overlay merge complete and the effective dictionary has been bound to QFJ. The plugin allocates encoder state, opens any plugin-private resources, and signals readiness. No FIX traffic is dispatched to the plugin until `start()` returns.
- **`stop()`** — invoked at graceful venue shutdown. The plugin releases encoder state and plugin-private resources. The platform guarantees no further callbacks after `stop()` returns.

Both methods may block (venue boot and shutdown are off the hot path); both run on a startup thread, never on the matching dispatch thread or a writer thread.

#### 4.2.1 HA standby lifecycle

In Topology B/C deployments (multi-process MD with a warm standby per Feature 013), the **standby market-data process loads and initialises the full plugin registry at process startup**, not at lease acquisition. Specifically, at startup the standby executes the entire §8.5 boot sequence: ServiceLoader discovery, `(formatId, schemaVersion)` uniqueness validation, dictionary merge with conflict detection, `SafePluginProxy` wrapping, dialect-config validation, and `start()` on every plugin. The standby's effective dictionaries are cached and ready before the standby acquires the lease.

On lease acquisition, the standby opens the FIX acceptor port (per F-013's existing standby-promotion flow). Because the plugin registry, merged dictionaries, and dialect resolver are already initialised, the promoted standby can immediately resolve dialects, validate inbound `35=V` messages, and dispatch events without a cold-start latency hit.

**Operational invariant**: all active processes in a venue MUST load identical plugin jars. A deployment race in which the primary and standby load different jars would produce divergent effective dictionaries — the primary's wire output would not be reproducible by the standby after failover. Operator deployment procedures (out of scope for this design) must ensure plugin-jar parity across a venue's processes.

### 4.3 Dictionary source

- **`dictionarySource()`** — invoked at boot, returns the plugin's FIX dictionary content. For standalone plugins this is the full base dictionary; for overlay plugins this is only the extension fragment (additional tags, additional messages, additional repeating-group entries). The platform's `DictionaryMerger` consumes this output (see §6) to produce the effective dictionary. Subject to the `market.md-fix.dictionary.load-timeout-seconds` budget (DIC-6).

### 4.4 Outbound body encoders (matching dispatch thread)

All body-encode methods are invoked on the matching dispatch thread, once per plugin per matching-layer event. Each MUST be allocation-free (FMP-5) and MUST NOT perform blocking I/O. Each writes the encoded body bytes (dialect-encoded MD application message, without per-session header fields) into the caller-supplied buffer and returns the byte length written.

| Method | Triggered by | Body produces |
|--------|-------------|---------------|
| `encodeIncrementalRefreshBody(event, buf)` | `BookDelta` from matching layer | Dialect-encoded `35=X` body (without per-session header fields). |
| `encodeSnapshotFullRefreshBody(event, buf)` | `BookChanged` from matching layer; subscribe-time `InitialSnapshotRequest` (§4.4.2); halt / EOD broadcast (see "Halt / EOD" below). | Dialect-encoded `35=W` body. |
| `encodeTradePrintBody(event, buf)` | `Trade` from matching layer | Dialect-encoded `35=X` body with `MDEntryType=2 (Trade)`. In the standard dialects the single entry is `MDUpdateAction=0`, `MDEntryType=2`, the trade id in `MDEntryID (278)`, `Symbol`, price, size, with no `RptSeq` (T-0215). All in-scope plugins (FIX 4.2 / 4.4 / FIXT.1.1) MUST use this message-type + entry-type combination — `35=X` with `MDEntryType=2` is supported across all in-scope FIX versions. |
| `encodeSecurityStatusBody(event, buf)` | `SecurityStateEvent` from matching layer; after a subscriber's initial snapshot when the instrument is not in continuous trading (T-0215, "Status on join" below). | Dialect-encoded `35=f`. |
| `encodeSystemEventBody(event, buf)` | `SystemEvent` from matching layer (session-start, session-end, market-state) | Dialect-encoded system event message. The reference `fix.4.4.standard` and `fix.4.2.standard` plugins MUST use `35=h TradingSessionStatus` with `TradSesStatus` (tag 340) — values `2 (Open)` and `3 (Closed)` for session-start / session-end, additional values per F-006 Rule for market-state transitions. `35=h` is available in FIX 4.2 and later. |

**RFQ trade prints (T-0307, ADR 049 §8).** An RFQ trade reaches the plugins through the same trade-print call. The trade-print event carries the mark the venue sets for RFQ prints: a FIX tag (MDMkt 275, TradingSessionSubID 625 or TradeCondition 277; none for an order-book trade or a mark set to `NONE`) and its value. The snapshot event carries the same pair for its last-trade entry. A plugin that writes them puts `<tag>=<value>` in the trade entry after MDEntrySize (271); the `fix.4.4.standard` and `fix.5.0sp2.standard` plugins do. A plugin written before T-0307 sees no mark (the members have defaults) and prints an RFQ trade as an unmarked trade. Java members: `docs/tech-design/modules/market-marketdata.md`.

Per-session header fields (`BeginString`, `BodyLength`, `MsgSeqNum`, `SenderCompID`, `TargetCompID`, `SendingTime`, `CheckSum`, `MDReqID`) are **not** the body encoder's responsibility — they belong to the framing step in §4.5.

**`RptSeq` as event argument (not side-channel read).** The dispatcher passes the per-instrument `RptSeq` as a field on the `event` argument to every body-encode method — plugins MUST NOT side-channel-read `DepthCacheEntry.lastSequenceNumber()` themselves. For `BookDelta` events, the `RptSeq` field is the per-instrument sequence number stamped on the delta at emission time. For `BookChanged` events, the dispatcher reads `DepthCacheEntry.lastSequenceNumber()` post-apply and stamps it on the event argument before fan-out. This guarantees all plugins receive the same `RptSeq` for the same event (Rule SUB-6) and removes the race-window in which two plugins reading `DepthCacheEntry.lastSequenceNumber()` independently could observe different values across the T-0104 seq-lock retry.

**Halt / EOD broadcast.** A halt or EOD event from the matching layer is dispatched as **two concurrent SPI invocations in the same dispatch cycle**: `encodeSecurityStatusBody` produces the `35=f SecurityStatus` notification (with `SecurityTradingStatus` tag 326), and `encodeSnapshotFullRefreshBody` produces the frozen-book snapshot (with `RptSeq` from `DepthCacheEntry.lastSequenceNumber()` and the same depth state the matching layer froze). Both calls receive the same event argument extended with `haltReason` / `securityTradingStatus` fields so the plugin can populate dialect-specific halt-context tags in the snapshot if its dictionary defines them. The dispatcher emits the `35=f` first, then the snapshot — both messages reach the writer thread within the same dispatch cycle. F-026 Rules IMD-09 / IMD-10 (halt/EOD via frozen-book snapshot) are preserved; the F-038 split into two SPI calls is an internal refinement that makes the security-status notification dialect-correct for each plugin's dictionary.

**Status on join (T-0215).** A snapshot carries book levels only, so a subscriber that joins while an instrument is halted (or in any state other than continuous trading) would not learn the status from its first `35=W`. The platform therefore keeps the last status per instrument and, directly after a subscriber's initial snapshot, asks the plugin for a `35=f` body and offers it to that subscriber alone. Nothing is sent for an instrument in continuous trading. The snapshot event's `haltStatus()` is empty, and the standard plugins no longer write a status row into `35=W`.

**Delivery contract (T-0216).** Which subscribers a body is offered to is decided by the platform, not the plugin: by the update type and entry types of the subscriber's request, the venue's delivery model and its slow-consumer policy. The contract is specified in `api-contracts.md` ("Market Data Delivery Contract"). For the plugin it means two things. `encodeSnapshotFullRefreshBody` may be called more than once per dispatch with events that differ in `includesBook()` and `lastTradeId()` (a subscriber may have asked for the book, for trades, or both), and a snapshot whose event reports a last trade ends with an `MDEntryType=2` entry. `encodeIncrementalRefreshBody` output is offered to incremental subscribers only.

#### 4.4.1 Body-encode buffer ownership protocol

The `buf` argument to every `encodeBody*` method is a **dispatcher-owned, pre-allocated direct buffer**. The lifecycle is:

- **Allocation.** At boot, `MdFixEventDispatcher` allocates **one body buffer per loaded plugin** (not per instrument, not per event). The buffer is sized to the format's maximum expected body length (see "Sizing" below). Buffer references are held by the dispatcher for the venue process lifetime.
- **Per-event use.** On each matching-layer event, the dispatcher passes the same buffer reference for plugin P to `plugin[P].encodeBody*(event, buf)` for every event throughout the run. The plugin overwrites the buffer in place each call; it MUST NOT retain a reference to `buf` past the return of the method.
- **Hand-off.** The dispatcher passes the encoded bytes to writer-thread framing as a `(buf, offset, length)` slice. The writer thread copies bytes out of `buf` into its own (per-session) framing buffer; it does NOT retain a reference. The body buffer is therefore safe to reuse on the very next matching-layer event.
- **No per-event allocation.** The plugin MUST NOT allocate any heap object during the `encodeBody*` call — not an `Iterator`, not a `String`, not a boxed primitive, not a new encoder/flyweight instance, not a defensive copy. The plugin's encoder state (header encoder, message encoder, repeating-group cursors) is constructed at `start()` time and **wrapped** against the supplied buffer on each call. Dictionary-driven encoder strategies (§6.4) MUST traverse pre-built primitive-indexed tag arrays — never `Map.entrySet()` / `keySet()` / `values()` iterators, never `String.format`, never `Long.valueOf`. The reference `fix.4.4.standard` plugin (the strangler-extracted F-026 encoder) already satisfies this; overlay plugins built on top of it inherit it.

**Sizing.** The dispatcher chooses each buffer's capacity from the plugin's declared maximum body length at boot (a field on the plugin manifest; defaults to 8 KB if absent, matching F-037's `default-plugin.encode.buffer-bytes`). 8 KB comfortably fits a 50-level FIX 4.4 snapshot (~3 000 bytes of body) plus headroom; FIX 4.2 / FIXT.1.1 are similar. Overlay plugins' extension fragments may add tens of bytes per level — well within the 8 KB envelope.

**Overflow.** If a plugin writes more bytes than the buffer's capacity (a plugin bug — the manifest declared a smaller maximum than the encoder actually produces), the body encoder method MUST return `-1` (or its language-equivalent overflow sentinel) without writing partial output. The dispatcher treats overflow identically to a plugin exception (§8.4): the event is dropped for that plugin, the per-plugin error counter increments, and `MD-PLUGIN-DEGRADED` fires on threshold breach. No buffer resize, no per-event re-allocation.

#### 4.4.2 Subscribe-time snapshot dispatch and PENDING_SNAPSHOT ordering

A subscribe arrives on a QFJ session thread (inbound `35=V` after dictionary validation and entitlement check). The platform must deliver an **initial snapshot** to the subscriber before any incremental update for the same instrument — FIX MD's `RptSeq` continuity guarantee depends on the subscriber seeing the snapshot first and using its `RptSeq` as the baseline against which incoming `35=X` messages are validated. With the F-038 two-stage dispatcher, this is non-trivial: incremental events for the instrument are already flowing on the matching dispatch thread while the session thread is mid-subscribe. Without explicit ordering, a `BookDelta` could be framed for the new session before its initial `35=W` reaches the writer.

The design closes this race with a **synthetic-event enqueue + `PENDING_SNAPSHOT` subscription state**:

- **Enqueue mechanism.** When the session thread completes the subscribe (entitlement passed, registry updated atomically via the §5.2.1 copy-on-write protocol), it enqueues a synthetic `InitialSnapshotRequest(sessionId, instrumentId)` event onto the same per-instrument matching dispatch queue that carries `BookChanged` / `BookDelta` events. The enqueue is the only cross-thread interaction — the session thread does NOT call into the dispatcher directly. The synthetic event is ordered with any concurrent matching-layer events for the same instrument by FIFO queue semantics.

- **PENDING_SNAPSHOT state.** The subscription record (§5.2.1 platform-record fields) carries a state field with values `{PENDING_SNAPSHOT, ACTIVE}`. The record is registered in state `PENDING_SNAPSHOT` at subscribe time. The dispatcher's incremental fan-out path (§4.4 `encodeIncrementalRefreshBody`) **skips** sessions whose subscription record is in `PENDING_SNAPSHOT` state — those sessions receive only the snapshot for the moment.

- **Snapshot encode on matching dispatch thread.** When the dispatcher dequeues an `InitialSnapshotRequest`, it processes it on the matching dispatch thread using the **dispatcher-owned** `DepthCacheSnapshotProvider` instance (NOT a session-owned one — per T-0104, each thread that calls the provider must hold its own). The dispatcher allocates and owns exactly one `DepthCacheSnapshotProvider` for the matching dispatch thread, used for both periodic snapshots (F-037 N5 pattern reused) and subscribe-time snapshots. The encode invokes the bound plugin's `encodeSnapshotFullRefreshBody(snapshotEvent, buf)` on the same body buffer used by `BookChanged` encodes (§4.4.1 — buffer is per-plugin, reused).

- **Snapshot frame + state transition.** After body-encode, the dispatcher schedules `frameForSession(body, session, …)` onto the session's writer thread (§4.5.1 frame queue). The writer thread, after the framing write completes, marks the subscription record as `ACTIVE` via a single volatile-write to the state field (no copy-on-write rebuild — the state field is a separate volatile, scoped to the record). From the next event onward, incremental fan-out for that session is included.

- **`RptSeq` baseline guarantee.** The initial snapshot's `RptSeq` is sourced from `DepthCacheEntry.lastSequenceNumber()` at the moment of snapshot encode (same source as `BookChanged` events per SUB-6). Any `BookDelta` events for the same instrument that arrived in the queue **before** the synthetic `InitialSnapshotRequest` were processed before the new session existed in the registry — they did not target it. Any `BookDelta` events that arrive **after** the synthetic request are processed after the snapshot is enqueued for framing (FIFO); when they reach the dispatcher, the session is still `PENDING_SNAPSHOT` and is skipped, so no `35=X` is emitted before the `35=W`. Once the writer transitions the record to `ACTIVE`, subsequent `BookDelta` events carry `RptSeq` values strictly greater than the snapshot's, preserving F-026's gap-detection contract.

- **Failure handling.** If the snapshot encode throws (plugin exception per §8.4), the `SafePluginProxy` records the failure as usual and the dispatcher does NOT schedule the framing for the snapshot. The session remains in `PENDING_SNAPSHOT` indefinitely. This is an acceptable failure mode: the subscriber never receives a `35=W`, eventually the venue's session-timeout machinery (F-005) or operator intervention disconnects the session, and the subscriber re-logs and re-subscribes. The `MD-PLUGIN-DEGRADED` admin event surfaces the failure to operators.

### 4.5 Per-session framing (writer thread)

- **`frameForSession(bodyBytes, session, buf)`** — invoked on a writer thread once per `(plugin, session)` pair per event. Stamps the per-session header on the encoded body, substitutes the session's `MDReqID` for the subscription that triggered delivery, and writes the framed bytes into the caller-supplied buffer. Returns the framed length. May allocate (writer-thread allocation is acceptable per FMP-5); MUST NOT perform blocking I/O.

The framing step exists because FIX inherently re-encodes the header per session. F-026's existing `MsgSeqNum`-stamping logic is reused; the plugin's responsibility is dialect-specific framing only (e.g., FIXT.1.1 framing differs from FIX.4.4 framing).

**Zero-length body contract.** When the body-encode step produces zero bytes for a plugin (plugin threw and `SafePluginProxy` returned the zero-length sentinel per §8.4, or the plugin returned a buffer-overflow sentinel per §4.4.1), the dispatcher MUST NOT invoke `frameForSession` for any session bound to that plugin for this event. Plugins MAY assume `frameForSession` is never called with a zero-length `bodyBytes` and MUST NOT write defensive checks for that case. Sessions bound to the throwing plugin observe a `RptSeq` gap (no message delivered for this event) and recover via re-subscription per F-026's existing protocol. The coalesce slot for affected sessions is left in its prior state — the next successful encode for the instrument coalesces normally and produces a `SNAPSHOT` upgrade if the slot was in `DELTA` state (preserves F-026 Rule IMD-08 semantics).

#### 4.5.1 Frame-queue hand-off (matching thread → writer thread)

The hand-off from the dispatcher's matching-thread fan-out to a per-session writer thread uses **one bounded SPSC queue per writer thread**:

- **Queue type**: bounded single-producer-single-consumer (the dispatcher is the sole producer; the writer thread is the sole consumer). SPSC matches F-037's `RingBufferRetransmissionStore` pattern and F-026's existing IO-thread queue pattern.
- **Capacity**: defaults to `market.md-fix.frame-queue.capacity` (default 1024 slots per writer). Sized so that one second of typical event rate (a few hundred snapshots/sec per writer) fits comfortably.
- **Slot contents**: a pre-allocated descriptor record `(bodyBuf, offset, length, sessionRef, formatId)` — no allocation per offer on the matching thread.
- **Overflow policy** (writer thread fell behind): the dispatcher **drops the frame for the affected session** (it does NOT block, it does NOT retry, it does NOT re-encode). The dispatcher increments the per-plugin counter `md.fix.plugin.missed-frames.total{formatId=X}` and logs a rate-limited WARN. The subscriber sees a `RptSeq` gap, recoverable via re-subscription per F-026 protocol. Matching dispatch thread continues immediately to the next event.

This is the same backpressure shape F-026's existing slot-coalesce uses for slow subscribers (Rule IMD-08): the matching pipeline never blocks on a slow consumer. F-038 inherits this guarantee.

### 4.6 Inbound dialect hooks

- **`parseDialectMdReqExtensions(session, typedMessage)`** — invoked by the platform's inbound dispatcher when an `35=V` MarketDataRequest arrives on a session bound to this plugin and the message has already passed QFJ dictionary validation against the effective dictionary (DIC-4). Returns an opaque dialect-state record (or null/empty if the plugin has nothing dialect-specific to extract). The platform attaches this record to the subscription entry it creates in the shared registry (SUB-2 plugin-local extension state).
  - **Thread context.** Always invoked on the **session-owned thread** (the QFJ IO/session thread that delivered the inbound `35=V`). NEVER invoked on the matching dispatch thread. The hook MAY freely allocate — session-thread allocation is acceptable; the matching dispatch thread is unaffected by this hook.
  - **Immutability contract on the returned record.** Once stored in the shared subscription registry, the dialect-state record MUST be treated as **immutable**. Plugins MUST NOT retain a mutable reference and write into the record post-registration; downstream readers (the dispatcher's body encoders on the matching dispatch thread) read the record without synchronization, relying on the platform's atomic-replacement guarantee.
  - **Re-subscribe semantics.** On a duplicate subscribe for the same `(session, instrumentId)` (SUB-4 no-op at registry level), the platform RE-invokes `parseDialectMdReqExtensions` with the new inbound message and **atomically replaces** the existing plugin-local state record with the new return value. This lets subscribers update dialect-extension fields (e.g., a changed subscription tier) by re-issuing a subscribe without an explicit unsubscribe/subscribe cycle.
  - **Failure mode.** If the hook throws, `SafePluginProxy` catches the exception; the subscribe proceeds with empty dialect state for that subscription (the registry entry is created with a sentinel "no extensions" record). Counter increments per OBS-1. See §9.
- **`encodeMdRequestReject(session, reason)`** — invoked when the platform decides to reject a subscription (entitlement failure, unknown symbol, subscription-limit exceeded, etc.). Returns the dialect-encoded reject bytes (`35=Y MarketDataRequestReject` for FIX 4.2 / 4.4 / FIXT.1.1 — `35=Y` is supported in all in-scope versions). The reason record carries one of the canonical `MdRejectReason` enum values (Rule SUB-8); the plugin translates the canonical value to the dialect's reason codes (`MDReqRejReason` tag 281 and human-readable `Text` tag 58). Invoked on the session-owned thread; may allocate.

### 4.7 What the SPI does NOT contain

- No `onLogon`, no `onLogout`, no session lifecycle. F-005 owns sessions; plugins are session-bound but session-unaware (FMP-4, EXT-7, MIG-3).
- No subscription registry. SUB-1 is platform-side.
- No port, no acceptor, no transport binding (contrast F-037's `MdSbeChannelBinding`). FIX MD sessions are F-005's responsibility.
- No outbound validation. DIC-5 makes outbound encoding trusted; the plugin owns correctness.

### 4.8 Relationship to F-037's `MdSbeFormatPlugin`

Two parallel SPIs. F-037's `MdSbeFormatPlugin` is the SBE-side SPI; F-038's FIX-MD SPI is this document. They share only upstream data:

- Both read matching-layer events (`BookChanged`, `BookDelta`, `Trade`, `SecurityStateEvent`, `SystemEvent`) via the same per-instrument off-critical-path queue.
- Both read book state from `DepthCacheStore` via `DepthCacheSnapshotProvider` (T-0104) for snapshot encoding.
- Both share the venue's metric registry, the `AdminBroadcastChannel` admin-event pipeline, and the `MD-PLUGIN-DEGRADED` admin-event name.

There is no shared interface, no shared `MdSbeChannelBinding`, no plugin that implements both SPIs in v1.

## 5. Component map

```mermaid
flowchart LR
    subgraph Matching["Matching Layer (existing)"]
        IP["InstrumentProcessor"]
        Q["per-instrument typed queue"]
    end

    subgraph F005["Feature 005 (existing, extended)"]
        SA["MarketDataAcceptor (QFJ)"]
        SC["SessionConfig + SessionDialectResolver"]
        ST["Session threads + writer pool"]
    end

    subgraph F026["Feature 026 (existing, body-encoder replaced)"]
        SR["SubscriptionRegistry (extended)"]
        PC["Pending-slot coalesce + writer pool"]
    end

    subgraph F038["Feature 038 (new)"]
        REG["MdFixPluginRegistry"]
        DM["DictionaryMerger"]
        DISP["MdFixEventDispatcher"]
        PROX1["SafePluginProxy(fix.4.4.standard)"]
        PROX2["SafePluginProxy(fix.4.2.standard)"]
        PROXO["SafePluginProxy(fix.4.4.reference-overlay)"]
    end

    subgraph Shared["Shared platform"]
        DCS["DepthCacheStore + DepthCacheSnapshotProvider (T-0104)"]
        ABC["AdminBroadcastChannel"]
        MET["Metric registry"]
    end

    IP --> Q
    Q --> DISP
    DISP --> PROX1
    DISP --> PROX2
    DISP --> PROXO
    PROX1 --> PC
    PROX2 --> PC
    PROXO --> PC
    PC --> ST
    SA --> SC
    SC --> REG
    REG --> DM
    REG --> PROX1
    REG --> PROX2
    REG --> PROXO
    DISP --> SR
    SA --> SR
    PROX1 -.errors.-> ABC
    PROX2 -.errors.-> ABC
    PROXO -.errors.-> ABC
    PROX1 -.counter.-> MET
    PROX2 -.counter.-> MET
    PROXO -.counter.-> MET
    DISP --> DCS
    PC --> DCS
```

*Diagram: components introduced by F-038 (centre column) and how they integrate with existing F-005, F-026, and shared platform infrastructure.*

### 5.1 New components

| Component | Module | Responsibility |
|-----------|--------|---------------|
| `MdFixPluginRegistry` | `market-marketdata` | Discovers plugins via `ServiceLoader` at boot. Validates identity uniqueness (FMP-3). Resolves overlay → base linkages (EXT-2, EXT-5, EXT-6). Wraps each plugin in `SafePluginProxy`. Exposes the loaded-plugins list to the actuator info endpoint at `md.fix.plugins` (OBS-3). |
| `SafePluginProxy` | `market-marketdata` | Decorator implementing the SPI. Wraps every plugin method in try/catch. Maintains a per-plugin sliding-window failure counter keyed by `(formatId, schemaVersion)`. Emits `MD-PLUGIN-DEGRADED` admin event on threshold breach (OBS-2). Increments the per-plugin counter metric (OBS-1). See §5.1.1 for the hot-path allocation contract. |
| `MdFixEventDispatcher` | `market-marketdata` | Two-stage fan-out coordinator. On each matching-layer event: (1) invokes each plugin's body encoder once on the matching dispatch thread, (2) iterates the shared `SubscriptionRegistry` and schedules per-session framing on writer threads. |
| `DictionaryMerger` | `market-marketdata` | Boot-time merger. For each overlay plugin, composes the base dictionary with the overlay fragment to produce the effective dictionary (DIC-3). Detects tag conflicts (EXT-4) and missing bases (EXT-2). Output is cached for the venue process lifetime. |
| `SessionDialectResolver` | `market-session` | Extension of F-005's session config. Maps each FIX `SenderCompID` to a `formatId` (DIA-1). Validates the mapping at boot (DIA-3, DIA-7). Consulted at Logon to bind the session to a plugin (DIA-2, DIA-4, DIA-5). |

All `market-marketdata` components above keep `market-marketdata`'s existing module-isolation invariants: no dependency on `market-session`, on `market-matching`, or on any Spring/framework types. `SessionDialectResolver` lives in `market-session` because it consumes F-005's session config surface and runs in the session-establishment path. The tech-design phase will update `docs/tech-design/reference/build-and-test.md` to record the same module assignments and re-verify the module dependency graph remains a DAG.

#### 5.1.1 `SafePluginProxy` hot-path implementation contract

`SafePluginProxy` is on the hot path: every `encodeBody*` call on the matching dispatch thread, every `frameForSession` call on a writer thread, and every `parseDialectMdReqExtensions` / `encodeMdRequestReject` call on a session thread, passes through the proxy. The proxy MUST satisfy the same allocation-free invariant as the underlying plugin call (FMP-5). Implementation contract:

- **Try/catch boundary.** Each SPI method on the proxy wraps the underlying plugin invocation in a single try/catch. The JIT may not inline across the try/catch boundary, which costs ~5-15 ns of dispatch overhead per call on a hot path. This is accepted as the price of plugin isolation; for context, F-037's existing dispatcher pays the same cost.
- **Sliding-window failure counter.** Each proxy instance owns a **fixed-size ring buffer of primitive `long` failure timestamps**, sized to `consecutive-failures` slots (default 3, per `market.md-fix.plugin-degraded.consecutive-failures`). The ring is allocated at proxy construction (boot) and reused for the venue's lifetime. On exception: record `System.nanoTime()` into the next ring slot (modulo `consecutive-failures`); check whether the oldest slot's timestamp is within `window-seconds` of the newest; if so, the threshold is breached. The check is a single subtraction and a single comparison — no allocation, no autoboxing, no `Duration` objects, no `ArrayDeque`, no iterator. Counter state is a single per-proxy ring + a per-proxy "head" index + a per-proxy "suppress" boolean for the OBS-2 re-fire policy.
- **Successful-call recovery gate.** On every successful (non-throwing) plugin call, the proxy clears the `suppress` flag without allocation. The next qualifying window after that clear re-fires `MD-PLUGIN-DEGRADED` (OBS-2 re-fire policy).
- **Admin-event emission is OFF the matching dispatch thread.** When the proxy decides to emit `MD-PLUGIN-DEGRADED`, it MUST NOT call `AdminBroadcastChannel.publish()` synchronously. Synchronous publish risks unbounded latency on the matching dispatch thread because the underlying Chronicle Queue (or equivalent admin pipeline) can incur mmap cold-page faults, disk-write blocking, or kernel-level back-pressure on first write after a quiescent period. Instead, the proxy enqueues an `AdminEvent` record into a bounded **MPSC queue** (many producers — every `SafePluginProxy` instance can offer from whichever thread its SPI call ran on, including the matching dispatch thread, writer threads, or session threads — single consumer = the dedicated admin-writer thread). A dedicated low-priority thread (`md-fix-admin-writer`, T19 in the platform threading model) drains the queue and performs the actual `AdminBroadcastChannel.publish()` off the matching dispatch path. The matching dispatch thread's exception-path cost is bounded: ring-buffer slot write + a single MPSC queue offer (Agrona `ManyToOneConcurrentArrayQueue` or equivalent, < 100 ns).
- **`AdminEvent` record allocation.** The `AdminEvent` record is pre-allocated. Each proxy owns a small pool of admin-event records (sized to handle a burst of degraded events before the admin-writer thread drains them — pool size 16 is comfortable). On emission, the proxy takes a free record from its pool, populates the fields (`formatId` and `schemaVersion` are constants per proxy; `errorCount`, `lastExceptionType`, `lastExceptionMessage` — the message is captured by reference into the proxy's pre-allocated string buffer to avoid allocation — `lastEventType`, `lastInstrumentId`, `timestamp`), and offers it to the MPSC queue. The admin-writer thread returns records to the pool after publish.
- **Counter metric increment.** Counter increments (`md.fix.plugin.errors.total`, `md.fix.plugin.degraded.total`) use the venue's existing Micrometer counter primitives — Agrona-backed `AtomicCounter` or equivalent, allocation-free, lock-free. F-037 uses the same primitives.

The cumulative matching-dispatch-thread cost on an exception is bounded by: ring-write + counter-increment + MPSC-offer + (rare) pool-acquire + record-populate + (rare) string-buffer-copy — all primitive operations, all allocation-free. The exception-path latency is bounded at a few microseconds even if the admin-writer thread is stuck. The matching dispatch thread continues immediately to the next event.

### 5.2 Reused / extended existing components

| Component | Source | What changes for F-038 |
|-----------|--------|-----------------------|
| `MarketDataAcceptor` (QFJ acceptor) | F-005 | Per-session effective dictionary is bound at session-establishment time from the resolved plugin's dictionary. |
| `SubscriptionRegistry` | F-026 (extracted / extended) | Becomes a platform-shared component (SUB-1). Adds per-entry plugin-local state slot for `parseDialectMdReqExtensions` output (SUB-2). Concurrency model promoted to copy-on-write — see §5.2.1. |
| Pending-slot coalesce machinery, writer pool, MDReqID substitution | F-026 | Body-encode rewired through the plugin SPI (§7.2); other machinery untouched. |
| `DepthCacheStore` + `DepthCacheSnapshotProvider` | F-037 / T-0104 | The `MdFixEventDispatcher` holds its own dedicated `DepthCacheSnapshotProvider` instance for the matching dispatch thread, used for both subscribe-time snapshots (§4.4.2) and any future periodic-refresh extension. Session threads do not hold their own `DepthCacheSnapshotProvider` — all snapshot encoding for F-038 runs on the matching dispatch thread. Same store powers F-037 SBE plugins. |
| `AdminBroadcastChannel` | Existing admin pipeline | Carries `MD-PLUGIN-DEGRADED` admin events to admin consumers (cross-process per the project's existing admin-broadcast plumbing). |
| Metric registry | Existing observability surface | Hosts `md.fix.plugin.errors.total{formatId=X,schemaVersion=Y}` counters (OBS-1). |

#### 5.2.1 `SubscriptionRegistry` concurrency contract

The registry is read by the matching dispatch thread on every event (for fan-out) and written by session threads at subscribe / unsubscribe / disconnect. The contract is **copy-on-write under a volatile reference**:

- **Read path** (matching dispatch thread, hot): a single volatile read of the current snapshot reference yields an immutable view of the entire registry. The dispatcher iterates this view to find subscribers for an instrument. Lookup is via a pre-built primitive index (`instrumentId → flyweight cursor over a packed subscriber array`), not a `Map.get` returning a `List`. **No locking, no allocation, no boxing on the read path.**
- **Write path** (session thread, rare): on subscribe / unsubscribe / disconnect, the session thread builds a new immutable snapshot from the old one + the mutation, then publishes it via a volatile-write to the snapshot reference. Concurrent writes are serialised via a single writer guard (e.g., synchronized block on a sentinel — contention is negligible because subscribe rate is orders of magnitude below event rate). Allocation on the write path is acceptable.
- **Memory cost**: one snapshot per published mutation. The old snapshot becomes eligible for GC once no reader holds the reference, which (because all readers complete their iteration in microseconds) happens within the next GC cycle. At typical subscribe rates (units per second) this is dominated by routine allocation churn.

**Field-level ownership** within each subscription record:

| Field | Owner | Notes |
|-------|-------|-------|
| `(sessionId, instrumentId)` | Platform — record key | Identity. |
| `state` | Platform — volatile field | One of `{PENDING_SNAPSHOT, ACTIVE}`. Written by the session thread on subscribe (initial value = `PENDING_SNAPSHOT`); transitioned to `ACTIVE` by the writer thread after the initial `35=W` framing write completes. Read by the dispatcher on every incremental fan-out to decide whether to include the session. Single volatile word — no copy-on-write rebuild required for state transitions. See §4.4.2 for the ordering protocol it implements (Rule SUB-7). |
| `MDReqID` | Platform — base metadata | Set at subscribe time by the platform's inbound handler; consumed by F-026's per-session framer (untouched). |
| Subscription metadata (depth, frequency, MDUpdateType) | Platform — base metadata | Parsed from `35=V` by QFJ + the platform's inbound dispatcher. |
| Plugin-local extension state | Plugin — opaque slot (SUB-2) | The opaque record returned by `parseDialectMdReqExtensions`. Treated as immutable once published. Re-subscribe atomically replaces the entire record. |
| Coalesce slot (pending body bytes + DELTA/SNAPSHOT state) | Plugin-scoped, per `(sessionId, instrumentId, plugin)` | Lives in the plugin-local extension slot. Per §7.2, the coalesce body is the plugin's encoded output — different plugins for the same `(session, instrumentId)` (e.g., overlay vs. base, future) would have independent slots. |

This split keeps dialect-agnostic cross-cutting concerns (entitlement check, kill switch, halt broadcast) on the platform record and dialect-specific bytes / extension fields in the plugin-local slot — without forcing every read of the registry to dereference the plugin-local extension.

## 6. Overlay composition

The `DictionaryMerger` is the engine that turns the overlay manifest into an effective dictionary. The merger runs once per overlay at boot.

### 6.1 Inputs

- The base plugin's full dictionary (returned from the base's `dictionarySource()`).
- The overlay plugin's extension fragment (returned from the overlay's `dictionarySource()`).
- The overlay's manifest declaring `extendsBase = <baseFormatId>`.

### 6.2 Merge algorithm (conceptual)

1. Resolve `extendsBase`. If the named base plugin is not present in the boot manifest, fail boot with an error naming the overlay and the missing base (EXT-2).
2. Reject overlay-of-overlay: if the resolved base is itself an overlay, fail boot (EXT-5).
3. Reject duplicate overlays sharing a base: if a second overlay declaring the same `extendsBase` is already merged, fail boot naming both overlays and the base (EXT-6).
4. For each tag declared in the overlay fragment:
   - If the tag number is already defined by the base dictionary, fail boot naming the overlay, the base, and the conflicting tag number (EXT-4). An overlay that intends to *replace* a base behaviour MUST use a tag number not in the base.
   - Otherwise, add the tag definition to the merged dictionary.
5. For each message-type extension declared in the overlay (e.g., add tag 5001 to `MarketDataSnapshotFullRefresh`), validate that the host message exists in the base and that no field-presence conflict exists; otherwise, append the fragment to the merged message definition.
6. For each new message type declared in the overlay (e.g., a dialect-specific MD reject message), add the message to the merged dictionary unconditionally — there is no name-collision possibility because the base's message catalogue is closed under the FIX version's published spec.

The merged dictionary is the **effective dictionary** for the overlay plugin. Sessions bound to the overlay use this dictionary for both QFJ per-message validation (DIC-4) and the plugin's encoder (whether dictionary-driven or hand-rolled, see §6.4).

**Complexity.** The merge algorithm runs in O(|base| + |overlay|) tag operations when implemented with a primitive-keyed map (e.g., Agrona `Int2ObjectHashMap` or `LongHashMap` keyed by tag number) for the conflict check at step 4 — not O(|base| × |overlay|) as a naive nested scan would suggest. The cost is bounded by ~600 standard FIX 4.4 tags plus a few dozen overlay tags per dialect — completes in microseconds even at boot. No hot-path concern.

### 6.3 Worked example — `fix.4.4.standard` + `fix.4.4.acme-2025`

Manifest excerpt (overlay):

```
formatId: fix.4.4.acme-2025
schemaVersion: 1
extendsBase: fix.4.4.standard
```

Overlay dictionary fragment:

```
<fields>
    <field number="5001" name="AcmeClientOrderTag" type="STRING"/>
    <field number="5002" name="AcmeSubscriptionTier" type="CHAR" enum="G,S,P"/>
    <field number="5003" name="AcmeReserved" type="INT"/>
</fields>
<messages>
    <message name="MarketDataSnapshotFullRefresh" msgcat="app">
        <field name="AcmeClientOrderTag" required="N"/>
        <field name="AcmeSubscriptionTier" required="N"/>
    </message>
</messages>
```

Merger output: an effective dictionary equal to the standard FIX 4.4 dictionary plus tag 5001 and 5002 appended to `35=W` (and tag 5003 defined but unused). Tags 5001–5003 do not collide with any standard FIX 4.4 tag (4.4's user-defined range starts at 5000); the merge succeeds. The overlay plugin's `encodeSnapshotFullRefreshBody` encodes the standard 4.4 snapshot body and additionally writes tags 5001 / 5002 with the values it sourced from its plugin-local subscription record.

### 6.4 Encoder strategy under merge

Two encoder strategies are compatible with the merged-dictionary model; the SPI does not mandate either:

- **Dictionary-driven generic encoder**: the plugin uses a generic dictionary-driven encoder that walks the effective dictionary at boot to derive its encode loop. Cheap to author; less efficient. MUST satisfy the §4.4.1 allocation-free constraint (pre-built primitive-indexed tag arrays; no `Iterator` / `Map.entrySet()` / `String.format`).
- **Generated / hand-rolled encoder**: the plugin author writes the body encoder against the effective dictionary, typically using a code-generated typed message API. Faster; the reference `fix.4.4.standard` plugin uses this strategy (its body encoder is the strangler-extracted F-026 encoder).

Either strategy is acceptable for v1; the SPI accepts whichever the plugin author ships.

### 6.5 Overlay → base encoder delegation pattern

Overlay plugins extend the base plugin's wire output by adding dialect-specific tags (e.g., `fix.4.4.acme-2025` adds tags 5001 / 5002 to the `35=W` body of `fix.4.4.standard`). The v1 design supports exactly one composition model for overlay encoders:

- **Base-encoder delegation.** At boot, the `MdFixPluginRegistry` resolves each overlay plugin's `extendsBase` reference and injects a handle to the base plugin's encoder into the overlay's `start()` call (or via constructor injection — the implementation choice is tech-design's). The overlay plugin's `encodeBody*` method calls the base plugin's same-named encoder first to produce the base-encoded body bytes in the buffer, then appends the overlay's dialect-specific tags directly after the base body (or rewinds and inserts in-place per the FIX wire structure — e.g., before the `CheckSum` field). The overlay's encoder does NOT re-encode the base's tags; it composes onto what the base produced.
- **Why this pattern.** It satisfies EXT-3 ("base-first then overlay") by literal construction: the base's bytes are written first, then the overlay extends them. It satisfies AC-5 (overlay-vs-base wire-diff) trivially — for tags the overlay does not touch, the overlay's output is byte-identical to the base's because the overlay copied them. It eliminates the risk of an overlay plugin's encoder drifting from the base's behaviour on un-overlay-ed tags.
- **Allocation discipline.** The overlay's encode call shares the same §4.4.1 buffer with the base call. Both must satisfy the allocation-free constraint. The base's `encodeBody*` is called as a normal method call (no proxy, no allocation), with the same `buf` argument the overlay received from the dispatcher.
- **Failure handling.** If the base's `encodeBody*` throws, the exception propagates up through the overlay's `encodeBody*` to the overlay's `SafePluginProxy`. The proxy attributes the failure to the **overlay's** counter (the proxy doesn't introspect the call stack to identify which plugin in the chain actually threw). This is acceptable because (a) the base plugin's own `SafePluginProxy` is bypassed when called from within an overlay's `encodeBody`, by design — the base is invoked as a library call, not as a top-level dispatch; (b) the operator's view of the failure (a degraded `fix.4.4.acme-2025` plugin) is correct in the operational sense — the overlay's sessions are the ones affected.
- **Forbidden alternatives in v1.** Procedural overlay hooks ("`onSnapshotEnd(buf)`" style callbacks the base invokes), buffer-rewrite overlays (overlay receives a pre-encoded buffer and mutates it after the fact), and shared-encoder-state patterns (overlay and base both write to the same encoder flyweight) are all out of scope for v1 and MUST NOT be used. The base-encoder-delegation pattern is the only supported composition model. Future versions may add others if a real overlay use case cannot be expressed via delegation.

The Phase 3 reference overlay plugin (`fix.4.4.reference-overlay`, FMP-8) demonstrates this pattern and serves as the canonical example for third-party overlay authors.

## 7. F-026 strangler integration

The strangler-fig cut is **body-encoder-only**. The reference `fix.4.4.standard` plugin replaces a narrow seam in F-026's pipeline; everything else stays.

### 7.1 What the cut replaces

F-026's `DeltaEncoder.encode` and `SnapshotEncoder.encode` — the methods that translate a `BookDelta` / `BookChanged` / `Trade` / `SecurityStateEvent` into FIX 4.4 body bytes (the dialect-encoded body, without per-session header fields). These methods become the implementation of the SPI's `encodeBody` family inside the `fix.4.4.standard` plugin. The two encoder classes are F-026's existing body-encoder seam, identified in the F-026 tech-design.

### 7.2 What stays in F-026 untouched

| F-026 component | F-038 status |
|----------------|-------------|
| Per-session FIX framing (BeginString, BodyLength, MsgSeqNum, SenderCompID, TargetCompID, SendingTime, CheckSum stamping) | Untouched. Same machinery, now invoked by the F-038 dispatcher through the plugin's `frameForSession` hook (whose 4.4 implementation delegates back to F-026's existing framer). |
| MDReqID substitution at frame time | Untouched. Lives in the per-session framer; the plugin SPI body encoders do not see MDReqID. |
| Pending-slot coalesce machinery (Rule IMD-08 / IMD-12; unified DELTA/SNAPSHOT slot per subscriber per instrument) | **One new edge to the plugin SPI.** The slot-state machine and writer-pool integration are unchanged, but a coalesce-triggered `35=W` re-encode (slow-subscriber upgrade path: DELTA → SNAPSHOT) now invokes the bound plugin's `encodeSnapshotFullRefreshBody` via `SafePluginProxy`, **not** F-026's `SnapshotEncoder.encode` directly. The coalesce slot itself lives in the plugin-local extension state (SUB-2) keyed by `(session, instrumentId, plugin)` per §5.2.1 — so an overlay session's coalesce slot carries overlay-augmented bytes rather than a base-plugin body. **Implication**: under back-pressure, overlay sessions receive coalesced snapshots that include their dialect-specific tags. A test verifying this is recommended for Phase 1 (see §7.3 below). |
| Writer thread pool (`IoThread` pool, coordinated by `IoDispatcher`) | Untouched. Threading model preserved. |
| Entitlement model (firm / session / allowed-instruments) | Untouched (SUB-5). Entitlement check is platform-side and plugin-agnostic. |
| `RptSeq` sourcing from `DepthCacheEntry.lastSequenceNumber()` (T-0104) | Untouched. `RptSeq` continues to be sourced from the depth cache, ensuring SUB-6 holds across multiple plugins. |
| Subscriber-side gap recovery via re-subscription | Untouched. The plugin does not see gap recovery; it sees the new `MarketDataRequest` as a fresh subscribe. |
| Relay-channel `DELTA` frame protocol (F-026 Rule IMD-12, frame type `0x05`) | Untouched. The F-038 dispatcher invokes `encodeBody*` on the matching dispatch thread and offers `FrameSlot`s to the per-`IoThread` SPSC frame queue, but does **not** participate in the relay-channel frame-type emission. Relay DELTA frame emission is still driven by F-026's existing writer-pool path; the per-subscriber boolean flag and coalescing rules from IMD-12 are unaffected by the multi-plugin architecture. Confirmed for Phase 1 as part of AC-4 wire-diff parity. |
| F-026's existing IT corpus (`MarketDataFIXAcceptorIT` and friends) | Untouched at the wire-test level. Re-run against the plugin path; AC-4 holds iff the wire-diff is empty modulo MIG-2 non-deterministic fields. |

### 7.3 Parity verification (AC-4)

For each event in F-026's existing test corpus, a wire-diff test captures the pre-strangler output bytes (recorded from F-026 prior to the cutover commit) and compares to the post-strangler output bytes from the plugin path. Differences are classified:

- **Tag-and-value identity**: every tag present in pre must be present in post with the same value, in the same order, except for the fields enumerated in MIG-2.
- **MIG-2 non-deterministic fields**: `SendingTime` (clock-driven), `MsgSeqNum` and `BodyLength` and `CheckSum` (derived from the per-session sequence + body), and `SenderCompID` / `TargetCompID` (depend on which session received the message). Each is validated against the same generation rule as pre-strangler — `SendingTime` matches the session's `SendingTime` format, `MsgSeqNum` is the session's next expected, `CheckSum` matches the recomputed checksum of the rest of the message.

Any unexplained difference fails AC-4 and blocks the cutover.

**Back-pressure parity test (Phase 1 addition).** AC-4 as stated runs under nominal conditions and validates body bytes for direct snapshot/incremental encodes. Because the coalesce path now invokes the plugin SPI for the `35=W` upgrade (see §7.2 row "Pending-slot coalesce machinery"), Phase 1 also runs a back-pressure scenario: an overlay session is configured with a deliberately slow consumer, the writer-pool slot is forced into DELTA→SNAPSHOT coalesce, and the resulting `35=W` is wire-diffed against the same coalesce scenario pre-strangler. The pre-strangler bytes for the overlay scenario don't exist (overlay plugins are new), so the test asserts overlay tags 5001/5002 appear in the coalesced `35=W` and that the body otherwise matches the standard 4.4 snapshot bytes. This catches the regression class CR-2 from the 2026-05-18 design review.

**Retired (T-0215).** The wire-diff parity test served the migration. The body layout has since been changed on purpose (ADR-031 amendment), so parity with pre-strangler bytes is no longer a goal. The guard is now stock-decoder conformance (requirements Rule MIG-2a / AC-4a) plus the exact-layout unit tests of the plugin.

### 7.4 Rollback

The `market.md-fix.migration.f026-compat-default` flag (default `false`) controls dialect resolution for unmapped 4.4 SenderCompIDs (MIG-4). During cutover this flag is set `true`, defaulting unmapped 4.4 sessions to `fix.4.4.standard`. If parity drift is detected post-cutover, the flag can be flipped `false` and dialect-resolution config can be edited to remove 4.4 mappings; sessions then fail Logon with `INVALID_DIALECT_CONFIG` (DIA-2) and revert to F-026's pre-strangler path (only viable if F-026's `DeltaEncoder` / `SnapshotEncoder` are still present in the build per Rule MIG-5).

**Rollback config-change sequence for a partially-migrated deployment.** A common scenario is mid-cutover: some 4.4 SenderCompIDs already have explicit `format-id` mappings to `fix.4.4.standard`; others still rely on the compat default. If parity drift is detected on a single dialect, the rollback proceeds in this order:

1. Detect the drift via AC-4 wire-diff or a production telemetry signal (e.g., an unexpected counterparty-side decode failure).
2. Set `market.md-fix.enabled = false` to immediately disable the entire FIX MD plugin subsystem. All 4.4 sessions revert to F-026's pre-strangler path (provided MIG-5 preconditions hold). This is the fastest rollback — does not require per-session config changes.
3. If only one dialect is affected and the rest of the subsystem should keep running: set `market.md-fix.plugins.fix.4.4.acme-2025.enabled = false` (or the affected formatId) to disable only the problematic plugin; sessions mapped to it fail Logon with `DIALECT_NOT_LOADED` (DIA-3); operators reconfigure those SenderCompIDs to `fix.4.4.standard` if they should continue receiving MD.
4. If `fix.4.4.standard` itself is the source of drift: set `market.md-fix.migration.f026-compat-default = false` and remove all explicit `fix.4.4.standard` mappings under `market.md-fix.dialects.*`. Those sessions then fail Logon with `INVALID_DIALECT_CONFIG`, reconnect, and route via F-026's pre-strangler code path (assuming F-026's encoder classes are still in the build per MIG-5).
5. After production stabilises, root-cause the drift, fix the plugin code, re-deploy, and re-enable in the reverse order (3 → 2 → 1).

The intended steady state is: explicit mappings exist for all 4.4 SenderCompIDs, the compat flag is `false`, and F-026's pre-strangler encoder classes are removed entirely (post-MIG-5 preconditions satisfied — at which point full subsystem disable in step 2 becomes the only rollback path remaining).

## 8. Data flows

Five scenarios. Each demonstrates a load-bearing interaction between F-038 components.

### 8.1 Outbound BookChanged → two sessions on different dialects

```mermaid
sequenceDiagram
    participant IP as InstrumentProcessor
    participant Q as Per-instrument queue
    participant DISP as MdFixEventDispatcher
    participant P44 as Plugin fix.4.4.standard
    participant P42 as Plugin fix.4.2.standard
    participant REG as SubscriptionRegistry
    participant W44 as Writer thread (session A, 4.4)
    participant W42 as Writer thread (session B, 4.2)
    participant SA as Session A socket
    participant SB as Session B socket

    IP->>Q: enqueue BookChanged (instrumentId=42, seq=N)
    DISP->>Q: dequeue
    Note over DISP: matching dispatch thread
    DISP->>P44: encodeSnapshotFullRefreshBody(event, buf44)
    P44-->>DISP: body44 (4.4-encoded bytes)
    DISP->>P42: encodeSnapshotFullRefreshBody(event, buf42)
    P42-->>DISP: body42 (4.2-encoded bytes)
    DISP->>REG: query subscribers(instrumentId=42)
    REG-->>DISP: [sessionA→fix.4.4.standard, sessionB→fix.4.2.standard]
    DISP->>W44: schedule frame(body44, sessionA)
    DISP->>W42: schedule frame(body42, sessionB)
    W44->>P44: frameForSession(body44, sessionA, outBuf)
    P44-->>W44: framed bytes (header + body44 + checksum)
    W44->>SA: write framed bytes
    W42->>P42: frameForSession(body42, sessionB, outBuf)
    P42-->>W42: framed bytes
    W42->>SB: write framed bytes
```

*Diagram: a single matching event produces one encode per plugin and one frame per (session, plugin) pair; both sessions observe the same `RptSeq` per SUB-6 because both bodies were encoded from the same `DepthCacheEntry.lastSequenceNumber()`.*

### 8.2 Inbound 35=V from a session with no dialect mapping

```mermaid
sequenceDiagram
    participant C as FIX client (SenderCompID=UNMAPPED)
    participant SA as MarketDataAcceptor (QFJ)
    participant SC as SessionDialectResolver
    participant LOG as Logger

    C->>SA: Logon (35=A, SenderCompID=UNMAPPED)
    SA->>SC: resolveFormatId(UNMAPPED)
    SC-->>SA: no mapping found
    SA->>LOG: WARN dialect-resolution failed (UNMAPPED, INVALID_DIALECT_CONFIG)
    SA-->>C: Logout (35=5, Text="INVALID_DIALECT_CONFIG: UNMAPPED")
    Note over C,SA: session does not establish
```

*Diagram: missing per-session SenderCompID → formatId mapping causes Logon reject with `INVALID_DIALECT_CONFIG`; no session state is created (DIA-2, OBS-5).*

**Logon-reject wire path applies to all DIA-* failures.** All Logon-phase rejections produced by F-038 use the FIX `Logout (35=5)` message with a human-readable `Text` (tag 58) carrying the reason code as a string token (e.g., `"INVALID_DIALECT_CONFIG: <SenderCompID>"`, `"DIALECT_NOT_LOADED: <formatId>"`, `"BEGINSTRING_MISMATCH: expected=FIX.4.4 received=FIX.4.2"`, `"APPLVERID_MISMATCH: expected=9 received=8"`). The platform does NOT use `Reject (35=3)` for these — `35=3` is reserved for per-message session-layer validation failures on established sessions (Rule DIC-4). The Logon-time reject mechanism matches standard QuickFIX/J acceptor behaviour (the acceptor rejects an invalid Logon by sending a Logout with Text) and is consistent across `INVALID_DIALECT_CONFIG`, `DIALECT_NOT_LOADED`, `BEGINSTRING_MISMATCH`, and `APPLVERID_MISMATCH` (Rules DIA-2, DIA-3, DIA-4, DIA-5).

### 8.3 Inbound 35=V on a valid overlay session with extended MDReqGrp tags

```mermaid
sequenceDiagram
    participant C as FIX client (bound to fix.4.4.acme-2025)
    participant SA as MarketDataAcceptor (QFJ, session thread)
    participant DICT as Effective dictionary (merged)
    participant POVER as Plugin fix.4.4.acme-2025
    participant REG as SubscriptionRegistry
    participant Q as Per-instrument queue
    participant DISP as MdFixEventDispatcher (matching thread)
    participant W as Writer thread

    C->>SA: 35=V with NoMDEntries + tag 5002=G
    SA->>DICT: validate message
    DICT-->>SA: valid
    SA->>POVER: parseDialectMdReqExtensions(session, typedMsg)
    POVER-->>SA: dialect state {acmeTier=G}
    SA->>REG: addSubscription(session, instId, state=PENDING_SNAPSHOT, dialectState)
    REG-->>SA: registered (or no-op if duplicate per SUB-4)
    SA->>Q: enqueue InitialSnapshotRequest(session, instId)
    Note over SA,Q: session thread done; subscribe returns to QFJ
    DISP->>Q: dequeue InitialSnapshotRequest
    DISP->>POVER: encodeSnapshotFullRefreshBody(snapshotEvent, buf)
    POVER-->>DISP: body bytes (4.4 snapshot + tag 5001/5002 from dialect state)
    DISP->>W: schedule frame(body, session)
    W->>POVER: frameForSession(body, session, outBuf)
    POVER-->>W: framed bytes
    W->>C: write framed 35=W
    W->>REG: transition(session, instId, state=ACTIVE)
    Note over DISP,REG: subsequent BookDelta events on this instrument now fan out to this session
```

*Diagram: overlay plugin parses dialect extensions and stores them as plugin-local state on the subscription record; the session thread enqueues a synthetic `InitialSnapshotRequest` onto the per-instrument matching dispatch queue and returns immediately; the dispatcher processes the snapshot on the matching dispatch thread using its own `DepthCacheSnapshotProvider` instance; the writer thread transitions the subscription from `PENDING_SNAPSHOT` to `ACTIVE` only after the snapshot is on the wire. During the `PENDING_SNAPSHOT` window, the dispatcher skips incremental fan-out for this session — guaranteeing no `35=X` precedes the initial `35=W` (Rule SUB-7).*

### 8.4 Plugin throws during body encode

```mermaid
sequenceDiagram
    participant DISP as MdFixEventDispatcher
    participant PROX as SafePluginProxy(fix.4.4.acme-2025)
    participant P as Plugin (acme-2025 implementation)
    participant CTR as Per-plugin error counter (sliding window)
    participant ABC as AdminBroadcastChannel
    participant MET as Metric registry

    DISP->>PROX: encodeIncrementalRefreshBody(event, buf)
    PROX->>P: encodeIncrementalRefreshBody(event, buf)
    P--xPROX: throws RuntimeException
    PROX->>MET: increment md.fix.plugin.errors.total{formatId=fix.4.4.acme-2025,schemaVersion=1}
    PROX->>CTR: record failure (now)
    CTR-->>PROX: window has 3 failures within 1s
    PROX->>MET: increment md.fix.plugin.degraded.total{formatId=fix.4.4.acme-2025,schemaVersion=1}
    PROX->>ABC: emit MD-PLUGIN-DEGRADED (formatId, schemaVersion, errorCount, lastExceptionType, lastExceptionMessage, lastEventType, lastInstrumentId, timestamp)
    PROX-->>DISP: returns zero-length body
    Note over DISP: dispatcher drops event for this plugin only,<br/>other plugins continue,<br/>matching thread continues
```

*Diagram: SafePluginProxy intercepts the exception, increments the counter, emits the admin event exactly once per qualifying sliding window, and returns a zero-length body to the dispatcher; sessions bound to other plugins are unaffected (FMP-6, OBS-1, OBS-2).*

### 8.5 Boot sequence

```mermaid
sequenceDiagram
    participant BOOT as Venue boot
    participant SL as ServiceLoader
    participant REG as MdFixPluginRegistry
    participant DM as DictionaryMerger
    participant PROX as SafePluginProxy(*)
    participant SC as SessionDialectResolver
    participant SA as MarketDataAcceptor

    BOOT->>SL: load(MdFixFormatPlugin.class)
    SL-->>REG: [fix.4.4.standard v1, fix.4.4.acme-2025 v1, fix.4.2.standard v1, ...]
    REG->>REG: validate (formatId,schemaVersion) uniqueness (FMP-3)
    REG->>DM: merge dictionaries per plugin
    DM->>DM: resolve extendsBase (EXT-2, EXT-5, EXT-6)
    DM->>DM: detect tag conflicts (EXT-4)
    DM-->>REG: effective dictionaries
    REG->>PROX: wrap each plugin in SafePluginProxy
    REG->>SC: bind formatId catalogue
    SC->>SC: validate per-session config (DIA-3, DIA-7)
    REG->>PROX: start() on each plugin
    REG->>SA: register effective-dictionary-per-formatId table
    BOOT->>SA: bind acceptor port + ready
```

*Diagram: boot is sequential — discovery → identity validation → dictionary merge → safe-proxy wrapping → dialect-config validation → plugin start; any failure in any phase fails boot with a clear error naming the offending plugin (DIC-2, DIC-6, EXT-2/4/5/6, FMP-3, DIA-3, DIA-7).*

### 8.6 Unsubscribe and session disconnect

Two related flows that share the same cleanup path:

- **Explicit unsubscribe.** A FIX client sends `35=V` with `SubscriptionRequestType=2 (Disable previous Snapshot+Updates Request)` against an existing subscription. QFJ validates the inbound message against the session's effective dictionary on the session-owned thread; the platform's inbound handler looks up the `(session, instrumentId)` in `SubscriptionRegistry`. If found, the handler performs a CoW snapshot rebuild that omits the `SubscriberSnapshot` for that subscription, publishes the new snapshot reference via volatile-write (per §5.2.1), and acknowledges back to the session. The plugin-local extension state record attached to the removed subscription is dropped (no `parseDialectMdReqExtensions`-symmetric cleanup hook on the SPI — cleanup is entirely platform-side). The matching dispatch thread's next fan-out scan will not see the removed entry.
- **Session disconnect.** When the QFJ session terminates (Logout received, transport disconnect, heartbeat timeout, kill switch), Feature 005 fires its `onLogout` callback on the session-owned thread. The platform iterates `SubscriptionRegistry` for entries owned by the disconnecting session and performs a single CoW snapshot rebuild that removes all of them in one volatile-write swap (more efficient than N individual rebuilds). All plugin-local extension state records for those subscriptions are dropped. No plugin hook is invoked — plugins do not see disconnect events at the F-038 SPI surface. (Note: in v1, a session bound to a plugin via `SessionDialectResolver` does not invoke `plugin.stop()` on disconnect; `stop()` is venue-shutdown-only per FMP-7 lifecycle.)

In both cases the matching dispatch thread does not block on cleanup — the CoW write happens entirely on session-owned threads.

## 9. Error handling

| Condition | Behaviour | Rationale |
|-----------|----------|-----------|
| Two plugins declare the same `(formatId, schemaVersion)` at boot | Boot fails with a log line at ERROR naming both jars (AC-2, FMP-3, OBS-4). | Identity must be unique to make admin events, metrics, and config unambiguous. Boot-fail is the only safe response — silently choosing one would hide a deployment error indefinitely. |
| Plugin throws during `start()` (boot) | Boot fails with a log line at ERROR naming the plugin, the exception class, and the exception message. `MD-PLUGIN-DEGRADED` is NOT raised at boot time — the admin pipeline is not yet running. `stop()` is invoked on every previously-started plugin (best-effort cleanup) before the venue process exits. | Failing fast at boot is strictly better than running with a half-loaded plugin set; an operator must see the failure and intervene before any session connects. Applies uniformly to in-tree and third-party plugins. |
| Plugin throws during `stop()` (graceful shutdown) | `SafePluginProxy` catches; logs ERROR with `formatId`, `schemaVersion`, exception class, and exception message; the registry continues calling `stop()` on remaining plugins. `MD-PLUGIN-DEGRADED` is NOT raised (the admin pipeline is being torn down; the suppress-until-recovered gate would never re-fire). Plugin `stop()` invocations are sequential in `(formatId, schemaVersion)` order. | Shutdown is best-effort by design; a single misbehaving plugin's cleanup MUST NOT block the other plugins from releasing resources or block the venue process from exiting. Sequential ordering is chosen for determinism in logs and for ease of debugging at shutdown. |
| Plugin throws during a body encode call (matching dispatch thread) | `SafePluginProxy` catches; `md.fix.plugin.errors.total` increments; `MD-PLUGIN-DEGRADED` admin event raised on threshold breach (OBS-2); dispatch continues for other plugins (FMP-6); the dispatcher does NOT schedule `frameForSession` for sessions bound to the throwing plugin (a zero-length body short-circuits the second stage). Sessions bound to other plugins on the same instrument receive their events normally. ERROR log line includes `formatId`, `schemaVersion`, `instrumentId`, `eventType` (e.g., `encodeSnapshotFullRefreshBody`), exception class, and exception message. | Plugins must be isolated. Forcing the matching thread to bear the exception would risk back-pressuring the queue and starving other plugins. A missed event manifests to the subscriber as a `RptSeq` gap that is recovered via re-subscription per F-026's existing protocol. |
| Plugin throws during `frameForSession` (writer thread) | `SafePluginProxy` catches on the writer thread; `md.fix.plugin.errors.total` increments; sliding-window counter records the failure (same window used by the body-encode path — they share the per-plugin proxy state); `MD-PLUGIN-DEGRADED` raised on threshold breach. The framing write is skipped for the affected `(plugin, session)` pair; the session's subscriber sees a `RptSeq` gap and re-subscribes. ERROR log line includes `formatId`, `schemaVersion`, `sessionId` (= SenderCompID), exception class, and exception message. Body bytes are not logged (they may be large; sessionId + plugin identity is enough to correlate with the body-encode error stream). | The framing-phase error context lives on the writer thread, where the `instrumentId` is no longer obvious (the body bytes have been encoded; the writer thread sees only `(bodyBytes, session)`). Logging `sessionId` instead of `instrumentId` keeps the per-session impact obvious and correlates with the inbound subscribe stream. AC-25 verifies. |
| Plugin throws during `parseDialectMdReqExtensions` | `SafePluginProxy` catches; the platform treats the inbound `35=V` as if dialect-extension parsing returned no extensions; subscription is recorded with empty dialect state; counter increments; admin event on threshold breach. | An exception parsing a dialect extension should not cause the subscribe to fail at the protocol level — it should degrade to the base-protocol behaviour and surface as an admin event so operators can investigate. |
| Overlay declares `extendsBase` for a plugin not loaded at boot | Boot fails with a log line at ERROR naming the overlay and the missing base (AC-6, EXT-2, OBS-4). | An overlay cannot function without its base; partial loading would produce silently-incorrect output. |
| Overlay dictionary defines a tag already in the base | Boot fails with a log line at ERROR naming the overlay, the base, and the conflicting tag number (AC-7, EXT-4, DIC-3). | Silent override of a base tag is the classic source of wire-format drift and counterparty-side decode failures. Forbidding it surfaces the problem at boot. |
| Two overlays share the same `extendsBase` | Boot fails naming both overlays and the base (AC-8, EXT-6). | v1 ships single-overlay-per-base; multi-overlay composition is deferred to v2 due to merge-order semantics. |
| Plugin dictionary XML is malformed | Boot fails naming the plugin (AC-17, DIC-2). | A malformed dictionary cannot be merged or used for validation; silently skipping the plugin would degrade the venue's published format set without operator awareness. |
| Plugin's `dictionarySource()` exceeds the load timeout | Boot fails naming the plugin (DIC-6). | An unbounded dictionary load could stall boot indefinitely; timeout-fail-fast keeps boot deterministic. |
| Per-session config maps a SenderCompID to a formatId that is not loaded | Where detectable at boot (formatId not in the loaded catalogue), boot fails naming the SenderCompID and the formatId (DIA-3). Where the misconfiguration is only detectable at session time (e.g., late-bound config), Logon is rejected with `DIALECT_NOT_LOADED` (AC-10, OBS-5). | Eager detection at boot is strictly better; the session-time path is the fallback only when boot-time discovery is impossible. |
| Per-session config maps a SenderCompID to a formatId whose `beginString` does not match the session's Logon | Logon rejected with `BEGINSTRING_MISMATCH` (DIA-4, OBS-5). | A 4.2 session pointed at a 4.4 plugin would silently produce 4.4-encoded output to a 4.2 decoder — guaranteed counterparty-side failure. |
| FIXT.1.1 session's `DefaultApplVerID` does not match the bound plugin's declared `applVerId` | Logon rejected with `APPLVERID_MISMATCH` (AC-11, DIA-5, OBS-5). | FIXT.1.1 multiplexes application versions on one transport; mismatched `ApplVerID` produces decoder-incompatible bytes. |
| Two config entries map the same SenderCompID to different formatIds | Boot fails naming the duplicate SenderCompID and both formatIds (AC-12, DIA-7). | "Last-wins" silently selects one and discards the other; explicit-fail surfaces the misconfiguration. |
| Two config entries map the same SenderCompID to the same formatId | Treated as a single entry; no boot fail. | Trivially idempotent; failing here would block harmless config-management redundancy (e.g., same mapping in two layered config files). |
| Inbound message fails per-message dictionary validation | QFJ emits `Reject (35=3)` with a `SessionRejectReason` consistent with the violation (AC-18, DIC-4). | QFJ-native per-message validation against the effective dictionary is the correct enforcement point; the platform does not get a chance to corrupt the message in a way the dictionary would not catch. |
| Subscribe arrives for a `(session, instrumentId)` already in the registry | No-op at registry level; plugin MAY re-send an initial snapshot at its discretion; no error returned to the subscriber (AC-14, SUB-4). | Duplicate-subscribe is a benign idempotency case in many client implementations; rejecting it would force clients to track local subscription state more aggressively than the protocol requires. |
| Unauthorised subscribe (firm / session / allowed-instruments check fails) | Platform invokes plugin's `encodeMdRequestReject` with reason; framed reject delivered to the session (AC-15, SUB-5). Decision is plugin-agnostic — authorisation does not vary by `formatId`. | Entitlement is a venue-policy concern, not a dialect concern. The plugin's only role is to translate the canonical reject reason into dialect-correct bytes. |
| Venue restart while subscriptions are active | Subscriptions are not persisted (SUB-3); subscribers reconnect and re-subscribe; fresh initial snapshots are delivered (AC-16). Plugin-local extension state (SUB-2) is **lost on restart** — it lives only in memory on the registry record. Subscribers MUST re-include any dialect-specific MDReqGrp tags on their post-restart `35=V` for the plugin's `parseDialectMdReqExtensions` to rebuild the extension state. **Cross-feature forward reference**: F-014 (Session-Layer Recovery) will need to address replication of plugin-local extension state if HA failover preservation is later required; F-038 v1 explicitly defers this — see F-038 Out of Scope. | Subscription persistence would add a recovery dependency on the registry's storage. Subscribers already implement re-subscribe-on-reconnect for transport-level disconnects. The dialect-extension state is a function of the inbound `35=V` content; making the subscriber the source of truth for it is consistent with how all other FIX MD subscription parameters work. |

## 10. Performance targets

F-038 inherits the F-026 performance floor and must not regress it. Targets are stated relative to that floor.

| SLI | Target (prod) | Source |
|-----|---------------|--------|
| `BookChanged` matching-emit → first-session writer-enqueue p99 | ≤ F-026 baseline (~5–10 ms p50 / ~14 ms p99 per F-037's `design.md §10` reference) | MIG-2 byte-or-behaviourally-identical parity requires no regression. |
| Per-event body-encode cost per plugin (matching dispatch thread) | < 5 µs at 10-level snapshot depth on dev hardware | Matches F-037 PLG-5 / F-006 Rule D-06 encode-cost budget; preserves allocation-free hot path. |
| Per-(session, event) framing cost (writer thread) | < 5 µs on dev hardware | F-026 baseline; writer-thread allocation is acceptable. |
| Subscribe-time first snapshot delivery (Logon → first 35=W bytes) | ≤ F-026 baseline | No change to the subscribe-snapshot path other than the body-encoder substitution. |
| Plugin error metric publication interval | ≤ 1 s | OBS-1 expects timely counter increments; sliding-window threshold is 1 s (OBS-2 default). |
| Dictionary load + overlay merge cost per plugin (boot) | < 30 s default budget per plugin (DIC-6 configurable) | Boot cost; not on hot path. |
| Maximum subscribers per plugin | `market.md-fix.max-subscribers-per-plugin` (default 200) | Bounds the dispatcher's fan-out iteration on the matching dispatch thread. At 200 subscribers × per-enqueue cost ~30 ns, the dispatcher's per-event fan-out is < 10 µs — within the matching-thread budget. Operators serving more subscribers should partition by SenderCompID across multiple sessions and consider horizontal scale-out (out of scope for v1 per ADR-025). |
| Frame-queue overflow rate (writer thread behind) | `md.fix.plugin.missed-frames.total` rate sustained > 0 → operator alert | Per §4.5.1, an overflow means a session received a `RptSeq` gap and will re-subscribe. Persistent overflow indicates a writer thread is undersized for its session set. |
| Sub-threshold plugin error rate (silent degradation) | `md.fix.plugin.errors.total{formatId=X}` rate ≥ 1 per second sustained ≥ 3 consecutive metrics-scrape intervals → operator alert (AC-24) | A plugin throwing one exception every 2 s never crosses the `MD-PLUGIN-DEGRADED` threshold but silently drops MD events for its bound sessions. The sustained-rate alert catches this failure mode before any individual `MD-PLUGIN-DEGRADED` event would fire. Rule lives in F-010's alert-rules catalogue; F-038 contributes the requirement (Rule OBS-1) and the AC. |
| `MD-PLUGIN-DEGRADED` emission counter | `md.fix.plugin.degraded.total` increments once per qualifying window emission | Operators distinguish "plugin had one bad window six months ago" (counter = 1) from "plugin degrades every hour" (counter growing steadily) — a signal `md.fix.plugin.errors.total` alone cannot provide. |

These targets are verified by a wire-diff IT (AC-4) that re-runs F-026's existing latency IT (`MarketDataLatencyIT`-equivalent) against the plugin path. F-038 adds no new latency-IT; if the body-encode + frame path is byte-identical and behaviourally-identical, the latency profile is identical by construction.

Body-once encoding (§4.4) cuts per-event encode work from O(N subscribers) to O(N plugins). At realistic N (tens of subscribers on a single 4.4 plugin) this is the dominant reduction in matching-thread cost; at low N (1–2 subscribers per plugin), the saving is small but the architecture is still preferable because it keeps allocation off the matching thread.

**Megamorphic dispatch at SPI call sites — accepted trade-off.** F-038 adds new virtual-dispatch points on the matching dispatch thread (`plugin.encodeBody*` invoked via `SafePluginProxy`). At realistic plugin counts (2–4 in-tree plugins in production deployments), the JVM may observe megamorphic dispatch at the proxy's SPI call sites — JIT inlining is constrained relative to the bimorphic / monomorphic dispatch the existing platform NFRs target. At those plugin counts the added cost is at most tens of nanoseconds per call, negligible against the < 5 µs body-encode budget. This is an acknowledged trade-off of the plugin SPI design and not a regression risk. If deployments load more than ~5 distinct plugins simultaneously and matching-thread profiling shows dispatch overhead becoming visible, the implementation can fall back to hand-rolled wrappers per plugin (one direct call site per loaded plugin) — but this is not required for v1.

**Production hardware latency target.** §10's `< 5 µs at 10-level snapshot depth on dev hardware` figure is the dev-workstation reference. Production-hardware targets are derived from F-037's `performance-targets.md` calibration once F-038 reaches Phase 1 implementation — the body-encode work is dominated by FIX field serialisation and is bounded by F-026's existing measurements (~5–8 µs at 10-level depth on dev-A hardware, scaled by ~0.6× on production hardware per F-037's measured production-vs-dev factor). The strangler-fig extraction does not change the work being done; AC-4 wire-diff parity verifies this empirically.

## 11. Open questions

- **`MD-PLUGIN-DEGRADED` admin-event delivery semantics**: the project memory note `project_admin_command_cross_process_gap.md` records that `AdminBroadcastChannel` is the generic cross-process admin pipeline. Confirm at implementation time that admin-event subscribers receive `MD-PLUGIN-DEGRADED` events with the same ordering and durability guarantees as existing admin events; if not, F-038 needs to either accept best-effort delivery or extend the channel.
- **Reference overlay plugin's chosen extension content**: requirements specify a "deliberately-trivial" reference overlay shipping in-tree (FMP-8) but do not pin its content. The implementation phase should pick a single representative extension (e.g., one user-defined tag added to `35=W`) to keep AC-5 verifiable without scope creep.
- **Effective-dictionary materialisation format**: the design names the `DictionaryMerger`'s output as "the effective dictionary" but does not pin whether it is serialised to a temp file, held in memory, or passed by reference to QFJ. The tech-design phase decides based on QFJ's `DataDictionary` API surface.
- **Plugin classloader isolation**: v1's `ServiceLoader` discovery uses the venue's class loader and, since T-0413, one class loader for the whole plugin directory (`market.plugins.directory`, ADR 051), meaning two plugins with conflicting transitive dependencies could collide. v1 accepts this and relies on tightly-controlled in-tree plugins plus operator vetting of third-party plugins. If a v1 deployment surfaces a real collision, a per-plugin classloader is a v1.1 extension — not in scope for this design.

## 12. Phasing

Phasing mirrors the problem-statement proposal and maps to specific acceptance criteria.

### Phase 1 — SPI extraction and F-026 strangler (T-TBD-A)

- Define the FIX MD plugin SPI (§4).
- Implement `MdFixPluginRegistry`, `SafePluginProxy`, `MdFixEventDispatcher`, `DictionaryMerger`, `SessionDialectResolver`.
- Extract F-026's encoder into the in-tree `fix.4.4.standard` plugin (§7).
- Wire F-026's per-session framing, pending-slot coalesce, and writer pool through the SPI's `frameForSession` hook.
- Wire-diff parity test against pre-strangler F-026 output.

**Acceptance**: AC-1, AC-2, AC-3, AC-4, AC-9, AC-12, AC-17, AC-19, AC-20.

### Phase 2 — FIX 4.2 plugin (T-TBD-B)

- Implement `fix.4.2.standard` plugin (full standalone dialect; not an overlay).
- **FIX 4.2 wire constraints** (plugin enforces): outbound `MDUpdateAction` (tag 279) values are restricted to `{0 (New), 1 (Change), 2 (Delete)}`. Values `3 (DeleteThru)` and `4 (DeleteFrom)` are FIX 4.4+ additions and MUST NOT appear in `fix.4.2.standard` output. Outbound `SecurityTradingStatus` (tag 326) values are restricted to FIX 4.2's enumeration (per requirements DIC-4). Plugin SHOULD support `MDUpdateType=1` (incremental) `35=V` subscriptions — the inbound parsing for incremental mode is well-defined in FIX 4.2 (`MDUpdateType` tag 265 is present in FIX 4.2's `MarketDataRequest` definition) and the per-instrument `RptSeq` continuity contract (SUB-6, SUB-7) applies uniformly across plugins regardless of FIX version.
- Validate SUB-6 (cross-plugin `RptSeq` consistency).
- Two-dialect coexistence IT.

**Acceptance**: AC-13, AC-15.

### Phase 3 — FIXT.1.1 / FIX 5.0 plugin + overlay model (T-TBD-C)

- Implement `fixt.1.1.standard` plugin serving FIX 5.0SP2 application messages.
- Implement the reference overlay plugin (`fix.4.4.reference-overlay`) extending `fix.4.4.standard`.
- Boot-time overlay merge, tag-conflict detection, and overlay-conformance test.

**Acceptance**: AC-5, AC-6, AC-7, AC-8, AC-10, AC-11, AC-18.

### Phase 4 — Third-party plugin guide (T-TBD-D)

- `docs/system-design/features/038-fix-market-data-plugins/third-party-plugin-guide.md`: SPI surface, manifest format, dictionary-fragment format, conformance test pattern, packaging requirements.
- Conformance test harness derived from the reference overlay plugin's IT.

**Acceptance**: AC-14, AC-16 (idempotency and post-restart re-subscribe verified once the broader plugin ecosystem exists in test form).

## 13. Related documents

- [Feature 005 — FIX Session](../005-fix-session/_index.md) — session machinery extended with per-session `formatId` mapping.
- [Feature 026 — Incremental Market Data](../026-incremental-market-data/_index.md) — the body-encoder boundary the strangler cuts at; pre-strangler wire bytes are the AC-4 reference.
- [Feature 037 — SBE Market Data Feed](../037-sbe-market-data-feed/_index.md) — the SBE SPI prior art; F-038's FIX MD SPI is the parallel FIX-shaped sibling.
- [T-0104](../../../tech-design/) — `DepthCacheSnapshotProvider` flyweight semantics; reused by F-038 for `RptSeq` sourcing.
- [Substrate refactor — analysis](substrate-refactor-analysis.md) — T-0109 sub-scope A architectural analysis (2026-05-20). Identifies the mismatch between §7's "body-encoder-only cut" and F-026's actual substrate architecture; four resolution options; user picked Option B (FIX-bytes-with-splice-marker).
- [Substrate refactor — design](substrate-refactor-design.md) — T-0109 sub-scope B design (2026-05-20). Resolves the six open questions from the analysis (plugin SPI extension, `PreEncodedRawBodyMessage`, snapshot path treatment, coalesce-slot integration, `SnapshotEncoder` retirement, test strategy); supersedes §7 implementation guidance where they conflict. Includes a sub-scope H scope revision (relay-channel encoders cannot be deleted in T-0109).
- ADRs filed alongside this design (problem-statement deliverables D1, D5, D6 resolved):
  - [ADR 029 — FIX MD plugin SPI is translation-only](../../system/decisions/029-fix-md-plugin-translation-only-scope.md) (D1).
  - [ADR 030 — Two parallel MD plugin SPIs (SBE and FIX)](../../system/decisions/030-parallel-md-spis.md) (D5).
  - [ADR 031 — F-026 → F-038 strangler-fig migration via body-encoder seam](../../system/decisions/031-fix-md-strangler-fig.md) (D6).

## Change Log

### 2026-05-18 — Tier 1 design-pass after /design-review (T1-1 … T1-7)

Following the 2026-05-18 multi-reviewer design review (synthesis report at `docs/reviews/2026-05-18-synthesis.md`), this design-pass resolved the seven Tier 1 findings the review surfaced. Tactical sub-choices noted inline below; mark any item for further iteration if a different tactical default is preferred.

| Tier 1 item | What changed | Tactical defaults chosen |
|-------------|--------------|--------------------------|
| **T1-1** Body-encode buffer ownership | Added §4.4.1 with the full lifecycle protocol: one dispatcher-held pre-allocated direct buffer per loaded plugin, passed by reference, plugin re-wraps in place, no per-call heap allocation (no `Iterator`, `String`, boxed primitive, or new encoder instance). Specified sizing default (8 KB matching F-037) and overflow semantics (return overflow sentinel; treat as plugin exception). | 8 KB default buffer size (matches F-037); overflow treated as plugin exception (no buffer resize). |
| **T1-2** `SubscriptionRegistry` concurrency | Added §5.2.1 specifying copy-on-write under a volatile reference: lock-free allocation-free read on matching dispatch thread via flyweight cursor over packed subscriber array; write path serialises subscribes via single-writer guard. Added field-level ownership table — `MDReqID` + base metadata on the platform record; coalesce slot + dialect-extension state in plugin-local extension keyed by `(session, instrumentId, plugin)`. | Copy-on-write (vs. lock-free LongHashMap with single-writer protocol or RCU). Reason: subscribe rate is orders of magnitude below event rate; CoW is simplest read-path-allocation-free model. |
| **T1-3** Module assignments + fictitious class names | Added Module column to §5.1 table: `MdFixPluginRegistry`, `SafePluginProxy`, `MdFixEventDispatcher`, `DictionaryMerger` → `market-marketdata`; `SessionDialectResolver` → `market-session`. Replaced `MdMessageEncoder` references with `DeltaEncoder.encode` / `SnapshotEncoder.encode` (the real F-026 classes) throughout §7. Replaced `MarketDataExecutorService` with `IoThread` pool / `IoDispatcher`. | Module assignments per architecture review recommendation; class-name fixes per consistency review. |
| **T1-4** Threading model + writer queue + max subscribers | Added §4.5.1 specifying the matching-thread → writer-thread hand-off uses bounded SPSC queues, 1024-slot default capacity, drop-frame-on-overflow with `md.fix.plugin.missed-frames.total` counter and rate-limited WARN, matching dispatch thread never blocks. Added §10 rows: max subscribers per plugin = 200 default (configurable); frame-queue overflow alert rule. | SPSC bounded queue (vs. MPSC); 1024-slot capacity default; 200 default max subscribers (per latency-review recommendation). Architecture §4 threading-model table and §3.14 shutdown drain update is left as a follow-up task (system-design `update architecture` rather than a feature-design edit). |
| **T1-5** Three ADRs filed | Created ADR 029 (FIX MD plugin SPI is translation-only), ADR 030 (Two parallel MD plugin SPIs), ADR 031 (F-026 → F-038 strangler-fig migration). Updated §13 to link them. | ADR numbering 029/030/031 — next free numbers after ADR-028. |
| **T1-6** HA standby plugin registry initialisation | Added §4.2.1 specifying the standby market-data process executes the full §8.5 boot sequence (ServiceLoader, identity validation, dictionary merge, safe-proxy wrap, dialect-config validation, plugin `start`) at process startup, not on lease acquisition. Operational note: all venue processes must load identical plugin jars. | "Boot at process startup" pattern matches F-013's existing standby warm-cache pattern. |
| **T1-7** Coalesce path routes through plugin SPI | Updated §7.2 "untouched" row for the coalesce machinery to explicitly state that coalesce-triggered `35=W` re-encode now goes through `plugin.encodeSnapshotFullRefreshBody` via `SafePluginProxy`, and that the coalesce slot lives in the plugin-local extension state keyed `(session, instrumentId, plugin)`. Added a back-pressure parity-test recommendation to §7.3 to catch CR-2 (silent overlay-tag loss under back-pressure). | Plugin-scoped coalesce slot per the marketdata-review recommendation. |

**Drive-by fixes** absorbed into this pass to close pure-documentation findings from the consistency review:

- §3 and §10 attribution corrected: "F-026 D-06" → "F-006 Rule D-06" (Rule D-06 is defined in Feature 006).
- §5.2 source attribution corrected: `DepthCacheSnapshotProvider` source `F-006 / T-0104` → `F-037 / T-0104` (T-0104 was filed under F-037).
- §10 latency citation: "per F-037's `_index.md`" → "per F-037's `design.md §10`" (the p99 figure lives in design.md, not the index).
- §5.2 reused-component note for the coalesce machinery updated from "Untouched" to "Body-encode rewired through plugin SPI; other machinery untouched" so it's consistent with the §7.2 revision.
- Metric name `md.fix.plugin.errors{...}` → `md.fix.plugin.errors.total{...}` (matches F-010's `.total` convention; partially addresses T2-18 observability-review finding).

**Tier 2 and Tier 3 items intentionally deferred.** The synthesis catalogues 22 Tier 2 and 22 Tier 3 items; this pass resolves only the 7 Tier 1 items + the 5 drive-by documentation fixes above. The other items remain in the synthesis report at `docs/reviews/2026-05-18-synthesis.md` for future passes. Notable items still open:

- T2-17 / T2-18: `MD-PLUGIN-DEGRADED` event payload, re-fire policy, and missing observability metrics (counter for degraded-emissions, per-session subscription gauge, sustained-error alert). Material for day-1 operability; recommend addressing before Phase 1 implementation closes.
- T2-1: `start()` / `stop()` exception semantics (error-handling table additions).
- T2-4: canonical `MdRejectReason` enum definition.
- T2-9 / T2-10 / T2-11: FIX 4.2 `MDUpdateAction` restriction, FIXT.1.1 `DefaultApplVerID` wire value, `SessionRejectReason=18` use — Phase 2/3 prerequisites.
- T2-22: explicit HA-replication-of-plugin-local-state note in §9 (`venue restart while subscriptions are active` row).
- Tier 3: documentation cleanup (broken cross-feature paths in §Dependencies, missing entries in features `_index.md`, FMP-5 event-name rename, etc.) — bundle into a single doc-pass after Tier 2.

**Compound risks status** (per synthesis):

- **CR-1** (allocation-free guarantee undermined by 3 gaps) — partially addressed: T1-1 (buffer ownership) and T1-2 (registry concurrency) are resolved; T2-21 (sliding-window counter implementation) and T2-2 (`parseDialectMdReqExtensions` contract) remain open.
- **CR-2** (coalesce path silent overlay-tag loss) — addressed by T1-2 (plugin-scoped slot) + T1-7 (coalesce routes through plugin SPI) + §7.3 back-pressure parity-test recommendation.
- **CR-3** (subscribe-time ordering / `35=X` before initial `35=W`) — partially addressed: T1-2's `PENDING_SNAPSHOT`-shaped concurrency is the foundation, but the explicit subscription-state-machine and snapshot-thread-affinity note (T2-5) remains open.
- **CR-4** (operationally insufficient `MD-PLUGIN-DEGRADED` alerting) — addressed in the 2026-05-18 observability sub-pass (see next entry).

### 2026-05-18 — CR-4 observability sub-pass (T2-17, T2-18, T2-19, T2-20)

Addresses the synthesis's CR-4 compound risk and the four Tier 2 items that drove it. Changes land in both `requirements.md` (Rules + ACs + Configuration + Edge Cases) and `design.md` (§8.4 diagram, §9 error-handling table, §10 performance/alert targets).

| Synthesis item | Rule / surface changed | Summary |
|----------------|------------------------|---------|
| **T2-17** Event payload, re-fire policy, threshold rationale | OBS-2 rewritten | Codified "exactly once per qualifying window" in normative rule text. Added suppress-until-recovered re-fire policy: after firing, the event is suppressed until the plugin records at least one successful callback; the next qualifying window re-fires. Extended payload from `(formatId, schemaVersion, errorCount)` to include `lastExceptionType`, `lastExceptionMessage`, `lastEventType`, optional `lastInstrumentId`, and `timestamp` (F-021 AD-14 parity). Added threshold-default rationale to OBS-2 + Configuration table. |
| **T2-18** Metric naming, missing metrics, F-010 namespace | OBS-1 rewritten; new `md.fix.plugin.degraded.total` and `md.fix.plugin.missed-frames.total` counters; namespace note | OBS-1 now publishes three counters: `md.fix.plugin.errors.total` (per exception), `md.fix.plugin.degraded.total` (per emission), `md.fix.plugin.missed-frames.total` (per frame-queue drop). `.total` suffix matches F-010 convention. Documented `md.fix.*` as the approved namespace and the bounded `(formatId, schemaVersion)` tag cardinality (≤ 20). |
| **T2-18** Missing subscription gauge | New OBS-6 | Added `md.fix.subscriptions.active{formatId=X}` gauge. Pinned the `sessionId = SenderCompID` cardinality constraint inherited from F-010 Rule O-06 for any future per-session variant. |
| **T2-18** Loaded-plugins dictionary-load timing | OBS-4 rewritten | `loadDurationMs` is now a required field on the plugin-load INFO log line, sourced from `dictionarySource()` → `start()` wall-clock. Diagnoses near-`DIC-6`-timeout merges and slow-boot plugins post-deployment. |
| **T2-19** Per-session dialect query surface | New OBS-7 | `md.fix.sessions` actuator endpoint lists every active session with `(sessionId, formatId, schemaVersion, activeSubscriptions)`. Closes the operator's "which plugin is SenderCompID=X bound to?" gap; mirrors F-021 Rule AD-18 (per-session detail). |
| **T2-18 / new AC** Sustained-error alert | New AC-24 + design §10 row | Sustained `md.fix.plugin.errors.total{formatId=X}` rate ≥ 1/s for ≥ 3 scrape intervals → operator alert. Catches silent degradation (sub-threshold rates that never trip `MD-PLUGIN-DEGRADED`). Rule lives in F-010's alert-rules catalogue; F-038 specifies the requirement. |
| **T2-20** `frameForSession` error log fields | New row in §9 error-handling table + new AC-25 | Explicit ERROR log fields for writer-thread plugin throws: `formatId`, `schemaVersion`, `sessionId`, exception class, exception message. The split body-encode (matching thread, knows `instrumentId`) vs. frame (writer thread, knows `sessionId`) is now documented as two separate error rows in §9. |

**New ACs**: AC-19 extended (full payload + exactly-once); AC-20 extended (both counter names); AC-21 (re-fire policy verified); AC-22 (actuator `loadDurationMs` + `md.fix.sessions` endpoints); AC-23 (subscription gauge updates within one scrape); AC-24 (sustained sub-threshold alert); AC-25 (`frameForSession` exception log fields). Total ACs: 20 → 25.

**Design surface updates**: §8.4 sequence diagram updated with new metric names and full event payload; §9 error-handling table now distinguishes body-encode (matching thread) and frame (writer thread) error rows with their respective log-field sets; §10 performance-targets table adds two new operator-alert rows (sub-threshold rate + `MD-PLUGIN-DEGRADED` emission counter).

**Edge cases added** to requirements:

- Sub-threshold silent-degradation case (now explicitly catches with AC-24 alert rule).
- `frameForSession` exception case (now explicitly distinguishes writer-thread log context from matching-thread context).

**Status against CR-4**: fully addressed. The previously-blind failure modes (silent degradation, alert flooding, missing operator query surface, missing emission counter, opaque frame-thread errors) are now either alerted on, codified in normative rules, or have explicit observability ACs.

**Still open from Tier 2** (per the synthesis): T2-1 (lifecycle exception semantics), T2-2 (`parseDialectMdReqExtensions` contract), T2-3 (zero-length body contract), T2-4 (`MdRejectReason` enum), T2-6 / T2-7 (RptSeq + halt event SPI dispatch), T2-8 (overlay encode delegation), T2-9–T2-12 (FIX 4.2 / FIXT.1.1 version constraints), T2-13–T2-16 (config / migration polish), T2-22 (HA replication note). And the Tier 3 documentation cleanup remains a separate doc-pass.

### 2026-05-18 — CR-1 / CR-3 closing pass (T2-5, T2-21)

Closes the two compound risks that the Tier 1 and CR-4 passes left partially addressed.

| Synthesis item | Rule / surface changed | Summary |
|----------------|------------------------|---------|
| **T2-5** Subscribe-time snapshot ordering (closes CR-3) | New rule SUB-7; new edge cases; new AC-26; new design §4.4.2; §8.3 sequence diagram rewritten; §5.2.1 ownership table gains `state` field row; §5.2 `DepthCacheSnapshotProvider` row clarified | Specified the synthetic-event enqueue mechanism: subscribe enqueues an `InitialSnapshotRequest(sessionId, instrumentId)` onto the per-instrument matching dispatch queue and returns immediately on the session thread; the dispatcher processes the synthetic event on the matching dispatch thread using the dispatcher-owned `DepthCacheSnapshotProvider` (the only thread that calls into the provider for F-038, per T-0104's flyweight-not-shared contract); the subscription record carries a volatile `state` field with values `{PENDING_SNAPSHOT, ACTIVE}` registered in `PENDING_SNAPSHOT` at subscribe; the dispatcher's incremental fan-out skips `PENDING_SNAPSHOT` sessions; the writer thread transitions the record to `ACTIVE` after the framing write of the initial `35=W` completes. This guarantees byte-on-wire ordering: no `35=X` precedes the initial `35=W` for a new subscription, regardless of concurrent matching-layer events on the same instrument. AC-26 verifies the guarantee with a high-rate `BookDelta`-stream subscribe scenario. |
| **T2-21** `SafePluginProxy` hot-path allocation discipline + off-path admin-event emission (closes CR-1) | New design §5.1.1; §5.1 `SafePluginProxy` row cross-references it | Specified the proxy's hot-path implementation contract: fixed-size ring buffer of primitive `long` timestamps for the sliding-window failure counter (allocated at boot, sized to `consecutive-failures`); no `Duration` objects, no `ArrayDeque<Long>`, no boxing, no iterator allocation. On exception, the proxy enqueues an `AdminEvent` record (drawn from a per-proxy pre-allocated pool) into a bounded SPMC queue dedicated to admin-event emission; a dedicated low-priority thread drains the queue and performs the actual `AdminBroadcastChannel.publish()` off the matching dispatch path. The matching-thread exception-path cost is bounded: ring-write + counter-increment + SPMC-offer + (rare) pool-acquire + record-populate. All allocation-free; matching dispatch thread is never blocked by admin-pipeline back-pressure or Chronicle-mmap-cold-page faults. |

**New ACs (1)**: AC-26 (subscribe-mid-stream initial-snapshot ordering). Total ACs: 25 → 26.

**Status against compound risks**: with this pass, **CR-1, CR-2, CR-3, and CR-4 are all fully addressed** in the system design. The remaining Tier 2 items are scope/cleanup details rather than risk-closing changes (lifecycle exception semantics, version-specific FIX wire constraints, overlay encode delegation, migration polish, HA replication note).

**Still open from Tier 2** (closed in the final-sweep entry below).

### 2026-05-18 — Final Tier 2 sweep (T2-1, T2-2, T2-3, T2-4, T2-6, T2-7, T2-8, T2-9, T2-10, T2-11, T2-12, T2-13, T2-14, T2-15, T2-16, T2-22)

Closes every remaining Tier 2 item from the 2026-05-18 synthesis. All synthesis findings (Tier 1 + CR-4 + CR-3/CR-1 closures + this sweep) are now resolved. Only Tier 3 documentation cleanup (broken cross-feature paths, `_index.md` gaps, FMP-5 event-name rename, etc.) remains as a separate doc-pass.

| Item | Surface changed | Summary |
|------|-----------------|---------|
| **T2-1** Lifecycle exception semantics | design §9 (two new rows) | `start()` exception → boot fails ERROR-logged with formatId + exception class/message; `stop()` on previously-started plugins is best-effort. `stop()` exception → log ERROR; continue stopping remaining plugins (sequential `(formatId, schemaVersion)` order); do NOT raise `MD-PLUGIN-DEGRADED` at shutdown. |
| **T2-2** `parseDialectMdReqExtensions` thread / allocation / immutability contract | design §4.6 rewritten | Hook is **always** invoked on a session-owned thread (never the matching dispatch thread); may allocate freely. Returned dialect-state record is **immutable once stored** in the registry; the registry replaces the entire record atomically on re-subscribe; `encodeBody` reads it without locking. Hook IS re-invoked on duplicate subscribe (lets subscribers update dialect-extension fields by re-issuing `35=V`). Exception → empty dialect state + counter increment. |
| **T2-3** Zero-length body contract | design §4.5 | Dispatcher MUST NOT call `frameForSession` when body-encode produced zero bytes (plugin exception case). Plugins MAY assume `frameForSession` is never called with zero-length input and MUST NOT defensive-check. Coalesce slot left in prior state; next successful encode coalesces normally; subscriber recovers via `RptSeq` gap. |
| **T2-4** Canonical `MdRejectReason` enum | requirements new Rule SUB-8 + new AC-27 | Defined enum: `UNKNOWN_SYMBOL`, `UNAUTHORIZED`, `SUBSCRIPTION_LIMIT_EXCEEDED`, `DUPLICATE_MDREQID`, `FEATURE_NOT_ENABLED`. Documented FIX 4.4 `MDReqRejReason` (tag 281) + `Text` (tag 58) translation for each. Plugins MAY translate to dialect-specific codes. Enum lives in platform layer; expansion is platform-coordinated. |
| **T2-6** `RptSeq` as event argument | design §4.4 (new paragraph after the SPI table) | Dispatcher passes `RptSeq` as a field on the event argument to every body-encode method. `BookDelta` carries its own seqnum (set at emission); `BookChanged` carries `DepthCacheEntry.lastSequenceNumber()` read post-apply. Plugins NEVER side-channel-read `DepthCacheEntry` for the seqnum — eliminates the race in which two plugins could observe different `RptSeq` values across the T-0104 seq-lock retry. |
| **T2-7** Halt / EOD broadcast SPI dispatch | design §4.4 (new paragraph) | Halt / EOD invokes **both** `encodeSecurityStatusBody` (`35=f` with `SecurityTradingStatus` tag 326) and `encodeSnapshotFullRefreshBody` (frozen-book snapshot) in the same dispatch cycle. Both calls receive the same event argument with `haltReason` / `securityTradingStatus` fields. `35=f` is emitted first, then the snapshot. FIX 4.2 `encodeSystemEventBody` uses `35=h TradingSessionStatus` with `TradSesStatus` (tag 340). |
| **T2-8** Overlay → base encoder delegation | design §6.5 (new sub-section) | Overlay plugin holds a reference to the base plugin's encoder (resolved via `extendsBase` at boot, injected at `start()`). Overlay's `encodeBody*` calls the base's encoder first (writes base bytes to the shared §4.4.1 buffer), then appends overlay tags. Procedural overlay hooks, buffer-rewrite patterns, and shared-encoder-state patterns are forbidden in v1. Phase 3 reference overlay demonstrates the pattern. |
| **T2-9** FIX 4.2 wire constraints | design §12 Phase 2 description | `fix.4.2.standard` outbound `MDUpdateAction` restricted to `{0, 1, 2}` (values 3/4 are FIX 4.4+). `SecurityTradingStatus` restricted to FIX 4.2 enumeration (also added to Rule DIC-4 requirements). `MDUpdateType=1` (incremental) `35=V` subscriptions supported. |
| **T2-10** `applVerId` wire enumeration values | requirements Rule DIA-5 rewritten | Plugin's `applVerId` field is the **wire enumeration value** from FIX `ApplVerID` (tag 1128), NOT the human-readable label. `fixt.1.1.standard` serving FIX 5.0 SP2 declares `applVerId="9"`. Added table mapping versions to wire values. Logon `DefaultApplVerID` is byte-equal-compared against this. |
| **T2-11** `SessionRejectReason=18` + `SecurityTradingStatus` version constraints | requirements Rule DIC-4 extended | `SessionRejectReason=18` (FIXT.1.1-only) MUST be used by `fixt.1.1.standard` for unsupported per-message `ApplVerID` violations. FIX 4.2 plugin restricted to FIX 4.2's `SecurityTradingStatus` enumeration. |
| **T2-12** Trade-print + Logon-reject wire path | design §4.4 SPI table + design §8 (new paragraph after §8.2 caption) | Tightened trade-print row: all in-scope plugins (4.2 / 4.4 / FIXT.1.1) MUST use `35=X` with `MDEntryType=2` — removed "e.g." qualifier. Documented uniform Logon-reject wire path: ALL DIA-* failures use `Logout (35=5)` with `Text` (tag 58) carrying the reason token (`INVALID_DIALECT_CONFIG`, `DIALECT_NOT_LOADED`, `BEGINSTRING_MISMATCH`, `APPLVERID_MISMATCH`), not `Reject (35=3)`. |
| **T2-13** MIG-4 BeginString constraint in rule text | requirements Rule MIG-4 rewritten | "ONLY when an explicit migration-compat config flag is enabled" → "ONLY when BOTH (a) `f026-compat-default=true` AND (b) the session's incoming `BeginString = FIX.4.4`". Other BeginStrings are DIA-2 rejects regardless of the compat flag. |
| **T2-14** Pre-strangler retention preconditions | requirements new Rule MIG-5 + new AC-28 | F-026's pre-strangler `DeltaEncoder` / `SnapshotEncoder` MUST NOT be removed from the build until: (a) `f026-compat-default=false` in production, (b) every 4.4 SenderCompID has an explicit mapping, (c) AC-4 parity tests are green. AC-28 verifies rollback viability: with pre-strangler classes still in the build, induce parity drift, flip compat flag false, confirm sessions Logon-reject rather than silently degrade. |
| **T2-15** Disabled-plugin × overlay interaction | requirements new edge case | `market.md-fix.plugins.<formatId>.enabled=false` is observationally equivalent to the plugin not being loaded. EXT-2 / DIA-3 / DIA-7 all treat a config-disabled plugin as absent — disabling a base plugin with a loaded overlay fails boot deterministically. |
| **T2-16** F-005 config integration validation ordering | requirements Rule DIA-1 extended | `SessionDialectResolver` validation (DIA-3, DIA-7) runs AFTER F-005's session structural validation AND AFTER the F-038 plugin registry is fully populated. Documented that `market.md-fix.dialects.*` is a distinct top-level namespace under `market.md-fix.*` (validated independently of F-005's session config), and flagged cross-feature follow-ups (F-005 requirements cross-reference, architecture §5 schema update) as out-of-scope for this design but tracked. |
| **T2-22** HA replication note | design §9 (existing venue-restart row extended) | Explicit statement that plugin-local extension state (SUB-2) is lost on restart and MUST be rebuilt via re-subscription. Subscribers MUST re-include any dialect-specific MDReqGrp tags on the post-restart `35=V`. Cross-reference to F-014 (Session-Layer Recovery) for the deferred HA replication concern; F-038 v1 out-of-scope flag retained. |

**New rules in requirements.md**: SUB-8 (`MdRejectReason` enum), MIG-5 (pre-strangler retention). Existing rules extended: DIA-1, DIA-5, DIC-4, MIG-4.

**New ACs**: AC-27 (`MdRejectReason` translation), AC-28 (rollback-viability). Total ACs: 26 → 28.

**New design sections**: §6.5 (overlay → base encoder delegation). Existing sections extended: §4.4 (`RptSeq` event arg + halt/EOD + trade-print tightening), §4.5 (zero-length body contract), §4.6 (`parseDialectMdReqExtensions` rewrite), §8 (Logon-reject wire path note), §9 (two new error rows + venue-restart row extension), §12 Phase 2 (FIX 4.2 wire constraints).

**Cross-feature follow-ups (NOT done in this pass; tracked for future passes):**

- **F-005 requirements.md** needs a cross-reference note under `### Configuration` pointing to F-038 DIA-1 for the `market.md-fix.dialects.*` dialect-mapping namespace.
- **`docs/system-design/system/architecture.md` §5** needs the nine `market.md-fix.*` configuration keys integrated into the config schema catalogue.
- **`docs/system-design/system/architecture.md` §4** needs threading-model and §3.14 shutdown-drain updates from Tier 1's T1-4 (not landed in the Tier 1 pass either — feature-design pass intentionally left architecture edits for `/system-design update architecture`).
- **F-013 (Market-Data Failover)** needs a forward-reference note in MDA-05 that F-038 plugin-local extension state is rebuilt-on-reconnect (not replicated) under SUB-3.
- **F-037 requirements.md** needs a "see F-038 MIG-1" note in Rule CO-1 — F-038's strangler-fig supersedes CO-1's "FIX MD is unchanged by F-037" premise.

**Remaining work — Tier 3 documentation cleanup** (single doc-pass, no design changes):

- Update F-038 requirements.md `### Dependencies` table: fix broken `../014-session-layer-recovery/` path → `../014-session-ha/` and `015-config-service` reference (Feature 015 is `015-audit-ha`; Config Service is F-031).
- Add F-035, F-036, F-037, F-038 to `docs/system-design/features/_index.md`.
- Create `docs/system-design/features/038-fix-market-data-plugins/_index.md` when the feature transitions to "planned for implementation."
- Rename FMP-5's "SecurityStatus" event reference to "SecurityStateEvent" (matches design.md taxonomy).

These are catalogued in the synthesis report (`docs/reviews/2026-05-18-synthesis.md`) Tier 3 table and can be batched in a single edit pass.

**Final status against compound risks**: ✅ CR-1, ✅ CR-2, ✅ CR-3, ✅ CR-4 — all addressed. The system design for F-038 is structurally complete. Ready for `/tech-design feature 038`.

### 2026-05-18 — Final Tier 3 doc-pass

Closes every remaining documentation item from the 2026-05-18 synthesis Tier 3 table plus the cross-feature follow-ups tracked across prior passes. No design changes — only documentation cleanups, cross-references, and minor polish. After this pass the F-038 system-design layer is fully internally consistent and cross-referenced into peer features.

**Inside F-038 itself:**

- **§5.1.1 SPMC → MPSC wording**: corrected the admin-event queue terminology to MPSC (`ManyToOneConcurrentArrayQueue` — many producers, one consumer). The "SPMC" label was a known doc-bug; the F-038 feature tech-design self-corrected and `concurrency.md` canonicalized as MPSC; the system-design now matches.
- **§6.2 merge complexity**: added O(|base| + |overlay|) complexity note for the dictionary merge using primitive-keyed maps. Not a hot-path concern but stops the nested-loop misreading.
- **§7.2 untouched-table**: added a row confirming F-026 Rule IMD-12 relay `DELTA` frame protocol (frame type `0x05`) is also untouched by F-038. The dispatcher does not participate in relay-frame emission.
- **§7.4 Rollback**: expanded with the explicit five-step config-change sequence for a partially-migrated deployment (full-subsystem disable → per-plugin disable → per-mapping removal → full pre-strangler revert).
- **§8.6 Unsubscribe and session disconnect (new)**: brief flow description for explicit `SubscriptionRequestType=2` unsubscribe + session disconnect/Logout cleanup. Both paths are platform-side (CoW snapshot rebuild on session-owned thread); no plugin hook is invoked.
- **§10 megamorphic-dispatch trade-off**: explicit acknowledgement that F-038 adds new virtual-dispatch points on the matching dispatch thread; at realistic plugin counts the cost is negligible against the body-encode budget; documented fallback if profiling later shows visible overhead.
- **§10 production hardware latency target**: added a paragraph relating the dev-hardware figure to production-hardware expectations, citing F-037's measured production-vs-dev factor.

**Inside F-038 requirements.md:**

- **§Dependencies broken paths fixed**: `../014-session-layer-recovery/_index.md` → `../014-session-ha/_index.md`; the `015-config-service` reference is replaced with a plain-text note that the Config Service is Feature 031 with tech-design at `docs/tech-design/features/031-config-service.md` and no system-design folder yet.
- **FMP-5 event name fixed**: `SecurityStatus` → `SecurityStateEvent` (consistent with the matching-layer event taxonomy used throughout design.md and the tech-design).
- **Compat-flag retirement annotation** on `market.md-fix.migration.f026-compat-default`: explicit removal trigger added so operators know when the flag becomes dead config and can be removed from production deployment configuration entirely.
- **Plugin-private config delivery mechanism** on `market.md-fix.plugins.<formatId>.config.*`: forward-reference to FMP-8 / Phase 4 third-party plugin authoring guide for the concrete delivery mechanism (Map vs. typed record vs. binding).

**Cross-feature one-liners landed in peer feature docs:**

- **F-005 (FIX Session)** `requirements.md §Configuration` — added a cross-reference note pointing to F-038 DIA-1 for the `market.md-fix.dialects.*` namespace; documented the validation ordering (F-005 first, F-038 plugin registry, then F-038 `SessionDialectResolver`).
- **F-013 (Market Data HA)** `requirements.md` MDA-05 — added a forward-reference note that F-038's plugin-local extension state (SUB-2) is rebuilt-on-reconnect after failover (subscribers re-include MDReqGrp tags on the post-failover `35=V`), consistent with MDA-05's broader principle that subscription state is regenerated by the subscriber.
- **F-037 (SBE Market Data Feed)** `requirements.md` Rule CO-1 — added a supersession note that F-038 Rule MIG-1 supersedes CO-1's "FIX MD unchanged" wording for the body-encoder seam; F-026's framing/IoThread/MDReqID/coalesce/entitlement all remain untouched per F-038 §7.2.

**Outside the F-038 folder:**

- **`docs/system-design/features/_index.md`** — added rows for Features 030, 032, 035, 036, 037, 038 (all had design docs on disk but were missing from the index).
- **`docs/system-design/features/038-fix-market-data-plugins/_index.md` (new)** — created the standard feature `_index.md` summarising the feature, linking to `_problem-statement.md` / `requirements.md` / `design.md` / ADRs 029-031 / tech-design, listing the iterative passes (Tier 1 → CR-4 → CR-1/CR-3 → Tier 2 → Tier 3), and capturing phasing (1-4) and cross-cutting impact.
- **Architecture cross-references already landed** (recorded here for completeness):
  - `architecture.md` §4 threading model — F-038 dispatcher annotation on T6 (md-consumer); T19 (`md-fix-admin-writer`); T20 (md-io-thread pool surfaced explicitly).
  - `architecture.md` §3.14 shutdown drain order — IO Writers drain step (7a) and admin-writer drain step (8a).
  - `architecture.md` §5.3a — new sub-section listing all 13 `market.md-fix.*` configuration keys with cross-references.
  - `concurrency.md` Change Log entry — F-038 contributions to §1 / §3.1 / §4.9-10 / §5.4 / §6.1 / §10.8-10.10.

**What still remains** (not in scope for this Tier 3 pass; tracked as separate work):

- The F-038 system-design layer is fully consistent. No outstanding internal doc-bugs.
- Phase 1 implementation work (the strangler-fig extraction of F-026's `DeltaEncoder` and `SnapshotEncoder` into the `fix.4.4.standard` plugin per ADR 031) is the natural next step; the tech-design at `docs/tech-design/features/038-fix-market-data-plugins.md` is complete and ready.
- A BOARD.md task can be opened to schedule Phase 1 implementation; the AC-4 wire-diff parity test against the current F-026 baseline is the primary gate.

### 2026-10-07 — T-0215 stock FIX 4.4 decoder conformance

- §4.4: trade-print layout (`MDUpdateAction`, trade id in `MDEntryID`, no `RptSeq`), the second trigger for `encodeSecurityStatusBody`, and the new "Status on join" paragraph.
- §7.3: the wire-diff parity test is retired in favour of stock-decoder conformance.
- requirements: Rule MIG-2 marked superseded for the body layout, Rule MIG-2a and AC-4a added.
- Layouts are specified in `api-contracts.md` ("Market Data Message Layouts"). ADR-031 and ADR-035 carry the matching amendments.

### 2026-10-07 — T-0216 delivery contract

- §4.4: "Delivery contract" paragraph. The fan-out honours the subscriber's `MDUpdateType` and `MDEntryType` list; the contract lives in `api-contracts.md`.
- The pre-emptive DELTA→SNAPSHOT upgrade of `substrate-refactor-design.md` §5 is superseded by resync-after-drop (see the note added there).
- requirements: Rules DLV-1 to DLV-4 and AC-DLV-1 to AC-DLV-4.
