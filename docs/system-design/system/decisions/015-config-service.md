# Decision 015 — Configuration Service

## Decision

Runtime-mutable configuration is served by **three first-class services** on a shared infrastructure, replacing the ad-hoc mix of `MarketProperties` (static), `ConfigProvider` (narrow), `FirmRegistry` / `AccountRegistry` / `AccountRiskConfigRegistry` / `InstrumentRegistry` (startup-populated) in today's codebase:

| Service | Scope | Mutation model |
|---------|-------|----------------|
| `SystemConfigService` | Venue-wide scalars (risk defaults, rate-limit flags, heartbeat policies, matching parameters) | Typed `ConfigKey<T>` with `Mutability` + `TakesEffect` + validator |
| `MembershipService` | Firms, Sessions, Accounts (one service, three sections) | Typed commands per operation (`CREATE_FIRM`, `ADD_SESSION`, `UPDATE_ACCOUNT`, ...) |
| `InstrumentService` | Instrument definitions + operator-triggered halt/resume | Typed commands (`LIST_INSTRUMENT`, `HALT_INSTRUMENT`, ...) |

> **Naming note (2026-04-22).** Originally specified as `ParticipantService`. Renamed to `MembershipService` during Phase 3b implementation — the word "participant" was already overloaded in the codebase (`ParticipantRegistry` held session-level data; Feature 018 uses `participantId` for a stable-trader-identity that sits between firm and session). To eliminate the collision, `ParticipantRegistry` was renamed to `SessionRegistry` (Phase 3b prep pass) and the new service took the name `MembershipService` — "firm membership in the exchange" is standard industry terminology (NYSE/CME/LSE all use "member firm"). Firms are members; sessions and accounts are artifacts of membership.

All three share one underlying infrastructure: the sequencer command log for propagation, per-key/per-command validators at ingress, command-draining threads for synchronous listener dispatch, a three-role authorization model, and command-log-based audit.

`MarketProperties` (the `@ConfigurationProperties(prefix = "market")` record) continues to be the **static baseline** loaded at startup from YAML or JDBC. Runtime mutations are applied as an **overlay** — consumers read through the service, which resolves overlay → baseline → default. Properties without a typed key or service operation remain restart-only.

## Consequences

### Three-service split — why not one

Forcing firms, instruments, and venue scalars through a single `configService.getLong(key)` API loses all structure: keys like `firm.alpha.session.client1.smp-enabled` strip type safety and erase entity lifecycle. Firms and instruments are **entities** with stable identity, nested structure (sessions under firms), lifecycle events (halt, suspension, listing), and per-entity authorization. System properties are **scalars** with flat keys and global scope. The three have different API shapes and different consumer patterns; keeping them separate preserves type safety and lets each service expose the events its consumers actually care about.

### Shared infrastructure

All three services sit on the same infrastructure:

| Concern | Mechanism |
|---------|-----------|
| Durability (Topology A) | Ephemeral — overlay lost on restart |
| Durability (Topology B/C, YAML source) | Sequencer command log |
| Durability (Topology B/C, JDBC source) | Dual write — command log (propagation) + JDBC tables (authoritative store); log-first, DB asynchronous |
| Cross-process propagation | Sequencer command log in all B/C cases |
| Validation | Ingress only; replay trusts ingress |
| Audit | Command log is source of truth; optional async projection to `config_audit` DB table |
| Authorization | Three roles — `VENUE_OPERATOR`, `RISK_ADMIN`, `FIRM_ADMIN(firmId)` |
| Notification threading | Listeners fire synchronously on command-draining thread; fast-and-non-blocking contract |
| `set()` return contract | `CompletableFuture<Void>` completes on durable log append |

### SystemConfigService — typed keys, two axes

`ConfigKey<T>` is the schema registry. Each property that is runtime-mutable gets a typed key constant; properties without a typed key are restart-only by default.

```java
public record ConfigKey<T>(
    String name,                // dotted path: "market.risk.max-order-notional"
    Class<T> type,              // Long.class, Integer.class, Boolean.class, enum, String.class
    T defaultValue,             // fallback when unset
    Mutability mutability,      // behaviour — IMMUTABLE | LIVE | DEFERRED_TO_SCHEDULED_EVENT
    TakesEffect takesEffect,    // documentation — IMMEDIATE | PER_ORDER | PER_SESSION | PER_SUBSCRIPTION | PER_TRADING_DAY | AT_SCHEDULED_EVENT
    Validator<T> validator      // ingress-side check against (newValue, ConfigSnapshot)
) { }

public interface SystemConfigService {
    <T> T get(ConfigKey<T> key);
    <T> CompletableFuture<Void> set(ConfigKey<T> key, T value, Principal who, String reason);
    CompletableFuture<Void> applyAll(List<ConfigUpdate<?>> updates, Principal who, String reason);
    <T> void onChange(ConfigKey<T> key, ConfigChangeListener<T> listener);
}

public interface Validator<T> {
    ValidationResult validate(T newValue, ConfigSnapshot snapshot);
}
```

`Mutability` controls service behaviour — `IMMUTABLE` rejects `set()`; `LIVE` accepts and fires listeners immediately; `DEFERRED_TO_SCHEDULED_EVENT` buffers the pending value and fires listeners when the scheduled boundary is reached (rare — `eod.admin-cut-time` is the canonical example).

`TakesEffect` is operator-facing documentation that **does not change behaviour**. It tells admin UIs and operators whether an immediately-accepted change is visible to existing consumers (`IMMEDIATE`, `PER_ORDER`) or only to new consumers (`PER_SESSION`, `PER_SUBSCRIPTION`, `PER_TRADING_DAY`). Consumers with caller-driven boundary semantics (e.g. the FIX acceptor reading `heartbeat-policy` on logon) don't need change listeners at all; they read fresh each time.

**Validation runs at ingress, never at replay.** The validator receives `(newValue, currentSnapshot)`. On rejection, the admin REST endpoint returns 4xx, the admin FIX session gets a business reject, and the command log gets nothing. If it passes ingress, it's committed to the log and replay is always accepted. YAML values at startup pass through the same validators — no second quality bar.

Cross-key invariants (e.g. `heartbeat-interval-seconds <= ttl-seconds / 2`) are handled by validators that consult the snapshot. For a simultaneous change that depends on two keys, operators use `applyAll(List<ConfigUpdate<?>>)`: all validators run against the proposed post-state; all pass or all fail.

### MembershipService — one service, three sections

Firms, sessions, and accounts share a single service with three logical sections. Each section has its own CRUD operations and its own lifecycle event listeners:

```java
public interface MembershipService {
    // --- Firm section ---
    Optional<Firm> findFirm(int firmId);
    CompletableFuture<Firm> createFirm(NewFirmRequest r, Principal who, String reason);
    CompletableFuture<Firm> updateFirm(int firmId, FirmUpdate u, Principal who, String reason);
    CompletableFuture<Void> suspendFirm(int firmId, String reason, Principal who);
    CompletableFuture<Void> resumeFirm(int firmId, Principal who, String reason);

    // --- Session section ---
    Optional<Session> findSession(String compId);
    CompletableFuture<Session> addSession(int firmId, NewSessionRequest r, Principal who, String reason);
    CompletableFuture<Session> updateSession(String compId, SessionUpdate u, Principal who, String reason);
    CompletableFuture<Void> removeSession(String compId, Principal who, String reason);

    // --- Account section ---
    Optional<Account> findAccount(int accountId);
    CompletableFuture<Account> createAccount(int firmId, NewAccountRequest r, Principal who, String reason);
    CompletableFuture<Account> updateAccount(int accountId, AccountUpdate u, Principal who, String reason);
    CompletableFuture<Void> closeAccount(int accountId, Principal who, String reason);

    // --- Structured lifecycle event subscriptions ---
    void onFirmSuspended(FirmSuspensionListener listener);
    void onSessionAdded(SessionAddedListener listener);
    void onSessionRemoved(SessionRemovedListener listener);
    // (additional event types as needed)
}
```

Event handlers are **typed per lifecycle**, not a generic "something changed" stream. The FIX acceptor registers for `onSessionAdded` / `onSessionRemoved`; drop-copy registers for `onFirmSuspended`; the risk subsystem registers for account-level risk changes. No filtering of generic events.

Commands are specific, not a single `UPDATE_PARTICIPANT` with a stringly-typed payload. Each operation gets its own command type on the sequencer log: `CREATE_FIRM`, `SUSPEND_FIRM`, `ADD_SESSION`, `UPDATE_ACCOUNT`, etc. Each has its own typed payload and its own validator at ingress.

`AccountRiskConfigRegistry` folds into `Account`. Per-account risk overrides are fields of the `Account` record, mutated via `UPDATE_ACCOUNT`. The risk field carries the `RISK_ADMIN` role requirement; other account fields carry `FIRM_ADMIN(firmId)`.

### InstrumentService — CRUD plus operator halt/resume

V1 scope is deliberately narrow:

| Capability | V1? | Notes |
|---|---|---|
| List / delist / update (tick size, min/max price/qty, price band, RFQ dealers) | Yes | Venue-operator only |
| Operator-triggered halt / resume | Yes | News halts, compliance holds, "something's wrong" |
| Corporate actions (splits, dividends, symbol change, merger) | No | Each is its own project; spec separately |
| Shard re-assignment | No | Requires book-state migration |
| Instrument groups | No | Tracked as a prerequisite in [remaining-work.md §4](../../../remaining-work.md) |

**Halt is one state with two sources.** A new `InstrumentStateStore` owns the `TradingState` and `AuctionSubPhase` per instrument. Two inputs mutate it:

- `TradingScheduler` — scheduled transitions (pre-open, opening/closing auction, post-close). Unchanged from today.
- `InstrumentService.haltInstrument(id, reason, principal)` — operator-triggered, via `HALT_INSTRUMENT` command on the log.

Both fire the same `onInstrumentTradingStateChanged(oldState, newState, reason, source)` listener event. Consumers (matching, market-data, session-layer reject-reason selector) receive the event without knowing which source triggered it. This unifies the existing scheduler-driven halt path with the new operator-driven one.

```java
public interface InstrumentService {
    Optional<Instrument> findInstrument(int instrumentId);
    Optional<Instrument> findBySymbol(String symbol);
    Collection<Instrument> instrumentsInState(TradingState state);

    CompletableFuture<Instrument> listInstrument(NewInstrumentRequest r, Principal who, String reason);
    CompletableFuture<Instrument> updateInstrument(int instrumentId, InstrumentUpdate u, Principal who, String reason);
    CompletableFuture<Void> delistInstrument(int instrumentId, Principal who, String reason);

    CompletableFuture<Void> haltInstrument(int instrumentId, String reason, Principal who);
    CompletableFuture<Void> resumeInstrument(int instrumentId, Principal who, String reason);

    void onInstrumentListed(InstrumentListedListener listener);
    void onInstrumentDelisted(InstrumentDelistedListener listener);
    void onInstrumentUpdated(InstrumentUpdatedListener listener);
    void onInstrumentTradingStateChanged(TradingStateChangeListener listener);
}
```

Commands:

| Command | Listener targets |
|---------|------------------|
| `LIST_INSTRUMENT` | `InstrumentRegistry`, `DepthCacheStore` (allocate entry), matching thread pool (register shard), price-band store, market-data acceptor |
| `UPDATE_INSTRUMENT` | `InstrumentRegistry`, price-band store, tick-rounder |
| `DELIST_INSTRUMENT` | `InstrumentRegistry`, matching (stop accepting, cancel remaining), `DepthCacheStore` (defer drop to grace-period expiry) |
| `HALT_INSTRUMENT` | `InstrumentStateStore`, matching (reject new orders), market-data (broadcast halt), session-layer (set reject reason) |
| `RESUME_INSTRUMENT` | `InstrumentStateStore`, matching (re-enable), market-data (broadcast resume) |

### Propagation + durability — the dual write

Write path for any mutation in Topology B/C:

1. **Authentication + authorization** at ingress (REST / admin FIX / JMX).
2. **Validator** runs against current snapshot — reject early on failure.
3. **Sequencer appends** the typed command to the command log. Durable, ordered, broadcast.
4. All processes (primary matching, standby, relay, session) drain the log on their normal consumer thread. When they encounter the command, they apply the overlay update and fire listeners synchronously.
5. **JDBC source only:** the REST-handling process also issues an async write-through to the JDBC tables that hold the baseline (piggyback on existing schema). DB is the authoritative snapshot for external tools; command log is the propagation channel.

The `CompletableFuture<Void>` returned by `set()` / `createFirm()` / `listInstrument()` completes on step 3 (durable log append). Cross-process visibility is fundamentally asynchronous; processes trailing the log by some microseconds is acceptable and matches the sequencer's contract for other commands.

Failure modes:

- **Log append fails** — future completes exceptionally; no DB write; admin REST returns 5xx. Consistent.
- **Log append succeeds, DB write fails** (JDBC source) — log-first contract means the log is ahead of DB until the next retry. Next write-through back-fills. External tools querying DB see stale data briefly; running processes see the change immediately via log. Self-healing.
- **Process crash mid-command-drain** — the overlay update is replayed on recovery from the last snapshot position. No special handling.

### Authorization — three roles

| Role | Grants |
|------|--------|
| `VENUE_OPERATOR` | Everything — all system config, all participants, all instruments |
| `RISK_ADMIN` | Risk limits (system-wide and per-firm/account); firm suspension / resume |
| `FIRM_ADMIN(firmId)` | The named firm's sessions, firm-level non-risk fields, the firm's accounts' non-risk fields |

Each `ConfigKey` and each typed command declares its minimum role. Ingress filter resolves the principal's roles (from the existing admin REST credentials or admin FIX `authorized-comp-ids`, extended with a `roles` field) and checks before accepting. Replayed commands are trusted.

`FIRM_ADMIN(firmId)` is a parameterized role. The ingress filter compares the target firmId against the role's argument; mismatch means 403.

### Audit — command log is the source of truth

Every command on the log carries `(principal, reason, wallClockNanos, sequenceNumber)`. That payload **is** the audit record. No separate audit log; the sequencer already gives us durable, ordered, cross-process-consistent history.

For JDBC deployments that want fast audit query, an async projector reads the command log and writes rows to a `config_audit` table. The table is a view of the log; the log remains authoritative.

The `reason` field is **mandatory** on every mutation — REST endpoints that omit it get 400. Audit reports without the why-column are useless; requiring it at ingress enforces operational discipline.

## Rationale

### Why typed keys instead of annotation-driven `@Mutable(LIVE)` on `MarketProperties`

The `ConfigKey<T>` constant pattern keeps the declaration visible at the call site (`configService.get(RISK_MAX_ORDER_NOTIONAL)`), survives refactors of the `MarketProperties` record, and serves as an explicit schema registry — the list of keys is the list of runtime-mutable properties. An annotation approach couples the declaration to the YAML binding, which conflates two concerns (binding and mutability) and makes it harder to spot which properties can be changed at runtime.

### Why command log instead of external KV store (etcd, consul)

The sequencer command log already exists. Using it for config propagation piggybacks on infrastructure we've already operationalized — no new dependency, no separate consistency model, no extra failure mode. An external KV store would be justified for cross-datacenter config synchronization, which isn't a Topology B/C requirement.

### Why three services instead of one

See "Three-service split — why not one" above. Entity services and scalar services have different shapes; collapsing them loses type safety and forces unnecessary filtering on consumers.

### Why ingress-only validation

Validating at replay would require every replay consumer to run validators, duplicating work and opening the question "what happens if a replayed command fails validation?" Ingress-only means the log contains only validated commands; replay is always accepted. This matches how the sequencer handles other commands (validation for `NewOrderSingle` runs in the session layer before sequencing).

### Alternatives considered

- **Single generic `ConfigService` with stringly-typed keys across everything.** Rejected — forfeits type safety and erases entity lifecycle distinctions; operator UIs and consumer subscriptions become unwieldy.
- **Annotation-driven mutability on `MarketProperties` record fields.** Rejected in favour of typed-key constants (see above).
- **External KV store (etcd) as source of truth for runtime overrides.** Rejected — no operational need; duplicates the sequencer's role.
- **Synchronous cross-process confirmation on `set()`** (await all processes applied). Rejected — returns to caller after an unbounded wait across every consumer thread; the sequencer's "durable on log" contract is the right primitive.
- **DB as sole durability + polling propagation (JDBC source).** Rejected — adds seconds of propagation latency; the dual-write model gives zero-latency propagation via the log while keeping DB as the external-facing truth.
- **Service-driven boundary firing for every `PER_SESSION` / `PER_SUBSCRIPTION` property.** Rejected — most boundary semantics are caller-driven (the FIX acceptor reads `heartbeat-policy` at logon time without needing a callback); reserving `DEFERRED_TO_SCHEDULED_EVENT` for genuinely scheduled boundaries keeps the service simple.

## Implementation

- **Interfaces**: `SystemConfigService`, `MembershipService`, `InstrumentService` in `market-api`.
- **`ConfigKey<T>`, `Mutability`, `TakesEffect`, `Validator<T>`, `ConfigSnapshot`** in `market-api`.
- **`InstrumentStateStore`** in `market-api` (used by both `market-session`'s `TradingScheduler` and `market-matching`'s state-dependent logic).
- **Command types** added to the matching-layer command protocol: `UPDATE_CONFIG` (already exists, generalized), `RESET_CONFIG`, `CREATE_FIRM`, `UPDATE_FIRM`, `SUSPEND_FIRM`, `RESUME_FIRM`, `ADD_SESSION`, `UPDATE_SESSION`, `REMOVE_SESSION`, `CREATE_ACCOUNT`, `UPDATE_ACCOUNT`, `CLOSE_ACCOUNT`, `LIST_INSTRUMENT`, `UPDATE_INSTRUMENT`, `DELIST_INSTRUMENT`, `HALT_INSTRUMENT`, `RESUME_INSTRUMENT`.
- **Implementations**:
  - `SystemConfigServiceImpl` in `market-app` (wires up the overlay map + listener registry + command issuer).
  - `MembershipServiceImpl`, `InstrumentServiceImpl` similarly in `market-app`.
  - Existing `FirmRegistry`, `AccountRegistry`, `InstrumentRegistry` evolve into read-side components of their respective services (they gain no public mutation methods; all mutations go through the service facade).
  - `ParticipantSuspensionRegistry` folds into `Firm.suspended` state and disappears as a separate class.
  - `AccountRiskConfigRegistry` folds into `Account` fields and disappears as a separate class.
- **Admin REST**: new endpoints under `/admin/config/*`, `/admin/participants/*`, `/admin/instruments/*`. All require authenticated principal with appropriate role.
- **Admin FIX**: new admin message types (or reuse existing admin framework) for the same operations; admin CompIDs with role mappings.
- **JMX**: operations exposed as MBeans for tooling that predates REST.
- **Phasing**: implementation is broken into phases — see [docs/tech-design/features/NNN-config-service.md](../../../tech-design/features/) (TBD).

## Deferred

- Finer-grained per-key ACLs (beyond the three roles).
- Corporate actions (splits, dividends, symbol changes, mergers) — future per-action phases.
- Instrument shard re-assignment — requires book-state migration.
- Instrument groups — dependent on the broader groups design.
- External KV store integration — no current operational need.
