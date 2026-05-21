# Dive: T1-6 — RFQ Module: WEIGHTED Config Missing, W-3+AUTO_BEST Contradictory, RfqProcessor Pool Undocumented

**Date:** 2026-03-15
**Source:** 2026-03-14 synthesis report, T1-6
**Reviewers that flagged it:** rfq, latency, architecture

---

## The Three Gaps

T1-6 bundles three independent deficiencies in `features/011-rfq-engine`. Each is a separate blocking issue; together they confirm that the RFQ module is not fully resolved for Topology B/C deployment.

---

## Gap 1 — W-3 + AUTO_BEST Is a Contradictory Configuration

### What W-3 means

Rule W-3 (Requester-Controlled Close) keeps the window open until the requester sends
`QuoteResponse` (35=AJ) with any `QuoteRespType` other than `4 (Cover)`, or `QuoteCancel`
(35=Z). TE-10 explicitly carves W-3 out of the premature-rejection rule: the requester's
`QuoteResponse` in `OPEN` is the window-close trigger itself, not a premature action.

In W-3 with `execution-mode=EXPLICIT`, the requester's `QuoteResponse` carries semantic intent:

| QuoteRespType | Effect in W-3 (EXPLICIT) |
|---------------|--------------------------|
| 1 (HIT_LIFT) | Closes window AND executes against the specified `QuoteID` (OPEN → EXECUTED directly) |
| 2 (COUNTER) | Closes window AND starts negotiation (OPEN → NEGOTIATING directly) |
| 6 (PASS) | Closes window AND cancels the RFQ (OPEN → CANCELLED) |

### What AUTO_BEST means

Rule TE-2 specifies: when the window closes, the engine automatically executes against the
top-ranked `ACTIVE_TRADEABLE` quote. AUTO_BEST is designed for windows that close
autonomously — timer fires, min-dealer threshold reached, or first dealer response — so that
no requester action is needed to trigger execution.

### Why the combination is contradictory

When `default-type=REQUESTER_CLOSE` (or per-instrument `quote-window-type=REQUESTER_CLOSE`)
is combined with `execution-mode=AUTO_BEST`, three conflicts arise simultaneously:

**Conflict A — HIT_LIFT:** The requester sends `QuoteResponse` with `QuoteRespType=1` referencing
a specific `QuoteID`. W-3's window-close triggers AUTO_BEST, which ignores the `QuoteID` and
independently selects the top-ranked quote. If the requester's chosen quote is not the
top-ranked quote, the engine executes against a different quote than the requester specified.
There is no FIX-protocol mechanism for the requester to know this happened until they receive
the `ExecutionReport` and compare `QuoteID` values. This is a silent mis-execution.

**Conflict B — COUNTER:** The requester sends `QuoteRespType=2 (Counter)`. W-3 says this closes
the window. AUTO_BEST fires and attempts execution. The RFQ cannot simultaneously be in
`NEGOTIATING` and `EXECUTED`. One of the two transitions wins, but neither the spec nor the
implementation design defines which takes precedence. The engine state is undefined.

**Conflict C — PASS:** The requester sends `QuoteRespType=6 (Pass)`. W-3 closes the window.
AUTO_BEST fires. But PASS (Rule TE-6) moves the RFQ to `CANCELLED`. The rfq reviewer noted
that CANCELLED should take precedence — but this is not documented, leaving the engine in an
ambiguous state for the PASS case (and silent mis-execution for the HIT_LIFT case).

**Root conflict:** W-3's entire value proposition is that the requester controls execution —
the requester's `QuoteResponse` is the execution signal. AUTO_BEST's entire value proposition
is that execution is automatic. These are mutually exclusive. An operator who configures both
does not get a usable RFQ mode; they get undefined behaviour.

### How other systems handle this

**Bloomberg TSOX / MarketAxess / Tradeweb** all have the same W-3 analogue ("dealer-response
mode" or "requester-confirms" mode). None of them allow combining requester-controlled windows
with auto-execution. The standard pattern: if the requester is the window-close trigger, the
requester is also the execution trigger; auto-execution is only available with autonomous
window-close strategies (timer, min-dealer). This is enforced at configuration time, not
runtime.

**FIX 4.4 QuoteRequest / QuoteResponse semantics:** the `QuoteResponse` message with
`QuoteRespType=1 (HIT_LIFT)` references a specific `QuoteID` (tag 117). If an auto-execution
engine ignores that `QuoteID`, the resulting `ExecutionReport` will reference a different
`QuoteID` than the one the requester specified in their `QuoteResponse` — a compliance and
audit failure in regulated markets.

### Recommendation for Gap 1

Add a startup validation rule to `MarketConfigValidator`: if `market.rfq.execution-mode=AUTO_BEST`
and any window strategy is `REQUESTER_CLOSE` (global default or any per-instrument override),
fail startup with a clear error:

```
market.rfq: execution-mode=AUTO_BEST is incompatible with quote-window-type=REQUESTER_CLOSE.
W-3 (requester-controlled close) requires EXPLICIT execution mode — the requester's
QuoteResponse is the execution trigger; auto-execution is undefined on a requester-controlled window.
```

This is the only fix needed. No state-machine changes are required. The rule should be
documented in the `requirements.md` Configuration section as an invalid combination.

---

## Gap 2 — WEIGHTED QuoteSelectionStrategy Has No Weight Configuration

### What the current spec says

Rule QP-1 defines three ranking strategies:

| Strategy | Ranking |
|----------|---------|
| `BEST_PRICE` | Best price for requested side; ties by submission time |
| `BEST_PRICE_AND_SIZE` | Best price; among equal prices, largest quantity |
| `WEIGHTED` | Configurable weighted score of price and size |

The word "configurable" implies config keys exist. The configuration table in `requirements.md`
(line 491) lists `market.rfq.quote-selection.strategy` with valid values `BEST_PRICE`,
`BEST_PRICE_AND_SIZE`, `WEIGHTED` — but no `weights:` sub-block. The JDBC seed data in
`design.md` has no `INSERT` for any weight config.

### What happens if not fixed

A tech-design agent reading the spec to generate `WeightedQuoteSelectionStrategy` will find:
- A strategy name (`WEIGHTED`)
- The formula description ("weighted score of price and size")
- No weight parameters

It will either hard-code equal weights (0.5 / 0.5), invent its own key names, or throw
`MissingConfigException` at startup. Any of these outcomes is wrong. The N-08 extensibility
NFR says "adding a new RFQ selection strategy requires only a new strategy implementation" —
but the weighting ratios are not derivable from the code; they are venue-configurable and
belong in the spec.

### How other systems handle WEIGHTED ranking

**Bloomberg TSOX / MarketAxess** weighted-score execution: venues specify a `priceWeight` /
`sizeWeight` ratio in their configuration. The standard approach is two floating-point
parameters (or a single ratio with the complement computed automatically) plus a normalization
guarantee: `priceWeight + sizeWeight = 1.0` is enforced at startup.

**FIX Drop Copy / TCA systems** that rank quotes by composite score always document the score
formula and the configurable parameters as part of the venue configuration spec, not the
implementation. This is because the same implementation can serve venues with very different
weighting preferences.

### Recommendation for Gap 2

Add two config keys to the `requirements.md` Configuration table and the `design.md` YAML
example:

| Key | Values | Default | Description |
|-----|--------|---------|-------------|
| `market.rfq.quote-selection.weighted.price-weight` | 0.0–1.0 | required when strategy=WEIGHTED | Weight assigned to price in the composite score |
| `market.rfq.quote-selection.weighted.size-weight` | 0.0–1.0 | required when strategy=WEIGHTED | Weight assigned to size in the composite score |

**Score formula (to document in QP-1):** `score = (priceWeight × normalizedPrice) + (sizeWeight × normalizedSize)`. Normalization: price and size are each linearly scaled to [0,1] across the current quote set. For buy-side requests, lower price is better (normalization is inverted for price).

**Startup validation:** if `strategy=WEIGHTED`, both weights must be present; sum must be > 0
(enforcement of sum = 1.0 is optional — the engine can normalize). If strategy is `BEST_PRICE`
or `BEST_PRICE_AND_SIZE`, the weight keys are ignored.

Also add JDBC seed rows to `design.md`:
```sql
-- Only needed when strategy=WEIGHTED; shown as example values
-- INSERT INTO market_config_properties VALUES ('market.rfq.quote-selection.weighted.price-weight', '0.7');
-- INSERT INTO market_config_properties VALUES ('market.rfq.quote-selection.weighted.size-weight', '0.3');
```

---

## Gap 3 — RfqProcessor Pool Mechanism Undocumented

### What N-10 requires

`constitution.md §3 N-10`:
> "In Topology B/C the RFQ consumer thread (inbound queue → RfqProcessor → outbound queue)
> must not allocate heap objects per `RfqCommand`. `RfqProcessor` and `QuoteCollector`
> instances are pooled and reset between RFQ sessions."

### What the design currently says

`design.md` Implementation Approach section:
- `RfqRegistry` — `LongHashMap<RfqProcessor>` mapping `rfqId → RfqProcessor`; entries removed on terminal state

That is the entirety of the pool documentation. There is no description of:
- Where `RfqProcessor` instances come from when a new `NEW_RFQ` command arrives
- What pool class holds the free instances
- What `reset()` means (which fields, in what order)
- How large the pool is (`max-concurrent-rfqs`)
- What happens when the pool is exhausted (reject? throw? allocate?)

### Why this matters

Without a pool mechanism, each `NEW_RFQ` command allocates a new `RfqProcessor` and a new
`QuoteCollector`. In a high-frequency RFQ market (e.g. FX, credit), this is a GC allocation
on the RFQ consumer thread for every incoming RFQ — a direct N-10 violation. Worse, a tech-design
agent reading the design will implement `new RfqProcessor()` per RFQ without any indication that
pooling is required, because the design only mentions `RfqRegistry` entry removal.

### How other systems handle this

**LMAX Disruptor pattern for stateful per-session processors:** The standard approach is a
fixed-size `RingBuffer` of pre-allocated handler objects. For keyed sessions (like RFQs by
`rfqId`), a common pattern is an `ObjectPool<RfqProcessor>` with:
1. `acquire()` — returns a free instance or throws `PoolExhaustedException`
2. `release(processor)` — calls `processor.reset()` then returns the instance to the pool
3. The `RfqRegistry` maps `rfqId → checked-out processor`; on terminal state, the processor
   is released back to the pool and the registry entry removed

**Chronicle Fix / ION Marketview** RFQ server implementations: fixed pools of session handler
objects, sized to `max-concurrent-rfqs` (a config parameter). The reset protocol is a
documented interface method: `reset()` zeroes all quote state, resets the state machine to
`CLOSED`, and clears the timer handles.

**Aeron Cluster stateful session handling:** pre-allocated session context objects checked
out from a pool; explicit `close()` returns them. The pool exhaustion policy matches the
matching layer: reject new sessions (return error to client) rather than allocating, for
predictable GC behaviour.

### Recommendation for Gap 3

Add a design note to `design.md` documenting:

1. **`RfqProcessorPool`** — A fixed-size pool holding pre-allocated `RfqProcessor` (each
   containing a pre-allocated `QuoteCollector`). Pool size is `market.rfq.processor-pool-size`
   (default: `market.rfq.quote-window.min-dealer-count * 4`, minimum 16).

2. **Lifecycle on `NEW_RFQ`:** `RfqProcessorPool.acquire()` returns a free `RfqProcessor`.
   If the pool is exhausted, the engine rejects the `NEW_RFQ` with a `QuoteRequestReject`
   (35=AG), `QuoteReqRejReason=99`, `Text="RFQ capacity limit reached"`.

3. **Lifecycle on terminal state:** `RfqRegistry` removes the `rfqId` entry and calls
   `RfqProcessorPool.release(processor)`, which calls `processor.reset()` before returning
   the instance.

4. **`reset()` protocol:** clears `rfqId`, resets state machine to `CLOSED`, clears
   `QuoteCollector` quote map, cancels any armed timer handles, zeroes `QuoteReqID` /
   `requesterId` / `side` / `qty` fields.

5. **Config key:** add `market.rfq.processor-pool-size` to the Configuration table in
   `requirements.md`.

---

## Summary of Recommended Changes

| File | Gap | Change |
|------|-----|--------|
| `features/011-rfq-engine/requirements.md` | Gap 1 | Add startup validation rule: `execution-mode=AUTO_BEST` + any `REQUESTER_CLOSE` window is invalid; startup fails with diagnostic message |
| `features/011-rfq-engine/requirements.md` | Gap 2 | Add `market.rfq.quote-selection.weighted.price-weight` and `market.rfq.quote-selection.weighted.size-weight` to Configuration table; add to QP-1 score formula |
| `features/011-rfq-engine/requirements.md` | Gap 3 | Add `market.rfq.processor-pool-size` to Configuration table |
| `features/011-rfq-engine/design.md` | Gap 1 | Add `MarketConfigValidator` rule for W-3 + AUTO_BEST mutual exclusion |
| `features/011-rfq-engine/design.md` | Gap 2 | Add weight keys to YAML config example and JDBC seed data |
| `features/011-rfq-engine/design.md` | Gap 3 | Add `RfqProcessorPool` design note: pool lifecycle, acquire/release, reset protocol, exhaustion policy |
