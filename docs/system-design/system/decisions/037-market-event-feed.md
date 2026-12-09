# ADR 037 — Market Event Feed: read-only Chronicle projection with Kafka and WebUI outputs

> **Changed by [ADR 054](054-shard-log-only-truth.md), step 6, built by T-0524 ([ADR 063](063-consumers-read-the-output.md), section 4).** On a matching cluster the feed reads each shard's recorded output (two sources, `output-events` and `output-books`, in the Kafka app; the core keeps section 1's rule), with each shard's place in its checkpoint. `trades` is record version 4, with `eventId` in place of `eventSeqNo` and `rfqEventSeqNo` (section 3). On a cluster the `kill-switch` rows come from the shards' acknowledgements alone, and the `instrument-status` and `kill-switch` rows hold for state inside the kept output (a cold start with `market.cluster.output-retention` set lacks older state: T-0608). After a cold start a `book` row waits for its instrument's next full snapshot (section 4). Off a cluster this ADR describes the feed as it is until step 9.

**Status:** Accepted — 2026-09-26 (T-0187). **Amended** 2026-09-27 (T-0196): the feed is split into a transport-agnostic core plus two outputs, and the dev monolith needs no Kafka (see [Amendments](#amendments)). **Amended** 2026-11-04 (T-0307, ADR 049): a fifth source, the RFQ event journal; RFQ trades in `trades` and `trade-stats`; record rule 4's `srcSeq` is per source (Amendment 10). **Related:** ADR-005, ADR-013, ADR-015, ADR-016, ADR-033; #186 (admin-ui).

## Context

The operator admin interface (#186) is being built on the SolisCode WebUI framework, served by the WebUI monolith server against a Topology B venue. Its panels must update in **real time**. The admin REST API (ADR-015 typed controllers plus the legacy `AdminRestController`) is request/response only: a live UI built on it would poll, and polling load on the `admin-active` primary process would scale with (operators × panels × poll rate) while still being stale between polls.

The same stream of venue facts is wanted by consumers beyond the UI — trade reporting, regulatory reporting, surveillance — none of which should be allowed anywhere near the venue's latency-critical processes.

**Constraints that bound the design** (constitution):

- N-01 (p99 ≤ 500 µs order→ER on production hardware), N-03 (allocation-free critical path in Topology B/C), N-04 (non-critical work must not block or slow matching).
- Layer Isolation Law #4 — market-data and audit layers are consumers of events only and cannot affect the matching hot path; anti-pattern "allow non-critical work to block or slow matching".

**What the venue already writes** (Topology B, all Chronicle Queues on the venue host):

| Queue | Writer | Roll | Carries |
|-------|--------|------|---------|
| Command log | Sequencer (`SequencerLogWriter`) | hourly | Every sequenced command, including admin commands (halt, kill switch, bust/correct, …) |
| Event log | Matching (`EventLogWriter`, `event-log-path`) | daily | One fixed-layout `MatchingEvent` record per event routed by the matching engine: `eventType`, `orderId`, `execType`, fill price / quantity, leaves / cumulative quantity, `eventSeqNo`, two timestamps, `clOrdId`. **No instrumentId or side on execution reports.** `PHASE_CHANGE` reuses the envelope: `orderId` = instrumentId, `execType` = `TradingState`, `fillPrice` = `AuctionSubPhase`, `fillQuantity` = uncross deadline. *(Corrected by T-0188: the original text listed `BOOK_CHANGED` depth here.)* |
| Book-changed log | Matching (`BookChangedLogWriter`, `<event-log-path>/book-changed`) | daily | One full depth snapshot per book-changing command: instrumentId, bid and ask level counts, then (price, quantity) per level, best first. Derived data: the writer drops an entry on append failure, so each entry must be treated as a full snapshot, never a delta. *(Added by T-0188.)* |
| Admin broadcast | Primary (`AdminBroadcastChannel`) | hourly | One decoded `AdminBroadcastFrame` per reference-data mutation: instruments, instrument groups, system config, firms/accounts/sessions, trading-schedule transitions |

Out-of-process tailing of these queues is already an established, SLA-safe pattern: in Topology B the session layer and audit consumer read the event log with a local `ChronicleQueueTailer` (ADR-013), and relay/standby processes tail `AdminBroadcastChannel`. A Chronicle tailer reads memory-mapped files; the writer is unaware of it. No queue-file retention/deletion logic exists in the codebase today (roll cycles only).

**What the consumer side offers.** The WebUI data-source SPI is a keyed-record model (`SubscriptionListener.onRecord/onPatch/onDelete/onClear`). The framework ships `webui-plugin-kafka` (`KafkaConsumerPlugin`, id `soliscode.kafka-consumer`) whose contract is: String record key → `RecordKey`; value = **flat JSON object** → one row (nested values are stringified); **null value = tombstone → `onDelete`**; one topic per table (`TableSpec.sourceOptions["topic"]`); every subscription gets its own consumer group starting at `earliest`, so reading a log-compacted topic from the start yields current state. It only ever emits whole rows (`onRecord`), never patches.

**WebUI's own internal bus.** The framework is two-tier: an *adapter* tier hosts data-source plugins and a *UI-server* tier renders views, connected by an internal bus (WebUI ADR-0003, `webui-transport-spi`: keyed delta streams, snapshot-then-resume with per-partition watermarks, gap detection, lease fencing). It has two implementations that pass one shared contract suite: `webui-transport-inproc` ("monolith/test transport … with semantics identical to Kafka") and `webui-transport-kafka` (distributed deployments, with plugins in a separate `webui-adapter-app`). A data-source plugin never knows which bus carries its records. The bus's wire format (Protobuf `BusRecord` on `swp.records.<table>`, lease and demand records) is internal to WebUI and is not a public integration contract.

**Dev / monolith requirement (added 2026-09-27).** The dev topology — a Topology B venue plus the WebUI monolith on one machine — must work **without a Kafka installation**. Kafka is acceptable for production and for external consumers only.

## Decision

We will build the **market event feed** as a transport-agnostic projection core with two outputs:

- **`market-event-feed-core`** (library) tails the venue's existing Chronicle Queues **read-only** (command log, event log, book-changed log, admin broadcast) and projects them into keyed state rows and event records. It emits them through a small output interface (`FeedSink`: upsert, delete, clear and status per keyed row; append for event records). It has no dependency on Kafka or WebUI.
- **Kafka output — `market-event-feed`** (production). A separate deployable process that runs the core and publishes to **Kafka**: log-compacted *state* topics for current-state consumers (the admin UI through `KafkaConsumerPlugin`) and retention-based *event* topics for history consumers (trade and regulatory reporting). This is the only mode in which external consumers attach, and the SLA-isolation rules I-1…I-7 (§2) apply to it in full.
- **WebUI output — the venue data-source plugin** (dev monolith). A WebUI `DataSourcePlugin` in `admin-ui` that embeds the core and maps `FeedSink` calls onto `SubscriptionListener` callbacks. The WebUI plugin host carries the rows over WebUI's own bus: in-process in the monolith, so **dev needs no Kafka at all**.

Both outputs are **read-side projections only**: all commands stay on the typed admin REST API. **No Kafka client is ever permitted in a venue process.** The feed stays named and scoped as a general venue event feed, not a UI backend, so later consumers attach to the Kafka output without touching the venue.

**Production mode (Kafka output):**

```mermaid
flowchart LR
    subgraph venue["Venue host (Topology B)"]
        SEQ["Sequencer"] -->|writes| CL[("Command log")]
        MATCH["Matching"] -->|writes| EL[("Event log")]
        MATCH -->|writes| BCL[("Book-changed log")]
        PRI["Primary (admin-active)"] -->|writes| AB[("Admin broadcast")]
        FEED["market-event-feed (own JVM, non-isolated cores)"]
        CL -. read-only tail .-> FEED
        EL -. read-only tail .-> FEED
        BCL -. read-only tail .-> FEED
        AB -. read-only tail .-> FEED
    end
    FEED -->|"compacted state topics / event topics"| K[("Kafka (off venue host)")]
    K --> UI["WebUI monolith (KafkaConsumerPlugin)"]
    K --> REP["Trade / regulatory reporting (future)"]
    UI -->|"commands: typed REST, X-Admin-Key"| PRI
```

**Dev mode (WebUI output, no Kafka):**

```mermaid
flowchart LR
    subgraph host["Dev host (Topology B venue + WebUI monolith)"]
        SEQ["Sequencer"] -->|writes| CL[("Command log")]
        MATCH["Matching"] -->|writes| EL[("Event log")]
        MATCH -->|writes| BCL[("Book-changed log")]
        PRI["Primary (admin-active)"] -->|writes| AB[("Admin broadcast")]
        subgraph mono["WebUI monolith JVM"]
            PLUG["Venue data-source plugin (embeds market-event-feed-core)"]
            BUS["WebUI in-process bus"]
            VIEWS["UI-server tier (views)"]
            PLUG --> BUS --> VIEWS
        end
        CL -. read-only tail .-> PLUG
        EL -. read-only tail .-> PLUG
        BCL -. read-only tail .-> PLUG
        AB -. read-only tail .-> PLUG
        VIEWS -->|"commands: typed REST, X-Admin-Key"| PRI
    end
```

### 1. Modules, processes, and deployment modes

- **`market-event-feed-core`** (library jar). Compile dependencies: `market-api` and `market-transport` only (SBE codecs, `AdminBroadcastFrame`, Chronicle tailers). It must **not** depend on business-logic modules (`market-session`, `market-matching`, `market-rfq`, `market-sequencer`); any tailer or decoder it needs that lives in one of them moves to `market-transport`. No Kafka and no WebUI dependency. It holds the source tailers, checkpointing, projections, conflation, `feed-status`, and the `FeedSink` output interface.
- **`market-event-feed`** (executable jar, own JVM): core plus `kafka-clients`, packaged as a **Spring Boot app** (open question 7). It maps `FeedSink` onto the §3 topic and record contract. It is **not** a profile of `market-app`, which would put `kafka-clients` into the venue jar. Deployed as the orchestrator role `event-feed` from its own artefact (the manifest's `eventFeed` section: jar, bootstrap servers, venue id, Actuator port); in Topology B it runs on the venue host, because the queues are host-local. In production it is a client of the **existing Kafka cluster** (open question 1).
- **Venue data-source plugin** (in `admin-ui`'s shaded `-plugin` jar): core plus the WebUI SPI (`provided`). It maps `FeedSink` onto `SubscriptionListener` (`onRecord` for upserts, `onDelete`, `onClear`) and serves `snapshot()` from the core's current state. The shaded jar bundles `market-event-feed-core`, `market-transport` and Chronicle behind the plugin host's child-first classloader. The host JVM (monolith or `webui-adapter-app`) must be launched with Chronicle's required JVM flags (`--add-opens` / `--add-exports` for its Unsafe and internal-API access).

| Mode | Output | Where the core runs | Kafka? | Isolation rules |
|------|--------|---------------------|--------|-----------------|
| **Production** | `market-event-feed` → Kafka topics → `KafkaConsumerPlugin` | Dedicated `event-feed` JVM on the venue host | Yes | I-1…I-7 in full |
| **Dev monolith** | Venue data-source plugin → WebUI in-process bus | Inside the WebUI monolith JVM, on the dev host | **No** | I-1, I-2, I-3, I-5 hold; I-4, I-6, I-7 relaxed (see §2) |

The same projection code and the same row shapes serve both modes, so a panel's table spec is the same except for its source (`soliscode.kafka-consumer` with `sourceOptions.topic` in production, the venue plugin in dev).

### 2. SLA-isolation rules (normative)

| Rule | Statement |
|------|-----------|
| **I-1** | No Kafka client, producer, or Kafka-related thread in any venue process (primary, sequencer, matching, session, MD relay, standbys). Enforced at build time: `maven-enforcer` `bannedDependencies` on `org.apache.kafka:*` in every venue module and in `market-app`. |
| **I-2** | Read-only access. The feed opens queues only through tailers; it never appends, never creates a queue that does not exist (it waits for it), and never writes into a venue directory. |
| **I-3** | No retention coupling. The feed never influences queue-file lifecycle and is never a watermark that keeps cycles alive. If operational retention removes a cycle before the feed read it, the feed detects the gap and resynchronises (§4) rather than holding files. |
| **I-4** | CPU and memory isolation. Separate JVM with its own heap/GC; pinned (cgroups / `taskset`) to cores outside the venue's isolated set; never scheduled on `isolcpus` cores in production. *Settings (T-0197):* the `event-feed` role's heap and processor count come from the manifest's `eventFeed.jvmOptions` (e.g. `-Xmx1g -XX:ActiveProcessorCount=2`); the core pinning is applied by the host — the agent's systemd slice or cgroup `cpuset` for the role, or `taskset -c <non-isolated cores>` — and must exclude every core in the venue's `isolcpus` set. |
| **I-5** | Back-pressure never propagates upstream. If Kafka is slow or down, the feed stops advancing its read position and lags; the venue is unaffected and Chronicle retains the data. Lag is exported as a metric and alerted on. The feed never drops records silently. |
| **I-6** | Kafka brokers run off the venue host, so broker disk I/O and page cache do not compete with the venue. |
| **I-7** | Verification gate. The implementation task must show no regression in the `market-perf-tests` latency/throughput gates with the feed running at maximum input rate, against a baseline without it. |

**Scope by mode.** The rules above are normative for the **production** mode (the Kafka output), the only mode used with a production venue. In the **dev monolith** mode the core runs inside the WebUI JVM on the dev host:

- **I-1, I-2, I-3, I-5 still hold.** No Kafka anywhere. The embedded core uses the same read-only tailers and the same checkpoint and gap handling. A slow UI only makes the plugin lag; it never reaches the venue.
- **I-4 is relaxed.** Projection work shares the WebUI JVM. Its heap and GC are separate from the venue's, because it is still a separate process from every venue process, but there is no dedicated core pinning.
- **I-6 is not applicable** (no broker). **I-7 is not required** (dev has no SLA).

The embedded mode is **not approved for a production venue host**. A production WebUI deployment consumes the Kafka output instead.

**Reference deployment (production mode, T-0194).** These settings implement I-4 and I-6 for the `event-feed` role on a Linux venue host. They are the settings an I-7 verdict is valid for.

| Setting | Reference value | Where it is set |
|---------|-----------------|-----------------|
| Cores | 2 dedicated cores from the **non-isolated** set (never in the venue's `isolcpus` / `nohz_full` list, and not shared with the sequencer, matching or session threads) | systemd: `CPUAffinity=<cores>` in the role's unit, or `AllowedCPUs=<cores>` on its slice (cgroup v2 `cpuset`); without systemd: `taskset -c <cores> java …` |
| JVM processor count | `-XX:ActiveProcessorCount=2`, matching the pinned cores so the GC and common-pool threads size correctly | `eventFeed.jvmOptions` in the manifest |
| Heap | `-Xms1g -Xmx1g` (fixed; sized for the projections' state and 10 000 pending sends) | `eventFeed.jvmOptions` |
| Memory ceiling | `MemoryMax` ≈ heap + 512 MB (metaspace, direct buffers, Chronicle mappings), so the feed can never push the venue into swap or the OOM killer | systemd slice / cgroup `memory.max` |
| Scheduling | `Nice=10`; `IOSchedulingClass=idle` (the feed reads page cache the venue just wrote; it must not compete for the venue's journal disk) | role unit |
| Back-pressure bound | `market.event-feed.max-pending=10000` (default): the sources pause above it; the venue is never involved (I-5) | overlay / command line |
| Broker | an existing Kafka cluster **off the venue host** (I-6); only the client runs here | `eventFeed.bootstrapServers` |

The orchestrator agent starts the role with `eventFeed.jvmOptions`; the pinning, memory ceiling and scheduling are host settings (the agent's systemd slice for the role), not JVM flags. macOS has no equivalent: the dev-host approximation is `nice -n 10` plus the JVM flags, which leaves the feed on the venue's cores.

**I-7 status (T-0194).** On the macOS dev host, with the feed unpinned and the broker on the same host (both agreed deviations), the feed regressed the order-entry, admin-event and market-data tails (15 metrics over the agreed threshold). The hot-path allocation was unchanged, and the venue kept accepting orders through a 20 s broker outage. Results and method: `performance-targets.md` §9 "Market event feed". That run does not decide I-7 for production; the run with the settings above awaits Linux production-class hardware (T-0078).

### 3. Topic and record contract

The core defines the **row shapes** (entity, key, fields) and the Kafka output maps them onto topics. The WebUI output delivers the same rows as table records, so the record rules below (flat fields, full rows, tombstone deletes, `v` / `srcSeq` / `ts`) hold in both modes.

**Naming.** `market.<venue>.state.<entity>` (log-compacted) and `market.<venue>.events.<type>` (time/size-retained). `<venue>` is the venue id, so several venues can share a cluster.

**State topics (v1)** — current state, one record per key, consumed by the admin UI:

| Topic entity | Key | Source | Rate |
|--------------|-----|--------|------|
| `instruments` | instrumentId | Admin broadcast (instrument mutations) + boot seed | Low |
| `instrument-groups` | groupId | Admin broadcast | Low |
| `instrument-status` | instrumentId | Event log `PHASE_CHANGE` (instrumentId in `orderId`, state in `execType`, sub-phase in `fillPrice`) + `PRICE_REFERENCE` (reference price and source). Every instrument has a row from venue start: matching announces each instrument's current state when it starts (T-0206) | Low |
| `firms` / `accounts` | firmId / accountId | Admin broadcast | Low |
| `sessions` | `<senderCompId>/<targetCompId>` | Admin broadcast (+ connectivity, §5) | Low |
| `config` | config key | Admin broadcast | Low |
| `kill-switch` | `<scope>:<id>` (column `blockKey`; WebUI reserves `key`, T-0195) | Command log `KILL_SWITCH_*` adds the row unconfirmed, `KILL_SWITCH_RELEASE` (unblock) deletes it; event log `KILL_SWITCH_ACK` for the same command sequence number confirms it. Cleared by the recovery fence (blocks are not persisted) | Low |
| `book` | instrumentId | Book-changed log (full depth snapshot per entry), top 10 levels per side, **conflated** (250 ms) | High → bounded |
| `trade-stats` | instrumentId | Event log `EXEC_REPORT` fills joined to the command log on `orderId` for instrumentId and side (execution reports carry neither), one count per trade (`fillId`, T-0209), with busts (ExecType 7) and corrections (ExecType 8) applied against a bounded history of recent fills (last, volume, VWAP, count); cumulative since the start of the retained logs (no end-of-day marker is logged); **conflated** (250 ms) | High → bounded |
| `feed-status` | `feed` | The feed itself: per-source read position, lag, gap flag, last publish time | Low |

**Event topics (v1)** — append-only history, for reporting consumers:

| Topic type | Key | Source |
|------------|-----|--------|
| `trades` | instrumentId | One record per execution report — each side of every fill, and every bust (ExecType 7) and correction (ExecType 8) report — joined to the command log on `orderId` for instrumentId and side (the `trade-stats` join; busts and corrections take them from its fill history). Fields: `eventSeqNo` (the report's event-log index — the dedup key), `instrumentId`, `orderId`, `side`, `execType`, `fillId`, `px` (a decimal string, record version 2: T-0290), `qty`, `leavesQty` *(T-0192)* |
| `admin-audit` | what changed: `instrument:<id>`, `session:<id>`, `firm:<id>`, `account:<id>`, `fill:<id>`, `<entity>:<id>`, `config:<key>` or `venue` | One record per admin mutation on the admin broadcast: entity and config frames, market open/close, venue reset, and `ADMIN_AUDIT` frames for the commands routed by the admin router (halt, resume, suspend, auctions, kill switches and release, participant suspension, bust, correct). Fields: `auditSeq` (the broadcast index — the dedup key), `action`, `target`, `principal`, `roles`, `reason`, `correlationId`, plus the command's fields or a `detail` string *(T-0192)* |

**Record rules.**

1. Key is a String; value is a **flat JSON object** (the WebUI plugin stringifies nested values). Multi-level books are flattened (`bid1Px`, `bid1Qty`, … `askNQty`, N configurable).
2. State records are **full rows**, never deltas (the plugin emits `onRecord` only, and compaction keeps only the latest record per key).
3. Deletes are **tombstones** (null value).
4. Every value carries `v` (schema version), `srcSeq` (source queue index / `eventSeqNo`) and `ts` (source timestamp), so consumers can order, deduplicate, and detect staleness. *(Amended by T-0307, Amendment 10: `srcSeq` is per source. The RFQ event journal's indexes overlap the event log's, so a consumer orders and deduplicates on `srcSeq` within one source only: on `trades`, the one a row's `mechanism` names.)*
5. Partitioning is by key, which preserves per-entity ordering. Cross-entity consistency is eventual.
6. **A row carries its own key column(s) as fields** (e.g. `feed-status`, keyed `feed`, has a `feed` field). WebUI requires every key column to be present in the row; the WebUI SPI conformance kit enforces it. *(Added by T-0198.)*
7. **Prices in state rows are decimal strings** (`bid1Px`, `vwap`, `lastPx`, `referencePrice`, `tick`, `lowestPrice`, `highestPrice`), so a consumer never assumes the venue's scale; those rows are `v: 2`. The checkpoint records the price scale (`@price-scale=9`), and one without it makes the feed rebuild from the start of its sources. *(Added by T-0290, ADR 046.)*

### 4. Consistency, restart, and replay

- The feed is a deterministic projection of the logs. It persists its read position per source in a feed-owned checkpoint file (never in a venue directory) and resumes from it after restart.
- State topics are idempotent (full-row upserts), so re-publishing after a crash or replay is harmless. Event topics use the idempotent Kafka producer plus a stable dedup key (`eventSeqNo` on `trades`, mirroring ADR-013 rule P-17; `auditSeq` on `admin-audit`), so reporting consumers can deduplicate: a feed restarted from its checkpoint re-emits the records after it and never loses one. Both keys are source queue indexes: `EventLogWriter` returns the event-log index as the event sequence number (the stored `eventSeqNo` field is not populated). Event topics keep **30 days** (`market.event-feed.event-retention-millis`, open question 4).
- **Gap / cold start** (I-3, or a feed with no checkpoint): reference-data topics are rebuilt with a one-off snapshot read of the typed admin REST GET endpoints (low rate, only on resync) and published as full rows; market topics (`book`, `trade-stats`) are rebuilt from the live stream — `BOOK_CHANGED` is already a full depth snapshot, so the first event per instrument restores the row. A gap is surfaced on `feed-status`.
- Conflation: `book` and `trade-stats` publish the latest state per instrument at most once per configurable interval (default target 250 ms). The feed holds one pre-sized slot per instrument, so conflation memory is bounded by the instrument universe, not by event rate.
- **Dev monolith mode.** The plugin is a single subscriber, so it needs no event-topic retention and no Kafka-level dedup. On plugin start it cold-starts: rebuild reference state (a REST snapshot or a replay of the retained admin broadcast), then tail live. It serves `snapshot()` from the core's in-memory current state, and WebUI's bus supplies snapshot-then-resume to views. The core's checkpoint is optional in this mode.

### 5. Commands and session connectivity

- **Commands stay on REST.** Halt, kill switch, and config/membership/instrument changes need authentication (`X-Admin-Key` principal and roles), a synchronous result, a mandatory reason, and an audit trail — all provided by the ADR-015 typed controllers. The admin UI's command capability calls REST; Kafka carries no commands. Legacy `AdminRestController` routes that ignore their path variable (kill switch per session, unblock, participant suspend/query) must be fixed before any UI exposes them.
- **Session connectivity is not in any log.** v1: the feed polls the `admin-active` process (Actuator / admin REST) at ≤ 1 Hz and merges logon state into `sessions` rows. Candidate v2: a low-rate session-status record on `AdminBroadcastChannel`, which would remove the poll.

## Options Considered

| Option | Description | Rejected reason |
|--------|-------------|-----------------|
| **Kafka producer inside venue processes** | Services publish to Kafka directly as they mutate state | `KafkaProducer` allocates per send, runs its own I/O and batching threads, and blocks when `buffer.memory` is full. That violates N-03/N-04 on the hot path and competes for CPU/GC even on the admin path. It also adds an infrastructure dependency to layer-isolated modules. |
| **REST polling from the UI** | Panels poll the admin REST API | Load on the `admin-active` process grows with operators × panels × poll rate. Stale between polls. No history or replay for reporting consumers. |
| **WebUI plugin tails Chronicle directly** | The admin-ui data-source plugin reads the queues itself | Rejected **as the production mechanism**: Chronicle is host-local, so the WebUI server's HTTP/websocket load would move onto the trading host. It gives a single consumer with no fan-out or replay, and cannot be reused for reporting. *(Amendment 1: adopted for the **dev monolith mode only**, as the WebUI output of the shared core, where the dev host has no SLA — see §1 and §2 "Scope by mode".)* |
| **FIX market-data client to the MD relay** | UI consumes the existing FIX MD feed for book panels | Covers market data only. FIX depth messages are not keyed rows, and it ties the UI to FIX. It remains a valid path for MD-only consumers. |
| **Extend the ADR-013 TCP relay / a gRPC stream** | Venue-side server streams to UI and reporting consumers | Puts per-consumer connection state and fan-out work on a venue process. It is a bespoke protocol with no retention or compaction, and business consumers would each need a custom client. |
| **Aeron (IPC/UDP or Archive) to external consumers** | Publish projections over Aeron, which the venue already uses | Excellent transport, but not a business-integration store: no keyed compaction or late-joiner current state for the UI, and reporting ecosystems integrate with Kafka, not Aeron. |
| **Out-of-process Chronicle → Kafka feed (chosen)** | `market-event-feed` tails the logs and publishes compacted state topics and event topics | Venue write path unchanged. Isolation by process boundary (I-1…I-7). One feed serves many consumers, with replay and late-joiner state. The WebUI Kafka plugin works as-is. |

**Options for running dev without Kafka (Amendment 1).** In-memory messaging only works when producer and consumer share a JVM, so "swap Kafka for an in-memory implementation" is really "run the projection inside the consumer's JVM in dev".

| Option | Description | Verdict |
|--------|-------------|---------|
| **Our own messaging API with Kafka and in-memory implementations** | A `FeedTransport` interface between the feed process and its consumers | Rejected. The in-memory implementation cannot cross from the feed process to the WebUI process, so it only helps if the feed runs inside WebUI anyway, and at that point WebUI's own bus already provides the switch. It would duplicate a tested abstraction. |
| **Reuse WebUI's internal bus (`webui-transport-spi`) for the whole feed** | The feed publishes WebUI `BusRecord`s, in-proc in dev and on Kafka in production | Rejected as the feed's *external* contract. The bus wire format and its lease and demand semantics are internal to WebUI, and reporting consumers must not couple to them. Adopted for the *UI path only*: the venue plugin rides the bus through the plugin host without touching its format. |
| **Spring Cloud Stream binders** | Binder abstraction over Kafka and other brokers | Rejected. Its in-memory binder is test-only, and it brings Spring into the feed. |
| **Apache Camel (`kafka:` ↔ `seda:` / `vm:`)** | Swap endpoint URIs per environment | Rejected. A heavy integration framework for one route, and in-memory is still same-JVM only. |
| **SmallRye Reactive Messaging** | Kafka connector and in-memory connector | Rejected. The in-memory connector is test-oriented, and the library is Quarkus-centric. |
| **Chronicle Queue as a local broker** | The feed writes projected rows to its own Chronicle queue; a consumer tails it | Rejected for the UI. It is same-host only and has no compaction, so every consumer must replay from the start or rely on periodic snapshots, and WebUI would still need a custom Chronicle plugin. It remains a possible future option for a non-Kafka *external* output. |
| **Embedded or lightweight broker in dev (embedded Kafka, Redpanda, single-node KRaft)** | Keep one code path and run a small broker locally | Rejected for dev. It is still a broker to install and run, which is the thing the dev requirement rules out. Embedded Kafka remains the **test** broker for the Kafka output's own tests. |
| **Core with two outputs; WebUI output uses the plugin host and bus (chosen)** | `market-event-feed-core` plus a Kafka output process plus a WebUI data-source plugin | Same projection code and row shapes in both modes. No Kafka in dev. The production path is unchanged. The UI-side in-memory/Kafka switch is WebUI's own tested bus. |

## Consequences

**Positive**

- Zero change to any venue write path. The SLA risk is confined to a separate process and verified by gate I-7.
- One projection serves the admin UI now and trade/regulatory reporting later, with replay (event topics) and instant current state (compacted topics).
- The feed exposes data the REST API does not have, such as instrument groups and trading-schedule transitions.
- The UI side needs no custom transport: `KafkaConsumerPlugin` consumes the state topics unchanged.
- **Dev needs no Kafka** (Amendment 1). The dev monolith runs the same projection core as a WebUI plugin over WebUI's in-process bus. Kafka is only a production and external-consumer concern.
- The core's `FeedSink` interface makes the projections testable with an in-memory sink, so projection tests need no broker.

**Negative**

- **New infrastructure in production.** Kafka is not in the stack today. Production brings a cluster to run, monitor, and secure (ACLs — the topics carry membership and trade data), and a regulated-retention policy for event topics. Dev is exempt (Amendment 1).
- **Two outputs to maintain** (Amendment 1). Row shapes live once in the core, but the Kafka and WebUI mappings must stay equivalent. A shared contract test runs the same projection scenario through both outputs and compares the rows.
- **Chronicle inside the WebUI host JVM** (dev mode). The plugin jar bundles Chronicle, and the monolith must be launched with Chronicle's JVM flags. The dev projection work shares the WebUI JVM; that is acceptable only because dev has no SLA (§2 "Scope by mode").
- **Duplicated derivation.** The feed re-derives some state outside the venue (instrument status, trade stats, kill-switch state). The projections must be tested against the venue's own view — for example, comparison tests against admin REST and FIX MD in system-test scenarios.
- **Venue-host footprint in Topology B.** The feed shares the host (page cache, memory bandwidth, non-isolated cores). This is mitigated by I-4/I-6 and proven by I-7, but not zero.
- **Eventual consistency.** UI views lag the venue by the pipeline latency plus the conflation interval. `feed-status` exposes the lag so the UI can show it.
- **Placement in Topology C is unresolved.** The queues are host-local on the matching host (see open questions).
- **Spring confinement.** The standalone Kafka-output process is a Spring Boot app (open question 7), so `market-event-feed` joins `market-app` / `market-admin` / `market-orchestrator` on the Spring-annotation confinement list (CLAUDE.md, constitution §4 and the checkstyle `NoSpringAnnotationsOutsideApp` allowance, amended by T-0197). The core stays Spring-free, because it is embedded in the WebUI host.

## Implementation

- **`market-event-feed-core`** (library): depends on `market-api` and `market-transport` only.
  - **Sources** (`VenueSources`, all read-only `ChronicleFeedSource`s): the command log (`SequencerLogWriter` frames: sequence number plus the verbatim command payload), the event log (`EventLogRecordCodec`), the book-changed log (`BookChangedLogCodec`) and the admin broadcast (`AdminBroadcastFrame.decode`, read without `AdminBroadcastChannel`, whose constructor opens the queue writable). The event-log and book-changed decoders live in `market-transport` next to the other codecs; the Topology B session catch-up tailer moved there too (`ChronicleEventLogTailer`).
  - **Projections:** `InstrumentProjection`, `InstrumentGroupProjection`, `MembershipProjection`, `ConfigProjection`, `InstrumentStatusProjection`, `KillSwitchProjection`, `BookProjection` (conflated), `TradeStatsProjection` (conflated), plus event records for trades and admin audit.
  - **Plumbing:** a checkpoint store per source, `feed-status`, and the `FeedSink` interface with an in-memory test sink.
- **Build ban (I-1):** `maven-enforcer` `bannedDependencies` on `org.apache.kafka:*` for every venue module and `market-app`.
- **`market-event-feed`** (Kafka output, production; T-0197): core plus `kafka-clients`, a Spring Boot app (`EventFeedApplication`, `market.event-feed.*` settings). `KafkaFeedSink` maps `FeedSink` onto the topics: the feed thread only enqueues, and a publisher thread creates each topic with its cleanup policy (`compact` for state, `delete` for events) and hands records to an idempotent producer (`acks=all`, unbounded delivery timeout, so records are retried through an outage, never expired). The sink stops accepting once `max-pending` operations are queued or unacknowledged, which pauses source polling (I-5), and commits only when everything is acknowledged, so the checkpoint never passes output the broker has not stored. `clear` tombstones every key read back from the compacted topic. The latest `feed-status` is held in a single slot, not queued, so a status taken during an outage is published when the broker returns. The checkpoint also saves the stateful projections' state (`StatefulProjection`), so a restarted feed resumes exact. Actuator health and the gauges `market.event.feed.source.lag`, `…sink.pending`, `…projection.errors` export the lag. The `event-feed` orchestrator role (ADR-026) launches it from the manifest's `eventFeed` section. Its tests use an embedded KRaft broker (`EmbeddedKafkaBroker`, stop/restart on the same port and log directory) and the real WebUI `KafkaConsumerPlugin`.
- **Venue data-source plugin** (WebUI output, dev): in `admin-ui`'s shaded `-plugin` jar. Maps `FeedSink` to `SubscriptionListener`, and serves `snapshot()` from the core's state. The monolith launch configuration adds Chronicle's JVM flags.
- **admin-ui panels:** the same table specs in both modes; only the source differs (the venue plugin in dev, `soliscode.kafka-consumer` with `sourceOptions.topic` in production). Commands use typed REST.
- **Task split** (filed; re-cut by T-0196):

  | Task | Scope | Blocked by |
  |------|-------|-----------|
  | #188 | `market-event-feed-core`: readers, checkpointing, `FeedSink` + in-memory sink, `feed-status`, I-1 ban | — |
  | #189 | Reference-data projections (instruments, groups, membership, config) | #188 |
  | #190 | Instrument-status and kill-switch projections | #188 |
  | #191 | Conflated book and trade-stats projections | #188 |
  | #197 | Kafka output: `market-event-feed` process, topics, producer, outage handling, orchestrator role | #188 |
  | #198 | WebUI output: venue data-source plugin (Kafka-free dev mode) | #188 |
  | #192 | Event records and topics (trades, admin-audit) | #188, #197 |
  | #193 | Fix legacy admin REST routes that ignore their path variable | — |
  | #194 | I-7 perf gate (production mode) | #189, #190, #191, #192, #197 |
  | #195 | admin-ui panels on both outputs, plus REST commands | #189, #190, #191, #193, #197, #198 |

## Open Questions

1. ~~**Kafka availability in production.**~~ **Resolved (T-0197, user decision 2026-09-30):** production provides an **existing Kafka cluster**; the feed is a client of it (bootstrap servers in the manifest's `eventFeed` section, security settings through `market.event-feed.producer.*`), and this project does not operate brokers in production. Running Topology B and C **locally** uses a real local Kafka cluster, orchestrator-driven — split out to #211. Dev and monolith environments still need no Kafka (Amendment 1).
2. ~~**Freshness target.**~~ **Resolved (T-0191, user decision 2026-09-29):** about **1 s** end-to-end. `book` and `trade-stats` are conflated at **250 ms** per instrument (`VenueProjections.CONFLATION_INTERVAL_MILLIS`, configurable); a sub-100 ms target would change this default and the Kafka producer's `linger.ms`.
3. ~~**Book depth.**~~ **Resolved (T-0191, user decision 2026-09-29):** top **10** levels per side (`VenueProjections.BOOK_DEPTH`, configurable), flattened `bid1Px` … `ask10Qty`, 0 where the book has fewer levels.
4. ~~**Event-topic retention.**~~ **Resolved (T-0192, user decision 2026-09-30):** event topics keep **30 days** (configurable), for replay and late consumers. Regulatory record-keeping (typically 5–7 years, WORM) is a downstream archive's job, fed from these topics; it is out of scope for the feed.
5. **Session connectivity.** Is the v1 ≤ 1 Hz poll acceptable, or should the session-status broadcast record come first?
6. **Topology C placement.** Should the feed run on the matching host, or remotely via the ADR-013 relay (event log) plus an equivalent for the command log and admin broadcast?
7. ~~**Runtime.**~~ **Resolved (T-0197, user decision 2026-09-30):** a **Spring Boot app**, like `market-orchestrator` — configuration binding, Actuator health and Micrometer come with it. The Spring-confinement list in CLAUDE.md and the constitution now includes `market-event-feed`. The core stays Spring-free.

## Relationship to other decisions

- **ADR-005 / ADR-010:** the command and event logs are the source of truth; the feed is a pure consumer, like recovery replay.
- **ADR-013:** reuses the tail-the-event-log pattern and the `EventLogTailer` abstraction; also the likely Topology C transport.
- **ADR-015 / ADR-016:** admin mutations already propagate through the command log and admin broadcast; the feed projects them rather than adding a new publication path.
- **ADR-033:** the same principle — non-critical fan-out stays off the critical path — applied one step further, off the venue processes entirely.

## Amendments

| # | Date | Task | Change |
|---|------|------|--------|
| 1 | 2026-09-27 | T-0196 (#196) | **Core/output split and a Kafka-free dev mode.** New requirement: the dev topology (Topology B venue plus WebUI monolith) must run without a Kafka installation. The feed becomes `market-event-feed-core` (a transport-agnostic library with a `FeedSink` output interface) plus two outputs: the Kafka output (standalone `market-event-feed`, production, isolation rules I-1…I-7 unchanged) and the WebUI output (a venue data-source plugin in `admin-ui`, dev monolith, running over WebUI's in-process bus). Added §2 "Scope by mode", the rejected messaging-abstraction options, the revised open questions 1 and 7, and the re-cut task split (#188 narrowed to the core; new #197 and #198). Sections updated in place: Status, Context, Decision, §1, §2, §3 preamble, §4, Options Considered, Consequences, Implementation, Open Questions. |
| 2 | 2026-09-27 | T-0188 (#188) | **Source corrections found while implementing the core.** The event log does not carry book depth: depth is in a separate book-changed log (`<event-log-path>/book-changed`), now the fourth source and the source of `book`. Event-log execution reports carry no instrumentId or side, so `trade-stats` and `trades` join fills to the command log on `orderId`. `PHASE_CHANGE` encoding documented. Sections updated: Context (queue table), Decision, §3 tables, Implementation. |
| 3 | 2026-09-27 | T-0198 (#198) | **Record rule 6 and a WebUI integration gap.** Rows carry their key columns (WebUI requires it; the WebUI SPI conformance kit caught its absence on `feed-status`). The WebUI output (`soliscode.market-venue`) maps tables to entities by table id or a `table.<tableId>` config override, because the WebUI `0.1.0-SNAPSHOT` monolith builds every `TableSpec` with empty `sourceOptions`. The same gap blocks binding a metadata table to a Kafka topic through the stock `soliscode.kafka-consumer`, so the production UI path (#195) needs an upstream WebUI fix or a workaround. The plugin reports `UP` while its feed thread runs; a venue queue that does not exist yet is shown per source on `feed-status`, not as degraded health. |
| 4 | 2026-09-27 | T-0189 (#189) | **Reference-data projection decisions.** (1) Accounts and sessions are soft-deleted by the venue and listed by the typed REST API with `closed` / `removed` flags, so their rows stay with the flag set; only instrument-group deletion removes a row. (2) YAML boot seeds never reach the admin broadcast, so the REST snapshot runs on **every** cold start (and every gap, and on `RESET_VENUE_STATE`), not only after a gap; the retained broadcast then replays over it and converges because every frame is a full post-mutation entity. (3) Config resets carry no value, so the projection re-reads that key from `GET /admin/config/{key}`. (4) `Projection.onTick` added, so a resync that cannot reach the admin API retries with backoff without blocking the feed thread. (5) Single-JVM Topology B now publishes the admin broadcast (`market.admin.broadcast.mode=PRIMARY`); before, only multi-process Topology B/C did, so single-JVM mutations reached no queue. (6) `GET /admin/instrument-groups` (+ `/{groupId}`) added to the typed admin API so groups can be snapshotted. |
| 5 | 2026-09-29 | T-0191 (#191) | **Market-table decisions.** Open questions 2 and 3 resolved (user decision): about 1 s freshness with 250 ms conflation of `book` and `trade-stats`, and top-10 book depth, both configurable. `trade-stats` counts each trade once by `fillId` (made venue-unique and persisted in the event log by T-0209), applies busts and corrections against a bounded history of recent fills, and is cumulative since the start of the retained logs because no end-of-day marker is logged (`EOD_CUT` is not written; since T-0523, ADR 061, each shard's close is a `DAY_CLOSED` event, which the feed does not read). A fill read before its order's `NEW_ORDER` command (the two logs are read independently) is parked until the command is read. |
| 6 | 2026-09-30 | T-0197 (#197) | **Kafka output decisions.** Open questions 1 and 7 resolved (user decisions): production uses an existing Kafka cluster (local B/C runs with a real local cluster are #211), and `market-event-feed` is a Spring Boot app, added to the Spring-confinement list. Restarts are exact: the checkpoint saves each stateful projection's state (trade-stats totals and fill history, the order join, book, instrument status, kill switch, reference data) with the source positions, and a source that reopens cold or with a gap discards it. Outage handling: the producer retries through an outage (unbounded delivery timeout), the sink pauses the feed at a bounded number of pending operations, and the checkpoint advances only when everything is acknowledged. The `event-feed` role launches from the manifest's `eventFeed` section with its own jar; the I-4 settings are documented in §2. Sections updated: §1, §2 (I-4), Consequences, Implementation, Open Questions. |
| 7 | 2026-09-30 | T-0192 (#192) | **Event topics.** Open question 4 resolved (user decision): 30-day event-topic retention; long-term regulatory retention is a downstream archive. `trades` records come from the `trade-stats` join (one per execution report, both sides, with busts and corrections) keyed by instrumentId, deduplicated on `eventSeqNo` = the event-log index. **Admin audit gap closed (user decision):** admin commands routed through `AdminCommandRouter` recorded no principal or reason anywhere; `AdminCommand` now carries both, and the admin process publishes an `ADMIN_AUDIT` frame (`AdminCommandType` 70) on the admin broadcast for each state-changing command with its outcome. `admin-audit` records every broadcast mutation, deduplicated on `auditSeq` = the broadcast index. The command-log sequence number is not in the audit record: it is assigned on the matching thread and never reaches the admin thread; the record carries the correlation id. Sections updated: §3 event topics, §4, Open Questions. |
| 8 | 2026-10-01 | T-0195 (#195) | **Admin UI panels on both outputs.** The WebUI gaps of Amendment 3 were fixed upstream (WebUI `aa172b74`: table `sourceOptions` from metadata at `metadataVersion` 1.18, `file:` app definitions, a configurable gateway URL, and the plugin class loader as thread context loader, without which the stock `soliscode.kafka-consumer` could not build a consumer in the monolith). One generated pair of app definitions (`admin-ui/webui/`) carries the same tables, panels and commands for both modes; only the `venue` source differs (the venue plugin by table id in dev; `soliscode.kafka-consumer` with `sourceOptions.topic` in production). Commands use a market action plugin (`soliscode.market-admin`) on the typed admin REST API with `X-Admin-Key` and a mandatory reason, because the stock REST plugin can send neither. WebUI reserves the column name `key`, so the `kill-switch` key column is `blockKey`. The trading state (`instrument-status`) changes only through the sequenced, symbol-keyed admin routes; the typed instrument halt sets the pre-trade flag; the panels keep them apart. The dual-output equivalence test (Consequences) and Playwright browser tests in both modes pass. |
| 9 | 2026-10-02 | T-0194 (#194) | **I-7 measurement and reference deployment.** §2 gains the production reference deployment for the `event-feed` role (2 non-isolated cores via systemd `CPUAffinity`/`AllowedCPUs` or `taskset`, `-XX:ActiveProcessorCount=2`, fixed 1 GB heap, a cgroup memory ceiling, `Nice=10` with idle I/O, broker off-host) and the I-7 status. The dev-host batch (5× baseline / 5× with feed, relative rule, broker on the same host, no pinning) failed on 15 metrics; the production-setting verdict awaits T-0078 hardware. Sections updated: §2. |
| 10 | 2026-11-04 | T-0307 (#307, ADR 049 §7) | **RFQ trades (user decision, 2026-11-03).** A **fifth source**, `rfq-events`: the RFQ event journal, read-only, with its daily roll (`market.event-feed.rfq-event-log-path`, default `<event-log-path>-rfq/events`). It is optional: a directory that never appears stays not present, so a venue without RFQ runs the feed as before. It is in the checkpoint (position by source name) and among the excluded directories. **`trades` rows** gain `mechanism` (`ORDER_BOOK` or `RFQ`) and are version 3. Each leg of an RFQ trade is a row: `mechanism` RFQ, keyed by instrumentId, deduplicated on `rfqEventSeqNo` (its RFQ journal index, also its `srcSeq`), with `side`, `execType` FILL, `tradeId`, `rfqId`, `quoteId`, `px`, `qty`, `leavesQty` 0. Order-book rows keep `eventSeqNo`; the two indexes overlap, so they are never mixed. **`trade-stats`** counts each RFQ trade once (its first leg read; the last trade counted is checkpointed, so a feed resumed between the two legs does not count the second). Its figures are kept per mechanism and checkpointed apart, so the feed's per-source reset and replay neither erase nor double-count the other's; the row sums counts, volumes and notionals and takes "last" as the later by trade time (an RFQ trade's time is its `transactTimeMs`; an event-log fill carries no execution time, so its time is when the feed read it). A state checkpointed before this amendment is restored as the order-book part. **Record rule 4** is amended: `srcSeq` is per source. Topology A still has no feed. |
| 11 | 2026-12-09 | T-0617 (#617, ADR 067 §8) | **RFQ from RFQ's output.** The fifth source `rfq-events` and `market.event-feed.rfq-event-log-path` are gone (the setting refuses the start): RFQ's recorded output is a source of the feed, `shard-15`, in both runtimes, read by an `RfqOutput` of its own from its place in `output-places` (`15:<first incarnation hex>`), given `market.rfq.output.*` (a Topology B feed without it reads no RFQ and says so, WARN). Its cold start resets RFQ's part of `trade-stats` only. RFQ's `trades` rows' `eventId` is `<incarnation hex>:15:<command number>:<n>` (record version 4; the `q:15:` form goes). The source gauge is tagged `shard-15` in place of `rfq-events`. |
