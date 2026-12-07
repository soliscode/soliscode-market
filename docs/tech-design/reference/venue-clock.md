# Venue Clock

**Task:** T-0218 (#218). **Types:** `VenueClock`, `ScaledVenueClock`, `RealTime`, `VenueClockAware` in `market-api`; `ClockProperties`, `VenueClockConfiguration` in `market-app`; `VenueTestClock` in `market-test-support`.

The venue has one clock for the time of day: the `VenueClock` bean. In production it is the system clock. A venue can instead be started on a **custom clock** that begins at another time and runs at another speed, so that tests do not depend on the time of day, and so that a system driving the venue (the simulator) can make the venue's time run like its own.

## 1. The custom clock

```
venue time = start + (real time − anchor) × rate
```

| Property | Meaning | Default |
|----------|---------|---------|
| `market.clock.start` | Venue time at the anchor (ISO-8601 instant). Alternative to `offset` | the anchor |
| `market.clock.offset` | How far from the anchor the venue time starts (`-6h`, `PT30M`, `-P3D`). Alternative to `start` | 0 |
| `market.clock.rate` | Venue seconds per real second. `1` real speed, `60` a venue minute per real second, `0` stopped | 1 |
| `market.clock.anchor` | The real instant the clock counts from (ISO-8601 instant) | the moment the process creates the clock |

With none of them set the venue runs on the system clock. Setting any of them starts the custom clock, and the venue logs `Venue runs on a CUSTOM CLOCK: ...` at WARN.

They are ordinary Spring properties, so they are given at start-up in any of the usual ways:

```bash
java -jar market-app.jar --market.clock.offset=-6h                       # six hours behind real time
java -jar market-app.jar --market.clock.start=2026-01-05T09:25:00Z \
                         --market.clock.rate=60 \
                         --market.clock.anchor=2026-10-08T14:00:00Z      # a venue minute per real second
java -Dmarket.clock.start=... -Dmarket.clock.anchor=... -jar market-app.jar
```

### One time in every process

Two processes given the same `start` (or `offset`), `rate` and `anchor` read the same venue time, to within the difference of their system clocks. That is how every role of a multi-process venue shares one clock, and how another system shares the venue's:

- **A launcher picks the anchor once** and passes the same three values to every process. Do not leave `anchor` to default in a multi-process venue: each process would count from its own start.
- **The simulator** runs on nanoseconds since market open, at real time or at a speed-up factor. To run the venue alike it starts the venue with `start` = the market open it simulates, `rate` = its speed-up factor, and `anchor` = the real instant its own time zero falls on. Its simulated time `t` then corresponds to venue time `start + t`.
- With `rate = 1` and only an `offset`, the anchor does not matter (venue time is real time plus the offset), so it may be left out.

### What follows the venue clock, and what does not

Decided on #218 (2026-10-08):

| Follows the venue clock (scales with `rate`) | Stays on real time |
|----------------------------------------------|--------------------|
| Trading schedule boundaries (`TradingScheduler`) | FIX `SendingTime (52)`, heartbeats, logon timeouts (Artio's own clocks are untouched; a peer's FIX engine checks `SendingTime` against its system clock) |
| Auction uncross deadlines and freeze windows (`AuctionUncrossDeadlineCalculator`) | Leases, I/O and recovery timeouts, the Aeron driver timeout |
| Good-till-date expiry (`GtdExpiryMonitor`, `ArtioFixTranslator`, `PreTradeValidator`) | Rate limits and order-to-trade windows (counted in real seconds) |
| RFQ quote windows, selection and negotiation timeouts | Latency measurement (`System.nanoTime()`) |
| End of day: business date, settlement date, date-named trade files | Poll intervals (the end-of-day and settlement checks still wake once a real minute, so on a fast clock they act up to `60 × rate` venue seconds late) |
| Business timestamps: `TransactTime (60)`, admin audit records, reference-data and membership change times, drop-copy trade time | The orchestrator and the market event feed (separate processes) |

**Participant-supplied times** (TransactTime staleness, good-till-date expiry, quote `ValidUntilTime`) are judged against the venue clock. A participant of a venue on a custom clock stamps venue time.

## 2. In the code

- **`VenueClock`** (`market-api`): `millis()` (allocation-free), `nanos()`, `instant()`, `rate()`, `toRealNanos(venueNanos)`, `realNanosUntil(venueEpochMillis)`, `asClock(zone)`, `onAdjust(listener)`. `VenueClock.SYSTEM` is the system clock.
- **Moving the clock does not reconcile.** A venue brings each instrument to its scheduled state when it *starts* (`architecture.md` §4.6, T-0242). Moving the clock only re-arms the boundaries; the ones moved past are not fired, and the instrument stays in the state it was in. A test that needs the state for the new time sends the transition itself.
- **Waiting for a point in venue time.** A venue second is not a real second when `rate ≠ 1`. Code that arms a real timer converts the wait with `toRealNanos` / `realNanosUntil`, and re-arms in an `onAdjust` listener (the scheduler) or wakes often enough to notice a move (the expiry monitor sleeps at most 250 ms).
- **Getting the clock.** Components built with it take a `VenueClock` constructor argument (`TradingScheduler`, `GtdExpiryMonitor`, the RFQ engine and its window strategies). Components that only stamp or compare implement `VenueClockAware`; a bean post-processor in `VenueClockConfiguration` calls `setVenueClock` on every such bean before it is initialised, so none can be left on the system clock by a missed setter.
- **A `java.time.Clock` bean** (`venueJavaClock`) is a view of the venue clock in the trading schedule's zone.
- **Real time, when it is meant:** `RealTime.millis()`.

### Build rule

Checkstyle `NoDirectWallClock` fails the build on `System.currentTimeMillis()`, `Instant.now()`, `LocalDate.now()`, `LocalDateTime.now()`, `LocalTime.now()`, `ZonedDateTime.now()`, `OffsetDateTime.now()` and `Clock.system*()` in venue production code. It does not apply to tests and test modules, to `market-orchestrator` and the event-feed modules (separate processes about real time), or to `RealTime` itself. `System.nanoTime()` is elapsed time and is not restricted.

## 3. Inventory (2026-10-08)

Every time-of-day read in venue production code, as classified and left by T-0218.

**Behaviour-driving — reads the venue clock**

| Where | What it decides |
|-------|-----------------|
| `TradingScheduler` | When each schedule boundary fires; re-armed on a clock move |
| `AuctionUncrossDeadlineCalculator` | The real `nanoTime` at which the venue clock reaches an uncross |
| `GtdExpiryMonitor` | When a good-till-date order expires |
| `ArtioFixTranslator` (GTD expiry time), `PreTradeValidator` (TransactTime staleness, GTD in the past) | Order admission |
| `QuoteWindowManager`, `SelectionTimeoutMonitor`, `NegotiationTimeoutMonitor`, `RfqTimerThread`, the five `QuoteWindowStrategy` implementations | RFQ windows and timeouts |
| `EodController`, `SchedulingConfiguration` (continuous settlement) | The business date |
| `FileTradeRecordWriter` | Which day's trade file a record goes to |

**Stamping — reads the venue clock**

`ArtioExecutionReportBuilder` and `ArtioMarketAcceptor` (`TransactTime`), `ArtioAdminHandler` (`TransactTime`), `AdminResponseConverter`, `DropCopyPairer` (drop-copy trade time: the fill's epoch stamp converted to venue time; T-0606), `JdbcReferencePriceStore`, `BroadcastAdminAuditSink`, `TradingScheduler` (market-state broadcast), `CommandLogInstrumentService`, `CommandLogInstrumentGroupService`, `CommandLogMembershipService`, `CommandLogSystemConfigService`, `InMemoryInstrumentService`, `InMemoryInstrumentGroupService`, `InMemoryMembershipService`, `TestResetService`.

**Real time — `RealTime.millis()`**

| Where | Why real |
|-------|----------|
| `OeOutboundSender`, `MdArtioFixWriter`, `MdArtioRequestAdapter`, `MdApplVerIdValidator`, `MdSbeArtioFixControlPlaneAcceptor` | FIX `SendingTime (52)` |
| `MatchingRecoveryCoordinator`, `EodProcessor` | How long a run took |
| `BatchingTimeSeriesSink`, `QuiescenceMonitor` | Flush interval, maximum wait |
| `OrderToTradeMonitor` | A window counted in real seconds |
| `SequencerAdminCommandHandler` | Seed for transition tokens |
| `ScaledVenueClock`, `VenueClock.SYSTEM`, `VenueClockConfiguration` | The clock's own source |

**Departures from the original design that this closes:** `QuoteWindowManager` took no clock; new time-of-day code had been added without one (about fifty call sites); nothing enforced the rule. `QuiescenceMonitor`'s two reads are elapsed time and are now marked as such.

**Found then, fixed since:** good-till-date orders never expired in a running venue (the monitor was not started, no order was registered with it, and the expiry time ignored `ExpireDate`). Fixed by T-0230; `GtdExpirySystemTest` moves the venue clock to an order's expiry, and (T-0236) across the market close, where an order due before the next open expires. `TradingCalendarSystemTest` (T-0240) moves it across a weekend, a closed date, an early close and a late open.

## 4. System tests

System tests run on a fixed test clock by default. `VenueTestClockListener` (a JUnit launcher-session listener in `market-system-tests`) calls `VenueTestClock.install()` before any test class loads. That sets two JVM system properties, `market.clock.start` = `2026-01-05T12:00:00Z` and `market.clock.anchor` = now, which every venue context started in the JVM reads. The venue therefore reads Monday 5 January 2026, 12:00 UTC when the JVM's tests begin, whatever the real time, and advances at real speed: hours from every default schedule boundary (09:30, 09:30:30, 15:55, 16:00, 16:30).

- **Child processes.** A test that starts a venue process itself adds `VenueTestClock.jvmArgs()` to its command line (`TopologyBMultiProcessSystemTest`). `OrchestratorProcessFixture` sets `JAVA_TOOL_OPTIONS` to `VenueTestClock.javaToolOptions()`, which the venue JVMs the orchestrator starts inherit.
- **Moving the clock.** `VenueTestClock.setTime(instant, venue)` and `VenueTestClock.advance(duration, venue)` move the clock of the given venue context (give every context of one venue). **Put it back** in `@AfterEach` with `VenueTestClock.reset(venue)`: venue contexts are shared between test classes. A boundary the clock is moved past is not fired for the skipped time; move the clock to just before a boundary and let the scheduler fire it. See `VenueClockSystemTest`.
- **Running on the system clock:** `-Dmarket.test.clock=system`.
- A clock moved in one process is not moved in the others; multi-process tests share the starting clock only.

This reverses the earlier position that system tests do not control time ("system tests are black-box"): the tests are still black-box at the FIX wire, and the clock is set through the venue's own start-up configuration.
