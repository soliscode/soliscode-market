# ADR 037 — Market Event Feed: out-of-process Chronicle → Kafka projection

**Status:** Accepted — 2026-09-26 (T-0187). **Related:** ADR-005, ADR-013, ADR-015, ADR-016, ADR-033; #186 (admin-ui).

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
| Event log | Matching (`ChronicleQueueTransport`, `event-log-path`) | daily | `MatchingEvent` SBE: `EXEC_REPORT`, `BOOK_CHANGED` (depth snapshot), `PRICE_REFERENCE`, `BUST_CORRECTION`, `PHASE_CHANGE`, `KILL_SWITCH_ACK` |
| Admin broadcast | Primary (`AdminBroadcastChannel`) | hourly | One decoded `AdminBroadcastFrame` per reference-data mutation: instruments, instrument groups, system config, firms/accounts/sessions, trading-schedule transitions |

Out-of-process tailing of these queues is already an established, SLA-safe pattern: in Topology B the session layer and audit consumer read the event log with a local `ChronicleQueueTailer` (ADR-013), and relay/standby processes tail `AdminBroadcastChannel`. A Chronicle tailer reads memory-mapped files; the writer is unaware of it. No queue-file retention/deletion logic exists in the codebase today (roll cycles only).

**What the consumer side offers.** The WebUI data-source SPI is a keyed-record model (`SubscriptionListener.onRecord/onPatch/onDelete/onClear`). The framework ships `webui-plugin-kafka` (`KafkaConsumerPlugin`, id `soliscode.kafka-consumer`) whose contract is: String record key → `RecordKey`; value = **flat JSON object** → one row (nested values are stringified); **null value = tombstone → `onDelete`**; one topic per table (`TableSpec.sourceOptions["topic"]`); every subscription gets its own consumer group starting at `earliest`, so reading a log-compacted topic from the start yields current state. It only ever emits whole rows (`onRecord`), never patches.

## Decision

We will add **`market-event-feed`**: a separate deployable process that tails the venue's existing Chronicle Queues **read-only**, projects them into keyed state and event records, and publishes them to **Kafka** — log-compacted *state* topics for current-state consumers (the admin UI) and retention-based *event* topics for history consumers (trade/regulatory reporting). Kafka is a **read-side projection only**: all commands stay on the typed admin REST API. **No Kafka client is ever permitted in a venue process.** The feed is named and scoped as a general venue event feed, not a UI backend, so that later consumers attach to Kafka without touching the venue.

```mermaid
flowchart LR
    subgraph venue["Venue host (Topology B)"]
        SEQ["Sequencer"] -->|writes| CL[("Command log")]
        MATCH["Matching"] -->|writes| EL[("Event log")]
        PRI["Primary (admin-active)"] -->|writes| AB[("Admin broadcast")]
        FEED["market-event-feed (own JVM, non-isolated cores)"]
        CL -. read-only tail .-> FEED
        EL -. read-only tail .-> FEED
        AB -. read-only tail .-> FEED
    end
    FEED -->|"compacted state topics / event topics"| K[("Kafka (off venue host)")]
    K --> UI["WebUI monolith (KafkaConsumerPlugin)"]
    K --> REP["Trade / regulatory reporting (future)"]
    UI -->|"commands: typed REST, X-Admin-Key"| PRI
```

### 1. Process and module

- New Maven module **`market-event-feed`** producing its own executable jar and running as its own JVM. It is **not** a profile of `market-app` — that would put `kafka-clients` into the venue jar.
- Compile dependencies: `market-api`, `market-transport` (SBE codecs, `AdminBroadcastFrame`, Chronicle tailers), `kafka-clients`. It must **not** depend on business-logic modules (`market-session`, `market-matching`, `market-rfq`, `market-sequencer`); any tailer/decoder it needs that lives in one of them moves to `market-transport`.
- Deployed as a new orchestrator role (`event-feed`) in the manifest. In Topology B it runs on the venue host (the queues are host-local).

### 2. SLA-isolation rules (normative)

| Rule | Statement |
|------|-----------|
| **I-1** | No Kafka client, producer, or Kafka-related thread in any venue process (primary, sequencer, matching, session, MD relay, standbys). Enforced at build time: `maven-enforcer` `bannedDependencies` on `org.apache.kafka:*` in every venue module and in `market-app`. |
| **I-2** | Read-only access. The feed opens queues only through tailers; it never appends, never creates a queue that does not exist (it waits for it), and never writes into a venue directory. |
| **I-3** | No retention coupling. The feed never influences queue-file lifecycle and is never a watermark that keeps cycles alive. If operational retention removes a cycle before the feed read it, the feed detects the gap and resynchronises (§4) rather than holding files. |
| **I-4** | CPU and memory isolation. Separate JVM with its own heap/GC; pinned (cgroups / `taskset`) to cores outside the venue's isolated set; never scheduled on `isolcpus` cores in production. |
| **I-5** | Back-pressure never propagates upstream. If Kafka is slow or down, the feed stops advancing its read position and lags; the venue is unaffected and Chronicle retains the data. Lag is exported as a metric and alerted on. The feed never drops records silently. |
| **I-6** | Kafka brokers run off the venue host, so broker disk I/O and page cache do not compete with the venue. |
| **I-7** | Verification gate. The implementation task must show no regression in the `market-perf-tests` latency/throughput gates with the feed running at maximum input rate, against a baseline without it. |

### 3. Topic and record contract

**Naming.** `market.<venue>.state.<entity>` (log-compacted) and `market.<venue>.events.<type>` (time/size-retained). `<venue>` is the venue id, so several venues can share a cluster.

**State topics (v1)** — current state, one record per key, consumed by the admin UI:

| Topic entity | Key | Source | Rate |
|--------------|-----|--------|------|
| `instruments` | instrumentId | Admin broadcast (instrument mutations) + boot seed | Low |
| `instrument-groups` | groupId | Admin broadcast | Low |
| `instrument-status` | instrumentId | Event log `PHASE_CHANGE` + `PRICE_REFERENCE` | Low |
| `firms` / `accounts` | firmId / accountId | Admin broadcast | Low |
| `sessions` | `<senderCompId>/<targetCompId>` | Admin broadcast (+ connectivity, §5) | Low |
| `config` | config key | Admin broadcast | Low |
| `kill-switch` | `<scope>:<id>` | Command log (kill / block / unblock) + event log `KILL_SWITCH_ACK` | Low |
| `book` | instrumentId | Event log `BOOK_CHANGED`, **conflated** | High → bounded |
| `trade-stats` | instrumentId | Event log `EXEC_REPORT` fills (last, volume, VWAP, count), **conflated** | High → bounded |
| `feed-status` | `feed` | The feed itself: per-source read position, lag, gap flag, last publish time | Low |

**Event topics (v1)** — append-only history, for reporting consumers:

| Topic type | Key | Source |
|------------|-----|--------|
| `trades` | instrumentId | Event log `EXEC_REPORT` fills and `BUST_CORRECTION` |
| `admin-audit` | entity key | Every admin mutation from the command log / admin broadcast, with principal and reason |

**Record rules.**

1. Key is a String; value is a **flat JSON object** (the WebUI plugin stringifies nested values). Multi-level books are flattened (`bid1Px`, `bid1Qty`, … `askNQty`, N configurable).
2. State records are **full rows**, never deltas (the plugin emits `onRecord` only, and compaction keeps only the latest record per key).
3. Deletes are **tombstones** (null value).
4. Every value carries `v` (schema version), `srcSeq` (source queue index / `eventSeqNo`) and `ts` (source timestamp), so consumers can order, deduplicate, and detect staleness.
5. Partitioning is by key, which preserves per-entity ordering. Cross-entity consistency is eventual.

### 4. Consistency, restart, and replay

- The feed is a deterministic projection of the logs. It persists its read position per source in a feed-owned checkpoint file (never in a venue directory) and resumes from it after restart.
- State topics are idempotent (full-row upserts), so re-publishing after a crash or replay is harmless. Event topics use the idempotent Kafka producer plus a stable dedup key (`eventSeqNo`, mirroring ADR-013 rule P-17), so reporting consumers can deduplicate.
- **Gap / cold start** (I-3, or a feed with no checkpoint): reference-data topics are rebuilt with a one-off snapshot read of the typed admin REST GET endpoints (low rate, only on resync) and published as full rows; market topics (`book`, `trade-stats`) are rebuilt from the live stream — `BOOK_CHANGED` is already a full depth snapshot, so the first event per instrument restores the row. A gap is surfaced on `feed-status`.
- Conflation: `book` and `trade-stats` publish the latest state per instrument at most once per configurable interval (default target 250 ms). The feed holds one pre-sized slot per instrument, so conflation memory is bounded by the instrument universe, not by event rate.

### 5. Commands and session connectivity

- **Commands stay on REST.** Halt, kill switch, and config/membership/instrument changes need authentication (`X-Admin-Key` principal and roles), a synchronous result, a mandatory reason, and an audit trail — all provided by the ADR-015 typed controllers. The admin UI's command capability calls REST; Kafka carries no commands. Legacy `AdminRestController` routes that ignore their path variable (kill switch per session, unblock, participant suspend/query) must be fixed before any UI exposes them.
- **Session connectivity is not in any log.** v1: the feed polls the `admin-active` process (Actuator / admin REST) at ≤ 1 Hz and merges logon state into `sessions` rows. Candidate v2: a low-rate session-status record on `AdminBroadcastChannel`, which would remove the poll.

## Options Considered

| Option | Description | Rejected reason |
|--------|-------------|-----------------|
| **Kafka producer inside venue processes** | Services publish to Kafka directly as they mutate state | `KafkaProducer` allocates per send, runs its own I/O and batching threads, and blocks when `buffer.memory` is full. That violates N-03/N-04 on the hot path and competes for CPU/GC even on the admin path. It also adds an infrastructure dependency to layer-isolated modules. |
| **REST polling from the UI** | Panels poll the admin REST API | Load on the `admin-active` process grows with operators × panels × poll rate. Stale between polls. No history or replay for reporting consumers. |
| **WebUI plugin tails Chronicle directly** | The admin-ui data-source plugin reads the queues itself | Chronicle is host-local, so the WebUI server's HTTP/websocket load would move onto the trading host. It gives a single consumer with no fan-out or replay, and cannot be reused for reporting. |
| **FIX market-data client to the MD relay** | UI consumes the existing FIX MD feed for book panels | Covers market data only. FIX depth messages are not keyed rows, and it ties the UI to FIX. It remains a valid path for MD-only consumers. |
| **Extend the ADR-013 TCP relay / a gRPC stream** | Venue-side server streams to UI and reporting consumers | Puts per-consumer connection state and fan-out work on a venue process. It is a bespoke protocol with no retention or compaction, and business consumers would each need a custom client. |
| **Aeron (IPC/UDP or Archive) to external consumers** | Publish projections over Aeron, which the venue already uses | Excellent transport, but not a business-integration store: no keyed compaction or late-joiner current state for the UI, and reporting ecosystems integrate with Kafka, not Aeron. |
| **Out-of-process Chronicle → Kafka feed (chosen)** | `market-event-feed` tails the logs and publishes compacted state topics and event topics | Venue write path unchanged. Isolation by process boundary (I-1…I-7). One feed serves many consumers, with replay and late-joiner state. The WebUI Kafka plugin works as-is. |

## Consequences

**Positive**

- Zero change to any venue write path. The SLA risk is confined to a separate process and verified by gate I-7.
- One projection serves the admin UI now and trade/regulatory reporting later, with replay (event topics) and instant current state (compacted topics).
- The feed exposes data the REST API does not have, such as instrument groups and trading-schedule transitions.
- The UI side needs no custom transport: `KafkaConsumerPlugin` consumes the state topics unchanged.

**Negative**

- **New infrastructure.** Kafka is not in the stack today. It brings a cluster to run, monitor, and secure (ACLs — the topics carry membership and trade data), and a regulated-retention policy for event topics.
- **Duplicated derivation.** The feed re-derives some state outside the venue (instrument status, trade stats, kill-switch state). The projections must be tested against the venue's own view — for example, comparison tests against admin REST and FIX MD in system-test scenarios.
- **Venue-host footprint in Topology B.** The feed shares the host (page cache, memory bandwidth, non-isolated cores). This is mitigated by I-4/I-6 and proven by I-7, but not zero.
- **Eventual consistency.** UI views lag the venue by the pipeline latency plus the conflation interval. `feed-status` exposes the lag so the UI can show it.
- **Placement in Topology C is unresolved.** The queues are host-local on the matching host (see open questions).
- **Spring confinement.** If the feed is a Spring Boot app, it joins `market-app` / `market-admin` / `market-orchestrator` on the Spring-annotation confinement list (CLAUDE.md / constitution to be amended in the implementation task).

## Implementation

- **Module:** `market-event-feed` (standalone jar). Depends on `market-api`, `market-transport`, `kafka-clients`. Add `bannedDependencies` for `org.apache.kafka:*` to all venue modules and `market-app` (I-1).
- **Sources:** event log through the `EventLogTailer` interface (`market-api`) with the Chronicle implementation. Admin broadcast through a read-only `AdminBroadcastChannel` tailer. Command log through a read-only sequencer-log tailer (relocated to `market-transport` if it currently lives in `market-sequencer`).
- **Projections:** `InstrumentProjection`, `InstrumentGroupProjection`, `MembershipProjection`, `ConfigProjection`, `InstrumentStatusProjection`, `KillSwitchProjection`, `BookProjection` (conflated), `TradeStatsProjection` (conflated), `TradeEventPublisher`, `AdminAuditPublisher`. Checkpoint store per source.
- **Orchestration:** `event-feed` role in the orchestrator manifest (ADR-026); Kafka bootstrap servers and venue id in its config.
- **admin-ui (#186):** WebUI `TableSpec`s with `sourceOptions.topic` = the state topics, consumed by `soliscode.kafka-consumer`. Commands go through a REST-backed command plugin.
- **Suggested task split** (to be filed): (1) feed skeleton with checkpointing, `feed-status` and the I-1 enforcer ban; (2) reference-data projections (instruments, groups, membership, config); (3) instrument-status and kill-switch projections; (4) conflated book and trade-stats; (5) event topics (trades, admin-audit); (6) the I-7 perf gate; (7) admin-ui panels on the state topics; (8) fix the legacy admin REST routes that ignore their path variable.

## Open Questions

1. **Kafka availability.** Does the target deployment already run Kafka, or does this project introduce it?
2. **Freshness target.** About 1 s end-to-end is assumed. A sub-100 ms target would change the conflation defaults and producer `linger.ms`.
3. **Book depth.** Top-N (which N?) or full depth on the `book` topic?
4. **Event-topic retention.** How much trade and admin-audit history is retained, and does regulatory reporting require longer retention or a downstream archive?
5. **Session connectivity.** Is the v1 ≤ 1 Hz poll acceptable, or should the session-status broadcast record come first?
6. **Topology C placement.** Should the feed run on the matching host, or remotely via the ADR-013 relay (event log) plus an equivalent for the command log and admin broadcast?
7. **Runtime.** Spring Boot app (like `market-orchestrator`) or a plain Java main?

## Relationship to other decisions

- **ADR-005 / ADR-010:** the command and event logs are the source of truth; the feed is a pure consumer, like recovery replay.
- **ADR-013:** reuses the tail-the-event-log pattern and the `EventLogTailer` abstraction; also the likely Topology C transport.
- **ADR-015 / ADR-016:** admin mutations already propagate through the command log and admin broadcast; the feed projects them rather than adding a new publication path.
- **ADR-033:** the same principle — non-critical fan-out stays off the critical path — applied one step further, off the venue processes entirely.
