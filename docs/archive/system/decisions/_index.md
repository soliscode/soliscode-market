# docs/system/decisions/

Architectural Decision Records (ADRs). Each file states the decision, its rationale, consequences, and the Java implementation pointers.

| File | Decision |
|------|----------|
| [001-layer-decoupling.md](001-layer-decoupling.md) | Layers communicate only through `Transport<C,E>`; no compile-time dependency between session, matching, market-data, and audit layers |
| [002-matching-concurrency.md](002-matching-concurrency.md) | One `InstrumentProcessor` thread owns each instrument's order book; no locking on matching data structures |
| [003-matching-engine-design.md](003-matching-engine-design.md) | CLOB with price-time priority; SortedLongKeyMap-backed bid/ask; `MatchingCommand` carries only matching-critical fields (~64 bytes SBE) |
| [004-transport-and-codec.md](004-transport-and-codec.md) | Pluggable `Transport`/`Codec` interfaces; SBE for binary (topology B/C), direct object refs for in-process (topology A) |
| [005-persistence-recovery.md](005-persistence-recovery.md) | Chronicle Queue `DurableTransport` wraps command/event streams; snapshot + watermark replay for crash recovery |
| [006-observability.md](006-observability.md) | Agrona `CountersManager` (off-heap, allocation-free) for hot-path counters; Micrometer bridge to Prometheus/StatsD |
| [007-market-data.md](007-market-data.md) | Server-wide configurable depth (`market.market-data.depth`); variable `BookChanged` format; `DepthCache` pre-allocated at startup |
| [008-session-layer-design.md](008-session-layer-design.md) | QuickFIX/J for FIX 4.4 session management; `OrderContextStore` holds session context keyed by orderId; orderId encodes sessionId in upper 16 bits |
| [009-rfq-design.md](009-rfq-design.md) | RFQ engine is a separate deployable (`market-rfq`) using `Transport<RfqCommand, RfqEvent>`; fully isolated from the CLOB; three pluggable strategy interfaces for window, selection, and anonymization |
| [010-sequencer.md](010-sequencer.md) | Dedicated Sequencer process between session and matching layers; sole writer of durable command log; single authority on command ordering |
| [011-lease-management.md](011-lease-management.md) | Pluggable `LeaseManager` interface for matching-layer and RFQ-layer primary/standby leases; `InMemoryLeaseManager` (Topology A) and `EtcdLeaseManager` (Topology B/C) |
| [012-reference-price-persistence.md](012-reference-price-persistence.md) | Persist per-instrument last-trade reference prices at shutdown/market close; reload into `LastTradePriceCache` at startup; terminal action is REJECT when no reference available |
