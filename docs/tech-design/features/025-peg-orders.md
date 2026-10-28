# Feature 025 — Peg Orders: Java Implementation Design

> Implements [system-design/features/025-peg-orders/requirements.md](../../system-design/features/025-peg-orders/requirements.md) and [system-design/features/025-peg-orders/design.md](../../system-design/features/025-peg-orders/design.md).
> Follows conventions in [reference/java-conventions.md](../reference/java-conventions.md) and [reference/framework-patterns.md](../reference/framework-patterns.md).
> Assumes Feature 001 (CLOB), 002 (Order Lifecycle), 004 (Pre-Trade Checks), 023 (Iceberg Orders) are implemented.

---

## 1. Decisions

| # | Decision | Choice | Rationale |
|---|----------|--------|-----------|
| D-1 | FIX tag parsing for peg fields (1094 / 211 / 1096) | B: Raw FIX tag access using `message.getString(1094)` etc. with `checkUserDefinedFields=false` in QuickFIX/J session settings; no DataDictionary modification needed; `FIXTranslator` reads the tags directly | Tags 1094 and 1096 are FIX 5.0 fields used here as custom extensions; raw access avoids modifying the FIX 4.4 DataDictionary and works identically to standard tag access at runtime |
| D-2 | Reprice method placement | B: Inline reprice methods on `InstrumentProcessor` — `runBidPegPass()`, `runAskPegPass()`, `runMidPegPass()`, `runMarketPegPass()`, `runDormantActivation()` — called from `processCommand()` after each book-changing operation | Keeps repricing synchronous and single-threaded per instrument; no cross-layer coordination; avoids an extra class for logic that is tightly coupled to `InstrumentProcessor`'s book and index state |
| D-3 | DormantPegList sub-array element representation | A: Sub-arrays are `long[]` of orderIds; a `LongHashMap<DormantEntry>` index maps each dormant orderId to a pooled `DormantEntry` object carrying pegType, side, dormancyReason, and sub-array slot index — clean separation; requires a small pre-allocated `DormantEntry` pool | Clean separation between the compact ordered array (used for fast iteration) and the rich per-entry metadata (used for O(1) cancel lookup and activation); mirrors the StopList index pattern |
| D-4 | REJECT-mode reference-availability check placement | A: Add `isPriceAvailable(PegType, Side, int instrumentId)` method on `BestPriceCache`; `PreTradeValidator` calls it — `BestPriceCache` owns its own availability semantics | `BestPriceCache` already holds the per-instrument best bid/ask; it is the natural owner of the availability predicate; the validator remains a pure caller with no knowledge of price-cache internals |

---

## 2. Affected Modules

| Module | Change Type | Summary |
|--------|-------------|---------|
| `market-api` | Extension | New `PegType` enum; `MatchingCommand` interface gains `pegType()`, `pegOffset()`, `pegLimitPrice()` accessor methods |
| `market-transport` | Extension | SBE schema extended by 16 bytes; buffer constant updated from 72 to 88 bytes; `SbeCodec` encoder/decoder regenerated |
| `market-session` | Extension | `FIXTranslator` parses tags 1094/211/1096; `PreTradeValidator` gains 8 new validation steps; `BestPriceCache` gains `isPriceAvailable()`; `OrderContext` gains peg echo fields; `ExecutionReportBuilder` echoes peg tags |
| `market-matching` | New + Extension | New classes `DormantPegList`, `DormantEntry`, `DormantEntryPool`; `OrderState` gains 5 peg fields; `InstrumentProcessor` gains peg index arrays and reprice methods; `SnapshotWriter`/`SnapshotLoader` updated |

No changes to `market-sequencer`, `market-rfq`, `market-marketdata`, or `market-audit`. The market data layer sees only `BookChanged` events with updated depths — it has no knowledge of peg metadata.

---

## 3. SBE Wire Format Extension

### 3.1 Updated MatchingCommand Layout (88 bytes total)

The existing 72-byte layout gains a 16-byte peg extension appended after the existing 7-byte alignment pad. The 7-byte pad is replaced by a 3-byte pad to accommodate the new fields cleanly.

| Field | SBE id | Type | Bytes | Notes |
|-------|--------|------|-------|-------|
| commandType | 1 | uint8 | 1 | 1=NewOrder, 2=Cancel, 3=CancelReplace, 4=CancelAll |
| sessionId | 2 | uint16 | 2 | |
| instrumentId | 3 | int32 | 4 | |
| orderId | 4 | int64 | 8 | |
| side | 5 | uint8 | 1 | 0=Buy, 1=Sell |
| orderType | 6 | uint8 | 1 | |
| accountId | 7 | int32 | 4 | |
| firmId | 12 | int32 | 4 | |
| price | 8 | int64 | 8 | |
| stopPrice | 9 | int64 | 8 | |
| quantity | 10 | int64 | 8 | |
| displayQuantity | 13 | int64 | 8 | |
| minQuantity | 11 | int64 | 8 | |
| *(padding)* | — | — | 3 | Alignment to 4-byte boundary for pegType |
| **pegType** | **14** | **uint8** | **1** | **0=NONE, 1=BID_PEG, 2=ASK_PEG, 3=MID_PEG, 4=MARKET_PEG** |
| *(padding)* | — | — | 3 | Alignment to 4-byte boundary for pegOffset |
| **pegOffset** | **15** | **int32** | **4** | **Signed tick offset; 0 = no offset** |
| **pegLimitPrice** | **16** | **int64** | **8** | **Fixed-point × 10⁹ cap; 0 = no cap** |
| **Total** | | | **88** | |

Cancel commands carry `pegType=0, pegOffset=0, pegLimitPrice=0`. A CancelReplace command carries non-zero peg fields only when the replace request explicitly changes those parameters; zero values signal "retain stored value" to the matching layer.

### 3.2 SBE Schema Fragment (new fields only)

```xml
<!-- Add to MatchingCommand message in market-transport/src/main/resources/market-sbe.xml -->
<field name="pegType"        id="14" type="uint8"  offset="67"/>  <!-- replaces part of old 7-byte pad -->
<!-- 3-byte gap at offsets 68-70 -->
<field name="pegOffset"      id="15" type="int32"  offset="71"/>  <!-- after 3-byte pad -->
<field name="pegLimitPrice"  id="16" type="int64"  offset="75"/>
<!-- Total: 83... recalculate: need to recheck alignment precisely below -->
```

> Note: The exact byte-offset alignment must be verified against the full existing field layout when editing the actual XML schema. The constraint is: total = 88 bytes, `pegType` at an offset that preserves 4-byte alignment for `pegOffset` and 8-byte alignment for `pegLimitPrice`. The SBE tool enforces this at code-generation time.

### 3.3 Buffer Constant Update

```java
// market-transport: SbeCodec.java
private static final int COMMAND_BUFFER_SIZE = 88;  // was 72
private final UnsafeBuffer commandBuffer = new UnsafeBuffer(new byte[COMMAND_BUFFER_SIZE]);
```

---

## 4. New Classes

### 4.1 `PegType` enum — `market-api`

**Package:** `com.soliscode.market.api`

```java
public enum PegType {
    NONE(0),
    BID_PEG(1),
    ASK_PEG(2),
    MID_PEG(3),
    MARKET_PEG(4);

    public final byte wireValue;

    PegType(int wireValue) { this.wireValue = (byte) wireValue; }

    public static PegType fromWire(byte b) { ... }  // lookup table, no allocation
    public boolean isNone() { return this == NONE; }
}
```

Lives in `market-api` because both `market-session` (validation) and `market-matching` (repricing) reference it. Enum ordinal is not used as the wire value — `wireValue` is explicit.

### 4.2 `DormantEntry` — `market-matching`

**Package:** `com.soliscode.market.matching`

Lightweight index record for a single dormant peg order. Instances are drawn from `DormantEntryPool`.

```java
public final class DormantEntry {
    public long   orderId;
    public byte   pegType;          // PegType.wireValue
    public byte   side;             // Side.wireValue
    public byte   dormancyReason;   // 0=REFERENCE_UNAVAILABLE, 1=CROSSING_PREVENTION, 2=NON_CONTINUOUS_PHASE
    public int    subArraySlot;     // position of orderId in dormantByType sub-array (for swap-remove)

    public void reset() {
        orderId = 0;  pegType = 0;  side = 0;  dormancyReason = 0;  subArraySlot = -1;
    }
}
```

`DormantEntry` does not copy order fields — all pricing/quantity data remains in `OrderState`. It is an index record only.

#### DormancyReason constants (inner or companion class)

```java
public static final byte REFERENCE_UNAVAILABLE   = 0;
public static final byte CROSSING_PREVENTION     = 1;
public static final byte NON_CONTINUOUS_PHASE    = 2;
```

### 4.3 `DormantEntryPool` — `market-matching`

**Package:** `com.soliscode.market.matching`

Pre-allocated fixed-size pool of `DormantEntry` instances. Follows the same pattern as `OrderStatePool` and `StopEntryPool`.

```java
public final class DormantEntryPool {
    private final DormantEntry[] pool;
    private int  top;

    public DormantEntryPool(int capacity) {
        pool = new DormantEntry[capacity];
        for (int i = 0; i < capacity; i++) pool[i] = new DormantEntry();
        top = capacity;
    }

    /** Returns a reset DormantEntry, or null on exhaustion (caller logs and uses fallback). */
    public DormantEntry claim() {
        if (top == 0) return null;
        DormantEntry e = pool[--top];
        e.reset();
        return e;
    }

    public void release(DormantEntry e) {
        pool[top++] = e;
    }
}
```

Pool capacity is sized identically to `order-state-pool-size` — dormant peg orders are a subset of all open orders, so the pool can never overflow while the order pool has capacity.

### 4.4 `DormantPegList` — `market-matching`

**Package:** `com.soliscode.market.matching`

Owned by `InstrumentProcessor`. Mirrors the `StopList` pattern.

```java
public final class DormantPegList {

    // Sub-arrays keyed by peg type wire value (0=BID_PEG index, 1=ASK_PEG, 2=MID_PEG, 3a=MARKET_PEG_BUY, 3b=MARKET_PEG_SELL)
    // NONE (0) is not stored. Indexes 0-4 map: 0->BID_PEG, 1->ASK_PEG, 2->MID_PEG, 3->MARKET_PEG_BUY, 4->MARKET_PEG_SELL
    private static final int SUB_ARRAY_COUNT = 5;
    private final long[][]  dormantIds;      // [subArrayIndex][slot] = orderId
    private final int[]     sizes;           // current fill level per sub-array

    private final LongHashMap<DormantEntry> index; // orderId -> DormantEntry for O(1) cancel lookup
    private final DormantEntryPool entryPool;

    public DormantPegList(int capacity, DormantEntryPool entryPool) {
        dormantIds = new long[SUB_ARRAY_COUNT][capacity];
        sizes      = new int[SUB_ARRAY_COUNT];
        index      = new LongHashMap<>(capacity * 2);
        this.entryPool = entryPool;
    }

    /** Add a dormant order. Returns false if the entry pool is exhausted (should not occur). */
    public boolean addDormant(long orderId, byte pegType, byte side, byte dormancyReason) { ... }

    /** Remove a dormant order (cancel or activation). Returns the DormantEntry, or null if not found. */
    public DormantEntry remove(long orderId) { ... }

    /** Returns true if orderId is currently dormant. */
    public boolean contains(long orderId) { return index.containsKey(orderId); }

    /**
     * Returns the DormantEntry for an orderId, or null if not dormant.
     * Used by InstrumentProcessor during activation and cancel-on-disconnect.
     */
    public DormantEntry get(long orderId) { return index.get(orderId); }

    /** Number of dormant orders of a given sub-array index. */
    public int sizeOf(int subArrayIndex) { return sizes[subArrayIndex]; }

    /** Access to raw orderId array for iteration (InstrumentProcessor reads directly). */
    public long[] subArray(int subArrayIndex) { return dormantIds[subArrayIndex]; }

    /** Clear all dormant orders (used on HOLD_DORMANT phase entry — orders are NOT cancelled, just re-indexed). */
    public void clear() { ... }
}
```

Sub-array index mapping:

| Sub-array index | Peg type | Side |
|----------------|----------|------|
| 0 | BID_PEG | Buy |
| 1 | ASK_PEG | Sell |
| 2 | MID_PEG | Either |
| 3 | MARKET_PEG | Buy |
| 4 | MARKET_PEG | Sell |

`addDormant` appends to the correct sub-array (O(1)), stores the slot in the `DormantEntry`, and inserts into `index`. `remove` uses `subArraySlot` from the `DormantEntry` for O(1) swap-remove then releases the entry to the pool.

---

## 5. Modified Classes

### 5.1 `MatchingCommand` interface extension — `market-api`

Three new accessor methods are added to the `MatchingCommand` interface in `market-api`:

```java
public interface MatchingCommand {
    // ... existing methods ...
    byte    pegType();         // 0=NONE, 1=BID_PEG, 2=ASK_PEG, 3=MID_PEG, 4=MARKET_PEG
    int     pegOffset();       // signed tick offset; 0 = no offset
    long    pegLimitPrice();   // fixed-point × 10⁹ price cap; 0 = no cap
}
```

`MutableMatchingCommand` (in `market-matching`) gains three corresponding mutable fields with setters. The SBE-based implementation in `market-transport` reads from the extended buffer layout.

### 5.2 `OrderState` extension — `market-matching`

Five fields are added inline to `OrderState`. No separate pool is needed.

```java
public final class OrderState {
    // Existing fields (unchanged)
    public byte   status;
    public long   leavesQty;
    public long   cumQty;
    public int    sessionId;
    public byte   side;
    public byte   orderType;
    public int    firmId;
    public int    accountId;
    // Iceberg fields (Feature 023)
    public long   displayQty;
    public long   hiddenQty;
    // MinQty (Feature 024)
    public long   minQty;

    // --- Peg fields (Feature 025) ---
    public byte    pegType;          // PegType.wireValue; 0=NONE for non-peg orders
    public int     pegOffset;        // signed tick offset; 0 = no offset
    public long    pegLimitPrice;    // price cap fixed-point × 10⁹; 0 = no cap
    public boolean isDormant;        // true when in DormantPegList rather than order book
    public int     pegIndexSlot;     // position in pegIndex sub-array; -1 when not indexed

    public void resetPegFields() {
        pegType = 0;  pegOffset = 0;  pegLimitPrice = 0;
        isDormant = false;  pegIndexSlot = -1;
    }
}
```

Non-peg orders carry `pegType=0` (NONE), `pegOffset=0`, `pegLimitPrice=0`, `isDormant=false`, `pegIndexSlot=-1`.

Estimated additional heap footprint per `OrderState`: 1 (pegType) + 4 (pegOffset) + 8 (pegLimitPrice) + 1 (isDormant) + 4 (pegIndexSlot) = 18 bytes + alignment padding ≈ 24 bytes. Updated pool sizing formula: `order-state-pool-size × ~144 bytes`.

### 5.3 `InstrumentProcessor` extension — `market-matching`

#### New fields

```java
// Per-type peg index arrays: resting (non-dormant) peg orders in the order book
// Sub-array index matches DormantPegList: 0=BID_PEG, 1=ASK_PEG, 2=MID_PEG, 3=MARKET_PEG_BUY, 4=MARKET_PEG_SELL
private static final int PEG_INDEX_COUNT = 5;
private final long[][] pegIndex;      // [subIndex][slot] = orderId; pre-allocated to order-pool-size
private final int[]    pegIndexSizes; // current size per sub-array

// Dormant order tracking
private final DormantPegList dormantPegList;
private final DormantEntryPool dormantEntryPool;

// Configuration (injected at construction)
private final PegConfig pegConfig;    // enabled, enabledTypes, offsetMode, unavailableRefAction, nonContPhaseAction, cascadeDepthLimit
```

#### Peg index sub-array constants

```java
static final int PEG_IDX_BID        = 0;
static final int PEG_IDX_ASK        = 1;
static final int PEG_IDX_MID        = 2;
static final int PEG_IDX_MARKET_BUY = 3;
static final int PEG_IDX_MARKET_SEL = 4;
```

#### New private methods

| Method | Trigger | Description |
|--------|---------|-------------|
| `runRepricePasses(long preBid, long preAsk, long postBid, long postAsk, int depth)` | After every book-changing operation | Detects changed sides; dispatches to per-type pass methods; manages cascade loop up to `cascadeDepthLimit` |
| `runBidPegPass(long bestBid, long bestAsk)` | When best bid changed | Iterates `pegIndex[PEG_IDX_BID]`; reprices or moves to dormant |
| `runAskPegPass(long bestBid, long bestAsk)` | When best ask changed | Iterates `pegIndex[PEG_IDX_ASK]`; reprices or moves to dormant |
| `runMidPegPass(long bestBid, long bestAsk)` | When best bid or ask changed | Iterates `pegIndex[PEG_IDX_MID]`; reprices or moves to dormant |
| `runMarketPegPass(long bestBid, long bestAsk)` | When best bid or ask changed | Iterates buy and sell MARKET_PEG indexes; applies crossing prevention; reprices or moves to dormant |
| `runDormantActivation(long bestBid, long bestAsk)` | After every reprice pass iteration | Calls `dormantPegList.checkActivations(bestBid, bestAsk)` which calls back into `InstrumentProcessor.activateFromDormant()` |
| `repriceOrDormant(long orderId, OrderState state, long bestBid, long bestAsk)` | Per-order step in any pass | Computes effective price; repositions in book or moves to dormant |
| `computeEffectivePrice(OrderState state, long bestBid, long bestAsk)` | Per-order, no allocation | Returns new effective price or `PRICE_ABSENT` sentinel (-1L) |
| `computeMidpoint(long bestBid, long bestAsk, byte side, long tickSize)` | Inside `computeEffectivePrice` | Integer arithmetic; no allocation |
| `moveBookToDormant(long orderId, OrderState state, byte dormancyReason)` | When reference lost or crossing | Removes from book, adds to `DormantPegList`, clears `pegIndexSlot` |
| `activateFromDormant(long orderId, DormantEntry entry, long effectivePrice)` | On dormant activation | Inserts into book at tail with new timestamp, appends to `pegIndex`, clears `DormantEntry` |
| `pegIndexAppend(int subIdx, long orderId, OrderState state)` | On order enter / activate | Appends orderId to the sub-array; sets `state.pegIndexSlot` |
| `pegIndexSwapRemove(int subIdx, OrderState state)` | On reprice/dormant/cancel | Swap-removes using `state.pegIndexSlot`; updates displaced entry's `pegIndexSlot` |
| `resolveSubArrayIndex(byte pegType, byte side)` | Utility | Maps peg type + side to `PEG_IDX_*` constant |
| `applyPhaseToDormant(TradingState newPhase)` | On phase transition | If `HOLD_DORMANT` mode: moves all resting peg orders to dormant with reason `NON_CONTINUOUS_PHASE`; if returning to `CONTINUOUS`: calls `runDormantActivation()` |

#### Integration point in `processCommand()`

```
// Pseudocode addition to InstrumentProcessor.processCommand():
long preBestBid = book.bestBid();
long preBestAsk = book.bestAsk();

applyCommand(cmd);   // existing dispatch (new order / cancel / cancel-replace / cancel-all)

long postBestBid = book.bestBid();
long postBestAsk = book.bestAsk();

boolean bidChanged = (preBestBid != postBestBid);
boolean askChanged = (preBestAsk != postBestAsk);

if (bidChanged || askChanged) {
    runRepricePasses(preBestBid, preBestAsk, postBestBid, postBestAsk, /*cascadeDepth=*/0);
}

emitBookChangedAndPriceReference();  // final state after all repricing
```

### 5.4 `FIXTranslator` extension — `market-session`

#### QuickFIX/J session configuration

The following property must be set in the QuickFIX/J session settings file to allow parsing of non-dictionary FIX 5.0 tags backported to FIX 4.4 sessions:

```ini
[SESSION]
checkUserDefinedFields=N
```

This prevents QFJ from rejecting tags 1094 and 1096 (which are not in the FIX 4.4 DataDictionary) with a `BusinessMessageReject`. Tag 211 (`PegOffsetValue`) is a standard FIX 4.4 field and does not require this setting.

#### Peg field extraction

`FIXTranslator.translateNewOrder()` and `translateCancelReplace()` gain:

```java
// Step: extract peg fields (after side is known)
byte pegType = PegType.NONE.wireValue;
int  pegOffset = 0;
long pegLimitPrice = 0L;

if (message.isSetField(1094)) {
    int fixPegPriceType = Integer.parseInt(message.getString(1094));
    pegType = mapPegPriceType(fixPegPriceType, side);  // may throw OrdRejReason=11
}
if (message.isSetField(211)) {
    pegOffset = (int) Math.round(Double.parseDouble(message.getString(211)));
}
if (message.isSetField(1096)) {
    pegLimitPrice = parsePriceToFixedPoint(message.getString(1096));
}

cmd.setPegType(pegType);
cmd.setPegOffset(pegOffset);
cmd.setPegLimitPrice(pegLimitPrice);
```

Mapping `PegPriceType` → internal peg type:

```java
private byte mapPegPriceType(int fixValue, byte side) {
    return switch (fixValue) {
        case 5 -> (side == Side.BUY.wireValue) ? PegType.BID_PEG.wireValue : PegType.ASK_PEG.wireValue;
        case 2 -> PegType.MID_PEG.wireValue;
        case 4 -> PegType.MARKET_PEG.wireValue;
        default -> throw new PegValidationException(OrdRejReason.EXCHANGE_CLOSED, "Unsupported PegPriceType value");
    };
}
```

#### OrderContext peg echo fields

`OrderContext` gains three fields used by `ExecutionReportBuilder` to echo peg parameters:

```java
public record OrderContext(
    // ... existing fields ...
    byte  pegType,         // 0=NONE
    int   pegOffset,       // 0 if absent
    long  pegLimitPrice    // 0 if absent
) {}
```

`FIXTranslator` populates these when creating the `OrderContext` for new peg orders.

#### ExecutionReport echoing

`ExecutionReportBuilder.build()` adds after existing field population:

```java
OrderContext ctx = orderContextStore.get(orderId);
if (ctx.pegType() != PegType.NONE.wireValue) {
    report.setString(1094, String.valueOf(toFixPegPriceType(ctx.pegType(), ctx.side())));
    if (ctx.pegOffset() != 0) {
        report.setString(211, String.valueOf(ctx.pegOffset()));
    }
    if (ctx.pegLimitPrice() != 0L) {
        report.setString(1096, formatFixedPointPrice(ctx.pegLimitPrice()));
    }
}
```

### 5.5 `PreTradeValidator` extension — `market-session`

Eight new validation steps are inserted into the existing 29-rule validation sequence. Validation is performed in the listed order; the first failure produces a `BusinessReject` or `ExecutionReport(Rejected)` and no further steps execute.

| Step | When | Check | Rejection |
|------|------|-------|-----------|
| **1a** | After step 1 (kill switch) | If `market.matching.peg.enabled=false` and `pegType != NONE` | `OrdRejReason=11, Text="Peg orders not enabled"` |
| **5a** | After step 5 (TimeInForce) | If `pegType != NONE` and TIF is IOC or FOK | `OrdRejReason=0, Text="Peg orders do not support IOC or FOK"` |
| **6a** | After step 6 (order type) | If `pegType != NONE` and order type is Market, Stop, or Stop-Limit | `OrdRejReason=11, Text="Peg not supported for this order type"` |
| **8a** | After step 8 (instrument config) | If `pegType != NONE` and peg type not in enabled-types set | `OrdRejReason=11, Text="Peg type not supported on this instrument"` |
| **9a** | After step 9 (market phase) | If `non-continuous-phase-action=REJECT` and instrument is in a non-continuous phase and `pegType != NONE` | `OrdRejReason=2, Text="Peg orders not permitted in current market phase"` |
| **9b** | After step 9a | If `unavailable-reference-action=REJECT` and `!bestPriceCache.isPriceAvailable(pegType, side, instrumentId)` | `OrdRejReason=2, Text="Reference price unavailable for peg order"` |
| **10a** | After step 10 (price validation) | If `pegType != NONE`: check offset mode (see table below) | See rejection codes below |
| **11a** | After step 11 (price band) | If `pegType != NONE` and `pegLimitPrice != 0`: validate cap for tick-size conformance, absolute price bounds, price band | `OrdRejReason=0` (tick), `OrdRejReason=2` (bounds), `OrdRejReason=3` (band) |
| **14a** | Cancel/replace only; after step 14 (tick-size on new price) | Validate new peg type, offset, cap under same rules as new order | Same rejection codes as above |

Step 10a offset-mode rejection table:

| Offset mode | Condition | Rejection |
|-------------|-----------|-----------|
| `NO_OFFSET` | `pegOffset != 0` | `OrdRejReason=11, Text="Peg offset not permitted in NO_OFFSET mode"` |
| `POSITIVE_ONLY` | `pegOffset < 0` | `OrdRejReason=11, Text="Negative peg offset not permitted in POSITIVE_ONLY mode"` |
| Any mode | `pegOffset % tickSize != 0` (offset is not a whole tick) | `OrdRejReason=0, Text="Peg offset must be a whole number of ticks"` |

### 5.6 `BestPriceCache` extension — `market-session`

One new method:

```java
/**
 * Returns true if the reference price required by the given peg type is currently
 * available in this cache.
 *
 * For BID_PEG: best bid must be > 0.
 * For ASK_PEG: best ask must be > 0.
 * For MID_PEG: both best bid and best ask must be > 0.
 * For MARKET_PEG (buy): best ask must be > 0.
 * For MARKET_PEG (sell): best bid must be > 0.
 *
 * This is a best-effort check. The matching layer may have a more current book state.
 */
public boolean isPriceAvailable(byte pegType, byte side, int instrumentId) {
    BestPrices prices = index.get(instrumentId);
    if (prices == null) return false;
    return switch (PegType.fromWire(pegType)) {
        case BID_PEG     -> prices.bestBid > 0;
        case ASK_PEG     -> prices.bestAsk > 0;
        case MID_PEG     -> prices.bestBid > 0 && prices.bestAsk > 0;
        case MARKET_PEG  -> (side == Side.BUY.wireValue) ? prices.bestAsk > 0 : prices.bestBid > 0;
        default          -> false;
    };
}
```

### 5.7 `SnapshotWriter` and `SnapshotLoader` — `market-matching`

`SnapshotWriter.writeOrderState()` serialises the five new `OrderState` peg fields alongside existing fields.

`SnapshotLoader.readOrderState()` deserialises them. Dormant orders whose `isDormant=true` are re-inserted into `DormantPegList` during snapshot load (the loader calls `dormantPegList.addDormant()` instead of inserting into the order book).

After full snapshot + log replay, `InstrumentProcessor.runRecoveryRepricePasses()` is called once to ensure all peg orders' effective prices match the current recovered book state. Any order whose stored `currentPrice` (tracked separately from `OrderEntry.price` via `OrderState`) differs from the computed effective price is silently repositioned with a new timestamp; no execution reports are generated.

---

## 6. Effective Price Computation

All computation occurs on the matching thread inside `InstrumentProcessor.computeEffectivePrice()`. No heap allocation.

```
PRICE_ABSENT = -1L  // sentinel

computeEffectivePrice(OrderState state, long bestBid, long bestAsk, long tickSize):
    referencePrice = getReferencePrice(state.pegType, state.side, bestBid, bestAsk, tickSize)
    if referencePrice == PRICE_ABSENT: return PRICE_ABSENT

    rawPrice = referencePrice + ((long) state.pegOffset * tickSize)

    if rawPrice <= 0: return PRICE_ABSENT  // extreme negative offset guard

    if state.pegLimitPrice != 0:
        if state.side == Side.BUY.wireValue:
            rawPrice = Math.min(rawPrice, state.pegLimitPrice)   // cap is ceiling for buys
        else:
            rawPrice = Math.max(rawPrice, state.pegLimitPrice)   // cap is floor for sells

    return rawPrice
```

Reference price per type:

| Peg type | Side | Reference | ABSENT condition |
|----------|------|-----------|-----------------|
| BID_PEG | Buy | `bestBid` (book's best bid excluding self when sole bid) | `bestBid == 0` |
| ASK_PEG | Sell | `bestAsk` | `bestAsk == 0` |
| MID_PEG | Buy | `floor((bestBid + bestAsk) / 2 / tickSize) * tickSize` | `bestBid == 0 or bestAsk == 0` |
| MID_PEG | Sell | `ceil((bestBid + bestAsk) / 2 / tickSize) * tickSize` | `bestBid == 0 or bestAsk == 0` |
| MARKET_PEG | Buy | `bestAsk` + crossing check | `bestAsk == 0` or crossing prevention fires |
| MARKET_PEG | Sell | `bestBid` + crossing check | `bestBid == 0` or crossing prevention fires |

Midpoint integer arithmetic (all in fixed-point units, no division by floating-point):

```java
// Buy midpoint: floor
long sum  = bestBid + bestAsk;
long mid  = (sum / 2 / tickSize) * tickSize;   // integer floor

// Sell midpoint: ceiling
long midCeil = ((sum + 2 * tickSize - 1) / 2 / tickSize) * tickSize;
```

Market peg crossing prevention:

```java
// Buy MARKET_PEG: dormant if effective price >= bestAsk
if (side == BUY && rawPrice >= bestAsk) return PRICE_ABSENT;
// Sell MARKET_PEG: dormant if effective price <= bestBid
if (side == SELL && rawPrice <= bestBid) return PRICE_ABSENT;
```

---

## 7. Reprice Cascade Algorithm

```
runRepricePasses(preBid, preAsk, postBid, postAsk, cascadeDepth):
    if cascadeDepth >= pegConfig.cascadeDepthLimit:
        log.warn("Peg cascade depth limit {} reached; {} orders deferred",
                 pegConfig.cascadeDepthLimit, countRemainingPegOrders())
        return

    bestBid = postBid;  bestAsk = postAsk
    bidChanged = (preBid != bestBid);  askChanged = (preAsk != bestAsk)

    if bidChanged:
        runBidPegPass(bestBid, bestAsk)
        runMidPegPass(bestBid, bestAsk)   // first time via bid change
        runMarketPegSellPass(bestBid, bestAsk)

    if askChanged:
        runAskPegPass(bestBid, bestAsk)
        if !bidChanged: runMidPegPass(bestBid, bestAsk)  // avoid double-run
        runMarketPegBuyPass(bestBid, bestAsk)

    runDormantActivation(bestBid, bestAsk)

    // Cascade check: did our repricing change the best bid/ask again?
    newBid = book.bestBid();  newAsk = book.bestAsk()
    if (newBid != bestBid || newAsk != bestAsk):
        runRepricePasses(bestBid, bestAsk, newBid, newAsk, cascadeDepth + 1)
```

Per-order reprice step (shared by all pass methods):

```
repriceOrDormant(orderId, state, bestBid, bestAsk):
    newPrice = computeEffectivePrice(state, bestBid, bestAsk, tickSize)

    if newPrice == PRICE_ABSENT:
        moveBookToDormant(orderId, state, REFERENCE_UNAVAILABLE)
        return

    if newPrice == currentBookPrice(orderId):
        return   // no change; no re-queuing (Rule PEG-9)

    // Reposition: remove from current level, re-insert at tail of new level
    entry = orderBook.remove(orderId)
    entry.price = newPrice
    entry.entryNanos = monotonicClock.nextNanos()
    orderBook.insert(entry)                // tail of new price level (time priority)
    // pegIndex slot is unchanged — order remains in the same peg index sub-array
```

Dormant activation:

```
runDormantActivation(bestBid, bestAsk):
    for subIdx in [PEG_IDX_BID, PEG_IDX_ASK, PEG_IDX_MID, PEG_IDX_MARKET_BUY, PEG_IDX_MARKET_SEL]:
        long[] ids = dormantPegList.subArray(subIdx)
        int size   = dormantPegList.sizeOf(subIdx)
        int i = 0
        while i < size:
            orderId = ids[i]
            state   = orderManager.get(orderId)
            newPrice = computeEffectivePrice(state, bestBid, bestAsk, tickSize)
            if newPrice != PRICE_ABSENT:
                activateFromDormant(orderId, state, newPrice)
                // after swap-remove, ids[i] now holds the previously-last element
                size = dormantPegList.sizeOf(subIdx)
                // do NOT increment i — re-check the element now at position i
            else:
                i++
```

---

## 8. Data Flows

### 8.1 New Peg Order Submission

```mermaid
sequenceDiagram
    participant C as FIX Client
    participant SL as market-session (FIXTranslator + PreTradeValidator)
    participant Q as Inbound Queue (MpscArrayQueue)
    participant IP as InstrumentProcessor
    participant OM as OrderManager
    participant OB as OrderBook
    participant DPL as DormantPegList

    C->>SL: NewOrderSingle (MsgType=D) with PegPriceType=5
    SL->>SL: FIXTranslator — parse tags 1094/211/1096, mapPegPriceType(), build MatchingCommand (88 bytes)
    SL->>SL: PreTradeValidator — steps 1a,5a,6a,8a,9a,9b,10a,11a
    SL->>Q: transport.send(MatchingCommand)
    SL->>C: (no response yet)

    Q->>IP: MatchingCommand dequeued
    IP->>OM: createOrder() — claim OrderState from pool, set peg fields
    IP->>IP: preBestBid/Ask = book.bestBid/Ask()
    IP->>IP: computeEffectivePrice(state, bestBid, bestAsk, tickSize)
    alt Reference available and no crossing violation
        IP->>OB: insert(orderEntry at effectivePrice — tail of level)
        IP->>IP: pegIndexAppend(subIdx, orderId, state)
        IP->>IP: runRepricePasses() — cascade check
        IP->>SL: MatchingEvent(ExecType=NEW)
    else Reference unavailable or crossing prevention
        IP->>DPL: addDormant(orderId, pegType, side, REFERENCE_UNAVAILABLE)
        IP->>SL: MatchingEvent(ExecType=NEW)  // dormant is sub-state of New
    end
    SL->>C: ExecutionReport (ExecType=0/New, echoes tags 1094/211/1096)
```

### 8.2 Reprice on Book-Changing Operation

```mermaid
sequenceDiagram
    participant IP as InstrumentProcessor
    participant OB as OrderBook
    participant DPL as DormantPegList
    participant SL as market-session (outbound SPSC)

    IP->>IP: preBestBid = book.bestBid(), preBestAsk = book.bestAsk()
    IP->>OB: apply command (new order / fill / cancel / cancel-replace)
    IP->>IP: postBestBid = book.bestBid(), postBestAsk = book.bestAsk()
    alt Best bid or ask changed
        loop cascade until stable or depth limit
            IP->>IP: runBidPegPass() — iterate pegIndex[BID], repriceOrDormant each
            IP->>IP: runMidPegPass() — iterate pegIndex[MID], repriceOrDormant each
            IP->>IP: runAskPegPass() — iterate pegIndex[ASK], repriceOrDormant each
            IP->>IP: runMarketPegBuyPass() — iterate pegIndex[MARKET_BUY], crossing check
            IP->>IP: runMarketPegSellPass() — iterate pegIndex[MARKET_SEL], crossing check
            IP->>IP: runDormantActivation() — iterate DPL sub-arrays, activate eligible
            IP->>IP: check bestBid/Ask again — loop if changed and depth < limit
        end
    end
    IP->>SL: emit BookChanged (final state after all repricing)
    IP->>SL: emit PriceReference (if best bid or ask changed)
```

### 8.3 Dormant Order Activation

```mermaid
sequenceDiagram
    participant IP as InstrumentProcessor
    participant DPL as DormantPegList
    participant OB as OrderBook

    IP->>IP: runDormantActivation(bestBid, bestAsk)
    loop Each dormant sub-array [BID, ASK, MID, MARKET_BUY, MARKET_SEL]
        loop Each dormant orderId
            IP->>IP: computeEffectivePrice(state, bestBid, bestAsk)
            alt Effective price available and no crossing violation
                IP->>DPL: remove(orderId) — swap-remove from sub-array, release DormantEntry to pool
                IP->>IP: orderState.isDormant = false
                IP->>OB: insert(orderEntry at effectivePrice — tail of level, new timestamp)
                IP->>IP: pegIndexAppend(subIdx, orderId, state)
                Note over IP: silent activation — no MatchingEvent sent to session layer
            else Still dormant
                Note over DPL: orderId remains in sub-array
            end
        end
    end
```

### 8.4 Cancel of Dormant Peg Order

```mermaid
sequenceDiagram
    participant C as FIX Client
    participant SL as market-session
    participant IP as InstrumentProcessor
    participant DPL as DormantPegList
    participant OM as OrderManager

    C->>SL: OrderCancelRequest (MsgType=F)
    SL->>IP: MatchingCommand(Cancel, orderId)
    IP->>OM: get(orderId) — OrderState.isDormant == true
    IP->>DPL: remove(orderId) — releases DormantEntry
    IP->>OM: markCancelled(orderId)
    IP->>SL: MatchingEvent(ExecType=CANCELLED, leavesQty=0)
    SL->>C: ExecutionReport (ExecType=4/Cancelled)
```

### 8.5 Phase Transition to Non-Continuous (HOLD_DORMANT mode)

```mermaid
sequenceDiagram
    participant Admin as Admin/Scheduler
    participant IP as InstrumentProcessor
    participant OB as OrderBook
    participant DPL as DormantPegList

    Admin->>IP: StateTransition command (e.g. CONTINUOUS -> PRE_CLOSE)
    IP->>IP: applyPhaseToDormant(newPhase)
    loop Each resting peg order (via pegIndex sub-arrays)
        IP->>OB: remove(orderId)   // no execution report
        IP->>DPL: addDormant(orderId, pegType, side, NON_CONTINUOUS_PHASE)
        IP->>IP: pegIndexSwapRemove(subIdx, state), state.isDormant = true
    end
    IP->>IP: clear all pegIndex sub-array sizes to 0
    Note over IP: No reprice passes run during non-continuous phase

    Admin->>IP: StateTransition command (e.g. -> CONTINUOUS)
    IP->>IP: runDormantActivation(bestBid, bestAsk)
    Note over IP: Orders with valid reference activate silently
    Note over IP: Orders still without reference remain dormant with REFERENCE_UNAVAILABLE reason
```

---

## 9. Configuration

### 9.1 YAML Schema

```yaml
market:
  matching:
    peg:
      enabled: false                          # master toggle
      enabled-types: BID_PEG,ASK_PEG,MID_PEG,MARKET_PEG
      offset-mode: NO_OFFSET                  # NO_OFFSET | POSITIVE_ONLY | ANY_OFFSET
      unavailable-reference-action: ACCEPT_AND_HOLD   # ACCEPT_AND_HOLD | REJECT
      non-continuous-phase-action: HOLD_DORMANT        # HOLD_DORMANT | REJECT
      reprice-cascade-depth-limit: 8
  instruments:
    - symbol: AAPL
      peg:
        enabled-types: BID_PEG,ASK_PEG        # per-instrument override; falls back to global
```

### 9.2 `PegConfig` POJO — `market-matching`

```java
public final class PegConfig {
    public final boolean      enabled;
    public final Set<Byte>    enabledTypes;       // Set of PegType.wireValue bytes
    public final OffsetMode   offsetMode;         // NO_OFFSET | POSITIVE_ONLY | ANY_OFFSET
    public final UnavailableRefAction unavailableRefAction;  // ACCEPT_AND_HOLD | REJECT
    public final NonContPhaseAction   nonContPhaseAction;    // HOLD_DORMANT | REJECT
    public final int          cascadeDepthLimit;
}
```

### 9.3 Valid Configuration Enum Values (addition to framework-patterns.md §8)

| Config key | Valid values |
|------------|-------------|
| `market.matching.peg.enabled` | `true`, `false` |
| `market.matching.peg.offset-mode` | `NO_OFFSET`, `POSITIVE_ONLY`, `ANY_OFFSET` |
| `market.matching.peg.unavailable-reference-action` | `ACCEPT_AND_HOLD`, `REJECT` |
| `market.matching.peg.non-continuous-phase-action` | `HOLD_DORMANT`, `REJECT` |
| `market.matching.peg.reprice-cascade-depth-limit` | Positive integer; default 8 |
| `market.instruments[*].peg.enabled-types` | Comma-separated subset of `BID_PEG,ASK_PEG,MID_PEG,MARKET_PEG` |

### 9.4 `MarketConfigValidator` additions

```java
// Peg validation (add to MarketConfigValidator.validate()):
if (pegConfig.enabled && pegConfig.enabledTypes.isEmpty()) {
    errors.add("market.matching.peg.enabled-types must contain at least one type when peg is enabled");
}
if (pegConfig.cascadeDepthLimit < 1 || pegConfig.cascadeDepthLimit > 64) {
    errors.add("market.matching.peg.reprice-cascade-depth-limit must be in range [1, 64]");
}
```

The peg tick is always the instrument's `tick` (`MatchingPolicyResolver` reads `InstrumentConfig.tickUnits()`). `market.matching.peg.default-tick-size` is retired (ADR 046, T-0290): `MarketConfigValidator` refuses it at start-up.

### 9.5 `InstrumentRegistry` extension — `market-session`

`InstrumentRegistry` gains a per-instrument `enabledPegTypes` set (defaulting to the global value). `PreTradeValidator` step 8a reads this set via `InstrumentRegistry.getEnabledPegTypes(instrumentId)`.

---

## 10. Error Handling

| Condition | Detection Point | Behavior | Rationale |
|-----------|----------------|----------|-----------|
| Master peg toggle off and peg order received | `PreTradeValidator` step 1a | Reject: `OrdRejReason=11, Text="Peg orders not enabled"` | Session-layer gate prevents peg commands from reaching the matching layer when the feature is disabled |
| Unsupported `PegPriceType` value in FIX message | `FIXTranslator.mapPegPriceType()` | Reject: `OrdRejReason=11, Text="Unsupported PegPriceType value"` | Fail fast before any queue dispatch |
| IOC or FOK TimeInForce on peg order | `PreTradeValidator` step 5a | Reject: `OrdRejReason=0, Text="Peg orders do not support IOC or FOK"` | Incompatible lifetimes; resting intent required |
| Incompatible order type (Market, Stop, Stop-Limit) | `PreTradeValidator` step 6a | Reject: `OrdRejReason=11, Text="Peg not supported for this order type"` | Peg requires a resting limit position |
| Peg type not in enabled set | `PreTradeValidator` step 8a | Reject: `OrdRejReason=11, Text="Peg type not supported on this instrument"` | Per-venue/per-instrument deployment control |
| Non-continuous phase + REJECT mode | `PreTradeValidator` step 9a | Reject: `OrdRejReason=2, Text="Peg orders not permitted in current market phase"` | Venue policy enforcement |
| Reference unavailable + REJECT mode | `PreTradeValidator` step 9b | Reject: `OrdRejReason=2, Text="Reference price unavailable for peg order"` | Best-effort check; matching layer uses ACCEPT_AND_HOLD as safe fallback even in REJECT mode |
| Non-zero offset in NO_OFFSET mode | `PreTradeValidator` step 10a | Reject: `OrdRejReason=11, Text="Peg offset not permitted in NO_OFFSET mode"` | Venue policy enforcement |
| Negative offset in POSITIVE_ONLY mode | `PreTradeValidator` step 10a | Reject: `OrdRejReason=11, Text="Negative peg offset not permitted in POSITIVE_ONLY mode"` | Venue policy enforcement |
| Offset not a whole tick | `PreTradeValidator` step 10a | Reject: `OrdRejReason=0, Text="Peg offset must be a whole number of ticks"` | Fractional-tick offsets would produce invalid prices |
| Price cap outside price band | `PreTradeValidator` step 11a | Reject: `OrdRejReason=3` | Cap is a price and subject to the same band validation as a regular limit price |
| Extreme negative offset produces non-positive effective price | `InstrumentProcessor.computeEffectivePrice()` | Move order to dormant; log WARN | Prevents insertion of invalid price; operator must correct the offset |
| Cascade depth limit reached | `InstrumentProcessor.runRepricePasses()` | Leave remaining peg orders at current price; log WARN (instrument ID, depth, deferred count) | Deferred orders reprice on the next book-changing event; hard bound prevents infinite loops |
| Reference lost during cascade (reference price disappears) | `InstrumentProcessor.repriceOrDormant()` | Move order from book to dormant with `REFERENCE_UNAVAILABLE` | Reference may return; order is not cancelled |
| Market peg crosses opposite best during reprice | `InstrumentProcessor.runMarketPegPass()` | Move order from book to dormant with `CROSSING_PREVENTION` | Order is not cancelled; activates when spread widens |
| `DormantEntryPool` exhaustion | `DormantPegList.addDormant()` | Log ERROR; leave order in book at current price (as a degenerate limit order); no fill or cancel | Cannot occur while `OrderStatePool` has capacity (pool sizes match). Logged as a programming error. |
| Pool exhaustion on new peg order | `OrderManager.createOrder()` | Reject: `ExecType=Rejected, OrdRejReason=0, Text="Order pool exhausted"` | Consistent with base CLOB pool-exhaustion policy (Feature 001) |
| Cancel/replace on dormant peg — new peg type not in enabled set | `PreTradeValidator` step 14a | `OrderCancelReject, CxlRejReason=0` | Same validation applies to replace as to submission |
| Recovery: stored effective price inconsistent with recovered book | `InstrumentProcessor.runRecoveryRepricePasses()` | Silent reposition to computed effective price; new timestamp; no execution report | Recovery is deterministic; the repriced position is authoritative |

---

## 11. Concurrency Notes

All peg state is owned exclusively by `InstrumentProcessor`'s matching thread:

- `pegIndex` arrays and their size counters are read and written only on the matching thread.
- `DormantPegList` internal arrays and the `LongHashMap<DormantEntry>` index are read and written only on the matching thread.
- `DormantEntryPool` is read and written only on the matching thread.
- `OrderState` peg fields (`pegType`, `pegOffset`, `pegLimitPrice`, `isDormant`, `pegIndexSlot`) are read and written only on the matching thread.
- `PegConfig` is read-only after construction (set at startup, never mutated during trading).
- `BestPriceCache.isPriceAvailable()` is called on the session thread during pre-trade validation. `BestPriceCache` is session-local (one per session handler thread) and never shared across threads. No locking is needed.

No new cross-thread shared mutable state is introduced by this feature. The session-layer peg validation reads from `BestPriceCache` (session-local) and `SessionTradingStateCache` (existing `ConcurrentHashMap`, unchanged). Both are already accessed without locking from the session thread.

---

## 12. Persistence and Recovery

### 12.1 Snapshot serialisation additions

`SnapshotWriter` writes the following additional fields per `OrderState` entry:

| Field | Type | Notes |
|-------|------|-------|
| `pegType` | byte | |
| `pegOffset` | int | |
| `pegLimitPrice` | long | |
| `isDormant` | boolean (1 byte) | |

No separate `DormantEntry` serialisation is needed. The `DormantPegList` is reconstructed from `isDormant` flags during snapshot load: if `isDormant=true`, `SnapshotLoader` calls `dormantPegList.addDormant()` instead of inserting the order into the book.

### 12.2 Recovery reprice pass

After all snapshot + command-log replay is complete, `InstrumentProcessor` calls `runRecoveryRepricePasses()`:

1. For each resting peg order (iterate all `pegIndex` sub-arrays): compute the effective price under the current recovered book state.
2. If the effective price differs from the order's current position in the book, reposition silently (new timestamp, tail of new level). No execution reports.
3. For each dormant order: call `runDormantActivation()` — dormant orders whose reference is now available activate silently.

This ensures the book is in a consistent state regardless of what price movements occurred during the outage.

### 12.3 Command-log replay correctness

Peg orders are repriced by the matching layer as a side effect of applying each replayed command. The reprice passes run after each replayed command exactly as they would during live processing. The only difference from live processing is that execution reports are not emitted during replay (the event log is the authoritative record of what was emitted before the crash).

---

## 13. Package Structure Additions

### 13.1 `market-matching` additions

```
com.soliscode.market.matching/
    DormantEntry.java           -- Lightweight index record for one dormant peg order
    DormantEntryPool.java       -- Pre-allocated pool of DormantEntry instances
    DormantPegList.java         -- Per-instrument dormant peg order store (mirrors StopList pattern)
    PegConfig.java              -- Immutable configuration record for peg feature
    OffsetMode.java             -- Enum: NO_OFFSET | POSITIVE_ONLY | ANY_OFFSET
    UnavailableRefAction.java   -- Enum: ACCEPT_AND_HOLD | REJECT
    NonContPhaseAction.java     -- Enum: HOLD_DORMANT | REJECT
```

`InstrumentProcessor.java` gains reprice methods as private inline methods (no new file).

### 13.2 `market-api` additions

```
com.soliscode.market.api/
    PegType.java                -- Enum: NONE | BID_PEG | ASK_PEG | MID_PEG | MARKET_PEG
```

The `MatchingCommand` interface in `market-api` gains three default-throw accessor methods that SBE and POJO implementations override.

---

## 14. Acceptance Criteria Mapping

All 52 AC-PEG-* IDs from requirements.md are mapped to implementing components and test types.

| AC ID | Criterion Summary | Implementing Component | Test Type |
|-------|-------------------|----------------------|-----------|
| AC-PEG-01 | Buy primary peg rests at current best bid | `InstrumentProcessor.computeEffectivePrice()` + `book.insert()` | Unit |
| AC-PEG-02 | Sell primary peg rests at current best ask | Same | Unit |
| AC-PEG-03 | Best bid change reprices buy primary peg; new timestamp; tail of new level | `runBidPegPass()` + `repriceOrDormant()` | Unit |
| AC-PEG-04 | Two successive best bid changes; final price reflects last move | `runRepricePasses()` cascade | Unit |
| AC-PEG-05 | Buy midpoint peg: even spread; effective price = exact midpoint | `computeMidpoint()` | Unit |
| AC-PEG-06 | Buy midpoint peg: odd spread; rounds down | `computeMidpoint()` floor branch | Unit |
| AC-PEG-07 | Sell midpoint peg: odd spread; rounds up | `computeMidpoint()` ceiling branch | Unit |
| AC-PEG-08 | Buy market peg, offset=0; dormant (crossing at = best ask) | `computeEffectivePrice()` MARKET_PEG crossing check | Unit |
| AC-PEG-09 | Buy market peg, offset=-1 tick; active at bestAsk-1 | Same; crossing check passes | Unit |
| AC-PEG-10 | Sell market peg, offset=0; dormant | Same | Unit |
| AC-PEG-11 | Buy primary peg, offset=+2 ticks, ANY_OFFSET; effectivePrice=ref+2t | `computeEffectivePrice()` offset branch | Unit |
| AC-PEG-12 | NO_OFFSET mode, non-zero offset; rejected at session layer | `PreTradeValidator` step 10a | Unit |
| AC-PEG-13 | POSITIVE_ONLY mode, negative offset; rejected at session layer | `PreTradeValidator` step 10a | Unit |
| AC-PEG-14 | Non-whole-tick offset; rejected at session layer | `PreTradeValidator` step 10a | Unit |
| AC-PEG-15 | Price cap binding: reference > cap; order rests at cap | `computeEffectivePrice()` cap clamping | Unit |
| AC-PEG-16 | Price cap not binding: reference < cap; order rests at reference | Same | Unit |
| AC-PEG-17 | TIF=IOC on peg order; rejected | `PreTradeValidator` step 5a | Unit |
| AC-PEG-18 | TIF=FOK on peg order; rejected | `PreTradeValidator` step 5a | Unit |
| AC-PEG-19 | OrdType=Market with peg; rejected | `PreTradeValidator` step 6a | Unit |
| AC-PEG-20 | OrdType=Stop with peg; rejected | `PreTradeValidator` step 6a | Unit |
| AC-PEG-21 | OrdType=StopLimit with peg; rejected | `PreTradeValidator` step 6a | Unit |
| AC-PEG-22 | Peg type not in enabled set; rejected | `PreTradeValidator` step 8a | Unit |
| AC-PEG-23 | ACCEPT_AND_HOLD: buy primary peg with empty bid side; acknowledged New; activates when bid appears | `DormantPegList` + `runDormantActivation()` | Unit |
| AC-PEG-24 | REJECT mode: buy primary peg with no best bid; rejected | `PreTradeValidator` step 9b + `BestPriceCache.isPriceAvailable()` | Unit |
| AC-PEG-25 | ACCEPT_AND_HOLD: midpoint peg with one side missing; activates when both sides exist | `runDormantActivation()` MID_PEG check | Unit |
| AC-PEG-26 | Resting buy market peg; best ask narrows to equal effective price; moves to dormant | `runMarketPegBuyPass()` crossing prevention | Unit |
| AC-PEG-27 | Dormant buy market peg; spread widens; activates | `runDormantActivation()` MARKET_PEG | Unit |
| AC-PEG-28 | Capped peg; cap outside price band; rejected | `PreTradeValidator` step 11a | Unit |
| AC-PEG-29 | Uncapped peg; price band check skipped | `PreTradeValidator` step 11a (no cap → no band check) | Unit |
| AC-PEG-30 | Repriced peg at tail; earlier limit order fills first | `repriceOrDormant()` new timestamp + CLOB priority | Unit |
| AC-PEG-31 | Reprice to same level; no re-queuing | `repriceOrDormant()` price-unchanged guard | Unit |
| AC-PEG-32 | HOLD_DORMANT: phase change to PRE_OPEN dormants all peg orders; return to CONTINUOUS reactivates | `applyPhaseToDormant()` + `runDormantActivation()` | Integration |
| AC-PEG-33 | REJECT mode: peg order submitted during PRE_OPEN; rejected | `PreTradeValidator` step 9a | Unit |
| AC-PEG-34 | Cancel/replace changes peg type; repriced under new type; tail of new level | `InstrumentProcessor` cancel/replace + reprice pass | Unit |
| AC-PEG-35 | Cancel/replace changes offset; re-inserted at tail (offset change not a pure qty decrease) | Same | Unit |
| AC-PEG-36 | Cancel/replace decreases qty only, no peg param change; queue position preserved (PRESERVE mode) | Same + `PRESERVE_ON_DECREASE_ONLY` logic | Unit |
| AC-PEG-37 | BookChanged shows peg order at effective price; peg nature not disclosed | `emitBookChanged()` — peg is a regular limit in the book | Unit |
| AC-PEG-38 | After reprice, BookChanged reflects removal from old level and addition at new level | `runBidPegPass()` + `emitBookChanged()` | Unit |
| AC-PEG-39 | Peg-iceberg: only displayed clip in BookChanged; hidden reserve follows reprice | `repriceOrDormant()` + `OrderBook` depth traversal | Unit |
| AC-PEG-40 | PegPriceType=5 + Buy → BID_PEG | `FIXTranslator.mapPegPriceType()` | Unit |
| AC-PEG-41 | PegPriceType=5 + Sell → ASK_PEG | Same | Unit |
| AC-PEG-42 | Unsupported PegPriceType; rejected | `FIXTranslator.mapPegPriceType()` default branch | Unit |
| AC-PEG-43 | ExecutionReport echoes tags 1094 and 211 | `ExecutionReportBuilder` peg echo block | Unit |
| AC-PEG-44 | MatchingCommand carries pegType/pegOffset/pegLimitPrice; non-peg carries zeros | `FIXTranslator` + `MutableMatchingCommand` | Unit |
| AC-PEG-45 | Day peg order cancelled at market close | `TradingScheduler` → `CancelAll` command | Integration |
| AC-PEG-46 | GTD peg order with past ExpireDate cancelled at session layer | `GtdExpiryMonitor` | Unit |
| AC-PEG-47 | Dormant peg order cancelled at market close | `CancelAll` → `InstrumentProcessor` cancel dormant path | Integration |
| AC-PEG-48 | Reprice cascade: peg A reprices to new best bid; peg B (BID_PEG) follows | `runRepricePasses()` cascade loop | Unit |
| AC-PEG-49 | Cascade depth limit reached; deferred orders logged WARN; reprice on next event | `runRepricePasses()` depth-limit guard + LOG.warn | Unit |
| AC-PEG-50 | No crossed book after any sequence of peg repricings and regular operations | `InstrumentProcessor` crossed-book guard | Property-based |
| AC-PEG-51 | Buy primary peg fills normally when aggressive sell crosses its price | Standard CLOB sweep + peg order in book | Unit |
| AC-PEG-52 | SMP applies to peg orders | `ClobMatchingEngine.checkSMP()` — peg orders carry `accountId` like any other order | Unit |

---

## 15. Test Classes

Tests live in `market-matching/src/test/java/` and `market-session/src/test/java/` per module conventions.

| Test Class | Module | Coverage |
|------------|--------|---------|
| `PegTypeTest` | `market-api` | Wire value mapping, `fromWire()` round-trips |
| `PegEffectivePriceTest` | `market-matching` | All peg types, midpoint rounding, cap clamping, extreme offset, crossing prevention |
| `DormantPegListTest` | `market-matching` | addDormant, remove (by orderId), swap-remove correctness, pool release |
| `PegRepricePassTest` | `market-matching` | BID_PEG, ASK_PEG, MID_PEG, MARKET_PEG pass logic; dormant entry; price unchanged guard; reprice to tail |
| `PegCascadeTest` | `market-matching` | Cascade depth 1, 2, N; cascade depth limit; cascade halts when stable |
| `PegDormantActivationTest` | `market-matching` | ACCEPT_AND_HOLD activation on bid appearance; MID_PEG activation when both sides present; MARKET_PEG activation on spread widening |
| `PegMarketPhaseTest` | `market-matching` | HOLD_DORMANT mode: phase-to-non-continuous dormants all pegs; return to CONTINUOUS reactivates; REJECT mode during non-continuous |
| `PegCancelReplaceTest` | `market-matching` | Change peg type; change offset; change cap; pure qty decrease; dormant cancel/replace |
| `PegIcebergTest` | `market-matching` | Peg-iceberg reprice: displayed clip repositioned; hidden reserve unchanged; BookChanged aggregation |
| `PegOrderBookInvariantTest` | `market-matching` | Property-based / fuzz: no crossed book after arbitrary peg/cancel/new-order sequences |
| `PegSMPTest` | `market-matching` | SMP mode CANCEL_AGGRESSIVE applied to peg order |
| `PegFIXTranslatorTest` | `market-session` | Tag 1094 mapping (values 2, 4, 5, invalid); tag 211 parsing; tag 1096 parsing; NO_OFFSET with non-zero offset; checkUserDefinedFields=N interaction |
| `PegPreTradeValidatorTest` | `market-session` | All 8 new validation steps: steps 1a, 5a, 6a, 8a, 9a, 9b, 10a, 11a, 14a |
| `BestPriceCacheIsPriceAvailableTest` | `market-session` | isPriceAvailable for each peg type and side; absent instrument; zero bid/ask |
| `PegExecutionReportEchoTest` | `market-session` | Tags 1094, 211 (non-zero), 1096 (non-zero) echoed; absent when peg type = NONE |

---

## 16. SBE Codegen Note

After editing `market-transport/src/main/resources/market-sbe.xml`:

```bash
# From market/ directory — regenerates SBE flyweight classes
mvn generate-sources -pl market-transport
```

The generated `MatchingCommandEncoder` and `MatchingCommandDecoder` classes will expose `pegType()`, `pegOffset()`, `pegLimitPrice()` setters and getters automatically. The `COMMAND_BUFFER_SIZE` constant in `SbeCodec` must be updated to 88 before regeneration.
