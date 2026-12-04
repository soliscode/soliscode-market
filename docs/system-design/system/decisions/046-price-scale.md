# ADR 046 — Prices are held at one venue-wide scale of 10⁹ (9 decimals), so every binary tick down to 1/512 is exact; prices are configured and shown as decimals, and data written at the old scale is refused, not misread

**Status:** Accepted (2026-10-28) by the user; built in T-0290 (#290). Found in the
simulator's U.S. Treasury survey of release 0.1.23. It changes the scale every price in the venue
is held at, from 10⁴ to 10⁹. It applies to every topology and every process. It builds on T-0288
(#288, values held exactly or refused) and T-0289 (#289, the notional in 128 bits, in currency ×
10⁴ whatever the price scale).

## Context

Every price in the venue is an `int64` with an implied scale of 10,000: $1.23 is 12,300. Treasuries
trade in 32nds of a point and fractions of a 32nd, sent on FIX as a decimal percent of par:
99-16+ is 99.515625, and the finest common tick, 1/256, is 0.00390625. That needs 8 decimals, and
CME carries 9. At 4 decimals even 1/32 (0.03125) cannot be held; the finest binary tick that fits
is 1/16.

**The scale is assumed everywhere and recorded nowhere** (surveyed 2026-10-28):
- **In code**, 14 private definitions or literals, used at about 25 sites:
  - `OeDecimals.PRICE_DECIMALS`, and its copy in `Fix44OeEncoders` (`÷ 10_000`);
  - `ArtioExecutionReportBuilder`, `ArtioTradeCaptureReportBuilder` and `ArtioRfqResponsePoller` (`PRICE_SCALE = 4`);
  - `FixTagWriter` (market data), which prints exactly four fraction digits;
  - `InstrumentConfiguration`'s start-up log;
  - `Notional`'s short form, which assumes the price has 4 decimals.
- **Raw integers leave the process with the scale implied** at about 10 surfaces: SBE market data, the event feed's Kafka rows and checkpoints, audit records (files and JDBC), the end-of-day corrections file, the reference-price store, and admin REST JSON. JSON clients lose precision above 2⁵³.
- **Persisted data has no scale marker:**
  - the command log is headerless SBE bodies;
  - the event log is raw `Bytes`, and its `fillPrice` field also carries an auction sub-phase, a flag or a `yyyymmdd` date, depending on the event type;
  - the BookChanged log, order-context log and session journal (ADR 043; removed since by T-0513) have no version;
  - only venue snapshots (`VSNP` v2), the admin broadcast frame (`MADC` v1), the SBE schemas and the Kafka rows have versions, and none of those records a scale.
- **Configuration** sets prices in raw 0.0001 units in about 70 instrument entries across 18 YAML files, 13 YAML blocks embedded in Java tests, and the docs. `tick-size` is an `int`, so at 10⁹ a tick of $2.15 or more would not even fit.
- **Arithmetic that breaks at a larger scale:**
  - `MutableOrderContext.cumNotional` (`+= qty × price`, from which AvgPx is computed) overflows silently at 10⁹ once the quantity passes about 9 × 10⁷ at a price of 100.
  - AvgPx is truncated, where Feature 002 says rounded.
  - `BustCorrectionEvent` carries `cumNotional` as an `int64` between processes.

## Decision

### 1. One venue-wide scale: 10⁹ (9 decimals)
`com.soliscode.market.api.PriceScale` holds it: `DECIMALS = 9` and `UNIT = 1_000_000_000L` (1.0).
Every encoder, decoder and formatter uses it, and no private copy is left; `OeDecimals.PRICE_DECIMALS`
and `Notional`'s short form read it.

- **It holds every binary tick down to 1/512 exactly**, and every decimal tick down to 10⁻⁹. That matches CME's 9 decimals. 1/256 is 3,906,250 units.
- **The largest price is about 9.2 × 10⁹** (9.2 billion currency units). That is enough for every instrument the venue trades; a share at $700,000 is 7 × 10¹⁴ units.
- **Matching, the book and the hot path are unchanged:** prices stay `long`, nothing allocates, and nothing is rescaled per order. Only the meaning of a unit changes.
- **The notional is unchanged:** it stays in currency × 10⁴ (T-0289), so a risk limit keeps its value.

### 2. Arithmetic made safe for the new scale
- **`cumNotional`**, from which AvgPx is computed, becomes a 128-bit sum (two `long`s) in the order context. It never crosses a process: `BustCorrectionEvent` declares `buyCumNotional` and `sellCumNotional`, but no process reads or writes them (§4).
- **AvgPx** is the exact quotient, **rounded half up to the price scale (10⁻⁹)**, and sent at full precision. That settles Feature 002's "rounded".
- **Price × basis points** (collar, price band, circuit breaker) is bounded like the collar already is in the validator, so it saturates instead of overflowing. It cannot overflow below a $9 × 10⁵ price at 10,000 bps, but the guard costs nothing.
- **The midpoint auction reference** is rounded to the instrument's tick: to the nearest tick, ties to the lower price. It is only a tie-break reference, and the clearing price is always one of the book's own prices, so it is already on the tick. Rounding the reference keeps the rule one sentence long: every price the venue derives is on the tick.
- **The peg tick** is always the instrument's tick. It used to fall back to 1 raw unit, which would be 10⁻⁹. `market.matching.peg.default-tick-size` is retired (§3).
- **The event feed's VWAP and notional** stay `double`. They are inexact past 2⁵³, but they are statistics and never feed back into the venue.

### 3. Prices are configured as decimals, under new names
A configured price is a decimal string, so it does not depend on the scale.
- **New keys:** `market.instruments[*].tick: "0.00390625"`, `lowest-price: "90"` and `highest-price: "110"`. They replace `tick-size`, `min-price` and `max-price`.
- **The old keys are refused at start-up**, with a message giving the decimal form, for example `tick-size: 10000 is 1.0; set tick: "1.0"`. They are renamed rather than reinterpreted: `min-price: 1` cannot say whether it means 0.0001 or 1, and reading it either way would silently change a venue's limits.
- **A tick or price limit that cannot be held exactly at 10⁹** (more than 9 decimals) is refused at start-up, as T-0288 refuses an inexact order.
- **`market.matching.peg.default-tick-size` is retired.** The instrument's tick applies.
- **The admin REST API** takes and returns instrument prices as decimal strings (`tick`, `lowestPrice`, `highestPrice`). The old raw-unit fields are refused with `400` and a message. JSON numbers are not used for prices, because they lose precision past 2⁵³.

### 4. Wire formats
- **FIX** (order entry, drop copy, RFQ, FIX market data in 4.4 and 5.0SP2) sends every price at full precision with trailing zeros dropped: `99.515625`, `100`, `10.5`. An equity price looks as it does today. AvgPx is the one value that gains digits, since it is now rounded at 10⁻⁹ rather than truncated at 10⁻⁴.
- **SBE market data** moves to **schema version 2.** `Price` becomes a composite with an `int64` mantissa and a constant exponent of −9, so the scale is stated in the schema and a decoder generated from it reads the price correctly. Every message header carries schema version 2, so a version 1 decoder can tell that it cannot read the message.
- **The transport schema** (`market-messages.xml`) moves to **version 7.** The price fields keep their `int64` type at the new scale, `BustCorrectionEvent`'s `buyCumNotional` and `sellCumNotional` turned out to be read and written by no process (each side recomputes AvgPx from its own order context), so they are documented as not carried rather than widened. Messages travel as SBE bodies without a header, so nothing on the wire tells the versions apart: every process of a venue is upgraded together, and the persisted stores are guarded by §5.
- **The event feed's Kafka rows** move to **row version 2** and carry prices as decimal strings. **Audit records and the end-of-day corrections file** carry prices as decimal strings too; the audit JDBC `fill_price` becomes `DECIMAL(19, 9)`.

### 5. Data written at the old scale is refused, not misread
Every store that holds prices records the scale it was written at, and a process refuses at start-up to read a store written at another scale.
- **The Chronicle stores** (the command log, and the event log with the BookChanged and order-context logs under it) get a marker file, `price-scale`, holding `9`. The session journal (ADR 043) needed none: its archive was deleted at every start (`deleteArchiveOnStart`) and replicated from the active process; T-0513 removed the journal. It is written when the store is created. A store directory that holds data and has no marker was written at 10⁴, and is refused with a message naming the directory and telling the operator to start that store empty.
- **Venue snapshots** move to `VSNP` version 3, which is at 10⁹. Versions 1 and 2 are refused with the same message.
- **The admin broadcast frame** moves to `MADC` version 2 (instrument JSON in the decimal form). Version 1 is refused.
- **The event feed's checkpoints** get a version; one without it is refused, and the feed rebuilds from the start of its sources.
- **The reference-price store is migrated, not refused.** It is the previous close that MOO orders count at (T-0289), and it is small and self-describing:
  - the FILE store gains a header line `# price-scale 9`, and a file without one is read at 10⁴, multiplied by 10⁵ and rewritten;
  - the JDBC store gets a Flyway migration that multiplies both columns by 10⁵ and records the scale in a one-row table.
- **The unused `market_instruments` table's `tick_size INTEGER`** becomes `BIGINT`, so it can hold a tick of $2.15 or more at 10⁹.

The venue is not yet in production, and every Chronicle store is a day's or a run's data. Refusing
old data costs one empty start. Migrating it would mean rewriting every price field of every
record type. That includes the event log, where `fillPrice` holds other kinds of value for some event types,
and a migration that misreads one of those would corrupt the record rather than fail.

### 6. How a client learns an instrument's precision and tick
Until #294 adds SecurityList and SecurityDefinition with MinPriceIncrement (969), a client learns
the tick from the venue's published configuration or from admin REST (`GET /admin/instruments`,
now in decimals). The venue's precision is stated once, in `api-contracts.md`: every price to 9
decimals.

### 7. Documents
Rewritten to state the new scale:
- the system design: the constitution, `api-contracts.md`, `domain-model.md` and the glossary;
- the tech design: serialization (`cross-cutting/serialization.md` and `serialization.md`) and `instrument-configuration.md`;
- Features 002 (AvgPx rounding), 025 (the peg tick), 026, 037 (SBE schema version 2) and 004 (Rule P-0's "the venue's 4" becomes "9");
- the settings catalog, and every YAML example in `docs/`.

`RELEASES.md` "Unreleased" lists the settings rename, the wire precision, the two schema versions and the refusal of old data.

## Consequences
- Treasury prices to 1/256 of a point (1/512 if needed) are exact end to end, and any decimal tick down to 10⁻⁹ can be configured.
- An equity venue behaves as before, apart from AvgPx gaining precision and the settings and admin REST fields being renamed.
- Every configuration must be converted to the decimal form once. Start-up says exactly how.
- A venue upgraded with existing stores must start those stores empty (the reference prices are kept).
- The largest price falls from about 9.2 × 10¹⁴ to about 9.2 × 10⁹, which is still well above any instrument the venue trades.
- SBE market-data consumers regenerate their decoders from schema version 2.

## Rejected
- **A per-instrument decimal exponent (option B):** it would keep old data readable, but every encoder and decoder would need the instrument to format or parse a price. FIX tag order is not guaranteed, so decoding would wait until the symbol is known, and every aggregate across instruments (the notional, the feed's statistics) would have to normalise first.
- **Prices as integer counts of a per-instrument unit (option C):** exact, and natural for 32nds, but every price would change meaning in the book, the wire and the logs. It is the largest semantic change, for no precision the 10⁹ scale lacks.
- **10⁸ (8 decimals):** enough for 1/256, but not for 1/512, and it would not match CME's 9.
- **Keeping the setting names and reinterpreting their values:** silently wrong for every unconverted configuration (§3).
- **Migrating the Chronicle stores:** see §5.
