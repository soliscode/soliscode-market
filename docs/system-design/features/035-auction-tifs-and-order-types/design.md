# Feature 035 — Auction TIFs and Order Types: Design

## Summary

This feature extends the venue's order taxonomy with auction-specific time-in-force values (OPG, CLO) and four new order types (MOO, LOO, MOC, LOC), and finishes wiring GTC so that it survives session disconnect/reconnect, process restart, and the EOD `CANCEL_ALL_DAY` reset. It introduces a per-instrument `AuctionPendingQueue` to hold orders that are not yet eligible to enter the book, and adds two independent venue freeze knobs covering the cancellation/new-order window before each uncross. The auction state machine, `AuctionStrategy` uncrossing engine, and the `matchingEnabled` gate are pre-existing (Feature 016 + T-0007). GTX is out of scope.

## Scope

**In scope:**
- New TIFs: `OPG` (At the Opening) and `CLO` (At the Close)
- New order types: `MOO` (Market on Open), `LOO` (Limit on Open), `MOC` (Market on Close), `LOC` (Limit on Close)
- Configurable venue-wide entry policy `STRICT` vs `STAGED` controlling whether auction order types submitted during `CONTINUOUS` are rejected or queued for the next applicable auction
- Per-instrument `AuctionPendingQueue` for STAGED orders awaiting their auction collection phase
- Two independent venue freeze knobs (`new-order-freeze-millis`, `cancel-freeze-millis`) applied uniformly during auction `COLLECTING` + `UNCROSSING` sub-phases
- TIF/OrdType coherence validation on the FIX boundary; both legacy (`OrdType=M/C`) and modern (`TIF=OPG/CLO`) wire forms accepted
- GTC end-to-end wiring: FIX translation, restart recovery via existing rails, EOD preservation, cross-session ownership verification
- Feature catalog flips for `OrderTypeFeature.{MOO,LOO,MOC,LOC}` and `TifFeature.{OPG,CLO}` from `Unimplemented("T-0025")` to `IMPLEMENTED`

**Out of scope:**
- `TifFeature.GTX` (Good-Til-Crossing) — deferred to a future task
- Per-instrument override of the `entry-policy` (venue-wide only in v1)
- Indicative-price-based imbalance-improving carve-outs to the freeze gate (deferred until indicative price publication exists)
- Auction-only order types beyond MOO/LOO/MOC/LOC (e.g. Imbalance Only, Pegged-to-Midpoint at Auction)
- New durable storage path for GTC (rides on existing matching command log + event log)

## Derivation Notes

| Question | Answer | Rationale |
|----------|--------|-----------|
| D1. LOO/MOO submitted during CONTINUOUS — reject or accept-and-queue? | Configurable via `market.matching.auction.entry-policy` ∈ {STRICT, STAGED}, venue-wide, default STRICT | Equities venues (NYSE/Nasdaq/LSE/Eurex) reject; futures venues (CME) stage. Default reflects the safer equities behaviour; STAGED supports futures-style use cases without code change. Per-instrument override deferred to v2. |
| D2. MOC/LOC storage during CONTINUOUS — separate queue or in-book with flag? | Per-instrument `AuctionPendingQueue` owned by `InstrumentProcessor` (single-threaded; no locking). Drained into `OrderBook` at COLLECTING-phase transition before `matchingEnabled` flips off. | Keeps matching-engine sweep loop unchanged (preserves N-03 allocation-free hot path); keeps depth-of-book broadcasts honest (no auction-pending size leakage into continuous market data). The in-book + flag alternative would add a per-entry branch on the inner sweep loop and require a depth-emit filter. |
| D3. Auction freeze before UNCROSSING — single knob or split? | Two independent venue knobs: `new-order-freeze-millis` and `cancel-freeze-millis` (both long, default 0). Apply uniformly to all order types during COLLECTING + UNCROSSING. | Independence allows later venue policies (NYSE/Nasdaq symmetric long, CME short, or asymmetric) without config-schema change. Imbalance-improving carve-out deferred until indicative-price publication exists. |
| D4. GTC persistence path | Rides on existing rails — matching-side `MatchingRecoveryCoordinator` replay + session-side `EventLogCatchUpReader.catchUp()` + EOD `cancelAllByTimeInForce(DAY)` (already filters on TIF). No new GTC durable store. | Avoids duplicating existing infrastructure. Constitution disallows the matching layer writing to its own log (sequencer is sole writer). Cross-session ownership verified by inspection; re-association step keyed on `senderCompID` added only if session-id regeneration breaks lookup. |
| D5. New OrderType wire values | MOO=6, LOO=7, MOC=8, LOC=9 | Sequential extension of the existing `OrderType` enum (LIMIT=0, MARKET=1, IOC=2, FOK=3, STOP=4, STOP_LIMIT=5). |
| D6. New TimeInForce wire values | OPG=2, CLO=5 | Match FIX 4.4 wire values (DAY=0, GTC=1, OPG=2, IOC=3, FOK=4, CLO=5, GTD=6, GTX=7). Avoids a translation table on the FIX boundary. |
| D7. FIX wire variants accepted | Both legacy (`OrdType=M/C` + `TIF=OPG/CLO`) and modern (`OrdType=1/2` + `TIF=OPG/CLO`) | FIX 4.4 deprecated `OrdType=M/C` in favour of TIF-based encoding; some incumbent participants still send the legacy form. Both decode to the same internal `OrderType` value. |
| D8. TIF/OrdType coherence | Validator rejects incoherent pairings: `OrdType=M` + `TIF≠OPG`, `OrdType=C` + `TIF≠CLO`, `TIF=OPG` + `OrdType` other than 1/2/M, etc. | Prevents semantic ambiguity; matches FIX 4.4 spec. |
| D9. SBE schema impact | Additive enum value extension only — no `blockLength` bump | New enum values are backward-compatible with existing decoders. The wire layout of `MatchingCommand` is unchanged. |
| D10. Catalog flips | `OrderTypeFeature.{MOO,LOO,MOC,LOC}` and `TifFeature.{OPG,CLO}` flip from `Unimplemented("T-0025")` to `IMPLEMENTED`. `TifFeature.GTX` stays `Unimplemented`. | GTX is deferred to a future task. |
| D11. MOO/MOC participation in uncross | `MaxVolumeAuctionStrategy` and `MaxVolumeMidpointAuctionStrategy` consult `OrderEntry.orderType()` during the price sweep and treat MOO/MOC as having unlimited price aggressiveness, via the static helper `AuctionPriceUtil.effectivePriceFor(entry, side)` which returns `Long.MAX_VALUE` for buy MOO/MOC and `Long.MIN_VALUE` for sell MOO/MOC. `OrderBook` and the regular CLOB sweep are unchanged. | Resting MOO/MOC at `price=0` is operationally convenient (bottom of bid / bottom of ask) but not a participant-visible price intent. The strategy substitutes the algorithmic effective price only for clearing-price computation, leaving the `OrderEntry.price` invariant untouched everywhere else. |
| D12. `OrderType.requiresParticipantPrice()` flag | New boolean method on the `OrderType` enum: `true` for LIMIT, IOC, FOK, STOP_LIMIT, LOO, LOC; `false` for MARKET, STOP, MOO, MOC. F-004 P-1/P-2/P-3 (tick-size, absolute bounds, price band) consult this flag as a unified applicability gate. | Centralises the "does this order type carry a participant price?" question in one place rather than duplicating the matrix across F-004 rule implementations. F-004's documentation will be updated by a separate agent to reference the flag. |
| D13. New `PHASE_CHANGE` event vs extending `TRADING_STATUS` | New dedicated internal event type `PHASE_CHANGE` carrying `instrumentId`, `tradingState`, `auctionSubPhase`, `auctionUncrossDeadlineNanos`, `transitionNanos`. The existing `TRADING_STATUS` (FIX `35=f`) wire event is left unchanged. | `TRADING_STATUS` is a participant-visible FIX message with a fixed wire shape; bolting on a sub-phase + uncross deadline would change wire semantics. `PHASE_CHANGE` is internal session↔matching plumbing only — no wire impact. Defence-in-depth: both `PreTradeValidator` (session-side) and `InstrumentProcessor.route` (matching-side) gate on the same data, with the matching-side rejection observable via the `market.matching.auction.stale_cache_rejections` Micrometer counter when the session-side cache lags. |

## Implementation Approach

### Components

- **`AuctionPendingQueue`** (new, per-instrument; owned by `InstrumentProcessor`) — holds MOO/LOO/MOC/LOC orders submitted under STAGED policy that are not yet eligible to enter the book for their target auction. Internally split into two partitions: `openingBound` (`Long2ObjectHashMap<OrderEntry>` for MOO/LOO) and `closingBound` (same shape for MOC/LOC). Each partition has a parallel `LongArrayList` (`openingOrder`, `closingOrder`) preserving FIFO insertion order. Single-threaded; no locking. Cancellation is O(1) on the map and leaves a tombstone in the corresponding `LongArrayList`; tombstone-compaction runs in place when `tombstoneCount > size / 2` after a `remove`. Drained by `InstrumentProcessor` at the entry transition into the relevant auction `COLLECTING` sub-phase via `drainOpening` / `drainClosing`, before `matchingEnabled` flips off. Not visible in depth-of-book market data. Pre-sized via `market.matching.auction.pending-queue-capacity` (default 4096).

- **`InstrumentProcessor`** (extended) — adds `AuctionPendingQueue` ownership. Routes incoming new-order commands by the tuple `(orderType, currentState, entry-policy)`: MOO/LOO during the opening window, MOC/LOC during the closing window, queued under STAGED, rejected under STRICT outside their windows. Pre-allocates four `final Consumer<OrderEntry>` sink fields (`insertOpeningIntoBookSink`, `insertClosingIntoBookSink`, `expireOpeningStagedSink`, `expireClosingStagedSink`) at construction so drain calls do not allocate per-invocation lambdas. Drains the appropriate partition at the appropriate state transition. Consults the freeze gates on cancel and new-order paths. At end of each auction `UNCROSSING`, residual MOO/LOO/MOC/LOC orders are expired (`ExecType=Expired`). Emits `PHASE_CHANGE` events on every state or sub-phase change (per D13). When `route()` rejects an order whose state was stale in `SessionTradingStateCache`, also increments `market.matching.auction.stale_cache_rejections` and logs WARN.

- **`AuctionPriceUtil`** (new, package-private) — single static helper `effectivePriceFor(OrderEntry entry, int side)` returning `Long.MAX_VALUE` for MOO/MOC buy, `Long.MIN_VALUE` for MOO/MOC sell, and `entry.price()` otherwise. Consumed by `MaxVolumeAuctionStrategy` and `MaxVolumeMidpointAuctionStrategy` during the clearing-price sweep so that MOO/MOC contribute to crossing volume at every candidate without changing the resting `OrderEntry.price=0` invariant.

- **`InstrumentStateStore`** (extended) — exposes `isNewOrderFrozen()` and `isCancelFrozen()` derived from the new venue config knobs (`new-order-freeze-millis`, `cancel-freeze-millis`) and the per-instrument auction-uncross deadline supplied by `AuctionUncrossDeadlineCalculator`. Gates evaluate to `true` for all order types during the window leading up to each `UNCROSSING` sub-phase. The cancel rejection during the freeze window uses `Text="Auction freeze in effect"`; the cancel rejection during `UNCROSSING` itself uses the distinct `Text="Book frozen during uncrossing"`.

- **`FIXTranslator`** (extended) — accepts both legacy `OrdType=M/C` + `TIF=OPG/CLO` and the modern `OrdType=1/2` + `TIF=OPG/CLO` forms; both decode to the same internal `OrderType` value. Removes the `@SuppressWarnings("UnusedVariable")` on the GTC FIX TIF constant and passes GTC through to `MatchingCommand.timeInForce`.

- **`PreTradeValidator`** (extended) — rejects incoherent TIF/OrdType combinations with `OrdRejReason=11` (per D8). Rejects price-presence violations (LOO/LOC missing Price; MOO/MOC carrying Price) with `OrdRejReason=11`. Under STRICT entry-policy, rejects MOO/LOO submitted outside `PRE_OPEN` or `OPENING_AUCTION`-`COLLECTING` and MOC/LOC submitted outside `PRE_CLOSE` or `CLOSING_AUCTION`-`COLLECTING` with `OrdRejReason=4` (TooLateToEnter). Consults `SessionTradingStateCache` for the current state and sub-phase.

- **`OrderType`** (extended enum) — gains `boolean requiresParticipantPrice()`. Returns `true` for LIMIT, IOC, FOK, STOP_LIMIT, LOO, LOC and `false` for MARKET, STOP, MOO, MOC (per D12). F-004's tick-size, absolute-bounds, and price-band rules consult this flag as a unified applicability gate.

- **`OrderContextStore`** (extended) — ownership lookups are keyed by `senderCompID`, the stable participant identity. `MutableOrderContext` carries `senderCompID` as a first-class field; `sessionId` is retained as a routing hint refreshed at logon and used solely to deliver `ExecutionReport`/`OrderCancelReject` to the currently-connected session for that participant. The previously-conditional `reassociateBySenderCompID(...)` step from TD-17 is removed — the store was effectively keyed by ephemeral routing data, and the fix is to key it by the right thing in the first place.

- **`SessionTradingStateCache`** (extended) — schema extends from `ConcurrentHashMap<Integer, TradingState>` to a structure carrying state, sub-phase, and uncross deadline per instrument. New methods `getSubPhase(int instrumentId)` and `getAuctionUncrossDeadlineNanos(int instrumentId)`; existing `getState(int instrumentId)` continues to work. Updated by `SessionHandler` on receipt of each `PHASE_CHANGE` event.

- **`PHASE_CHANGE`** (new internal event type) — payload `instrumentId`, `tradingState`, `auctionSubPhase`, `auctionUncrossDeadlineNanos`, `transitionNanos`. Producer: `InstrumentProcessor`. Consumer: `SessionHandler` → `SessionTradingStateCache`.

- **`TradingScheduler`** (new, production driver — closes F-016 Phase 6.1) — emits `STATE_TRANSITION` commands carrying both `TradingState` and `AuctionSubPhase` per the per-instrument schedule (`market.instruments.<instrumentId>.schedule.*`). Defaults to equity-style 09:30 / 09:30:30 / 15:55 / 16:00 ET. Drives all state transitions in F-035 system tests via `Clock.fixed(...)` time advancement; the test-only `AuctionStateAdminCommand` is retained for unit-level tests.

- **`AuctionUncrossDeadlineCalculator`** (new helper) — derives `auctionUncrossDeadlineNanos` from the scheduled uncross time. Single source of truth consumed by both the freeze gates (Rules FRZ-1 / FRZ-2) and the `PHASE_CHANGE` event payload, so a freeze-gate rejection and the cache-published deadline are always consistent.

- **`OrderManager`** (no change) — `cancelAllByTimeInForce(DAY)` already filters on TIF, so GTC is naturally preserved across the EOD `CANCEL_ALL_DAY` sweep. Verified by inspection.

- **`MatchingRecoveryCoordinator`** + **`EventLogCatchUpReader`** (no change) — replay GTC orders from the existing matching command log and event log on process restart. No new GTC durable store.

- **Feature catalog** (data change only) — flips `OrderTypeFeature.{MOO,LOO,MOC,LOC}` and `TifFeature.{OPG,CLO}` entries from `Unimplemented("T-0025")` to `IMPLEMENTED`. `TifFeature.GTX` remains `Unimplemented`.

### Threading

All new logic runs on the existing per-instrument matching thread owned by `InstrumentProcessor`. The `AuctionPendingQueue` is single-threaded by construction (no locking). The freeze gates are synchronous boolean checks evaluated on the matching thread; no new timer threads are introduced. State-transition commands continue to flow through the existing MPSC queue; the freeze deadline is derived from the current auction `UNCROSSING` schedule already managed by `TradingScheduler`.

### State transitions and routing

The exact behaviour at each relevant transition:

- **`CLOSED` → `PRE_OPEN`**: under STAGED, drain MOO/LOO from `AuctionPendingQueue` into `OrderBook` before `matchingEnabled` flips off. Under STRICT, the queue is empty (all MOO/LOO during prior `CONTINUOUS` were rejected).
- **`PRE_OPEN` → `OPENING_AUCTION` (UNCROSSING)**: no drain needed; MOO/LOO are already in the book. Apply the uniform freeze for the entire `UNCROSSING` sub-phase.
- **`OPENING_AUCTION` → `CONTINUOUS`**: residual MOO/LOO that did not fill are expired (`ExecType=Expired`) under both STAGED and STRICT.
- **`CONTINUOUS` → `PRE_CLOSE`**: drain MOC/LOC from `AuctionPendingQueue` into `OrderBook` before `matchingEnabled` flips off.
- **`PRE_CLOSE` → `CLOSING_AUCTION` → `POST_CLOSE`**: parallel to opening; residual MOC/LOC are expired at end of `UNCROSSING`.

### Routing of new-order commands

For each new-order command arriving at `InstrumentProcessor`:

1. Check `isNewOrderFrozen()` — if `true`, reject with `OrdRejReason=4` (TooLateToEnter) and `Text="Auction freeze in effect"`.
2. Branch on `orderType`. For `MOO`/`LOO`/`MOC`/`LOC`, follow steps 3–6; otherwise existing behaviour. Coherence and price-presence violations are caught earlier in `PreTradeValidator` and rejected with `OrdRejReason=11`.
3. **MOO/LOO under STRICT**: state must be `PRE_OPEN` or `OPENING_AUCTION`-`COLLECTING`; otherwise reject with `OrdRejReason=4` and `Text="Auction TIF not valid in current trading phase"`.
4. **MOO/LOO under STAGED**: if state ∈ {`PRE_OPEN`, `OPENING_AUCTION`-`COLLECTING`}, route to `OrderBook`; otherwise route to `AuctionPendingQueue.openingBound`.
5. **MOC/LOC under STRICT**: state must be `PRE_CLOSE` or `CLOSING_AUCTION`-`COLLECTING`; otherwise reject with `OrdRejReason=4` and `Text="Auction TIF not valid in current trading phase"`.
6. **MOC/LOC under STAGED**: if state ∈ {`PRE_CLOSE`, `CLOSING_AUCTION`-`COLLECTING`}, route to `OrderBook`; otherwise route to `AuctionPendingQueue.closingBound`.
7. For all other order types, existing behaviour applies.

### Routing of cancel commands

1. If the current sub-phase is `UNCROSSING`, reject with `CxlRejReason=99` and `Text="Book frozen during uncrossing"` (deliberately distinct from the freeze-window text, so operators and audit consumers can distinguish the two failure modes from the wire alone).
2. Otherwise, check `isCancelFrozen()` — if `true`, reject with `CxlRejReason=99` and `Text="Auction freeze in effect"`.
3. Look up `orderId` in `AuctionPendingQueue.contains(orderId)` (which checks both partition maps); if present, cancel via `remove(orderId)` (no book interaction, no depth update; tombstone in the corresponding `LongArrayList`; in-place compaction if the threshold is crossed).
4. Otherwise, route to `OrderBook` via the existing cancel path.

### GTC verification path

1. `FIXTranslator` passes GTC through to `MatchingCommand.timeInForce`; the existing `@SuppressWarnings("UnusedVariable")` on the GTC TIF constant is removed.
2. `OrderManager.cancelAllByTimeInForce(DAY)` already filters by TIF; no code change required. End-of-day preservation is governed by the F-029 default for `market.sessions.gtc-carry-over`, which flips from `false` to `true` per [ADR 019](../../system/decisions/019-gtc-carry-over-default.md).
3. `OrderContextStore` ownership lookups are keyed by `senderCompID`. `MutableOrderContext` carries `senderCompID` as a first-class field; the routing-hint `sessionId` is refreshed on each successful logon. A participant logging back in on a brand-new `sessionId` (whether after same-day disconnect or a full process restart) is recognised as the owner of every resting GTC order whose `MutableOrderContext.senderCompID` matches. No conditional re-association step is required because the store was never sessionId-keyed for ownership.

### Defence-in-depth and observability

The trading-state validation is duplicated by design: both `PreTradeValidator` (session-side, against `SessionTradingStateCache`) and `InstrumentProcessor.route` (matching-side, against the authoritative `InstrumentStateStore`) gate on state and sub-phase. Both paths produce identical wire output for a rejected order — the participant cannot distinguish session-side from matching-side rejection.

When the matching-side path fires, the session-side cache was stale. That condition is observable:

- Micrometer counter `market.matching.auction.stale_cache_rejections` is incremented with tags `instrumentId`, `orderType`, `entryPolicy`.
- A WARN log line is emitted carrying `orderId`, `instrumentId`, `sessionState`, `matchingState`, `lagNanos`.

Both signals are derived from data already on the matching thread; no extra cross-layer plumbing is required to surface them.

### Scheduler integration

`TradingScheduler` is the production driver of state transitions (closes F-016 Phase 6.1). It reads each instrument's schedule from `market.instruments.<instrumentId>.schedule.*` (open, opening-uncross, optional intraday triggers, pre-close, closing-uncross, post-close-end), and emits `STATE_TRANSITION` commands into the matching command stream at each scheduled boundary. Both `TradingState` and `AuctionSubPhase` are populated on every emitted command so that downstream replay is fully deterministic.

`AuctionUncrossDeadlineCalculator` derives the per-instrument `auctionUncrossDeadlineNanos` from the scheduled uncross time. The calculated value is the single source of truth used by the freeze gates (Rules FRZ-1 / FRZ-2) and by the `PHASE_CHANGE` event payload, which guarantees that the deadline a participant sees in the cache and the deadline the matching layer enforces against are the same value.

System tests under F-035 drive `TradingScheduler` with `Clock.fixed(...)` time advancement to step through all relevant phase transitions deterministically. The test-only `AuctionStateAdminCommand` is retained for unit-level tests of the underlying state machine in isolation.

### Wire-encoding conventions

The matching layer carries two independent "phase" payloads that share the same SBE field-reuse strategy but use different sub-phase encodings. Both reuses were chosen so that no SBE schema edit was required.

**`STATE_TRANSITION` command (scheduler → matching layer).** Carried as a `MatchingCommand` (templateId=1). The target state is packed into existing fields that the command shape already has:

| `MatchingCommand` field | Carries | Encoding |
|-------------------------|---------|----------|
| `commandType` | discriminator | `STATE_TRANSITION` wire value |
| `instrumentId` | target instrument | direct (or `-1` for all instruments) |
| `quantity` | target `TradingState` | raw `ordinal()` |
| `displayQuantity` | target `AuctionSubPhase` | **`ordinal() + 1` sentinel** |
| `price` | `auctionUncrossDeadlineNanos` | absolute `System.nanoTime()` deadline; `0` outside COLLECTING |

The sub-phase uses a `+1` sentinel so that `displayQuantity == 0` unambiguously means "not set / NONE" without depending on the declaration order of `AuctionSubPhase`. (Without the sentinel, the first declared sub-phase would have `ordinal()==0` and collide with the "absent" reading after a default-zero field decode.) The decoder in `InstrumentProcessor.processCommand`'s `STATE_TRANSITION` branch subtracts `1` to recover the ordinal.

**`PHASE_CHANGE` event (matching layer → session layer).** Carried as a `MatchingEvent` (templateId=2) with `eventType = PHASE_CHANGE = 5`. Field-reuse is documented in the F-035 tech-design under TD-20. The state and sub-phase are both encoded as **raw `ordinal()`** here — no sentinel — because the discriminator is `eventType` itself, so a `PHASE_CHANGE` event by definition carries a defined `(TradingState, AuctionSubPhase)` pair and there is no need to distinguish "absent" from "ordinal 0".

**Why the two conventions don't collide.** They live on different message templates with different consumers: `STATE_TRANSITION` is a `MatchingCommand` consumed by `InstrumentProcessor.processCommand`, and `PHASE_CHANGE` is a `MatchingEvent` consumed by `SessionResponsePoller`. The two decode paths never observe each other's fields, so the two sub-phase encodings can coexist. The deliberate divergence keeps `STATE_TRANSITION` zero-aware (necessary because a fresh / cleared command flyweight defaults `displayQuantity` to `0`) while keeping `PHASE_CHANGE` minimal (the event flyweight is always populated on emission, so a `0` ordinal is unambiguous in that context).

## Data Flow

### STAGED MOC during CONTINUOUS, drained into the closing auction

```mermaid
sequenceDiagram
    participant P as Participant
    participant FX as FIXTranslator
    participant PV as PreTradeValidator
    participant IP as InstrumentProcessor
    participant APQ as AuctionPendingQueue
    participant OB as OrderBook
    participant AS as AuctionStrategy
    participant ER as ExecutionReports

    Note over P,ER: State CONTINUOUS, entry-policy STAGED
    P->>FX: NewOrderSingle (OrdType=2 LIMIT, TIF=CLO, Price=X)
    FX->>PV: MatchingCommand (orderType=LOC, tif=CLO)
    PV->>IP: validated command
    IP->>IP: isNewOrderFrozen false
    IP->>APQ: route LOC to pending queue
    APQ-->>ER: ExecType=New (acknowledged)

    Note over P,ER: TradingScheduler fires CONTINUOUS to PRE_CLOSE
    IP->>APQ: drainClosing(insertClosingIntoBookSink)
    APQ->>OB: insert orders FIFO from closingBound partition (skip tombstones)
    Note over OB: matchingEnabled flips off

    Note over P,ER: PRE_CLOSE to CLOSING_AUCTION UNCROSSING
    IP->>AS: uncross(orderBook)
    AS-->>IP: AuctionResult (price, fills, residuals)
    IP->>ER: fills (ExecType=Trade) + residuals (ExecType=Expired)
```

### STRICT MOO during CONTINUOUS — rejected

```mermaid
sequenceDiagram
    participant P as Participant
    participant FX as FIXTranslator
    participant PV as PreTradeValidator
    participant ER as ExecutionReports

    Note over P,ER: State CONTINUOUS, entry-policy STRICT
    P->>FX: NewOrderSingle (OrdType=1 MARKET, TIF=OPG)
    FX->>PV: MatchingCommand (orderType=MOO, tif=OPG)
    PV-->>ER: ExecType=Rejected, OrdRejReason=4 "Auction TIF not valid in current trading phase"
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| LOO submitted during `CONTINUOUS` under STRICT | Reject `OrdRejReason=4` (TooLateToEnter) "Auction TIF not valid in current trading phase" | Spec-compliant; matches NYSE/Nasdaq/LSE/Eurex behaviour |
| MOC submitted during `CONTINUOUS` under STRICT | Reject `OrdRejReason=4` "Auction TIF not valid in current trading phase" | Spec-compliant |
| New order during freeze window | Reject `OrdRejReason=4` "Auction freeze in effect" | Preserves indicative price calculation |
| Cancel during freeze window | Reject `CxlRejReason=99` "Auction freeze in effect" | Preserves indicative price calculation |
| Cancel during `UNCROSSING` (no `cancel-freeze-millis` configured) | Reject `CxlRejReason=99` "Book frozen during uncrossing" (deliberately distinct text from the freeze-window rejection) | Operators and audit consumers can distinguish the two failure modes from the wire alone |
| `OrdType=M` + `TIF≠OPG` | Reject `OrdRejReason=11` (UnsupportedOrderCharacteristic) "Incoherent OrdType/TIF combination" | Spec-compliant |
| `OrdType=C` + `TIF=IOC` | Reject `OrdRejReason=11` "Incoherent OrdType/TIF combination" | Spec-compliant |
| `TIF=OPG` + `OrdType` other than 1/2/M | Reject `OrdRejReason=11` "Incoherent OrdType/TIF combination" | Spec-compliant |
| LOO with no Price | Reject `OrdRejReason=11` "LOO requires Price" | Price-presence violation; same code as coherence per FIX-spec mapping |
| LOC with no Price | Reject `OrdRejReason=11` "LOC requires Price" | Price-presence violation |
| MOO with Price | Reject `OrdRejReason=11` "MOO requires no Price" | Price-presence violation |
| MOC with Price | Reject `OrdRejReason=11` "MOC requires no Price" | Price-presence violation |
| Stale `SessionTradingStateCache` causes session-side accept then matching-side reject | Wire output identical to session-side rejection. Additionally: increment `market.matching.auction.stale_cache_rejections` (tags: `instrumentId`, `orderType`, `entryPolicy`); WARN log with `orderId`, `instrumentId`, `sessionState`, `matchingState`, `lagNanos` | Defence-in-depth (D13). Participants see consistent behaviour; operators see the lag. |
| Residual MOO/LOO unfilled at end of `OPENING_AUCTION` | Cancelled with `ExecType=Expired` | Auction TIFs are single-auction-only |
| Residual MOC/LOC unfilled at end of `CLOSING_AUCTION` | Cancelled with `ExecType=Expired` | Auction TIFs are single-auction-only |
| Process crash with GTC resting | On recovery, GTC re-rests in book and is queryable + cancellable; ownership resolved by senderCompID | Existing `MatchingRecoveryCoordinator` + `EventLogCatchUpReader` rails plus senderCompID-keyed `OrderContextStore` |
| Session disconnect with GTC resting | Order persists in matching layer; participant resumes ownership on next logon under any sessionId via senderCompID lookup | senderCompID-keyed `OrderContextStore` (T1-5) |
| EOD `CANCEL_ALL_DAY` with GTC resting | GTC remains; DAY orders cancelled | `market.sessions.gtc-carry-over=true` default per ADR 019; `OrderManager.cancelAllByTimeInForce(DAY)` TIF filter |

## Interaction with Existing Features

- **Feature 016 (market-phases-auctions):** provides `TradingState`, `AuctionSubPhase`, `AuctionStrategy`, and the `matchingEnabled` gate. F-016 PH-11 is updated separately to add MOO/LOO/MOC/LOC rows and the cancel-precedence rule. F-016 Phase 6.1 (production state-transition driver) closes out as a deliverable of T-0025: this feature delivers the production `TradingScheduler` plus `AuctionUncrossDeadlineCalculator`.
- **Feature 029 (end-of-day-processing):** the `market.sessions.gtc-carry-over` default flips from `false` to `true` per [ADR 019](../../system/decisions/019-gtc-carry-over-default.md). F-029 doc edits are performed by a separate agent. `CANCEL_ALL_DAY` already filters by TIF, so under the new default GTC is naturally preserved without any additional code change in F-029.
- **Feature 034 (feature catalog):** the `OrderTypeFeature` and `TifFeature` catalog entries flip from `Unimplemented("T-0025")` to `IMPLEMENTED` for the four order types and two TIFs in scope. `TifFeature.GTX` stays `Unimplemented`.
- **Feature 005 (fix-session):** `FIXTranslator`, `PreTradeValidator`, `OrderContextStore`, `MutableOrderContext`, `SessionHandler`, and `SessionTradingStateCache` extensions live here. The senderCompID-keyed `OrderContextStore` lookup (T1-5) replaces the conditional `reassociateBySenderCompID(...)` that TD-17 originally proposed.
- **Feature 004 (pre-trade-validation):** F-035 introduces `OrderType.requiresParticipantPrice()` (D12). F-004 P-1 (tick-size), P-2 (absolute price bounds), and P-3 (price band) get a unified applicability gate consulting that flag. F-004 doc edits are performed by a separate agent.
- **Feature 009 (persistence):** GTC recovery rides entirely on the existing `MatchingRecoveryCoordinator` + `EventLogCatchUpReader` paths; no F-009 change.

## Open Questions

None — all primary design questions resolved by the user, then the design-review T1-1..T1-7 sweep finalised the remaining nuances (rejection-code mapping, `AuctionPendingQueue` partition + drain semantics, MOO/MOC uncross participation, `OrderType.requiresParticipantPrice()`, GTC carry-over default, senderCompID-keyed ownership, `PHASE_CHANGE` event + observability, and absorption of F-016 Phase 6.1 production driver). One minor verification item remains for the implementation phase:

1. **STAGED policy with non-zero `new-order-freeze-millis`** — submissions to the `AuctionPendingQueue` during the freeze window are also rejected (the freeze gate applies uniformly, regardless of whether the destination is the book or the pending queue).

## Cross-process restart finishing (post-T-0025)

T-0025 / F-035 closed leaving two related production gaps in cross-process recovery for orders submitted before a restart. Both flow from the same root — participant identity is `senderCompID` (stable, FIX-spec), not `sessionId` (ephemeral, server-assigned at logon) — and are resolved by [ADR 020](../../system/decisions/020-ownership-identity-across-restart.md) under [BOARD T-0056](https://gitlab.com/soliscode/soliscode-market/-/issues/56).

**Gap 1 — durable session-context replay.** Chunk 3 added `senderCompID` to the `OrderContextLogWriter` PUT record and re-keyed `OrderContextStore` ownership lookups, but `SessionConfiguration` was never updated to create the `OrderContextLogWriter` bean. Without the bean, `OrderContextStore.put()` does not persist (the writer is `null`), so a fresh process starts with an empty store and `findByCompIdAndClOrdId(...)` returns `Optional.empty()` for every order submitted before the restart. ADR 020 wires the existing writer under `@ConditionalOnProperty(market.persistence.enabled=true)` and orders `OrderContextStore.replay()` before `EventLogCatchUpReader.catchUp()`. No new replay machinery; the rail is already complete.

**Gap 2 — live-sessionId routing for restart-survivor orders.** `SessionResponsePoller.routeToSession(...)` reads `sessionId` from the orderId upper bits and dispatches to `activeSessions.get(sessionId)`. After a participant reconnects under a fresh `sessionId`, the encoded `sessionId` is stale and the lookup returns `null` — the participant never sees their own fills. ADR 020 adds a single fallback branch: when `handler == null`, resolve the live `sessionId` via `OrderContextStore.findByOrderId(orderId).senderCompID()` then `SessionRegistry.sessionIdForCompId(...)`. Consumer-side rather than producer-side, because the matching thread runs in `market-matching` and cannot read `OrderContextStore` (which lives in `market-session`) without violating layer isolation. The fast path is unchanged; only restart-survivor events pay the lookup.

The pinning system tests authored in T-0025 chunk 6 (`TopologyCGtcPersistenceSystemTest.should_preserveGtcOwnership_acrossProcessRestart_byOriginalCompId`, `TopologyCStagedAuctionRecoverySystemTest.should_recoverStagedMoc_inAuctionPendingQueue_acrossProcessRestart`) currently assert the gap (`OrderCancelReject Text="Unknown OrigClOrdID"`); their assertions flip to `ExecType=Canceled` end-to-end as ADR 020 lands. The third pinning test (`TopologyCStagedAuctionRecoverySystemTest.should_drainStagedMoc_atPreCloseTransition_afterRecovery`) is strengthened to require the MOC owner's own fill ER reaches the reconnected client, not just the contra-side print.

## Change Log

- **2026-05-05 — T-0056 / ADR 020 — Cross-process restart finishing.** New section "Cross-process restart finishing (post-T-0025)" documents the durable session-context replay and live-sessionId routing fixes; two pinning system tests' assertions flip from "Unknown OrigClOrdID" to `ExecType=Canceled` round-trip, and the staged-drain test gains a new assertion requiring the owner's fill ER reaches the reconnected client. Resolves the cross-process gaps left open by T-0025 chunk 6.
- **2026-05-04 — T1 design-review sweep applied (T1-1..T1-7).** Error-handling table reworked to use FIX-spec rejection codes (T1-1: 11 / 4 / 99 with distinct text for cancel-during-uncross). Components rewritten for the partitioned `AuctionPendingQueue` with FIFO `LongArrayList` + tombstones (T1-2). Added `AuctionPriceUtil` and derivation note D11 for MOO/MOC uncross participation (T1-3a). Added derivation note D12 for `OrderType.requiresParticipantPrice()` (T1-3b). Updated GTC verification path to remove conditional re-association language and reference ADR 019 for GTC carry-over default (T1-4). Reframed `OrderContextStore` as senderCompID-keyed (T1-5). Added derivation note D13, the `PHASE_CHANGE` event component, the observability subsection, and the stale-cache Micrometer counter (T1-6). Added `TradingScheduler`, `AuctionUncrossDeadlineCalculator`, the scheduler-integration subsection, and the F-016 Phase 6.1 closeout note (T1-7). Mermaid drain edge labels updated to reference `drainClosing` and the `closingBound` partition.
