# Decision 016 — Instrument Groups

## Decision

Introduce a venue-wide `InstrumentGroup` entity and an `InstrumentGroupService` that follows the established three-service infrastructure from [ADR 015](015-config-service.md): typed-key validators at ingress, sequencer command log for cross-process propagation, overlay-on-baseline reads, listener dispatch on the consumer's command-drain thread, and three-role authorization.

Each instrument is assigned to **exactly one** group via a `groupId` field on the `Instrument` record. Effective configuration for any group-able field resolves three-tier: instrument-level override → group-level value → venue-level default.

A new `InstrumentEffectiveConfigResolver` exposes per-instrument resolved values to consumers (matching, RFQ, scheduler, risk, price-band, session-eligibility) via a lock-free, allocation-free hot-path API. Cache invalidation runs on the command-drain thread when group definitions change, when instrument-to-group assignments change, or when a venue-default key flips for a group-able field.

The set of group-able fields is **closed and enumerated**, matching the typed-key principle of ADR 015. v1 fields: `tradingSchedule`, `rfqQuoteWindow`, `rfqDealers`, `priceBandParameters`, `riskLimits` (defined by F-018), `sessionTypeEligibility`. New group-able fields are added by amending the spec; arbitrary key/value group config is not supported.

## Consequences

### Membership cardinality — 1:1 only in v1

An instrument has at most one `groupId`. Multi-axis grouping (e.g., "asset class" + "liquidity tier" + "schedule cohort") is forecast as a v2 concern only if real operational need surfaces from production deployments. v1 cardinality matches how production venues define groups (Xetra Trading Models, Euronext Trading Groups, CME Product Groups) — one membership axis governs all shared configuration.

The trade-off: a single-axis grouping forces all the configuration dimensions into one classification. If, for example, US large-cap and US ETFs share a schedule but differ on RFQ dealer lists, the operator must either (a) create separate groups per RFQ-dealer profile and accept duplicated schedule config, or (b) keep them in one group and use per-instrument RFQ-dealer overrides for the ETFs. v1 makes the latter easy via the three-tier resolution.

### Single-source assignment — no `InstrumentGroupAssignment` entity

The `groupId` is a field on `Instrument`. Reassignment uses the existing `UPDATE_INSTRUMENT` command and listener pathway. Adding a fourth durable state machine (a separate assignment record) would duplicate effort: assignments are 1:1 with instruments and have no independent lifecycle.

Consequence: consumers that already subscribe to `onInstrumentUpdated` see assignment changes for free. The resolver listens to that event and rebuilds the affected instrument's cache.

### Closed group-able field set

Group-level configuration is restricted to a fixed enumeration. This preserves type safety, keeps consumer code simple (no string-typed lookups, no defensive null checks beyond the tier resolution), and matches the typed-key philosophy of `ConfigKey<T>` in ADR 015.

The cost is that adding a new group-able field requires a code change. The benefit is that the design space stays small: there is one resolution algorithm, one resolver implementation, and one consumer API. Operators cannot accidentally introduce ad-hoc group fields that only one tool understands.

### Effective-config resolver — cached, atomically replaced

Rather than evaluating the three-tier resolution on every consumer read, the resolver maintains a per-instrument `InstrumentEffectiveConfig` snapshot in a `ConcurrentHashMap`. Hot-path readers do `cache.get(instrumentId).fieldAccessor()` — no locking, no allocation, no map iteration.

The cache is rebuilt on the command-drain thread when (a) the instrument's `groupId` changes, (b) the assigned group's config changes, or (c) a venue-default key flips. Rebuild fires `onInstrumentEffectiveConfigChanged` for each field whose resolved value changed.

This converts a worst-case `O(groupSize × consumerSubscribers)` fan-out into a per-event drain-thread cost amortized over consumer reads. Memory cost is one `InstrumentEffectiveConfig` per instrument; for venues with O(10⁴) instruments this is negligible.

### Implicit `DEFAULT` group — auto-materialized, never on the log

The `DEFAULT` group's content equals the venue defaults verbatim. Persisting it on the sequencer log would create a stale-by-design copy that drifts whenever a venue default changes. Instead, the resolver constructs a `DEFAULT` view in memory from `MarketProperties` + `SystemConfigService` snapshot.

Operators may declare an explicit `DEFAULT` group in YAML; if its values differ from venue defaults, `MarketConfigValidator` issues a WARN (not FATAL — there are legitimate scenarios for an operator to override). The auto-materialized view always wins at runtime.

### Topology coverage by reuse, not duplication

Topology A: in-process command queue, no durability. Topology B/C: sequencer command log, durable.

The resolver and overlay run identically in every topology. The only topology-specific concern is the propagation channel, which is already abstracted in the existing `Transport` infrastructure. No new transport, no new persistence story, no new HA model — instrument groups inherit ADR 015's mechanisms verbatim.

For Topology C with multiple RFQ engines on different hosts, both engines tail the same log; each maintains its own resolver. Cross-process eventual consistency is bounded by the sequencer log's propagation latency budget (≤ 50ms p99). This is identical to how `MembershipService` propagates suspension events to multiple session processes today.

### Authorization

`VENUE_OPERATOR` for create / delete and for non-risk update. `RISK_ADMIN` may update risk-limit fields on existing groups (matches ADR 015's role grants for risk-limit changes elsewhere). `FIRM_ADMIN(firmId)` is never sufficient — instrument groups are venue-wide and cannot be scoped to a single firm without breaking the resolver semantics.

### Audit

The sequencer log is the audit source of truth, identical to ADR 015. Every group command carries `(principal, reason, wallClockNanos, sequenceNumber)`. Optional async projection to a JDBC audit table (probably the existing `config_audit` table with a `subject_kind = INSTRUMENT_GROUP` column) is left as a tech-design decision.

## Rationale

### Why groups instead of richer per-instrument config

Production venues trade thousands of instruments. Per-instrument configuration of schedules, dealer lists, and risk parameters is unmanageable. Every major venue uses some grouping concept (Xetra Trading Models, Euronext Trading Groups, CME Product Groups). [`architecture.md §8 OD-1`](../architecture.md) flagged this as the principal scalability gap; this ADR closes it.

### Why a separate service rather than folding into `InstrumentService`

ADR 015 establishes that entity services have section boundaries (Membership has firm/session/account; Instrument has list/halt/CRUD). Groups are conceptually one more entity type with their own lifecycle and authorization. Keeping `InstrumentGroupService` as a top-level service preserves the single-section-per-service boundary that makes authorization, audit, and listener subscriptions tractable.

The alternative — a `groupSection()` on `InstrumentService` — was rejected because:
- Group authorization differs from instrument authorization (groups are venue-only; instruments may be partially mutated by `RISK_ADMIN`).
- Group lifecycle is independent of any specific instrument.
- Consumer-facing event subscriptions for groups (`onGroupCreated`, etc.) belong on the entity that owns the lifecycle, not on a sibling.

### Why three-tier resolution rather than two

Three tiers (instrument → group → venue) preserve the existing per-instrument override mechanism (already in production in F-016 and F-011) while adding the group tier in between. Collapsing to two tiers (group → venue) would force every instrument-specific exception into a singleton group, defeating the point of grouping. Three tiers cover both the "everything in this group is the same" case and the "this one instrument is special" case without operational gymnastics.

### Why closed group-able field set

Open key/value groups are the typical tempting alternative; they collapse to "config-by-string" with no type safety, no validator, and no tooling support. ADR 015 chose typed keys for `SystemConfigService` for the same reason. Closed-set group fields preserve consumer ergonomics: every consumer knows the type of every value at compile time.

The marginal cost (a code change to add a field) is exactly proportional to the marginal benefit (a new consumer wiring path). It scales linearly and stays observable.

### Alternatives considered

- **Make group membership N:M (an instrument can be in many groups, with priority).** Rejected for v1 — added complexity without a clear use case from production venues. Multi-axis grouping is a v2 concern if real demand surfaces.
- **Resolve at write time, fan out on every group change.** Rejected — equivalent in correctness but rebuilds resolver state for every instrument in the group on every change, even when no consumer reads that field. The cached approach amortizes the cost.
- **Separate `InstrumentGroupAssignment` aggregate with its own command type.** Rejected — duplicates `UPDATE_INSTRUMENT` for no benefit; assignments are 1:1 with instruments.
- **Store group config in `SystemConfigService` under prefixed keys (e.g., `group.US_LARGE_CAP.rfq.quote-window`).** Rejected — strings the structure flat, loses entity-level operations (delete-all-fields-for-group), and forces every group-aware consumer to do prefix scans. Native group entity is cleaner.
- **External KV store (etcd, consul) for group state.** Rejected for the same reason ADR 015 rejected an external KV store: the sequencer log already exists, the propagation contract is well-understood, no new failure mode is introduced.

## Implementation

See [docs/system-design/features/033-instrument-groups/design.md](../../features/033-instrument-groups/design.md) for the domain model, service API, sequencer command shapes, resolver internals, YAML schema, error codes, and per-topology component diagrams.

## Status

Accepted (2026-04-30). Implementation begins under task T-0006; unblocks T-0012 and provides the foundation for per-group risk limits in F-018.
