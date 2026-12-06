# Feature 018 — Pre-Trade Risk Limits: Requirements

> See [design.md](design.md) for design decisions and approach.

---

## Overview

Feature 018 defines the **accumulator state tracking infrastructure** and **limit configuration model** for cumulative risk limits enforced in the session layer. The individual enforcement rules (position checks, notional checks, exposure checks, daily volume checks) are defined in [Feature 004](../004-pre-trade-checks/requirements.md) Rules N-1 through N-4 and N-2F. Feature 018 governs the data stores that those rules read and write, the lifecycle of those stores (initialization, reset, EOD persistence), the configuration model (how limits are stored, resolved, and updated at runtime without restart), and the participant/firm identity registry that connects sessions to accounts and firms.

Rate limiting is defined in [Feature 027](../027-rate-limiting/requirements.md). Feature 018 does not duplicate those rules.

---

## Rules

### Rule RL-SCOPE-1 — Scope of Feature 018

Feature 018 defines the following concerns:

1. **Participant identity registry** — mapping sessions to participants, accounts, and firms.
2. **Accumulator data stores** — `PositionStore`, `DailyVolumeStore`, `OpenOrderTracker`, and `FirmOpenOrderTracker`: their structure, initialization, update protocol, reset trigger, and concurrency model.
3. **Limit configuration model** — how per-instrument, per-participant, and per-firm limits are stored, resolved, overridden, and updated at runtime.
4. **Per-instrument position limits** — limits scoped to a specific instrument rather than applied globally across all instruments.
5. **Runtime limit updates** — how an operator modifies a limit value without restarting the process.
6. **Accumulator initialization on startup** — how each store is populated when the session process starts (cold start vs. warm start from a persisted snapshot).
7. **End-of-day reset** — which accumulators reset at market open and the mechanism used to reset them.

Feature 018 does not re-define the enforcement logic for any individual rule. Enforcement points remain as specified in Feature 004.

---

### Rule PI-1 — Participant Identity Registry

`ParticipantRegistry` maps each `SenderCompID` (FIX session identifier) to a `ParticipantRecord` containing:

| Field | Type | Description |
|-------|------|-------------|
| `participantId` | integer | Stable integer identity for this participant across sessions |
| `firmId` | integer | Firm identity; zero if no firm affiliation |
| `accountId` | integer | Default account for this participant; may be overridden per-order by FIX Account field (tag 1) |
| `suspended` | boolean | Whether this participant is currently suspended |
| `killSwitchActive` | boolean | Whether kill switch is active |
| `authorizedSymbols` | set of symbol strings | If non-empty, the set of instrument symbols this participant may trade |
| `role` | enum | `REQUESTER`, `DEALER`, or `BOTH` — governs RFQ participation |

A `participantId` is distinct from a session identity. A single participant may log on from multiple sessions (multiple `SenderCompID` values mapped to the same `participantId`). All accumulators that track participant-level state (position, daily volume) are keyed on `participantId`, not `SenderCompID`.

`ParticipantRegistry` is populated at startup from the configured config source (see Rule CFG-1). It is the authoritative source for participant-to-firm and participant-to-account mappings used by all accumulator lookups.

### Rule PI-2 — Firm Registry

`FirmRegistry` maps each `firmId` to a `FirmRecord` containing:

| Field | Type | Description |
|-------|------|-------------|
| `firmId` | integer | Stable integer identity for the firm |
| `firmName` | string | Human-readable firm name for logging and admin responses |
| `memberParticipantIds` | set of integers | All `participantId` values belonging to this firm |
| `maxFirmOpenExposure` | long | Per-firm aggregate open exposure limit; zero = no limit for this firm |
| `maxOrderNotional` | long | Per-firm per-order notional cap, in currency × 10,000 (Rule NV-1); zero = no limit for this firm |
| `maxNetLongPosition` | long | Per-firm aggregate net long position limit; zero = not configured |
| `maxNetShortPosition` | long | Per-firm aggregate net short position limit; zero = not configured |
| `maxGrossPosition` | long | Per-firm aggregate gross position limit; zero = not configured |
| `maxDailyNotional` | long | Per-firm daily traded notional limit, in currency × 10,000 (Rule NV-1); zero = not configured |
| `maxDailyQty` | long | Per-firm daily traded quantity limit; zero = not configured |

When a session's `SenderCompID` maps to a participant with a non-zero `firmId`, firm-level accumulators (`FirmOpenOrderTracker`, `FirmPositionStore`, `FirmDailyVolumeStore`) are also maintained for that firm. Sessions with no `firmId` (zero) are not subject to firm-level checks.

`FirmRegistry` is instantiated if any of the following is configured: `market.pre-trade.max-firm-open-exposure > 0`, `market.pre-trade.firm-level-smp=true`, or any per-firm configuration entry exists. If none of those conditions hold, `FirmRegistry` is not instantiated and all firm-level checks are skipped as no-ops.

### Rule PI-3 — Account-Level Scoping

Position limits and daily volume limits are checked at three scopes, in order of precedence (most specific wins when multiple limits are configured):

| Scope | Key | Description |
|-------|-----|-------------|
| Per-account-per-instrument | `(accountId, instrumentId)` | Most granular; specific account trading a specific instrument |
| Per-participant-per-instrument | `(participantId, instrumentId)` | Participant across all their accounts on one instrument |
| Per-firm-per-instrument | `(firmId, instrumentId)` | All participants at the firm on one instrument |

When an order arrives with a FIX Account field (tag 1) different from the participant's default account, the `AccountRegistry` maps the FIX Account string to a compact `accountId` (populated on first use, consistent with the domain model). The `(accountId, instrumentId)` scope uses this mapped `accountId`.

If no account-scoped limit is configured for a given `(accountId, instrumentId)` pair, the participant-scoped limit applies. If no participant-scoped limit is configured, the firm-scoped limit applies. If none is configured at any scope, the check is skipped for that scope.

---

### Rule NV-1 — Notional: Units, Basis and Overflow (T-0289)

Every notional limit (`max-order-notional`, `max-open-exposure`, `max-firm-open-exposure`, `max-daily-notional`) and every notional the venue tracks is in **currency × 10,000**, whatever the price scale: $10,000,000 is 100,000,000,000.

- **An order's or fill's notional** is `|quantity × price| × contract-multiplier`. It is divided by 100 when the instrument's price basis is `PERCENT_OF_PAR`, and truncated. Under `PERCENT_OF_PAR` the price is a percent of face value and the quantity is face value: $1,000,000 face at 99.5 is $995,000.
  - `price-basis` (`PER_UNIT` by default, or `PERCENT_OF_PAR`) and `contract-multiplier` (1 by default; 1 or more) are set per instrument (`market.instruments[*]`, or at runtime with `PATCH /admin/instruments/{id}`) or per instrument group (`market.instrument-groups.groups[*]`). The instrument's own value wins, then its group's, then the default.
- **What price an order counts at:**
  - a priced order: its price;
  - a stop order without a price: its stop price;
  - a market order: its reference price, the highest it can fill at. For a buy that is the collar's upper bound when the market-order collar is on (its reference plus the width), otherwise the best ask, otherwise the last trade. For a sell it is the best bid, otherwise the last trade.
  - A market order with no reference price is handled by `market.pre-trade.market-order-notional.no-reference`. Before T-0289 a market order counted as 0 and passed every notional limit.
    - `REJECT` (the default) refuses it while any notional limit applies: `"No reference price for the market order's notional"`, `OrdRejReason=3`. Real venues refuse a market order until a price exists.
    - `MAX_PRICE` counts it at the instrument's max price, the most it can fill at, and refuses it when the instrument has none.
    - `ALLOW` counts it as 0.
  - With the reference-price store configured (`market.session.reference-price`), the seeded previous close is the last trade until the first trade of the day, so MOO orders before the open count at it.
- **Overflow:** the product is computed in 128 bits, so a notional that fits is exact even when `quantity × price` alone would not fit 64 bits. A notional that does not fit exceeds every limit, so the order is refused (fails closed). Running totals saturate at the largest value rather than wrap, so a total can never turn negative and let orders through.

### Rule PS-1 — PositionStore Structure

`PositionStore` maintains cumulative fill totals per `(accountId, instrumentId)` pair. For each pair it tracks:

| Field | Description |
|-------|-------------|
| `longQty` | Total quantity bought and filled since inception (or since last administrative reset) |
| `shortQty` | Total quantity sold and filled since inception (or since last administrative reset) |
| `netQty` | `longQty - shortQty` (derived; not stored separately) |
| `grossQty` | `longQty + shortQty` (derived; not stored separately) |

`PositionStore` is updated from `MatchingEvent` fill notifications received in the session layer. Every partial fill and full fill event increments the appropriate counter immediately upon receipt, before the corresponding `ExecutionReport` is dispatched to the client. Only executed (filled) quantity counts; resting quantity is not counted toward position.

`PositionStore` is **not** reset at market open or market close. Positions are cumulative across trading days unless an operator performs an administrative reset (see Rule RL-ADMIN-2).

A separate `FirmPositionStore` aggregates position across all participants sharing the same `firmId`. `FirmPositionStore` is keyed on `(firmId, instrumentId)` and updated by the same fill notification path as `PositionStore`.

### Rule PS-2 — PositionStore Initialization

On session-process startup, `PositionStore` is initialized as follows:

1. **JDBC config source:** `PositionLoader` reads the `market_positions` table, which persists `(accountId, instrumentId, longQty, shortQty)` rows. These rows are written by `PositionPersister` on each fill notification. The store is fully populated before the first `NewOrderSingle` is accepted.
2. **YAML config source (Topology A):** `PositionStore` starts empty. No persistence is provided in Topology A. Position limits cannot reflect fills from prior sessions.
3. **Cold start (JDBC, no prior data):** Empty store; position is zero for all pairs.

The session process must not accept order-entry messages until `PositionStore` initialization completes. Initialization completion is logged at INFO level.

### Rule PS-3 — PositionStore Concurrency

`PositionStore` may be written by multiple session threads concurrently (one per connected FIX session) when multiple sessions share the same participant or firm. Each `(accountId, instrumentId)` record is independently synchronized (lock on the record object). Reads for the pre-trade check and writes from fill notifications use the same lock. Starvation under typical session counts (< 100 sessions per firm) is not expected; a future optimization using `LongAdder`-based sharding is deferred until profiling confirms contention is measurable.

### Rule PS-4 — Per-Instrument Position Limits

Position limits may be configured at per-instrument granularity in addition to the global defaults:

| Limit | Global config key | Per-instrument config key |
|-------|-------------------|--------------------------|
| Net long | `market.risk.max-net-long-position` | `market.instruments[*].risk.max-net-long-position` |
| Net short | `market.risk.max-net-short-position` | `market.instruments[*].risk.max-net-short-position` |
| Gross | `market.risk.max-gross-position` | `market.instruments[*].risk.max-gross-position` |

Per-instrument limits override the global default for that instrument. A per-instrument value of zero means no limit for that instrument, regardless of the global default.

If neither per-instrument nor global limit is configured for a given scope, the position check is skipped for that scope.

---

### Rule DV-1 — DailyVolumeStore Structure

`DailyVolumeStore` maintains daily cumulative fill totals per `(accountId, instrumentId)` pair. For each pair it tracks:

| Field | Description |
|-------|-------------|
| `dailyCumQty` | Total filled quantity since market open |
| `dailyCumNotional` | Total filled notional since market open, in currency × 10,000 on each instrument's basis (Rule NV-1) |

`DailyVolumeStore` is updated from `MatchingEvent` fill notifications in the same fashion as `PositionStore`. Both quantity and notional are updated on each partial fill and full fill event.

A separate `FirmDailyVolumeStore` aggregates daily volume across all participants sharing the same `firmId`. `FirmDailyVolumeStore` is keyed on `(firmId, instrumentId)`.

### Rule DV-2 — DailyVolumeStore Reset

Both `DailyVolumeStore` and `FirmDailyVolumeStore` reset to zero at market open. The reset is triggered by the `TradingScheduler` broadcasting a `ResetDailyCounters` signal on the `MarketStateManager` OPEN event (consistent with Feature 004 Rule N-4). The reset occurs before the first order of the new trading session is accepted.

In Topology A (in-memory only), the reset is applied in-process. In Topology B/C, the reset is also applied to the persisted `market_daily_volume` table: all rows for today are deleted and replaced with zero-initialized rows.

**Per-record locking during reset:** The reset sweep iterates over each `(accountId, instrumentId)` record and zeroes it under the same per-record lock used by fill-notification writes (consistent with Rule PS-3). This ensures that each individual record transitions atomically from its prior-day value to zero: a fill arriving concurrently with the reset either writes to the old-day total (if it acquires the lock before the reset sweeps that record) or writes to the zeroed new-day total (if the reset sweeps the record first). No fill is split or lost; each fill's contribution is entirely in one day or the other.

**Bounded inconsistency window:** During the sweep, records that have been reset and records that have not yet been reset coexist in the store. This window is bounded by the time to iterate all records (proportional to the number of active `(accountId, instrumentId)` pairs). An order arriving during the sweep may see a mix of zero and non-zero values across different instruments; this is acceptable because the reset occurs before the market opens for new orders (the reset completion is a precondition for accepting the first `NewOrderSingle` of the new session — see above). In the administrative reset path (Rule RL-ADMIN-3), the same per-record locking applies but the store may be live; the bounded inconsistency window is an accepted v1 limitation for the administrative reset case.

### Rule DV-3 — DailyVolumeStore Initialization

On session-process startup, `DailyVolumeStore` is initialized as follows:

1. **JDBC config source:** `DailyVolumeLoader` reads the `market_daily_volume` table for the current trading date. Only rows whose `trading_date` matches the current date are loaded. Rows from prior dates are ignored.
2. **YAML config source (Topology A):** `DailyVolumeStore` starts empty. Fills from prior sessions in the same process run are not recovered.
3. **Cold start (JDBC, no rows for current date):** Store starts empty; no prior fills for today.

---

### Rule OE-1 — OpenOrderTracker Structure

`OpenOrderTracker` maintains per-session running totals of resting order notional and count:

| Field | Description |
|-------|-------------|
| `restingCount` | Number of orders currently resting (working or partially filled) for this session |
| `restingNotional` | Sum of `price × leavesQty` for all resting orders for this session |

`OpenOrderTracker` is per-session (not per-participant or per-firm). When a new order is accepted, `restingCount` is incremented and `restingNotional` increases by the order's notional (Rule NV-1). When a fill event arrives, `restingNotional` is reduced by `fillPrice × fillQty`. When a cancel or expire event arrives, the order's remaining notional is removed entirely. The `restingCount` decreases when an order is fully filled, cancelled, or expired.

`FirmOpenOrderTracker` aggregates open exposure across all sessions belonging to the same firm. It is keyed on `firmId` and maintained by the same fill/cancel/expire event path.

### Rule OE-2 — OpenOrderTracker Initialization

On session-process startup, `OpenOrderTracker` is initialized from the session layer's `OrderContextStore` (rebuilt from persistent storage per Feature 009). All orders present in `OrderContextStore` with status `Working` or `PartiallyFilled` are counted. The `restingNotional` is computed as `price × leavesQty` for each such order.

Initialization must complete before the first order message is accepted on the recovered session.

---

### Rule PT-1 — Published Totals with Several Gateways (T-0584, ADR 058)

On a matching cluster with more than one gateway (`market.session.gateways` above 1), each gateway's stores count only its own sessions, so the rules that cross a session also count the other gateways' shares, which the aggregation replicas publish:

| Rule | What the gateway adds to its own count |
|------|-----------------------------------------|
| N-2F (firm open exposure) | the other gateways' open exposure of the firm |
| R-2, firm layer (firm resting orders) | the other gateways' resting orders of the firm |
| N-3 (position) | the other gateways' quantities bought and sold for the account and instrument |
| N-4 (daily volume) | the other gateways' daily quantity and notional for the account and instrument |

- A replica keeps these totals split by gateway, from the shards' output and the values each gateway wrote into an order's client block (what its firm tracker and firm resting count counted, and the notional basis it applies). Two replicas at the same places hold the same totals.
- The gateway's own share is exact, including what it has sent and that is not yet in the output. The others' share is as of the last publication.
- **Age (R11):** the copy's age is the larger of the time since the last publication taken and how long each shard has been known to be past the publication's place. Past `market.session.firm-totals.max-age` (1 s by default), `market.session.firm-totals.when-stale` applies: `reject` (default) rejects an order that adds exposure (a new order, or a replace that raises its quantity or price) when N-2F or R-2's firm layer applies with a limit to a firm that has a session on another gateway, or N-3 or N-4 applies with a limit to its account, with the text "Firm-wide totals are older than the bound"; `continue` checks against the copy as it is. An order to which none of these applies is not affected, and nor is a cancel.
- **Overshoot (R6):** a firm traded from several gateways can pass N-2F or R-2's firm limit only by what the other gateways admitted while its copy was behind, at most `max-age` (and a quarter) plus the time their entries take to reach the log. N-3 and N-4 count fills, as on one gateway: the copy adds only the other gateways' fills that a check misses during its age.
- An exact firm-wide limit needs all of a firm's sessions on one gateway.
- With one gateway, or off a cluster, nothing is published and the rules count the gateway alone.

### Rule PT-2 — The Gateway's Own Share After a Restart (T-0584)

On a matching cluster, a gateway reads its state back from a replica at every start and takeover (ADR 056). Since T-0584 the read-back also seeds the firm open-exposure tracker (from each open order's block, suspended orders included), the resting-order counts of suspended orders, and the gateway's own positions and daily volumes (the replica's rows of its producer). So Rules PS-2 and DV-3 hold on a cluster without the JDBC persistence, for every fill in the shards' logs (an RFQ trade, which has no log entry until T-0310, is not read back).

### Rule PT-3 — The Venue-Wide Resting Total Stays per Gateway (T-0587, ADR 059 §7)

On a matching cluster with several gateways, R-2's venue layer (`market.pre-trade.max-venue-resting-orders`) counts the gateway's own sessions only. The venue can hold up to the number of gateways times that number. The bound for each shard is its engine's order pool: a shard refuses an order when its pool is full. The venue layer is not published (Rule PT-1) and has no breach levels (Rule BL-1). *(user: "Per gateway, stated")*

### Rule BL-1 — Breach Levels of the Firm-Wide Limits (T-0587, ADR 059)

What passing a firm-wide limit does is set as a list of levels. [ADR 059](../../system/decisions/059-breach-levels.md) has the full decision.

- **Two limits have levels:** firm open exposure (N-2F) and firm resting orders (R-2's firm layer). Each has a list of up to 8 levels.
- **A level** has:
  - `at`: a threshold, as a percentage (1 to 1,000) of the firm's resolved limit (Rule CFG-2). The level is set when the firm's total is **above** `at` % (strictly). A firm with no resolved limit for the rule has every level of it cleared.
  - `action`, from the weakest to the strongest:
    - `alert`: a WARN line, a counter, a gauge, and a record in the shards' output;
    - `throttle`: at most one request that is not a cancel per `gap` (1 ms to 60 s) for the firm, on each gateway;
    - `reject-new`: new orders and replaces of the firm are refused; cancels go through;
    - `cancel-all`: as `reject-new`, and the firm's open orders are cancelled in every shard, and its suspended orders on every gateway;
    - `halt`: every request of the firm is refused, cancels too, and its orders are cancelled as for `cancel-all`.
  - `release`: `auto` (for `alert` and `throttle` only), with `release-below`, a percentage below `at`: the level ends when the total is at or below it. Or `operator`: the level ends only when an operator releases it (`BREACH_RELEASE`), or when the firm's limit is raised above the highest limit under which any active `operator` level of that limit was set and the total is at or below the level's `at` of the new limit. A fall of the total with the limit unchanged is not a release. A level released while the total is still above its `at` is set again at the next evaluation.
- **The firm's action** is the strongest over its two limits' active levels. A release of one limit never ends an action the other limit holds.
- **Today's check stays:** an order that would take the firm above 100 % of its limit is still rejected on its own (`EXCEEDS_LIMIT`). A level at or above 100 % is set only by what passed the limit anyway: the overshoot of Rule PT-1, or a lowered limit.
- **Off by default** *(user)*: with no list set, no level is ever set and the venue behaves as before. A list is set for each limit for the whole venue; a firm's own list replaces the venue's whole, and an empty one turns that limit's levels off for the firm. The lists are read at start only.
- **Start checks:** levels in ascending, distinct `at`; `release-below` below `at`; `gap` in range and set on `throttle` only; `auto` on `alert` and `throttle` only. A fault refuses the start.
- **One decider:** levels are entered and left by one process, never on the order path. **On a matching cluster it is the deciding aggregation replica** (T-0588, ADR 060): one replica holds an etcd lease, and as producer 4094 it fences the previous holder in each shard, so only the latest holder's commands are applied. It evaluates each firm's total from the shards' logs (the replica's totals, every producer's share) every 10 ms, with the limits and lists it read at its start. **Elsewhere** it is the one session process, which evaluates its own count every 10 ms. The decider sends the whole state of a limit to every shard when it changes, and every gateway applies what the shards report. While no replica holds the lease no level is set or released; levels in force stay in force. A runtime limit change (Rule CFG-3) on a gateway does not reach a deciding replica until it restarts (#594 will carry it).
- **An operator's release on a matching cluster** (`BREACH_RELEASE`) is accepted by any gateway that admin reaches and queued for shard 0's log, where the deciding replica reads and applies it; the answer says it was queued (HTTP 202), or that it could not be (503). A release still pending when the lease moves is applied by the next holder. On an orchestrated cluster no admin path reaches a gateway yet (#594).
- **Refusals:** see [api-contracts.md](../../system/api-contracts.md) ("Kill switch and breach-level refusals"). The refusal is part of Feature 020's step 0.
- **On a matching cluster** a level holds on every gateway and across a gateway's restart, from the shards' records (Feature 020, Rule KS-13). Off a cluster it starts empty at a restart.
- **Throttle is per gateway:** with several gateways a firm may send one request per `gap` on each.
- **An example profile, after Eurex:** above 80 % `alert` (auto, at or below 75 %), above 90 % `throttle` 500 ms (auto, at or below 85 %), above 100 % `reject-new` (operator), above 110 % `cancel-all` (operator):

  ```
  market.risk.breach-levels.firm-open-exposure[0].at=80
  market.risk.breach-levels.firm-open-exposure[0].action=alert
  market.risk.breach-levels.firm-open-exposure[0].release=auto
  market.risk.breach-levels.firm-open-exposure[0].release-below=75
  market.risk.breach-levels.firm-open-exposure[1].at=90
  market.risk.breach-levels.firm-open-exposure[1].action=throttle
  market.risk.breach-levels.firm-open-exposure[1].gap=500ms
  market.risk.breach-levels.firm-open-exposure[1].release=auto
  market.risk.breach-levels.firm-open-exposure[1].release-below=85
  market.risk.breach-levels.firm-open-exposure[2].at=100
  market.risk.breach-levels.firm-open-exposure[2].action=reject-new
  market.risk.breach-levels.firm-open-exposure[2].release=operator
  market.risk.breach-levels.firm-open-exposure[3].at=110
  market.risk.breach-levels.firm-open-exposure[3].action=cancel-all
  market.risk.breach-levels.firm-open-exposure[3].release=operator
  ```

---

### Rule CFG-1 — Configuration Sources

All `market.risk.*` and `market.participants[<firmId>].*` configuration values can be sourced from:

| Source | Config key | Description |
|--------|------------|-------------|
| `YAML` | `market.config.source=YAML` | Static YAML file; suitable for development and single-session deployments |
| `JDBC` | `market.config.source=JDBC` | `market_firm_config` database table; enables runtime updates without restart |

When `market.config.source=JDBC`, YAML `market.participants` entries are ignored. When `market.config.source=YAML`, the `market_firm_config` table is not read.

Both config sources must produce identical behavior for the same limit values. The source is a deployment choice, not a behavioral one.

### Rule CFG-2 — Limit Resolution Order

When a limit value is needed for a given order, the system resolves it using the following precedence (most specific value wins):

1. Per-account override in `market.accounts[<accountId>].*` (highest precedence)
2. Per-participant override in `market.participants[<participantId>].*`
3. Per-firm override in `market.participants[<firmId>].*` (or `market_firm_config` table)
4. Per-instrument override in `market.instruments[*].risk.*`
5. Global default in `market.risk.*` (lowest precedence)

A value of zero at any level means "no limit at this level; do not fall through to the next level." Absence of a value at a level (not configured) means "fall through to the next level." This distinguishes "explicitly unlimited" (zero) from "not specified" (absent).

### Rule CFG-3 — Runtime Limit Update via Admin API

When `market.config.source=JDBC`, an operator may update a firm's or participant's limit values at runtime by modifying the `market_firm_config` or `market_participant_config` table and issuing a `RELOAD_RISK_CONFIG` admin command (see Rule RL-ADMIN-1). The session process reloads the affected rows without process restart.

When `market.config.source=YAML`, runtime limit updates are not supported. The process must be restarted to apply new limit values.

The admin command is routed directly to the session process (not through the sequencer), because risk-limit configuration is a session-layer concern and does not affect the matching layer.

### Rule CFG-4 — Startup Validation

At startup, the session process validates all configured limit values:

- Any limit value that is negative is a configuration error; the process fails to start.
- If `market.risk.max-net-long-position` is configured without `market.risk.max-net-short-position` (or vice versa), a WARN is logged but the process starts (asymmetric limits are operationally valid).
- If `market.risk.max-gross-position` is configured and is less than `market.risk.max-net-long-position + market.risk.max-net-short-position`, a WARN is logged (the gross limit is the binding constraint and the net limits may never fire).
- If firm-level position or notional limits are configured but `FirmRegistry` is not instantiated (because no firm-id is configured for any session), the firm-level limits are ignored and a WARN is logged.

---

### Rule RL-ADMIN-1 — Runtime Config Reload

The `RELOAD_RISK_CONFIG` admin command instructs the session process to reload firm and participant limit values from the `market_firm_config` and `market_participant_config` tables (JDBC only). The reload is atomic per-firm: the new limit values for a firm are applied together, not one field at a time.

The reload does not reset any accumulator (PositionStore, DailyVolumeStore, OpenOrderTracker). It only changes the limit thresholds against which existing accumulator values are compared for future orders.

| Admin channel | Trigger |
|---------------|---------|
| REST | `POST /admin/risk/reload-config` |
| FIX | `UserRequest (35=BE)`, `UserRequestType=30` (vendor: ReloadRiskConfig) |

The admin process routes this command directly to the target session process (Rule AD-3 in Feature 021: session-layer-only state change). Response: `AdminResponse` with `status=OK` and a payload listing how many firm and participant records were reloaded.

### Rule RL-ADMIN-2 — Administrative Position Reset

> **Not built** (checked in T-0584): no admin command resets positions or daily volumes (RL-ADMIN-3 neither). On a matching cluster such a reset must go through the shards' logs, so that the replicas' totals and every gateway apply it alike: T-0589.

An operator may reset the position accumulators for a specific `(accountId, instrumentId)`, `(participantId, instrumentId)`, or `(firmId, instrumentId)` scope to a specified value (typically zero) via an admin command. This is used for end-of-settlement corrections, error recovery, and onboarding new limits after a trade bust.

| Admin channel | Trigger |
|---------------|---------|
| REST | `POST /admin/risk/positions/reset` with JSON body specifying scope and values |
| FIX | Not supported (too complex for FIX field encoding) |

The reset is applied immediately to the in-memory store. If `market.config.source=JDBC`, the corresponding rows in `market_positions` are also updated atomically.

A position reset does not cancel any resting orders. The operator is responsible for ensuring consistency between position accumulators and any resting orders.

All position reset operations are logged as admin command audit events (Feature 021 Rule AD-14) with the old and new values.

### Rule RL-ADMIN-3 — Daily Volume Reset

An operator may reset the `DailyVolumeStore` for a specific scope to zero, independently of the scheduled market-open reset. Use cases include: error recovery after a trade bust (Feature 029), and correcting stale data after a crash.

| Admin channel | Trigger |
|---------------|---------|
| REST | `POST /admin/risk/daily-volume/reset` with JSON body specifying scope |

The reset is applied immediately and is logged as an admin audit event.

---

### Rule INS-1 — Instrument-Scoped Limits Summary

The following limits support per-instrument configuration, in addition to global defaults:

| Limit type | Per-instrument config key |
|-----------|--------------------------|
| Net long position | `market.instruments[*].risk.max-net-long-position` |
| Net short position | `market.instruments[*].risk.max-net-short-position` |
| Gross position | `market.instruments[*].risk.max-gross-position` |
| Daily qty | `market.instruments[*].risk.max-daily-qty` |
| Daily notional | `market.instruments[*].risk.max-daily-notional` |
| Open exposure | `market.instruments[*].risk.max-open-exposure` |

Per-instrument values follow the same precedence model as Rule CFG-2: a zero value means "explicitly no limit for this instrument," and absence means "inherit from the next level."

---

### Rule PERSIST-1 — Accumulator Persistence (JDBC)

When `market.config.source=JDBC`, the following tables persist accumulator state:

| Table | Keyed on | Updated on | Used for |
|-------|----------|------------|---------|
| `market_positions` | `(account_id, instrument_id)` | Each fill event | PositionStore warm start |
| `market_daily_volume` | `(account_id, instrument_id, trading_date)` | Each fill event | DailyVolumeStore warm start |
| `market_firm_positions` | `(firm_id, instrument_id)` | Each fill event | FirmPositionStore warm start |
| `market_firm_daily_volume` | `(firm_id, instrument_id, trading_date)` | Each fill event | FirmDailyVolumeStore warm start |

Writes to these tables are asynchronous (off the session-thread hot path), using the same async write path as the audit trail (Feature 028). A bounded write buffer absorbs bursts. If the buffer overflows, the write is dropped and a WARN metric (`risk.persist.dropped-writes`) is incremented; accumulator state in memory remains authoritative.

`OpenOrderTracker` state is not persisted to a separate table; it is reconstructed from `OrderContextStore` on restart (Rule OE-2).

### Rule PERSIST-2 — Topology A (No Persistence)

In Topology A (single-process, in-memory), no accumulator persistence tables are used. `PositionStore` and `DailyVolumeStore` start empty on each process start. Operators deploying Topology A must be aware that position and daily volume limits are not enforced across process restarts.

---

### Rule METRICS-1 — Risk Accumulator Metrics

The following metrics are exposed via the standard observability pipeline (Feature 010):

| Metric | Type | Description |
|--------|------|-------------|
| `risk.position.net-long` | Gauge per `(participantId, instrumentId)` | Current net long position |
| `risk.position.net-short` | Gauge per `(participantId, instrumentId)` | Current net short position (absolute value) |
| `risk.position.gross` | Gauge per `(participantId, instrumentId)` | Current gross position |
| `risk.daily-volume.qty` | Gauge per `(participantId, instrumentId)` | Current daily filled quantity |
| `risk.daily-volume.notional` | Gauge per `(participantId, instrumentId)` | Current daily filled notional |
| `risk.open-exposure.notional` | Gauge per session | Current resting notional sum |
| `risk.firm.position.gross` | Gauge per `(firmId, instrumentId)` | Firm-level gross position |
| `risk.firm.open-exposure` | Gauge per firmId | Firm-level resting notional sum |
| `risk.persist.dropped-writes` | Counter | Dropped async persistence writes |
| `risk.limit.breach` | Counter per rule ID | Limit check failures (incremented on each rejection) |
| `session.breach-levels.firms` | Gauge per `action` | The firms at each breach-level action, on every gateway (Rule BL-1) |
| `session.breach-levels.refused` | Counter per `action` | The requests refused under each breach-level action, on every gateway |
| `session.breach-levels.decided` | Counter per `action` and `change` (`set`, `released`) | The levels the decider set and released, on the one session process off a cluster |
| `aggregation.decider.decided` | Counter per `action` and `change` (`set`, `released`) | The same, on a matching cluster's deciding replica (T-0588); with `aggregation.decider.holder`, `.fenced`, `.take-ups` and `.wrong-version` |

Metrics are updated on the session thread after each fill notification or order update. Off-heap counters are used for hot-path gauges (consistent with NFR N-03 and Feature 010 conventions).

---

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-018-01 | PositionStore incremented by fill quantity on each partial fill and full fill event | Unit |
| AC-018-02 | PositionStore not incremented by resting order quantity | Unit |
| AC-018-03 | PositionStore.longQty increments on buy fill; shortQty increments on sell fill | Unit |
| AC-018-04 | PositionStore.netQty = longQty − shortQty correctly derived for all fill sequences | Unit |
| AC-018-05 | FirmPositionStore aggregates fills from two sessions sharing same firmId | Unit |
| AC-018-06 | Session with no firmId does not update FirmPositionStore | Unit |
| AC-018-07 | DailyVolumeStore.dailyCumQty resets to zero at market open | Integration |
| AC-018-08 | DailyVolumeStore.dailyCumNotional resets to zero at market open | Integration |
| AC-018-09 | FirmDailyVolumeStore resets to zero at market open | Integration |
| AC-018-10 | JDBC warm start: PositionStore loads correct longQty and shortQty from market_positions | Integration |
| AC-018-11 | JDBC warm start: DailyVolumeStore loads only rows for current trading_date | Integration |
| AC-018-12 | OpenOrderTracker.restingCount increments on order accepted; decrements on fill-to-completion | Unit[^018-lifecycle] |
| AC-018-13 | OpenOrderTracker.restingNotional decreases by fillPrice × fillQty on each partial fill | Unit[^018-lifecycle] |
| AC-018-14 | OpenOrderTracker.restingNotional decreases by remaining leavesQty × price on cancel | Unit[^018-lifecycle] |
| AC-018-15 | FirmOpenOrderTracker aggregates resting notional across two sessions sharing same firmId | Unit[^018-firm-cr] |
| AC-018-EXPREL-1 | OpenOrderTracker exposure released and reusable after FILL, CANCEL, or REJECT terminal event | Unit[^018-lifecycle] |
| AC-018-EXPREL-2 | FirmOpenOrderTracker running sum recomputed correctly on cancel/replace (delta up, delta down, breach rollback) | Unit[^018-firm-cr] |

[^018-lifecycle]: `OpenOrderTrackerLifecycleTest` (Phase 5.1) — `shouldReleaseExposureWhenOrderFullyFilled`, `shouldReleaseExposureWhenOrderCancelled`, `shouldReleaseExposureWhenOrderRejectedAfterAdd`, `shouldTrackExposureCorrectlyAcrossMixedLifecycle`, `shouldNotChangeExposureWhenAddRejectedDueToLimit`. Existing parameter-edge coverage in `OpenOrderTrackerTest`.
[^018-firm-cr]: `FirmOpenOrderTrackerCancelReplaceTest` (Phase 5.1) — `should_recomputeRunningSum_when_replaceLowersNotional`, `should_recomputeRunningSum_when_replaceRaisesNotionalWithinLimit`, `should_leaveRunningSumUnchanged_when_replaceBreachesLimit`, `should_releaseFullExposure_when_replacedOrderIsCancelled`, `should_handleInterleavedReplaceAndCancel_acrossOrders`.
| AC-018-16 | Per-instrument limit overrides global default; order accepted at global level but rejected at per-instrument level | Unit |
| AC-018-17 | Per-instrument limit of zero: check skipped for that instrument regardless of global default | Unit |
| AC-018-18 | Limit resolution: account-level override takes precedence over participant-level; participant-level takes precedence over firm-level; firm-level takes precedence over global | Unit |
| AC-018-19 | JDBC config source: RELOAD_RISK_CONFIG admin command updates firm limit without process restart; subsequent orders use new limit | Integration |
| AC-018-20 | YAML config source: RELOAD_RISK_CONFIG admin command returns error indicating JDBC required | Unit |
| AC-018-21 | Position reset admin command: in-memory PositionStore updated; JDBC market_positions row updated | Integration |
| AC-018-22 | Position reset does not cancel any resting orders | Integration |
| AC-018-23 | Daily volume reset admin command: DailyVolumeStore set to zero for specified scope | Integration |
| AC-018-24 | Startup validation: negative limit value causes process to fail to start with descriptive error | Unit |
| AC-018-25 | FirmRegistry not instantiated when no firm-level feature is configured; firm-level checks are no-ops | Unit |
| AC-018-26 | Multiple sessions for same participant: fills from both sessions update shared PositionStore correctly; concurrent updates produce correct totals | Concurrency |
| AC-018-27 | Topology A: PositionStore starts empty on process start; no error | Unit |
| AC-018-28 | Topology A: RELOAD_RISK_CONFIG and position reset admin commands return appropriate error | Unit |
| AC-018-29 | Async persistence write dropped (buffer full): risk.persist.dropped-writes metric incremented; in-memory accumulator value unchanged | Unit |
| AC-018-30 | risk.position.net-long metric reflects current PositionStore value after fills | Unit |
| AC-018-31 | risk.limit.breach counter incremented on each limit rejection | Unit |
| AC-018-32 | OpenOrderTracker initialization on restart correctly counts resting orders from OrderContextStore | Integration |
| AC-018-33 | Global limit absent, per-instrument limit configured: only per-instrument limit applies | Unit |
| AC-018-34 | Both global and per-instrument limit configured: per-instrument takes precedence | Unit |
| AC-018-35 | Account-level accumulator updated when order uses FIX Account field (tag 1) different from participant default account | Unit |
| AC-018-36 | Breach levels (Rule BL-1): each action set above its `at` and not at it; `auto` cleared at `release-below` and not between it and `at`; `operator` held after the total falls, cleared by `BREACH_RELEASE` and by a raised limit, set again if still above; a firm's list replacing the venue's; the start checks' refusals | Unit |
| AC-018-37 | Breach levels on the order path: `reject-new` and `cancel-all` refuse new orders and replaces and pass cancels; `halt` refuses cancels too; `throttle` refuses a request inside the gap; the firm's action is the strongest over both limits and every shard | Unit |
| AC-018-38 | Breach levels on a cluster with two gateways: both refuse, then cancel the firm's orders; a level holds across gateway 2's restart; the deciding replica's lease moves, and the new holder decides and applies an operator's release from shard 0's log, which ends the level on both (T-0588) | System |
| AC-018-39 | With no level set, no `BREACH_LEVEL` is sent and no request is refused for a breach level | Unit |

---

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.risk.max-net-long-position` | long >= 0 | none (disabled) | Global default maximum net long position per participant per instrument |
| `market.risk.max-net-short-position` | long >= 0 | none (disabled) | Global default maximum net short position per participant per instrument |
| `market.risk.max-gross-position` | long >= 0 | none (disabled) | Global default maximum gross position per participant per instrument |
| `market.risk.max-daily-qty` | long >= 0 | none (disabled) | Global default maximum daily filled quantity per participant per instrument |
| `market.risk.max-daily-notional` | long >= 0 | none (disabled) | Global default maximum daily filled notional per participant per instrument |
| `market.risk.max-open-exposure` | long >= 0 | none (disabled) | Global default maximum resting notional per session |
| `market.risk.max-firm-open-exposure` | long >= 0 | 0 (disabled) | Global default maximum resting notional aggregated across all sessions for a firm |
| `market.instruments[*].risk.max-net-long-position` | long >= 0 | none (inherits global) | Per-instrument net long position limit; 0 = explicitly no limit for this instrument |
| `market.instruments[*].risk.max-net-short-position` | long >= 0 | none (inherits global) | Per-instrument net short position limit |
| `market.instruments[*].risk.max-gross-position` | long >= 0 | none (inherits global) | Per-instrument gross position limit |
| `market.instruments[*].risk.max-daily-qty` | long >= 0 | none (inherits global) | Per-instrument daily quantity limit |
| `market.instruments[*].risk.max-daily-notional` | long >= 0 | none (inherits global) | Per-instrument daily notional limit |
| `market.instruments[*].risk.max-open-exposure` | long >= 0 | none (inherits global) | Per-instrument open exposure limit |
| `market.participants[<firmId>].max-net-long-position` | long >= 0 | none (inherits global) | Per-firm net long position limit; 0 = no limit for this firm |
| `market.participants[<firmId>].max-net-short-position` | long >= 0 | none (inherits global) | Per-firm net short position limit |
| `market.participants[<firmId>].max-gross-position` | long >= 0 | none (inherits global) | Per-firm gross position limit |
| `market.participants[<firmId>].max-daily-qty` | long >= 0 | none (inherits global) | Per-firm daily quantity limit |
| `market.participants[<firmId>].max-daily-notional` | long >= 0 | none (inherits global) | Per-firm daily notional limit |
| `market.participants[<firmId>].max-firm-open-exposure` | long >= 0 | none (inherits global) | Per-firm open exposure limit; 0 = no limit for this firm regardless of global |
| `market.risk.breach-levels.firm-open-exposure` | list of levels (`at`, `action`, `gap`, `release`, `release-below`), at most 8 | none (off) | The venue's breach levels of N-2F (Rule BL-1). Read at start; acted on by the decider |
| `market.risk.breach-levels.firm-resting-orders` | list of levels, at most 8 | none (off) | The same, for R-2's firm layer |
| `market.risk.breach-levels.firms.<firmId>.<limit>` | list of levels | the venue's list | A firm's own list for a limit, replacing the venue's whole; empty turns that limit's levels off for the firm |
| `market.risk.persist.write-buffer-size` | integer >= 1 | `10000` | Capacity of the async persistence write buffer (entries) |
| `market.risk.persist.flush-interval-ms` | integer >= 1 | `500` | Maximum delay between fill event and persistence write in milliseconds |

---

## Edge Cases

- **Accumulator updated before ExecutionReport dispatched:** The fill-notification write to `PositionStore` and `DailyVolumeStore` occurs before the corresponding `ExecutionReport` is sent to the client. A subsequent order arriving on the same session thread sees the updated accumulator.
- **Fill from an order submitted before position limit was configured:** The fill still updates the accumulator. The limit is checked only at order submission time; post-submission fills always update accumulators regardless of current limit state.
- **Position reset while orders are resting:** The reset does not cancel resting orders. If a participant's position is reset to zero while they have filled positions, subsequent fills will count from the reset value. The operator must decide whether to also cancel resting orders.
- **DailyVolumeStore reset during an active fill sequence:** The reset is applied atomically per-record. A fill that arrives concurrently with the reset either fully counts in the old day's total or fully counts in the new day's total; never split.
- **Warm start with fills from a prior crashed session:** If the crashed session did not flush all fill writes before crashing, the persisted `market_positions` may undercount fills. This is a declared limitation of the async persistence design. Operators requiring strict position accuracy on crash recovery should use `flush-interval-ms=0` (synchronous persistence) at the cost of hot-path latency.
- **FirmRegistry instantiated but no sessions have a firmId:** Firm-level checks are evaluated but find no matching firm; all firm checks are no-ops. No error.
- **Per-instrument limit zero with global limit configured:** The zero overrides the global. The instrument-level check is skipped regardless of the global value; this allows individual instruments to be exempt from position limits without disabling the global limit.
- **Account-level scope and participant-level scope both configured for same `(key, instrument)`:** Account-level takes precedence (Rule CFG-2). The participant-level check is not evaluated.
- **RELOAD_RISK_CONFIG during a period of high order flow:** The reload is atomic per-firm using a read-write lock. New orders arriving during reload either see the old limits (if they read before the swap) or the new limits (if they read after the swap). No order sees a partially-applied set of limits.
- **No fill events received before market open reset:** `DailyVolumeStore` resets to zero; this is a no-op if no fills occurred. No error.
- **Topology A crash and restart:** `PositionStore` and `DailyVolumeStore` start empty. Position limits will not reflect any fills from the prior session. This is a declared v1 limitation for Topology A.

---

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [004 — Pre-Trade Checks](../004-pre-trade-checks/requirements.md) | Rules N-1 through N-4 and N-2F enforce limits against the accumulators defined here; Feature 018 supplies the data stores |
| [009 — Persistence](../009-persistence/requirements.md) | `OrderContextStore` is the source for `OpenOrderTracker` initialization on warm start |
| [010 — Observability](../010-observability/requirements.md) | Risk metrics exposed via standard observability pipeline |
| [020 — Kill Switch](../020-kill-switch/requirements.md) | Kill switch blocking is enforced in Feature 004 before any accumulator check; Feature 018 accumulators are unaffected by kill switch activation |
| [021 — Operator Admin API](../021-operator-admin-api/requirements.md) | `RELOAD_RISK_CONFIG`, position reset, and daily volume reset admin commands are routed to the session process via the admin API |
| [027 — Rate Limiting](../027-rate-limiting/requirements.md) | Feature 027 defines message rate throttling; Feature 018 does not duplicate those rules. Feature 027's throttle is keyed by FIX session only; its firm bucket was removed in T-0375. |
| [028 — Order Audit Trail](../028-order-audit-trail/requirements.md) | Async persistence writes use the same off-path write mechanism as the audit trail |
| [029 — Trade Bust / Correction](../029-trade-bust-correction/requirements.md) | A busted trade triggers a position and daily volume adjustment via the administrative reset path (Rule RL-ADMIN-2, RL-ADMIN-3) |
