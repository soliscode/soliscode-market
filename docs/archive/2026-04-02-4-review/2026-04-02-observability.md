# Design Review: Observability — 2026-04-02

> Reviewer: agents/system-review/observability-reviewer.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **Naming / requirements.md — `matching.command.latency.sample_count` uses underscore separator.** All other metrics use dot-separated segments with no underscores; this counter uses `sample_count` (underscore) rather than `sample.count`. It is the only naming inconsistency in the catalogue. Rename to `matching.command.latency.sample.count`.

2. **Naming / requirements.md — `book.open_orders`, `book.stop_orders`, `book.bid_levels`, `book.ask_levels` use underscores.** All matching- and session-subsystem metrics are fully dot-separated (`matching.command.latency.min.ns`, `session.messages.received.total`). The book-state gauges mix underscore and dot within the same catalogue. This is a readability inconsistency. Rename to `book.open.orders`, `book.stop.orders`, `book.bid.levels`, `book.ask.levels`. The trade metrics (`book.trade_volume.total`, `book.trade_notional.total`) have the same issue; rename to `book.trade.volume.total`, `book.trade.notional.total`.

3. **Naming / requirements.md — `queue.mpsc.highwater` has no unit and its description says "Maximum depth seen since startup."** This is a monotonically growing value since startup, making it a Counter by Prometheus convention, not a Gauge. Depth at a point in time (`queue.mpsc.depth`) is a Gauge; the all-time maximum depth is a Counter. Either retype it as a Counter and rename to `queue.mpsc.highwater.total`, or document explicitly that it is a gauge recording a running maximum (a "running max" gauge is a legitimate type if the intent is to report the highest depth observed in the current reporting window rather than since startup). Clarify intent and correct type or name accordingly.

4. **Cardinality / requirements.md — `sessionId` stability is unspecified.** Rule O-06 mandates `sessionId` tagging for session-level metrics but does not define whether `sessionId` is tied to `SenderCompID` (stable across reconnects) or to the TCP connection handle (ephemeral, unbounded cardinality). The structured log's `session` field is defined as `FIX SenderCompID`, which is stable. If metrics `sessionId` is also `SenderCompID`, cardinality is bounded by participant count. If it is a per-connection handle, each reconnect produces new time-series that are never expired in a Prometheus TSDB. Explicitly state in requirements.md that `sessionId` equals `SenderCompID` (or the stable participant identity token), not a per-connection handle.

5. **Catalogue gap / design.md alert rules — `queue.outbound.overflow` appears in the alert rules but is absent from the metric catalogue in requirements.md.** The catalogue lists `queue.spsc.depth` (a gauge) and mentions "queue overflow" in Edge Cases, but there is no corresponding Counter named `queue.outbound.overflow` (or `queue.spsc.overflow.total`). The architecture §4.1 and design.md alert table reference it; it must be added to the requirements.md metric catalogue as a Counter. The same issue applies to `queue.inbound.overflow` and `queue.rfq.overflow` (the last appears in the architecture §4.1 but is also absent from the catalogue). Add these three counters to the catalogue. This is a condition rather than a blocking issue because the alert table does reference them, making operator intent visible; but without a catalogue entry an implementer has no authoritative definition.

6. **Catalogue gap / requirements.md — no snapshot latency metrics in the catalogue.** The architecture §3.8 snapshot diagram explicitly calls out `matching.snapshot.serialize.ns` and `matching.snapshot.io.ns`, and references `matching.snapshot.skips.total`. These three metrics are mentioned in the architecture document but do not appear anywhere in the requirements.md metric catalogue. The alert table in design.md references `snapshot.skips.total` (different prefix from `matching.snapshot.skips.total` used in the architecture). Add all three to the catalogue and resolve the prefix inconsistency (`snapshot.skips.total` vs `matching.snapshot.skips.total`).

7. **Catalogue gap / design.md event catalogue — no `STOP_TRIGGERED` event.** Feature 007 requires that a stop order transitions through `TRIGGERED_PENDING` and emits an `ExecType=New` re-entry acknowledgement. The event catalogue has no structured event for this transition. An operator looking at the log cannot distinguish "stop order accepted and still resting" from "stop order triggered and re-entered the book" without comparing two `ORDER_NEW` events by their `execType`/`orderType` fields. Add a `STOP_TRIGGERED` event (Level: INFO, Thread: session, Description: Stop order trigger condition met; synthetic re-entry ExecType=New enqueued) to the event catalogue.

8. **Catalogue gap / design.md event catalogue — no auction lifecycle events.** Feature 016 defines OPENING_AUCTION, INTRADAY_AUCTION (with collection and uncrossing sub-phases), and CLOSING_AUCTION transitions. The event catalogue contains `MARKET_OPEN` and `MARKET_CLOSE` (which correspond to the `CONTINUOUS` / `CLOSED` transitions), but no events for `AUCTION_OPEN` (collection phase start), `AUCTION_UNCROSS` (uncrossing completed with fills produced), or `AUCTION_NO_CROSS` (uncrossing with no executable volume per Rule AU-5). Without these, the audit trail for call-auction phases has a gap: operators cannot confirm that the opening or closing auction ran and at what price. Add `AUCTION_OPEN`, `AUCTION_UNCROSS` (with `instId`, `lastPx`, fill count fields), and `AUCTION_NO_CROSS` to the event catalogue.

9. **Catalogue gap / design.md event catalogue — no events for sequencer connection drop and recovery.** Architecture §3.7.4 and §3.9 describe the standby promotion flow and the session layer's behaviour when the sequencer becomes unreachable. There is no structured log event for `SEQUENCER_DISCONNECTED` or `SEQUENCER_RECONNECTED`. Without these, an operator who observes elevated rejection rates cannot distinguish "sequencer unavailable" from a pre-trade rule causing mass rejections. Add these two events to the event catalogue.

10. **Catalogue gap / design.md event catalogue — no events for recovery milestones.** The architecture §3.9 recovery diagram notes the matching layer signals `RECOVERED` and the FIX acceptor gate opens. Neither milestone is in the event catalogue. These are critical startup events — without them an operator monitoring a restarting process cannot determine whether it is still replaying the log or ready to accept orders. Add `MATCHING_RECOVERED` (Info, matching-coordinator thread) and `SESSION_ACCEPTOR_OPEN` (Info, session thread) to the event catalogue.

11. **Rejection code catalogue — missing codes for P-AGG-1 (aggressiveness), P-PEG-1/2/3/4 (peg validation), Q-4 (MinQty), Q-5 (DisplayQty), and P-4 (positive price guard).** Feature 004's validation order table documents rejections for these rules. The `rejCode` catalogue has no corresponding tokens. An operator looking at `ORDER_REJECTED` events tagged with `rejCode` will see no code for these rejection paths, making per-rule rejection metrics in log-based monitoring impossible. Add: `AGGRESSIVENESS`, `PEG_NOT_SUPPORTED`, `PEG_TYPE_INVALID`, `PEG_OFFSET_TICK`, `PEG_TIF_INVALID`, `MIN_FILL_QTY`, `DISPLAY_QTY`, `POSITIVE_PRICE` to the rejection code catalogue. Also clarify T-4 coverage: GTD expiry at submission time has no `rejCode`; add `GTD_EXPIRY` or document that `TRANSACT_TIME` subsumes it.

12. **Alert rules / design.md — no alert for standby replication lag.** The architecture §3.9 notes "standby lag monitored and alertable" for both the matching standby and the market data standby. No corresponding alert rule exists in design.md for Topology B/C standby lag exceeding a threshold. Without this alert, an operator cannot detect a degraded standby before a failover is attempted. Add an alert rule: `matching.standby.lag.sequences > threshold-warn` triggers a warning page; `> threshold-critical` (close to lease TTL × replay throughput) triggers an immediate page.

13. **Alert rules / design.md — "sustained" for `queue.inbound.overflow` is undefined.** The threshold "sustained > 0" is intentionally softer than the outbound queue's `> 0` threshold, but "sustained" is not defined (duration window or consecutive reading count). Add a concrete definition such as "non-zero for 3 or more consecutive reporting intervals" to allow alert rule implementation and to reduce false positives during load bursts.

---

## Naming Findings

| Metric | Issue | Recommended Fix |
|--------|-------|-----------------|
| `matching.command.latency.sample_count` | Underscore in segment violates dot-only convention used by all other metrics | Rename to `matching.command.latency.sample.count` |
| `book.open_orders`, `book.stop_orders`, `book.bid_levels`, `book.ask_levels` | Underscores in segments; inconsistent with `matching.*` and `session.*` naming | Rename using dots: `book.open.orders`, `book.stop.orders`, `book.bid.levels`, `book.ask.levels` |
| `book.trade_volume.total`, `book.trade_notional.total` | Same underscore inconsistency | Rename to `book.trade.volume.total`, `book.trade.notional.total` |
| `queue.mpsc.highwater` | Reports all-time maximum since startup (monotonically non-decreasing), typed as Gauge; Prometheus convention names running-maximum-since-startup metrics as Counters | Retype as Counter, rename to `queue.mpsc.highwater.total`, or explicitly document it as a running-maximum Gauge with per-window semantics |
| `snapshot.skips.total` (alert table) vs `matching.snapshot.skips.total` (architecture) | Inconsistent prefix between design.md and architecture.md | Align on `matching.snapshot.skips.total` to keep all matching-layer metrics under the `matching.*` prefix |

Counter naming (`*.total` suffix): all existing counter names correctly carry `.total`. No violations found.

Unit suffix on latency metrics: `matching.command.latency.{min,max,mean}.ns` all correctly carry `.ns`. No violations found.

Subsystem separator consistency: the `matching.*`, `session.*`, `queue.*`, and `jvm.*` subsystems all use dot separators correctly. The `book.*` subsystem is the sole exception (underscore-in-segment issue noted above). No abbreviations (`cmd`, `rcvd`) are used; naming is appropriately verbose.

---

## Cardinality Assessment

**`instrumentId`:** Bounded by `market.instruments[]` configuration. For a typical exchange with 100–1,000 instruments, the per-instrument metrics produce 100–1,000 time-series per `instrumentId`-tagged metric. The book-state catalogue has 6 such metrics, producing at most 6,000 time-series. Well within Prometheus cardinality limits. No compound tag pairing of `instrumentId × sessionId` exists in the current catalogue. Assessment: safe.

**`threadId`:** Bounded by `market.sharding.shard-count`. At typical shard counts (1–16), `threadId` cardinality is negligible. Assessment: safe; document the bound in requirements.md for completeness.

**`sessionId`:** This is the highest-cardinality tag. The `session` field in structured logs is defined as `SenderCompID` (a stable FIX identity). If `sessionId` in metric tags is also `SenderCompID`, cardinality is bounded by the number of configured participants (typically 10–200 for a single venue). However, Rule O-06 does not explicitly state this. If `sessionId` is instead a per-TCP-connection integer, it grows unboundedly in a long-running Prometheus TSDB as sessions reconnect. Assessment: potentially unsafe if not tied to `SenderCompID`; requires clarification (Condition 4).

**Compound cardinality:** No metric in the current catalogue carries both `instrumentId` and `sessionId`. Assessment: no compound cardinality risk.

---

## Catalogue Gaps

### Missing Metrics

| Metric | Operational Impact | Priority |
|--------|--------------------|----------|
| `queue.outbound.overflow.total` (Counter, `sessionId`) | Referenced by alert rules but absent from catalogue; operator cannot build dashboards on a named metric | High |
| `queue.inbound.overflow.total` (Counter, `threadId`) | Same; referenced in alert table without catalogue entry | High |
| `queue.rfq.overflow.total` (Counter, `threadId`) | Architecture §4.1 defines it; absent from catalogue | Medium |
| `matching.snapshot.serialize.ns` (Gauge, `threadId`) | Architecture §3.8 names it; absent from catalogue; operator cannot monitor snapshot serialization cost | Medium |
| `matching.snapshot.io.ns` (Gauge, `threadId`) | Same | Medium |
| `matching.snapshot.skips.total` (Counter, `threadId`) | Alert table references it without catalogue entry; needed for the alert rule to be implementable | High |
| `matching.standby.lag.sequences` (Gauge, `shardId`) | Architecture states standby lag is "monitored and alertable"; no metric exists; operator cannot detect degraded standby before failover | High — operational blind spot in Topology B/C |
| `matching.stop.triggered.total` (Counter, `threadId`) | No per-event count of triggered stops; operator cannot detect abnormal stop cascade frequency | Medium |
| `matching.stop.cascade.depth.max` (Gauge, `threadId`) | No signal for worst-case cascade depth per drain cycle; operator cannot confirm N-01 latency budget compliance from metrics | Medium |
| `session.cod.cancellations.total` (Counter, `sessionId`) | `COD_CANCEL_ALL` is logged but not counted as a metric; operator cannot alert on mass-disconnect events without log parsing | Low–Medium |
| `rfq.opened.total`, `rfq.executed.total`, `rfq.expired.total`, `rfq.cancelled.total`, `rfq.rejected.total` | Event catalogue covers RFQ lifecycle in structured logs; no counters for dashboard-level RFQ volume monitoring | Low |

### Missing Structured Log Events

| Event | Operational Impact | Priority |
|-------|--------------------|----------|
| `STOP_TRIGGERED` | Without it, a triggered stop is indistinguishable from a fresh order acceptance in the log; audit trail gap for stop order lifecycle | High |
| `AUCTION_OPEN`, `AUCTION_UNCROSS`, `AUCTION_NO_CROSS` | No audit trail for call auction phases; operators cannot confirm auction price or that the uncrossing ran | High |
| `SEQUENCER_DISCONNECTED`, `SEQUENCER_RECONNECTED` | Operator cannot distinguish sequencer outage from other rejection causes during an incident | High — operational blind spot in Topology B/C |
| `MATCHING_RECOVERED` | No log evidence of when matching layer is ready; operators must infer from absence of rejections | Medium |
| `SESSION_ACCEPTOR_OPEN` | No log evidence of when FIX gate opens after recovery | Medium |
| Rate-limit window reset | MiFID II RTS 6 audit relevance; current design has `RATE_LIMIT_HIT` but no event when the OTR window resets for a participant | Low (Feature 027 scope) |
| Admin action operator identity on `INSTRUMENT_HALTED` / `INSTRUMENT_SUSPENDED` | Events exist but `operatorId` field is not listed in the business event field schema | Low |

---

## Rejection Code Audit

| Rule | Rejection Scenario | `rejCode` in Catalogue | Status |
|------|--------------------|------------------------|--------|
| P-1 | Tick size | `TICK_SIZE` | Covered |
| P-2 | Absolute price bounds | `PRICE_BOUNDS` | Covered |
| P-3 | Price band | `PRICE_BAND` | Covered |
| P-4 | Positive price guard | None | **Missing** — add `POSITIVE_PRICE` |
| P-AGG-1 | Aggressiveness | None | **Missing** — add `AGGRESSIVENESS` |
| P-PEG-1 | Peg not supported | None | **Missing** — add `PEG_NOT_SUPPORTED` |
| P-PEG-2 | Peg type invalid | None | **Missing** — add `PEG_TYPE_INVALID` |
| P-PEG-3 | Peg offset tick | None | **Missing** — add `PEG_OFFSET_TICK` |
| P-PEG-4 | Peg TIF invalid | None | **Missing** — add `PEG_TIF_INVALID` |
| Q-1 | Min quantity | `QTY_MIN` | Covered |
| Q-2 | Max quantity | `QTY_MAX` | Covered |
| Q-3 | Lot size | `LOT_SIZE` | Covered |
| Q-4 | MinQty > OrderQty | None | **Missing** — add `MIN_FILL_QTY` |
| Q-5 | DisplayQty invalid | None | **Missing** — add `DISPLAY_QTY` |
| T-1/T-2 | TransactTime | `TRANSACT_TIME` | Covered |
| T-3 | Trading hours | `TRADING_HOURS` | Covered |
| T-4 | GTD expiry at submission | None explicit | **Unclear** — add `GTD_EXPIRY` or document `TRANSACT_TIME` subsumes it |
| TM-1 | Trading mode | `TRADING_PHASE` | Covered |
| I-1 | Instrument state | `INSTRUMENT_STATE` | Covered |
| I-2 | Market phase / order type | `TRADING_PHASE` | Covered |
| A-1 | Participant suspended | `PARTICIPANT_SUSPENDED` | Covered |
| A-2 | Symbol not authorized | `SYMBOL_NOT_AUTHORIZED` | Covered |
| D-1 | Duplicate ClOrdID | `DUPLICATE_CLORDID` | Covered |
| R-1 / R-1F | Rate limit | `RATE_LIMIT` | Covered |
| R-2 | Max resting orders | `MAX_RESTING_ORDERS` | Covered |
| N-1 | Notional cap | `NOTIONAL_CAP` | Covered |
| N-2 / N-2F | Open exposure | `OPEN_EXPOSURE` | Covered |
| N-3 | Position limit | `POSITION_LIMIT` | Covered |
| N-4 | Daily volume/notional | `DAILY_VOLUME` / `DAILY_NOTIONAL` | Covered |
| C-1 | Stop price sanity | `STOP_PRICE_SANITY` | Covered |
| SS-1 | Short sell locate | `SHORT_SELL_LOCATE` | Covered |
| SS-2 | SSR price test | `SSR_RESTRICTION` | Covered |
| WT-1 | Wash trade | `WASH_TRADE` | Covered |
| Internal | Pool exhausted | `POOL_EXHAUSTED` | Covered — correctly distinguished from business rules |
| Internal | Unknown order | `UNKNOWN_ORDER` | Covered |

**Phantom codes:** None found. Every `rejCode` entry in the catalogue corresponds to a documented rule.

**Summary:** 8 business-rule rejection paths have no `rejCode` (P-4, P-AGG-1, four P-PEG rules, Q-4, Q-5). `ORDER_REJECTED` events for these rules will carry a blank `rejCode`, defeating structured rejection analysis.

---

## Alert Rule Assessment

| Failure Mode | Alert Exists? | Notes |
|-------------|---------------|-------|
| Outbound queue overflow | Yes (`queue.outbound.overflow > 0`) | Threshold is correct; any overflow terminates a session |
| Inbound queue saturation | Yes (`queue.inbound.overflow` sustained > 0) | "Sustained" is undefined — Condition 13 |
| Pool exhaustion | Yes (`pool.exhausted > 0`) | Correct |
| Snapshot skip threshold | Yes (`snapshot.skips.total > consecutive-skip-limit`) | Threshold references config key; appropriate |
| Standby replication lag | **No** | Blind spot for Topology B/C; architecture calls it "alertable" but no rule defined |
| Sequencer connection drop | **No** | No metric for session layer's sequencer connection state |
| Sustained GC pause > latency budget | **No** | `jvm.gc.pause` collected but no alert rule references it |
| `matching.errors.total > 0` | **No** | Counter is in the catalogue but absent from alert table |

**Threshold correctness:** `queue.outbound.overflow > 0` is correct and rationale is documented. `pool.exhausted > 0` is correct. `snapshot.skips.total > market.persistence.snapshot-max-consecutive-skips` correctly references the config key. `queue.inbound.overflow` "sustained" qualifier is correct in intent but operationally ambiguous without a time window.

**False positive risk:** `queue.inbound.overflow` alert could fire at market open bursts. The "sustained" qualifier acknowledges this implicitly but provides no mechanism for suppression during warm-up. `pool.exhausted > 0` could fire once during load testing — consider an inhibit label or time-window comment.

**Routing mechanism:** Alert table states "immediate on-call page" but no routing mechanism is specified. This is acceptable for a system-design document — add an explicit note that alert routing (AlertManager, PagerDuty, etc.) is an operator deployment responsibility out of scope for this document.

---

## Design-Level Recommendations

**To `requirements.md` metric catalogue:**
1. Add `queue.outbound.overflow.total` (Counter, `sessionId`), `queue.inbound.overflow.total` (Counter, `threadId`), `queue.rfq.overflow.total` (Counter, `threadId`) to the Queue Health section.
2. Add `matching.snapshot.serialize.ns` (Gauge, `threadId`), `matching.snapshot.io.ns` (Gauge, `threadId`), `matching.snapshot.skips.total` (Counter, `threadId`) to a new "Persistence" section.
3. Add `matching.standby.lag.sequences` (Gauge, `shardId`) to a new "HA / Replication" section (Topology B/C only; zero in Topology A).
4. Add `matching.stop.triggered.total` (Counter, `threadId`) and `matching.stop.cascade.depth.max` (Gauge, `threadId`) to the Throughput section.
5. Explicitly define `sessionId` as equal to `SenderCompID` in Rule O-06.
6. Rename `book.*` metrics to remove underscores; rename `matching.command.latency.sample_count` to `matching.command.latency.sample.count`.

**To `design.md` event catalogue:**
7. Add `STOP_TRIGGERED` event (Level: INFO, Thread: session, Fields: `instId`, `orderId`, `clOrdId`, `stopPx`, `side`).
8. Add `AUCTION_OPEN`, `AUCTION_UNCROSS` (Fields: `instId`, `lastPx`, fill count), `AUCTION_NO_CROSS` (Fields: `instId`) events.
9. Add `SEQUENCER_DISCONNECTED` and `SEQUENCER_RECONNECTED` events (Level: WARN/INFO, Thread: session, Fields: `shardId`).
10. Add `MATCHING_RECOVERED` (Level: INFO, Thread: matching-coordinator, Fields: `snapshotSeqNo`, `replayCount`) and `SESSION_ACCEPTOR_OPEN` (Level: INFO, Thread: session).

**To `design.md` rejection code catalogue:**
11. Add `POSITIVE_PRICE`, `AGGRESSIVENESS`, `PEG_NOT_SUPPORTED`, `PEG_TYPE_INVALID`, `PEG_OFFSET_TICK`, `PEG_TIF_INVALID`, `MIN_FILL_QTY`, `DISPLAY_QTY`. Clarify T-4: add `GTD_EXPIRY` or document `TRANSACT_TIME` subsumes it.

**To `design.md` alert rules:**
12. Add alert: `matching.standby.lag.sequences > warn_threshold` for a warning; `> critical_threshold` for an immediate page. Topology B/C only.
13. Add alert: `matching.errors.total > 0` sustained for an immediate page.
14. Define "sustained" for `queue.inbound.overflow` as a concrete count (e.g., 3 consecutive reporting intervals).
15. Add a note documenting that alert routing is an operator deployment responsibility and out of scope for this document.
