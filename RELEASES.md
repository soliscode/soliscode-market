# Market releases

Each release is installed in the local Maven repository as `1.0.N` and tagged `v1.0.N`.
See docs/tech-design/reference/build-and-test.md, "Releases".

## 1.0.5 — 2026-10-14

Commit `e855340`. Full system suite: Tests run: 574, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:1.0.5`; the venue's executable jar is
`com.soliscode:market-app:1.0.5:jar:boot`.

### Caller-visible changes

- **T-0256 — continuous trading mode.** New `market.trading-schedule.mode` (`DAILY`, the default, or `CONTINUOUS`) and `market.instruments[*].schedule-mode` (overrides it per instrument); any other value stops the venue at start-up naming the key. A continuous instrument is `CONTINUOUS` from start whatever the time and the calendar (an operator's halt stays), has no auctions and no close, takes no part in the scheduled or start-up end of day, and its good-till-date orders expire at their own time only. A venue with a continuous instrument opens the market at start (no `publish-market-open-on-start` needed). A venue whose instruments are all continuous has an end of day only when an operator runs one (`POST /admin/end-of-day`), for the venue-zone calendar date unless another is named; Day orders live until then. Venues that do not set the mode are unchanged.

### Tasks

- T-0256: continuous trading mode, for the venue or one instrument

## 1.0.4 — 2026-10-14

Commit `0605eeb`. Full system suite: Tests run: 573, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:1.0.4`; the venue's executable jar is
`com.soliscode:market-app:1.0.4:jar:boot`.

### Caller-visible changes

- **T-0257 — market data from logon.** The market-data engine hands each session to its library at logon (`market.artio.market-data.sole-library`, default `true`): a MarketDataRequest sent right after the Logon reply is served. Before, it could be dropped without a reject and had to be sent again. A process that connects its own Artio library to the venue's market-data engine (only the in-JVM test harness did) must set the setting to `false`.
- **T-0257 — readiness file.** New `market.readiness-file`: written once the venue takes logons (`ready=true`, pid, ports), removed when it stops; log line `VENUE_READY` (or `VENUE_NOT_READY` after `market.readiness-timeout-seconds`, default 60).
- **T-0257 — documentation.** `docs/tech-design/reference/standalone-venue.md`: how to start, configure and stop a single-process venue. It records that `market.risk.max-net-long-position`, `max-daily-qty` and `max-order-notional` must be positive (the venue does not start otherwise) and that a venue needs a feature catalog (none is enabled by default).

### Tasks

- T-0257: a single-process venue for an outside caller: HOWTO, readiness file, market data served from logon

## 1.0.3 — 2026-10-14

Commit `bfe0f56`. Full system suite: Tests run: 572, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:1.0.3`; the venue's executable jar is
`com.soliscode:market-app:1.0.3:jar:boot`.

### Caller-visible changes

- **T-0258 — instrument units.** Nothing about prices changed; what changed is that they are documented: every price-valued setting (`tick-size`, `min-price`, `max-price`, the notional and exposure limits) is in the venue's internal unit, the wire price × 10,000. See `docs/tech-design/reference/instrument-configuration.md` for a worked example and sizing.
- **T-0258 — start-up log.** The venue logs one INFO line per configured instrument with its tick and price bounds in wire terms.
- **T-0258 — instrument ids of 1,024 or more.** The closing auction (and the restore of a snapshot) of an instrument with such an id no longer crashes the matching thread.

### Tasks

- T-0258: the units of every price-valued setting, a start-up log in wire terms, and sizing for 100 instruments

## 1.0.2 — 2026-10-14

Commit `28b8a66`. Full system suite: Tests run: 572, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:1.0.2`; the venue's executable jar is
`com.soliscode:market-app:1.0.2:jar:boot`.

### Caller-visible changes

- **T-0260 — resting-order limits per session, per firm and for the venue.** `market.pre-trade.max-resting-orders` (default 1,000) now limits each session's own open orders; before, it was one count for the whole venue, applied only when an open-exposure limit was set. New: `market.pre-trade.max-firm-resting-orders` (default none) and `market.pre-trade.max-venue-resting-orders` (default `market.matching.order-state-pool-size`). The refusal reads `Maximum resting order count exceeded: session` (or `firm`, `venue`); before, it read `Open exposure limit exceeded`.
- **T-0260 — open exposure is counted per session** (`market.risk.max-open-exposure`); it was venue-wide.
- **T-0260 — `OrdRejReason=3` (Exceeds limit)** for the resting-order and open-exposure refusals (`Maximum resting order count exceeded: …`, `Open exposure limit exceeded`, `Firm open exposure limit exceeded`); they were sent with 0.
- **T-0260 — configuration check.** `order-state-pool-size` must be at least `max-venue-resting-orders`; it is no longer compared with `max-resting-orders`, so a per-session limit above the pool is valid.

### Tasks

- T-0260: resting orders are limited per session, per firm and for the venue; open exposure per session

## 1.0.1 — 2026-10-14

Commit `08adc8f`. Full system suite: Tests run: 570, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:1.0.1`; the venue's executable jar is
`com.soliscode:market-app:1.0.1:jar:boot`.

### Caller-visible changes

The first release. What a caller sees differently from a `1.0-SNAPSHOT` installed before 2026-10-14 (the simulator measured with the one installed on 2026-10-13 at 17:21):

- **T-0244 — illegal trading-state transitions are refused.** A transition the state table does not allow (for example `PRE_OPEN` → `CLOSED`, or `PRE_CLOSE` → `CONTINUOUS`) changes nothing; the instrument's current state is announced again, and an admin command answers `INVALID_STATE`. A scheduled open takes a `CLOSED` instrument to `PRE_OPEN` first.
- **T-0246 — the settlement file has content.** Each account's net position per instrument, from the day's fills, busts and corrections. `market.instruments[*].eod.settlement-lag-days` (default 2) is read, in trading days. Continuous settlement runs only where `market.eod.continuous-settlement-enabled` is `true`.
- **T-0252 — the settlement file's name and trailer.** It is `settlement_{businessDate}_{shardId}.csv` (was `settlement-{businessDate}.csv`) and ends with `TRAILER,RecordCount=N,ControlSum=S`; the continuous settlement file has the trailer too. Files under the old name are not looked for.
- **T-0251 — logons wait for an overdue good-till-date order's expiry at recovery** every time (a race could open the gate before the expiry was confirmed).
- **T-0255 — a trading-state move by the scheduler's helpers returns once the session layer holds the new state.** Every write to an Artio library (initiate, logout, disconnect) is serialised with the library's other sends, in the venue and in the test clients.
- **T-0261 — session-level messages are not reported or answered.** Heartbeats, Logouts and the like are no longer logged as "Unsupported MsgType", and a drop-copy session no longer answers its client's Heartbeats with a 35=j. An application message the venue does not handle is now refused with a BusinessMessageReject (35=j, reason 3) naming its type; before, it was logged and dropped.
- **T-0263 — versions.** This build is `com.soliscode:<module>:1.0.1`; the venue's executable jar is `com.soliscode:market-app:1.0.1:jar:boot`. `1.0-SNAPSHOT` keeps changing with every build and should no longer be depended on.

### Tasks

- The first release: the tasks before it are in the git log.
