# Feature 041 — Requirements

## Rules

### RD-1 — An optional reference block per instrument
An instrument may carry: security type (FIX 167, e.g. `TNOTE`, `TBOND`, `TBILL`, `CS`), security id (48) with its source (22: CUSIP, SEDOL, ISIN, RIC, exchange symbol), coupon rate (223, a percent), maturity date (541), issue date (225) and currency (15, ISO 4217). Every field is optional; an instrument without the block behaves as before.

### RD-2 — Validation
- A security id needs its source, and a source needs an id.
- A CUSIP is 9 characters and its check digit is right; an ISIN is 12 characters, starts with two letters, and its check digit (Luhn) is right.
- The currency is three upper-case letters. The coupon is between 0 and 100, with at most 9 decimals. The issue date is not after the maturity date.
- A security id and source identify at most one instrument.

A violation stops start-up (settings) or is refused with 400 (admin API), naming the field.

### RD-3 — Configurable everywhere instruments are
The block is set in `market.instruments[*].reference`, through the admin API (`reference` on POST and PATCH `/admin/instruments`, where `null` clears it), and is stored by the JDBC source (RD-8). It is in the settings catalog.

### RD-4 — Naming an instrument by SecurityID
NewOrderSingle, OrderCancelRequest, OrderCancelReplaceRequest, OrderMassCancelRequest, QuoteRequest and MarketDataRequest (FIX and the SBE control plane) may name the instrument by SecurityID (48) and SecurityIDSource (22) instead of, or as well as, Symbol (55).
- An unknown pair is rejected as an unknown instrument: `Unknown SecurityID 912828XG0 (SecurityIDSource 1)`, with the message's usual unknown-symbol code.
- A pair and a Symbol that name different instruments are rejected: `SecurityID 912828XG0 (SecurityIDSource 1) is not Symbol AAPL`.
- A SecurityID without SecurityIDSource is rejected with `SecurityID requires SecurityIDSource`, the reverse with `SecurityIDSource requires SecurityID`, and a source the venue does not take with `Unsupported SecurityIDSource <value>`. On market data, these three have no MDReqRejReason; an unknown or mismatched pair has 281=0 (unknown symbol).
- **A mass cancel** (T-0487, Feature 040 Rules MC-3 to MC-5) cancels nothing in any of these cases, and is always answered. A request that names no instrument the venue knows is answered as `market.session.mass-cancel.unknown-instrument` says: rejected with 532=1 (`REJECT`, the default), or accepted with 533=0 (`ACCEPT`). A pair that is not the Symbol, and an unknown pair with a known Symbol, are always rejected, with 532=1. The three in the last point are always rejected, with 532=99. So is a type 1 request that names no instrument.

### RD-5 — Outbound Instrument component
ExecutionReport, TradeCaptureReport, SecurityStatus and FIX market data (snapshot, incremental, trade) carry the instrument's Symbol and, when it has a reference block, SecurityID, SecurityIDSource, SecurityType, CouponRate, MaturityDate and IssueDate. An instrument without the block is unchanged on the wire.

### RD-6 — Instrument discovery
- **SecurityListRequest (35=x)** with SecurityListRequestType (559) 4 (all securities) is answered with one SecurityList (35=y) holding every instrument; type 0 (by Symbol or SecurityID) with that instrument. Each entry carries the Instrument component, Currency and MinPriceIncrement (969), the instrument's tick. SecurityRequestResult (560) is 0, or 2 when nothing matches, or 1 for an unsupported request type.
- **SecurityDefinitionRequest (35=c)** naming one instrument (Symbol or SecurityID) is answered with a SecurityDefinition (35=d): SecurityResponseType (323) 1 with the same fields, or 6 (cannot match) for an unknown instrument.
- Both are answered on the order-entry and market-data ports. MinPriceIncrement is an extension field in FIX 4.4 (defined in FIX 5.0). The price precision is not a separate field: a FIX price is a decimal string, its decimals follow from MinPriceIncrement, and the venue holds 9 (ADR 046).

### RD-7 — Gated by the feature catalog
`cross-and-multileg: SECURITY_DEFINITION_REQUEST` gates 35=c and the new `SECURITY_LIST_REQUEST` gates 35=x. Both are IMPLEMENTED; the full feature profile enables both. A disabled request is refused with BusinessMessageReject (BusinessRejectReason 3) on order entry, as other catalog values are.

### RD-8 — Instrument edits survive a restart on the JDBC source
With `market.config.source=JDBC`, every instrument create and update is written to `market_instruments`. At start-up, after the settings seed the instruments, each stored row overrides its instrument's configuration (tick, price and quantity limits, trading mode, price band, group, per-instrument overrides and the reference block), as a runtime edit would. An empty table is first filled from the settings. Halted and suspended are not restored: they are trading state, not configuration.

## Acceptance criteria

| AC | Criterion |
|----|-----------|
| AC-RD-1 | A Treasury defined in the settings by CUSIP, with coupon, maturity and currency, starts; one with a bad check digit stops start-up naming the field |
| AC-RD-2 | The admin API creates and patches the reference block, validates it, and shows it on GET |
| AC-RD-3 | An order, a cancel and a market-data request naming the Treasury by SecurityID are accepted; an unknown or mismatched pair is rejected with the reason |
| AC-RD-4 | The ExecutionReport, TradeCaptureReport and market data for the Treasury carry 48, 22, 167, 223 and 541 |
| AC-RD-5 | SecurityList answers with every instrument and the Treasury's MinPriceIncrement 0.00390625; SecurityDefinition answers for the Treasury, and with 323=6 for an unknown instrument |
| AC-RD-6 | With the JDBC source, a tick and reference changed at runtime are in effect after a restart |

## Configuration

| Key | Type | Meaning |
|-----|------|---------|
| `market.instruments[*].reference.security-type` | string | FIX SecurityType (167) |
| `market.instruments[*].reference.security-id` | string | SecurityID (48) |
| `market.instruments[*].reference.security-id-source` | `CUSIP` \| `SEDOL` \| `ISIN` \| `RIC` \| `EXCHANGE_SYMBOL` | SecurityIDSource (22) |
| `market.instruments[*].reference.coupon-rate` | decimal string | CouponRate (223), percent |
| `market.instruments[*].reference.maturity-date` | `YYYY-MM-DD` | MaturityDate (541) |
| `market.instruments[*].reference.issue-date` | `YYYY-MM-DD` | IssueDate (225) |
| `market.instruments[*].reference.currency` | string | Currency (15) |
| `market.features.cross-and-multileg` | list | adds `SECURITY_LIST_REQUEST` |

## Edge cases
- An instrument stored in the database but not in the settings is loaded into the instrument service with a warning: matching and market data are configured from the settings, so it cannot trade (runtime instrument creation has the same limit).
- Market data takes each instrument's reference from the settings at start-up; a reference changed at runtime reaches order entry and discovery at once, and market data after a restart.

## Out of scope
- Spread and strategy instruments (rolls, switches): a later stage of multileg (T-0031).
- Tick rules that vary with price (FIX 1205–1209).
