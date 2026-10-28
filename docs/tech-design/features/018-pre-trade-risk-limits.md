# Feature Implementation Design: 018 — Pre-Trade Risk Limits

> Source: docs/system-design/features/018-pre-trade-risk-limits/
> Status: Design complete

---

## Summary

Feature 018 provides the accumulator state infrastructure and limit configuration model that the session layer's pre-trade enforcement rules (Feature 004 Rules N-1 through N-4 and N-2F) read and write. All state lives exclusively in `market-session`. Nothing crosses to the matching layer.

The design adds five new store classes (`PositionStore`, `FirmPositionStore`, `DailyVolumeStore`, `FirmDailyVolumeStore`, `FirmOpenOrderTracker`), extends three existing registry classes (`ParticipantRegistry`, `FirmRegistry`, `AccountRegistry`), introduces a `LimitResolver` that implements the five-level precedence chain, adds async JDBC persistence via `RiskAccumulatorPersister` and its background flush thread, adds `RiskConfigReloader` to handle `RELOAD_RISK_CONFIG` admin commands, and adds `RiskAdminCommandHandler` to handle the administrative reset commands.

Accumulator updates are synchronous on the session thread: fill notification → update all affected accumulators → dispatch `ExecutionReport`. Cross-session concurrency (multiple sessions sharing the same participant or firm) is handled with per-record `synchronized` locks, consistent with the pattern established for `PositionStore` and `DailyVolumeStore` in Feature 004.

---

## Affected Modules

| Module | Change type | Reason |
|--------|-------------|--------|
| `market-session` | New and modified classes | All accumulator stores, limit resolver, persistence writer, admin handlers |
| `market-app` | Modified configuration and wiring | Bind new `market.risk.*` config; wire new beans; add startup validation |

No changes to `market-api`, `market-matching`, `market-transport`, `market-sequencer`, `market-rfq`, or `market-marketdata`.

---

## SBE Wire Format Changes

None. All Feature 018 state is resolved in the session layer before any `MatchingCommand` is produced. The existing `MatchingCommand` (templateId=1) and `MatchingEvent` (templateId=2) schemas are unchanged.

---

## New Classes

All new classes reside in `com.soliscode.market.session` unless noted. All are annotation-free.

---

### `PositionStore`

**Responsibility:** Tracks cumulative filled quantity per `(accountId, instrumentId)` pair across all trading sessions. Not reset at end of day.

```java
public class PositionStore {
    // LongObjectHashMap<PositionRecord> keyed on composite long:
    //   key = ((long) accountId << 32) | (instrumentId & 0xFFFFFFFFL)
    // Each PositionRecord carries its own intrinsic lock.

    PositionStore()

    /** Returns the current record (creates zero-initialized entry on first call). */
    PositionRecord getOrCreate(int accountId, int instrumentId)

    /** Called on fill notification (session thread). Synchronized on record. */
    void onFill(int accountId, int instrumentId, Side side, long fillQty)

    /** Reset a single record to specified values (admin reset command). Synchronized on record. */
    void reset(int accountId, int instrumentId, long longQty, long shortQty)

    /** Read-only snapshot for metrics. */
    void forEach(BiConsumer<Long, PositionRecord> action)
}

public final class PositionRecord {
    long longQty;   // volatile-via-lock; updated only under synchronized (this)
    long shortQty;

    // Derived (not stored): netQty = longQty - shortQty; grossQty = longQty + shortQty
}
```

**Thread model:** All reads (pre-trade check, metrics) and all writes (fill notification, admin reset) acquire `synchronized (record)`. Records are never removed — a record for an `(accountId, instrumentId)` pair persists for the process lifetime.

---

### `FirmPositionStore`

**Responsibility:** Aggregates cumulative filled quantity per `(firmId, instrumentId)` pair, summing fills from all participants in the firm.

```java
public class FirmPositionStore {
    // LongObjectHashMap<PositionRecord> keyed on ((long) firmId << 32) | (instrumentId & 0xFFFFFFFFL)
    // Same PositionRecord type as PositionStore; same lock discipline.

    FirmPositionStore()

    void onFill(int firmId, int instrumentId, Side side, long fillQty)
    void reset(int firmId, int instrumentId, long longQty, long shortQty)
    PositionRecord getOrCreate(int firmId, int instrumentId)
}
```

**Instantiation condition:** Only created when `FirmRegistry` is instantiated (Rule PI-2). When not instantiated, all `onFill` calls targeting firm positions are no-ops at the call site.

---

### `DailyVolumeStore`

**Responsibility:** Tracks daily cumulative filled quantity and notional per `(accountId, instrumentId)` pair. Reset at market open.

```java
public class DailyVolumeStore {
    // LongObjectHashMap<DailyVolumeRecord> keyed on composite long (same encoding as PositionStore)

    DailyVolumeStore()

    DailyVolumeRecord getOrCreate(int accountId, int instrumentId)

    /** Called on fill notification (session thread). Synchronized on record. */
    void onFill(int accountId, int instrumentId, long fillQty, long fillNotional)

    /** Reset all records to zero atomically per-record (market open signal). */
    void resetAll()

    /** Reset a single record to zero (admin reset command). Synchronized on record. */
    void reset(int accountId, int instrumentId)

    void forEach(BiConsumer<Long, DailyVolumeRecord> action)
}

public final class DailyVolumeRecord {
    long dailyCumQty;       // updated under synchronized (this)
    long dailyCumNotional;  // updated under synchronized (this)
}
```

**Reset semantics:** `resetAll()` iterates all records and calls `synchronized (record) { record.dailyCumQty = 0; record.dailyCumNotional = 0; }` on each. A fill arriving concurrently with the reset either fully counts in the old day or the new day — never split — because the per-record lock serializes the two operations.

---

### `FirmDailyVolumeStore`

**Responsibility:** Aggregates daily cumulative fills per `(firmId, instrumentId)` pair.

```java
public class FirmDailyVolumeStore {
    // LongObjectHashMap<DailyVolumeRecord> keyed on ((long) firmId << 32) | (instrumentId & 0xFFFFFFFFL)

    FirmDailyVolumeStore()

    void onFill(int firmId, int instrumentId, long fillQty, long fillNotional)
    void resetAll()
    void reset(int firmId, int instrumentId)
    DailyVolumeRecord getOrCreate(int firmId, int instrumentId)
}
```

**Instantiation condition:** Same as `FirmPositionStore` — only when `FirmRegistry` is instantiated.

---

### `FirmOpenOrderTracker`

**Note:** `FirmOpenOrderTracker` is already defined in Feature 004's tech design as a per-firm aggregate open exposure tracker. Feature 018 formalizes its extended interface for initialization from `OrderContextStore` (Rule OE-2) and its interaction with the firm-level fill notification path.

The existing Feature 004 definition covers the structure. Feature 018 adds:

```java
/** Rebuild from recovered OrderContextStore entries on process restart. */
void initializeFromOrderContextStore(int firmId, Iterable<OrderContext> openOrders)
// Called for each firm after OrderContextStore reconstruction (Feature 009) completes.
// For each OrderContext with status Working or PartiallyFilled:
//   addOrder(firmId, orderContext.price() * orderContext.leavesQty())
```

---

### `LimitResolver`

**Responsibility:** Evaluates the five-level precedence chain (account → participant → firm → per-instrument → global) and returns the effective limit for a given limit type and context. Returns -1L when no limit is configured at any level (check disabled). Returns 0L when a level explicitly configures zero (check disabled for that scope). Returns the configured positive value when a limit is active.

```java
public class LimitResolver {

    LimitResolver(
        RiskConfig globalConfig,           // market.risk.* values
        InstrumentRegistry instrumentRegistry,  // per-instrument overrides
        ParticipantRegistry participantRegistry,
        FirmRegistry firmRegistry,
        AccountRiskConfigRegistry accountRiskConfigRegistry  // per-account overrides
    )

    /**
     * Resolves the effective limit for the given type and identity context.
     * Returns -1L = no limit anywhere (skip check).
     * Returns 0L = explicitly no limit at the resolved level (skip check).
     * Returns positive value = apply this limit.
     */
    long resolve(LimitType type, int accountId, int participantId, int firmId, int instrumentId)
}

public enum LimitType {
    MAX_NET_LONG_POSITION,
    MAX_NET_SHORT_POSITION,
    MAX_GROSS_POSITION,
    MAX_DAILY_QTY,
    MAX_DAILY_NOTIONAL,
    MAX_OPEN_EXPOSURE,
    MAX_FIRM_OPEN_EXPOSURE,
    MAX_ORDER_NOTIONAL
}
```

**Resolution algorithm for a given `LimitType`:**

```
1. If accountRiskConfigRegistry.get(accountId, instrumentId) has value for type → return that value
2. Else if participantRegistry.get(participantId).hasLimit(type, instrumentId) → return that value
3. Else if firmRegistry.get(firmId).hasLimit(type, instrumentId) → return that value
4. Else if instrumentRegistry.riskLimit(instrumentId, type) is configured → return that value
5. Else if globalConfig.hasLimit(type) → return that value
6. Else → return -1L (not configured)
```

The resolver is stateless (no mutable fields). It reads from registries that are either immutable after startup (YAML source) or protected by read-write locks (`FirmRegistry` under JDBC reload). The resolver is called only on the session thread (step 23–26 of `PreTradeValidator`).

---

### `AccountRiskConfigRegistry`

**Responsibility:** Holds per-account risk limit overrides (the highest-precedence level). Populated from config at startup. Immutable after startup.

```java
public class AccountRiskConfigRegistry {
    // LongObjectHashMap<AccountRiskConfig> keyed on accountId

    AccountRiskConfigRegistry(List<AccountRiskConfig> configs)

    AccountRiskConfig get(int accountId)  // returns null if not configured
}

public record AccountRiskConfig(
    int accountId,
    Long maxNetLongPosition,   // null = not configured at this level
    Long maxNetShortPosition,
    Long maxGrossPosition,
    Long maxDailyQty,
    Long maxDailyNotional,
    Long maxOpenExposure,
    Long maxOrderNotional
)
```

---

### `RiskConfig`

**Responsibility:** Holds global-level risk limit defaults from `market.risk.*`. Immutable value object passed to `LimitResolver`.

```java
public record RiskConfig(
    long maxNetLongPosition,   // -1 = not configured
    long maxNetShortPosition,
    long maxGrossPosition,
    long maxDailyQty,
    long maxDailyNotional,
    long maxOpenExposure,
    long maxFirmOpenExposure,
    long maxOrderNotional
)
```

---

### `RiskAccumulatorPersister`

**Responsibility:** Receives fill events from the session thread (non-blocking), batches them, and writes JDBC upserts on a dedicated background thread. Shared with the audit trail write path (consistent with Feature 028 design). Applicable only when `market.config.source=JDBC`.

```java
public class RiskAccumulatorPersister {
    // MpscArrayQueue<PersistenceWriteRecord> bounded by market.risk.persist.write-buffer-size
    // Background flush thread drains queue every market.risk.persist.flush-interval-ms

    RiskAccumulatorPersister(DataSource dataSource, int writeBufferSize, int flushIntervalMs)

    /**
     * Non-blocking enqueue. Called from session thread.
     * If queue is full, drops the entry and increments risk.persist.dropped-writes counter.
     */
    void enqueuePositionWrite(int accountId, int instrumentId, long longQty, long shortQty)
    void enqueueFirmPositionWrite(int firmId, int instrumentId, long longQty, long shortQty)
    void enqueueDailyVolumeWrite(int accountId, int instrumentId, long dailyCumQty, long dailyCumNotional)
    void enqueueFirmDailyVolumeWrite(int firmId, int instrumentId, long dailyCumQty, long dailyCumNotional)

    void start()  // starts flush thread
    void stop()   // graceful shutdown: flush remaining entries then stop
}

sealed interface PersistenceWriteRecord permits
    PositionWriteRecord, FirmPositionWriteRecord,
    DailyVolumeWriteRecord, FirmDailyVolumeWriteRecord {}
```

**Flush thread:** One dedicated daemon thread (named `risk-persist-flush`) wakes every `flush-interval-ms` (default 500 ms), drains all queued entries, groups them by table, and executes batch JDBC upserts:

```sql
-- market_positions
INSERT INTO market_positions (account_id, instrument_id, long_qty, short_qty)
VALUES (?, ?, ?, ?)
ON CONFLICT (account_id, instrument_id) DO UPDATE
  SET long_qty = EXCLUDED.long_qty, short_qty = EXCLUDED.short_qty

-- market_daily_volume
INSERT INTO market_daily_volume (account_id, instrument_id, trading_date, daily_cum_qty, daily_cum_notional)
VALUES (?, ?, ?, ?, ?)
ON CONFLICT (account_id, instrument_id, trading_date) DO UPDATE
  SET daily_cum_qty = EXCLUDED.daily_cum_qty, daily_cum_notional = EXCLUDED.daily_cum_notional
```

When `market.risk.persist.flush-interval-ms=0`, each `enqueue*` call flushes synchronously on the session thread (for operators requiring strict crash-recovery accuracy at the cost of hot-path latency).

---

### `PositionLoader`

**Responsibility:** Loads warm-start data from JDBC into `PositionStore` and `FirmPositionStore` at startup. Called by `SessionConfiguration` during context initialization, before any order-entry session is opened.

```java
public class PositionLoader {
    PositionLoader(DataSource dataSource)

    void loadInto(PositionStore store)
    void loadFirmInto(FirmPositionStore store)
}
```

Reads `market_positions` table: `SELECT account_id, instrument_id, long_qty, short_qty FROM market_positions`. For each row, calls `store.getOrCreate(accountId, instrumentId)` and sets `longQty` / `shortQty` directly (no lock contention — no session threads are running yet).

In Topology A (YAML source), this class is not instantiated. Stores start empty.

---

### `DailyVolumeLoader`

**Responsibility:** Loads today's daily volume data from JDBC into `DailyVolumeStore` and `FirmDailyVolumeStore` at startup.

```java
public class DailyVolumeLoader {
    DailyVolumeLoader(DataSource dataSource)

    void loadInto(DailyVolumeStore store, LocalDate tradingDate)
    void loadFirmInto(FirmDailyVolumeStore store, LocalDate tradingDate)
}
```

Reads `market_daily_volume` table filtering `WHERE trading_date = ?`. Rows from prior dates are ignored (Rule DV-3). Cold start (no rows for today) leaves the store empty, which is correct.

---

### `RiskConfigReloader`

**Responsibility:** Handles the `RELOAD_RISK_CONFIG` admin command. Reads updated firm and participant limit values from JDBC tables and atomically replaces them in `FirmRegistry`. Called by `AdminCommandHandler` on the admin command thread.

```java
public class RiskConfigReloader {
    RiskConfigReloader(DataSource dataSource, FirmRegistry firmRegistry,
                       ParticipantRegistry participantRegistry,
                       ConfigSource configSource)

    /**
     * Reloads firm and participant limit config from JDBC tables.
     * Returns a summary: count of firm and participant records reloaded.
     * Throws UnsupportedOperationException if configSource=YAML.
     */
    ReloadResult reload()
}

public record ReloadResult(int firmRecordsReloaded, int participantRecordsReloaded) {}
```

**Atomicity per firm:** `FirmRegistry` exposes a `StampedLock` (write lock for reload, read lock for limit lookups). The reloader acquires the write lock per firm, replaces the `FirmRecord` with the new limit values, then releases the write lock. Orders concurrently acquiring the read lock on a different firm are unaffected. No order sees a partially-applied set of limits for any given firm.

---

### `RiskAdminCommandHandler`

**Responsibility:** Handles `RESET_POSITION` and `RESET_DAILY_VOLUME` admin commands. Called by `AdminCommandHandler` in `market-session`.

```java
public class RiskAdminCommandHandler {
    RiskAdminCommandHandler(
        PositionStore positionStore,
        FirmPositionStore firmPositionStore,
        DailyVolumeStore dailyVolumeStore,
        FirmDailyVolumeStore firmDailyVolumeStore,
        RiskAccumulatorPersister persister,  // nullable if YAML source
        ConfigSource configSource
    )

    /** Reset position for (accountId, instrumentId) to the given longQty/shortQty values. */
    void resetPosition(int accountId, int instrumentId, long longQty, long shortQty)

    /** Reset position for (firmId, instrumentId) to the given values. */
    void resetFirmPosition(int firmId, int instrumentId, long longQty, long shortQty)

    /** Reset daily volume for (accountId, instrumentId) to zero. */
    void resetDailyVolume(int accountId, int instrumentId)

    /** Reset daily volume for (firmId, instrumentId) to zero. */
    void resetFirmDailyVolume(int firmId, int instrumentId)
}
```

Each `reset*` method applies the change to the in-memory store immediately, then (if JDBC source) enqueues a forced synchronous persistence write (bypassing the normal async buffer) so the reset is durable before the admin response is returned. Old and new values are logged at INFO level for the admin audit trail (Feature 021 Rule AD-14).

---

### `RiskStartupValidator`

**Responsibility:** Validates all configured risk limit values at startup (Rule CFG-4). Called by `MarketConfigValidator` in `market-app`.

```java
public class RiskStartupValidator {
    /**
     * Validates all risk limit values in MarketProperties.Risk.
     * Returns a list of validation errors (empty = valid).
     * Called during ApplicationContext refresh before any domain bean starts.
     */
    List<String> validate(MarketProperties.Risk riskConfig,
                          List<MarketProperties.InstrumentConfig> instruments,
                          FirmRegistry firmRegistry,
                          ParticipantRegistry participantRegistry)
}
```

Checks performed (consistent with Rule CFG-4):
1. Any limit value < 0 → error: `"Risk limit [key] must be >= 0; found [value]"`
2. `max-net-long-position` configured without `max-net-short-position` (or vice versa) → WARN log (not error)
3. `max-gross-position < max-net-long-position + max-net-short-position` (when all three configured) → WARN log
4. Firm-level limits configured but `FirmRegistry` not instantiated → WARN log

---

### `RiskMetricsReporter`

**Responsibility:** Bridges in-memory accumulator values into Micrometer/Agrona counters on the scheduled metrics reporting thread (T-MET). Not on the session thread.

```java
public class RiskMetricsReporter {
    RiskMetricsReporter(
        PositionStore positionStore,
        FirmPositionStore firmPositionStore,
        DailyVolumeStore dailyVolumeStore,
        FirmDailyVolumeStore firmDailyVolumeStore,
        FirmOpenOrderTracker firmOpenOrderTracker,
        CountersManager countersManager
    )

    /** Called by MetricsReporter on the T-MET thread at the configured reporting interval. */
    void report()
}
```

`report()` iterates all records in each store (no locking — reads may race with session-thread writes but metric values are gauges and momentary inaccuracy is acceptable), reads `longQty`, `shortQty`, `dailyCumQty`, `dailyCumNotional`, and writes into pre-allocated Agrona counter slots. The slot names match the metric names from Rule METRICS-1 (`risk.position.net-long`, `risk.daily-volume.qty`, etc.).

---

## Modified Classes

### `FirmRegistry`

**Existing state:** Maps `firmId → FirmRecord` holding firm metadata. Currently immutable after startup (used for kill switch, rate limiting, SMP).

**Feature 018 additions:**

1. Add risk limit fields to `FirmRecord`:

```java
public record FirmRecord(
    int firmId,
    String firmName,
    Set<Integer> memberParticipantIds,
    // Existing fields (maxFirmOpenExposure, maxOrdersPerSecond, maxOrderNotional) ...
    // NEW risk limit fields:
    long maxNetLongPosition,   // -1 = not configured at firm level
    long maxNetShortPosition,
    long maxGrossPosition,
    long maxDailyNotional,
    long maxDailyQty,
    // For runtime reload atomicity:
    long maxFirmOpenExposure,  // moved here from separate map
    long maxOrderNotional
)
```

2. Add `StampedLock` for reload atomicity:

```java
// One StampedLock per firmId, held in a parallel LongObjectHashMap<StampedLock>
long readLockAcquire(int firmId)  // returns stamp
void readLockRelease(int firmId, long stamp)
// Used by LimitResolver when reading firm limits
// Used by RiskConfigReloader when replacing firm limit set
```

**Constructor additions (delegated from `market-app` wiring):**

```java
FirmRegistry(
    LongObjectHashMap<FirmRecord> firmRecords,
    boolean runtimeReloadEnabled  // true when config.source=JDBC
)
```

---

### `ParticipantRegistry`

**Existing state:** Maps `SenderCompID → ParticipantRecord`. Currently holds `suspended`, `killSwitchActive`, `authorizedSymbols`, `firmId`, `role`.

**Feature 018 additions to `ParticipantRecord`:**

```java
public record ParticipantRecord(
    int participantId,       // NEW — stable integer identity distinct from sessionId
    int firmId,
    int defaultAccountId,    // NEW — default account when FIX Account tag 1 absent
    boolean suspended,
    boolean killSwitchActive,
    Set<String> authorizedSymbols,
    ParticipantRole role,
    // NEW per-participant risk limit overrides (null = not configured at participant level)
    Long maxNetLongPosition,
    Long maxNetShortPosition,
    Long maxGrossPosition,
    Long maxDailyQty,
    Long maxDailyNotional,
    Long maxOpenExposure,
    Long maxOrderNotional
)
```

`participantId` is the stable integer identity used as accumulator keys. It is distinct from `sessionId` (which is transient, assigned at Logon). A single participant may connect from multiple `SenderCompID` values; all map to the same `participantId`.

---

### `AccountRegistry`

**Existing state:** Maps FIX Account string (tag 1) to compact `int32` accountId. Already present in `market-session` (see java-conventions.md). Populated on first use.

**Feature 018 additions:**

```java
/** Returns the defaultAccountId for the participant when FIX Account tag 1 is absent. */
int defaultAccountId(String senderCompId)
// Delegates to ParticipantRegistry.get(senderCompId).defaultAccountId()
```

The effective `accountId` for any order is determined as follows in `FIXTranslator`:

```java
String fixAccount = message.getString(Account.FIELD);  // tag 1
int accountId = (fixAccount == null || fixAccount.isEmpty())
    ? participantRegistry.get(senderCompId).defaultAccountId()
    : accountRegistry.getOrAssign(fixAccount);
```

---

### `FirmConfigLoader`

**Existing state:** Loads firm and participant config from JDBC or YAML at startup.

**Feature 018 additions:**

1. Load risk limit fields for each firm record from `market_firm_config` table (new rows added — see Database Schema section).
2. Load per-participant risk limit overrides from new `market_participant_config` table.
3. Load per-account risk limit overrides from new `market_account_config` table.
4. Populate `AccountRiskConfigRegistry`.

```java
AccountRiskConfigRegistry loadAccountRiskConfig()
// Reads market_account_config table: account_id, config_key, value rows
// Returns AccountRiskConfigRegistry populated with per-account overrides
```

---

### `ExecutionReportBuilder`

**Existing modifications from Feature 004:** Already calls `OpenOrderTracker.removeOrder()` and `FirmOpenOrderTracker.removeOrder()` on fill/cancel/expire events.

**Feature 018 additions:** After each fill notification (partial fill or full fill), also call `PositionStore`, `FirmPositionStore`, `DailyVolumeStore`, `FirmDailyVolumeStore`, and enqueue async persistence writes. All calls happen before `Session.send()` dispatches the `ExecutionReport`.

```java
// On MatchingEvent execType=PARTIAL_FILL or FILL:
int participantId = participantRegistry.get(ctx.senderCompId()).participantId();
int accountId     = ctx.accountId();
int firmId        = ctx.firmId();
int instrumentId  = ctx.instrumentId();
Side side         = ctx.side();
long fillQty      = event.fillQuantity();
long fillNotional = event.fillPrice() * fillQty;  // price units (× 10⁹) × qty

openOrderTracker.onFill(ctx.orderId(), event.fillPrice(), fillQty, event.leavesQuantity());
if (firmId != 0 && firmOpenOrderTracker != null) {
    firmOpenOrderTracker.removeOrder(firmId, event.fillPrice() * fillQty);  // partial reduction
}

positionStore.onFill(accountId, instrumentId, side, fillQty);
if (firmId != 0 && firmPositionStore != null) {
    firmPositionStore.onFill(firmId, instrumentId, side, fillQty);
}

dailyVolumeStore.onFill(accountId, instrumentId, fillQty, fillNotional);
if (firmId != 0 && firmDailyVolumeStore != null) {
    firmDailyVolumeStore.onFill(firmId, instrumentId, fillQty, fillNotional);
}

if (persister != null) {
    PositionRecord pr = positionStore.getOrCreate(accountId, instrumentId);
    persister.enqueuePositionWrite(accountId, instrumentId, pr.longQty, pr.shortQty);
    if (firmId != 0) {
        PositionRecord fpr = firmPositionStore.getOrCreate(firmId, instrumentId);
        persister.enqueueFirmPositionWrite(firmId, instrumentId, fpr.longQty, fpr.shortQty);
    }
    DailyVolumeRecord dvr = dailyVolumeStore.getOrCreate(accountId, instrumentId);
    persister.enqueueDailyVolumeWrite(accountId, instrumentId, dvr.dailyCumQty, dvr.dailyCumNotional);
    if (firmId != 0) {
        DailyVolumeRecord fdvr = firmDailyVolumeStore.getOrCreate(firmId, instrumentId);
        persister.enqueueFirmDailyVolumeWrite(firmId, instrumentId, fdvr.dailyCumQty, fdvr.dailyCumNotional);
    }
}

// Then dispatch ExecutionReport to client
```

**Constructor additions:**

```java
public ExecutionReportBuilder(
    // ... existing dependencies ...
    PositionStore positionStore,
    FirmPositionStore firmPositionStore,          // nullable
    DailyVolumeStore dailyVolumeStore,
    FirmDailyVolumeStore firmDailyVolumeStore,    // nullable
    ParticipantRegistry participantRegistry,
    RiskAccumulatorPersister persister            // nullable if YAML source
)
```

---

### `FIXTranslator`

**Existing modifications from Feature 004:** Resolves `accountId` from `AccountRegistry`, reads `firmId` from `ParticipantRegistry`, registers accepted orders into `OpenOrderTracker` and `FirmOpenOrderTracker`.

**Feature 018 additions:**

1. Resolve `participantId` from `ParticipantRegistry` and store it on `OrderContext` so `ExecutionReportBuilder` can key accumulator updates correctly:

```java
int participantId = participantRegistry.get(senderCompId).participantId();
// ... set on OrderContext
```

2. Pass `participantId` and `accountId` to `PreTradeValidator` for N-3 and N-4 checks (already done in Feature 004 but now uses `participantId` explicitly as the accumulator key).

---

### `PreTradeValidator`

**Existing state (Feature 004):** Steps 23–26 invoke `PositionStore`, `DailyVolumeStore`, and `OpenOrderTracker` checks using the limit values resolved from config.

**Feature 018 additions:**

Replace the direct config-field lookups in steps 23–26 with calls to `LimitResolver`:

```java
// Step 23: Notional value cap (N-1)
long maxNotional = limitResolver.resolve(MAX_ORDER_NOTIONAL, accountId, participantId, firmId, instrumentId);
if (maxNotional > 0 && orderNotional > maxNotional) return reject(3, "Order notional exceeds maximum");

// Step 24: Open exposure (N-2) — session-scoped
long maxExposure = limitResolver.resolve(MAX_OPEN_EXPOSURE, accountId, participantId, firmId, instrumentId);
if (maxExposure > 0 && openOrderTracker.getExposure() + orderNotional > maxExposure)
    return reject(3, "Open exposure limit exceeded");

// Step 24a: Firm open exposure (N-2F)
if (firmOpenOrderTracker != null && firmId != 0) {
    long maxFirmExposure = limitResolver.resolve(MAX_FIRM_OPEN_EXPOSURE, accountId, participantId, firmId, instrumentId);
    if (maxFirmExposure > 0 && firmOpenOrderTracker.getExposure(firmId) + orderNotional > maxFirmExposure)
        return reject(3, "Firm open exposure limit exceeded");
}

// Step 25: Position limit (N-3)
long maxNetLong  = limitResolver.resolve(MAX_NET_LONG_POSITION,  accountId, participantId, firmId, instrumentId);
long maxNetShort = limitResolver.resolve(MAX_NET_SHORT_POSITION, accountId, participantId, firmId, instrumentId);
long maxGross    = limitResolver.resolve(MAX_GROSS_POSITION,     accountId, participantId, firmId, instrumentId);
if (!positionStore.checkBuy/Sell(accountId, instrumentId, orderQty, maxNetLong, maxNetShort, maxGross))
    return reject(3, "Position limit exceeded");

// Step 26: Daily volume (N-4) — NOS only, not cancel/replace
if (!isCancelReplace) {
    long maxDailyQty      = limitResolver.resolve(MAX_DAILY_QTY,      accountId, participantId, firmId, instrumentId);
    long maxDailyNotional = limitResolver.resolve(MAX_DAILY_NOTIONAL, accountId, participantId, firmId, instrumentId);
    if (!dailyVolumeStore.checkBuy/Sell(accountId, instrumentId, orderQty, orderNotional, maxDailyQty, maxDailyNotional))
        return reject(3, "Daily volume limit exceeded");
}
```

**New constructor dependencies:**

```java
public PreTradeValidator(
    // ... existing dependencies ...
    LimitResolver limitResolver,          // NEW — replaces direct config field lookups for N-1..N-4
    PositionStore positionStore,          // already present from Feature 004; now uses accountId key
    DailyVolumeStore dailyVolumeStore     // already present from Feature 004
)
```

**`risk.limit.breach` metric:** After each limit rejection in steps 23–26, increment the `risk.limit.breach` Agrona counter for the rule ID (`N-1`, `N-2`, `N-2F`, `N-3`, `N-4`). The counter slot is pre-allocated at startup.

---

### `AdminCommandHandler`

**Existing state:** Handles session-layer admin commands (block/unblock target, halt/resume, participant suspend/unsuspend).

**Feature 018 additions:** Dispatch `RELOAD_RISK_CONFIG`, `RESET_POSITION`, and `RESET_DAILY_VOLUME` admin command types to their respective handlers:

```java
case RELOAD_RISK_CONFIG:
    ReloadResult result = riskConfigReloader.reload();
    return AdminResponse.ok("Reloaded " + result.firmRecordsReloaded() + " firm(s), "
                          + result.participantRecordsReloaded() + " participant(s)");

case RESET_POSITION:
    riskAdminCommandHandler.resetPosition(
        command.accountId(), command.instrumentId(), command.longQty(), command.shortQty());
    return AdminResponse.ok("Position reset");

case RESET_DAILY_VOLUME:
    riskAdminCommandHandler.resetDailyVolume(command.accountId(), command.instrumentId());
    return AdminResponse.ok("Daily volume reset");
```

These admin command types must be added to the `AdminCommandType` enum in `market-api` and handled in the `AdminCommand` routing logic in `AdminCommandRouter` (`market-admin`).

---

### `TradingScheduler`

**Existing state (`market-app`):** `@Scheduled` bean that calls `MarketStateManager.setPhase()` on market open/close.

**Feature 018 addition:** On the market open event, after setting `MarketStateManager` to OPEN, also trigger `DailyVolumeStore.resetAll()` and `FirmDailyVolumeStore.resetAll()`:

```java
// In TradingScheduler.marketOpen():
marketStateManager.setPhase(TradingPhase.OPEN);
dailyVolumeStore.resetAll();
if (firmDailyVolumeStore != null) {
    firmDailyVolumeStore.resetAll();
}
if (persister != null) {
    persister.enqueueDailyVolumeReset(LocalDate.now(clock));
    // Enqueues a special reset record that the flush thread handles by
    // executing: DELETE FROM market_daily_volume WHERE trading_date = ?
    // and then reinserting zero rows as needed on next fill.
}
sessionTradingStateCache.set(all instruments, OPEN);
```

The reset completes before the first order of the new session is accepted because `TradingScheduler` calls `MarketStateManager.setPhase(OPEN)` first and `PreTradeValidator` gates order acceptance on `isOpen()`.

---

### `OpenOrderTracker`

**Existing state (Feature 004):** Per-session tracker for resting count and resting notional. `tryAddOrder`, `removeOrder`, `tryReplaceOrder`.

**Feature 018 addition:** Extend `onFill` to support partial fill reduction (instead of full removal on any fill):

```java
/**
 * Called on PARTIAL_FILL event: reduces restingNotional by fillPrice x fillQty.
 * Called on FILL event (leavesQty=0): removes order entirely.
 */
void onFill(long orderId, long fillPrice, long fillQty, long leavesQty) {
    if (leavesQty == 0) {
        removeOrder(orderId);  // fully filled: remove
    } else {
        // Partial fill: reduce by fill notional
        long notional = notionalByOrderId.get(orderId);
        if (notional > 0) {
            long reduction = fillPrice * fillQty;
            notionalByOrderId.put(orderId, notional - reduction);
            restingNotional -= reduction;
        }
    }
}
```

**Initialization from `OrderContextStore` on warm start:**

```java
/** Called once after OrderContextStore is fully reconstructed (Feature 009). */
void initializeFromOrderContextStore(Iterable<OrderContext> openOrders) {
    for (OrderContext ctx : openOrders) {
        if (ctx.status() == WORKING || ctx.status() == PARTIALLY_FILLED) {
            tryAddOrder(ctx.orderId(), ctx.price() * ctx.leavesQty());
        }
    }
}
```

---

### `SessionConfiguration` (market-app)

**Existing state:** `@Configuration` class wiring `market-session` beans.

**Feature 018 additions — new beans:**

```java
@Bean
PositionStore positionStore() { return new PositionStore(); }

@Bean
@ConditionalOnBean(FirmRegistry.class)
FirmPositionStore firmPositionStore() { return new FirmPositionStore(); }

@Bean
DailyVolumeStore dailyVolumeStore() { return new DailyVolumeStore(); }

@Bean
@ConditionalOnBean(FirmRegistry.class)
FirmDailyVolumeStore firmDailyVolumeStore() { return new FirmDailyVolumeStore(); }

@Bean
LimitResolver limitResolver(
    RiskConfig riskConfig,
    InstrumentRegistry instrumentRegistry,
    ParticipantRegistry participantRegistry,
    FirmRegistry firmRegistry,
    AccountRiskConfigRegistry accountRiskConfigRegistry) { ... }

@Bean
@ConditionalOnProperty(name = "market.config.source", havingValue = "JDBC")
RiskAccumulatorPersister riskAccumulatorPersister(DataSource dataSource,
                                                   MarketProperties props) { ... }

@Bean
RiskConfigReloader riskConfigReloader(
    @Nullable DataSource dataSource, FirmRegistry firmRegistry,
    ParticipantRegistry participantRegistry, ConfigSource configSource) { ... }

@Bean
RiskAdminCommandHandler riskAdminCommandHandler(...) { ... }

@Bean
@ConditionalOnProperty(name = "market.config.source", havingValue = "JDBC")
PositionLoader positionLoader(DataSource dataSource) { ... }

@Bean
@ConditionalOnProperty(name = "market.config.source", havingValue = "JDBC")
DailyVolumeLoader dailyVolumeLoader(DataSource dataSource) { ... }
```

**Startup initialization sequence** (enforced by `ApplicationContext` dependency order):

1. `FirmConfigLoader.load()` → populates `FirmRegistry`, `ParticipantRegistry`, `AccountRiskConfigRegistry`
2. `RiskStartupValidator.validate()` → fails fast if any limit value is negative
3. `positionLoader.loadInto(positionStore)` (JDBC only)
4. `dailyVolumeLoader.loadInto(dailyVolumeStore, LocalDate.now())` (JDBC only)
5. Feature 009 recovery: `OrderContextStore` rebuilt from Chronicle Queue log
6. `openOrderTracker.initializeFromOrderContextStore(orderContextStore.allOpenOrders())`
7. `firmOpenOrderTracker.initializeFromOrderContextStore(firmId, ...)` for each firm
8. `riskAccumulatorPersister.start()` → starts flush thread
9. `MarketAcceptor` begins accepting Logon requests

---

### `MarketProperties`

**Feature 018 additions:** Add `Risk` nested record to `MarketProperties` and extend `InstrumentConfig` with per-instrument risk fields:

```java
public record MarketProperties(
    // ... existing fields ...
    Risk risk
) {
    public record Risk(
        long maxNetLongPosition,   // -1 if absent
        long maxNetShortPosition,
        long maxGrossPosition,
        long maxDailyQty,
        long maxDailyNotional,
        long maxOpenExposure,
        long maxFirmOpenExposure,
        long maxOrderNotional,
        Persist persist
    ) {
        public record Persist(
            int writeBufferSize,    // default 10000
            int flushIntervalMs     // default 500; 0 = synchronous
        ) {}
    }

    public record InstrumentConfig(
        // ... existing fields ...
        InstrumentRisk risk
    ) {
        public record InstrumentRisk(
            long maxNetLongPosition,   // -1 = inherit global
            long maxNetShortPosition,
            long maxGrossPosition,
            long maxDailyQty,
            long maxDailyNotional,
            long maxOpenExposure
        ) {}
    }
}
```

---

## Database Schema Additions

These Flyway migrations are applied at startup when `market.config.source=JDBC`.

```sql
-- V4__add_risk_tables.sql

-- Participant identity and limits
CREATE TABLE market_participants (
    participant_id  INTEGER       NOT NULL PRIMARY KEY,
    sender_comp_id  VARCHAR(64)   NOT NULL UNIQUE,
    firm_id         INTEGER       REFERENCES market_firms(firm_id),
    default_account_id INTEGER    NOT NULL DEFAULT 0,
    role            VARCHAR(10)   NOT NULL DEFAULT 'BOTH'  -- REQUESTER|DEALER|BOTH
);

CREATE TABLE market_participant_config (
    participant_id          INTEGER     NOT NULL REFERENCES market_participants(participant_id),
    config_key              VARCHAR(64) NOT NULL,
    value                   VARCHAR(255) NOT NULL,
    PRIMARY KEY (participant_id, config_key)
    -- config_key values: max-net-long-position, max-net-short-position,
    --   max-gross-position, max-daily-qty, max-daily-notional,
    --   max-open-exposure, max-order-notional
);

CREATE TABLE market_firms (
    firm_id         INTEGER       NOT NULL PRIMARY KEY,
    firm_name       VARCHAR(128)  NOT NULL
);

-- Extended firm config (added to existing market_firm_config):
-- Additional config_key values beyond those in V3:
--   max-net-long-position   (long)
--   max-net-short-position  (long)
--   max-gross-position      (long)
--   max-daily-qty           (long)
--   max-daily-notional      (long)

CREATE TABLE market_account_config (
    account_id              INTEGER     NOT NULL,
    config_key              VARCHAR(64) NOT NULL,
    value                   VARCHAR(255) NOT NULL,
    PRIMARY KEY (account_id, config_key)
    -- config_key values: same as market_participant_config
);

-- Accumulator persistence
CREATE TABLE market_positions (
    account_id      INTEGER     NOT NULL,
    instrument_id   INTEGER     NOT NULL REFERENCES market_instruments(id),
    long_qty        BIGINT      NOT NULL DEFAULT 0,
    short_qty       BIGINT      NOT NULL DEFAULT 0,
    updated_at      TIMESTAMP   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (account_id, instrument_id)
);

CREATE TABLE market_firm_positions (
    firm_id         INTEGER     NOT NULL REFERENCES market_firms(firm_id),
    instrument_id   INTEGER     NOT NULL REFERENCES market_instruments(id),
    long_qty        BIGINT      NOT NULL DEFAULT 0,
    short_qty       BIGINT      NOT NULL DEFAULT 0,
    updated_at      TIMESTAMP   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (firm_id, instrument_id)
);

CREATE TABLE market_daily_volume (
    account_id          INTEGER     NOT NULL,
    instrument_id       INTEGER     NOT NULL REFERENCES market_instruments(id),
    trading_date        DATE        NOT NULL,
    daily_cum_qty       BIGINT      NOT NULL DEFAULT 0,
    daily_cum_notional  BIGINT      NOT NULL DEFAULT 0,
    updated_at          TIMESTAMP   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (account_id, instrument_id, trading_date)
);

CREATE TABLE market_firm_daily_volume (
    firm_id             INTEGER     NOT NULL REFERENCES market_firms(firm_id),
    instrument_id       INTEGER     NOT NULL REFERENCES market_instruments(id),
    trading_date        DATE        NOT NULL,
    daily_cum_qty       BIGINT      NOT NULL DEFAULT 0,
    daily_cum_notional  BIGINT      NOT NULL DEFAULT 0,
    updated_at          TIMESTAMP   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (firm_id, instrument_id, trading_date)
);
```

---

## Data Flow

### Pre-Trade Check Path (Order Arrival, Feature 018 additions to Feature 004 flow)

```
FIX Client → SessionHandler.onMessage()
  → FIXTranslator.translateNewOrder()
    → participantId = participantRegistry.get(senderCompId).participantId()
    → accountId = accountRegistry.effectiveAccountId(senderCompId, fixAccountTag)
    → firmId = participantRegistry.get(senderCompId).firmId()
    → PreTradeValidator.validate(ctx, instrumentId, false)
        ...
        Step 23 (N-1): maxNotional = limitResolver.resolve(MAX_ORDER_NOTIONAL, accountId, participantId, firmId, instrumentId)
        Step 24 (N-2): maxExposure = limitResolver.resolve(MAX_OPEN_EXPOSURE, ...)
                       read openOrderTracker.getExposure()
        Step 24a (N-2F): maxFirmExposure = limitResolver.resolve(MAX_FIRM_OPEN_EXPOSURE, ...)
                         read firmOpenOrderTracker.getExposure(firmId)
        Step 25 (N-3): read positionStore.getOrCreate(accountId, instrumentId) under synchronized(record)
                       apply maxNetLong / maxNetShort / maxGross from limitResolver
        Step 26 (N-4): read dailyVolumeStore.getOrCreate(accountId, instrumentId) under synchronized(record)
                       apply maxDailyQty / maxDailyNotional from limitResolver
        → on breach: increment risk.limit.breach counter
        → returns null (valid) or RejectionReason
```

### Post-Fill Update Path (Fill Notification Arrival)

```
MatchingEvent (PARTIAL_FILL or FILL) arrives on per-session SpscArrayQueue
→ ExecutionReportBuilder.build(event, ctx)
    1. openOrderTracker.onFill(orderId, fillPrice, fillQty, leavesQty)
    2. firmOpenOrderTracker.onFill(firmId, fillPrice * fillQty) [if firmId != 0]
    3. positionStore.onFill(accountId, instrumentId, side, fillQty)  [synchronized on record]
    4. firmPositionStore.onFill(firmId, instrumentId, side, fillQty) [synchronized on record, if firmId != 0]
    5. dailyVolumeStore.onFill(accountId, instrumentId, fillQty, fillPrice * fillQty) [synchronized]
    6. firmDailyVolumeStore.onFill(firmId, instrumentId, ...)  [synchronized, if firmId != 0]
    7. persister.enqueuePositionWrite(...)    [non-blocking enqueue to MpscArrayQueue; JDBC only]
    8. persister.enqueueDailyVolumeWrite(...) [non-blocking enqueue; JDBC only]
    9. Session.send(ExecutionReport)          [after all accumulator updates]
```

### Admin Command: RELOAD_RISK_CONFIG

```
AdminProcess → AdminTransport → AdminCommandHandler.handle(RELOAD_RISK_CONFIG)
  → RiskConfigReloader.reload()
    → dataSource.getConnection() → read market_firm_config, market_participant_config
    → for each firmId:
        firmRegistry.acquireWriteLock(firmId)
        firmRegistry.replaceFirmRecord(firmId, newFirmRecord)
        firmRegistry.releaseWriteLock(firmId)
    → for each participantId:
        participantRegistry.replaceParticipantLimits(participantId, newLimits)
        [uses CopyOnWriteHashMap or volatile reference swap; immutable record replacement]
  → AdminResponse(OK, "Reloaded N firm(s), M participant(s)")
```

### Admin Command: RESET_POSITION

```
AdminProcess → AdminTransport → AdminCommandHandler.handle(RESET_POSITION, accountId, instrumentId, longQty, shortQty)
  → RiskAdminCommandHandler.resetPosition(accountId, instrumentId, longQty, shortQty)
    → log INFO "Resetting position (accountId=%d, instrumentId=%d): old=%s new=%s"
    → positionStore.reset(accountId, instrumentId, longQty, shortQty) [synchronized on record]
    → if JDBC: persister.enqueuePositionWrite(accountId, instrumentId, longQty, shortQty) [forced flush]
  → AdminResponse(OK, "Position reset")
```

### Market Open Reset

```
TradingScheduler.marketOpen() [@Scheduled on scheduler thread]
  → marketStateManager.setPhase(OPEN)
  → dailyVolumeStore.resetAll()         [iterates all records, synchronized per record]
  → firmDailyVolumeStore.resetAll()     [if firmDailyVolumeStore != null]
  → if JDBC: persister.enqueueDailyVolumeReset(LocalDate.now())
  → sessionTradingStateCache.set(all instruments, OPEN)
  [First order message accepted only after MarketStateManager reports OPEN]
```

---

## Configuration

### New config keys under `market.risk.*`

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| `market.risk.max-net-long-position` | `long >= 0` | absent (disabled) | Global default max net long position per participant per instrument |
| `market.risk.max-net-short-position` | `long >= 0` | absent (disabled) | Global default max net short position per participant per instrument |
| `market.risk.max-gross-position` | `long >= 0` | absent (disabled) | Global default max gross position per participant per instrument |
| `market.risk.max-daily-qty` | `long >= 0` | absent (disabled) | Global default max daily filled quantity per participant per instrument |
| `market.risk.max-daily-notional` | `long >= 0` | absent (disabled) | Global default max daily filled notional per participant per instrument |
| `market.risk.max-open-exposure` | `long >= 0` | absent (disabled) | Global default max resting notional per session |
| `market.risk.max-firm-open-exposure` | `long >= 0` | `0` (disabled) | Global default max resting notional aggregated across a firm |
| `market.risk.persist.write-buffer-size` | `int >= 1` | `10000` | Async persistence write buffer capacity (entries) |
| `market.risk.persist.flush-interval-ms` | `int >= 0` | `500` | Max delay before flush; `0` = synchronous (hot-path latency impact) |

### New config keys under `market.instruments[*].risk.*`

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| `market.instruments[*].risk.max-net-long-position` | `long >= 0` | absent (inherits global) | Per-instrument override; `0` = explicitly no limit for this instrument |
| `market.instruments[*].risk.max-net-short-position` | `long >= 0` | absent (inherits global) | Per-instrument net short position limit |
| `market.instruments[*].risk.max-gross-position` | `long >= 0` | absent (inherits global) | Per-instrument gross position limit |
| `market.instruments[*].risk.max-daily-qty` | `long >= 0` | absent (inherits global) | Per-instrument daily quantity limit |
| `market.instruments[*].risk.max-daily-notional` | `long >= 0` | absent (inherits global) | Per-instrument daily notional limit |
| `market.instruments[*].risk.max-open-exposure` | `long >= 0` | absent (inherits global) | Per-instrument open exposure limit |

### Existing config keys used by Feature 018

These keys are defined in Feature 004 but consumed by Feature 018 stores/limits:

| Key | Feature 004 rule | Feature 018 usage |
|-----|-----------------|-------------------|
| `market.pre-trade.max-order-notional` | N-1 | Passed through `LimitResolver` as global `MAX_ORDER_NOTIONAL` default |
| `market.pre-trade.max-open-exposure` | N-2 | Global `MAX_OPEN_EXPOSURE` default in `LimitResolver` |
| `market.pre-trade.max-firm-open-exposure` | N-2F | Global `MAX_FIRM_OPEN_EXPOSURE` default |

Feature 018 does not redefine these keys; it extends their resolution through the five-level chain.

---

## Concurrency Notes

### Thread ownership by state component

| State | Owning Thread(s) | Synchronization |
|-------|-----------------|-----------------|
| `PositionRecord` (per accountId+instrumentId) | Multiple session threads sharing same participant | `synchronized (record)` — both pre-trade check read and fill-notification write acquire this lock |
| `FirmPositionStore.PositionRecord` (per firmId+instrumentId) | Multiple session threads sharing same firm | `synchronized (record)` |
| `DailyVolumeRecord` (per accountId+instrumentId) | Multiple session threads + TradingScheduler (reset) | `synchronized (record)` |
| `FirmDailyVolumeStore.DailyVolumeRecord` | Multiple session threads + TradingScheduler (reset) | `synchronized (record)` |
| `OpenOrderTracker` (per session) | One session thread (T1) | None — single-threaded per session |
| `FirmOpenOrderTracker.FirmExposureRecord` | Multiple session threads sharing same firm | `synchronized (record)` — from Feature 004 |
| `FirmRegistry.FirmRecord` limits | Session threads (read) + admin command thread (reload) | `StampedLock` per firmId: session threads take optimistic read stamp; reloader takes write stamp per firm |
| `ParticipantRegistry.ParticipantRecord` limits | Session threads (read) + admin command thread (reload) | Immutable record replacement: `ConcurrentHashMap<String, ParticipantRecord>` with `computeIfPresent` for atomic replacement |
| `RiskAccumulatorPersister` write buffer | Session threads (enqueue) + flush thread (drain) | `MpscArrayQueue` (JCTools) — wait-free enqueue from multiple producers |
| `TradingScheduler` → `DailyVolumeStore.resetAll()` | Scheduler thread | Calls `synchronized (record)` per record; records locked during reset |
| Risk limit breach counters | Session threads | Pre-allocated Agrona counter slots: `AtomicLong` semantics via `CountersManager.setCounterValue()` |

### Contention profile

- **Cross-session same-participant fills on the same instrument:** `PositionRecord` and `DailyVolumeRecord` are locked. These events (two sessions for the same participant simultaneously filling the same instrument) are rare. Lock hold time is ~10 ns (two `long` increments). No starvation concern for < 100 sessions per firm.
- **`FirmRegistry` reload during high order flow:** The write lock is held only during the replacement of one firm's record (a single field assignment to a `volatile` reference in the hash map entry). The read path uses an optimistic `StampedLock` read stamp — if validation fails (rare, during reload), it falls back to a pessimistic read. Orders in flight at reload time see either old limits or new limits; neither case causes incorrect behavior.
- **`RiskAccumulatorPersister` buffer full:** `MpscArrayQueue.offer()` is wait-free. A full buffer causes the write to be dropped; in-memory values remain authoritative. No blocking on the session thread.

### `GtdExpiryMonitor` and accumulator state

As specified in Feature 004, `GtdExpiryMonitor` (thread T11) does **not** directly update `OpenOrderTracker`. It enqueues a `Cancel` command. The `OpenOrderTracker` decrement happens when the `MatchingEvent(CANCELLED)` arrives on the session SPSC queue and is processed by `ExecutionReportBuilder` on T1. This avoids a cross-thread data race on per-session state. `PositionStore` and `DailyVolumeStore` are unaffected by cancel/expire events.

---

## Error Handling

| Condition | Behavior |
|-----------|----------|
| Negative limit value at startup | `RiskStartupValidator` returns error; `MarketConfigValidator` fails process startup with batch error report |
| Asymmetric net position limits | WARN logged at startup; process starts |
| `max-gross-position < max-net-long + max-net-short` | WARN logged at startup; process starts |
| Firm-level limits configured, `FirmRegistry` not instantiated | WARN logged; firm-level checks are no-ops |
| `RELOAD_RISK_CONFIG` with `market.config.source=YAML` | `RiskConfigReloader.reload()` throws `UnsupportedOperationException`; `AdminCommandHandler` converts to `AdminResponse(ERROR, "RELOAD_RISK_CONFIG requires market.config.source=JDBC")` |
| `RELOAD_RISK_CONFIG` during high order flow | Per-firm `StampedLock` write stamp ensures atomicity; orders see either old or new limits for that firm, never a partial set |
| Position reset while orders are resting | Reset applied immediately; resting orders not cancelled; operator responsibility for consistency |
| Admin position reset on YAML source | In-memory `PositionStore` reset succeeds; no JDBC write; response indicates persistence not available |
| Async persistence write buffer overflow | Write dropped; `risk.persist.dropped-writes` Agrona counter incremented; in-memory accumulator unchanged and authoritative |
| Warm start with undercounted persisted fills | `PositionStore` initializes from persisted values; declared limitation of async persistence design |
| `PositionStore` not yet initialized when first order arrives | Startup initialization sequence ensures all stores are loaded before `MarketAcceptor` accepts Logon requests; gated by `RecoveryHealthIndicator` |
| Fill notification for orderId absent from `OpenOrderTracker` | Log WARN and skip; matching layer is the authority for order state |
| `OpenOrderTracker` entry missing for orderId during initialization | Log WARN and skip; defensive handling per Feature 018 design |
| `DailyVolumeStore` reset during in-flight fill | Per-record lock serializes; fill counts in old day or new day, never split |
| No fill events before market open reset | `resetAll()` is a no-op on empty records; no error |
| Topology A (YAML source): `PositionStore` and `DailyVolumeStore` start empty | Correct and documented; declared limitation for Topology A |

---

## Acceptance Criteria Mapping

| AC ID | Implementing Class(es) | Test Class |
|-------|----------------------|------------|
| AC-018-01 | `PositionStore.onFill()` | `PositionStoreTest` |
| AC-018-02 | `PositionStore` — not updated from `FIXTranslator` (only from `ExecutionReportBuilder`) | `PositionStoreTest` |
| AC-018-03 | `PositionStore.onFill(side=BUY → longQty++; SELL → shortQty++)` | `PositionStoreTest` |
| AC-018-04 | `PositionRecord.netQty` derived in `LimitResolver` check as `longQty - shortQty` | `PositionStoreTest` |
| AC-018-05 | `FirmPositionStore.onFill()` called from `ExecutionReportBuilder` when `firmId != 0` | `FirmPositionStoreTest` |
| AC-018-06 | `ExecutionReportBuilder`: `if (firmId != 0)` guard on all firm store calls | `FirmPositionStoreTest` |
| AC-018-07 | `DailyVolumeStore.resetAll()` called from `TradingScheduler.marketOpen()` | `TradingSchedulerIntegrationTest` |
| AC-018-08 | `DailyVolumeStore.resetAll()` zeros `dailyCumNotional` | `TradingSchedulerIntegrationTest` |
| AC-018-09 | `FirmDailyVolumeStore.resetAll()` called from `TradingScheduler.marketOpen()` | `TradingSchedulerIntegrationTest` |
| AC-018-10 | `PositionLoader.loadInto()` reads `market_positions` table | `PositionLoaderTest` (integration) |
| AC-018-11 | `DailyVolumeLoader.loadInto()` filters `WHERE trading_date = ?` | `DailyVolumeLoaderTest` (integration) |
| AC-018-12 | `OpenOrderTracker.tryAddOrder()` / `onFill(leavesQty=0)` → `removeOrder()` | `OpenOrderTrackerTest`, `OpenOrderTrackerLifecycleTest` |
| AC-018-13 | `OpenOrderTracker.onFill(leavesQty>0)` reduces `restingNotional` by `fillPrice x fillQty` | `OpenOrderTrackerTest`, `OpenOrderTrackerLifecycleTest` |
| AC-018-14 | `OpenOrderTracker.removeOrder()` removes remaining `leavesQty x price` on cancel | `OpenOrderTrackerTest`, `OpenOrderTrackerLifecycleTest` |
| AC-018-15 | `FirmOpenOrderTracker` called from `ExecutionReportBuilder` for two sessions sharing firmId | `FirmOpenOrderTrackerTest`, `FirmOpenOrderTrackerCancelReplaceTest` |
| AC-018-EXPREL-1 | `OpenOrderTracker.removeOrder()` releases full notional and `tryAddOrder()` accepts a fresh add up to the limit after FILL/CANCEL/REJECT terminal | `OpenOrderTrackerLifecycleTest` |
| AC-018-EXPREL-2 | `FirmOpenOrderTracker.tryReplaceOrder()` recomputes running sum on delta-up, delta-down, and breach (rollback) paths; cancel after replace releases the post-replace notional | `FirmOpenOrderTrackerCancelReplaceTest` |
| AC-018-16 | `LimitResolver.resolve()` returns per-instrument value when configured; global ignored | `LimitResolverTest` |
| AC-018-17 | `LimitResolver.resolve()` returns 0L for per-instrument zero → check skipped | `LimitResolverTest` |
| AC-018-18 | `LimitResolver.resolve()` precedence: account > participant > firm > instrument > global | `LimitResolverTest` |
| AC-018-19 | `RiskConfigReloader.reload()` + `FirmRegistry` write lock; subsequent check uses new limit | `RiskConfigReloaderIntegrationTest` |
| AC-018-20 | `RiskConfigReloader.reload()` throws when `configSource=YAML`; `AdminCommandHandler` returns error | `RiskConfigReloaderTest` |
| AC-018-21 | `RiskAdminCommandHandler.resetPosition()` updates in-memory + JDBC | `RiskAdminCommandHandlerIntegrationTest` |
| AC-018-22 | Position reset does not call `SessionDispatcher.send()` | `RiskAdminCommandHandlerTest` |
| AC-018-23 | `RiskAdminCommandHandler.resetDailyVolume()` zeros `DailyVolumeStore` | `RiskAdminCommandHandlerTest` |
| AC-018-24 | `RiskStartupValidator.validate()` returns error for negative value; `MarketConfigValidator` fails startup | `RiskStartupValidatorTest` |
| AC-018-25 | `FirmRegistry` not instantiated when no firm features configured; firm store calls skipped | `FirmRegistryConditionalTest` |
| AC-018-26 | Two session threads updating shared `PositionRecord` concurrently produce correct totals | `PositionStoreConcurrencyTest` |
| AC-018-27 | YAML source: `PositionStore` starts empty; `PositionLoader` not instantiated | `PositionStoreTopologyATest` |
| AC-018-28 | YAML source: `RELOAD_RISK_CONFIG` returns error; position reset succeeds in-memory only | `RiskAdminCommandHandlerTopologyATest` |
| AC-018-29 | Buffer-full `enqueuePositionWrite()` drops entry; `risk.persist.dropped-writes` incremented; in-memory unchanged | `RiskAccumulatorPersisterTest` |
| AC-018-30 | `RiskMetricsReporter.report()` reads `PositionStore` and writes Agrona counter slot | `RiskMetricsReporterTest` |
| AC-018-31 | `PreTradeValidator` increments `risk.limit.breach` counter on each rejection at steps 23–26 | `PreTradeValidatorRiskLimitsTest` |
| AC-018-32 | `OpenOrderTracker.initializeFromOrderContextStore()` counts orders with status WORKING/PARTIALLY_FILLED | `OpenOrderTrackerInitTest` (integration) |
| AC-018-33 | `LimitResolver`: global absent, per-instrument configured → per-instrument limit applies | `LimitResolverTest` |
| AC-018-34 | `LimitResolver`: both global and per-instrument configured → per-instrument wins | `LimitResolverTest` |
| AC-018-35 | `FIXTranslator` uses `accountRegistry.effectiveAccountId()` when FIX Account tag 1 present | `FIXTranslatorAccountTest` |

---

## Dependencies on Other Features

| Feature | Dependency |
|---------|-----------|
| Feature 004 — Pre-Trade Checks | Enforcement rules N-1 through N-4 and N-2F call `LimitResolver` and the accumulator stores defined here. Feature 018 supplies the stores; Feature 004 supplies the enforcement points in `PreTradeValidator`. `PositionStore`, `DailyVolumeStore`, `FirmOpenOrderTracker`, and `OpenOrderTracker` are introduced in Feature 004 and extended here. |
| Feature 009 — Persistence | `OrderContextStore` (rebuilt from Chronicle Queue log by Feature 009) is the source for `OpenOrderTracker` initialization on warm start. `OpenOrderTracker.initializeFromOrderContextStore()` must be called after Feature 009 recovery completes and before the first Logon is accepted. |
| Feature 010 — Observability | Risk accumulator metrics are exposed via the standard Agrona counter + `MetricsReporter` bridge. `RiskMetricsReporter.report()` is called from `MetricsReporter` on thread T-MET. |
| Feature 021 — Operator Admin API | `RELOAD_RISK_CONFIG`, `RESET_POSITION`, and `RESET_DAILY_VOLUME` admin command types must be added to `AdminCommandType` enum in `market-api` and routed to the session process by `AdminCommandRouter` in `market-admin`. Feature 018 defines the session-layer behavior of those commands. |
| Feature 027 — Rate Limiting | `FirmRegistry` is shared between Feature 018 (position/volume limits) and Feature 027 (`FirmTokenBucketRegistry`). Both use the same `firmId` integer identity. The `StampedLock` reload mechanism added to `FirmRegistry` for Feature 018 does not interfere with rate limiting reads (which do not use `FirmRegistry` directly — they use `FirmTokenBucketRegistry`). |
| Feature 028 — Order Audit Trail | `RiskAccumulatorPersister` uses the same async off-path write pattern as the audit trail: a bounded `MpscArrayQueue`, a background flush thread, and dropped-write metrics. In a production deployment, the two flush threads may share the same `DataSource` connection pool but are independent threads. |
| Feature 029 — Trade Bust / Correction | A busted trade triggers position and daily volume corrections via `RiskAdminCommandHandler.resetPosition()` and `resetDailyVolume()` after the bust processing completes. Feature 029 is responsible for calling those methods; Feature 018 only defines the reset behavior. |
