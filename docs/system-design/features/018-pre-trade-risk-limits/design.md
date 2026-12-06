# Feature 018 — Pre-Trade Risk Limits: Design

## Summary

Feature 018 defines the accumulator infrastructure, identity registries, and limit configuration model that the session layer's pre-trade check rules (Feature 004, Rules N-1 through N-4 and N-2F) read and write. The design is entirely a session-layer concern: all stores live in `market-session`, are keyed on participant-level identities rather than session identities, and are never visible to the matching layer. Accumulators are updated synchronously on the session thread immediately upon receipt of a fill notification — before the corresponding `ExecutionReport` is dispatched — so that a subsequent order arriving on the same session sees the updated state. Limit configuration is resolved through a five-level precedence chain (account → participant → firm → instrument → global); at runtime, an operator may update firm or participant limits via the `RELOAD_RISK_CONFIG` admin command without restarting the process, provided the JDBC config source is in use. Persistence of accumulator state (for warm restart) is handled by an asynchronous write path shared with the audit trail, keeping the fill-notification path off the session-thread hot path while keeping in-memory values authoritative.

---

## Scope

**In scope:**
- `ParticipantRegistry` and `FirmRegistry`: structure, lifecycle, and instantiation conditions
- `AccountRegistry`: on-demand mapping from FIX Account string to compact account identity
- `PositionStore` and `FirmPositionStore`: structure, keying, concurrency model, initialization, and persistence
- `DailyVolumeStore` and `FirmDailyVolumeStore`: structure, keying, reset trigger, initialization, and persistence
- `OpenOrderTracker` and `FirmOpenOrderTracker`: structure, keying, update protocol, and initialization from `OrderContextStore`
- Five-level limit resolution order (account, participant, firm, instrument, global)
- Per-instrument position and daily volume limit overrides
- Startup validation of all configured limit values
- JDBC and YAML configuration sources and their behavioral equivalence
- Runtime limit reload (`RELOAD_RISK_CONFIG` admin command)
- Administrative position reset and daily volume reset (admin commands)
- Asynchronous accumulator persistence to JDBC tables
- End-of-day reset of `DailyVolumeStore` at market open
- Risk accumulator metrics exposed via the standard observability pipeline

**Out of scope:**
- Enforcement logic for individual limit rules — see [Feature 004 — Pre-Trade Checks](../004-pre-trade-checks/requirements.md) (Rules N-1 through N-4 and N-2F)
- Message rate throttling and order-to-trade ratio monitoring — see [Feature 027 — Rate Limiting](../027-rate-limiting/requirements.md)
- Kill switch activation — see [Feature 020 — Kill Switch](../020-kill-switch/requirements.md)
- Session recovery and `OrderContextStore` reconstruction — see [Feature 009 — Persistence](../009-persistence/requirements.md); Feature 018 consumes the result of that recovery to initialize `OpenOrderTracker`
- Admin API transport and routing — see [Feature 021 — Operator Admin API](../021-operator-admin-api/requirements.md); Feature 018 defines only the behavior of the commands routed to the session layer
- Async write mechanism (bounded buffer, flush thread) — shared with [Feature 028 — Order Audit Trail](../028-order-audit-trail/requirements.md)

---

## Derivation Notes

| Question | Answer | Rationale |
|----------|--------|-----------|
| Where do accumulators live? | Session layer (`market-session`) only; no accumulator state crosses the layer boundary to the matching layer | The constitution's layer isolation law forbids session-layer data from entering matching commands or matching state. Risk limits are a pre-trade concern resolved before `MatchingCommand` is produced. |
| How are accumulators keyed — by session or by participant? | By `participantId` (position, daily volume) or by `firmId` (firm-level aggregates); `OpenOrderTracker` is the sole exception, keyed per session | A participant may connect from multiple sessions simultaneously. Keying by session would allow limit circumvention by splitting flow across sessions. `OpenOrderTracker` remains session-scoped because it tracks per-session resting notional as defined by Feature 004 Rule N-2. |
| Are accumulator updates synchronous or asynchronous with respect to fill events? | Synchronous on the session thread: fill notification → update all affected accumulators → dispatch `ExecutionReport` | A subsequent order arriving on the same session thread must see the updated accumulator immediately. Async updates would introduce a window where a second order could be accepted against stale state. |
| How is concurrency handled when multiple sessions share the same `(participantId, instrumentId)` or `(firmId, instrumentId)` accumulator record? | Per-record lock (lock on the record object itself): both the pre-trade check read and the fill-notification write acquire the same lock | The session layer is not the matching hot path; brief contention on the same-firm, same-instrument fill record is negligible. A `LongAdder`-based sharding optimization is deferred until profiling confirms measurable contention. |
| How is the `RELOAD_RISK_CONFIG` command applied atomically? | A read-write lock guards each firm's limit set: the reload path acquires the write lock and replaces the entire limit set in one operation; the check path acquires the read lock | No order sees a partially-applied set of limits. Orders that read before the swap see old limits; orders that read after the swap see new limits. Neither causes incorrect behavior. |
| How is `OpenOrderTracker` initialized on restart? | By scanning `OrderContextStore` (fully reconstructed by Feature 009 before any order-entry message is accepted); all orders with status `Working` or `PartiallyFilled` contribute `price × leavesQty` to `restingNotional` | `OpenOrderTracker` is not separately persisted. Its source of truth on restart is the already-durable `OrderContextStore`, which eliminates a redundant persistence dependency. |
| How does the limit precedence chain distinguish "explicitly no limit" from "not configured"? | A zero value at any level means "no limit at this level; skip the check for this scope"; absence of a value means "inherit from the next level" | This allows an individual instrument (or participant) to be explicitly exempted from a limit without disabling the global default for all others. |
| What happens to async persistence writes when the write buffer is full? | The write is dropped and the `risk.persist.dropped-writes` metric is incremented; in-memory accumulator state remains authoritative | The in-memory store is always the authoritative value. A dropped write means the persisted value may undercount fills after a crash. Operators requiring strict crash recovery accuracy may configure `flush-interval-ms=0` to make writes synchronous. |
| Should `PositionStore` reset at end of day? | No. Positions are cumulative across trading days unless an operator performs an administrative reset. | Position limits represent aggregate exposure, not daily-only exposure. The `DailyVolumeStore` (not `PositionStore`) is the accumulator that resets at market open. |
| When is `FirmRegistry` instantiated? | Only when at least one firm-level feature is enabled (firm open exposure > 0, firm-level SMP enabled, or any per-firm config entry exists; firm rate limiting was removed in T-0375) | Instantiating `FirmRegistry` when no firm features are configured wastes memory and adds latency to every check path. If none of those conditions hold, all firm-level checks are no-ops. |
| How does the per-instrument limit override interact with the global default? | Per-instrument values are consulted after the global in the resolution chain (Rule CFG-2). A per-instrument value of zero means "no limit for this instrument" and stops resolution; it does not fall through to the global. | This is a strict override: per-instrument zero is an explicit opt-out, not an unset value. |
| How is the `DailyVolumeStore` reset coordinated with in-flight fills? | The reset is applied atomically per-record. A fill that arrives concurrently with the reset sees either the old day's total or the new day's total — never a partial state. | The per-record lock used for concurrency (see above) serializes the reset with any concurrent fill write on the same record. |

---

## Implementation Approach

- The session layer hosts all accumulator state. No accumulator data crosses the boundary to the matching layer.

- `ParticipantRegistry` is a map from `SenderCompID` to `ParticipantRecord`. It is populated at startup from either the YAML config or the JDBC config source (not both). It is the authoritative source for `participantId`, `firmId`, `accountId`, `suspended`, `killSwitchActive`, `authorizedSymbols`, and `role` for every connected session. It is not modified at runtime except through an administrative participant-suspension command (Feature 021 Rule AD-10).

- `FirmRegistry` is a map from `firmId` to `FirmRecord`. It is instantiated only when firm-level features are configured (Rule PI-2). When instantiated, it holds per-firm limit values that may be reloaded at runtime via `RELOAD_RISK_CONFIG`. It is never instantiated in Topology A if no firm configuration is present.

- `AccountRegistry` maps FIX Account strings (tag 1) to compact account identities. It is populated on first use: when an order arrives with a FIX Account field different from the participant's default account, the registry maps the string to an integer identity and reuses that identity for all subsequent lookups. The `(accountId, instrumentId)` keyed accumulators use this mapped identity.

- `PositionStore` is a concurrent map from `(accountId, instrumentId)` to a position record holding `longQty` and `shortQty`. Each record carries its own lock. Both the pre-trade check (read) and the fill-notification update (write) acquire the record lock. `FirmPositionStore` is keyed on `(firmId, instrumentId)` and updated by the same fill-notification path.

- `DailyVolumeStore` is a concurrent map from `(accountId, instrumentId)` to a daily volume record holding `dailyCumQty` and `dailyCumNotional`. Each record carries its own lock. `FirmDailyVolumeStore` is keyed on `(firmId, instrumentId)`. Both stores reset to zero at market open when `TradingScheduler` broadcasts the `ResetDailyCounters` signal.

- `OpenOrderTracker` is a per-session map from order identity to resting notional value, supporting a sum query for the current `restingNotional` and a count for `restingCount`. It is updated on order acceptance (add), fill (partial reduction), cancel, and expiry (full removal). `FirmOpenOrderTracker` aggregates across sessions for the same firm.

- The limit resolution chain is evaluated at pre-trade check time (Feature 004 enforcement points). The chain is: account-scoped limit → participant-scoped limit → firm-scoped limit → per-instrument limit → global default. A zero value at any resolved level terminates resolution and skips the check for that scope. An absent value at a level causes fall-through to the next level.

- At startup, limit values are loaded from the configured source (YAML or JDBC). Startup validation rejects negative values, logs warnings for asymmetric net position configuration, and logs warnings if gross position is less than the sum of net long and net short limits.

- For the JDBC config source, `RELOAD_RISK_CONFIG` (delivered to the session process via the admin API, Rule RL-ADMIN-1) triggers a reload of the `market_firm_config` and `market_participant_config` tables. The reload is atomic per-firm using a read-write lock. The reload does not reset any accumulator; it only changes limit thresholds.

- Administrative position reset (Rule RL-ADMIN-2) updates the in-memory `PositionStore` immediately and, if the JDBC source is active, updates the corresponding rows in `market_positions` atomically. The reset is logged as an admin audit event (Feature 021 Rule AD-14) with old and new values.

- Administrative daily volume reset (Rule RL-ADMIN-3) updates the in-memory `DailyVolumeStore` immediately and is logged as an admin audit event.

- Accumulator persistence (JDBC only) uses an asynchronous write path shared with the audit trail (Feature 028): fill notifications enqueue a write record to a bounded buffer; a background flush thread drains the buffer and upserts rows in the persistence tables. If the buffer is full, the write is dropped and the `risk.persist.dropped-writes` metric is incremented. In-memory values remain authoritative.

- `PositionStore` is initialized at startup: JDBC warm start reads `market_positions`; YAML / Topology A starts empty. `DailyVolumeStore` is initialized similarly, loading only rows whose `trading_date` matches the current date. `OpenOrderTracker` is initialized from `OrderContextStore` after session recovery completes. The session process does not accept order-entry messages until all stores are initialized.

- Metrics are updated on the session thread after each fill notification or order update, using off-heap counters consistent with the observability pipeline (Feature 010).

---

## Data Flow

### Pre-Trade Check Path (Order Arrival)

```mermaid
sequenceDiagram
    participant C as FIX Client
    participant FT as FIXTranslator
    participant PR as ParticipantRegistry
    participant LR as LimitResolver
    participant PS as PositionStore
    participant DV as DailyVolumeStore
    participant OT as OpenOrderTracker
    participant PTV as PreTradeValidator
    participant ML as Matching Layer

    C->>FT: NewOrderSingle
    FT->>PR: resolve participantId, firmId, accountId
    FT->>PTV: validate(order, participant, limits)
    PTV->>LR: resolve limit for each check (account then participant then firm then instrument then global)
    PTV->>OT: read restingCount, restingNotional for session (N-2)
    PTV->>PS: read longQty, shortQty for (accountId, instrumentId) (N-3)
    PTV->>DV: read dailyCumQty, dailyCumNotional for (accountId, instrumentId) (N-4)
    alt any limit breached
        PTV-->>FT: rejection reason
        FT-->>C: ExecutionReport (Rejected)
    else all checks pass
        FT->>ML: MatchingCommand
    end
```

### Post-Fill Update Path (Fill Notification Arrival)

```mermaid
sequenceDiagram
    participant ML as Matching Layer
    participant FT as FIXTranslator
    participant OT as OpenOrderTracker
    participant PS as PositionStore
    participant FPS as FirmPositionStore
    participant DV as DailyVolumeStore
    participant FDV as FirmDailyVolumeStore
    participant PW as PersistenceWriter
    participant C as FIX Client

    ML->>FT: MatchingEvent (PartialFill or Fill)
    FT->>OT: reduce restingNotional by fillPrice x fillQty (decrement restingCount if fully filled)
    FT->>PS: increment longQty or shortQty for (accountId, instrumentId) by fillQty
    FT->>FPS: increment longQty or shortQty for (firmId, instrumentId) by fillQty (if firmId non-zero)
    FT->>DV: increment dailyCumQty and dailyCumNotional for (accountId, instrumentId)
    FT->>FDV: increment dailyCumQty and dailyCumNotional for (firmId, instrumentId) (if firmId non-zero)
    FT->>PW: enqueue async persistence write (non-blocking, bounded buffer)
    FT-->>C: ExecutionReport (PartialFill or Fill)
```

### Cancel / Expiry Update Path

```mermaid
sequenceDiagram
    participant ML as Matching Layer
    participant FT as FIXTranslator
    participant OT as OpenOrderTracker
    participant C as FIX Client

    ML->>FT: MatchingEvent (Cancelled or Expired)
    FT->>OT: remove order (reduce restingNotional by leavesQty x price, decrement restingCount)
    Note over FT,OT: PositionStore and DailyVolumeStore are not affected by cancels or expiries
    FT-->>C: ExecutionReport (Cancelled or Expired)
```

### Market Open Reset Path

```mermaid
sequenceDiagram
    participant TS as TradingScheduler
    participant MM as MarketStateManager
    participant DV as DailyVolumeStore
    participant FDV as FirmDailyVolumeStore
    participant PW as PersistenceWriter

    TS->>MM: OPEN event (market open)
    MM->>DV: ResetDailyCounters (zero all records atomically per-record)
    MM->>FDV: ResetDailyCounters (zero all records atomically per-record)
    MM->>PW: enqueue async persistence reset (truncate market_daily_volume for today, JDBC only)
    Note over MM: Reset completes before first order of new session is accepted
```

### Runtime Config Reload Path

```mermaid
sequenceDiagram
    participant ADM as Admin Process
    participant ACH as AdminCommandHandler
    participant FR as FirmRegistry
    participant DB as JDBC Config Tables

    ADM->>ACH: RELOAD_RISK_CONFIG
    ACH->>DB: read market_firm_config and market_participant_config
    ACH->>FR: acquire write lock per firm, replace limit set atomically, release write lock
    ACH-->>ADM: AdminResponse (OK, records reloaded count)
```

---

## Published Totals with Several Gateways (T-0584, ADR 058)

Rule PT-1's design, in the session layer and around it:

- **The client block** (version 3) carries, beside the session's `counted`, what the gateway's `FirmOpenOrderTracker` holds for the order (`firmCounted`), whether `RestingOrderCounts` counted it for its firm (`restingCounted`), and the instrument's notional basis. `NewOrderBlocks` writes them after the checks, from `PreTradeValidator.firmCountedOf`, `restingCountedOf` and `notionalBasis`.
- **The replica** (`market-aggregation`'s `Totals`) keeps four tables, each split by producer: firms (open exposure, resting orders), positions by account and instrument, daily volumes by account, instrument and shard. They are in its checkpoint (format 4) and published by `TotalsPublisher` to each subscribing gateway without that gateway's own rows: changes every `market.aggregation.totals-interval`, a whole publication on a subscription or a gap.
- **The gateway** subscribes with `TotalsClient` (its own thread) and keeps `TotalsCopy`, which implements `market-api`'s `PublishedTotals`: per-key sums over the other producers in lock-free tables, read by the order-entry thread with no lock and no allocation. `PublishedTotalsGuard` holds the copy, `max-age` and `when-stale`; `PreTradeValidator.setPublishedTotals` gives it to the checks, which pass the others' values into `FirmOpenOrderTracker.tryReplaceOrder(..., others)`, `RestingOrderCounts.tryAdd(..., othersOfFirm)`, `PositionStore.checkLimits(..., extraLong, extraShort, ...)` and the daily-volume check (added to the order's own values).
- **The age** comes from each shard's `ShardFreshness` (`market-cluster`), kept by the cluster transport: when records reached the gateway, and when its own entries were sent and acknowledged, both in 1 ms slots on the gateway's monotonic clock, tied to the publication's place. With several gateways a gateway sends an alive entry to each shard at least every quarter of `max-age`.
- **Read-back** (`GatewayStateInstaller`, `ReadBackInstaller`) seeds the firm tracker, the suspended orders' resting counts and the own positions and daily volumes (Rule PT-2).

## Breach Levels (T-0587, ADR 059; the deciding replica, T-0588, ADR 060)

Rule BL-1's design. [ADR 059](../../system/decisions/059-breach-levels.md) has the decision, and [ADR 060](../../system/decisions/060-deciding-replica-lease.md) who decides on a matching cluster; their "As built" sections list where the build departs from them. The Java classes are in the module documents (`market-session`, `market-app`, `market-aggregation`, `market-cluster`).

```mermaid
sequenceDiagram
    participant D as Decider (the deciding replica)
    participant S as Each shard
    participant G as Every gateway
    participant R as Aggregation replica
    Note over D: holds the lease, producer 4094, epochs opened under its token
    Note over D: every 10 ms - evaluate each firm's limits from the log's totals
    D->>S: BREACH_LEVEL (firm, limit, bits, action, gap, operator limit, digest)
    Note over S: cancel-all or halt - each instrument cancels the firm's orders
    S->>G: breach record (session 0)
    S->>R: breach record (session 0)
    Note over G: firm's action = strongest over both limits and every shard
    Note over G: step 0 refuses, throttles, sweeps its own orders
    Note over D: no record from a shard in 1 s - send it again
```

- **The decider** evaluates each firm with levels on a thread that is never the order path. **On a matching cluster** it is the deciding aggregation replica (T-0588, ADR 060): one replica holds an etcd lease (`<prefix><region>/breach-decider`, its create revision the token); it opens its epochs in every shard as producer 4094 under that token, which fences any earlier holder, and a shard refuses an open under a lower token. It evaluates on the replica's applying thread every 10 ms, from the replica's totals (every producer's share, in log order) and the limits it read at its start (CFG-2; CFG-3's runtime changes do not reach it, #594); a thread of its own sends to the shards. **Off a cluster** it is the one session process, on a thread of its own every 10 ms, with its own count and CFG-3's changes. The comparison is exact (`total × 100` against `percent × limit`).
- **The command** states the whole state of one limit, so a repeat changes nothing but its cancels. It adds no field to the matching command; the fields it reuses are in [api-contracts.md](../../system/api-contracts.md) and the tech design.
- **Until reported.** The decider keeps, for each firm and limit, the state it last sent and which shards have reported it (a record of the shard stating it, taken after the send). A shard that has not reported it within 1 s is sent it again. A newer state replaces an older one for the shards still pending.
- **At its start** the decider reads back each shard's breach states and merges them: the union of the bits, the highest operator limit, the largest gap, when every shard's state is under its own list's digest. A state under another digest is held unchanged, the strongest one, until an operator releases it, and logged at WARN. On a cluster a holder takes up only once the replica has read, in every shard, past the fence record its own epoch opened: every state an earlier holder had applied is before it. A replica decides even with no levels set, so that it takes up, and can release, states the shards still hold from an earlier start.
- **Every gateway** keeps each shard's last breach record for each firm and limit, and applies the strongest action: Feature 020's step 0 gains one lock-free lookup of the firm's state. A firm at `cancel-all` or `halt` has the gateway's own suspended orders ended; one at `reject-new` or stronger is swept as a kill switch is (Feature 020, Rule KS-14).
- **The replica** keeps the breach states by shard in its state and checkpoint (format 5), and the read-back (protocol 4) carries them.
- **`BREACH_RELEASE`** goes to the session process. Off a cluster the decider there clears the limit's `operator` levels and sends the new state; with no level set it answers that there is nothing to release. **On a matching cluster** (T-0588) any gateway sends a `BREACH_RELEASE` command to shard 0 and answers that it was queued (202), or not (503). The shard echoes it (`BREACH_RELEASE_ACK`); the replica keeps it as shard 0's pending release for that firm and limit until a breach record of shard 0 names it; the holder applies each pending release once, and answers it with a state sent to shard 0 even when nothing changed. Every state it sends names the last release it applied (the command's `orderId`), so a new holder applies at its take-up exactly the releases no holder answered.

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Negative limit value in config at startup | Process fails to start with a descriptive error | A negative limit is always a misconfiguration; no valid interpretation exists. Failing fast prevents silent erroneous operation. |
| Asymmetric net position limits (one direction configured, the other absent) | WARN logged at startup; process starts | Asymmetric limits are operationally valid (e.g., long-only constraint). The warning alerts operators to an unusual configuration without blocking startup. |
| Gross position limit less than net-long plus net-short | WARN logged at startup; process starts | The gross limit becomes the binding constraint and the net limits will never independently fire. This is unusual but not invalid. |
| Firm-level limits configured but no session has a `firmId` | WARN logged; firm-level checks are no-ops | Firm config without any firm-affiliated sessions is a likely configuration mistake, but not a fatal one. |
| `RELOAD_RISK_CONFIG` when `market.config.source=YAML` | Admin command returns error response with explanatory text; no reload performed | YAML config source does not support runtime reload; the process must be restarted. Returning an error prevents operators from believing the reload succeeded. |
| `RELOAD_RISK_CONFIG` during high order flow | New orders arriving during reload see either old or new limits — never partial limits | The per-firm read-write lock ensures atomicity of the swap. Both outcomes are valid; no order is processed against an inconsistent limit set. |
| Position reset admin command while orders are resting | Reset is applied immediately to in-memory store and JDBC table; resting orders are not cancelled | The requirements explicitly declare this a declared limitation: the operator is responsible for ensuring consistency between position accumulators and resting orders. |
| Async persistence write buffer overflow | Write is dropped; `risk.persist.dropped-writes` metric incremented; in-memory accumulator unchanged | In-memory state is authoritative. The dropped write means persisted state may undercount fills after a crash. Operators requiring strict crash-recovery accuracy should configure synchronous persistence. |
| Warm start with undercounted persisted fills (crashed session with unflushed writes) | `PositionStore` initializes from persisted values, which may undercount | Declared limitation of the async persistence design. Documented in requirements Edge Cases. |
| `PositionStore` initialization incomplete at startup | Session process does not accept order-entry messages until initialization completes | Accepting orders before the store is ready would allow limit circumvention on the first order after restart. |
| `OpenOrderTracker` records an order identity not present in `OrderContextStore` on startup | Should not occur if `OrderContextStore` reconstruction (Feature 009) is correct; if it does, the entry is skipped and a WARN is logged | Defensive handling of an inconsistency that should not arise in correct recovery. |
| Fill notification for an order not in `OpenOrderTracker` (e.g., order expired before fill event processed) | Entry is skipped; no update to `OpenOrderTracker` | The order is no longer resting; the omission is correct. |
| Admin position reset or daily volume reset on YAML config source | Command returns an error indicating JDBC is required for persistence; in-memory update still proceeds if the command targets the in-memory store | For Topology A (no JDBC), the reset is accepted for the in-memory store but cannot be persisted. The response distinguishes success of the in-memory reset from the absence of persistence. |

---

## Open Questions

- None.
