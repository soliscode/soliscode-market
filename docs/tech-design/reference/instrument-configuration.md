# Instrument configuration: units and sizing

T-0258. For anyone writing a venue's `market.instruments[]` and its limits, by hand or by generating them (the simulator project does). See [build-and-test.md](build-and-test.md) for running the venue, and Feature 004's section "The Limits a Participant Meets" for the limits.

## Prices: nine decimals, configured as decimals

A price on the wire (`Price (44)`, `StopPx (99)`, `LastPx (31)`, …) is a decimal number of the instrument's currency. Inside the venue every price is a `long` with **nine implied decimals**: the wire price multiplied by 10⁹ (`PriceScale.UNIT`, ADR 046). That holds every decimal tick down to 0.000000001 and every binary tick down to 1/512 exactly: 1/256 (0.00390625) is 3,906,250 units. A wire price with more than nine decimals is rejected, never truncated (Feature 004 Rule P-0).

**Price-valued instrument settings are decimal strings**, so they do not depend on the scale:

| Setting | Unit | Example: 1.00 |
|---------|------|----------------|
| `market.instruments[*].tick` (required) | decimal, at most 9 places | `"1.00"` |
| `market.instruments[*].lowest-price`, `highest-price` (optional) | decimal, at most 9 places | `"1"` |
| `market.risk.max-order-notional`, `max-open-exposure`, `max-firm-open-exposure`, `max-daily-notional` | currency × 10,000 (Feature 018 Rule NV-1) | 1.00 × 100 shares = `1000000` |
| `market.pre-trade.price-band.width-bps`, `market.matching.market-order-collar.width-bps`, `aggressiveness.max-bps` | basis points (no price unit) | — |
| `market.instruments[*].aggressiveness.max-ticks` | ticks of the instrument | — |

Quantities (`min-qty`, `max-qty`, `lot-size`, `OrderQty`) are whole units: no implied decimals.

**The raw-unit keys are retired.** `tick-size`, `min-price` and `max-price` (integers in 0.0001 units) and `market.matching.peg.default-tick-size` are refused at start-up, with the decimal to set instead, for example `market.instruments[0].tick-size was retired by T-0290 (ADR 046): tick-size: 100 is 0.01; set tick: "0.01"`. A tick or price limit with more than nine decimals is refused too. A peg order moves in whole ticks of the instrument's `tick`.

**A worked example: US equities quoted in cents, $10 to $1,500.**

```yaml
market:
  instruments:
    - id: 1
      symbol: AAPL
      tick: "0.01"
      lowest-price: "10"
      highest-price: "1500"
      min-qty: 1
      max-qty: 1000000
      lot-size: 1
      shard: 0
```

A participant then sends `44=230.15` (internally `230150000000`). A price of `230.155` is not a multiple of the tick, so it is refused with "Price not a multiple of tick size"; `230.1550000001` has more than nine decimals and is refused with "Price 230.1550000001 has more decimals than the venue's 9".

**A U.S. Treasury in 1/256 of a point**, quoted as a percent of par:

```yaml
    - id: 2
      symbol: UST10Y
      tick: "0.00390625"     # 1/256
      lowest-price: "90"
      highest-price: "110"
      price-basis: PERCENT_OF_PAR
```

`44=99.515625` (99-16+) is accepted; `44=99.5156` is refused as off the tick.

**A configuration written in ticks instead** (`tick: "1"`, prices sent as whole numbers of cents, `44=23015`) also works, because every bound scales with it, but the venue then believes the price is 23,015.00, and anything quoted in currency (market data, notional limits, settlement) is in that unit too. Most system-test profiles use `tick: "1"`; three (`topology-a-execinst-allow`, `topology-a-mass-cancel-confirmed`, `topology-a-mass-cancel-dispatched`) use `tick: "0.0001"`.

The admin REST API (`GET`/`POST /admin/instruments`, `PATCH /admin/instruments/{id}`) takes and returns the same three values as decimal strings: `tick`, `lowestPrice`, `highestPrice`. The old raw-unit fields (`tickSize`, `minPrice`, `maxPrice`) are refused with `400`.

At start-up the venue logs each instrument in wire terms:

```
Instrument AAPL (id 1): tick 0.01, price 10 to 1500 (prices to 9 decimals)
```

## Reference data (Feature 041)

An instrument may describe what it is, beyond its trading rules. A U.S. Treasury note defined by its CUSIP:

```yaml
market:
  instruments:
    - id: 3
      symbol: UST10Y
      tick: "0.00390625"            # 1/256 of a point
      lowest-price: "50"
      highest-price: "150"
      shard: 0
      reference:
        security-type: TNOTE        # FIX SecurityType (167)
        security-id: "91282CJL6"    # FIX SecurityID (48)
        security-id-source: CUSIP   # FIX SecurityIDSource (22): CUSIP, SEDOL, ISIN, RIC, EXCHANGE_SYMBOL
        coupon-rate: "4.5"          # FIX CouponRate (223), a percent
        maturity-date: "2033-11-15" # FIX MaturityDate (541)
        issue-date: "2023-11-15"    # FIX IssueDate (225)
        currency: USD               # FIX Currency (15)
```

- **Validation at start-up.** A CUSIP's and an ISIN's check digit is checked. A security id needs its source, and identifies one instrument. The currency is three upper-case letters, the coupon is 0 to 100 with at most 9 decimals, and the issue date is not after the maturity date. A problem stops start-up and names the field, e.g. `market.instruments[UST10Y].reference.security-id 91282CJL7 has the wrong check digit (expected 6) for CUSIP`.
- **Admin REST** takes the same block as `reference` (camel case: `securityIdSource`, `couponRate`, …) on `POST` and `PATCH /admin/instruments`; `"reference": null` clears it.
- **Clients** may name the instrument by SecurityID with SecurityIDSource, and SecurityList / SecurityDefinition report the block with the instrument's tick as MinPriceIncrement (969). See `api-contracts.md`.
- **JDBC config source.** Instrument edits (tick, limits, reference data, …) are stored in `market_instruments` and are applied over the settings at the next start.

## The Treasury week (Feature 016 Rule PH-16)

U.S. Treasuries trade from 18:30 New York time the evening before each trading day to 17:30 on it, with no auctions. Monday's session opens on Sunday evening, and nothing opens on Friday evening. For every instrument of the venue:

```yaml
market:
  trading-schedule:
    timezone: America/New_York
    open-time: "18:30"
    post-close-end-time: "17:30"  # the close: without auctions, the session's end
    opens-previous-day: true      # the open is on the calendar day before the trading date
    auctions: NONE                # no calls and no pre-close: CLOSED -> CONTINUOUS -> CLOSED
    break-state: PRE_OPEN         # 17:30-18:30: orders rest until the open (CLOSED: refused)
  trading-calendar:
    closed-dates: [2026-11-26]    # no session opens on Wednesday evening, 2026-11-25
    special-sessions:
      - date: 2026-11-27
        close: "13:00"            # an early close: the session ends at 13:00
  instruments:
    - id: 3
      symbol: UST10Y
      eod:
        settlement-lag-days: 1    # T+1
```

The same keys go under `market.instruments[*].schedule` for one instrument, and win over the venue's. What follows from them:

- **The trading date** of Sunday 19:00 and of Monday 17:29 is Monday. From Monday's close on, it is Tuesday. Drop copy's `TradeDate (75)`, the settlement rows and the end of day use it.
- **Good-till-date.** `ExpireDate=20260202` expires at 17:30 on 2 February, when that session closes.
- **The end of day** for a date runs after that date's 17:30 close. With `break-state: PRE_OPEN` it then moves the instrument to `PRE_OPEN` (`SecurityTradingStatus` 21). With `CLOSED` the instrument stays at 18 until the open.
- **Checked at start-up.** The open must be after the close on the clock, so a session is shorter than 24 hours. An evening open without `opens-previous-day` is refused too, e.g. `market.instruments[UST10Y].schedule.open-time 18:30 must be before post-close-end-time 17:30 (set opens-previous-day for a session that opens the evening before)`.

A week can be tested without waiting by moving the venue clock (`venue-clock.md`) to just before each boundary. `TreasuryWeekSystemTest` runs a week in about 30 seconds that way.

## Sizing

Measured on 2026-10-14 (Topology A, JDK 25, a fresh JVM per measurement, heap used after a full collection, the venue started and idle, no orders):

| What | Heap |
|------|------|
| A venue with 2 instruments and a 10,000-order pool | 150 MB |
| Each order slot of `market.matching.order-state-pool-size` | about 0.45 KB (100,000 slots: 38 MB more than 10,000) |
| Each instrument (default `max-price-levels-per-instrument` 500) | about 0.5 to 0.6 MB (2 instruments: 189 MB; 102: 241 MB; 302: 373 MB, with a 100,000-order pool) |

So 100 instruments with a 100,000-order pool need about 250 MB of heap before any order rests, and a heap of 1 GB leaves ample room.

**The settings for about 100 instruments:**

- `market.matching.thread-count`: **1**. Multi-shard matching is not supported yet (T-0203); the venue refuses to start with more. Every instrument's `shard` is therefore 0 (any value is taken modulo the thread count).
- `market.matching.order-state-pool-size`: at least the most orders resting in the whole venue at once, every session together, plus resting stop orders. It is also the default venue-wide resting-order limit (`market.pre-trade.max-venue-resting-orders`). Per-instrument order structures are pre-sized to the pool divided by the number of instruments (at least 1,024 each) and grow if one instrument outgrows its share.
- `market.matching.max-price-levels-per-instrument` (default 500): the number of **occupied** price levels an instrument's book may hold, bids and offers together; not a range of prices. A $900 stock that moves two percent crosses 1,800 one-cent levels, but only the levels with orders resting at them count. An order that would open a level beyond the limit is rejected ("Price level limit reached — order rejected", `OrdRejReason=99`).
- `market.pre-trade.max-resting-orders` (per session, default 1,000): above what one participant rests at once. A market maker quoting both sides of 100 instruments rests 200.
- `market.transport.inbound-queue-capacity` / `outbound-queue-capacity` (default 4,096): 8,192 kept up with about 1,500 orders a second in the simulator's measurement; 128 did not.

**Instruments per process.** No fixed limit was found. Instrument ids are array indexes in several places, sized by the highest id configured (or grown when an instrument is added at run time), so keep ids small and dense: 1 to 100 rather than 1001 to 1100. Until T-0258 the closing-price store was a fixed 1,024 entries, and an instrument with an id of 1,024 or more crashed the matching thread at its closing auction.
