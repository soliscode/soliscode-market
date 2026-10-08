# Multi-Process Deployment Architecture (Topology B/C)

> Visual reference for the full multi-process deployment. For topology definitions, see [architecture.md](architecture.md) §2. For rolling update sequences, see [architecture.md](architecture.md) §3.9–§3.13.

---

## Process Map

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

---

## Process Inventory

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

---

## Inter-Process Communication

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

## Operations note: exit status 70

A role process that exits with status **70** stopped itself because one of its Aeron clients lost its media driver: the process or its host was paused for longer than `market.artio.driver-timeout-seconds` (default 60), or the driver died. The log line to look for is `Aeron client '<name>' has terminated (…)`, at ERROR, from `AeronClientTerminationGuard`. It is followed by the normal shutdown messages and by `Not closing '<bean>' gracefully` warnings for the Artio engines and libraries, which is expected.

What to do: treat it like a crash of that role. The process is restarted and recovers as after any unclean stop. If it recurs, look for what pauses the host (VM migration or suspension, CPU starvation, long GC pauses) before raising the timeout. See `architecture.md` §3.14a.

A JVM abort (status 134, `SIGSEGV` in `uk.co.real_logic.artio.engine.framer`) from this cause should no longer occur; if one does, it is a defect (T-0225).

## Topology B vs. C Differences

| Aspect | Topology B (single machine) | Topology C (multi-machine) |
|--------|----------------------------|---------------------------|
| Session-to-Sequencer transport | Shared memory (MPSC queue) | Socket or Aeron UDP |
| Sequencer log access | Memory-mapped file (same filesystem) | Network-attached or replicated |
| BookChanged transport | Chronicle Queue (page-cache, no fsync) | Aeron multicast |
| etcd | Single-node local | 3-node cluster |
| Session Layer instances | 1 | N (shard-routing via SessionDispatcher) |
| Matching shards | 1+ (same machine) | 1+ (distributed across hosts) |
