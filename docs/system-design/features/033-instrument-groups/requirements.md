# Feature 033 — Instrument Groups: Requirements

> See [design.md](design.md) for design decisions and approach.

---

## Rules

### R-01 — Single group membership

Every instrument must be assigned to exactly one `InstrumentGroup`. Instruments without an explicit assignment fall into a venue-wide implicit `DEFAULT` group whose configuration values equal the venue defaults from `MarketProperties`. An instrument may not be assigned to multiple groups; multi-axis grouping is out of scope (see §Out of Scope).

### R-02 — Override resolution priority

For any group-able configuration field, the effective value for an instrument resolves in this order, returning the first non-absent value:

1. **Instrument-level override** — a value set directly on the `Instrument` record (existing per-instrument override mechanism).
2. **Group-level value** — the value set on the `InstrumentGroup` the instrument belongs to.
3. **Venue-level default** — the corresponding `SystemConfigService` `ConfigKey` default or `MarketProperties` value.

Resolution must produce a deterministic result; ties are impossible because each tier carries at most one value per field.

### R-03 — Mutability without restart

In every supported topology (A single-process, B multi-process single-host, C multi-machine), all of the following operations must complete intra-day without restart of any process and become visible across all consumer processes within the sequencer log's normal propagation latency budget (≤ 50ms p99 in B/C, immediate in A):

- Create, update, or delete an `InstrumentGroup`.
- Reassign an instrument from one group to another.
- Change the group's `defaultGroupId` (the implicit-DEFAULT group reference).

### R-04 — Consistent propagation across distributed RFQ engines

In Topology C, multiple RFQ engine processes may run on different hosts. Every running RFQ engine process must observe the same group definition and the same instrument-to-group assignment for any given instrument, modulo the in-flight log-tailing latency. No RFQ engine may serve an RFQ using stale group configuration after the change has been observed by a peer engine in the same machine cluster for longer than the propagation latency budget.

### R-05 — Ingress validation only

Group create / update / delete and instrument-to-group reassignment commands run through ingress validators on the originating process before the command is appended to the sequencer log. Replay consumers (other processes, restart recovery) trust validated commands and apply them unconditionally. This matches the contract established in ADR 015.

### R-06 — Reason field mandatory on every mutation

Every group create / update / delete and every instrument-to-group reassignment command must carry a non-blank `reason` string supplied by the operator at ingress. Mutations without a reason must be rejected at ingress (HTTP 400 / FIX BusinessReject).

### R-07 — Authorization

Group create / update / delete and instrument-to-group reassignment commands require the `VENUE_OPERATOR` role (per ADR 015 three-role model). `RISK_ADMIN` is sufficient when the only fields being mutated are risk-limit fields. `FIRM_ADMIN(firmId)` is never sufficient — instrument groups are venue-wide entities.

### R-08 — Group deletion preconditions

A group may be deleted only when no instrument is assigned to it. Attempting to delete a non-empty group must be rejected at ingress with code `GROUP_NOT_EMPTY`. The implicit `DEFAULT` group cannot be deleted.

### R-09 — Effective-config listener semantics

When a group's configuration changes, every instrument assigned to that group must, from the consumer's perspective, observe the change as an `onInstrumentEffectiveConfigChanged(instrumentId, fieldName, oldValue, newValue)` event — the consumer never has to inspect group identity to react. The same event fires when the instrument's `groupId` is reassigned and the effective value of any field changes as a result.

### R-10 — Hot-path resolution must be lock-free and allocation-free

Effective-config lookup on the matching and RFQ critical paths must be lock-free (no `synchronized`, no contended atomics) and allocation-free (no per-call boxing or map iteration that allocates). Group reassignment must not block in-flight RFQ stream evaluation or order matching.

### R-11 — Group-able field set is closed

The set of fields that may be carried at the group level is fixed and enumerated in design.md. New group-able fields are added by amending the spec; arbitrary key-value group config is not supported (preserves type safety, matches ADR 015's typed-key principle).

<!-- reviewer-prompt: Every rule must have a unique ID (R-01, etc.) and at least one AC below that verifies it. Rules stated with vague language ("should consider", "may want to") will be flagged as untestable. -->

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-1 | A `CREATE_INSTRUMENT_GROUP` command with a valid payload succeeds; the new group is observable via `InstrumentGroupService.findGroup(groupId)` on the originating process and on every other process tailing the command log. | Integration |
| AC-2 | A `CREATE_INSTRUMENT_GROUP` command with a duplicate `groupId` fails ingress validation with code `DUPLICATE_GROUP_ID`. | Unit |
| AC-3 | An instrument with no group-level override and no instrument-level override resolves any group-able field to the venue default from `MarketProperties` / `SystemConfigService`. | Unit |
| AC-4 | An instrument assigned to a group whose `rfqQuoteWindow` differs from the venue default resolves `rfqQuoteWindow` to the group value (R-02 tier 2). | Unit |
| AC-5 | An instrument with both a per-instrument override and a group-level value resolves to the per-instrument override (R-02 tier 1). | Unit |
| AC-6 | An `UPDATE_INSTRUMENT_GROUP` that changes `rfqQuoteWindow` causes `onInstrumentEffectiveConfigChanged` to fire for every instrument in that group; instruments with their own per-instrument override do not fire (the effective value did not change). | Integration |
| AC-7 | Reassigning an instrument from group A (window 30s) to group B (window 60s) causes the instrument's resolved `rfqQuoteWindow` to switch from 30s to 60s within the propagation latency budget. RFQ requests received before the switch use the old value; requests received after use the new. | Integration |
| AC-8 | An RFQ engine process started after a group was created replays the create command from the log and observes the group identically to a process that was running when the command was issued. | Integration |
| AC-9 | In Topology C with two RFQ engine processes on different hosts, both processes observe a group update within the propagation budget; an RFQ submitted to either engine after the update uses the new value. | System |
| AC-10 | `DELETE_INSTRUMENT_GROUP` on a group with at least one assigned instrument is rejected with code `GROUP_NOT_EMPTY`. | Unit |
| AC-11 | `DELETE_INSTRUMENT_GROUP` on the implicit `DEFAULT` group is rejected with code `IMMUTABLE_GROUP`. | Unit |
| AC-12 | Group create / update / delete without a `reason` field returns HTTP 400 / FIX BusinessReject with code `MISSING_REASON`. | Unit |
| AC-13 | A non-`VENUE_OPERATOR` (e.g., `FIRM_ADMIN(7)`) attempting to create a group is rejected with code `FORBIDDEN`. A `RISK_ADMIN` may update risk-limit fields on an existing group but is rejected when attempting to update non-risk fields. | Unit |
| AC-14 | After a process crash and restart, the surviving group definitions in the command log are replayed; the recovered process observes the same group set as a peer that did not crash. | Integration |
| AC-15 | Effective-config resolution on the RFQ hot path produces no allocations under JFR profiling (1M consecutive resolutions of 100 instruments across 10 groups). | Performance |
| AC-16 | `MarketConfigValidator` at startup rejects YAML with an `instrumentGroups[].groupId` that is referenced by `instruments[].groupId` but does not exist; rejects YAML where two groups share the same `groupId`. | Unit |
| AC-17 | A group YAML configuration with a field outside the closed group-able field set is rejected with code `UNKNOWN_GROUP_FIELD`. | Unit |
| AC-18 | A `SystemConfigService` consumer querying group state via the snapshot API at any moment sees a consistent snapshot — no torn reads of (group definition, instrument assignment) pairs. | Unit |
| AC-19 | Listener invocation on the command-drain thread does not allocate per-event (matches existing service contract); listener exception isolation matches `InMemorySystemConfigService.fireListeners`. | Unit |

<!-- reviewer-prompt: Each AC must be verifiable by the test type listed. "System handles correctly" is not testable. State the exact observable outcome. Every rule above must trace to at least one AC here. -->

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.instrument-groups[]` | List of group records | empty list | YAML-defined startup group set (each entry has `groupId`, `name`, optional `tradingSchedule`, `rfq`, `priceBand`, `riskLimits`, `sessionTypeEligibility` sub-records — see design.md §Domain Model) |
| `market.instrument-groups.default-group-id` | String, non-blank | `"DEFAULT"` | Implicit group ID used when an instrument has no explicit assignment. The DEFAULT group is auto-created at startup if absent and carries the venue defaults verbatim. |
| `market.instruments[].group-id` | String matching a group's `groupId`, or absent | absent (→ `DEFAULT`) | Per-instrument group assignment. Validated at startup to refer to a known group. |
| `market.instrument-groups.propagation-timeout-ms` | Long, ≥ 0 | 5000 | Ingress wait bound for `set` / `assign` futures (matches existing `SystemConfigService` `set` semantics). |

<!-- reviewer-prompt: Every configurable parameter must have a key name (dot-notation), the full set of valid values, a concrete default, and a description. Omitting the default will be flagged as a blocking gap. -->

## Edge Cases

- **Idempotent assignment.** Reassigning an instrument to the group it is already in is a no-op — the command is appended to the log (audit trail intact) but no listener fires because no effective value changes. (`UPDATE_INSTRUMENT` already supports idempotent updates; group reassignment is a special case.)
- **Idempotent group update.** Calling `UPDATE_INSTRUMENT_GROUP` with field values equal to the current group state is a no-op for listeners; the audit log still receives the command.
- **Listener fires only on effective change.** When a group field changes but every instrument in the group has an instrument-level override for that field, no `onInstrumentEffectiveConfigChanged` event fires (the group change was observed but did not affect the resolved value of any consumer-visible config).
- **Concurrent group update + instrument reassignment.** Two operators issue (a) `UPDATE_INSTRUMENT_GROUP` for group A and (b) `REASSIGN_INSTRUMENT` for instrument X from A to B. Sequencer log linearizes them; consumers see them in the same order on every process. The post-state is well-defined regardless of which lands first.
- **Group deletion with last instrument removal.** Removing the last instrument from a group does not auto-delete the group; the group remains with empty membership until explicitly deleted. (Auto-deletion would race with concurrent assignment.)
- **Per-instrument override removal.** Clearing a per-instrument override (instrument-level field set to null) demotes resolution to the group level; an `onInstrumentEffectiveConfigChanged` fires if the group value differs from the previous instrument-level value.
- **Implicit DEFAULT group at startup.** If YAML declares an explicit `DEFAULT` group, it must match the venue defaults exactly or `MarketConfigValidator` issues a WARN (not FATAL). Operators are not required to declare `DEFAULT`; if absent, the service auto-materializes it.
- **YAML startup ordering.** Group definitions must be loaded before instrument records during startup so that instrument-to-group reference validation works. `MarketConfigValidator` enforces this ordering by validating the full config in a single pass after binding.
- **Process restart mid-stream.** A crashed process replays the command log; reapplied group commands fire listeners on replay (`source = REPLAY`) per ADR 015's `ChangeSource` convention.

<!-- reviewer-prompt: Idempotency, boundary conditions, race conditions, error paths, state machine. -->

## Out of Scope (v1)

- **Multi-axis grouping** (an instrument belonging to multiple groups along orthogonal axes such as "asset class" + "liquidity tier"). v1 supports a single `groupId` per instrument. v2 may introduce typed group axes (e.g., `scheduleGroupId`, `riskGroupId`) if real operational need is established.
- **Group hierarchies / inheritance** (group A inherits from group B). v1 has a flat group set with three-tier resolution (instrument → group → venue). Hierarchy adds complexity without a clear use case in production venue tooling.
- **Per-group authorization** (FIRM_ADMIN scoped to a group's instruments). v1 keeps groups venue-wide and venue-operator-managed, matching production exchanges (group definitions are an operator concern, not a member concern).
- **Dynamic group selection** (groups computed at runtime from instrument metadata, e.g., "all stocks with ISIN starting US"). v1 uses static membership only; ad-hoc selection is a query-time concern.
- **Group-level FIX session affinity** (an LP only sees groups they are entitled to). Entitlement is handled today by `MembershipService` (firm/account), not by groups. Cross-cutting entitlement-by-group is deferred.
- **Per-group market-data segmentation** (separate market-data multicast channels per group). Out of scope until F-006 / F-013 surface a need.

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [F-011 RFQ Engine](../011-rfq-engine/_index.md) | RFQ engine consumes group-level `rfqQuoteWindow` and `rfqDealers` overrides. |
| [F-016 Market Phases & Auctions](../016-market-phases-auctions/_index.md) | TradingScheduler consumes group-level schedule overrides. |
| [F-018 Pre-Trade Risk Limits](../018-pre-trade-risk-limits/_index.md) | `LimitResolver` consumes group-level risk-limit overrides as a tier between per-instrument and venue-default. |
| [ADR 015 Configuration Service](../../system/decisions/015-config-service.md) | Reuses the four established infrastructure primitives: ingress validation, sequencer command log propagation, overlay-on-baseline reads, listener dispatch on command-drain thread. |
| [ADR 016 Instrument Groups](../../system/decisions/016-instrument-groups.md) | Cross-cutting decisions specific to this feature (membership cardinality, override resolution, group-able field set). |
