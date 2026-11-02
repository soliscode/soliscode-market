# Feature 041 — Design

## 1. Domain model

`InstrumentReference` (market-api) is an optional block on `Instrument` (`reference()`, never null; `InstrumentReference.NONE` holds nothing). Its fields are the FIX Instrument component's reference fields: security type (167), security id (48) and source (22, the `SecurityIdSource` enum: CUSIP, SEDOL, ISIN, RIC, EXCHANGE_SYMBOL), coupon (223, a `BigDecimal` percent), maturity (541) and issue (225) dates, and currency (15).

The record also carries the FIX forms its encoders write — the coupon's mantissa and scale and the dates as `YYYYMMDD` — derived by its compact constructor, so writing a reference allocates nothing on the outbound path.

`InstrumentReference.problems()` is the RD-2 validation; a CUSIP's and an ISIN's check digits are checked by `SecurityIdSource.invalidReason`.

`NewInstrumentRequest.reference` and `InstrumentUpdate.reference` (a `FieldOverride`: keep, or set; setting `NONE` clears) carry it through the admin API. `InMemoryInstrumentService` indexes instruments by `(source, id)` for `InstrumentService.findInstrumentBySecurityId`, keeps the index when an id changes or is cleared, and refuses a block with problems or an id another instrument has.

## 2. Settings and admin API

`market.instruments[*].reference` binds to `InstrumentsProperties.InstrumentConfig.ReferenceConfig` (strings for the coupon and dates, so that start-up can name a field it cannot read). `MarketConfigValidator.validateInstrumentReferences` reports each problem as `market.instruments[<symbol>].reference.<field> …`, and a security id given to two instruments.

Admin REST takes and shows a `reference` object (`securityType`, `securityId`, `securityIdSource`, `couponRate` as a decimal string, `maturityDate`, `issueDate` as `YYYY-MM-DD`, `currency`); `"reference": null` on PATCH clears it. `InstrumentJson` holds both directions.

## 3. Order entry

The decoder views (`OeNewOrderView`, `OeCancelView`, `OeMassCancelView`) gained `securityId()` and `securityIdSource()` (empty when absent), parsed by the FIX 4.4 plugin; the RFQ `QuoteRequest` acceptor parses them in its NoRelatedSym group.

`ArtioFixTranslator.resolveInstrument` applies RD-4 for NewOrderSingle, OrderCancelRequest, OrderCancelReplaceRequest, OrderMassCancelRequest and QuoteRequest. The order context keeps the instrument's Symbol whichever way the order named it, so the reports name it consistently.

Outbound, `OeExecReportView.instrumentReference()` is written by the FIX 4.4 plugin after Symbol. The generated-encoder paths use `FixInstrumentFields` — the catch-up ExecutionReport, the drop copy's TradeCaptureReport and SecurityStatus. That class is per thread, with scratch bytes for the dates.

## 4. Discovery

`InstrumentDiscovery` (market-session) builds the `SecurityList` (35=y) and `SecurityDefinition` (35=d) answers from the instrument service. The order-entry acceptor dispatches 35=x and 35=c to it after the catalog gate (`SessionMsgTypeFeatureMap`: `c`/`d` → `SECURITY_DEFINITION_REQUEST`, `x`/`y` → `SECURITY_LIST_REQUEST`); the market-data handler answers them too.

MinPriceIncrement (969) is added to the venue's FIX 4.4 dictionary as an extension field. It goes on SecurityList entries and SecurityDefinition, written from the tick at its shortest exact decimal; RoundLot (561) is the lot size.

A list is sent in as many messages as it needs, each small enough for the FIX engine's per-session encoding buffer (16 KB; T-0343). Every fragment carries the request's SecurityReqID, one SecurityResponseID, the SecurityRequestResult and TotNoRelatedSym (393, the instruments in all the fragments); LastFragment (893) is N on each but the last, which has Y. A small list is one message with LastFragment = Y.

## 5. Market data

Each market-data instrument entry carries the instrument's reference block, taken from the settings at start-up. The FIX market-data plugins write the reference fields after Symbol on snapshots, incrementals, trades and SecurityStatus. MarketDataRequest and the SBE control plane accept SecurityID with SecurityIDSource, resolved through the instrument service to the Symbol path.

## 6. JDBC store

`InstrumentJdbcStore` (market-app) is active with `market.config.source=JDBC`. Migration V10 extends `market_instruments` with the configuration and reference columns and an `instrument_json` column holding the instrument in full (its broadcast JSON).

`InstrumentBootstrap` seeds the instruments from the settings, then calls `loadInto`:
- each stored row replaces its instrument's configuration through `applyInstrumentUpdated`, keeping the instrument's halted and suspended state;
- a row the settings do not define is loaded with a warning;
- an instrument the table does not hold is added to it.

From the application-ready event the store writes every create, update, halt, resume, suspend and unsuspend through, on one thread, skipping replays. It upserts with `JdbcUpsert` (H2 and PostgreSQL), as the other JDBC writers do.

## 7. Tests

| Test | Covers |
|------|--------|
| `InstrumentReferenceTest`, `InMemoryInstrumentServiceReferenceTest` | the model, validation, index |
| `InstrumentReferenceBindingTest`, `MarketConfigValidatorTest` | settings |
| `AdminInstrumentRestControllerMutationTest` | admin API |
| `ArtioFixTranslatorNewOrderTest`, `Fix44OeStandardPluginTest` | order entry in and out |
| `InstrumentDiscoveryTest` | SecurityList, SecurityDefinition |
| `JdbcSchemaContract` (H2 and PostgreSQL) | the JDBC store across a restart |
| `InstrumentReferenceSystemTest` | the Treasury end to end over FIX |
