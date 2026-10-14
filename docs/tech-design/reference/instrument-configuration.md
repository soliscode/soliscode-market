# Instrument configuration: units and sizing

T-0258. For anyone writing a venue's `market.instruments[]` and its limits, by hand or by generating them (the simulator project does). See [build-and-test.md](build-and-test.md) for running the venue, and Feature 004's section "The Limits a Participant Meets" for the limits.

## Prices: four decimals, fixed point

A price on the wire (`Price (44)`, `StopPx (99)`, `LastPx (31)`, …) is a decimal number of the instrument's currency. Inside the venue every price is a `long` with **four implied decimals**: the wire price multiplied by 10,000. A wire price with more than four decimals is truncated to four.

**Every price-valued setting is in the internal unit:**

| Setting | Unit | Example: 1.00 |
|---------|------|----------------|
| `market.instruments[*].tick-size` | internal (×10,000) | `10000` |
| `market.instruments[*].min-price`, `max-price` | internal (×10,000) | `10000` |
| `market.risk.max-order-notional`, `max-open-exposure`, `max-firm-open-exposure`, `max-daily-notional` | internal price × quantity | 1.00 × 100 shares = `1000000` |
| `market.pre-trade.price-band.width-bps`, `market.matching.market-order-collar.width-bps`, `aggressiveness.max-bps` | basis points (no price unit) | — |
| `market.instruments[*].aggressiveness.max-ticks` | ticks of the instrument | — |

Quantities (`min-qty`, `max-qty`, `lot-size`, `OrderQty`) are whole units: no implied decimals.

**A worked example: US equities quoted in cents, $10 to $1,500.**

```yaml
market:
  instruments:
    - id: 1
      symbol: AAPL
      tick-size: 100          # 0.01
      min-price: 100000       # 10.00
      max-price: 15000000     # 1,500.00
      min-qty: 1
      max-qty: 1000000
      lot-size: 1
      shard: 0
```

A participant then sends `44=230.15` (internally `2301500`). A price of `230.155` is `2301550`, which is not a multiple of the tick (`100`), so it is refused with "Price not a multiple of tick size"; `230.15501` would be truncated to `230.155` first.

**A configuration written in ticks instead** (`tick-size: 1`, prices sent as whole numbers of cents, `44=23015`) also works, because every bound scales with it, but the venue then believes the price is 23,015.00, and anything quoted in currency (market data, notional limits, settlement) is in that unit too. Most system-test profiles use `tick-size: 10000` (1.00); three (`topology-a-execinst-allow`, `topology-a-mass-cancel-confirmed`, `topology-a-mass-cancel-dispatched`) use `tick-size: 1` (0.0001), which their start-up lines now show.

At start-up the venue logs each instrument in wire terms, so a mis-scaled configuration shows:

```
Instrument AAPL (id 1): tick 0.01, price 10 to 1500 on the wire (configured tick-size 100, min-price 100000, max-price 15000000; 1.0 = 10000)
```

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
