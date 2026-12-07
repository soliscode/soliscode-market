# ADR 044 — The venue's memory is bounded for continuous running: closed orders, settlement records and the bust window are retained for a window, not for the life of the process

> **To be changed by [ADR 054](054-shard-log-only-truth.md) (accepted 2026-12-01, not built).** It changes how a released order context is recorded: the order-context log goes (step 9, T-0526; on a matching cluster a gateway already reads its state back and not that log, [ADR 056](056-gateways-read-state-back.md), T-0513), and settlement records come from the output (step 5, T-0523). Until each merges, this ADR describes the venue as it is. **T-0513 removed the T-0269 session spare's replay and its orphan-order store** (ADR 043's mechanism): what this ADR says of them is history.

**Status:** Accepted (2026-10-21). Built in T-0271 (#271), reported by the simulator project
(its M-14). It applies to every topology. (It also applied to the T-0269 session spare of ADR 043,
which followed its active. T-0513 removed that: a cold spare holds no orders until it takes over
and reads its state back, ADR 056.)

## Context

The venue is meant to run 24/7, with no end of day or restart to clear memory. Under a steady
order flow (about 1,000 orders a second, mostly market makers re-quoting every 250 ms, and about
200 trades a second) the session layer's heap grew by about 30 MB a minute until it ran out after
55 minutes. Nothing removed a closed order's context: `OrderContextStore` kept every order since
the process started (about 500 bytes each, with its `ClOrdID` index entry). A survey of the
modules found the same pattern in:

- the in-memory settlement capture (64 bytes a fill);
- the matching layer's bust index, whose fixed pool ran out and then logged a warning for
  every fill;
- the session layer's RFQ QuoteReqID maps;
- the per-instrument RFQ window strategy;
- the T-0269 orphan-order store (removed by T-0513).

The rule this ADR sets: in-memory state is bounded by current activity (open orders, sessions,
instruments) and by configured retention windows, never by the total run time.

## Decision

1. **Closed orders are retained for two windows.** When an event closes an order (it is filled,
   cancelled, expired or rejected), the session layer marks its context closed. The context is
   kept for `market.session.closed-orders.context-retention` (default 60 s), up to `context-max`
   closed orders (default 200,000). The order's `ClOrdID` is kept for `clordid-retention`
   (default 10 min), up to `clordid-max` (default 1,000,000). Whichever of the time and the count
   is reached first applies. What a client sees:
   - **Within the context window:** late events of the order are reported. A cancel or replace is
     answered "too late" (`CxlRejReason=0`) with the order's details. A new order with the
     `ClOrdID` is refused as a duplicate.
   - **Within the `ClOrdID` window, after the context window:** a new order with the `ClOrdID` is
     still refused as a duplicate. A cancel or replace is answered "too late", without the order's
     details. A late event of the order is not reported to the participant, though it still
     reaches settlement and the drop copy (below).
   - **After both windows:** the `ClOrdID` may be used again. A cancel or replace of it is answered
     "unknown order" (`CxlRejReason=1`).
   - The `ClOrdID` of the order's latest request refused by the matching engine is kept with the
     order's own, for the same windows (T-0274): a cancel the participant sent of it before the
     refusal arrived is answered as a cancel of the order.

   FIX scopes `ClOrdID` uniqueness to a trading day. A venue that trades continuously has none, so
   these windows are its scope. The expiry runs on the outbound event poller every 100 ms. A
   released context is written to the order-context log as removed, so a restart does not bring
   it back. A closed order not yet released when the session layer stops comes back from the
   restart closed, and its retention starts again from the restart (T-0402). Retained `ClOrdID`s
   are not logged: after a restart only the `ClOrdID`s of the orders whose contexts are held are
   known. *(Removed by T-0513: the T-0269 spare closed and released orders from the events it
   followed, as its active did. On a matching cluster a gateway now reads the used `ClOrdID`s back
   from a replica at its start, and keeps those that are not an open order's current one for its
   own retention from the read-back on: ADR 056, "Section 4 as built".)*

2. **Executions carry their order's attribution.** A fill, bust or correction event from the
   matching layer carries the instrument, account and side of its order: `MatchingEvent`
   `instrumentId()`, `accountId()`, `side()`. They are SBE `MatchingEvent` fields 15 to 17
   (schema version 5, block length 152) and the last three fields of an event-log entry. Settlement
   reads them from the event and needs no order context, however long after the order closed it
   reads the event. An event-log entry written before this change is still joined with the order's
   context, while the session layer keeps it.

3. **In-memory settlement records are released once settled.** After each end-of-day run,
   `EodProcessor` works out the position at and before which no run reads an event again. That is
   the cut of the latest settled date whose fills have all matured, using the longest settlement
   lag of the continuously settled instruments; if there are no continuously settled instruments,
   it is the run's own cut. The in-memory capture, used without persistence, frees those records.
   The continuous-settlement pass also reads from that position, not from the start of the
   venue's run. A venue that never runs its end of day keeps every record (64 bytes a fill), since
   no settlement has taken them. *(T-0599, [ADR 062](062-settlement-from-the-output.md): the cut is the
   day-end record that ends the date, found from the records, not a committed one. On a matching cluster
   each shard's settlement source, read from the shard's recording, also lets go of the records before the
   latest settled date as it reads each day-end record, so a restart that reads the history again, and a
   long run, hold only the unsettled dates and what a `CONTINUOUS` fill still needs.)*

4. **The bust window is the last fills the pool holds.** The fill index that busts and
   corrections are made from holds the last `market.matching.order-state-pool-size` fills of each
   shard (default 10,000). When it is full, the oldest fill leaves it for the newest, and can no
   longer be busted. A bust of it is refused as too late, as a bust of an unknown fill is. The
   first eviction is logged once at WARN, then a count every million. This replaces a WARN for
   every fill. Each indexed fill keeps its instrument and the two accounts, so its bust or
   correction events carry them. The venue snapshot's format version is 2; version 1 is still
   read. (ADR 046 later moved it to version 3, at the price scale of 10⁹, and refuses 1 and 2.)

5. **The rest:**
   - The session layer's QuoteReqID-to-RFQ maps keep the last 100,000 RFQs. An RFQ lives seconds
     to minutes.
   - `QuoteWindowStrategy.onRfqClosed` lets the per-instrument strategy release an RFQ that ended
     before enough quotes came.
   - *(Removed by T-0513, with the orphan orders themselves.)* T-0269's orphan orders, and the
     requests it marked applied, were let go 10 minutes after the takeover.

## Consequences

- At a steady flow the live heap levels off: open orders, plus about 1,000 orders a second times
  the 60 s context window, plus the `ClOrdID` window (about 110 bytes an order). `HeapSoakIT`
  (`market-soak-tests`, T-0272) measures it.
- A participant must not reuse a `ClOrdID` within the `ClOrdID` window. Outside it, reuse is
  accepted.
- A bust or correction more than the context window after its order closed is not reported to
  the participant. It is applied to settlement, the drop copy and positions as before.
- **What still grows with run time,** none of it with the order rate:
  - The admin broadcast's history (`AeronAdminBroadcast.Writer`): a reader that joins late
    replays it to rebuild instrument, configuration and membership state, so trimming it needs a
    compaction this ADR does not design. It grows with administrative changes and daily market
    states.
  - The durable logs on disk: the Chronicle command, event and order-context logs, and the Artio
    archives. They need a disk retention of their own, and are outside this ADR. (ADR 043's
    replication archive is gone, T-0513; its directory can be deleted.)
  - The settlement day ends, one record a business day for each source, in memory (T-0599: the EOD
    watermark files are gone).

## Rejected

- **Keep the contexts of filled orders until settlement has read them.** At 200 trades a second
  that is about 37 million contexts a day.
- **Join settlement to a compact map of order attributions.** It grows with the fills of a
  settlement period, unbounded if end of day is not run. Carrying the fields on the event costs
  nothing to keep.
- **Refuse new fills when the bust pool is full** (the previous behaviour). It made the oldest
  fills the bustable ones, the opposite of what an operator needs.
