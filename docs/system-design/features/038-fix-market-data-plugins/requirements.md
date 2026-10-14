# Feature 038 — FIX Market Data Plugins: Requirements

> See [design.md](design.md) for design decisions and approach.
> See [`_problem-statement.md`](_problem-statement.md) for the motivating context that seeded this feature.

---

This feature delivers a plugin architecture for FIX market-data wire formats. Each `(FIX version, dialect)` pair — standard FIX 4.2, standard FIX 4.4, FIXT.1.1 / FIX 5.0 SP2, and per-counterparty extensions — is expressed as a plugin loaded at venue boot via `ServiceLoader`. Plugins are addressed by a dotted `formatId` (e.g., `fix.4.4.standard`, `fix.4.4.acme-2025`), composed via an **overlay-on-base** model in which a dialect extension declares the base plugin it extends and supplies only the additional / overridden fields. The reference FIX 4.4 plugin is the strangler-fig replacement for `MarketDataFIXAcceptor` (Feature 026) and must produce byte-identical or behaviourally-identical output for existing 4.4 subscribers. The session machinery from Feature 005 is shared — plugins own message construction and per-message dictionary validation only.

## Rules

Rules are grouped by responsibility area. Each rule prescribes one observable behaviour and is referenced by acceptance criteria below.

### FIX Module Plugin SPI (FMP)

#### Rule FMP-1 — Single SPI for all FIX MD formats

Every FIX market-data wire format the venue emits — including the in-tree reference FIX 4.4 plugin — MUST implement the same FIX-MD plugin SPI. There is no privileged "built-in" FIX MD code path that bypasses the SPI. This mirrors F-037 Rule PLG-1 for the FIX context and guarantees the SPI surface is exercised by the venue's own use, not just by third parties.

#### Rule FMP-2 — Plugin discovery via Java `ServiceLoader`

FIX MD plugins MUST be discovered at venue boot via Java `ServiceLoader`. The in-tree reference plugins (FIX 4.4 standard, and subsequent in-tree dialects) also register via `ServiceLoader`; their META-INF descriptors ship in their respective jars. This mirrors F-037 Rule PLG-2.

#### Rule FMP-3 — Plugins declare immutable identity

Each FIX MD plugin MUST declare an immutable `(formatId, schemaVersion)` pair at registration time. `formatId` is a single dotted string (e.g., `fix.4.4.standard`, `fix.4.4.acme-2025`, `fix.4.2.standard`, `fixt.1.1.standard`); `schemaVersion` is a positive integer. `(formatId, schemaVersion)` pairs MUST be unique across all loaded plugins at boot. Duplicate identity pairs MUST cause boot to fail with a clear error naming both offending jars. This mirrors F-037 Rule PLG-3.

#### Rule FMP-4 — Plugins are session-bound, not channel-owning

A FIX MD plugin MUST NOT own its own listening port, FIX `Acceptor`, or session state. Each FIX session is bound to exactly one plugin (its resolved dialect) at session establishment; the plugin's role is to translate matching-layer events into wire bytes for that session. Session machinery (logon, heartbeat, gap-fill, persistence, sequence numbers) is owned by Feature 005 and is shared across all plugins. This is the FIX analogue of, and a deliberate divergence from, F-037 Rule PLG-4 — multicast plugins own channels; FIX plugins do not.

#### Rule FMP-5 — Plugins do not block the matching thread

FIX MD plugin callbacks dispatched on the matching thread (the inbound `BookChanged` / `BookDelta` / `Trade` / `SecurityStateEvent` / `SystemEvent` notifications) MUST be allocation-free and MUST NOT perform blocking I/O. Per-session encoding (which inherently allocates the encoder state needed to stamp per-session headers) MUST happen on session-owned threads downstream of the matching dispatch. This mirrors F-037 Rule PLG-5.

#### Rule FMP-6 — Plugins are independent

A failure inside one FIX MD plugin's encode or dispatch path MUST NOT affect any other plugin's delivery, MUST NOT disconnect FIX sessions bound to other plugins, and MUST NOT block the matching thread. The venue MUST catch exceptions from plugin callbacks, log them, and continue dispatching to other plugins. This mirrors F-037 Rule PLG-6 for the FIX context.

#### Rule FMP-7 — Reference FIX 4.4 plugin ships in-tree

The venue MUST ship a reference `fix.4.4.standard` plugin in-tree. This plugin is the strangler-fig replacement for `MarketDataFIXAcceptor` (Feature 026). It MUST produce wire output that is byte-identical, or where strictly impossible (e.g., timestamp jitter) behaviourally-identical, to Feature 026's output for the same matching-layer event stream.

#### Rule FMP-8 — Reference dialect plugin ships in-tree

The venue MUST ship a deliberately-trivial reference dialect overlay plugin in-tree (e.g., `fix.4.4.reference-overlay`) extending `fix.4.4.standard`. This plugin demonstrates the overlay SPI from a third-party perspective and is exercised by overlay-conformance tests.

### Extension Overlay (EXT)

#### Rule EXT-1 — Plugins are either standalone or overlays

Each plugin manifest MUST declare either an `extendsBase` formatId (the plugin is an overlay) or no base (the plugin is standalone). Standalone plugins are self-contained dialects (e.g., `fix.4.4.standard`, `fix.4.2.standard`, `fixt.1.1.standard`). Overlay plugins extend a single named base.

#### Rule EXT-2 — Overlay requires base to be loaded

An overlay plugin's `extendsBase` formatId MUST resolve to a standalone plugin loaded in the same venue boot. If the named base is absent at boot, the venue MUST fail boot with a clear error naming the overlay plugin and the missing base formatId.

#### Rule EXT-3 — Composition order is base-first-then-overlay

When a session is bound to an overlay plugin, the wire output for each matching event MUST be produced by applying the base plugin's encoding first, then the overlay's modifications. The overlay MAY add tags, add repeating-group entries, add message types, or override tags that the base produced — subject to Rule EXT-4. Output ordering and presence of fields not touched by the overlay MUST be unchanged from the base.

#### Rule EXT-4 — Tag conflict is a boot error

If an overlay's dictionary defines a tag with the same FIX tag number as a tag already present in the base plugin's dictionary, the venue MUST fail boot with an error naming the overlay plugin, the base plugin, and the conflicting tag number. Overlays MUST NOT silently redefine base tags. (An overlay that intends to *replace* a base behaviour MUST do so by using a tag number not present in the base.)

#### Rule EXT-5 — No overlay-of-overlay in v1

An overlay's `extendsBase` MUST point to a standalone plugin. An overlay MUST NOT extend another overlay. Chained overlays are deferred to v2.

#### Rule EXT-6 — At most one overlay chain per base in v1

For each standalone plugin, at most one overlay extending it MAY be loaded in v1. If two overlays declare the same `extendsBase`, the venue MUST fail boot with a clear error naming both overlays and the shared base. Multi-overlay composition (multiple overlays merged onto one base) is deferred to v2.

#### Rule EXT-7 — Overlay shares base session machinery

A session bound to an overlay plugin MUST use the same Feature 005 session machinery as a session bound to its base. The overlay MUST NOT alter session-layer behaviour (logon semantics, heartbeat, gap-fill); overlay scope is restricted to MD application-message construction and dictionary extension.

### Dialect Resolution (DIA)

#### Rule DIA-1 — Per-session formatId mapping is explicit

Dialect resolution MUST be performed by an explicit per-session configuration mapping each FIX `SenderCompID` (counterparty identity) to a `formatId`. The mapping is configured under the `market.md-fix.dialects.<senderCompId>` namespace — a distinct top-level namespace under `market.md-fix.*` that is consulted independently of F-005's existing session config. The two config trees are validated independently at session establishment, and their validation ordering is normative: **`SessionDialectResolver` validation (DIA-3, DIA-7) runs AFTER F-005's session structural validation and AFTER the F-038 plugin registry is fully populated.** This guarantees that (a) malformed session config is surfaced by F-005's existing validator with its existing error reporting, and (b) the F-038 dialect-mapping validator can rely on the loaded-plugin catalogue being authoritative.

There MUST NOT be any heuristic resolution from Logon-payload contents or from `BeginString` alone. F-005's session config has no `format-id` slot in v1; F-038's namespace is the source of truth for plugin binding. (Follow-up: F-005 requirements MUST be updated with a cross-reference note pointing to this rule; architecture §5 MUST be updated to include the `market.md-fix.*` configuration namespace alongside the existing config schema. Both updates are cross-feature work tracked outside this design.)

#### Rule DIA-2 — Missing mapping is a Logon reject

If a session establishes Logon with a `SenderCompID` that has no `formatId` mapping in configuration, the venue MUST reject the Logon at the session layer with reason text `INVALID_DIALECT_CONFIG` naming the SenderCompID. The session MUST NOT establish.

#### Rule DIA-3 — Mapped formatId must be loaded

If a session's mapped `formatId` does not correspond to any loaded plugin at the time of Logon, the venue MUST reject the Logon with reason text `DIALECT_NOT_LOADED` naming the formatId. This MUST be detected at config validation at boot where possible — if all mapped formatIds are known at boot, the venue SHALL fail boot rather than allowing a session-time failure.

#### Rule DIA-4 — BeginString must match the plugin's declared version

A plugin MUST declare the FIX `BeginString` value it serves (e.g., `FIX.4.4`, `FIX.4.2`, `FIXT.1.1`). At Logon, the session's incoming `BeginString` MUST match the bound plugin's declared `BeginString`. A mismatch MUST cause a Logon reject with reason text `BEGINSTRING_MISMATCH`. Overlay plugins inherit their base's `BeginString`.

#### Rule DIA-5 — FIXT.1.1 sessions require ApplVerID resolution

A plugin declaring `BeginString=FIXT.1.1` MUST also declare the application version it serves. The plugin's `applVerId` field is the **wire enumeration value** from the FIX `ApplVerID` enumeration (tag 1128) — NOT the human-readable label. The supported values for v1 are:

| Application version label | `applVerId` wire value (tag 1128) | Plugin example |
|---------------------------|----------------------------------|----------------|
| FIX 5.0 SP2 | `"9"` | `fixt.1.1.standard` |
| FIX 5.0 SP1 | `"8"` | (not in scope for v1) |
| FIX 5.0 | `"7"` | (not in scope for v1) |

The Logon `DefaultApplVerID` (tag 1137) MUST match the plugin's declared `applVerId` wire value. A mismatch MUST be rejected with `APPLVERID_MISMATCH`. The match is byte-equal on the wire enumeration value, not on any human-readable label.

#### Rule DIA-6 — One session, one plugin

Each FIX session MUST be bound to exactly one plugin for its lifetime. A single FIX session MUST NOT subscribe to MD across multiple plugins. (A subscriber requiring multiple dialects MUST open multiple FIX sessions.)

#### Rule DIA-7 — Duplicate SenderCompID mapping fails boot

The per-session dialect-resolution config MUST be unique by SenderCompID. Two configuration entries mapping the same SenderCompID to different formatIds MUST cause boot to fail with a clear error naming the duplicate.

### Subscription State (SUB)

#### Rule SUB-1 — Shared subscription registry

The venue MUST maintain a single subscription registry keyed by `(session, instrumentId)` shared across all FIX MD plugins. Plugins MUST consult and update the registry via a documented SPI; plugins MUST NOT maintain their own private subscription state for cross-cutting features (kill switch, halt broadcast, admin queries).

#### Rule SUB-2 — Plugin-local extension state is permitted

A plugin MAY maintain plugin-local state extending the shared subscription record (e.g., dialect-specific subscription parameters from extended MDReqGrp tags). Plugin-local state MUST NOT duplicate the shared `(session, instrumentId)` membership view.

#### Rule SUB-3 — Subscriptions are not preserved across venue restart

Subscriptions MUST NOT be persisted across venue restarts in v1. After restart, subscribers MUST re-logon and re-issue subscribe requests; the venue MUST then deliver a fresh initial snapshot.

#### Rule SUB-4 — Idempotent subscribe per `(session, instrumentId)`

A duplicate subscribe request for the same `(session, instrumentId)` MUST NOT create a second subscription record. The venue MUST treat the duplicate as a no-op at the registry level, MAY re-send an initial snapshot at plugin discretion, and MUST NOT return an error to the subscriber.

#### Rule SUB-5 — Subscribe authorization reuses entitlements

Subscribe authorization (firm, session, allowed-instruments) MUST use the same entitlement model Feature 026 uses. Authorization decisions MUST be plugin-agnostic — they MUST NOT vary by `formatId`. Unauthorised subscribes MUST be rejected with a dialect-appropriate reject message (e.g., `35=Y MarketDataRequestReject` for FIX 4.x).

#### Rule SUB-6 — Cross-plugin events deliver consistent seqNum stream

Two sessions bound to different plugins and subscribed to the same instrument MUST observe the same per-instrument matching seqNum (`RptSeq`, sourced from `DepthCacheEntry.lastSequenceNumber()` via T-0104) across the dialect-specific wire encodings. Different sessions MUST receive different wire encodings of the same underlying matching event.

#### Rule SUB-7 — Initial snapshot precedes any incremental update

For any newly-subscribed `(session, instrumentId)`, the venue MUST deliver the initial `MarketDataSnapshotFullRefresh (35=W)` on the wire **before** any `MarketDataIncrementalRefresh (35=X)` for the same instrument is delivered to that session. The snapshot's `RptSeq` is the baseline against which the subscriber validates the continuity of subsequent `35=X` messages; an out-of-order delivery (any `35=X` before the initial `35=W`) breaks the subscriber's gap-detection logic and is treated as a venue defect.

The venue MUST hold a new subscription in a state where incremental fan-out is suppressed for that `(session, instrumentId)` until the initial `35=W` has been written to the session's transport. The state is internal to the venue and not observable on the wire other than via the ordering guarantee. The implementation (per design §4.4.2) uses a synthetic-event enqueue plus a `PENDING_SNAPSHOT` → `ACTIVE` state transition on the subscription record; alternative implementations satisfying the same observable guarantee are permitted.

#### Rule SUB-8 — Canonical `MdRejectReason` enum

The platform MUST define a canonical `MdRejectReason` enum carrying the venue-wide MD subscription-reject reasons. The plugin's `encodeMdRequestReject` hook receives a value from this enum and translates it to the dialect's wire reason codes (FIX `MDReqRejReason` tag 281 and human-readable `Text` tag 58).

`MDReqRejReason` is a single character with a closed set of FIX 4.4 values and no "other". A plugin MUST write one of them or leave the field out, never `99` (T-0217). The v1 enum MUST include at minimum:

| `MdRejectReason` value | FIX 4.4 `MDReqRejReason` (tag 281) | Suggested `Text` (tag 58) | Source |
|------------------------|-----------------------------------|---------------------------|--------|
| `UNKNOWN_SYMBOL` | `0` (Unknown Symbol) | `"unknown instrument"` | Inbound `35=V` references an `Symbol` / `SecurityID` not known to the venue. |
| `UNAUTHORIZED` | `0` (Unknown Symbol; matches F-026's convention of masking entitlement failures) | `"not entitled"` | Firm / session entitlement check failed (SUB-5). |
| `SUBSCRIPTION_LIMIT_EXCEEDED` | `2` (Insufficient Bandwidth, the nearest FIX 4.4 value; T-0217) | `"subscription limit exceeded"` | Session-level or firm-level cap on active subscriptions reached. |
| `DUPLICATE_MDREQID` | `1` (Duplicate MDReqID) | `"duplicate MDReqID"` | Inbound `35=V` reuses an MDReqID already active on the session. |
| `FEATURE_NOT_ENABLED` | omitted (no FIX 4.4 value fits; `Text` carries the reason; T-0217) | `"feature not enabled"` | The venue or this plugin does not support a feature the request asks for (e.g., depth > venue maximum, unsupported `MDUpdateType`). |

Plugins MAY translate any canonical value to a more specific dialect-defined code if their dictionary supports it (e.g., a custom 4.4 extension that defines `MDReqRejReason=100` for "subscription limit"). For dialects whose `MDReqRejReason` enumeration is narrower than FIX 4.4's (e.g., FIX 4.2's earlier value set), the plugin MUST map the canonical value to the closest supported dialect value and document the mapping in the plugin's source.

The enum lives in the platform layer (consumed by `SafePluginProxy` and the platform's inbound dispatcher), not in any individual plugin. Adding a new canonical value is a platform-level change that the tech-design phase MUST coordinate across all loaded plugins.

### Dictionary (DIC)

#### Rule DIC-1 — Plugin owns its dictionary XML

Each plugin MUST ship its own FIX `DataDictionary` XML (for the base FIX version it serves) inside its jar. Overlay plugins MUST ship only their extension dictionary fragment (additional tags, additional messages, additional repeating-group entries), not a full copy of the base dictionary.

#### Rule DIC-2 — Boot-time dictionary validation

The venue MUST validate each loaded plugin's dictionary XML at boot. Malformed XML, structurally invalid dictionary content, or references to undefined enumerations MUST cause boot to fail naming the offending plugin. The venue MUST NOT silently degrade by skipping a malformed plugin.

#### Rule DIC-3 — Overlay merge at boot

For each overlay plugin, the venue MUST compose the base dictionary with the overlay's extension fragment at boot to produce the effective dictionary for sessions bound to the overlay. Tag-conflict detection per Rule EXT-4 applies during this merge. The composed dictionary MUST be cached for the lifetime of the venue process.

#### Rule DIC-4 — Per-message inbound validation

Every inbound FIX message on a session bound to a plugin MUST be validated against the plugin's effective dictionary (composed for overlays per Rule DIC-3) on a per-message basis. Validation failures MUST result in a FIX `Reject` (`35=3`) emitted to the offending session with a `SessionRejectReason` (tag 373) value consistent with the violation. The standard `SessionRejectReason` values 0–17 and 99 apply to all in-scope FIX versions; the value `18` ("InvalidUnsupportedApplicationVersion") is FIXT.1.1-only and MUST be used by `fixt.1.1.standard` and any other FIXT.1.1 plugin when the per-message `ApplVerID` (tag 1128) overrides the session default with an unsupported application version.

For the `fix.4.2.standard` plugin: outbound `SecurityTradingStatus` (tag 326) values produced by `encodeSecurityStatusBody` MUST be restricted to the values defined in FIX 4.2's enumeration; values added in later FIX versions are not valid for 4.2 wire output.

#### Rule DIC-5 — Outbound encoding is trusted

The venue MUST NOT perform per-message validation of outbound encoded bytes. The plugin owns correctness of its outbound encoding. (Boot-time dictionary validity per Rule DIC-2 and overlay merge per Rule DIC-3 are the gate.)

#### Rule DIC-6 — Dictionary load timeout

The venue MUST enforce a configurable timeout on each plugin's dictionary load. If loading a plugin's dictionary (parse + overlay-merge if applicable) exceeds the timeout, boot MUST fail naming the offending plugin.

#### Rule DIC-7 — No session-establishment-level dictionary check

The venue MUST NOT re-validate dictionary structure or compatibility at session-establishment time. All dictionary errors MUST surface at boot (Rule DIC-2, DIC-3, DIC-6) or per-message (Rule DIC-4). Session-establishment dictionary checks are explicitly out of scope.

### F-026 Migration (MIG)

#### Rule MIG-1 — Strangler-fig migration of Feature 026

The reference `fix.4.4.standard` plugin MUST replace the encoder in `MarketDataFIXAcceptor` (Feature 026) by routing existing FIX 4.4 sessions through the plugin SPI transparently. After migration, no FIX 4.4 MD wire bytes MUST be produced outside the plugin path.

#### Rule MIG-2 — Byte-or-behaviourally-identical parity

For every matching-layer event in Feature 026's test suite, the `fix.4.4.standard` plugin's output MUST be byte-identical to the pre-migration output. Where byte-identity is strictly impossible because of non-deterministic content (clock-driven timestamps, host-driven SenderCompID/MsgSeqNum stamping), output MUST be behaviourally-identical — every observable tag, value, and ordering MUST match modulo the non-deterministic fields, which themselves MUST conform to the same generation rules.

**Superseded for the body layout (T-0215, ADR-031 amendment).** MIG-2 governed the migration and held until T-0215, which changed the `fix.4.4.standard` layout deliberately so that a stock FIX 4.4 decoder can read it. The standing rule is MIG-2a.

#### Rule MIG-2a — Stock-decoder conformance (T-0215)

Every message the `fix.4.4.standard` plugin emits MUST decode, with validation on, by a decoder generated from the unmodified FIX 4.4 dictionary. The single permitted element outside FIX 4.4 is `RptSeq (83)` at message level on `35=W`, book `35=X` and `35=f`. The exact layouts are specified in `api-contracts.md` ("Market Data Message Layouts"). A subscriber whose first snapshot is for an instrument not in continuous trading MUST receive a `35=f` with the instrument's current status directly after that snapshot.

#### Rule DLV-1 — The subscription decides the message types (T-0216)

A full-refresh subscriber (`MDUpdateType=0` or absent) MUST receive each book change as a `35=W` and MUST NOT receive a `35=X`. An incremental subscriber (`MDUpdateType=1`) MUST receive each book change the matching layer publishes as a delta as a `35=X`, and a `35=W` only as its first message, on a book reset or wide change, or as a resync under Rule DLV-4.

#### Rule DLV-2 — The entry-type list decides the content (T-0216)

Under `entry-types=HONOUR_REQUEST` (default) a subscriber receives the book only if its request listed Bid or Offer, and trades only if it listed Trade: as trade-print `35=X` when incremental, as the final entry of its snapshots when full refresh. A request listing an entry type the venue does not publish, or none, MUST be rejected with `MDReqRejReason=8`.

#### Rule DLV-3 — A mode the venue does not offer is refused (T-0216)

Under `update-type-mismatch=REJECT` (default) a request for an `MDUpdateType` the delivery model does not offer MUST be rejected with `MDReqRejReason=6`. Under `VENUE_MODEL_WINS` it is accepted and served in the venue's mode.

#### Rule DLV-4 — Snapshots are not substituted for deltas without loss (T-0216)

The platform MUST NOT send a `35=W` in place of a `35=X` because earlier frames for the subscriber are still queued. When a frame for a subscriber is dropped, the venue's `slow-consumer` policy applies: `RESYNC_AFTER_DROP` (one `35=W`, and the current `35=f` if a status message was lost), `DISCONNECT`, or `CLIENT_RECOVERS`. A slow subscriber MUST NOT delay delivery to others.

Conflation is per session (T-0259, Feature 006 Rule D-20a): a conflated subscriber is left out of the per-event fan-out and the venue's periodic convergence pass, and is sent the latest book at its own interval.

The full contract, including the per-delivery-model table, is in `api-contracts.md` ("Market Data Delivery Contract").

#### Rule MIG-3 — No regression in 4.4 session behaviour

Logon, heartbeat, gap-fill, sequence-number management, and persistence behaviour for FIX 4.4 sessions MUST be unchanged by the migration. Subscribers MUST NOT need to alter their configuration or re-test session-layer behaviour.

#### Rule MIG-4 — Existing 4.4 subscriber configuration is preserved

Existing per-session and per-firm config (allowed instruments, max subscriptions, MD entry types) MUST continue to operate against the `fix.4.4.standard` plugin without manual migration steps. Dialect resolution (Rule DIA-1) MUST default unmapped SenderCompIDs to `fix.4.4.standard` ONLY when **both** of the following are true: (a) `market.md-fix.migration.f026-compat-default = true`, and (b) the session's incoming Logon `BeginString` equals `FIX.4.4`. Sessions with any other `BeginString` (`FIX.4.2`, `FIXT.1.1`, etc.) and no explicit dialect mapping MUST be rejected per Rule DIA-2 regardless of the compat flag — the compat default is strictly scoped to the F-026 → F-038 4.4 cutover. Once migration completes (the compat flag is set to `false` in production and every 4.4 SenderCompID has an explicit dialect mapping), the explicit mapping is the sole source of truth.

> **Implementation deferred (2026-05-20):** the `migration.f026-compat-default` flag is **not yet bound** in `MdFixProperties` — the venue is pre-production and has no F-026 → F-038 cutover to support. Greenfield deployments use the shipped `market.md-fix.default-dialect` property to achieve equivalent fallback behavior for unmapped SenderCompIDs (`default-dialect=fix.4.4.standard` routes unmapped sessions to the standard plugin; the plugin manifest's `BeginString=FIX.4.4` then enforces the same BeginString gate via `BEGINSTRING_MISMATCH` for non-4.4 inbound logons). When a real production migration scenario emerges, this rule's explicit `f026-compat-default` flag (with its `INVALID_DIALECT_CONFIG` reject semantic for non-4.4 sessions, distinct from the manifest-driven `BEGINSTRING_MISMATCH`) becomes the wire it up. Until then, treat the rule as design-intent rather than as-shipped behavior.

#### Rule MIG-5 — Pre-strangler encoder retention preconditions

**Amended 2026-05-20 (T-0109 sub-scope H, per `substrate-refactor-design.md §6`):** `DeltaEncoder` + `SnapshotEncoder` are NOT being deleted by T-0109. They are retained **permanently in the build** to serve the relay-channel path (`BookChangeConsumer.publishDeltaToRelay`, `BookChangeConsumer.encodeAndDispatch` relay-publisher branch, `DepthCacheSnapshotSource`, `SnapshotPublisher`). Per sub-scope F's hard cut, the per-FIX-subscriber wiring through these encoders is inert when `market.md-fix.enabled=true` (production default per T-0108) — the F-038 dispatcher takes that path. The relay channel continues to consume their output via `RelayPublisher.publish*`.

Full encoder deletion (removal from the build entirely) is the deliverable of a future task — "relay-channel plugin SPI" — which strangles the relay path with the same plugin mechanism F-038 introduces for the per-FIX-subscriber path. That task is out of scope for T-0109. Until it lands, this rule is a no-op gate (the encoders are not candidates for removal).

**Original-intent preconditions** (retained for historical context; superseded by the relay-channel-retention decision above):

- `market.md-fix.migration.f026-compat-default = false` is the confirmed production configuration (no production deployment relies on the implicit-default fallback any more). **Deferred 2026-05-20:** until the compat flag is wired in `MdFixProperties` (per MIG-4 deferral note), the equivalent precondition is that `market.md-fix.default-dialect` is empty in production, so no unmapped SenderCompIDs are silently routed to a fallback plugin.
- Every FIX 4.4 SenderCompID has an explicit `formatId` mapping under `market.md-fix.dialects.<senderCompId>`. There is no remaining production session that would route through the compat-default path if the flag were re-enabled.
- AC-4 wire-diff parity tests are passing across the full F-026 test corpus on the live build.

The first two preconditions MUST be verifiable from production configuration; the third from CI. A rollback affordance (re-enabling the compat flag to route traffic back to `fix.4.4.standard` if a regression is discovered, or further re-routing to F-026's pre-strangler path if `fix.4.4.standard` itself drifts) is no longer available once the pre-strangler classes are removed; the preconditions ensure removal happens only after the new path has been operationally validated.

### Observability (OBS)

#### Rule OBS-1 — Per-plugin metrics

The venue MUST publish the following metrics tagged by `(formatId, schemaVersion)`:

- `md.fix.plugin.errors.total` — counter, incremented on every caught plugin exception per Rule FMP-6 (any SPI method).
- `md.fix.plugin.degraded.total` — counter, incremented exactly once per `MD-PLUGIN-DEGRADED` admin event emission (see Rule OBS-2). Lets operators distinguish "occasional bad second" from "chronically degrading plugin" via dashboarded time-series, not just admin-event history.
- `md.fix.plugin.missed-frames.total` — counter, incremented when the dispatcher's per-writer frame queue overflows (writer thread fell behind) and a frame is dropped for the bound session(s). Operators MUST treat a sustained non-zero rate as a sign the writer pool is undersized for its session set.

All three counter names follow the F-010 catalogue convention (`<subsystem>.<object>.<measurement>.total`). Counter names MUST be registered with the venue's Micrometer registry; tag cardinality is bounded by the number of loaded plugins (in practice ≤ 20 per venue deployment), well within Prometheus TSDB limits.

The `md.fix.*` subsystem prefix MUST be documented in F-010's metric-naming guidance as the approved namespace for FIX MD plugin metrics (a two-segment subsystem prefix is novel relative to F-010's single-segment convention; documenting the precedent here keeps future MD-subsystem namespaces consistent).

#### Rule OBS-2 — `MD-PLUGIN-DEGRADED` admin event

When `market.md-fix.plugin-degraded.consecutive-failures` failures (default 3) from the same plugin occur within `market.md-fix.plugin-degraded.window-seconds` (default 1) — together, "a qualifying window" — the venue MUST raise an admin event named `MD-PLUGIN-DEGRADED`.

**Payload** (all fields required):

| Field | Type | Description |
|-------|------|-------------|
| `formatId` | string | The plugin's identity (matches the `formatId` tag on `md.fix.plugin.errors.total`). |
| `schemaVersion` | positive integer | The plugin's schema version. |
| `errorCount` | non-negative integer | Cumulative caught-exception count for this plugin since venue boot (matches the counter value at emission time). |
| `lastExceptionType` | string | Fully-qualified exception class of the most recent failure (e.g., `java.lang.NullPointerException`). |
| `lastExceptionMessage` | string (may be empty) | Exception message of the most recent failure, truncated to 512 chars. |
| `lastEventType` | string | The SPI method that threw most recently (e.g., `encodeSnapshotFullRefreshBody`, `frameForSession`, `parseDialectMdReqExtensions`). |
| `lastInstrumentId` | int (optional) | The matching-layer instrument id associated with the most recent failure, if known; useful when failures cluster on one instrument. |
| `timestamp` | nanosecond epoch | Event emission time. Matches F-021 Rule AD-14's nanosecond-timestamp convention for admin events. |

**Re-fire policy** (suppress-until-recovered):

- The event MUST fire **exactly once per qualifying window**. Subsequent failures within the same window MUST NOT re-fire the event.
- After the qualifying window has fired, the event MUST be suppressed until the plugin records at least one successful callback (any SPI method returning normally). On a subsequent qualifying window after that recovery, the event fires again.
- Rationale: a plugin in sustained failure that fires the event on every additional failure floods operators with alerts; a plugin that recovers and then degrades again should re-alert. The recovery-gate suppresses both flooding and false-clear.

**Threshold defaults rationale**: 3 failures within 1 second is chosen to suppress transient one-off exceptions (a brief `NullPointerException` during startup warm-up; an isolated buffer-overflow on an outlier message) while reliably flagging a plugin that is failing on every encode call at production event rates. At a typical venue event rate of ~1000 events/s/plugin, a plugin failing on every event triggers the event in 3 ms. At a 10 events/s rate, it triggers in 300 ms. Both fire well within operator response time; both ignore single transients.

**Delivery and isolation**: the event MUST NOT cause the plugin to be unloaded, MUST NOT disconnect sessions, and MUST NOT block the matching dispatch thread. The event is delivered via the project's existing `AdminBroadcastChannel` cross-process pipeline. This mirrors F-037's plugin-degraded notification pattern.

#### Rule OBS-3 — Loaded-plugins discovery surface

The venue MUST expose the list of loaded plugins (with `(formatId, schemaVersion, extendsBase)`) via the actuator info endpoint at `md.fix.plugins`. The list MUST be available immediately after boot completes.

#### Rule OBS-4 — Plugin lifecycle log lines

The venue MUST emit a structured log line at INFO level for each plugin successfully loaded at boot. The line MUST include these fields:

- `formatId` (string)
- `schemaVersion` (positive integer)
- `extendsBase` (string, present iff plugin is an overlay)
- `loadDurationMs` (non-negative integer) — wall-clock time from `dictionarySource()` invocation through `start()` return, in milliseconds. Operators use this to diagnose slow boots and to detect dictionaries approaching the `DIC-6` load-timeout budget.

Boot failures attributable to plugin loading MUST emit a structured log line at ERROR level naming the offending plugin and the failure reason.

#### Rule OBS-5 — Dialect-resolution log on Logon

On successful Logon, the venue MUST emit an INFO log line naming the SenderCompID, the resolved `formatId`, and the `schemaVersion`. On Logon reject for dialect reasons (Rule DIA-2, DIA-3, DIA-4, DIA-5), the venue MUST emit a WARN log line naming the SenderCompID and the rejection reason text.

#### Rule OBS-6 — Per-plugin active-subscriptions gauge

The venue MUST publish a gauge metric `md.fix.subscriptions.active` tagged by `formatId` reporting the current count of active `(session, instrumentId)` subscriptions bound to that plugin. The gauge updates on every subscribe and unsubscribe (including disconnect-driven unsubscribe). Operators use this to detect a plugin approaching its `market.md-fix.max-subscribers-per-plugin` ceiling (default 200) and to diagnose uneven load across dialects.

If a future per-session variant of this metric is added, the tag key MUST be `sessionId = SenderCompID` per F-010 Rule O-06 (stable across reconnect), not a per-TCP-connection handle. This inherits F-010's session-tag cardinality discipline for any future MD-plugin session metrics.

#### Rule OBS-7 — Per-session dialect-mapping actuator endpoint

The venue MUST expose a runtime query surface listing every active FIX MD session and its resolved dialect binding. The surface MUST be available at `md.fix.sessions` in the actuator info endpoint and MUST list, per active session: `sessionId` (= SenderCompID), `formatId`, `schemaVersion`, and `activeSubscriptions` (count of `(session, instrumentId)` rows in the shared `SubscriptionRegistry` for this session). This complements Rule OBS-3's `md.fix.plugins` surface and gives operators a direct answer to "which plugin is session X bound to?" and "how many subscriptions does it hold?" without requiring log correlation. Consistent with Feature 021 Rule AD-18 (per-session detail endpoint).

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|--------------|
| AC-1 | A jar with `META-INF/services/<FIX-MD-plugin-SPI>` and a class implementing the SPI is auto-discovered at boot; its `(formatId, schemaVersion, extendsBase)` triple appears in `GET /actuator/info`'s `md.fix.plugins` list. (Rules FMP-2, OBS-3) | integration |
| AC-2 | Two plugins with the same `(formatId, schemaVersion)` cause boot to fail with a log line naming both jars. (Rule FMP-3) | unit |
| AC-3 | A plugin that throws on every callback does NOT prevent other plugins from receiving and emitting events; sessions bound to other plugins remain connected and continue to receive MD. (Rule FMP-6) | integration |
| AC-4 | The reference `fix.4.4.standard` plugin produces byte-identical wire output to pre-migration Feature 026 output for every event in F-026's existing test suite; where byte-identity is impossible due to timestamps/seqNums, every other tag and field is identical. (Rules FMP-7, MIG-1, MIG-2) | integration |
| AC-4a | (T-0215, supersedes AC-4 for the body layout) `35=W`, book `35=X`, trade-print `35=X`, `35=f` and `35=h` as emitted by `fix.4.4.standard` decode and validate with decoders generated from the stock FIX 4.4 dictionary, in a unit conformance test and over the wire. A subscriber joining a halted instrument receives `35=f` after its first `35=W`. (Rule MIG-2a) | unit + system |
| AC-DLV-1 | For a book change, a full-refresh subscriber receives a `35=W` and no `35=X`; an incremental subscriber receives a `35=X` and no snapshot beyond its first. (Rule DLV-1) | unit + system |
| AC-DLV-2 | For a trade, only subscribers that listed `MDEntryType=2` hear of it: the incremental one as a trade-print `35=X`, the full-refresh one as the last entry of a `35=W`. Requests with an unpublished entry type are rejected with `281=8`. (Rule DLV-2) | unit + system |
| AC-DLV-3 | For a halt, every active subscriber receives the `35=f` and the `35=W` of the frozen book. A request for an update type the delivery model does not offer is rejected with `281=6`, or accepted under `VENUE_MODEL_WINS`. (Rules DLV-1, DLV-3) | unit + system |
| AC-DLV-4 | An incremental subscriber with frames still queued keeps receiving `35=X`. After a dropped frame each slow-consumer policy behaves as specified. (Rule DLV-4) | unit |
| AC-5 | The reference overlay plugin shipping in-tree, bound to a session via per-session config, produces wire output that matches its base plugin's output for tags the overlay does not touch AND adds/overrides exactly the tags the overlay declares. Verified by a per-message wire-diff between base-session output and overlay-session output. (Rules FMP-8, EXT-3) | integration |
| AC-6 | An overlay plugin declaring `extendsBase=fix.4.4.standard` with the base plugin absent at boot causes boot to fail with an error naming the overlay and the missing base. (Rule EXT-2) | unit |
| AC-7 | An overlay whose dictionary defines a tag number already present in the base dictionary causes boot to fail with an error naming the overlay, the base, and the conflicting tag number. (Rules EXT-4, DIC-3) | unit |
| AC-8 | Two overlays declaring the same `extendsBase` cause boot to fail with an error naming both overlays and the shared base. (Rule EXT-6) | unit |
| AC-9 | A Logon from a SenderCompID with no `formatId` mapping in configuration is rejected with reason text `INVALID_DIALECT_CONFIG` naming the SenderCompID; no session is established. (Rule DIA-2) | integration |
| AC-10 | A Logon whose mapped formatId is not loaded is rejected with reason text `DIALECT_NOT_LOADED`. Where all mapped formatIds are known at config-validation time, the failure surfaces at boot instead. (Rule DIA-3) | unit + integration |
| AC-11 | A FIXT.1.1 session whose `DefaultApplVerID` (tag 1137) does not match the bound plugin's declared application version is rejected with reason text `APPLVERID_MISMATCH`. (Rule DIA-5) | integration |
| AC-12 | Duplicate SenderCompID entries in the dialect-resolution config cause boot to fail with a clear error. (Rule DIA-7) | unit |
| AC-13 | Two sessions on different dialects (one bound to `fix.4.4.standard`, one to `fix.4.2.standard`) subscribed to the same instrument receive different wire encodings of the same matching event, both carrying the same per-instrument `RptSeq` sourced from `DepthCacheEntry.lastSequenceNumber()`. (Rule SUB-6) | integration |
| AC-14 | A duplicate subscribe for the same `(session, instrumentId)` does NOT create a second registry entry; no error is returned to the subscriber. (Rule SUB-4) | integration |
| AC-15 | An unauthorised subscribe is rejected with `35=Y MarketDataRequestReject` using the same reason codes Feature 026 uses, regardless of plugin. (Rule SUB-5) | integration |
| AC-16 | Subscriptions are NOT preserved across venue restart: a subscriber that was subscribed pre-restart MUST re-issue subscribe post-restart and receives a fresh snapshot. (Rule SUB-3) | integration |
| AC-17 | Malformed dictionary XML in any plugin jar causes boot to fail naming the offending plugin; the venue does not start. (Rule DIC-2) | unit |
| AC-18 | An inbound FIX message violating the effective (base + overlay) dictionary results in a `Reject` (`35=3`) emitted to the offending session with a `SessionRejectReason` consistent with the violation. (Rules DIC-3, DIC-4) | integration |
| AC-19 | Three consecutive failures from one plugin within a 1-second sliding window raise a `MD-PLUGIN-DEGRADED` admin event with the full payload (`formatId`, `schemaVersion`, `errorCount`, `lastExceptionType`, `lastExceptionMessage`, `lastEventType`, optional `lastInstrumentId`, `timestamp`); the event fires exactly once per qualifying window; sessions bound to that plugin remain connected and the matching thread is unaffected. (Rule OBS-2) | integration |
| AC-20 | The per-plugin counter metrics `md.fix.plugin.errors.total{formatId=X,schemaVersion=Y}` and `md.fix.plugin.degraded.total{formatId=X,schemaVersion=Y}` are published and increment correctly: `errors.total` on every caught plugin exception; `degraded.total` exactly once per `MD-PLUGIN-DEGRADED` emission. (Rule OBS-1) | integration |
| AC-21 | After a plugin records `consecutive-failures` failures within `window-seconds` and `MD-PLUGIN-DEGRADED` fires, additional failures within the same window do NOT re-fire the event. After at least one successful callback resets the suppress gate, the next qualifying window re-fires `MD-PLUGIN-DEGRADED`. (Rule OBS-2 re-fire policy) | integration |
| AC-22 | The actuator `md.fix.plugins` endpoint reports the loaded plugin list including `loadDurationMs` per plugin (sourced from the OBS-4 lifecycle log fields). The actuator `md.fix.sessions` endpoint lists every active FIX MD session with `(sessionId, formatId, schemaVersion, activeSubscriptions)` and is updated on subscribe/unsubscribe/disconnect. (Rules OBS-4, OBS-7) | integration |
| AC-23 | The `md.fix.subscriptions.active{formatId=X}` gauge reflects the count of active `(session, instrumentId)` subscriptions bound to that plugin and updates within one metrics-scrape interval of any subscribe / unsubscribe / disconnect. (Rule OBS-6) | integration |
| AC-24 | A sustained sub-threshold rate on `md.fix.plugin.errors.total{formatId=X}` (≥ 1 per second for ≥ 3 consecutive metrics-scrape intervals) triggers an operator alert per the venue alert-rules catalogue (F-010). (Cross-feature: F-010 alert rule sourced from this requirement.) | integration |
| AC-25 | A plugin throwing during `frameForSession` causes the platform to log a structured ERROR line with fields `formatId`, `schemaVersion`, `sessionId`, exception class, exception message; `md.fix.plugin.errors.total` increments; sessions bound to other plugins on the same instrument are unaffected. (Rules FMP-6, OBS-1) | integration |
| AC-26 | A subscribe arriving while the instrument is under sustained `BookDelta` traffic MUST result in the new session receiving its initial `35=W` on the wire before any `35=X` for the same instrument. Test setup: drive a continuous `BookDelta` stream at high rate against an instrument; subscribe a new session mid-stream; record the byte-on-wire order; assert the first MD message the session receives is a `35=W`, and that the `RptSeq` of the first subsequent `35=X` is strictly greater than the `RptSeq` of the initial `35=W`. (Rule SUB-7) | integration |
| AC-27 | A rejected subscribe for each of the five canonical `MdRejectReason` values (`UNKNOWN_SYMBOL`, `UNAUTHORIZED`, `SUBSCRIPTION_LIMIT_EXCEEDED`, `DUPLICATE_MDREQID`, `FEATURE_NOT_ENABLED`) MUST produce a `35=Y MarketDataRequestReject` with the FIX 4.4 `MDReqRejReason` (tag 281) value listed in Rule SUB-8's translation table. Verified per-plugin: the `fix.4.4.standard` plugin's `encodeMdRequestReject` is invoked for each canonical value and the wire bytes are inspected. (Rule SUB-8) | integration |
| AC-28 | **Amended 2026-05-20 (T-0109 sub-scope H, per `substrate-refactor-design.md §6.4`):** scoped to the **per-FIX-subscriber path only**. F-026's `DeltaEncoder` / `SnapshotEncoder` are NOT invoked from the per-FIX-subscriber wire path after cutover — verified by the `MarketDataF026VsF038WireParityIT` field-set comparison and by the bridge-vs-no-bridge code path in `MarketDataFIXAcceptor`. The encoders remain in the build permanently to serve the relay channel (see Rule MIG-5 amendment). Full encoder deletion is the deliverable of a follow-up task ("relay-channel plugin SPI") outside T-0109's scope. The rollback-viability test originally described here is moot: the F-026 per-FIX-subscriber path remains as a code-path fallback when `market.md-fix.enabled=false`, and `market.md-fix.migration.f026-compat-default` was deferred under T-0108 (MIG-4 deferral). (Rule MIG-5 amended) | integration |

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.md-fix.enabled` | `true` / `false` | `true` | Master switch for the FIX MD plugin subsystem. When `false`, no FIX MD plugins are loaded and the subsystem is dormant. |
| `market.md-fix.plugins.<formatId>.enabled` | `true` / `false` | `true` | Config-level enable/disable for a specific discovered plugin. A `false` value causes the plugin to be skipped at boot. Runtime enable/disable is out of scope for v1. |
| `market.md-fix.dialects.<senderCompId>` | dotted formatId string | — | Per-session dialect resolution. Required for every FIX MD-eligible SenderCompID; absence causes Logon reject per Rule DIA-2. |
| `market.md-fix.migration.f026-compat-default` | `true` / `false` | `false` | **Deferred 2026-05-20 — not yet bound in `MdFixProperties`.** One-shot migration compatibility flag: when `true`, FIX 4.4 SenderCompIDs without an explicit dialect mapping default to `fix.4.4.standard`. Intended to be enabled only during F-026 cutover and disabled once explicit mappings are in place. Pre-production deployments use `market.md-fix.default-dialect` for equivalent fallback behavior (see MIG-4 deferral note). Wire this flag when a real production cutover scenario emerges. **Removal trigger** (post-wiring): when all 4.4 SenderCompIDs have explicit mappings under `market.md-fix.dialects.*` AND production has run for at least one full trading day with the flag set to `false` without operational impact, the flag becomes dead config and SHOULD be removed. (Rule MIG-4, Rule MIG-5) |
| `market.md-fix.plugin-degraded.consecutive-failures` | positive integer | `3` | Number of failures within the sliding window that triggers `MD-PLUGIN-DEGRADED`. Default 3 suppresses one-off transients (a single `NullPointerException` during warm-up) while reliably catching a plugin failing on every encode call. (Rule OBS-2) |
| `market.md-fix.plugin-degraded.window-seconds` | positive integer | `1` | Sliding-window width in seconds for the `MD-PLUGIN-DEGRADED` trigger. Default 1 s catches sustained burst failures within an operator's response time at any realistic event rate. Increase if your environment has noisier transients you want to absorb; decrease if you need faster degradation detection. (Rule OBS-2) |
| `market.md-fix.dictionary.validation-strictness` | `STRICT` / `LENIENT` | `STRICT` | Per-message inbound validation strictness. `STRICT` rejects any tag not in the effective dictionary; `LENIENT` tolerates unknown trailing user-defined tags (5000+) without reject. (Rule DIC-4) |
| `market.md-fix.dictionary.load-timeout-seconds` | positive integer | `30` | Maximum time allowed for a single plugin's dictionary parse + overlay-merge during boot. Exceeding causes boot failure. (Rule DIC-6) |
| `market.md-fix.plugins.<formatId>.config.*` | plugin-specific | — | Reserved namespace for plugin-private configuration. Opaque to the venue; passed to the plugin at registration. The exact delivery mechanism (a `Map<String, String>` argument to `StartupContext`, a typed configuration record per plugin, or a Spring-style binding) is decided in tech-design and documented in the Phase 4 third-party plugin authoring guide (FMP-8). |

## Edge Cases

- **Duplicate per-session dialect mapping (idempotency).** Two configuration entries map the same SenderCompID to different formatIds. The venue MUST fail boot per Rule DIA-7 — there is no "last-wins" behaviour. Two entries mapping the same SenderCompID to the *same* formatId are treated as a single entry and MUST NOT fail boot.
- **Overlay declares an `extendsBase` that is not loaded (boundary).** Boot fails per Rule EXT-2 naming the overlay and the missing base formatId.
- **Overlay redefines a base tag (conflict).** Boot fails per Rule EXT-4 naming the overlay, the base, and the conflicting tag number.
- **Plugin starts throwing during normal operation (race).** Each caught exception increments the per-plugin error counter (Rule OBS-1) and is logged. The 1-second sliding window starts on the first failure and only the most recent failure-count is consulted; failures older than the window age out. Three failures within the window raise `MD-PLUGIN-DEGRADED` exactly once per qualifying window — the event does NOT re-fire on every subsequent failure in the same window. After firing, the event is suppressed until the plugin records at least one successful callback (Rule OBS-2 re-fire policy); on the next qualifying window after that recovery, the event re-fires. The per-plugin `md.fix.plugin.degraded.total` counter increments on every emission.
- **Plugin failure rate below the degraded threshold (silent degradation).** A plugin throwing one exception every 2 s never crosses the 3-in-1-s threshold but is still dropping MD events for its bound sessions. Operators MUST receive a separate alert on sustained `md.fix.plugin.errors.total{formatId=X}` rate > 0 across multiple metrics-scrape intervals (AC-24). Without this guard, slow-degradation failure modes go unobserved.
- **Plugin throws during `frameForSession` (writer-thread context).** Caught by `SafePluginProxy`; the proxy logs ERROR with `formatId`, `schemaVersion`, `sessionId`, exception class, and exception message. `md.fix.plugin.errors.total` increments. The dispatcher skips the send for that session; the subscriber sees a `RptSeq` gap and re-subscribes. Other plugins and other sessions are unaffected (AC-25, design §9 row).
- **Subscribe arrives mid-stream (initial-snapshot ordering).** A subscribe for `(session, instrumentId)` is received while `BookDelta` events for that instrument are actively flowing on the matching dispatch queue. The platform MUST register the subscription in a state that suppresses incremental fan-out for the new session until the initial `35=W` has been written. Any `BookDelta` that the dispatcher processes after the subscribe is registered MUST NOT result in a `35=X` to the new session before its initial `35=W` (Rule SUB-7). The design implementation (per §4.4.2) uses a synthetic-event enqueue + `PENDING_SNAPSHOT`-to-`ACTIVE` state transition; the rule itself constrains the observable byte-on-wire order, not the implementation.
- **Subscribe arrives but initial snapshot encode fails (degraded plugin).** If the plugin's `encodeSnapshotFullRefreshBody` throws on the snapshot for a new subscription, the `SafePluginProxy` records the failure (Rule OBS-1, possibly emitting `MD-PLUGIN-DEGRADED` per OBS-2), the dispatcher does NOT schedule the framing write, the subscription remains in the suppressed state, and the session does NOT receive any MD for that subscription until either (a) the session times out and re-subscribes, or (b) operator intervention reloads the plugin. This is acceptable: a degraded plugin should not silently deliver a partial subscription.
- **Config-disabled plugin × overlay base dependency.** Setting `market.md-fix.plugins.<formatId>.enabled = false` is observationally equivalent to the plugin not being loaded at boot — all rules that apply to unloaded plugins apply equally to config-disabled plugins. Specifically: (a) Rule EXT-2 (overlay declares an `extendsBase` plugin that is not loaded) fires if a config-disabled plugin is the base of any loaded overlay → boot fails naming the overlay and the disabled base. (b) Rule DIA-3 (session mapped to an unloaded `formatId`) fires when a session's per-session config references a config-disabled plugin → boot fails (or Logon-rejects at session time if the misconfiguration is late-bound). (c) Rule DIA-7 (duplicate SenderCompID → different formatIds) treats the disabled-plugin formatId as absent for collision detection. This guarantees that config-disabling a plugin produces deterministic boot failures upstream rather than silently degraded behaviour at session time.
- **Malformed XML in one plugin's dictionary (boot-fail propagation).** Boot MUST fail per Rule DIC-2; the venue MUST NOT silently load the remaining plugins and degrade.
- **Multi-session, multi-dialect on the same instrument.** Two sessions bound to different plugins subscribed to the same instrument MUST receive different wire encodings of the same matching event, both carrying the same per-instrument `RptSeq` (Rule SUB-6).
- **SenderCompID has no `formatId` mapping (missing dialect mapping).** Logon is rejected with reason text `INVALID_DIALECT_CONFIG` per Rule DIA-2. Exception: when `market.md-fix.migration.f026-compat-default=true` and the session's BeginString is `FIX.4.4`, the mapping defaults to `fix.4.4.standard` (Rule MIG-4).
- **Mapped `formatId` exists in config but no plugin with that formatId is loaded.** Where this is detectable at boot, the venue MUST fail boot per Rule DIA-3. Where the misconfiguration is only detectable at session time (e.g., late-bound configuration source), Logon is rejected with `DIALECT_NOT_LOADED`.
- **Session attempts to switch dialect mid-life.** A session MUST be bound to one plugin for its lifetime (Rule DIA-6). A `35=V` MD request indicating a different dialect on an established session is treated as a normal MD request — the dialect is not re-resolved. To use a different dialect, the subscriber MUST open a new session.
- **Plugin loads but has zero subscribers.** The plugin remains loaded and registered; the per-plugin error counter is initialised to zero; no matching-thread cost is incurred for that plugin until at least one session is bound.
- **Subscribe arrives during venue shutdown.** Treated as session-layer behaviour: the session MAY receive a Logout or the request MAY be rejected with a session-level error. Out of scope for plugin-level rules.
- **Plugin manifest declares a `BeginString` not matching its declared FIX version structure.** Treated as plugin-side authoring error; boot MUST fail per Rule DIC-2 (dictionary validation) since the BeginString is part of the dictionary metadata.

## Out of Scope (v1)

- **Runtime / admin-controlled plugin enable/disable.** v1 ships boot-time-only plugin selection. Admin-controlled enable/disable is deferred to v2 explicitly. (Rule lifecycle is fixed at boot, per Decision 5.)
- **Hot-reload of plugins.** Plugins MUST be reloaded by full venue restart. No hot-reload, no class-loader-based hot-swap, no dictionary hot-update.
- **Mid-session dialect swap.** A session is bound to one plugin for its lifetime (Rule DIA-6).
- **Overlay-of-overlay.** Overlay chains MUST be exactly base + one overlay in v1 (Rule EXT-5).
- **Multi-overlay composition.** At most one overlay per base in v1 (Rule EXT-6).
- **FIX order-entry plugin SPI.** This feature is MD-only. Order entry stays on its existing path.
- **Cross-venue MD aggregation.** Consuming external venues' FIX MD feeds is a separate problem.
- **Subscription persistence across restart.** Subscribers re-logon and re-subscribe after restart (Rule SUB-3).
- **Per-message outbound validation.** Outbound encoding is trusted (Rule DIC-5); the plugin owns correctness.
- **Session-establishment-level dictionary compatibility check.** All dictionary errors surface at boot or per-message (Rule DIC-7).
- **Wire-level translation between dialect outputs.** A 4.2 subscriber gets 4.2 bytes; a 5.0 subscriber gets 5.0 bytes. The venue does not bridge MD output between dialects.
- **Replacement of the Feature 005 session layer.** Sessions remain shared; plugins own MD message construction only (Rule FMP-4).
- **HA replication of plugin-local subscription state.** Subscription state is in-memory and per-region in v1; HA replication is flagged for downstream impact under Feature 014 but is not delivered here.

## Dependencies

| Feature | Relationship |
|---------|--------------|
| [Feature 005 — FIX Session](../005-fix-session/_index.md) | requires — session machinery (logon, heartbeat, gap-fill, persistence) is shared across all plugins; this feature extends Feature 005's session config with per-session `formatId` mapping. |
| [Feature 026 — Incremental Market Data](../026-incremental-market-data/_index.md) | extends — the reference `fix.4.4.standard` plugin is the strangler-fig replacement for `MarketDataFIXAcceptor`; pre-migration wire output MUST be preserved. |
| [Feature 037 — SBE Market Data Feed](../037-sbe-market-data-feed/_index.md) | interacts-with — SPI prior art; plugin identity surface, ServiceLoader-discovery, fail-fast duplicate identity, and plugin-isolation rules are aligned with F-037 (Rules FMP-2, FMP-3, FMP-6 mirror F-037 PLG-2/PLG-3/PLG-6). The two SPIs remain parallel per the SBE/FIX shape mismatch. |
| T-0104 — `DepthCacheSnapshotProvider` | requires — the authoritative depth-state source for FIX MD encoding. Per-instrument `RptSeq` is sourced from `DepthCacheEntry.lastSequenceNumber()` (Rule SUB-6). |
| [Feature 014 — Session HA](../014-session-ha/_index.md) | interacts-with — once plugins own subscription state, the HA model must replicate that state on failover. Out of scope for v1; flagged for downstream impact. |
| Feature 031 — Config Service (tech-design only at `docs/tech-design/features/031-config-service.md`; no system-design folder yet) | interacts-with — per-session `formatId` mappings and plugin config are distributed via the config service. |
