# Electronic Market — Deployment View

> Topologies, infrastructure mapping, and operational concerns. For Java class names and implementation details, see [../../tech-design/reference/java-conventions.md](../../tech-design/reference/java-conventions.md) and [../../tech-design/reference/framework-patterns.md](../../tech-design/reference/framework-patterns.md).

---

## 1. Deployment Topologies

Three topologies are supported, all running the same code — selected entirely by configuration:

### Topology A — Single Process

All layers in one process; in-process transport (no encoding). No persistence. The sequencer is embedded in-process as a trivial sequence-number counter with no separate thread and no durable log. Intended for development, testing, and simulation — not for high-performance production.

**Allocation constraints in Topology A:** N-03 (allocation-free critical path) does not apply. Because all layers share a single JVM, the critical path inherits the allocation profile of the weakest component (session layer, pre-trade validation, QuickFIX/J). Normal Java application GC behaviour is expected. Allocation-free optimizations in the matching engine (pooled `OrderEntry`, pooled `ArrayDeque`, `SortedLongKeyMap`) are retained on a best-effort basis — they reduce GC pressure but cannot eliminate it, since surrounding layers allocate freely. No GC-tuning NFRs target Topology A.

**Characteristics:**
- All components in one process
- No persistence, no separate sequencer thread
- Development, testing, and simulation only

### Topology B — Multi-Process, Single Machine

Session, Sequencer, and Matching each run in their own process; socket or high-performance shared-memory transport connects them. The sequencer owns the durable command log. Persistence active. An active-passive standby matching process continuously tails the same sequencer log, staying warm for zero-downtime handoff. The sequencer itself may also have an active-passive standby; its failover is simpler because it carries no order book state.

**Characteristics:**
- Each layer in its own process on a single machine
- Socket or high-performance shared-memory transport
- Persistence active, durable command log
- Active-passive standby for matching layer

### Topology C — Multi-Machine

Session, Sequencer, Matching, and market-data processes may run on different hosts; socket or high-performance network transport connects them. Multiple session-layer instances may run in parallel and route commands to the correct sequencer (and thus matching) process by instrument-shard assignment in config. As in Topology B, each matching process runs with an active-passive standby that continuously tails the sequencer log.

**Characteristics:**
- Processes distributed across multiple hosts
- Socket or high-performance network transport
- Multiple session-layer instances with shard routing
- Active-passive standby for matching layer

### Instrument Partitioning

Multiple matching processes may run in parallel, each owning a disjoint set of instruments. The instrument-to-process assignment is static and defined in config. Adding a second matching process for additional instruments requires only a config change — no code changes.

### Topology B vs. C Differences

| Aspect | Topology B (single machine) | Topology C (multi-machine) |
|--------|----------------------------|---------------------------|
| Session-to-Sequencer transport | Shared memory (MPSC queue) | Socket or Aeron UDP |
| Sequencer log access | Memory-mapped file (same filesystem) | Network-attached or replicated |
| BookChanged transport | Chronicle Queue (page-cache, no fsync) | Aeron multicast |
| etcd | Single-node local | 3-node cluster |
| Session Layer instances | 1 | N (shard-routing via SessionDispatcher) |
| Matching shards | 1+ (same machine) | 1+ (distributed across hosts) |

### Deployment Terms

| Term | Definition |
|------|------------|
| Topology A | Single process — all layers in one JVM |
| Topology B | Multi-process, single machine — each layer in its own process |
| Topology C | Multi-machine — processes distributed across hosts |
| Matching shard | A set of instruments owned by one matching process + sequencer pair |
| Warm standby | A standby process that continuously tails the sequencer log, staying ready for handoff |
| Lease | An etcd TTL lease used to coordinate primary/standby roles |
| Fencing token | A monotonically increasing token associated with the lease, used to prevent split-brain |

---

## 2. Process Map (Topology B/C)

All processes shown below run in Topology B (single machine) and Topology C (multi-machine). Dashed borders indicate optional processes. Solid arrows are hot-path data flows, dashed arrows are off-critical-path or control flows.

```mermaid
graph TD
    subgraph clients["External"]
        FC1["FIX Client 1\n(order entry)"]
        FC2["FIX Client 2\n(order entry)"]
        D1["Dealer 1\n(RFQ, FIX 4.4)"]
        D2["Dealer 2\n(RFQ, FIX 4.4)"]
        SUB["Market Data\nSubscribers"]
    end

    subgraph sessionProcess["Session Layer Process"]
        direction TB
        OE["Order-Entry Threads\n(one per FIX session)"]
        RFQPort["RFQ Session Threads\n(one per FIX session)"]
        MDPort["Market-Data Session Threads\n(FIX acceptor, port B)"]
        OCStore["OrderContextStore\n(Chronicle Queue log)"]
        GTD["GTD Expiry Monitor"]
        QFJ["QuickFIX/J\n(session state, seq nums)"]
        RefPx["ReferencePriceStore"]
    end

    subgraph seqProcess["Sequencer Process (per matching shard)"]
        direction TB
        SEQ["SequencerProcessor\n(single-threaded)"]
        CmdLog["Chronicle Queue\nCommand Log"]
        SeqNumStore["SequenceNumberStore"]
    end

    subgraph seqStandby["Sequencer Standby Process"]
        direction TB
        SEQSBY["SequencerProcessor\n(standby, tails log)"]
    end

    subgraph rfqSeqProcess["RFQ Sequencer Process"]
        direction TB
        RFQSEQ["RFQ SequencerProcessor\n(single-threaded)"]
        RFQLog["Chronicle Queue\nRFQ Command Log"]
    end

    subgraph matchPrimary["Matching Layer Process (primary)"]
        direction TB
        MT["Matching Thread Pool\n(fixed size, instrument-pinned)"]
        OM["OrderManager\n+ MatchingEngine (per instrument)"]
        SL["StopList\n(per instrument)"]
        EvtLog["Chronicle Queue\nEvent Log"]
        BCLog["Chronicle Queue\nBookChanged Log"]
        SnapW["SnapshotWriter\n(periodic background)"]
        WM["WatermarkStore"]
        Counters["Agrona Counters\n(off-heap metrics)"]
    end

    subgraph matchStandby["Matching Layer Process (standby)"]
        direction TB
        MTSBY["Matching Thread Pool\n(tails sequencer log)"]
        OMSBY["OrderManager\n+ MatchingEngine (replica)"]
    end

    subgraph rfqPrimary["RFQ Engine Process (primary)"]
        direction TB
        RFQE["RFQ Command Consumer\n(single-threaded)"]
        RFQProc["RfqProcessor\n+ RfqRegistry"]
        RFQT["RFQ Timer Thread\n(window close, quote expiry)"]
    end

    subgraph rfqStandby["RFQ Engine Process (standby)"]
        direction TB
        RFQESBY["RFQ Command Consumer\n(tails RFQ log, discards events)"]
    end

    subgraph mdPrimary["Market Data Process (primary)"]
        direction TB
        MDC["Market Data Consumer\n(single-threaded)"]
        DC["DepthCache\n(per instrument)"]
        SnapPub["SnapshotPublisher"]
    end

    subgraph mdStandby["Market Data Process (standby)"]
        direction TB
        MDCSBY["Market Data Consumer\n(tails BookChanged, builds DepthCache)"]
        DCSBY["DepthCache\n(replica, no publishing)"]
    end

    subgraph auditProcess["Audit Layer Process"]
        direction TB
        AEC["AuditEventConsumer\n(one tailer per shard)"]
        TRW["TradeRecordWriter"]
        AWM["AuditEventLogWatermark\n(per shard)"]
    end

    subgraph etcdCluster["etcd Cluster"]
        ETCD["Lease Manager\n(TTL leases + fencing tokens)"]
    end

    subgraph metricsOpt["Metrics Export (optional)"]
        MR["MetricsReporter\n(background thread)"]
        PROM["Prometheus\n(/actuator/prometheus)"]
        STATSD["StatsD\n(UDP push)"]
    end

    subgraph sinkOpt["Time-Series Sink (optional)"]
        SINK["SinkThread\n+ BatchingTimeSeriesSink"]
        TSDB["QuestDB / TimescaleDB / InfluxDB"]
    end

    %% Client connections
    FC1 -->|"FIX 4.4"| OE
    FC2 -->|"FIX 4.4"| OE
    D1 -->|"FIX 4.4"| RFQPort
    D2 -->|"FIX 4.4"| RFQPort
    SUB -->|"FIX 4.4"| MDPort

    %% Session to Sequencer (hot path)
    OE -->|"MPSC queue"| SEQ
    GTD -->|"MPSC queue"| SEQ
    RFQPort -->|"MPSC queue"| RFQSEQ

    %% Sequencer internals
    SEQ --> CmdLog
    SEQ --> SeqNumStore
    RFQSEQ --> RFQLog

    %% Sequencer standby
    CmdLog -.->|"tails log"| SEQSBY

    %% Sequencer to Matching (hot path)
    CmdLog -->|"SequencerLogTransport\n(tailer)"| MT
    CmdLog -.->|"SequencerLogTransport\n(tailer)"| MTSBY

    %% RFQ Sequencer to RFQ Engine
    RFQLog -->|"SequencerLogTransport\n(tailer)"| RFQE
    RFQLog -.->|"SequencerLogTransport\n(tailer)"| RFQESBY

    %% Matching internals
    MT --> OM
    OM --> SL
    MT --> EvtLog
    MT --> BCLog

    %% Matching to Session (hot path return)
    MT -->|"SPSC queues\n(per session)"| OE

    %% RFQ Engine to Matching (cross trade)
    RFQE -->|"MPSC queue\n(cross-trade command)"| SEQ
    RFQE -->|"SPSC queues"| RFQPort

    %% Matching to Market Data
    BCLog -->|"BookChangedLogTransport\n(tailer)"| MDC
    BCLog -.->|"BookChangedLogTransport\n(tailer)"| MDCSBY

    %% Market Data internals
    MDC --> DC
    DC --> SnapPub
    SnapPub -->|"FIX snapshots"| MDPort

    %% Matching to Audit
    EvtLog -->|"Chronicle Queue\n(tailer per shard)"| AEC
    AEC --> TRW
    AEC --> AWM

    %% Snapshots
    SnapW -.->|"periodic snapshots"| MT

    %% Lease coordination
    ETCD -.->|"matching lease"| matchPrimary
    ETCD -.->|"matching lease"| matchStandby
    ETCD -.->|"RFQ lease"| rfqPrimary
    ETCD -.->|"RFQ lease"| rfqStandby
    ETCD -.->|"market-data lease"| mdPrimary
    ETCD -.->|"market-data lease"| mdStandby

    %% Metrics
    Counters -.->|"volatile reads"| MR
    MR -.-> PROM
    MR -.-> STATSD

    %% Time-series sink
    MDC -.->|"SPSC queue"| SINK
    SINK -.-> TSDB

    %% Session internals
    OE --> OCStore
    OE --> QFJ
    OE --> RefPx
```

### Process Inventory

| # | Process | Instances | HA Strategy | Lease Required |
|---|---------|-----------|-------------|----------------|
| 1 | **Session Layer** | 1 (Topo B), N (Topo C, per-shard routing) | Fast restart + event-log catch-up | No |
| 2 | **Sequencer** | 1 per matching shard | Active-passive standby (simple: no order book state) | Yes (etcd) |
| 3 | **Sequencer Standby** | 1 per matching shard | Tails same Chronicle Queue log | Yes (etcd) |
| 4 | **Matching Layer (primary)** | 1 per matching shard | Active-passive with warm standby | Yes (etcd) |
| 5 | **Matching Layer (standby)** | 1 per matching shard | Tails sequencer log, stays warm | Yes (etcd) |
| 6 | **RFQ Sequencer** | 1 (independent of matching sequencer) | Same pattern as matching sequencer | Yes (etcd) |
| 7 | **RFQ Engine (primary)** | 1 | Active-passive with warm standby | Yes (etcd) |
| 8 | **RFQ Engine (standby)** | 1 | Tails RFQ sequencer log | Yes (etcd) |
| 9 | **Market Data (primary)** | 1 | Active-passive with warm standby | Yes (etcd) |
| 10 | **Market Data (standby)** | 1 | Tails BookChanged log, builds DepthCache | Yes (etcd) |
| 11 | **Audit Layer** | 1 | Watermark-based catch-up (no standby) | No |
| 12 | **etcd** | 1 (Topo B), 3 (Topo C cluster) | Built-in Raft consensus | N/A |

Optional sidecar processes (run within an existing process, not separate):

| Process | Runs In | Notes |
|---------|---------|-------|
| MetricsReporter | Matching Layer (primary) | Background thread, reads Agrona counters, bridges to Micrometer |
| Prometheus endpoint | market-app (Actuator) | `/actuator/prometheus` served by Reactor Netty |
| StatsD push | market-app (Actuator) | UDP datagrams at configured interval |
| SinkThread | Market Data (primary) | Async SPSC queue to time-series database |

### Inter-Process Communication

| From | To | Transport | Protocol |
|------|----|-----------|----------|
| FIX Clients | Session Layer | TCP socket | FIX 4.4 |
| Session Layer | Sequencer | MPSC queue (Topo B shared memory) or Socket/Aeron (Topo C) | SBE-encoded MatchingCommand |
| Sequencer | Matching Layer | Chronicle Queue (memory-mapped log) | SequencedCommand (SBE + seq#) |
| Matching Layer | Session Layer | SPSC queue (Topo B) or Socket/Aeron (Topo C) | MatchingEvent (SBE) |
| Matching Layer | Market Data | Chronicle Queue log (Topo B) or Aeron multicast (Topo C) | BookChanged event |
| Matching Layer | Audit Layer | Chronicle Queue event log (tailer) | MatchingEvent |
| Session Layer (RFQ) | RFQ Sequencer | MPSC queue or Socket/Aeron | RfqCommand (SBE) |
| RFQ Sequencer | RFQ Engine | Chronicle Queue (memory-mapped log) | SequencedRfqCommand |
| RFQ Engine | Sequencer | MPSC queue or Socket/Aeron | MatchingCommand (cross-trade) |
| RFQ Engine | Session Layer | SPSC queue or Socket/Aeron | RfqEvent |
| Market Data | Subscribers | TCP socket | FIX 4.4 (MarketDataSnapshot) |
| All lease holders | etcd | gRPC | TTL lease + fencing token |

---

## 3. Configuration

> Schema structure only (what keys exist and what they control). YAML/SQL examples and binding mechanics are in [../../tech-design/reference/framework-patterns.md](../../tech-design/reference/framework-patterns.md) and [../../tech-design/reference/build-and-test.md](../../tech-design/reference/build-and-test.md).

### 3.1 Bootstrap (always from file)

Always read from the static configuration file regardless of config source:

| Key | Type | Description |
|-----|------|-------------|
| `market.config.source` | enum | `YAML` or `JDBC` — selects where all `market.*` config is loaded from |
| `market.config.datasource.*` | block | Connection details for JDBC config source |
| `management.server.port` | integer | Dedicated management/metrics port |
| `management.metrics.export.*` | block | Prometheus and StatsD backend configuration |

### 3.2 Topology and Matching

| Key | Type | Description |
|-----|------|-------------|
| `market.topology` | enum | `SINGLE_PROCESS`, `MULTI_PROCESS_LOCAL`, `MULTI_MACHINE` |
| `market.matching.thread-count` | integer | Number of matching threads in the pool |
| `market.matching.cancel-replace-priority` | enum | `RESET_ON_ANY_CHANGE` or `PRESERVE_ON_DECREASE_ONLY` |
| `market.matching.self-match-prevention` | enum | `NONE`, `CANCEL_AGGRESSIVE`, `CANCEL_RESTING`, `CANCEL_BOTH` |
| `market.matching.self-match-prevention-key` | enum | `ACCOUNT` (default) or `FIRM`; selects whether SMP compares `accountId` or `firmId` on `MatchingCommand` |
| `market.matching.market-order-no-liquidity` | enum | `CANCEL`, `HOLD`, `REJECT_IF_EMPTY` |
| `market.matching.market-order-price-protection` | enum | `NONE`, `COLLAR` |
| `market.matching.market-order-collar.reference` | enum | `LAST_TRADE` or `BEST_OPPOSITE` |
| `market.matching.market-order-collar.width-bps` | integer ≥ 1 | Collar width in basis points; `0` is rejected at startup (see Rule R9) |
| `market.matching.order-state-pool-size` | integer | Pre-allocated `OrderState` object pool capacity per matching thread; defaults to `market.pre-trade.max-resting-orders` if absent |
| `market.matching.pool-exhaustion-policy` | enum | `REJECT` (reject order with `OrdRejReason=99`) or `ALLOCATE` (fall back to heap allocation with warning); default `REJECT` |
| `market.sharding.shard-count` | integer | Number of matching shards; each shard gets its own matching thread(s) and sequencer instance (Topology B/C); default `1` |

#### 3.2.1 Instrument-to-Shard Mapping

`SessionDispatcher` routes each command to the correct matching shard by instrument. The mapping is configured per-instrument via `shard-id` in the instrument config block (§3.5). If `shard-id` is absent, the instrument is assigned to shard `instrumentId % market.sharding.shard-count`.

### 3.3 Order Entry and Market Data

| Key | Type | Description |
|-----|------|-------------|
| `market.order-entry.port` | integer | FIX order-entry acceptor port |
| `market.order-entry.default-heartbeat-interval` | integer | Default heartbeat interval (seconds) |
| `market.market-data.port` | integer | FIX market-data acceptor port (separate from order entry) |
| `market.market-data.depth` | integer | Price levels per side in each snapshot; default 1 = top of book only; positive integer |
| `market.market-data.pool-size` | integer | Number of pre-allocated `DirectBuffer` entries in the per-instrument `BookChanged` buffer pool; must be ≥ 2; default `4` |
| `market.session.max-count` | integer | Maximum number of concurrent FIX session connections; absent = unlimited |
| `market.session.store-type` | enum | `FILE` or `MEMORY`; `FILE` required for Topology B/C message resend (gap-fill); default `FILE` |
| `market.session.store-path` | string | Directory for QFJ message store files (required when `store-type=FILE`) |
| `market.session.log-path` | string | Directory for QFJ session log files |
| `market.session.quiescence.min-quiet-seconds` | integer | Duration all quiescence conditions must hold before graceful shutdown is triggered; default 5 |
| `market.session.quiescence.max-wait-seconds` | integer | Maximum time to wait for quiescence; 0 = unlimited; default 300 |
| `market.session.quiescence.timeout-action` | enum | `ALERT` (emit alert and continue waiting) or `FORCE` (proceed with logout immediately after timeout); default `ALERT` |
| `market.session.reference-price.store-type` | enum | `NONE` (default), `FILE`, `JDBC`; selects reference price persistence backend; independent of `market.persistence.enabled`; active in all topologies |
| `market.session.reference-price.file-path` | string | File path for reference price storage (required when `store-type=FILE`); format: CSV with one row per instrument |

When `store-type=JDBC`, the existing `market.config.datasource.*` connection is reused; a Flyway migration adds the `market_reference_prices` table. Reference prices are persisted at market close and graceful shutdown, and loaded into `LastTradePriceCache` at startup before event-log catch-up (see §4 Crash Recovery). See [ADR 012](decisions/012-reference-price-persistence.md).

### 3.4 Pre-Trade Checks

All pre-trade check keys are optional unless noted. Absent = check disabled.

| Key | Type | Description |
|-----|------|-------------|
| `market.pre-trade.transact-time-max-age-seconds` | integer | Max staleness/skew in seconds for `TransactTime` (tag 60); absent = check disabled |
| `market.pre-trade.trading-hours.timezone` | string | Timezone identifier (e.g. `UTC`, `America/New_York`) |
| `market.pre-trade.trading-hours.open` | time | Daily open time (inclusive) |
| `market.pre-trade.trading-hours.close` | time | Daily close time (exclusive); triggers cancel-all for all resting orders |
| `market.pre-trade.market-phase-enforcement` | boolean | Enable order-type restrictions by trading phase (e.g. block market orders during pre-open); default `false` |
| `market.pre-trade.price-band.enabled` | boolean | Global price band check toggle |
| `market.pre-trade.price-band.reference` | enum | `LAST_TRADE` or `BEST_OPPOSITE` |
| `market.pre-trade.price-band.width-bps` | integer ≥ 1 | Band width in basis points; `0` is rejected at startup (see Rule P-3) |
| `market.pre-trade.max-resting-orders` | integer | Per-session cap on concurrently resting orders; also used as default for `market.matching.order-state-pool-size` |
| `market.pre-trade.rate-limit.orders-per-second` | integer | Per-session message rate limit (token bucket refill rate); absent = no limit |
| `market.pre-trade.rate-limit.burst` | integer | Token bucket burst allowance above the per-second rate; defaults to `orders-per-second` if absent |
| `market.pre-trade.max-order-notional` | long | Per-order notional cap (`price × qty`); may be overridden per-instrument; absent = no cap |
| `market.pre-trade.max-open-exposure` | long | Per-session cumulative resting notional cap; absent = no cap |
| `market.pre-trade.max-net-long-position` | long | Firm-level net long position limit (qty); absent = no limit |
| `market.pre-trade.max-net-short-position` | long | Firm-level net short position limit (qty, unsigned); absent = no limit |
| `market.pre-trade.max-gross-position` | long | Firm-level gross position limit (`longQty + shortQty`); absent = no limit |
| `market.pre-trade.max-daily-qty` | long | Firm-level daily traded quantity limit; reset at market open; absent = no limit |
| `market.pre-trade.max-daily-notional` | long | Firm-level daily traded notional limit; reset at market open; absent = no limit |
| `market.pre-trade.stop-price-sanity` | boolean | Validate stop prices are on the correct side of the last-trade price; default `false` |
| `market.pre-trade.short-sell-enforcement` | boolean | Require locate confirmation (`LocateReqd=N`) for short-sell orders; default `false` |
| `market.pre-trade.ssr-enforcement` | boolean | Enforce short sale restriction (uptick rule) when SSR is triggered for an instrument; default `false` |
| `market.pre-trade.firm-level-smp` | boolean | Enable firm-level wash trade prevention (cross-session same-firm SMP); default `false` |

### 3.5 Instruments

Per-instrument config (list); each instrument has the keys below, among others. Every key an instrument
may set, with its default, is in each release's settings list (`market-settings.json`, the `market.instruments`
entry's `fields`) and on its page, [settings.md](../../tech-design/reference/settings.md) (T-0354).

| Key | Type | Description |
|-----|------|-------------|
| `id` | integer | Internal instrument identifier |
| `symbol` | string | FIX symbol (tag 55) |
| `tick` | decimal string | Minimum price increment, e.g. `"0.01"`, at most 9 decimals; always required (ADR 046) |
| `lowest-price` | decimal string | Optional lower price bound |
| `highest-price` | decimal string | Optional upper price bound |
| `min-qty` | integer | Optional minimum order quantity |
| `max-qty` | integer | Optional maximum order quantity |
| `lot-size` | integer | Optional; 1 = no constraint |
| `price-band.*` | block | Optional per-instrument override of global price band settings |
| `shard` | integer | Matching shard that owns this instrument, `0`-indexed: the matching thread, taken modulo `market.matching.thread-count`, and with sharded matching clusters the cluster that matches it; default `0` |
| `trading-mode` | enum | `ORDER` (order entry only), `RFQ` (RFQ only), or `BOTH`; default `ORDER`, which refuses every QuoteRequest, so an RFQ instrument must set `RFQ` or `BOTH` |
| `rfq.quote-window-type` | enum | Per-instrument override of the global `market.rfq.quote-window.default-type`; omit to use global |
| `rfq.dealers` | list | Optional allowlist of `SenderCompID` values eligible to respond to RFQs for this instrument; omit = all `DEALER` participants eligible |

### 3.6 Sessions

Firm-nested session config (`market.firms[]`); each firm has a `name`, optional `id`, `smp-enabled`, and a nested `sessions[]` list. Per-session config:

| Key | Type | Description |
|-----|------|-------------|
| `target-comp-id` | string | FIX TargetCompID (participant identity) |
| `sender-comp-id` | string | Optional; overrides `market.sessions.acceptor-comp-id` |
| `heartbeat-interval` | integer | Overrides the global default |
| `cancel-on-disconnect` | boolean | Cancel all orders on logout |
| `allowed-instruments` | list or `"*"` | Permitted instrument symbols; `"*"` = all |
| `session-type` | string | `ORDER_ENTRY` (default), `DROP_COPY`, `MARKET_DATA`, `RFQ` |

Infrastructure sessions (`market.sessions.list[]`) use the same per-session schema with implicit firmId=0. The shared acceptor CompID is at `market.sessions.acceptor-comp-id`.

### 3.7 Transport and Codec

| Key | Type | Description |
|-----|------|-------------|
| `market.transport.type` | enum | `IN_PROCESS`, `SOCKET`, `HIGH_PERF` |
| `market.codec.type` | enum | `SBE` (production binary), `TEXT` (human-readable); ignored for `IN_PROCESS` |

### 3.8 Lease Management

Governs the matching-layer and RFQ-layer primary/standby lease in Topology B/C. Ignored in Topology A (lease is always held by the sole process).

| Key | Type | Description |
|-----|------|-------------|
| `market.lease.type` | enum | `IN_MEMORY` (Topology A) or `ETCD` (Topology B/C); defaults to `IN_MEMORY` when `market.topology = SINGLE_PROCESS`, `ETCD` otherwise |
| `market.lease.etcd.endpoints` | list | etcd endpoint URLs, e.g. `["http://localhost:2379"]`; single entry for Topology B, multiple for Topology C cluster |
| `market.lease.etcd.lease-key` | string | etcd key used for the lease, namespaced by shard, e.g. `market/matching/lease/shard-0` |
| `market.lease.etcd.ttl-seconds` | integer | Lease TTL; how long the standby waits before taking over after a primary crash; default 10 |
| `market.lease.etcd.heartbeat-interval-seconds` | integer | How often the primary renews the lease; must be ≤ `ttl-seconds / 2`; default 3 |
| `market.rfq.lease.etcd.lease-key` | string | **Not built: refused at start-up until RQ-10 (#310)** (T-0304). Separate etcd key for the RFQ-layer lease, e.g. `market/rfq/lease/shard-0`; independent of the matching-layer lease key |
| `market.market-data.lease.etcd.lease-key` | string | Separate etcd key for the market data layer lease, e.g. `market/market-data/lease`; independent of matching and RFQ lease keys |

### 3.9 Metrics, Persistence

| Key | Description |
|-----|-------------|
| `market.metrics.enabled` | Toggle all hot-path metrics and the reporting thread |
| `market.metrics.reporting-interval-seconds` | How often the metrics reporter runs |
| `market.metrics.latency-sample-rate` | Sample every Nth command for latency measurement |
| `market.metrics.latency-window-size` | Sliding-window size (number of samples) |
| `market.persistence.enabled` | Must be true for Topology B/C |
| `market.persistence.command-log-dir` | Directory for command log files |
| `market.persistence.event-log-dir` | Directory for event log files |
| `market.persistence.order-context-log-dir` | Directory for session-layer context log |
| `market.persistence.snapshot-dir` | Directory for order book snapshots |
| `market.persistence.snapshot-interval-seconds` | How often snapshots are taken |
| `market.persistence.audit-log-retention-days` | Independent retention for audit/event log |
| `market.market-data.book-changed-log-dir` | Directory for the `BookChanged` Chronicle Queue log (Topology B only; not applicable in Topology A or C) |

### 3.10 RFQ Engine

All `market.rfq.*` keys are ignored when RFQ is not enabled, except that start-up refuses the retired and unbuilt keys whether or not it is (T-0304). Feature 011 requirements, "Configuration", has every key as built.

| Key | Type | Description |
|-----|------|-------------|
| `market.rfq.enabled` | boolean | Legacy alias of `RFQ` in `market.features.quote-management`, which enables the RFQ engine; default `false`. RFQ runs on the order-entry sessions (ADR 047) |
| `market.rfq.fix-port` | — | **Retired by ADR 047**; refused at start-up (T-0304) |
| `market.rfq.quote-window.default-type` | enum | Default window strategy: `TIMER`, `MIN_DEALER`, `REQUESTER_CLOSE`, `FIRST_RESPONSE` |
| `market.rfq.quote-window.timer-seconds` | integer | Window duration for `TIMER` strategy (seconds) |
| `market.rfq.quote-window.max-timer-seconds` | integer | Hard cap on requester-supplied `ExpireTime` (tag 126); requester values above this are silently capped |
| `market.rfq.quote-window.min-timer-seconds` | integer | The shortest window a requester-supplied `ExpireTime` (tag 126) may give; closer values are raised to it, and the acknowledgement gives the close; default `0` (none), at most `max-timer-seconds` (T-0361) |
| `market.rfq.quote-window.min-dealers` | integer | Number of `ACTIVE_TRADEABLE` dealer quotes that trigger early window close for `MIN_DEALER` strategy; default 2 (`min-dealer-count` is refused at start-up) |
| `market.rfq.quote-type.require-dealer-specification` | boolean | If `true`, a `Quote` (35=S) omitting `QuoteType` (tag 537) is rejected; default `false` |
| `market.rfq.quote-type.default-value` | enum | Default `QuoteType` applied when absent and not required: `INDICATIVE` or `TRADEABLE`; default `TRADEABLE` |
| `market.rfq.quote-type.request-default` | enum | What a `QuoteRequest` (35=R) without `QuoteType` (537) asks for: `TRADEABLE` (default; an indicative quote on it is refused) or `INDICATIVE` (indicative quotes are taken as well). T-0342 |
| `market.rfq.quote-selection.strategy` | enum | Quote ranking strategy: `BEST_PRICE`, `BEST_PRICE_AND_SIZE`, or `WEIGHTED`; selected at startup; requires restart to change |
| `market.rfq.anonymization.strategy` | enum | Dealer identity disclosure: `FULL_DISCLOSURE`, `ANONYMOUS`, or `POST_TRADE`; selected at startup; requires restart to change |
| `market.rfq.execution-mode` | enum | `EXPLICIT` (requester sends `HIT_LIFT`) or `AUTO_BEST` (auto-execute top quote at window close) |
| `market.rfq.allow-dealer-quote-update` | boolean | Whether dealers may submit a second `Quote` replacing the first; default `true` |
| `market.rfq.allow-negotiation` | boolean | Enable single-round counter-quote negotiation; default `false` |
| `market.rfq.no-dealer-list` | enum | What a request on an instrument naming no dealer list (nor its group) gets: `EVERYONE` (every dealer logged on) or `REJECT` (refused, 658=8); default `EVERYONE` |
| `market.rfq.negotiation-timeout-seconds` | integer | The dealer's reply window on a counter, in seconds; when it passes the counter ends and the quote stands. `0` (the default) takes the selection timeout's (T-0357) |
| `market.rfq.selection-timeout-seconds` | integer | Seconds the requester may hold `QUOTES_PRESENTED` before forced expiry; `0` = disabled; default `0` |
| `market.rfq.quantity-matching` | enum | Quote-vs-request quantity policy: `EXACT` (quoted qty must equal requested qty), `DEALER_QUANTITY` (execute at quoted qty), `MINIMUM` (execute at `min(quotedQty, requestedQty)`); default `EXACT` |
| `market.rfq.dealer-feedback` | enum | What losing dealers learn when an RFQ trades: `NONE` (QuoteStatusReport 6 only), `TRADED_AWAY` (QuoteResponse 5), `COVER` (4 to the cover dealer, 5 to the others), `BEST` (as `COVER`, with the traded price); per group and instrument too; default `TRADED_AWAY`. Replaces `done-away-notification`, refused at start-up (T-0314) |
| `market.rfq.show-size-to-dealers` | boolean | Whether RFQ invitations carry the requested size, OrderQty (38); per group and instrument too; default `true`. With it off a dealer quotes without a size and the trade is at the requested size (T-0312) |
| `market.rfq.min-quote-size` | integer | The smallest size an RFQ quote may state below the size asked, and an acceptance or counter take; per group and instrument too; default `0` (none). Each side of a quote is checked on its own (T-0358) |
| `market.rfq.quote-life` | enum | Whether a quote's `ValidUntilTime` (tag 62) may fall after quoting closes: `PAST_CLOSE` (default; the quote ends at it or with the RFQ) or `END_AT_CLOSE` (refused); per group and instrument too, resolved when each RFQ opens (T-0361) |
| `market.rfq.max-dealers` | integer | Maximum number of dealers that may be invited to a single RFQ; default 64; when more are eligible, each RFQ starts at a different one (T-0304) |
| `market.rfq.max-concurrent-rfqs` | integer | Pool size for `RfqProcessor` instances; bounds concurrent active RFQs; `QuoteRequest` rejected when pool is exhausted; default `1024` |

> **Strategy selection is startup-only.** The quote window strategy (`market.rfq.quote-window.default-type`), quote selection strategy (`market.rfq.quote-selection.strategy`), and anonymization strategy (`market.rfq.anonymization.strategy`) are injected once at application startup by the `market-app` wiring class. Swapping a strategy requires only a config change and a process restart — no code changes are needed (SC-16). Live strategy swap without restart is not supported.

---

## 4. Operational Concerns

### 4.1 Crash Recovery (startup, Topology B/C)

```mermaid
graph TD
    subgraph sequencerStartup["Sequencer Process (startup)"]
        SNS["SequenceNumberStore\nread last-assigned sequence number (N)"]
        resumeSeq["resume appending from N+1\n(may begin accepting session-layer commands immediately)"]
        SNS --> resumeSeq
    end

    subgraph matchingStartup["Matching Process (startup)"]
        SL_snap["SnapshotLoader\nscan snapshot directory per instrument\nload latest valid snapshot file\nrestore order book + stop list state\nrecord snapshot's sequencer position (P)"]
        WS["WatermarkStore\nread watermark file → last confirmed sequencer position (W)\neffective replay start = max(P, W) + 1"]
        SLR["SequencerLogReplayer\nopen sequencer log at replay-start position (via SequencerLogTransport)\nfor each SequencedCommand:\n  if seqNo ≤ last-applied → skip (idempotency guard)\n  else → submit to InstrumentProcessor (same path as live)\n         update WatermarkStore\nsignal: recovery complete, begin tailing live log"]
        sessLayer["Session Layer\nreceives 'recovery complete' signal\nbegin accepting Logon requests"]

        SL_snap --> WS
        WS --> SLR
        SLR --> sessLayer
    end
```

Notes:
- The sequencer may resume accepting and logging new commands before the matching process finishes recovery; those commands accumulate in the log and are applied by the matching process as it catches up
- During replay, events are not re-published to the session layer (clients are not connected yet); the event log is not re-written for replayed commands
- The session layer's order-context store is rebuilt in parallel by replaying its own log; if the log is incomplete, the store starts partial and clients must re-query open orders

### 4.2 Matching-Layer Rolling Update (Topology B/C)

#### Phase 0 — Standby Warmup (before initiating update)

```mermaid
sequenceDiagram
    participant SEQ as Sequencer
    participant PRI as Matching (primary)
    participant SBY as Matching (standby, starting)

    Note over SBY: load latest snapshot<br/>replay sequencer log from snapshot position<br/>pre-establish outbound Transport connections
    SEQ-->>SBY: enter steady-state tailing
    Note over PRI: holds lease
    Note over SBY: does not hold lease, discards events<br/>standby lag monitored and alertable
```

#### Phase 1 — Planned Handoff (operator-initiated; zero client interruption)

```mermaid
sequenceDiagram
    participant SEQ as Sequencer
    participant PRI as Matching (primary)
    participant SBY as Matching (standby)

    Note over SEQ,SBY: operator signals handoff, standby lag confirmed within bound
    Note over PRI: resolve all TRIGGERED_PENDING stops<br/>(submit synthetic commands through N)
    PRI->>PRI: releases lease at N
    SEQ-->>SBY: standby acquires lease
    Note over SBY: apply remaining log entries to tail<br/>submit TRIGGERED_PENDING stops (idempotent)<br/>begin producing events from next seq#<br/>(outbound connections already open)
    Note over SEQ: new commands accumulate in log
    Note over PRI: old primary shuts down cleanly<br/>update deployed, process restarts<br/>loads snapshot, replays log, becomes new standby
```

#### Phase 2 — Unplanned Failover (primary crash)

```mermaid
sequenceDiagram
    participant SEQ as Sequencer
    participant PRI as Matching (primary, crashed)
    participant SBY as Matching (standby)
    participant FC as FIX Clients

    Note over PRI: CRASHED
    Note over SEQ: continues appending (commands accumulate)
    Note over SBY: etcd TTL expires (≤ configured TTL)<br/>standby acquires lease
    Note over SBY: submit TRIGGERED_PENDING stops (idempotent)<br/>begin producing events from current tail
    Note over FC: FIX clients disconnect, reconnect<br/>FIX seq# resync via ResendRequest/SequenceReset
    Note over SEQ,SBY: repaired/replaced primary deployed as new standby<br/>system returns to warm-standby steady state
```

Notes:
- The sequencer appends continuously throughout both phases; there is no back-pressure on the session layer beyond normal MPSC queue depth
- Planned handoff: FIX client connections are uninterrupted — no Logout, no sequence number reset
- Unplanned failover: FIX clients experience a TCP disconnect bounded by the etcd lease TTL; standard FIX resynchronisation recovers state with no order loss

### 4.3 RFQ-Engine Rolling Update (Topology B/C)

The same three-phase protocol applies to the RFQ engine. The RFQ sequencer is a separate process from the matching sequencer; its log, lease key, and standby are independent.

#### Phase 0 — Standby Warmup

```mermaid
sequenceDiagram
    participant RFQSEQ as RFQ Sequencer
    participant RFQPRI as RFQ Engine (primary)
    participant RFQSBY as RFQ Engine (standby, starting)

    Note over RFQSBY: tail RFQ sequencer log from beginning<br/>re-arm timers from absolute epoch timestamps in log<br/>pre-establish outbound Transport connections
    RFQSEQ-->>RFQSBY: enter steady-state tailing; discard events
```

#### Phase 1 — Planned Handoff

```mermaid
sequenceDiagram
    participant RFQSEQ as RFQ Sequencer
    participant RFQPRI as RFQ Engine (primary)
    participant RFQSBY as RFQ Engine (standby)

    Note over RFQSEQ,RFQSBY: operator signals handoff
    Note over RFQPRI: submit synthetic commands for<br/>any FIRED_PENDING timers (flush)
    RFQPRI->>RFQPRI: releases lease
    RFQSEQ-->>RFQSBY: standby acquires lease
    Note over RFQSBY: submit FIRED_PENDING timers (idempotent)<br/>begin producing events (connections open)
    Note over RFQPRI: old primary shuts down, update deployed, restarts as new standby
```

#### Phase 2 — Unplanned Failover

```mermaid
sequenceDiagram
    participant RFQSEQ as RFQ Sequencer
    participant RFQPRI as RFQ Engine (primary, crashed)
    participant RFQSBY as RFQ Engine (standby)
    participant FC as FIX 4.4 Clients

    Note over RFQPRI: CRASHED
    Note over RFQSEQ: continues appending
    Note over RFQSBY: etcd TTL expires<br/>standby acquires lease
    Note over RFQSBY: submit FIRED_PENDING timers (idempotent)<br/>begin producing events from current tail
    Note over FC: FIX 4.4 clients disconnect, reconnect<br/>standard FIX resynchronisation
    Note over RFQSEQ,RFQSBY: repaired/replaced primary deployed as new standby
```

Notes:
- In-flight RFQ sessions are preserved: the standby's `RfqRegistry` is up-to-date because it has been tailing the same sequencer log
- Timer state is consistent: the standby re-armed all timers from absolute epoch timestamps in the log; no timer is lost or double-fired
- Planned handoff: FIX 4.4 client connections (dealers and requesters) are uninterrupted

> Requirements: matching layer HA/rolling update → [../features/012-matching-ha/requirements.md](../features/012-matching-ha/requirements.md); RFQ HA/rolling update → [../features/011-rfq-engine/requirements.md](../features/011-rfq-engine/requirements.md) §Topology B/C Requirements; market data HA/rolling update → [../features/013-marketdata-ha/requirements.md](../features/013-marketdata-ha/requirements.md).

### 4.4 Market Data Layer Rolling Update (Topology B/C)

The market data layer warm-standby pattern differs from the matching and RFQ layers in two important ways:

1. **No sequencer** — the `BookChanged` event stream is not ordered by a separate sequencer; events arrive from the matching layer and are consumed in arrival order. No synthetic commands, no TRIGGERED_PENDING state.
2. **Inbound subscriber connections** — subscribers connect *to* the market data acceptor; the standby cannot pre-accept their sessions. On failover, subscribers experience a TCP disconnect and reconnect regardless of standby readiness.

**BookChanged event transport by topology:**
- Topology B (single machine): matching layer writes `BookChanged` events to a Chronicle Queue log (no fsync — page cache only); both primary and standby market data processes tail it independently via `BookChangedLogTransport`
- Topology C (multi-machine): matching layer publishes via Aeron multicast; both market data processes subscribe to the same stream independently

#### Phase 0 — Standby Warmup

```mermaid
sequenceDiagram
    participant ML as Matching Layer
    participant MDPRI as Market Data (primary)
    participant MDSBY as Market Data (standby, starting)

    ML-->>MDSBY: BookChanged events (Chronicle Queue B / Aeron multicast C)
    Note over MDSBY: tail BookChanged stream<br/>build DepthCache continuously<br/>lease not held, FIX acceptor not started<br/>standby lag monitored and alertable
    Note over MDPRI: holds lease<br/>publishes snapshots
```

#### Phase 1 — Planned Handoff

```mermaid
sequenceDiagram
    participant ML as Matching Layer
    participant MDPRI as Market Data (primary)
    participant MDSBY as Market Data (standby)
    participant SUB as Subscribers

    Note over ML,MDSBY: operator signals handoff, standby lag confirmed within bound
    Note over MDPRI: complete in-flight snapshot publications<br/>send FIX Logout to all subscriber sessions
    MDPRI->>MDPRI: releases lease
    ML-->>MDSBY: standby acquires lease
    Note over MDSBY: start FIX acceptor<br/>begin accepting subscriber connections<br/>DepthCache already current — first snapshot accurate
    Note over SUB: subscribers reconnect, resubscribe via MarketDataRequest
    Note over MDPRI: old primary shuts down cleanly<br/>update deployed, process restarts<br/>tails BookChanged stream, rebuilds DepthCache<br/>becomes new standby (does not start FIX acceptor)
```

#### Phase 2 — Unplanned Failover

```mermaid
sequenceDiagram
    participant ML as Matching Layer
    participant MDPRI as Market Data (primary, crashed)
    participant MDSBY as Market Data (standby)
    participant SUB as Subscribers

    Note over MDPRI: CRASHED
    Note over ML: continues writing BookChanged events
    Note over MDSBY: continues tailing, DepthCache stays current
    Note over MDSBY: etcd TTL expires<br/>standby acquires lease
    Note over MDSBY: start FIX acceptor<br/>begin accepting subscriber connections
    Note over SUB: subscribers detect TCP disconnect, reconnect<br/>resubscribe via MarketDataRequest
    Note over MDSBY: first snapshot served is accurate
    Note over ML,MDSBY: repaired/replaced primary deployed as new standby<br/>system returns to warm-standby steady state
```

Notes:
- `DepthCache` is derived state; it is rebuilt automatically from the continuous `BookChanged` event stream — no snapshot, no replay from start, no rebuild delay on promotion
- `SubscriptionRegistry` is not replicated; it is rebuilt organically as subscribers reconnect and resubscribe
- Planned handoff: subscribers experience a Logout / Logon cycle and standard FIX sequence number resynchronisation; no order state is affected
- Unplanned failover: the outage window is bounded by the etcd lease TTL; first snapshot after reconnect is accurate because the standby's `DepthCache` was current at the moment of promotion
- Chronicle Queue for BookChanged events requires no fsync because event data is derived; page-cache durability is sufficient

### 4.5 Session Layer Recovery and Rolling Update

The session layer does not use a warm standby. FIX client connections are inbound and cannot be pre-accepted by a standby process; clients always experience a TCP disconnect on restart regardless. The session layer's HA strategy is therefore fast, complete restart with event-log catch-up to eliminate fill gaps.

#### Crash Recovery

```mermaid
sequenceDiagram
    participant SL as Session Layer
    participant ML as Matching Layer
    participant FC as FIX Clients

    Note over SL: CRASHED
    Note over ML: continues matching<br/>writes fills to durable event log
    Note over FC: detect TCP disconnect<br/>wait / retry Logon
    Note over SL: [process restarts]<br/>if reference-price store configured: load persisted reference prices into LastTradePriceCache<br/>replay OrderContextStore Chronicle Queue log<br/>load QFJ file session state (sequence numbers)<br/>read event log from watermark position<br/>→ process missed fills into QFJ message store (overrides persisted reference prices for instruments with fills)<br/>advance watermark to current event log tail
    Note over SL: signal ready, open Logon port
    FC->>SL: clients reconnect
    Note over SL,ML: FIX ResendRequest / SequenceReset exchange<br/>missed fills replayed from QFJ message store
```

Notes:
- The matching layer continues processing during the entire outage window; resting orders, stop triggers, and fills are unaffected
- All fills that occurred during the outage are captured in the durable event log; event log catch-up ensures none are silently lost
- Clients receive missed fills via standard `ResendRequest` once they reconnect; no special client logic is required

#### Rolling Update — Quiescence-Gated Planned Shutdown

```mermaid
sequenceDiagram
    participant SL as Session Layer
    participant ML as Matching Layer
    participant FC as FIX Clients

    Note over SL: operator signals update intent<br/>enter quiescence-waiting mode<br/>stop accepting new Logon requests<br/>QuiescenceMonitor: watch command rate,<br/>  active RFQ count, outbound queue depth
    Note over SL: (quiescence conditions met for min-quiet-seconds)<br/>OR max-wait-seconds exceeded (ALERT or FORCE action)
    SL->>FC: send FIX Logout
    Note over SL: wait for all connections to close<br/>record current event log position as new watermark<br/>shut down cleanly
    Note over SL: [update deployed, process restarts]<br/>rebuild OrderContextStore from Chronicle Queue log<br/>load QFJ session state<br/>read event log from watermark (minimal catch-up)<br/>signal ready, open Logon port
    FC->>SL: clients reconnect
    Note over SL,ML: FIX ResendRequest / SequenceReset
```

Notes:
- Recording the watermark at graceful shutdown bounds catch-up on restart to only the events produced during the brief shutdown-to-restart window
- The `QuiescenceMonitor` reports which condition is blocking (command rate / RFQ count / queue depth) as metrics and structured log entries; operators can diagnose delays without inspecting internals
- `timeout-action = ALERT`: system continues waiting indefinitely after `max-wait-seconds`; operator must intervene (reschedule or force)
- `timeout-action = FORCE`: system proceeds with graceful logout after `max-wait-seconds` regardless of activity; suitable for markets with maintenance windows where a predictable outcome is required

> Requirements: session layer HA/rolling update → [../features/014-session-ha/requirements.md](../features/014-session-ha/requirements.md).

### 4.6 Audit Layer Recovery (Topology B/C)

The audit layer requires no warm standby, no lease, and no quiescence gating. The matching-layer event log (Chronicle Queue) durably buffers all events during any audit process downtime. The audit layer's HA design is entirely watermark-based catch-up.

**Normal operation:** `AuditEventConsumer` tails the Chronicle Queue event log via one independent tailer per matching shard, completely isolated from the matching layer's own read path. It writes fill records to `TradeRecordWriter` and advances its per-shard `AuditEventLogWatermark` after each committed record.

**Crash or planned restart:**
```mermaid
sequenceDiagram
    participant AL as Audit Layer
    participant ML as Matching Layer
    participant EL as Event Log

    Note over AL: STOPPED
    Note over ML: continues matching
    Note over EL: fills accumulate
    Note over AL: [restart]<br/>read per-shard watermarks
    AL->>EL: resume tailing from watermark position
    Note over AL: catch up: write all fill records since watermark<br/>advance watermark to current tail<br/>enter live-tail mode
```

**Planned update:** stop the process; deploy; restart; catch up from watermark. No coordination required with any other layer. The event log retention period (`market.persistence.audit-log-retention-days`) bounds the maximum restorable catch-up window; if the watermark falls before the earliest retained segment, an alert is emitted and the audit layer resumes from the earliest available position, logging the gap.

**Multi-shard:** one tailer and one watermark entry per shard; all shards processed by the same `AuditEventConsumer` instance.

> Requirements: audit layer HA → [../features/015-audit-ha/requirements.md](../features/015-audit-ha/requirements.md).

---

## 5. Infrastructure Requirements

Not yet documented.
