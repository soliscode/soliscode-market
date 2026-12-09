# Feature Implementation Design: 029 — End-of-Day Processing

> Source: docs/system-design/features/029-end-of-day-processing/
> Status: In scope, not yet implemented.
>
> **As implemented (T-0238 to T-0248).** This design predates the implementation; where they differ, [requirements.md](../../system-design/features/029-end-of-day-processing/requirements.md) Rule EOD-1a is the reference. In particular: the end-of-day run (`EndOfDayRun`, session layer) has three triggers (`market.eod.trigger`: `SCHEDULE`, `MANUAL`, `ADMIN_CUT` with `market.eod.admin-cut-time`); it sends `CANCEL_ALL_DAY` and `EOD_CUT` through the matching command path (no sequencer injection port, T-0247) and settles up to the `EOD_CUT` marker; the daily volume counters are reset by each run. `market.eod.trigger-mode` and `market.eod.reset-time` are retired (T-0248).
>
> **As implemented (T-0599, ADR 062).** There is no watermark and no floor: `EodWatermark`, `FileEodWatermark`, `InMemoryEodWatermark`, `EodCutLocator` and `SettlementCuts` are removed, and nothing is saved but the settlement files. Each source's dates are found from its own day-end records (`DayEnds`, `DayEndIndex`); on a matching cluster each shard is a source of its own, read from a member's recording of its output (`ClusterSettlementSources`, `OutputFollower`). The sections below that name the watermark are the original design; "Where a date's records are, as implemented (T-0599, ADR 062)" describes what is built.
>
> **As implemented (T-0523, ADR 061).** `EOD_CUT` (command and event) and the run's venue-wide `CANCEL_ALL_DAY` are replaced by one venue command, `CLOSE_DAY` (command type 9), answered by each shard's `DAY_CLOSED` (event type 7); `EndOfDayLedger`, `end-of-day.last` and `market.eod.state-dir` are removed, and no process saves a business date. The run's knowledge of each shard comes from its records, settlement settles each date every shard has closed that has no file, and the daily volumes are reset at each shard's close, from its record. "The end-of-day run, as implemented (T-0523)" below names the classes; where this design names `EOD_CUT`, `EodCutEvent` or the cut's injection, read it as that section says.

---

## Summary

End-of-day processing is handled by a new dedicated `market-eod` module that is fully isolated from the matching, session, and sequencer layers. The module supports two trigger modes — scheduled close (tailing the event log for a `MarketStateChangedEvent` with state `CLOSED`) and administrative cut (wall-clock schedule) — and two settlement modes: EOD batch and continuous rolling T+N. At cut time, an `EodController` calls `SequencerInjectionPort.injectPair()` to atomically inject a `CancelAll(Day)` command followed by an `EOD_CUT` marker into the sequencer log, receiving both assigned sequence numbers in a single synchronous call. An `EodProcessor` then tails the event log from the start of the business day (or from its flat-file `EodWatermark` if a prior partial run was interrupted), accumulates fill, bust, and correction events up to the `EOD_CUT` position using a `SettlementPositionAccumulator`, and writes the result atomically via `SettlementFormat` (default `CsvSettlementFormat`). A `FileEodWatermark` records the last committed log position alongside the settlement file using the same temp-then-rename protocol. A separate `ContinuousSettlementJob` runs on its own wall-clock schedule and resolves fills by T+N settlement date independently of the EOD cut trigger. All Spring wiring lives in `market-app` (`EodConfiguration` bean factory, `EodResetScheduler` scheduled bean). The `market-eod` module depends only on `market-api`.

---

## Decisions

| # | Decision | Choice | Rationale |
|---|----------|--------|-----------|
| D-1 | Position accumulator data structure | B: Agrona `Long2ObjectHashMap<PositionAccumulator>` keyed on a packed `long` (`accountId << 32 \| instrumentId`). No boxing, consistent with codebase conventions, already a dependency via `market-api`. | Matches the `LongHashMap` / `Int2ObjectHashMap` patterns used throughout the codebase. The packed key is allocation-free and avoids a two-level map. Bounded by the number of active `(account, instrument)` pairs per business day. |
| D-2 | Sequencer command injection API shape | A: Define a new `SequencerInjectionPort` interface in `market-api` with a single method `injectPair(ByteBuffer first, ByteBuffer second): InjectionResult` returning both assigned sequence numbers. `market-sequencer` provides the implementation; `market-app` wires it into `EodController`. Easy to stub in tests; explicit about purpose. | A single atomic call guarantees the two commands receive consecutive sequence numbers with no interleaving. Synchronous blocking is consistent with Feature 022's admin command pattern. The interface lives in `market-api` so `market-eod` depends only on `market-api` and can be tested with a stub. |
| D-3 | DailyVolumeStore reset signalling | B: `@Scheduled` component in `market-app` (`EodResetScheduler` bean) owns the reset-time schedule and calls `DailyVolumeStore.reset()` directly. No cross-layer callback interface in `market-api`; entirely a deployment wiring concern. | For 24/7 markets there is no `CLOSED` transition to signal reset. A configured wall-clock time provides a stable, predictable reset boundary. Decoupling from the settlement pipeline means a slow settlement run does not delay risk accumulator resets for the next day. A Spring `@Scheduled` in `market-app` is the established pattern for this type of background trigger. |
| D-4 | Event log access interface | A: Define a new `EodEventSource` interface in `market-api` providing a typed stream of `FillEvent`, `BustEvent`, `CorrectionEvent`, and `EodCutEvent` up to a given sequence number. Two implementations in `market-eod`: `ChronicleQueueEodEventSource` and `AuditStoreEodEventSource`, selected by `market-app` wiring. | Keeps `market-eod` free of Chronicle Queue and audit store compile-time dependencies. The interface is testable with a simple stub. The two implementations cover Topology B/C (direct event log access) and the fallback path (audit store). |
| D-5 | SettlementFormat interface placement | A: Define `SettlementFormat` interface in `market-eod` (not `market-api`). Default `CsvSettlementFormat` implementation in `market-eod`. Custom formats registered via `market-app` bean wiring. Promote to `market-api` only if a second consumer emerges. | The format interface has no cross-module consumers today. Keeping it in `market-eod` minimises the `market-api` surface area per the module constraint "minimal surface area". |
| D-6 | Continuous settlement job implementation | A: `ContinuousSettlementJob` is a distinct class in `market-eod` that shares `SettlementFormat`, the atomic-write utility, and `EodEventSource` but has its own accumulation loop and scheduling logic. Independently testable; matches the design.md "two independent components" framing. | Shared components (format, atomic write, event source) are reused without coupling the two jobs' control flows. The continuous job has a different looping condition (settlement date = today rather than event log position <= cutSeqNo) that does not fit cleanly into the EOD batch path. |
| D-7 | EodWatermark storage implementation | A: Define `EodWatermark` interface in `market-eod` with `FileEodWatermark` implementation (temp-then-rename atomic write) and `InMemoryEodWatermark` for tests. Self-contained within `market-eod`; write protocol (once, atomically with settlement file) is distinct from `market-audit`'s per-batch watermark. | Zero infrastructure dependency; consistent with the atomic-rename pattern used for the settlement file itself. Single checkpoint on settlement file write: either both file and watermark exist, or neither exists, enabling a clean replay invariant. |

---

## Affected Modules

| Module | Impact | Description |
|--------|--------|-------------|
| `market-api` | Add | `SequencerInjectionPort` interface, `InjectionResult` record, `EodEventSource` interface, `FillEvent` record, `BustEvent` record, `CorrectionEvent` record, `EodCutEvent` record; new `commandType` value `EOD_CUT` (9) and `CancelAll` sub-type flag for Day/GTD cancellation |
| `market-eod` | New module | `EodController`, `EodProcessor`, `ContinuousSettlementJob`, `SettlementPositionAccumulator`, `PositionAccumulator`, `SettlementRecord`, `SettlementFormat`, `CsvSettlementFormat`, `EodWatermark`, `FileEodWatermark`, `InMemoryEodWatermark`, `ChronicleQueueEodEventSource`, `AuditStoreEodEventSource`, `BusinessCalendar`, `EodMetrics` |
| `market-sequencer` | Add | `SequencerInjectionPort` implementation in `SequencerProcessor`; handles the paired injection request from `EodController` |
| `market-matching` | Modify | `InstrumentProcessor` and `MdSbeInstrumentRouter` treat `commandType=9` (`EOD_CUT`) as a pass-through: append to event log with no matching action; treat `CancelAll(Day)` sub-type by cancelling Day and past-GTD resting orders |
| `market-app` | Add | `EodConfiguration` bean factory class, `EodResetScheduler` scheduled component; `MarketProperties` extended with `Eod` nested record; `MarketConfigValidator` extended with EOD config validation rules; `market-eod` module added as a dependency |

---

## SBE Wire Format Changes

### New MatchingCommand commandType: EOD_CUT (9)

The existing `MatchingCommand` SBE schema (templateId=1) is extended with a new `commandType` value. The wire frame layout is unchanged (72 bytes). The new value is a pass-through to the event log; the matching layer emits a corresponding `EodCutEvent` to the event log at the same log position.

| Field | Value | Notes |
|-------|-------|-------|
| `commandType` | `9` | New: `EOD_CUT` |
| `instrumentId` | Shard scope packed into `instrumentId` field (0 = all instruments in shard) | Used by matching to tag the event log entry |
| `orderId` | `businessDate` encoded as `yyyyMMdd` long | Business date the marker covers |
| `price` | Cut timestamp nanoseconds (wall clock) | Nanosecond precision; informational only |
| All other fields | 0 | Unused for this command type |

Updated `MatchingCommand.commandType` full table:

| Value | Name |
|-------|------|
| 1 | NewOrder |
| 2 | Cancel |
| 3 | CancelReplace |
| 4 | CancelAll |
| 5 | StateTransition |
| 6 | KillSwitchSession |
| 7 | KillSwitchFirm |
| 8 | KillSwitchAccount |
| **9** | **EodCut** |

### CancelAll Day Sub-type

The existing `CancelAll` command (`commandType=4`) is extended with a sub-type discriminator carried in the `side` field (currently unused for `CancelAll`):

| `side` value | Meaning |
|-------------|---------|
| `0` | CancelAll for session (cancel-on-disconnect — existing) |
| `1` | CancelAll Day: cancel resting `Day` orders, past-expiry `GTD` orders, and (when `gtc-carry-over=false`) resting `GTC` orders; also cancels Day-TIF stop list orders in `RESTING` (`PENDING_TRIGGER`) state |

The `price` field carries the cut date as `yyyyMMdd` long for `side=1` to allow the matching layer to evaluate GTD expiry and to determine stop list sweep scope.

**GTC carry-over flag encoding:** The `flags` field (currently unused for `CancelAll`) carries the `gtc-carry-over` boolean as bit 0: `0 = false` (cancel GTC orders), `1 = true` (preserve GTC orders). The `InstrumentProcessor` reads this flag before iterating resting GTC orders.

**Stop list sweep in `InstrumentProcessor`:** When `commandType=4, side=1` is applied, the matching layer iterates the `StopList` and cancels entries in `RESTING` (`PENDING_TRIGGER`) state whose `TimeInForce` falls within the applicable cancellation scope. Entries in `TRIGGERED_PENDING` or `REMOVED` state are skipped. The triggered stop's synthetic command has already been submitted at a sequence number lower than `CancelAll(Day)`; the resulting CLOB order is cancelled by the same `CancelAll(Day)` sweep as a normal Day book order.

**ExecType for EOD cancellations:** All orders cancelled by `CancelAll(Day)` — including past-expiry GTD orders — receive `ExecType=4 (Cancelled)`. The `Text` field distinguishes the cause:
- Day-TIF orders: `Text="Day order cancelled at EOD"`
- Past-expiry GTD orders cancelled by the sweep: `Text="GTD order cancelled at EOD"`
- Day-TIF stop list orders (RESTING state): `Text="Day stop order cancelled at EOD"`

This intentionally differs from intraday GTD expiry via `GtdExpiryMonitor`, which uses `ExecType=C (Expired)`. The rule is: `ExecType=C` only when the `GtdExpiryMonitor` fires mid-day; `ExecType=4` for all EOD sweep cancellations regardless of TIF.

### New EodCutEvent in MatchingEvent log

The matching layer writes an additional event type to the event log when it processes `commandType=9`. This uses the existing `MatchingEvent` SBE frame (templateId=2) with a new `eventType` value:

| Value | Name | Meaning |
|-------|------|---------|
| 1 | ExecReport | Existing |
| 2 | BookChanged | Existing (off-path) |
| 3 | PriceReference | Existing (session SPSC) |
| 4 | PhaseChange | Existing |
| 5 | KillSwitchAck | Existing |
| **6** | **EodCut** | New: emitted to event log when `commandType=9` is processed |

The `EodCut` event in the event log carries: `orderId` = business date, `fillPrice` = cut timestamp nanoseconds, `leavesQuantity` = `cutSeqNo` (sequence number of this event log entry).

---

## New Classes

### SequencerInjectionPort (`com.soliscode.market.api`)

**Purpose:** Interface defining the contract for atomically injecting a pair of commands into the sequencer log and receiving their assigned sequence numbers. Used by `EodController` to inject `CancelAll(Day)` and `EOD_CUT` as consecutive entries.

**Module:** `market-api`

**Thread safety:** Implementations must document their threading contract. Called from the EOD controller thread only (single writer). The `market-sequencer` implementation routes the call through the `MpscArrayQueue`; the return is synchronous (blocks until the sequencer thread confirms both entries are appended).

**Dependencies:** `java.nio.ByteBuffer`

#### Key Methods

```java
public interface SequencerInjectionPort {
    /**
     * Atomically injects two commands into the sequencer log, returning
     * the assigned sequence numbers for both.
     *
     * <p>Blocks until both commands are appended and sequence numbers are
     * confirmed by the sequencer thread. The two commands are guaranteed
     * to receive consecutive sequence numbers with no interleaving.</p>
     *
     * @param first  encoded first command (e.g. CancelAll(Day))
     * @param second encoded second command (e.g. EOD_CUT)
     * @return InjectionResult containing both assigned sequence numbers
     * @throws InjectionException if the sequencer is unavailable after retries
     */
    InjectionResult injectPair(java.nio.ByteBuffer first, java.nio.ByteBuffer second);
}
```

#### State

Stateless interface; all state is in implementations.

---

### InjectionResult (`com.soliscode.market.api`)

**Purpose:** Immutable record returned by `SequencerInjectionPort.injectPair()` carrying the assigned sequence numbers for both injected commands.

**Module:** `market-api`

**Thread safety:** Immutable record; safe for any use.

**Dependencies:** None (JDK only)

#### Key Methods

```java
public record InjectionResult(long firstSeqNo, long secondSeqNo) {}
```

#### State

`firstSeqNo`: sequence number assigned to the first command (e.g. `CancelAll(Day)`).
`secondSeqNo`: sequence number assigned to the second command (e.g. `EOD_CUT`).

---

### EodEventSource (`com.soliscode.market.api`)

**Purpose:** Interface for reading a typed stream of EOD-relevant events (`FillEvent`, `BustEvent`, `CorrectionEvent`, `EodCutEvent`) from the event log or audit store. Abstracts the difference between Chronicle Queue (Topology B/C) and audit store access.

**Module:** `market-api`

**Thread safety:** Single-threaded access only. Each `EodProcessor` or `ContinuousSettlementJob` holds its own instance.

**Dependencies:** `FillEvent`, `BustEvent`, `CorrectionEvent`, `EodCutEvent` (all in `market-api`)

#### Key Methods

```java
public interface EodEventSource extends AutoCloseable {
    /**
     * Positions the source at the given event log position.
     * Subsequent calls to next() will start from this position.
     */
    void seekTo(long position);

    /**
     * Returns true if there is at least one unread event at or before maxSeqNo.
     */
    boolean hasNext(long maxSeqNo);

    /**
     * Returns the next event, which may be a FillEvent, BustEvent,
     * CorrectionEvent, or EodCutEvent. Returns null if no event is available.
     *
     * <p>The returned object is valid only until the next call to next().</p>
     */
    Object next();

    /**
     * Returns the log position of the most recently returned event.
     */
    long currentPosition();
}
```

#### State

Position cursor tracking current read offset in the event log or audit store.

---

### FillEvent, BustEvent, CorrectionEvent, EodCutEvent (`com.soliscode.market.api`)

**Purpose:** Typed event records surfaced by `EodEventSource`. Used by `EodProcessor` and `ContinuousSettlementJob` to accumulate settlement positions without depending on matching-layer internals.

**Module:** `market-api`

**Thread safety:** Immutable records (or flyweights valid only until next call — implementations may use either pattern).

#### State

**FillEvent:** `long seqNo, long orderId, int accountId, int instrumentId, int side, long fillPrice, long fillQuantity, long executionDateYYYYMMDD`

**BustEvent:** `long seqNo, long fillSeqNo, int accountId, int instrumentId, int side, long fillPrice, long fillQuantity`

**CorrectionEvent:** `long seqNo, long fillSeqNo, int accountId, int instrumentId, int side, long originalFillPrice, long originalFillQuantity, long correctedFillPrice, long correctedFillQuantity`

**EodCutEvent:** `long seqNo, long businessDateYYYYMMDD, long cutTimestampNanos`

---

### EodController (`com.soliscode.market.eod`)

**Purpose:** Top-level orchestrator for an EOD run. Monitors the event log for `MarketStateChangedEvent(CLOSED)` (scheduled-close mode) or fires at the configured wall-clock time (administrative-cut mode). Calls `SequencerInjectionPort.injectPair()` to inject `CancelAll(Day)` and `EOD_CUT` synchronously, then delegates to `EodProcessor`.

**Module:** `market-eod`

**Thread safety:** Single-threaded; runs on a dedicated EOD controller thread managed by `market-app`.

**Dependencies:** `SequencerInjectionPort` (via `market-api`), `EodEventSource` (for CLOSED-event detection in scheduled-close mode), `EodProcessor`

#### Key Methods

- `void runScheduledClose(int instrumentId)` — called when a `CLOSED` event is detected for one or more instruments; encodes and injects the two commands, calls `eodProcessor.run(cutSeqNo, businessDate)`, then calls `runNextDayInit()` after successful processor completion
- `void runAdminCut(LocalDate businessDate)` — called by `market-app`'s `EodResetScheduler` or by the operator admin API at the configured cut time; same injection and delegation flow; does not call `runNextDayInit()` (24/7 market, no PRE_OPEN transition)
- `void runNextDayInit(LocalDate businessDate)` — executes the 6-step next-day initialization sequence (scheduled-close markets only): (1) `DailyVolumeStore` reset, (2) GTD expiry scan, (3) GTC re-validation when `gtc-carry-over=true`, (4) stop list scan for `TRIGGERED_PENDING` validity, (5) `TradingState` transition to `PRE_OPEN`, (6) `OpenOrderTracker` re-initialization. Blocks until all six steps complete before returning.
- `void recoverOnStartup()` — checks for an incomplete EOD run on startup using two sequential phases: Phase 1 checks the command log for `EOD_CUT` and re-injects if absent (Sub-case A); Phase 2 checks the settlement file and watermark to resume the accumulation pass if needed (Sub-case B)

#### State

- `SequencerInjectionPort injectionPort`
- `EodProcessor eodProcessor`
- `EodEventSource eventSource` — used for CLOSED-event tailing in scheduled-close mode
- `EodControllerConfig config` — trigger mode, admin-cut time, shard ID, output directory

---

### EodProcessor (`com.soliscode.market.eod`)

**Purpose:** Tails the event log from the start of the business day (or from the `EodWatermark` position if a watermark exists and the settlement file is absent), accumulates fill/bust/correction events up to the `EOD_CUT` sequence number, and writes the settlement file atomically.

**Module:** `market-eod`

**Thread safety:** Single-threaded; called from `EodController` on the EOD controller thread.

**Dependencies:** `EodEventSource`, `EodWatermark`, `SettlementPositionAccumulator`, `SettlementFormat`, `EodMetrics`

#### Key Methods

- `void run(long cutSeqNo, LocalDate businessDate)` — main entry point; checks settlement file existence, loads watermark, tails event log, calls `accumulator.accumulate(event)` for each event up to `cutSeqNo`, then writes the settlement file and watermark atomically
- `void handlePostSnapshotBust(BustEvent event, LocalDate businessDate)` — called when a bust/correction event is detected after the settlement file has been written; writes a correction record file

#### State

- `EodEventSource eventSource`
- `EodWatermark watermark`
- `SettlementPositionAccumulator accumulator`
- `SettlementFormat format`
- `Path outputDir`
- `Path correctionOutputDir`
- `EodMetrics metrics`

---

### SettlementPositionAccumulator (`com.soliscode.market.eod`)

**Purpose:** Accumulates fill, bust, and correction events into per-`(accountId, instrumentId)` settlement positions. Backed by an Agrona `Long2ObjectHashMap<PositionAccumulator>` keyed on `accountId << 32 | instrumentId`. Resets between EOD runs.

**Module:** `market-eod`

**Thread safety:** Single-threaded; owned by `EodProcessor`.

**Dependencies:** Agrona `Long2ObjectHashMap` (runtime dependency in `market-eod` pom; `market-eod` may declare Agrona as a compile-time dependency since it is not `market-api`)

#### Key Methods

- `void accumulateFill(FillEvent event)` — adds `fillQuantity` to `longQty` (buy) or `shortQty` (sell) for the packed key; increments `settledFillCount`
- `void applyBust(BustEvent event)` — reverses the original fill's contribution; decrements `settledFillCount`
- `void applyCorrection(CorrectionEvent event)` — reverses original fill, applies corrected values
- `List<SettlementRecord> buildRecords(LocalDate businessDate, LocalDate settlementDate)` — returns one `SettlementRecord` per `(accountId, instrumentId)` pair with non-zero activity; omits zero-activity pairs
- `void reset()` — clears the accumulator map for the next run

#### State

- `Long2ObjectHashMap<PositionAccumulator> positions` — keyed on `accountId << 32 | instrumentId`

---

### PositionAccumulator (`com.soliscode.market.eod`)

**Purpose:** Mutable value object held in `SettlementPositionAccumulator` for one `(accountId, instrumentId)` pair. No allocation after initial construction.

**Module:** `market-eod`

**Thread safety:** Single-threaded; owned by `SettlementPositionAccumulator`.

#### State

`long longQty, long shortQty, int settledFillCount`

Derived: `long netQty = longQty - shortQty`, `long grossTraded = longQty + shortQty`

---

### SettlementRecord (`com.soliscode.market.eod`)

**Purpose:** Immutable value record representing one row in the settlement file. Built by `SettlementPositionAccumulator.buildRecords()`.

**Module:** `market-eod`

**Thread safety:** Immutable record.

#### State

`LocalDate businessDate, int accountId, int instrumentId, String symbol, long longQty, long shortQty, long netQty, long grossTraded, int settledFillCount, LocalDate settlementDate`

---

### SettlementFormat (`com.soliscode.market.eod`)

**Purpose:** Pluggable interface for writing settlement records to an output stream. Decouples position computation from wire format. Does not control file naming or directory structure.

**Module:** `market-eod`

**Thread safety:** Implementations must be safe for single-threaded use by `EodProcessor`. No shared state is required.

#### Key Methods

```java
public interface SettlementFormat {
    /** Returns the file extension for this format (e.g. "csv"). */
    String fileExtension();

    /** Writes all records to the given output stream. */
    void write(List<SettlementRecord> records, java.io.OutputStream out) throws java.io.IOException;
}
```

---

### CsvSettlementFormat (`com.soliscode.market.eod`)

**Purpose:** Default `SettlementFormat` implementation. Writes one header row followed by one row per `SettlementRecord`. Columns: `businessDate`, `accountId`, `instrumentId`, `symbol`, `longQty`, `shortQty`, `netQty`, `grossTraded`, `settledFillCount`, `settlementDate`.

**Module:** `market-eod`

**Thread safety:** Stateless; safe for concurrent use (though in practice called single-threaded by `EodProcessor`).

**Dependencies:** `SettlementRecord`, `SettlementFormat`

#### Key Methods

- `String fileExtension()` — returns `"csv"`
- `void write(List<SettlementRecord> records, OutputStream out)` — writes UTF-8 CSV using a pre-allocated `StringBuilder`; no per-row heap allocation beyond the `StringBuilder` reuse

---

### ContinuousSettlementJob (`com.soliscode.market.eod`)

> **Superseded by T-0253.** There is no continuous settlement job: a `CONTINUOUS` instrument's fills are written by the end-of-day run into the settlement file of the date they mature (Feature 029 Rule EOD-1a, "Settlement modes"). The keys `market.eod.continuous-settlement-*` are retired.

**Purpose:** Independent scheduled job that runs at `market.eod.continuous-settlement-time`. Scans fill records whose computed `settlementDate` (= `executionDate + settlementLagDays`, adjusted for business calendar) equals today, and produces a rolling settlement file using the same atomic-write and pluggable-format pipeline as `EodProcessor`. Does not depend on `EOD_CUT` trigger.

**Module:** `market-eod`

**Thread safety:** Single-threaded; managed by `market-app`'s `EodConfiguration`.

**Dependencies:** `EodEventSource`, `BusinessCalendar`, `SettlementPositionAccumulator`, `SettlementFormat`, `EodMetrics`

#### Key Methods

- `void run(LocalDate today)` — scans all fill records with unsettled status; computes `settlementDate` per fill; includes fills maturing today; defers future fills; excludes busted fills; writes settlement file atomically

#### State

- `EodEventSource eventSource`
- `SettlementPositionAccumulator accumulator`
- `SettlementFormat format`
- `BusinessCalendar calendar`
- `Path outputDir`
- Per-instrument `settlementLagDays` map (from `MarketProperties.instruments`)

---

### Where a date's records are, as implemented (T-0599, ADR 062)

The watermark classes of the original design (`EodWatermark`, `FileEodWatermark`, `InMemoryEodWatermark`) are
removed, with the files they wrote (`watermark_{businessDate}_{shardId}.txt`, `floor_{shardId}.txt`) and
`EodCutLocator`. Nothing is saved but the settlement files.

| Module | Class | Role |
|--------|-------|------|
| `market-eod` | `DayEnds` | One source's day ends: `end(date)` (the position of the record that ends it, or -1), `start(date, firstSettled, latestFiled)` (the end of the trading day before it; a day before the first settled date bounds nothing, and the date then starts after the latest date with a file, or at 0), `awaitEnd`, `firstDates()` (each record's first date and position, for `TradeDates` and T-0271's release) and `firstPosition()` (where a recording that starts late begins). |
| `market-eod` | `DayEndIndex` | The rules, over the records kept in memory in the order read: a shard's close ends `(from, to]`, or `to` alone from 0 (`addClose`); an RFQ marker ends the dates after the highest earlier marker's up to its own, the first its own date alone, one not above every earlier one nothing (`addMarker`). Never saved; made from the source at every start. |
| `market-eod` | `EodProcessor` | `run(date, firstSettled)` reads each source from `start` to `end` (it throws, writing nothing, while a source has no record that ends the date, or when a recording starts after the records the file needs: `needed`, the earlier of the date's start and, with `CONTINUOUS` instruments, the start of its lookback); `isSettled(date, firstSettled)` is the file, or a source released past `needed`; `letGoBefore` is what a shard's source lets go of at each day-end record it reads. |
| `market-eod` | `EodController` | Waits up to 30 s for every source's record that ends the date (`EodProcessor.awaitEnds`), then runs the processor. |
| `market-app` | `RecordDayEnds` | The day ends of the event log, the in-memory capture or the RFQ journal: indexes their cut records as read, from the first at each start; forgotten at the test reset. |
| `market-app` | `ShardSettlementRecords` | On a matching cluster, one shard's records: each fill of its output (order, fill id, the account, instrument and side the engine wrote into it, price, quantity) at its record number, and each `DAY_CLOSED` that closed into its own `DayEndIndex`. Lets go, at each day-end record, of what `letGoBefore` allows, and after each run of what T-0271's release allows. |
| `market-app` | `ClusterSettlementSources` | The shards' records and the `OutputFollower` that fills them; started by the end-of-day run's start-up (after the read-back: a spare reads nothing), and tells the run once every shard has caught up, so it settles what is owed then. Its settings: `market.eod.replay-endpoint` (required), `archive-response-endpoint`, `egress-endpoint`; a shard's members come from its ingress endpoints (`ShardSource.ofIngressEndpoints`). |
| `market-aggregation` | `OutputFollower` | Reads every shard's output recording from its first record by the replica's rule (`ShardReader`, opened without blocks: the log is not read), on a thread of its own; a shard's reader that meets an error of the recording stops, and its source fails the dates it is asked for. |
| `market-app` | `RfqSettlementJournal` | Leaves out a trade leg read at a schema version below 10 (0.1.28's, with no account), in place of the floor. Replaced by `RfqSettlementRecords` (T-0617, ADR 067): RFQ's output read from its first record on a thread of its own, legs as fills and `EOD_CUT` markers as day ends in a `DayEndIndex` of its own, by record number; built on every RFQ gateway, started by gateway 1's run; `latestMarkerDate` answers once it has read the output to its end. |
| `market-app` | `EodConfiguration` | `MatchingSources` (one `Source` for each shard on a cluster, one off it) and `RfqSettlementSource`; each source's records, `RecordDayEnds` or the shard's day ends, release and let-go wired into the processor. |
| `market-app` | `GatewayCountCheck` | No longer refuses `market.eod.output-dir` with `market.session.gateways` above 1. |
| `market-orchestrator` | `ManifestHostResolver` | Gives gateway 1's session processes (the active and its spare) `market.eod.replay-endpoint`, on their fourth port. |

Tests: `DayEndIndexTest`, `EodProcessorCutTest`, `EodProcessorSettlementModeTest`, `EodControllerTest`, `EodCutSettlementTest`, `SettlementFromTheOutputIT` (two real shards of three members: the files of a three-date script, and a settlement restarted part-way writes the same files), `GatewayCountCheckTest`, `RfqSettlementJournalTest`, `ManifestHostResolverTest`, `PersistenceRestartSystemTest`.

---

### The settlement event source, as implemented (T-0246)

The two `EodEventSource` implementations designed below (`ChronicleQueueEodEventSource`, `AuditStoreEodEventSource`, both in `market-eod`) were not built. Neither could have yielded a `FillEvent`: a matching event carries an order id and no account, instrument or side, and the audit trail's trade records are written without instrument and side. The join is only possible in the session layer, which holds the order contexts. What is built lives in `market-app` (`com.soliscode.market.app.config`), which keeps `market-eod` free of `market-session`, `market-matching` and `market-transport` (AC-EOD-21):

| Class | Role |
|-------|------|
| `SettlementEventSource` | The `EodEventSource`. Turns settlement records into `FillEvent`, `BustEvent` and `CorrectionEvent`, one for each side of a trade. A fill's `seqNo` is its trade's fill id, and a bust or correction names that id as `fillSeqNo`, also after a correction has given the trade another id in the matching layer (`AdminCommandProcessor.correctedFillId`). A fill's execution date comes from `TradeDates`. One instance for the end-of-day settlement and one for the continuous job. |
| `SettlementRecords` / `SettlementRecordReader` | Where the records come from, and a forward reader over them: kind, order, fill id, account, instrument, side, price, quantity, position. |
| `SettlementEventLog` | With persistence (`market.persistence.enabled` and an event log path): reads the matching event log with its own Chronicle tailer and joins each execution with `OrderContextStore`. A record's position is its index in the log. An execution whose order has no context is left out, with a warning that counts them. |
| `InProcessSettlementCapture` | Without persistence: registered with `ArtioOutboundEventPoller.setExecutionListener`, it keeps each fill, bust and correction with its order's context in a growing `long[]` (64 bytes a record, kept until the process stops). A record's position is its ordinal. |

In `market-eod`:

- (Until T-0599) `EodWatermark` was the record of the settlement cuts: `committed()` (cut position by business date) and `positionBefore(date)`. `FileEodWatermark` is used where persistence is enabled, `InMemoryEodWatermark` otherwise. `FileEodWatermark` caches nothing, and a cut that cannot be written is an error.
- `EodProcessor.run(cutSeqNo, businessDate)` reads from `positionBefore(businessDate)` to the date's cut, or to the end of the source when the date has none (`cutSeqNo` 0: there is no `EOD_CUT` marker, #247; since T-0523 the marker is each shard's `DAY_CLOSED`), commits the cut, then writes the file. A file that cannot be written is an `UncheckedIOException`, which `EndOfDayRun` reports as `FAILED`. Busts and corrections are applied only for fills counted in the same run.
- `TradeDates` maps a position to the business date whose cut closed it out.
- `CsvSettlementFormat` ends every file with the trailer `TRAILER,RecordCount=N,ControlSum=S` (T-0252), and `EodProcessor` names the file `settlement_{businessDate}_{shardId}.csv`; a file under the earlier name `settlement-{businessDate}.csv` is not looked for. The continuous file is `continuous-settlement-{date}.csv`, not the `settlement_{today}_{shardId}.csv` of the flow below.
- `SettlementPositionAccumulator.buildRecords` orders the records and takes the settlement date and symbol for each instrument.
- `ContinuousSettlementJob` includes a fill on the day it matures only, applies corrections, and ignores a bust or correction of a fill that does not mature that day.

Positions in `EodEventSource`: `seekTo(p)` starts after `p`, `hasNext(max)` is true while another event lies at or before `max`, `currentPosition()` is the position of the last event returned.

### The end-of-day run, as implemented (T-0523, ADR 061)

The run's behaviour is Feature 029 Rule EOD-1a ("As implemented (T-0523, ADR 061)"); the classes:

| Module | Class | Role |
|--------|-------|------|
| `market-api` | `CommandType.CLOSE_DAY` (9), `EventType.DAY_CLOSED` (7), `EventType.STATE_ACK` (11) | The close (`price` the date `yyyymmdd`, `quantity` 1 for a start, `orderId` the venue command id), each shard's answer, and the echo of a venue-wide `STATE_TRANSITION` on a cluster (`api-contracts.md`). `EOD_CUT` is gone. |
| `market-api` | `DayClose` | The outcomes of a `CLOSE_DAY` (already, closed, started, already at a starting point) and the reading of a `DAY_CLOSED` record; `endsDay` is true for closed only. |
| `market-api` | `VenueCommandIds` | A venue command id, `[0:1][producer:12][count:51]`, carried in `orderId`; 0 is none. |
| `market-matching` | `DayState` | The shard's closed date, whether it is a starting point, its starting point and its first close date; applies a `CLOSE_DAY` in log order. In the venue snapshot (version 5) and so in the cluster's (version 9); `RESET` clears it. `MatchingInstruments` writes the one `DAY_CLOSED` (off a cluster through the first instrument's route, on a cluster through the service's sink, so a shard with no instrument answers too); on a close each active instrument takes the command as its Day-order cancel. |
| `market-cluster` | `VenueMarks` | For each producer, the highest venue command id the shard has applied; a venue command at or below it is passed over before the engine sees it, writing nothing. In the service's snapshot (version 9). |
| `market-cluster` | `ClusterSessionTransport.offer` | Sends a command to a shard's client without waiting: `OFFERED`, `FULL` or `REFUSED`. |
| `market-aggregation` | `VenueCommands` | The replica's view: each producer's mark in each shard, the outstanding venue commands rebuilt from their records, and each shard's day (`ShardDay`); in the checkpoint (format 7) and the read-back answer (protocol 5). |
| `market-app` | `VenueCommandSender` | The one place in a gateway that sends a venue command: takes the id and queues the command for each shard under one lock, offers each queue every millisecond while it is not empty, and at a gateway's start takes up the read-back's outstanding commands first (`takeUp`). Off a cluster it sends at once, with an id from a count that starts at the venue clock's milliseconds. |
| `market-app` | `ShardDays` | What the run knows of each shard, from its `DAY_CLOSED` records only (and the read-back at a gateway's start), in memory; collects the answers to one close, matched by its id (`expect`, `await`). Implements `ArtioOutboundEventPoller.DayClosedListener`. |
| `market-app` | `EndOfDayRun` | Rewritten: sends `CLOSE_DAY` through the sender, then the RFQ cuts, waits up to `market.eod.close-timeout` (`EodProperties`, 30 s) and answers `COMPLETED`, `ALREADY_COMPLETED`, `STARTED`, `WAITING` (to the admin command as `ACCEPTED`, HTTP 202) or `FAILED`; then the move to `PRE_OPEN` and the settlement catch-up, which settles each trading date up to the latest every shard has closed that has no file (`EodController.isSettled`), from the shards' first settled date. `onCut` and every reset of the daily volumes are gone. |
| `market-session` | `ArtioOutboundEventPoller.DayClosedListener` | The poller routes each `DAY_CLOSED`, with its shard, to the settlement capture, to the daily sequence reset (closed only, once for the last date closed) and to this listener; it passes over `STATE_ACK`. |
| `market-session` | `DailyVolumeStore.resetInstruments` | Removes the rows of a shard's instruments at its close, by the instruments' route, on a cluster; off one, where one shard holds every instrument, `resetAll` at the close. Called from `EndOfDayConfiguration`'s `DAY_CLOSED` listener, not by the run. |
| `market-eod` | `EodController.isSettled`, `EodProcessor.isSettled` | Whether a date's settlement file exists: the files are settlement's record of what is settled. `EodController.latestSettledDate` is removed. |
| `market-app` | `SettlementRecordReader.covers`, `SettlementCuts` (T-0599: `SettlementCuts` removed; `DayEndIndex` above) | A date ends, for each shard, at the first `DAY_CLOSED` with outcome closed whose range covers it, or at its started record; the later dates of one record take the same cut (empty). An RFQ marker ends every unsettled date up to its date. `SettlementCuts` remembers the range of the last cut it found, since the in-memory capture lets go of what a settled date read. |

Removed: `EndOfDayLedger` (and `end-of-day.last`), `EndOfDayRun.onCut`, `EodController.latestSettledDate`, and the venue-wide `CANCEL_ALL_DAY` of the run. `TradingScheduler.runEndOfDayReset` resets no daily volume (its `DailyVolumeStore` parameter is kept and not used). `market.eod.state-dir` stops the venue at start-up (`MarketConfigValidator`).

### ChronicleQueueEodEventSource (`com.soliscode.market.eod`)

**Purpose:** `EodEventSource` implementation that tails a Chronicle Queue event log directly. Used in Topology B/C when the EOD process has direct access to the matching-layer event log directory.

**Module:** `market-eod`

**Thread safety:** Single-threaded; one tailer per instance.

**Dependencies:** `EodEventSource`, Chronicle Queue (runtime-only dependency in `market-eod` pom; present only when `market.persistence.enabled=true`)

#### Key Methods

- `void seekTo(long position)` — moves the Chronicle Queue tailer to the given index
- `boolean hasNext(long maxSeqNo)` — checks if the tailer has an unread entry with `seqNo <= maxSeqNo`
- `Object next()` — reads one entry, decodes it into a `FillEvent`, `BustEvent`, `CorrectionEvent`, or `EodCutEvent` and returns it; returns null if none available
- `long currentPosition()` — returns the Chronicle Queue index of the most recently returned entry

#### State

`ExcerptTailer tailer, Path chronicleQueueDir, int shardId`

---

### AuditStoreEodEventSource (`com.soliscode.market.eod`)

**Purpose:** `EodEventSource` implementation backed by the audit store (JDBC `market_trade_records` table or file-based trade record). Fallback for deployments where the EOD process does not have direct access to the Chronicle Queue event log. Reads the same fill, bust, and correction records that `AuditEventConsumer` has already written.

**Module:** `market-eod`

**Thread safety:** Single-threaded.

**Dependencies:** `EodEventSource`; JDBC `DataSource` (injected by `market-app`)

#### Key Methods

- `void seekTo(long position)` — sets the JDBC query minimum `seq_no` filter
- `boolean hasNext(long maxSeqNo)` — returns true if there are unread audit records with `seq_no <= maxSeqNo`
- `Object next()` — reads the next audit record row and maps it to the appropriate event type
- `long currentPosition()` — returns the `seq_no` of the most recently returned record

#### State

`DataSource dataSource, long currentSeqNo`

---

### BusinessCalendar (`com.soliscode.market.eod`)

**Purpose:** Determines whether a given date is a business day and advances a date to the next business day if it falls on a holiday or weekend. Used by `ContinuousSettlementJob` for T+N settlement date adjustment.

**Module:** `market-eod`

**Thread safety:** Immutable after construction; safe for any use.

**Dependencies:** JDK `java.time` only

#### Key Methods

- `boolean isBusinessDay(LocalDate date)` — returns true if the date is not a weekend and not in the configured holiday set
- `LocalDate nextBusinessDay(LocalDate date)` — returns the earliest business day >= date (identity function when `date` is already a business day)

#### State

`Set<LocalDate> holidays` — loaded from `market.eod.business-calendar` config at startup; empty set if not configured (all calendar days are business days)

---

### EodMetrics (`com.soliscode.market.eod`)

**Purpose:** Holds Agrona counter slot IDs for EOD-specific metrics. Counter slots are claimed at startup from the shared `CountersManager`. Incremented by `EodProcessor` and `ContinuousSettlementJob`.

**Module:** `market-eod`

**Thread safety:** Counter writes use Agrona's volatile-safe protocol; single-writer per slot.

**Dependencies:** Agrona `CountersManager` (injected at construction)

#### State

Counter slot IDs for: `eod.settlement.fills-processed`, `eod.settlement.busts-applied`, `eod.settlement.corrections-applied`

---

### EodConfiguration (`com.soliscode.market.app`)

**Purpose:** Spring `@Configuration` class that wires all `market-eod` beans: `EodController`, `EodProcessor`, `ContinuousSettlementJob`, `SettlementPositionAccumulator`, `SettlementFormat`, `EodWatermark`, `EodEventSource` (topology-specific implementation), `BusinessCalendar`, `EodMetrics`. Activated by `@ConditionalOnProperty(name = "market.eod.output-dir")` (EOD is disabled when no output directory is configured).

**Module:** `market-app`

**Thread safety:** Spring singleton beans; construction is single-threaded at context startup.

**Dependencies:** `MarketProperties.Eod`, all `market-eod` types

#### Key Methods

- `@Bean EodController eodController(...)` — wires controller with injection port and processor
- `@Bean EodProcessor eodProcessor(...)` — wires processor with event source, watermark, accumulator, format, metrics
- `@Bean ContinuousSettlementJob continuousSettlementJob(...)` — wires continuous job; conditional on `market.eod.settlement-mode=CONTINUOUS` or any instrument having `settlement-mode=CONTINUOUS`
- `@Bean SettlementFormat settlementFormat(...)` — selects `CsvSettlementFormat` by default; allows operator-registered custom format via `@ConditionalOnMissingBean`
- `@Bean EodEventSource eodEventSource(...)` — selects `ChronicleQueueEodEventSource` when `market.persistence.enabled=true`, else `AuditStoreEodEventSource`
- `@Bean EodWatermark eodWatermark(...)` — creates `FileEodWatermark` with output directory and shard ID

---

### EodResetScheduler (`com.soliscode.market.app`)

**Purpose:** Spring `@Component` owning the wall-clock schedule for `DailyVolumeStore.reset()`. Active only when `market.eod.reset-time` is configured. Uses a `@Scheduled` cron derived from the configured `HH:mm` local time. Calls `dailyVolumeStore.reset()` directly; no cross-module interface.

**Module:** `market-app`

**Thread safety:** Called on Spring's scheduled task executor thread.

**Dependencies:** `DailyVolumeStore` (from `market-session`), `MarketProperties.Eod`

#### Key Methods

- `@Scheduled void resetDailyVolumes()` — calls `dailyVolumeStore.reset()` at the configured reset time

---

## Data Flow

### Scenario: Scheduled-Close EOD Run

1. `InstrumentProcessor` processes the `POST_CLOSE → CLOSED` state transition command (Feature 016 Rule PH-8) and emits a `MarketStateChangedEvent(CLOSED)` to the event log.
2. `EodController` (tailing the event log in scheduled-close mode) detects the `CLOSED` event. Logs `eod.run.started (trigger=SCHEDULED_CLOSE)`.
3. `EodController` encodes a `CancelAll(Day)` command (commandType=4, side=1, price=businessDateYYYYMMDD, flags bit 0 = gtcCarryOver ? 1 : 0) into a pre-allocated `ByteBuffer`, and an `EOD_CUT` marker (commandType=9) into a second `ByteBuffer`.
4. `EodController.injectionPort.injectPair(cancelAllBuf, eodCutBuf)` is called synchronously. `market-sequencer`'s `SequencerProcessor` assigns consecutive sequence numbers N and N+1, appends both to the Chronicle Queue command log, and returns `InjectionResult(N, N+1)`. Logs `eod.cut.injected`.
5. The matching layer (via `SequencerLogTransport`) reads and applies `CancelAll(Day)` at seq N: cancels all resting Day orders, all GTD orders with expiry <= business date, and (when `gtc-carry-over=false`) all resting GTC orders. Also cancels Day-TIF stop list orders in `RESTING` (`PENDING_TRIGGER`) state. `TRIGGERED_PENDING` stop orders are not swept from the stop list — their synthetic `MatchingCommand` already has a sequence number lower than N, so the triggered order enters the CLOB book first and is then cancelled as a Day book order by this same `CancelAll(Day)`. Emits `ExecType=Cancelled` (ExecType=4) events for each cancelled order. GTD orders cancelled here receive `ExecType=4 (Cancelled)` with `Text="GTD order cancelled at EOD"`, not `ExecType=C (Expired)` — that distinction is reserved for intraday `GtdExpiryMonitor` cancellations. Reads and passes through `EOD_CUT` at seq N+1: emits `EodCutEvent` (eventType=6) to the event log.
6. `EodController` calls `EodProcessor.run(cutSeqNo=N+1, businessDate)`.
7. `EodProcessor` checks settlement file existence at `{outputDir}/settlement_{businessDate}_{shardId}.csv`. File absent.
8. `EodProcessor` loads watermark via `FileEodWatermark.lastCommittedPosition(businessDate)`. Returns -1 (no prior progress). Seeks `EodEventSource` to start of business day.
9. `EodProcessor` loops: calls `eventSource.next()` for each event up to and including `cutSeqNo=N+1`:
   - `FillEvent` → `accumulator.accumulateFill(event)`
   - `BustEvent` → `accumulator.applyBust(event)`
   - `CorrectionEvent` → `accumulator.applyCorrection(event)`
   - `EodCutEvent` → stops accumulation loop
10. `accumulator.buildRecords(businessDate, settlementDate)` returns `List<SettlementRecord>` (omitting zero-activity pairs).
11. `EodProcessor` writes to `{outputDir}/settlement_{businessDate}_{shardId}.csv.tmp` via `SettlementFormat.write()`, then atomically renames to final path.
12. `FileEodWatermark.writeAtomic(businessDate, N+1)` writes `{outputDir}/watermark_{businessDate}_{shardId}.txt.tmp` then renames.
13. Logs `eod.settlement.file.written (path, rowCount)` and `eod.run.completed`.

### Scenario: Administrative-Cut EOD Run (24/7 Market, Trading Continues)

1. Spring `@Scheduled` cron in `EodConfiguration` fires at `market.eod.admin-cut-time`.
2. `EodController.runAdminCut(businessDate)` is called from `EodResetScheduler` (or from `AdminCommandHandler` if triggered manually via the operator admin API). Logs `eod.run.started (trigger=ADMIN_CUT)`.
3. The instrument remains in `CONTINUOUS` state; trading continues on the matching thread throughout steps 3–13.
4. Steps 3–13 are identical to the scheduled-close path from step 3 onward. The difference is that no `CLOSED` event is awaited; the controller injects immediately.
5. After `EOD_CUT` at seq N+1 is in the log, matching-layer commands at seq N+2 and beyond belong to the next business day and are not included in the accumulation pass.

### Scenario: Continuous (Rolling) Settlement Job

1. Spring `@Scheduled` cron fires at `market.eod.continuous-settlement-time`.
2. `ContinuousSettlementJob.run(today)` is invoked.
3. `EodEventSource` is seeked to the beginning of available fill history (or the last processed position for continuous mode).
4. For each fill record: compute `settlementDate = executionDate + settlementLagDays`, adjusted via `BusinessCalendar.nextBusinessDay()` if needed.
   - `settlementDate == today` → `accumulator.accumulateFill(event)`
   - `settlementDate > today` → skip (will be picked up on future run)
   - fill is already busted → skip (bust already applied)
5. `accumulator.buildRecords(today, today)` returns records for today's maturing fills.
6. Writes rolling settlement file to `{outputDir}/settlement_{today}_{shardId}.csv` via atomic temp-then-rename.
7. Logs `eod.settlement.file.written` and `eod.run.completed`.

### Scenario: PRE_OPEN Next-Day Initialization (Scheduled-Close Markets)

For scheduled-close markets only (instruments that transition to `CLOSED`). After the settlement file is written, the system must complete the next-day initialization sequence before the FIX acceptor begins admitting orders. The sequence is enforced by `EodController.runNextDayInit()`, called from `runScheduledClose()` after `EodProcessor.run()` returns successfully.

The six steps must execute in order:

1. **`DailyVolumeStore` reset** — `EodResetScheduler.resetDailyVolumes()` (or a direct call when `market.eod.reset-time` is absent and reset is triggered by the EOD completion event). Resets all `(accountId, instrumentId)` and `(firmId, instrumentId)` counters to zero.

2. **GTD order expiry scan** — `InstrumentProcessor` iterates all resting GTD orders in the CLOB book and stop list. Any GTD order whose `ExpireTime` has passed is cancelled with `ExecType=C (Expired)`. GTD cancellation execution reports do not update `DailyVolumeStore` (consistent with Feature 018 Rule OE-1, which credits fills only). This step runs before price-band re-validation to avoid re-validating orders that are about to be expired.

3. **GTC order re-validation** — Only when `market.sessions.gtc-carry-over=true`. The session layer iterates all resting GTC CLOB orders and validates each against:
   - Current price band limits (Rule P-3 — orders outside the new day's band are cancelled with `ExecType=Expired`)
   - Participant authorization (Rule A-2 — orders for sessions whose symbol authorization has been revoked are cancelled)
   - Instrument state (Rule TM-1 — orders for instruments whose trading mode no longer permits ORDER entry are cancelled)
   GTC stop list orders are not re-validated (their trigger price is independent of today's price band). This step is a no-op when `gtc-carry-over=false`.

4. **Stop list scan** — `StopList` iterates all `TRIGGERED_PENDING` entries. Any whose trigger conditions are no longer valid (e.g. the triggering price movement has reversed such that the trigger would not have fired against today's reference price) are cancelled. This validates pending triggers before the new trading day begins.

5. **TradingState transition to PRE_OPEN** — `TradingScheduler` (Feature 016) transitions all instruments to `PRE_OPEN`. The `MarketStateChangedEvent(PRE_OPEN)` is emitted to the event log. This is the gate: FIX session logon and new order submission are admitted only after this transition.

6. **`OpenOrderTracker` re-initialization** — `OpenOrderTracker` is re-initialized from the recovered `OrderContextStore` (Feature 018 Rule OE-2). This reflects any GTC orders that survived re-validation (step 3), resting carry-over orders, and any orders submitted during PRE_OPEN itself.

**24/7 markets:** The instrument remains in `CONTINUOUS` throughout EOD processing; no PRE_OPEN transition is performed after an administrative cut. Steps 1–6 still execute at `market.eod.reset-time` (or at the administrative cut time when `reset-time` is absent), but step 5's trading state transition is skipped (instrument stays in `CONTINUOUS`). The FIX acceptor continues to accept orders without interruption.

---

### Scenario: Crash Recovery — Incomplete EOD Run

`EodController.recoverOnStartup()` is called during Spring context startup. The recovery check runs in two sequential phases; Phase 1 always runs before Phase 2.

**Phase 1 — CancelAll(Day) injection check (always runs first):**

1. Process restarts after crash mid-EOD run.
2. `EodController.recoverOnStartup()` is called during Spring context startup.
3. Checks the command log (via `SequencerInjectionPort` or a read-only command log scanner) for the `EOD_CUT` marker at the expected position for the current business date.
   - **Sub-case A — `EOD_CUT` absent** (crashed before `EOD_CUT` injection, i.e. before or immediately after `CancelAll(Day)` was injected): re-inject both `CancelAll(Day)` and `EOD_CUT` at new consecutive sequence numbers via `injectionPort.injectPair(cancelAllBuf, eodCutBuf)`. The watermark is not consulted in this sub-case — no accumulation pass could have started without a confirmed `EOD_CUT` sequence number. The re-injected `CancelAll(Day)` is a no-op at the matching layer for Day orders already cancelled by the prior injection (Feature 009 Rule P-02 idempotency guard).
   - **Sub-case B — `EOD_CUT` present** (crashed after `EOD_CUT` injection but before settlement file write): no re-injection needed. Proceed to Phase 2.

**Phase 2 — Settlement file recovery (Sub-case B only):**

4. Checks for settlement file at `{outputDir}/settlement_{businessDate}_{shardId}.csv`:
   - File exists → run was complete. Logs INFO "EOD run already complete". No action.
   - File absent → continue recovery.
5. Checks `FileEodWatermark.lastCommittedPosition(businessDate)`:
   - Returns a position W >= 0 → seek `EodEventSource` to W; accumulate from W to `EOD_CUT`.
   - Returns -1 → seek to start of business day; accumulate from beginning.
6. `EodProcessor.run(cutSeqNo, businessDate)` completes the settlement file write and watermark write as normal.

---

## Configuration

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| `market.eod.trigger-mode` | `SCHEDULED_CLOSE` \| `ADMIN_CUT` | `SCHEDULED_CLOSE` | EOD trigger mode. `SCHEDULED_CLOSE` fires when the instrument transitions to `CLOSED`. `ADMIN_CUT` fires at the configured wall-clock time regardless of trading state. |
| `market.eod.admin-cut-time` | `HH:mm` (local) | Required if `trigger-mode=ADMIN_CUT` | Wall-clock time at which the administrative cut is performed. |
| `market.eod.reset-time` | `HH:mm` (local) | None | Time at which `DailyVolumeStore` is reset. When absent, Feature 018 Rule DV-2 market-open reset applies. |
| `market.eod.settlement-mode` | `EOD_BATCH` \| `CONTINUOUS` | `EOD_BATCH` | Global settlement mode; may be overridden per instrument. |
| `market.eod.settlement-format` | `CSV` \| custom identifier | `CSV` | Settlement file format. Custom formats registered by providing a `SettlementFormat` bean. |
| `market.eod.output-dir` | Filesystem path | Required | Directory to which settlement files are written. Must be writable by the EOD process. |
| `market.eod.correction-output-dir` | Filesystem path | Same as `output-dir` | Directory to which post-snapshot bust/correction records are written. |
| `market.eod.continuous-settlement-time` | `HH:mm` (local) | `00:00` | Retired with `ContinuousSettlementJob` (T-0253); never read. |
| `market.eod.business-calendar` | ISO-8601 date list or calendar identifier | None | Holiday dates used for T+N settlement date adjustment. When absent, all calendar days are business days. |
| `market.instruments[*].eod.settlement-mode` | `EOD_BATCH` \| `CONTINUOUS` | Inherits global | Per-instrument settlement mode override. |
| `market.instruments[*].eod.settlement-lag-days` | Integer >= 0 | `2` | Number of calendar days from execution date to settlement value date (T+N). Used only when `settlement-mode=CONTINUOUS`. |
| `market.sessions.gtc-carry-over` | `true` \| `false` | `false` | When `false`, GTC orders are cancelled by `CancelAll(Day)` at EOD (treated as Day orders). When `true`, GTC orders survive the business-day boundary; `InstrumentProcessor` excludes GTC orders from the `CancelAll(Day)` sweep and PRE_OPEN re-validation is applied at next-day open (price band limits, authorization, instrument state). Encoded in `CancelAll` command `flags` field bit 0. |

New `MarketProperties` nested record addition in `market-app`:

```java
public record Eod(
    TriggerMode triggerMode,
    String adminCutTime,
    String resetTime,
    SettlementMode settlementMode,
    String settlementFormat,
    String outputDir,
    String correctionOutputDir,
    String continuousSettlementTime,
    List<String> businessCalendarHolidays
) {
    public enum TriggerMode { SCHEDULED_CLOSE, ADMIN_CUT }
    public enum SettlementMode { EOD_BATCH, CONTINUOUS }
}
```

`market.sessions.gtc-carry-over` is a sessions-layer property and lives in `MarketProperties.Sessions`:

```java
public record Sessions(
    // ... existing fields ...
    boolean gtcCarryOver   // default false
) {}
```

`EodController` reads `gtcCarryOver` from `MarketProperties.Sessions` at injection time to set `flags` bit 0 in the `CancelAll(Day)` command buffer. `InstrumentProcessor` reads the same flag from the decoded command to determine whether GTC orders are included in the cancellation sweep.

New per-instrument config nested record addition:

```java
public record InstrumentEodConfig(
    MarketProperties.Eod.SettlementMode settlementMode,
    int settlementLagDays
) {}
```

`InstrumentConfig` gains an optional `eod` field of type `InstrumentEodConfig`.

---

## Error Handling

| Error Condition | Handling | Response |
|----------------|----------|----------|
| Sequencer injection fails (sequencer unavailable or queue full) | `EodController` retries with exponential backoff (max configurable attempts); logs `eod.run.failed` after max retries; no settlement file written | Operator sees `eod.run.failed` log event; no partial file at final path |
| `CancelAll(Day)` injection succeeds, process crashes before `EOD_CUT` injection | `EodController.recoverOnStartup()` detects `EOD_CUT` absent; re-injects both commands at new sequence numbers; matching layer applies `CancelAll(Day)` as no-op for already-cancelled Day orders | Recovery is transparent; no duplicate cancellations |
| Settlement file already exists at target path | `EodProcessor` logs WARN and does not overwrite; run aborts without modifying the existing file | Operator must manually remove or rename the existing file before triggering a re-run |
| Event log read error during accumulation pass | `EodProcessor` logs `eod.run.failed`; temp file discarded; watermark not advanced | Operator sees `eod.run.failed` with I/O error detail; full replay attempted on next trigger |
| Bust event arrives before settlement file is written (pre-snapshot window) | `accumulator.applyBust()` reverses contribution to running totals; settlement output reflects net-of-bust position | Accurate settlement without operator intervention |
| Bust event arrives after settlement file is written (post-snapshot window) | The synchronization point is the `EodWatermark` position relative to `EOD_CUT`: once the settlement file has been written AND the watermark is at or past the `EOD_CUT` log position, any bust or correction for a same-day fill triggers `EodProcessor.handlePostSnapshotBust()`. This method writes a correction record to `correctionOutputDir`; logs `eod.correction-record.written` WARN | Operator sees WARN log; clearing counterparty notified out-of-band |
| Correction record write fails (I/O error on correction output dir) | Logs ERROR; original settlement file unmodified | Operator must investigate and write correction manually |
| Empty business day (no fills executed) | `accumulator.buildRecords()` returns empty list; settlement file written with header only; logs `eod.settlement.file.written` with rowCount=0 | Normal outcome; zero-row file signals no activity |
| `market.eod.output-dir` not writable | `EodProcessor` catches `IOException` on temp file write; logs `eod.run.failed`; no partial file at final path (temp-then-rename) | Operator fixes directory permissions; re-triggers run |
| Continuous mode: fill settlement date falls on non-business day | `BusinessCalendar.nextBusinessDay()` adjusts to next configured business day; fill deferred | Fill appears in settlement file on the adjusted date |
| Continuous mode: no business calendar configured | All calendar days treated as business days; no holiday adjustment | Fill settles on computed T+N date regardless of day of week |
| Shard contains instruments with different `trigger-mode` values | `MarketConfigValidator` at startup rejects the config; process refuses to start | Operator must reassign instruments with different trigger requirements to different shards |
| `EOD_CUT` marker encountered for a business date different from expected | `EodProcessor` logs WARN; treats as stale marker from a prior run; continues tailing for the current date's marker | No settlement file produced until the correct marker is encountered |
| Crash recovery: `EOD_CUT` in log but watermark absent | `EodProcessor` tails from beginning of business day; full replay; settlement file and watermark written normally | No operator intervention required |
| Settlement run fails after partial accumulation | `eod.run.failed` logged; temp file discarded (never renamed to final path); watermark not advanced | Prior settlement file (if any) is not modified; full replay from watermark on next trigger |

---

## Acceptance Criteria Mapping

| AC ID | Implementing Class(es) | Method(s) | Notes |
|-------|----------------------|-----------|-------|
| AC-EOD-01 | `EodController`, `EodProcessor` | `runScheduledClose()`, `run()` | `EodController` detects `CLOSED` event via `EodEventSource`; `EodProcessor` writes settlement file before next `PRE_OPEN` |
| AC-EOD-02 | `EodConfiguration` (`@Scheduled`), `EodController` | Cron fires at `admin-cut-time`; `runAdminCut()` | Injection is synchronous; matching continues on instruments in `CONTINUOUS` |
| AC-EOD-03 | `SequencerInjectionPort` (impl in `market-sequencer`), `EodController` | `injectPair()` | `injectPair()` guarantees `CancelAll(Day)` gets seq N, `EOD_CUT` gets N+1; N+1 is strictly after N |
| AC-EOD-04 | `InstrumentProcessor` (matching layer) | `commandType=4`, `side=1` handling | Matching layer applies `CancelAll(Day)` to remove all Day resting orders from the order book |
| AC-EOD-04b | `InstrumentProcessor` (matching layer) | `commandType=4`, `side=1`, `flags` bit 0 = 0 | When `gtc-carry-over=false`, `InstrumentProcessor` also cancels all resting GTC orders in the same sweep |
| AC-EOD-04c | `InstrumentProcessor` (matching layer) | `commandType=4`, `side=1`, `flags` bit 0 = 1 | When `gtc-carry-over=true`, `InstrumentProcessor` skips GTC orders; they remain resting in the book and survive into the next business day |
| AC-EOD-05 | `InstrumentProcessor` (matching layer) | `commandType=4`, `side=1`, `price=cutDate` | Matching layer evaluates GTD expiry date against cut date; cancels GTD orders with expiry <= cut date |
| AC-EOD-05a | `InstrumentProcessor` (matching layer), session layer event-log catch-up | `commandType=4` cancellation event delivery | Session layer delivers `ExecutionReport` (35=8, `ExecType=4`, `OrdStatus=4`) with correct `Text` per order type; disconnected participants receive via gap-fill on reconnect |
| AC-EOD-06 | `SettlementPositionAccumulator`, `CsvSettlementFormat` | `buildRecords()`, `write()` | `buildRecords()` omits zero-activity pairs; `write()` outputs one row per non-zero pair |
| AC-EOD-07 | `SettlementPositionAccumulator`, `EodProcessor` | `accumulateFill()`, `applyBust()`, `applyCorrection()`, `run()` | Accumulation reads directly from event log or audit store; independent of `PositionStore` |
| AC-EOD-08 | `SettlementPositionAccumulator` | `applyBust()` | Bust before settlement file write reduces `longQty`/`shortQty` in output |
| AC-EOD-09 | `EodProcessor` | `handlePostSnapshotBust()` | Bust after settlement file write produces separate correction record; original file not modified |
| AC-EOD-10 | `EodProcessor` | `handlePostSnapshotBust()` — correction record content | Correction record includes `requiresManualHandling=true`, fill identity, original values, corrected values, operator identity, correction timestamp |
| AC-EOD-11 | `EodController.runAdminCut`, `EodProcessor.run`, `EodProcessor.writeSettlementFileAtomic` | `Files.move(tmpPath, finalPath, ATOMIC_MOVE)` used; partially written temp file never visible at final path. End-to-end coverage: `EndOfDaySystemTest.settlementFileWrittenAtomicRename` autowires `EodController` from a Topology A Spring context and asserts the final file appears while the `.tmp` file is gone. |
| AC-EOD-12 | `CsvSettlementFormat` | `write()` | CSV output with all required columns |
| AC-EOD-13 | `EodConfiguration` | `settlementFormat()` bean | Custom `SettlementFormat` bean registered via `@ConditionalOnMissingBean`; `EodProcessor` uses injected format |
| AC-EOD-14 | `EodResetScheduler` | `resetDailyVolumes()` | `DailyVolumeStore.reset()` called at `market.eod.reset-time`; independent of settlement pipeline |
| AC-EOD-15 | `EodProcessor`, `FileEodWatermark` | `run()`, `lastCommittedPosition()` | On restart, watermark is read; `EodEventSource` seeked to watermark position; no re-processing of events before watermark |
| AC-EOD-16 | `EodController`, `EodProcessor` | `runAdminCut()`, `run()` | Administrative-cut mode does not require `CLOSED` transition; instrument remains in `CONTINUOUS`; settlement file covers fills up to cut position |
| AC-EOD-17 | `ContinuousSettlementJob` | `run()` — settlement date computation | Fill with `settlementLagDays=2` appears in settlement file on `executionDate + 2 business days`, not execution day |
| AC-EOD-18 | `BusinessCalendar`, `ContinuousSettlementJob` | `nextBusinessDay()` | Fill whose computed T+N date falls on a holiday is deferred to next business day per configured calendar |
| AC-EOD-19 | `ContinuousSettlementJob`, per-instrument `settlementLagDays` config | `run()` | Different settlement lag values produce different settlement dates; fills appear in different daily settlement files |
| AC-EOD-20 | `EodProcessor` | `run()` — event source reads directly from event log or audit store | `SettlementPositionAccumulator` does not reference `PositionStore`; administrative resets of `PositionStore` do not affect settlement output |
| AC-EOD-21 | `market-eod` pom.xml | Module dependency declarations | `market-eod` declares compile-time dependency only on `market-api`; no `market-session`, `market-matching`, `market-sequencer`, or `market-transport` compile scope deps |
| AC-EOD-22 | `EodProcessor` (off-path thread), `ChronicleQueueEodEventSource` (independent tailer) | `run()` | Chronicle Queue tailer in `ChronicleQueueEodEventSource` is an independent read-only tailer; matching thread is the sole writer; no blocking or shared mutable state |
| AC-EOD-23 | `EodProcessor` | `run()` — log after atomic rename | `log.info("eod.settlement.file.written path={} rows={}", path, rowCount)` emitted after rename succeeds |
| AC-EOD-24 | `EodProcessor` | `run()` — exception handling | Any exception caught at top level logs `eod.run.failed`; temp file discarded; no prior settlement file touched |
| AC-EOD-25 | `EodController` | `recoverOnStartup()` — `CancelAll(Day)` re-injection | Re-injected `CancelAll(Day)` is a no-op for already-cancelled Day orders in the matching layer; `InstrumentProcessor` applies `CancelAll(Day)` against the live order set; absent entries produce no events |
| AC-EOD-26 | Session layer, `EodController.runNextDayInit()` step 3 | GTC re-validation before PRE_OPEN | When `gtc-carry-over=true`, GTC orders failing PRE_OPEN price band re-validation are cancelled with `ExecType=Expired` before `TradingState` transitions to `PRE_OPEN` and before Logon is admitted |
| AC-EOD-27 | Session layer, `EodController.runNextDayInit()` step 3 | GTC re-validation pass-through | When `gtc-carry-over=true`, GTC orders passing all PRE_OPEN re-validation checks remain resting with their original time priority; no `ExecutionReport` is produced for passing orders |
| AC-EOD-28 | `InstrumentProcessor` (stop list sweep), `StopList` | `commandType=4`, `side=1` stop list iteration | Day-TIF stop order in `RESTING` (`PENDING_TRIGGER`) state at EOD cut time is cancelled by `CancelAll(Day)`; `CancelledEvent` emitted; session layer delivers `ExecutionReport` (35=8, `ExecType=4 Cancelled`, `Text="Day stop order cancelled at EOD"`); entry removed from `StopList` |
| AC-EOD-29 | `InstrumentProcessor` (stop list, book sweep) | `TRIGGERED_PENDING` ordering guarantee | `TRIGGERED_PENDING` Day stop at EOD: the synthetic command sequence number is lower than `CancelAll(Day)`'s sequence number; `InstrumentProcessor` processes the triggered order first (it enters the CLOB book), then `CancelAll(Day)` cancels it as a Day book order; participant receives exactly one `ExecutionReport` (`ExecType=4 Cancelled`) for the triggered order; no duplicate cancellation events |

---

## Concurrency Notes

- `EodController` and `EodProcessor` run on a single dedicated EOD controller thread, separate from the matching thread, session thread, and audit thread. There is no shared mutable state between the EOD thread and the matching hot path.
- `ChronicleQueueEodEventSource` uses an independent Chronicle Queue `ExcerptTailer` instance. Chronicle Queue supports multiple concurrent independent tailers on the same queue. The matching layer's `EventLogWriter` is the sole writer; the EOD tailer is a read-only consumer. No locking is required.
- `EodResetScheduler.resetDailyVolumes()` is called from Spring's scheduled task executor thread. `DailyVolumeStore.reset()` must be thread-safe (it is already accessed from session threads for accumulation). This is consistent with the existing Feature 018 risk accumulator thread-safety contract.
- The `SequencerInjectionPort.injectPair()` call in `EodController` is synchronous and blocks the EOD controller thread until the sequencer returns assigned sequence numbers. The sequencer thread is unblocked immediately after appending both entries; the EOD thread resumes with the confirmed positions. No matching thread involvement.
- Post-snapshot bust/correction handling in `EodProcessor.handlePostSnapshotBust()` writes to the correction output directory only. The matching thread and session thread are not involved in this write.
- `EodMetrics` counter slots follow the single-writer protocol: only the EOD controller thread increments them; the `MetricsReporter` background thread reads them via Agrona's volatile-safe read.

---

## Dependencies on Other Features

| Feature | Relationship |
|---------|-------------|
| 016 — Market Phases and Auctions | Scheduled-close trigger relies on the `POST_CLOSE → CLOSED` state transition emitting a `MarketStateChangedEvent` to the event log. `EodController` tails the event log to detect this event in scheduled-close mode. |
| 018 — Pre-Trade Risk Limits | `DailyVolumeStore.reset()` at `market.eod.reset-time` is managed by `EodResetScheduler` in `market-app`. When `market.eod.reset-time` is absent, Feature 018 Rule DV-2 market-open reset applies unchanged. `PositionStore` is not reset by EOD (cumulative by design per Rule PS-1). |
| 022 — Trade Bust / Correction | Bust events (`BustCorrectionEvent` with `execType=BustCancel`) and correction events (`execType=BustCorrect`) are surfaced by `EodEventSource` as `BustEvent` and `CorrectionEvent`. Pre-snapshot busts are applied to the running accumulator; post-snapshot busts produce correction records per Rule EOD-9. |
| 028 — Order Audit Trail | `AuditStoreEodEventSource` is the fallback implementation when the event log is not directly accessible. The audit store's idempotent upsert model and watermark ensure that fill, bust, and correction records are available for EOD consumption even after a restart. |
| 010 — Sequencer (ADR) | The sequencer is the sole writer of the durable command log. `EodController` injects `CancelAll(Day)` and `EOD_CUT` via `SequencerInjectionPort`, not by writing to the log directly. The `market-sequencer` implementation of `SequencerInjectionPort` routes through the existing MPSC queue with a synchronous response callback. |
| 021 — Operator Admin API | The administrative-cut trigger may be invoked manually via the operator admin API in addition to the scheduled wall-clock trigger. The admin API routes the cut command to `EodController.runAdminCut()` via the standard admin command routing path. |