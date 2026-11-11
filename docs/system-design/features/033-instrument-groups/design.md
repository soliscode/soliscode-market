# Feature 033 — Instrument Groups: Design

## Summary

Introduce `InstrumentGroup` as a venue-wide entity that carries shared configuration for a set of instruments. Each instrument is assigned to exactly one group; effective configuration for any group-able field resolves three-tier (instrument → group → venue). Groups and assignments are mutable intra-day in all topologies (A/B/C, including distributed RFQ engines on different hosts) without process restart, by reusing the existing `SystemConfigService` infrastructure: ingress validation, sequencer command log for cross-process propagation, overlay-on-baseline reads, and listener dispatch on the command-drain thread (ADR 015). Effective-config resolution on the matching and RFQ hot paths uses pre-computed per-instrument resolved values cached in `InstrumentEffectiveConfig` records that are atomically replaced on group or assignment change — guaranteeing lock-free, allocation-free reads.

## Scope

**In scope:**

- A new `InstrumentGroupService` with create / update / delete operations and group-membership queries.
- An `InstrumentEffectiveConfigResolver` that exposes per-instrument resolved values for every group-able field, used by RFQ, matching, scheduler, and risk consumers.
- A closed enumerated set of group-able fields, listed under "Group-able field set" below.
- Sequencer command log propagation of group-create / group-update / group-delete / instrument-reassignment commands across all topologies.
- YAML startup binding under `market.instrument-groups[]` plus per-instrument `groupId` field.
- Listener events: `onGroupCreated`, `onGroupUpdated`, `onGroupDeleted`, `onInstrumentEffectiveConfigChanged`.
- Authorization following ADR 015's three-role model; `MarketConfigValidator` startup validation; audit via the command log.

**Out of scope:**

- Multi-axis grouping, group hierarchies, per-group authorization, dynamic group selection, per-group market-data segmentation, per-group FIX session affinity (see [requirements.md §Out of Scope](requirements.md#out-of-scope-v1)).
- The actual per-group risk-limit field schema is defined by F-018 once that feature lands; this feature provides the *mechanism* for any field to be group-able and the resolver API.

## Derivation Notes

| Question | Answer | Rationale |
|----------|--------|-----------|
| Is `InstrumentGroupService` a new top-level service, or a section of `InstrumentService`? | New top-level service. | Groups are venue-wide entities with their own lifecycle (create/update/delete) and authorization. Mixing them into `InstrumentService` would erode the per-section authorization boundary that ADR 015 established for membership. The new service shares all infrastructure (sequencer log, ingress, overlay) with the other three so the cost is low. |
| Membership cardinality (1:1 vs N:M)? | 1:1 (an instrument has exactly one `groupId`). | Matches `architecture.md §8 OD-1` and how production venues organize groups (Xetra Trading Models, Euronext Trading Groups, CME Product Groups). Multi-axis grouping is forecast as a v2 concern only if real operational need surfaces. 1:1 keeps resolution deterministic and resolver state trivially small. |
| Where is the assignment stored — on `Instrument` or as a separate `InstrumentGroupAssignment` record? | On `Instrument` as `groupId` field; reassignment uses existing `UPDATE_INSTRUMENT` command. | Reuses the existing instrument-mutation command and `onInstrumentUpdated` listener path. Avoids a fourth durable state machine. The trade-off (assignment changes count as instrument updates) is acceptable because consumers already subscribe to instrument updates. |
| Group-able field set — closed enumerated or open key/value? | Closed enumerated. | Matches ADR 015's `ConfigKey<T>` typed-key principle. An open key/value bag would erase type safety and force consumers to interpret strings. Adding a field is a one-line spec amendment. |
| Override resolution — explicit per-tier or merged at write-time? | Resolved at read-time via `InstrumentEffectiveConfigResolver`; the resolver caches per-instrument resolved snapshots that are atomically replaced on any input change. | Three-tier resolution is logically simple but the cache makes hot-path reads O(1) with no per-call allocation. Merged-at-write would require fanout to every instrument on every group change, which is correct but pre-computes work that the cache does lazily. |
| How does the resolver invalidate? | A single `volatile InstrumentEffectiveConfig` reference per instrument; replaced atomically when (a) the instrument's group assignment changes, (b) the group's config changes, or (c) the venue default changes for a group-able field. The rebuild runs on the command-drain thread before listeners fire. | Volatile-reference swap is the textbook lock-free read pattern. Rebuild runs on a serialized thread (the consumer's command-drain), so there's no rebuild race. Hot-path readers see either the old config or the new — never a torn value. |
| What about Topology C with multiple RFQ engine processes? | Each RFQ engine process tails the sequencer log independently and applies updates to its own local resolver. The log is the single ordering authority; all engines see the same command sequence. Propagation latency is the log-tail latency (≤ 50ms p99 budget per ADR 015). | Identical to the existing pattern for `MembershipService` and `SystemConfigService`. No new mechanism required. |
| Schedule for crash + recovery? | On startup, the process replays the sequencer log from the last snapshot position. Group commands are reapplied with `source = REPLAY` (existing `ChangeSource` enum). Listeners fire on replay, but most cache rebuilds are no-ops on a cold start (no prior state to compare). | Same recovery contract as ADR 015. |
| Should the implicit `DEFAULT` group be persisted in the log or auto-materialized at runtime? | Auto-materialized in memory only. It is never on the log. | The DEFAULT group's content is exactly the venue defaults — already represented elsewhere (`SystemConfigService` keys). Putting it on the log creates a stale-by-design copy. The resolver constructs an in-memory DEFAULT view from `MarketProperties` + `SystemConfigService` snapshot. |
| Listener semantics on resolution change? | Two listener types. `onGroupUpdated(groupId, oldGroup, newGroup)` for consumers that care about groups as entities (admin UI, audit dashboard). `onInstrumentEffectiveConfigChanged(instrumentId, fieldName, oldValue, newValue)` for consumers that care about instrument-level effective values (matching, RFQ, scheduler, risk). | Two-tier listener API matches the principle in ADR 015 (typed-per-lifecycle events, not generic streams). Most consumers only need the per-instrument event. |
| Does this introduce cross-process synchronization risk? | No. The resolver is local to each process; the only cross-process state is the command log itself, which is the canonical ordering authority. Two processes may briefly disagree on resolution while one is mid-tail; the worst-case window is the propagation budget (≤ 50ms p99). | Eventually-consistent across processes is the same model as every other `SystemConfigService` consumer. |

## Implementation Approach

### Domain model

```mermaid
classDiagram
    class InstrumentGroup {
        groupId: String
        name: String
        tradingSchedule: TradingScheduleConfig?
        rfqQuoteWindow: Duration?
        rfqDealers: Set~CompId~?
        priceBandParameters: PriceBandParams?
        riskLimits: RiskLimits?
        sessionTypeEligibility: Set~SessionType~?
        version: long
    }

    class Instrument {
        instrumentId: int
        symbol: String
        groupId: String
        instrumentLevelOverrides: Map~Field, Value~
        ...
    }

    class InstrumentEffectiveConfig {
        instrumentId: int
        groupId: String
        tradingSchedule: TradingScheduleConfig
        rfqQuoteWindow: Duration
        rfqDealers: Set~CompId~
        priceBandParameters: PriceBandParams
        riskLimits: RiskLimits
        sessionTypeEligibility: Set~SessionType~
        sourceTier: Map~Field, Tier~
    }

    InstrumentGroup "1" -- "0..*" Instrument : contains
    Instrument "1" -- "1" InstrumentEffectiveConfig : resolved
    InstrumentEffectiveConfig "0..1" --> "1" InstrumentGroup : references
```

The fields on `InstrumentGroup` are nullable; a null indicates "no override at the group level" and resolution proceeds to the venue tier. `sourceTier` on `InstrumentEffectiveConfig` is debug metadata recording which tier each field came from.

### Group-able field set (closed)

Each field resolves on its own, from the instrument's override (a `market.instruments[*]` key, or a
field of the admin API's `PATCH /admin/instruments/{id}`), else its group's (`market.instrument-groups.groups[*]`,
or the group service), else the venue's. The table lists the fields the resolver carries today.

| Field | Value | Instrument (tier 1) | Group (tier 2) | Venue (tier 3) | Read by |
|-------|-------|---------------------|----------------|----------------|---------|
| `TRADING_SCHEDULE_JSON` | schedule, as opaque JSON | `PATCH tradingScheduleJson` | `trading-schedule-json` | none | resolved only; the scheduler reads the instrument's settings |
| `RFQ_QUOTE_WINDOW` | duration | `rfq.quote-window` | `rfq-quote-window` | `market.rfq.quote-window.timer-seconds` | RFQ window strategy |
| `RFQ_DEALERS` | set of dealer CompIDs; an empty set counts as none | `rfq.dealers` | `rfq-dealers` | none | RFQ dealer lists, which put the instrument's `rfq_dealer_allowlist` rows between its own list and its group's, and apply `market.rfq.no-dealer-list` when there is none (T-0304) |
| `PRICE_BAND_JSON` | price-band parameters, as opaque JSON | `PATCH priceBandJson` | `price-band-json` | none | resolved only |
| `RISK_LIMITS` | risk limits (F-018 placeholder) | `PATCH riskLimits` | `risk-limits` | none | resolved only |
| `SESSION_TYPE_ELIGIBILITY` | set of trading modes | `PATCH sessionTypeEligibility` | `session-type-eligibility` | all | resolved only |
| `RFQ_QUOTE_WINDOW_TYPE` | TIMER, MIN_DEALER, REQUESTER_CLOSE or FIRST_RESPONSE (T-0161, T-0304) | `rfq.quote-window-type` | group service | `market.rfq.quote-window.default-type` | RFQ window strategy |
| `RFQ_MIN_DEALERS` | the MIN_DEALER window's threshold, quoting sessions (T-0161) | `PATCH rfqMinDealers` | group service | `market.rfq.quote-window.min-dealers` | RFQ window strategy |
| `PRICE_BASIS` | PER_UNIT or PERCENT_OF_PAR (T-0289) | `price-basis` | `price-basis` | PER_UNIT | the notional of pre-trade checks |
| `CONTRACT_MULTIPLIER` | 1 or more (T-0289) | `contract-multiplier` | `contract-multiplier` | 1 | the notional of pre-trade checks |
| `RFQ_QUOTE_PRESENTATION` | LIVE or SEALED (T-0303) | `rfq.quote-presentation` | `rfq-quote-presentation` | `market.rfq.quote-presentation` | RFQ engine |
| `RFQ_DEALERS_PER_REQUEST_MIN` | the fewest dealer firms an RFQ must reach, 1 or more (T-0311) | `rfq.dealers-per-request-min` | `rfq-dealers-per-request-min` | `market.rfq.dealers-per-request.min` (1) | RFQ engine's dealer selection |
| `RFQ_DEALERS_PER_REQUEST_MAX` | the most dealer firms an RFQ may name, from the minimum to `market.rfq.max-dealers` (T-0311) | `rfq.dealers-per-request-max` | `rfq-dealers-per-request-max` | `market.rfq.dealers-per-request.max` (`market.rfq.max-dealers`) | RFQ engine's dealer selection |
| `RFQ_DISCLOSURE` | the RFQ's disclosure model, FULL_DISCLOSURE, ANONYMOUS or POST_TRADE (T-0313) | `rfq.anonymization-strategy` | `rfq-anonymization-strategy` | `market.rfq.anonymization.strategy` (ANONYMOUS) | RFQ engine, when an RFQ opens |
| `RFQ_ANONYMOUS_MIN_DEALERS` | the fewest dealer firms an ANONYMOUS RFQ must reach, 1 to `market.rfq.max-dealers` (T-0313) | `rfq.anonymization-min-dealers` | `rfq-anonymization-min-dealers` | `market.rfq.anonymization.min-dealers` (1) | RFQ engine's dealer selection |
| `RFQ_DEALER_FEEDBACK` | what an RFQ's losing dealers learn when it trades, NONE, TRADED_AWAY, COVER or BEST (T-0314) | `rfq.dealer-feedback` | `rfq-dealer-feedback` | `market.rfq.dealer-feedback` (TRADED_AWAY) | RFQ engine, when an RFQ opens |
| `RFQ_SHOW_SIZE_TO_DEALERS` | whether an RFQ's invitations tell dealers the requested size, true or false (T-0312) | `rfq.show-size-to-dealers` | `rfq-show-size-to-dealers` | `market.rfq.show-size-to-dealers` (true) | RFQ engine, when an RFQ opens |
| `RFQ_MIN_QUOTE_SIZE` | the smallest size an RFQ's quote may state and an acceptance take, a whole number, 0 (none) or more (T-0358) | `rfq.min-quote-size` | `rfq-min-quote-size` | `market.rfq.min-quote-size` (0) | RFQ engine, when an RFQ opens |
| `RFQ_QUOTE_LIFE` | whether an RFQ quote's ValidUntilTime may fall after quoting closes, `PAST_CLOSE` or `END_AT_CLOSE` (T-0361) | `rfq.quote-life` | `rfq-quote-life` | `market.rfq.quote-life` (`PAST_CLOSE`) | RFQ engine, when an RFQ opens |

"Group service" means the field can be set on a group through the group service, but
`market.instrument-groups.groups[*]` has no key for it.

The two dealers-per-request bounds are checked on every change (R-05): an instrument create or
update, and a group create, update or delete, is refused if it would leave any instrument, whatever
its trading mode, with a bound below 1, a minimum above its maximum, a maximum above
`market.rfq.max-dealers`, or a minimum above 1 under a FIRST_RESPONSE window. Start-up refuses the
same. The default group can't be changed at runtime, so it needs no check of its own. T-0313 adds,
on the same changes: an anonymous minimum below 1 or above `market.rfq.max-dealers`, or above 1
under the ANONYMOUS model with a FIRST_RESPONSE window.

Adding a new group-able field is an amendment: declare the field, add it to the group, the
instrument's overrides, the resolved configuration and the resolver, and add a row to this table.

### Service API

```java
public interface InstrumentGroupService {
    // --- Group section ---
    Optional<InstrumentGroup> findGroup(String groupId);
    Collection<InstrumentGroup> allGroups();
    Set<Integer> instrumentsInGroup(String groupId);

    CompletableFuture<InstrumentGroup> createGroup(NewGroupRequest r, Principal who, String reason);
    CompletableFuture<InstrumentGroup> updateGroup(String groupId, GroupUpdate u, Principal who, String reason);
    CompletableFuture<Void> deleteGroup(String groupId, Principal who, String reason);

    // --- Effective-config queries (resolver façade) ---
    InstrumentEffectiveConfig effectiveConfig(int instrumentId);
    <T> T effectiveValue(int instrumentId, GroupableField<T> field);

    // --- Listener subscriptions ---
    void onGroupCreated(GroupCreatedListener listener);
    void onGroupUpdated(GroupUpdatedListener listener);
    void onGroupDeleted(GroupDeletedListener listener);
    void onInstrumentEffectiveConfigChanged(EffectiveConfigChangeListener listener);
}
```

Instrument reassignment goes through `InstrumentService.updateInstrument(id, InstrumentUpdate.withGroupId(newGroupId), ...)` — no new top-level command type required. The resolver listens to both `InstrumentService.onInstrumentUpdated` and `InstrumentGroupService.onGroupUpdated` to invalidate cached resolutions.

### Sequencer commands (Topology B/C)

Three new command types on the sequencer log:

| Command | Payload | Listener targets |
|---------|---------|------------------|
| `CREATE_INSTRUMENT_GROUP` | `groupId, name, tradingSchedule?, rfqQuoteWindow?, rfqDealers?, priceBandParams?, riskLimits?, sessionTypeEligibility?, principal, reason, wallClockNanos` | `InstrumentGroupRegistry`, `InstrumentEffectiveConfigResolver` |
| `UPDATE_INSTRUMENT_GROUP` | `groupId, fieldDelta (sparse map), principal, reason, wallClockNanos` | `InstrumentGroupRegistry`, `InstrumentEffectiveConfigResolver` (rebuilds cache for every instrument in this group), interested consumers |
| `DELETE_INSTRUMENT_GROUP` | `groupId, principal, reason, wallClockNanos` | `InstrumentGroupRegistry` |

Reassignment reuses `UPDATE_INSTRUMENT` (existing); the resolver listens to `onInstrumentUpdated` and rebuilds the cache for the affected instrument when `groupId` changed.

### Effective-config resolver internals

```
InstrumentEffectiveConfigResolver
├── ConcurrentHashMap<Integer, InstrumentEffectiveConfig> cache
├── onInstrumentUpdated(id, oldI, newI):
│      rebuild(id)
├── onGroupUpdated(groupId, oldG, newG):
│      for instrumentId in groupRegistry.instrumentsInGroup(groupId):
│          rebuild(instrumentId)
├── onSystemConfigChanged(groupableKey):
│      for every instrument: rebuild(id)   // rare; only when a venue-default key flips
└── rebuild(id):
       newConfig = resolve(id)             // walks instrument → group → venue
       oldConfig = cache.put(id, newConfig)
       fire onInstrumentEffectiveConfigChanged for each field that differs
```

`rebuild` runs on the consumer's command-drain thread (single-threaded per process). Hot-path reads use `cache.get(id)` followed by a field accessor — no locking, no allocation. The `volatile`-style atomicity comes from `ConcurrentHashMap.put` acting as a release on the new reference and `get` as an acquire, so readers see either the old `InstrumentEffectiveConfig` or the new — never a torn instance.

A consumer that needs only one field uses `effectiveValue(instrumentId, GroupableField.RFQ_QUOTE_WINDOW)`, which is a typed accessor that bypasses the full record (saves a chase pointer) and remains allocation-free.

### Authorization

| Operation | Required role(s) |
|-----------|------------------|
| `CREATE_INSTRUMENT_GROUP` | `VENUE_OPERATOR` |
| `UPDATE_INSTRUMENT_GROUP` (non-risk fields) | `VENUE_OPERATOR` |
| `UPDATE_INSTRUMENT_GROUP` (risk-limit fields only) | `RISK_ADMIN` or `VENUE_OPERATOR` |
| `DELETE_INSTRUMENT_GROUP` | `VENUE_OPERATOR` |
| Instrument-to-group reassignment via `UPDATE_INSTRUMENT` | `VENUE_OPERATOR` |
| Read-only queries | None (any authenticated principal) |

Per ADR 015, `VENUE_OPERATOR` subsumes `RISK_ADMIN`. `FIRM_ADMIN(firmId)` is never sufficient.

### YAML startup schema

```yaml
market:
  instrument-groups:
    default-group-id: DEFAULT
    propagation-timeout-ms: 5000
    groups:
      - group-id: US_LARGE_CAP
        name: "US Large Cap Equities"
        trading-schedule:
          opening-auction-collecting: "09:25"
          opening-auction-uncrossing: "09:30"
          closing-auction-collecting: "16:25"
          closing-auction-uncrossing: "16:30"
        rfq:
          quote-window: 30s
          dealers: [CLIENT2, CLIENT3]
        price-band:
          mode: PERCENT
          width-bps: 500
        session-type-eligibility: [ORDER_ENTRY, RFQ]
      - group-id: ETF
        name: "ETFs"
        trading-schedule:
          opening-auction-collecting: "09:15"
        rfq:
          quote-window: 60s
          dealers: [CLIENT2]
  instruments:
    - id: 1
      symbol: AAPL
      group-id: US_LARGE_CAP
    - id: 100
      symbol: SPY
      group-id: ETF
    - id: 200
      symbol: TEST    # no group-id → falls into implicit DEFAULT
```

`MarketConfigValidator` runs at startup:

1. Bind the YAML.
2. If `groups[]` is empty or no group has `group-id: DEFAULT`, auto-materialize the in-memory `DEFAULT` group from `MarketProperties` + `SystemConfigService` defaults.
3. Verify every `instruments[].group-id` matches a known `groupId` (or is absent → `DEFAULT`). Unknown reference → FATAL.
4. Verify no two groups share a `groupId`. Duplicate → FATAL.
5. Verify each group's fields are of the correct type per the closed group-able set. Unknown field → FATAL with `UNKNOWN_GROUP_FIELD`.
6. If a YAML-declared `DEFAULT` group has values different from the venue defaults, WARN (not FATAL — operator may have legitimate reasons).
7. Synthesise the initial overlay state and apply it to `InstrumentGroupService` and `InstrumentEffectiveConfigResolver` before any consumer reads.

## Data Flow

### Group update propagating to a distributed RFQ engine cluster (Topology C)

```mermaid
sequenceDiagram
    participant OP as Operator (REST)
    participant ADMIN as Admin Process
    participant SEQ as Sequencer
    participant LOG as Sequencer Log
    participant RFQ1 as RFQ Engine A (host A)
    participant RFQ2 as RFQ Engine B (host B)
    participant MD as Matching/Other Consumers

    OP->>ADMIN: PUT /admin/groups/US_LARGE_CAP {rfq.quoteWindow: 45s, reason}
    ADMIN->>ADMIN: Validate ingress (role, reason, schema)
    ADMIN->>SEQ: UPDATE_INSTRUMENT_GROUP command
    SEQ->>LOG: Append + assign sequence number
    LOG-->>RFQ1: command (drain thread)
    LOG-->>RFQ2: command (drain thread)
    LOG-->>MD: command (drain thread)
    Note over RFQ1, RFQ2: Both engines apply overlay update<br/>and rebuild cache for instruments in group<br/>independently
    RFQ1->>RFQ1: onGroupUpdated → rebuild cache → onInstrumentEffectiveConfigChanged
    RFQ2->>RFQ2: onGroupUpdated → rebuild cache → onInstrumentEffectiveConfigChanged
    SEQ-->>ADMIN: durable-on-log ack
    ADMIN-->>OP: 200 OK (CompletableFuture completes)
    Note over RFQ1, RFQ2: Both engines now resolve<br/>RFQ_QUOTE_WINDOW = 45s for affected instruments
```

Key properties:

- The sequencer log is the single ordering authority. `RFQ1` and `RFQ2` see the command in the same order they observe every other command.
- `CompletableFuture` returned by the operator's REST call completes on **durable log append**, not on per-process apply (matches ADR 015 contract). Cross-process visibility latency is bounded by the propagation budget.
- A new RFQ submitted to either engine *after* its drain thread observes the command uses 45s; a request received before observation uses 30s. There is a brief eventual-consistency window — never a torn value.
- A standby matching engine, audit projector, and the admin process itself all consume the same command from the same log.

### Instrument-to-group reassignment

```mermaid
sequenceDiagram
    participant OP as Operator
    participant ADMIN as Admin (InstrumentService)
    participant SEQ as Sequencer
    participant LOG as Sequencer Log
    participant CONS as Any consumer process

    OP->>ADMIN: PUT /admin/instruments/AAPL {groupId: ETF, reason}
    ADMIN->>ADMIN: Validate (role, reason, target group exists)
    ADMIN->>SEQ: UPDATE_INSTRUMENT command (groupId field changed)
    SEQ->>LOG: Append
    LOG-->>CONS: command (drain thread)
    CONS->>CONS: InstrumentRegistry applies update
    CONS->>CONS: onInstrumentUpdated fires
    CONS->>CONS: InstrumentEffectiveConfigResolver rebuilds cache for AAPL
    CONS->>CONS: onInstrumentEffectiveConfigChanged fires for each field that differs<br/>(rfqQuoteWindow: 30s → 60s, dealers: {CLIENT2,CLIENT3} → {CLIENT2}, etc.)
```

### Topology A (single-process) reduction

In Topology A, `Sequencer` is a trivial in-process sequence-number counter and the "log" is the in-process command queue. The data flow is identical but compresses into a single JVM. Listeners fire on the consumer thread that drains the in-process queue. No durability; group state is lost on restart.

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Create group with duplicate `groupId` | Reject at ingress; HTTP 409 / FIX BusinessReject; code `DUPLICATE_GROUP_ID` | Same shape as `MembershipService.createFirm` for a duplicate firm. |
| Update non-existent group | Reject at ingress; HTTP 404; code `UNKNOWN_GROUP_ID` | Symmetric. |
| Delete non-empty group | Reject at ingress; HTTP 409; code `GROUP_NOT_EMPTY`; body lists assigned instrument IDs | Operator must reassign or delist instruments first; auto-cascade was rejected as too dangerous. |
| Delete `DEFAULT` group | Reject at ingress; HTTP 409; code `IMMUTABLE_GROUP` | DEFAULT is auto-materialized; deleting it would orphan unassigned instruments. |
| Reassign instrument to unknown group | Reject at ingress; HTTP 400; code `UNKNOWN_GROUP_ID` | Validates target before append. |
| Missing or blank `reason` | Reject at ingress; HTTP 400; code `MISSING_REASON` | Audit discipline (matches ADR 015). |
| Authorization failure | HTTP 403; code `FORBIDDEN` | Same role mismatch shape as `SystemConfigService` 403s. |
| Unknown field in YAML group entry | FATAL at startup; `MarketConfigValidator` emits `UNKNOWN_GROUP_FIELD` with field name and group | Closed field set must be enforced. |
| Instrument YAML references unknown group | FATAL at startup; emits `UNKNOWN_GROUP_REFERENCE` | Catches typos before runtime. |
| Sequencer log append fails | `CompletableFuture` completes exceptionally; admin returns HTTP 5xx; no overlay change on any process | Log-first contract; consistent. |
| Process crash mid-drain | On restart, replay rebuilds the resolver cache; no special handling | Same recovery contract as ADR 015. |
| Listener throws on rebuild | Caught + logged on the drain thread; other listeners still fire; the cache update is considered applied | Matches `InMemorySystemConfigService.fireListeners` contract. |
| Two operators race on the same group update | Sequencer linearizes the two commands; the second update sees the post-state of the first via the resolver snapshot at validator time. Both succeed (or one fails validation, e.g., crossed-time schedule) | Standard sequencer-log linearization. |

## Component Wiring (per-topology)

### Topology A (single-process)

```mermaid
graph LR
    APP[market-app Spring context] --> IGS[InstrumentGroupService]
    APP --> IS[InstrumentService]
    APP --> IECR[InstrumentEffectiveConfigResolver]
    IS --> IECR
    IGS --> IECR
    SCS[SystemConfigService] --> IECR
    IECR --> RFQ[RfqEngine]
    IECR --> SCH[TradingScheduler]
    IECR --> RISK[LimitResolver]
    IECR --> PB[PriceBandValidator]
```

All components in one JVM; in-process command queue is the propagation channel.

### Topology B (multi-process, single host)

```mermaid
graph TD
    subgraph Admin Process
        ADMIN_REST[Admin REST]
        ADMIN_IGS[InstrumentGroupService overlay]
    end
    subgraph Sequencer Process
        SEQ[Sequencer]
        LOG[Command Log]
    end
    subgraph Matching Process
        M_IGS[InstrumentGroupService overlay]
        M_IECR[Resolver]
    end
    subgraph RFQ Process
        R_IGS[InstrumentGroupService overlay]
        R_IECR[Resolver]
    end
    subgraph MarketData Process
        MD_IGS[InstrumentGroupService overlay]
    end
    ADMIN_REST -->|UPDATE_INSTRUMENT_GROUP| SEQ
    SEQ --> LOG
    LOG --> ADMIN_IGS
    LOG --> M_IGS
    LOG --> R_IGS
    LOG --> MD_IGS
    ADMIN_IGS --> ADMIN_REST
```

Each process maintains its own overlay; the log is the propagation channel.

### Topology C (multi-machine, distributed RFQ)

```mermaid
graph TD
    OP[Operator]
    subgraph Host 1
        ADMIN[Admin Process]
        SEQ[Sequencer]
    end
    subgraph Host 2
        MATCH[Matching]
    end
    subgraph Host 3
        RFQ1[RFQ Engine A]
    end
    subgraph Host 4
        RFQ2[RFQ Engine B]
    end
    LOG[(Sequencer Log<br/>shared / replicated)]
    OP --> ADMIN
    ADMIN --> SEQ
    SEQ --> LOG
    LOG -.->|tail| MATCH
    LOG -.->|tail| RFQ1
    LOG -.->|tail| RFQ2
    LOG -.->|tail| ADMIN
```

`RFQ1` and `RFQ2` independently tail the log and maintain identical local state modulo tail latency.

## Open Questions

- **Does the `DEFAULT` group need an explicit identity at the protocol level**, or can absence-of-`groupId` mean DEFAULT? Current spec: explicit identity (`"DEFAULT"`) so admin tooling can render it consistently. Open to revisit if the explicit string introduces friction.
- **Should listener events fire in batch when many instruments are reassigned at once** (e.g., during a bulk YAML reload)? Current spec: per-instrument event, called sequentially on the drain thread. If profiling shows this is too chatty for large groups, a `onGroupMembersChanged(groupId, addedInstrumentIds, removedInstrumentIds)` event can be added without breaking existing listeners.
- **Per-group risk-limit field schema** (F-018 dependency): the `RiskLimits` shape is owned by F-018 and may not yet be finalized. This feature provides the *mechanism* for it to be group-able; the actual schema lands when F-018 implementation does. Implementation of T-0006 may defer the `riskLimits` field until F-018 is stable.
- **Audit projection table**: ADR 015 has an optional `config_audit` JDBC projection. Should group commands write to the same table or a separate `instrument_group_audit` table? Recommendation: same table with a `subject_kind = INSTRUMENT_GROUP` column, since operators audit "who changed what when" without caring about the kind. Decide during tech-design.
- **Symbol-versus-ID for instrument reference in admin UI**: Operators think in symbols, but the system identifies instruments by `int instrumentId`. The admin REST should accept either; the persisted command should record both. (Same convention as existing `AdminInstrumentRestController`.)
