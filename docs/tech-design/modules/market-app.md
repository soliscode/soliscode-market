# market-app Module Design

> Java design for the `market-app` module -- the Spring Boot entry point, dependency injection wiring, configuration loading, and lifecycle management. Contains no business logic. Spring **wiring** annotations (`@Configuration`, `@Bean`, `@Component`, `@Scheduled`, `@ConditionalOnProperty`, `@Profile`, `@ConfigurationProperties`) are confined to this module; `market-admin` additionally holds the operator-facing `@RestController`/JMX `@Managed*` surface (wired from here), and `market-orchestrator` is a standalone Spring Boot app (ADR 026). Domain modules (`market-session`, `market-matching`, `market-rfq`, `market-marketdata`, `market-audit`, `market-eod`, `market-transport`, `market-refdata`) contain zero Spring imports.

**Package:** `com.soliscode.market.app`

---

## 1. Module Constraints

| Constraint | Rationale |
|-----------|-----------|
| No business logic | `market-app` is pure wiring. Order matching, pre-trade validation, FIX translation, and RFQ lifecycle all live in their respective domain modules. |
| Annotations confined here | No `@Component`, `@Service`, `@Repository`, `@Configuration`, or `@Bean` in any other module. This is the compile-time enforcement of layer isolation. |
| Profile safety | Invalid profile combinations (e.g. `topology-a` + `persistence.enabled=true`) must fail fast at startup via `MarketConfigValidator`. |
| Config-before-beans | All configuration is loaded and validated before any domain bean is instantiated. `MarketConfigValidator` runs during `ApplicationContext` refresh. |
| No transport/codec selection in domain modules | Domain modules program against `Transport<C, E>` and `Codec<C, E>` interfaces. Concrete implementations are selected and injected here based on topology. |

---

## 2. Configuration Class Inventory

| Class | Stereotype | Activation Condition | Responsibility |
|-------|-----------|---------------------|---------------|
| `MarketApplication` | `@SpringBootApplication` | Always | Entry point; sets active Spring profile from `market.topology`; bootstraps `SpringApplication` |
| `MarketProperties` | `@ConfigurationProperties(prefix = "market")` | Always | Typed nested Java record binding all `market.*` config |
| `MarketConfigLoaderConfiguration` | `@Configuration` | Always | Selects `YamlMarketConfigLoader` or `JdbcMarketConfigLoader` based on `market.config.source` |
| `TopologyAConfiguration` | `@Configuration` `@Profile("topology-a")` | `market.topology = SINGLE_PROCESS` | Wires all layers with `InProcessTransport`; no codec; no sequencer thread; no persistence |
| `TopologyBCConfiguration` | `@Configuration` `@Profile({"topology-b", "topology-c"})` | `market.topology = MULTI_PROCESS_LOCAL` or `MULTI_MACHINE` | Wires `SocketTransport`/`HighPerfTransport`, `SbeCodec`/`TextCodec`, `DurableTransport`, `SequencerLogTransport`; persistence beans |
| `SessionConfiguration` | `@Configuration` | Always | Wires `MarketAcceptor`, `SessionHandler`, `FIXTranslator`, `OrderContextStore`, `SessionDispatcher`, `ExecutionReportBuilder`, `GtdExpiryMonitor`. Note: `PreTradeValidator` is provided by `PreTradeConfiguration`; `PasswordAuthenticator`, `CertificateCompIdValidator`, `AuthFailureThrottler` are provided by `SecurityConfiguration` — not duplicated here |
| `MatchingConfiguration` | `@Configuration` | Always | Wires `MatchingThreadPool`, `MdSbeInstrumentRouter`, `InstrumentProcessor` instances (one per shard), `OrderManager`, `ClobMatchingEngine`, `AdminCommandProcessor` (handles sequenced admin commands and direct admin queries) |
| `RfqConfiguration` | `@Configuration` `@ConditionalOnProperty(name = "market.rfq.enabled", havingValue = "true")` | RFQ enabled | Wires `RfqEngine`, `RfqRegistry`, `RfqCommandConsumer`, `RfqEventPublisher`, `QuoteWindowManager`, `QuoteSelector`, `DealerRouter`, `RfqDealerPolicy` (the dealer bounds and, T-0313, the disclosure model and anonymous minimum per instrument), `RfqTradeReporter`, `PerQuoteExpiryMonitor`, `RfqTimerCommandPublisher`. T-0310 (ADR 065): `RfqGatewayTerms` (the facts an RFQ opens under, from `RfqDealerPolicy`, `RfqDealerLists` and `RfqDealerRelationships`, given to the translators); the run's `RfqRunSettings` and `RfqConfiguration.start` (the command log replayed against the journal, then the start command) before the response poller, which takes in the journal's context records, answers risk checks (`RfqRiskAnswers`) and flushes the acceptor's and the venue's `RfqCommandOutbox`es (`rfqVenueCommands`); `RfqStores.ENCODED` compares replayed events by their bytes. The RFQ context log and the dealer-id map are gone. T-0617 (ADR 067): `RfqStores` and the command log's replay at the start are gone; on RFQ's cluster the poller reads RFQ's output (`RfqOutputEvents`, "RFQ's consumers on its output" below). |
| `MarketDataConfiguration` | `@Configuration` | Always | Wires `BookChangeConsumer`, `DepthCacheStore`, `MarketDataAcceptor`, `SubscriptionRegistry`, `SnapshotPublisher`, `SnapshotEncoder`, `MarketDataQueryHandler` (handles admin queries for market data process); creates `fillEventQueue` (`SpscArrayQueue<FillEvent>` or `MpscArrayQueue<FillEvent>`) when `LAST_TRADE` or `SESSION_STATS` field group is enabled |
| `AuditConfiguration` | `@Configuration` `@Profile({"audit", "session-active"})` `@ConditionalOnProperty(name = "market.audit.record", havingValue = "true", matchIfMissing = true)` | A process that records (T-0307) | Wires `AuditTradeRecorder` with its sources (`MatchingJournalSource` over matching's event log or, orchestrated, `ChronicleTransportEventReader`; `RfqAuditSource` over RFQ's output since T-0617 (was `RfqJournalSource`); else `AuditFeed`, offered by the outbound poller's execution listener and the RFQ poller's trade listener) and its store (`JdbcAuditStore` with persistence and a `DataSource`, else `FileAuditStore`, CSV); runs it on `audit-consumer` (`SmartLifecycle`). See market-audit.md §4 |
| `MetricsConfiguration` | `@Configuration` `@ConditionalOnProperty(name = "market.metrics.enabled", havingValue = "true")` | Metrics enabled | Allocates Agrona `CountersManager`; creates `MetricsReporter` bridge bean |
| `PersistenceConfiguration` | `@Configuration` `@ConditionalOnProperty(name = "market.persistence.enabled", havingValue = "true")` | Persistence enabled (Topology B/C only) | Wires `SnapshotWriter`, `SnapshotLoader`, `SequencerLogReplayer`, `WatermarkStore`, `EventLogWriter`, `BookChangedLogWriter`, `AuditEventLogWatermark`, `SequenceNumberStore` |
| ~~`LeaseConfiguration`~~ | ~~`@Configuration`~~ | — | **Removed** — lease beans are distributed: `LeaseManager` in `TopologyAConfiguration`/`TopologyBCConfiguration`; `LeaseHolder` in `MatchingConfiguration`; `RfqLeaseHolder` in `RfqConfiguration`; `MarketDataLeaseHolder` in `MarketDataConfiguration` |
| `GatewayReadBackConfiguration` | `@Configuration` | A session process on a matching cluster (T-0513) | Wires the gateway's read-back from an aggregation replica (`GatewayReadBack`, `GatewayStateInstaller`, `GatewayLogons`) and binds `market.session.read-back.*` and `market.session.after-gateway-loss`. §10.8 |
| `BreachLevelConfiguration` | `@Configuration` | A session process (T-0587) | Makes `BreachDecision`: the breach levels' decider off a matching cluster, when a level is set; on a cluster none, and `BREACH_RELEASE` is queued for shard 0 (T-0588). §10.9 |
| `BreachDeciderReplicaConfiguration` | `@Configuration` | `aggregation-replica` (T-0588) | The deciding replica: `market.aggregation.decider.*`, the lease, `DeciderWorker` and `ReplicaDecider`, the firms' limits, the gauges. §10.10 |
| `SchedulingConfiguration` | `@Configuration` `@EnableScheduling` | Always | Enables Spring `@Scheduled` support; gate for `MetricsReporter`, `SnapshotScheduler`, `TradingScheduler` |
| `DatabaseConfiguration` | `@Configuration` `@ConditionalOnProperty(name = "market.config.source", havingValue = "JDBC")` | JDBC config source | Creates `DataSource`, runs Flyway migrations, creates `JdbcTemplate`, `MarketConfigRepository` |
| `ReferencePriceConfiguration` | `@Configuration` | Always | Wires `ReferencePriceStore` implementation based on `market.session.reference-price.store-type`: `NONE` (no-op), `FILE` (`FileReferencePriceStore`), `JDBC` (`JdbcReferencePriceStore`) |
| `SecurityConfiguration` | `@Configuration` | Always | Wires `TlsKeystoreReloader` (SIGHUP handler for certificate rotation), `PasswordAuthenticator` (bcrypt verification against JDBC), `CertificateCompIdValidator` (CN-to-CompID binding when mTLS enabled, Rule S-08), `AuthFailureThrottler` (per-CompID lockout, Rule S-09), `AdminRestAuthFilter` (HTTP Basic Auth), `AdminRestAuthFailureThrottler` (per-IP lockout for admin REST) |
| `AdminConfiguration` | `@Configuration` `@ConditionalOnProperty(name = "market.admin.enabled", havingValue = "true", matchIfMissing = true)` | Admin enabled (default true) | Wires all `market-admin` beans: `AdminCommandRouter`, `AdminFIXAcceptor`, `AdminFIXHandler`, `AdminRestController`, `AdminHealthAggregator`, `AdminCommandLogger`, `AdminInstrumentResolver`, `AdminResponseConverter`, `AdminCompIdValidator`, `AdminFIXTranslator`, `AdminCommandRateLimiter` (Rule AD-17), `AdminStartupChecker` (partial kill switch detection, Rule KS-15); selects `InProcessAdminTransport` (Topology A) or `SocketAdminTransport` (Topology B/C) per target process |
| `SessionRegistryConfiguration` | `@Configuration` | Always | Wires `InstrumentRegistry`, `AccountRegistry`, `ParticipantRegistry`, `FirmRegistry`, `FirmConfigLoader`; populates all registries from YAML or JDBC source at startup |
| `PreTradeConfiguration` | `@Configuration` | Always | Wires all Feature 018 risk accumulators (`PositionStore`, `FirmPositionStore`, `DailyVolumeStore`, `FirmDailyVolumeStore`), `LimitResolver`, `AccountRiskConfigRegistry`, `RiskAccumulatorPersister` (JDBC only), `RiskConfigReloader`, `RiskAdminCommandHandler`, `OpenOrderTracker`, `FirmOpenOrderTracker`, `ShortSaleStateCache`, `ActiveRfqSet`, `PreTradeValidator` |
| `RateLimitConfiguration` | `@Configuration` | Always (T-0375: no longer conditional on `market.rate-limit.enabled`) | Wires `RateLimitSettings`, `SessionRateLimitOverrides`, `RateLimitKeys` and its registrar, `MessageWeightTable`, `RateLimitMetrics`, `RateLimitChecker`, `SessionRateLimitContextFactory`, `RateLimitConfigReloader` (Feature 027) |
| `DropCopyConfiguration` | `@Configuration` `@ConditionalOnProperty(name = "market.drop-copy.enabled", havingValue = "true")` | Drop copy enabled, off a matching cluster | T-0606 (ADR 064 section 5): wires `DropCopyService` in a gateway off a matching cluster, fed by the outbound poller (every fill to its pairer) and RFQ's trades; on a matching cluster a gateway with drop copy is refused at start (`GatewayCountCheck`). Passes `market.drop-copy.trd-sub-type.order-book` / `.rfq` to `ArtioTradeCaptureReportBuilder.setTrdSubTypes` (below -1 stops the start) |
| `EodConfiguration` | `@Configuration` `@ConditionalOnProperty(name = "market.eod.output-dir")` | EOD output directory configured | Wires `EodController`, `EodProcessor` (both settlement modes, T-0253), `SettlementPositionAccumulator`, `SettlementFormat`, `BusinessCalendar`, `EodMetrics` and the settlement sources (T-0599, ADR 062: nothing saved but the settlement files). `MatchingSources`: on a matching cluster one `Source` for each shard (`ShardSettlementRecords`, filled by `ClusterSettlementSources`' `OutputFollower` from each shard's output recording, started by the end-of-day run's start-up; `market.eod.replay-endpoint` required), else one: `SettlementEventLog` (persistence: the matching event log joined with the order contexts) or `InProcessSettlementCapture` (no persistence: the matching event stream, in memory), each with `RecordDayEnds`. T-0307 (ADR 049 §2): where RFQ runs, `RfqSettlementSource`: on RFQ's cluster `RfqSettlementRecords` over RFQ's output (T-0617; was `RfqSettlementJournal` over the RFQ event journal; legs below schema version 10 left out, T-0599), else a second `InProcessSettlementCapture` filled by the RFQ poller's trade listener (`acceptRfq`), with its `RecordDayEnds`; each source added with `EodProcessor.addSource`. `EndOfDayRun.setRfqCut` sends the RFQ `EOD_CUT` with matching's `CLOSE_DAY`, after the RFQ cuts of the earlier dates the RFQ source lacks (ADR 061 section 3). Removed by T-0599: `EodWatermark`, `FileEodWatermark`, `InMemoryEodWatermark`, `SettlementCuts` and the RFQ floor |
| `EndOfDayConfiguration` | `@Configuration` | `session-active` | The end of day (T-0238, ADR 040), rewritten by T-0523 (ADR 061): `EndOfDayRun` (sends `CLOSE_DAY` through `VenueCommandSender`, waits up to `market.eod.close-timeout` from `EodProperties` for every shard's `DAY_CLOSED`, answers `COMPLETED`, `ALREADY_COMPLETED`, `STARTED`, `WAITING` or `FAILED`, then the move to `PRE_OPEN` and the settlement catch-up by `EodController.isSettled`), its triggers, and `ShardDays` (each shard's date from its records, the poller's `DayClosedListener`). Its `DAY_CLOSED` listener resets the daily volumes at each shard's close with outcome closed: `DailyVolumeStore.resetInstruments` of the shard's instruments on a matching cluster, `resetAll` off one. `EndOfDayLedger` (`end-of-day.last`), `EndOfDayRun.onCut` and the run's own volume reset are removed; `market.eod.state-dir` stops the venue at start-up (`MarketConfigValidator`). `VenueCommandSender` is the gateway's one sender of venue commands (`CLOSE_DAY`, kill switches and their release, a venue-wide `STATE_TRANSITION`): ids `[0:1][producer:12][count:51]`, a queue per shard under one lock, offered without waiting (`ClusterSessionTransport.offer`) every millisecond; `GatewayStateInstaller` seeds `ShardDays` from the read-back and calls its `takeUp` before the acceptor opens; `SequencerAdminCommandHandler` sends kill switches and venue-wide state changes through it on a cluster |

---

## 3. Property Binding -- MarketProperties

`MarketProperties` is a typed nested Java record bound via `@ConfigurationProperties(prefix = "market")`. It is the single source of truth for all `market.*` configuration in the application context.

```java
@ConfigurationProperties(prefix = "market")
public record MarketProperties(
    Topology topology,
    ConfigSource config,
    Matching matching,
    OrderEntry orderEntry,
    MarketData marketData,
    PreTrade preTrade,
    TransportConfig transport,
    CodecConfig codec,
    Metrics metrics,
    Persistence persistence,
    Sessions sessions,
    SessionStore session,
    Rfq rfq,
    Lease lease,
    Sequencer sequencer,
    Admin admin,
    RateLimit rateLimit,
    Risk risk,
    DropCopy dropCopy,
    List<InstrumentConfig> instruments
) {

    // --- Enums ---

    public enum Topology {
        SINGLE_PROCESS, MULTI_PROCESS_LOCAL, MULTI_MACHINE
    }

    // --- Nested records ---

    public record ConfigSource(
        Source source,           // YAML (default) | JDBC
        DatasourceConfig datasource
    ) {
        public enum Source { YAML, JDBC }
    }

    public record DatasourceConfig(
        String url,
        String username,
        String password
    ) {}

    public record Matching(
        int threadCount,                         // default 4
        CancelReplacePriority cancelReplacePriority,
        SelfMatchPrevention selfMatchPrevention,
        MarketOrderNoLiquidity marketOrderNoLiquidity,
        MarketOrderPriceProtection marketOrderPriceProtection,
        MarketOrderCollar marketOrderCollar,
        int orderStatePoolSize,                  // default = max-resting-orders
        PoolExhaustionPolicy poolExhaustionPolicy, // REJECT | THROW
        int maxPriceLevelsPerInstrument,         // default 500; caps ArrayDeque pool; Rule 12 rejects beyond cap
        StopTriggerMode stopTriggerMode,         // DEFERRED (default) | INLINE
        int stopTriggerBatchSize,                // default 10; DEFERRED mode only
        int stopCascadeDepthLimit,               // default 8; INLINE mode only
        int stopTriggerFanOutLimit,              // default 50; both modes
        IcebergConfig iceberg
    ) {
        public enum CancelReplacePriority {
            RESET_ON_ANY_CHANGE, PRESERVE_ON_DECREASE_ONLY
        }
        public enum SelfMatchPrevention {
            NONE, CANCEL_AGGRESSIVE, CANCEL_RESTING, CANCEL_BOTH
        }
        public enum MarketOrderNoLiquidity {
            CANCEL, HOLD, REJECT_IF_EMPTY
        }
        public enum MarketOrderPriceProtection { NONE, COLLAR }
        public enum PoolExhaustionPolicy { REJECT, THROW }
        public enum StopTriggerMode { DEFERRED, INLINE }

        public record MarketOrderCollar(
            CollarReference reference,  // LAST_TRADE | BEST_OPPOSITE
            int widthBps
        ) {
            public enum CollarReference { LAST_TRADE, BEST_OPPOSITE }
        }

        public record IcebergConfig(
            DisplayPriorityRule displayPriorityRule // SAME_PRIORITY | DISPLAY_FIRST
        ) {
            public enum DisplayPriorityRule { SAME_PRIORITY, DISPLAY_FIRST }
        }
    }

    public record OrderEntry(int port) {}      // FIX order-entry acceptor port

    public record MarketData(
        int port,                              // FIX market-data acceptor port
        int depth,                             // server-wide depth (e.g. 1, 5, 10)
        int ioThreads,                         // I/O thread count (default 1)
        int poolSize,                          // BookChanged buffer pool size per instrument (default 4)
        int queueCapacity,                     // BookChanged SPSC queue capacity per instrument (default 16)
        List<FieldGroup> fields,               // enabled field groups (DEPTH always implicit)
        int rfqFillQueueCapacity,              // capacity of SpscArrayQueue<FillEvent> / MpscArrayQueue<FillEvent> (default 4096)
        SinkConfig sink
    ) {
        public record SinkConfig(
            boolean enabled,
            String type,                       // questdb | timescaledb | influxdb
            int batchSize,                     // default 1000
            int flushIntervalMs,               // default 1000
            int queueCapacity                  // SPSC queue capacity between market-data thread and sink thread (default 65536)
        ) {}
    }

    public record PreTrade(
        int maxRestingOrders,
        PriceBand priceBand,
        TradingHours tradingHours
    ) {
        public record PriceBand(
            boolean enabled,
            PriceBandReference reference,      // LAST_TRADE | BEST_OPPOSITE
            int widthBps
        ) {
            public enum PriceBandReference { LAST_TRADE, BEST_OPPOSITE }
        }

        public record TradingHours(
            String open,                       // cron expression
            String close,                      // cron expression
            String timezone                    // ZoneId string
        ) {}
    }

    public record TransportConfig(
        TransportType type,                    // IN_PROCESS | SOCKET | HIGH_PERF
        String matchingHost,
        int matchingPort,
        String marketDataHost,
        int marketDataPort,
        int inboundQueueCapacity,              // default 4096
        int outboundQueueCapacity              // default 4096
    ) {
        public enum TransportType { IN_PROCESS, SOCKET, HIGH_PERF }
    }

    public record CodecConfig(
        CodecType type                         // SBE | TEXT
    ) {
        public enum CodecType { SBE, TEXT }
    }

    public record Metrics(
        boolean enabled,
        int reportingIntervalSeconds,          // default 10
        int latencySampleRate,                 // every Nth command
        MetricsExport export
    ) {
        public record MetricsExport(
            List<String> types                 // [prometheus, statsd]
        ) {}
    }

    public record Persistence(
        boolean enabled,
        int snapshotIntervalSeconds,           // default 300
        String commandLogPath,
        String eventLogPath,
        String snapshotPath
    ) {}

    public record Tls(
        String keystorePath,                   // PKCS12 keystore path
        String keystorePassword,               // injected via MARKET_TLS_KEYSTORE_PASSWORD env var
        String truststorePath,                 // required when requireClientCert=true
        String truststorePassword,             // injected via MARKET_TLS_TRUSTSTORE_PASSWORD env var
        boolean requireClientCert,             // default true (mTLS on ports A and C)
        String minProtocol                     // default "TLSv1.2"
    ) {}

    public record Sessions(
        HeartbeatPolicy heartbeatPolicy,
        SeqNumResetPolicy seqNumResetPolicy,
        DoubleLogonPolicy doubleLogonPolicy,
        int minHeartbeatInterval,              // default 5
        int maxAuthFailures,                   // default 5 (Rule S-09)
        int authFailureWindowSeconds,          // default 60 (Rule S-09)
        int authLockoutSeconds,                // default 300 (Rule S-09)
        String acceptorCompId,                 // shared acceptor CompID (e.g. "MARKET")
        List<SessionConfig> list               // infrastructure sessions only (firmId=0)
    ) {
        public enum HeartbeatPolicy { SERVER_WINS, CLIENT_WINS }
        public enum SeqNumResetPolicy { CONTINUE, RESET_ON_LOGON, HONOR_RESET_FLAG }
        public enum DoubleLogonPolicy { FORCE_LOGOUT_OLD, REJECT_NEW }
    }

    public record SessionConfig(
        String senderCompId,                   // optional; inherits from acceptorCompId
        String targetCompId,
        int heartbeatInterval,                 // default 30
        boolean cancelOnDisconnect,            // default true
        String allowedInstruments,             // "*" or comma-separated ids
        String sessionType                     // ORDER_ENTRY | DROP_COPY | MARKET_DATA | RFQ
    ) {}

    /**
     * Firm definition with nested session list. Sessions inherit the firm's
     * identity; drop-copy and order-entry sessions under the same firm share
     * a firmId for TCR fan-out and risk aggregation.
     */
    public record Firm(
        String name,                           // required, unique across all firms
        Integer id,                            // optional; auto-assigned if absent
        boolean smpEnabled,                    // self-match prevention for this firm
        List<SessionConfig> sessions           // firm-affiliated sessions
    ) {}

    public record SessionStore(
        StoreType storeType,                   // FILE | MEMORY
        String storePath,
        String logPath,
        ReferencePrice referencePrice
    ) {
        public enum StoreType { FILE, MEMORY }

        public record ReferencePrice(
            ReferencePriceStoreType storeType,  // NONE | FILE | JDBC
            String filePath
        ) {
            public enum ReferencePriceStoreType { NONE, FILE, JDBC }
        }
    }

    public record Rfq(
        boolean enabled,
        int maxConcurrentRfqs,                 // default 1024
        int maxDealers,                        // default 64
        QuoteWindow quoteWindow,
        QuoteType quoteType,
        QuoteSelection quoteSelection,
        Anonymization anonymization,
        ExecutionMode executionMode,
        int selectionTimeoutSeconds,
        RfqDealerFeedback dealerFeedback,      // market-api enum; default TRADED_AWAY (T-0314)
        Boolean showSizeToDealers,             // default true (T-0312); group and instrument override
        long minQuoteSize,                     // default 0, none (T-0358); group and instrument override
        RfqQuoteLife quoteLife                 // default PAST_CLOSE (T-0361); group and instrument override
    ) {
        public enum ExecutionMode { EXPLICIT, AUTO_BEST }

        public record QuoteWindow(
            WindowType defaultType,
            int timerSeconds
        ) {
            public enum WindowType {
                TIMER, MIN_DEALER, REQUESTER_CLOSE, FIRST_RESPONSE
            }
        }

        public record QuoteType(
            QuoteTypeDefault defaultValue       // INDICATIVE | TRADEABLE
        ) {
            public enum QuoteTypeDefault { INDICATIVE, TRADEABLE }
        }

        public record QuoteSelection(
            SelectionStrategy strategy
        ) {
            public enum SelectionStrategy {
                BEST_PRICE, BEST_PRICE_AND_SIZE, WEIGHTED
            }
        }

        public record Anonymization(
            RfqDisclosure strategy,            // market-api enum; default ANONYMOUS (T-0313)
            int minDealers                     // default 1 (T-0313)
        ) { }
    }

    public record Lease(
        LeaseType type,                        // IN_MEMORY | ETCD
        int ttlSeconds,                        // default 10
        int heartbeatIntervalSeconds,          // default 3
        EtcdConfig etcd
    ) {
        public enum LeaseType { IN_MEMORY, ETCD }

        public record EtcdConfig(
            List<String> endpoints              // e.g. ["http://localhost:2379"]
        ) {}
    }

    public record Sequencer(
        int connectTimeoutMs,                  // default 5000
        int backoffInitialMs,                  // default 1000
        int backoffMaxMs,                      // default 30000
        int startupMaxWaitSeconds,             // default 60
        int drainTimeoutMs                     // default 10000
    ) {}

    public record Admin(
        boolean enabled,                       // default true
        AdminFix fix,
        AdminRest rest,
        AdminTransportConfig transport,
        int commandRateLimit                   // default 20; per-connection state-changing cmd/s (Rule AD-17)
    ) {
        public record AdminFix(
            int port,
            List<String> authorizedCompIds
        ) {}

        public record AdminRest(
            int port,
            String bindAddress,                // default "127.0.0.1"
            String credentialsPath,
            int maxAuthFailures,               // default 5
            int authLockoutSeconds             // default 900
        ) {}

        public record AdminTransportConfig(
            String type,                       // IN_PROCESS | SOCKET
            int timeoutMs,                     // default 5000
            String sessionHost,                // default "localhost"
            int sessionPort,                   // required in Topology B/C
            String sequencerHost,              // default "localhost"
            int sequencerPort,                 // required in Topology B/C
            String matchingHost,               // default "localhost"
            int matchingPort,                  // required in Topology B/C
            String marketDataHost,             // default "localhost"
            int marketDataPort,                // required in Topology B/C
            AdminTransportTls tls
        ) {
            public record AdminTransportTls(
                boolean enabled                // required true for Topology C
            ) {}
        }
    }

    // T-0375: market.rate-limit.* binds to its own @ConfigurationProperties record,
    // RateLimitProperties (enabled; session: capacity, refill-per-second, action, queue,
    // disconnect, extension; weights incl. mass-cancel; warning-threshold-pct; otr).
    // The firm record is gone and market.rate-limit.firm.* is refused at boot.
    // A session's overrides are SessionsProperties.SessionConfig.rateLimit
    // (SessionRateLimitProperties). See docs/tech-design/features/027-rate-limiting.md.

    public record Risk(
        long maxNetLongPosition,        // -1 = not configured
        long maxNetShortPosition,
        long maxGrossPosition,
        long maxDailyQty,
        long maxDailyNotional,
        long maxOpenExposure,
        long maxFirmOpenExposure,
        long maxOrderNotional,
        Persist persist
    ) {
        public record Persist(
            boolean enabled,            // persist accumulators to JDBC (requires config.source=JDBC)
            int flushIntervalMs         // default 5000
        ) {}
    }

    public record DropCopy(
        boolean enabled             // default false; gates DropCopyConfiguration
    ) {}

    public record InstrumentConfig(
        int id,
        String symbol,
        String tick,                           // decimal, e.g. "0.01"; required (ADR 046)
        String lowestPrice,                    // decimal; nullable -- no constraint if absent
        String highestPrice,
        Long minQty,
        Long maxQty,
        Integer lotSize,
        PriceBandInstrument priceBand,
        Integer minDisplayQty,                 // iceberg minimum display quantity
        int shard                              // matching shard assignment (default 0)
    ) {
        public record PriceBandInstrument(
            boolean enabled,
            PriceBandReference reference,
            int widthBps
        ) {
            public enum PriceBandReference { LAST_TRADE, BEST_OPPOSITE }
        }
    }
}
```

---

## 4. Bean Definitions per Configuration Class

### 4.1 TopologyAConfiguration

Activated by `@Profile("topology-a")`. Wires all layers into a single JVM with in-process transports.

```java
@Configuration
@Profile("topology-a")
public class TopologyAConfiguration {

    /** Inbound: session threads -> matching thread (MPSC). No codec. */
    @Bean
    public Transport<MatchingCommand, MatchingEvent> matchingTransport(
            MarketProperties props) {
        return new InProcessTransport<>(
            props.transport().inboundQueueCapacity(),
            props.transport().outboundQueueCapacity());
    }

    /** Embedded sequencer counter -- no separate thread, no durable log. */
    @Bean
    public SequencerProcessor embeddedSequencer() {
        return SequencerProcessor.embedded(); // trivial counter
    }

    /** Off-path queue: matching -> market data consumer (in-memory SPSC). */
    @Bean
    public SpscArrayQueue<BookChangedBuffer> bookChangedQueue(
            MarketProperties props) {
        return new SpscArrayQueue<>(props.transport().outboundQueueCapacity());
    }

    /** Off-path queue: matching -> audit consumer (in-memory SPSC). Not built: since T-0307 audit
     *  in Topology A is fed by the pollers (AuditFeed, AuditConfiguration). */
    @Bean
    public SpscArrayQueue<MatchingEvent> auditQueue(
            MarketProperties props) {
        return new SpscArrayQueue<>(props.transport().outboundQueueCapacity());
    }

    /** RFQ inbound transport (Topology A -- in-process, no RFQ sequencer). */
    @Bean
    @ConditionalOnProperty(name = "market.rfq.enabled", havingValue = "true")
    public Transport<RfqCommand, RfqEvent> rfqTransport(
            MarketProperties props) {
        return new InProcessTransport<>(
            props.transport().inboundQueueCapacity(),
            props.transport().outboundQueueCapacity());
    }

    /** Lease manager: in-memory (single process, always holds lease). */
    @Bean
    public LeaseManager matchingLeaseManager() {
        return new InMemoryLeaseManager();
    }

    @Bean
    @ConditionalOnProperty(name = "market.rfq.enabled", havingValue = "true")
    public LeaseManager rfqLeaseManager() {
        return new InMemoryLeaseManager();
    }

    @Bean
    public LeaseManager marketDataLeaseManager() {
        return new InMemoryLeaseManager();
    }
}
```

**Key characteristics:**
- No `Codec` bean created -- `InProcessTransport` passes object references directly.
- No `SequencerLogTransport`, `DurableTransport`, `SnapshotWriter`, `SnapshotLoader`, `WatermarkStore`, or `EventLogWriter` beans.
- `LeaseManager` is `InMemoryLeaseManager` -- always held, no etcd dependency.
- Audit and market data consume from in-memory SPSC queues. (As built, T-0307: audit is fed by the session layer's pollers through `AuditFeed`.)

### 4.2 TopologyBCConfiguration

Activated for multi-process topologies. Wires network transports, codecs, persistence, and etcd-based lease management.

```java
@Configuration
@Profile({"topology-b", "topology-c"})
public class TopologyBCConfiguration {

    /** Network transport: session -> sequencer. */
    @Bean
    public Transport<MatchingCommand, MatchingEvent> matchingTransport(
            MarketProperties props,
            Codec<MatchingCommand, MatchingEvent> codec) {
        return switch (props.transport().type()) {
            case SOCKET -> new SocketTransport<>(
                props.transport().matchingHost(),
                props.transport().matchingPort(),
                codec);
            case HIGH_PERF -> new HighPerfTransport<>(
                props.transport().matchingHost(),
                props.transport().matchingPort(),
                codec);
            default -> throw new IllegalArgumentException(
                "IN_PROCESS transport not valid in topology-b/c");
        };
    }

    /** Codec: SBE (production) or TEXT (debugging). */
    @Bean
    public Codec<MatchingCommand, MatchingEvent> matchingCodec(
            MarketProperties props) {
        return switch (props.codec().type()) {
            case SBE -> new SbeCodec<>();
            case TEXT -> new TextCodec<>();
        };
    }

    /** Sequencer log transport: matching layer tails the sequencer's
     *  Chronicle Queue command log. */
    @Bean
    public SequencerLogTransport sequencerLogTransport(
            MarketProperties props) {
        return new SequencerLogTransport(
            props.persistence().commandLogPath());
    }

    /** BookChanged log transport: market data layer tails the
     *  matching layer's BookChanged Chronicle Queue (Topology B)
     *  or Aeron multicast (Topology C). */
    @Bean
    public BookChangedLogTransport bookChangedLogTransport(
            MarketProperties props) {
        if (props.topology() == Topology.MULTI_MACHINE) {
            return BookChangedLogTransport.aeron(
                props.transport().marketDataHost(),
                props.transport().marketDataPort());
        }
        return BookChangedLogTransport.chronicleQueue(
            props.persistence().eventLogPath());
    }

    /** Lease manager: etcd-backed for primary/standby coordination. */
    @Bean
    public LeaseManager matchingLeaseManager(MarketProperties props) {
        return new EtcdLeaseManager(
            props.lease().etcd().endpoints(),
            "market/matching/lease/shard-0",
            props.lease().ttlSeconds(),
            props.lease().heartbeatIntervalSeconds());
    }

    @Bean
    @ConditionalOnProperty(name = "market.rfq.enabled", havingValue = "true")
    public LeaseManager rfqLeaseManager(MarketProperties props) {
        return new EtcdLeaseManager(
            props.lease().etcd().endpoints(),
            "market/rfq/lease/shard-0",
            props.lease().ttlSeconds(),
            props.lease().heartbeatIntervalSeconds());
    }

    @Bean
    public LeaseManager marketDataLeaseManager(MarketProperties props) {
        return new EtcdLeaseManager(
            props.lease().etcd().endpoints(),
            "market/market-data/lease",
            props.lease().ttlSeconds(),
            props.lease().heartbeatIntervalSeconds());
    }
}
```

### 4.3 SessionConfiguration

```java
@Configuration
public class SessionConfiguration {

    @Bean
    public MarketAcceptor marketAcceptor(
            MarketProperties props,
            ParticipantRegistry participantRegistry,
            InstrumentRegistry instrumentRegistry,
            OrderContextStore orderContextStore,
            SessionDispatcher sessionDispatcher,
            @Autowired(required = false) Transport<RfqCommand, RfqEvent> rfqTransport,
            MarketStateManager marketStateManager,
            LastTradePriceCache lastTradePriceCache,
            BestPriceCache bestPriceCache,
            GtdExpiryMonitor gtdExpiryMonitor,
            PendingCancelAllRegistry pendingCancelAllRegistry,
            @Autowired(required = false) DropCopyDispatcher dropCopyDispatcher,
            ExecIdGenerator execIdGenerator,
            RecoveryHealthIndicator recoveryHealth) {
        SessionSettings sessionSettings = buildQfjSessionSettings(props);
        return new MarketAcceptor(
            participantRegistry,
            instrumentRegistry,
            orderContextStore,
            sessionDispatcher,
            rfqTransport,
            marketStateManager,
            lastTradePriceCache,
            bestPriceCache,
            gtdExpiryMonitor,
            pendingCancelAllRegistry,
            dropCopyDispatcher,
            execIdGenerator,
            sessionSettings,
            recoveryHealth::isUp);
    }

    /**
     * Builds QFJ SessionSettings from MarketProperties.sessions config.
     * Reads heartbeat interval, sequence number reset policy, session IDs.
     */
    private SessionSettings buildQfjSessionSettings(MarketProperties props) {
        // Implementation reads props.sessions() and produces a QFJ SessionSettings
        // object with one SessionID per configured session entry.
        SessionSettings settings = new SessionSettings();
        // ... field population from props.sessions() ...
        return settings;
    }

    @Bean
    public OrderContextStore orderContextStore(MarketProperties props) {
        return new OrderContextStore();
    }

    @Bean
    public FIXTranslator fixTranslator(
            MarketProperties props,
            PreTradeValidator preTradeValidator) {
        return new FIXTranslator(props.instruments(), preTradeValidator);
    }

    // PreTradeValidator bean is provided by PreTradeConfiguration (§4.3b).
    // Do NOT duplicate here — Spring would throw NoUniqueBeanDefinitionException.

    @Bean
    public LastTradePriceCache lastTradePriceCache(
            ReferencePriceStore referencePriceStore) {
        var cache = new LastTradePriceCache();
        referencePriceStore.loadInto(cache);  // seed from persistent store
        return cache;
    }

    @Bean
    public BestPriceCache bestPriceCache() {
        return new BestPriceCache();
    }

    @Bean
    public MarketStateManager marketStateManager() {
        return new MarketStateManager();
    }

    @Bean
    public ExecutionReportBuilder executionReportBuilder(
            OrderContextStore orderContextStore,
            LastTradePriceCache lastTradePriceCache,
            BestPriceCache bestPriceCache) {
        return new ExecutionReportBuilder(
            orderContextStore, lastTradePriceCache, bestPriceCache);
    }

    @Bean
    public SessionDispatcher sessionDispatcher(
            MarketProperties props,
            Transport<MatchingCommand, MatchingEvent> matchingTransport) {
        return new SessionDispatcher(props.instruments(), matchingTransport);
    }

    @Bean
    public GtdExpiryMonitor gtdExpiryMonitor(
            Transport<MatchingCommand, MatchingEvent> matchingTransport) {
        return new GtdExpiryMonitor(matchingTransport);
    }

    @Bean
    public KillSwitchRegistry killSwitchRegistry() {
        // Always starts empty. KillSwitchRegistry constructor logs a WARN
        // to alert operators that kill switch state is not persisted across restarts.
        return new KillSwitchRegistry();
    }

    @Bean
    public KillSwitchNotifier killSwitchNotifier() {
        return new KillSwitchNotifier();
    }

    @Bean
    public ParticipantSuspensionRegistry participantSuspensionRegistry() {
        return new ParticipantSuspensionRegistry();
    }

    @Bean
    public PendingCancelAllRegistry pendingCancelAllRegistry() {
        return new PendingCancelAllRegistry();
    }

    @Bean
    public ExecIdGenerator execIdGenerator(MarketProperties props) {
        // Counter persisted to {event-log-path}/exec_id.dat across restarts (Topology B/C).
        // In Topology A, persistence paths are null — ExecIdGenerator uses an in-memory
        // counter starting at 1 (no persistence across restarts, acceptable for single-process).
        String path = props.persistence() != null ? props.persistence().eventLogPath() : null;
        return new ExecIdGenerator(path);
    }

    @Bean
    public DuplicateEventFilter duplicateEventFilter(MarketProperties props) {
        // One per-shard high-water mark slot. Primed by EventLogCatchUpReader (Topology B/C).
        // Injected into SessionHandler via MarketAcceptor — SessionHandler calls
        // duplicateEventFilter.accept(event) before processing each MatchingEvent from SPSC.
        // In Topology A: never primed (no EventLogCatchUpReader), so all high-water marks
        // remain at 0 and all events pass through (correct — no failover replay in Topology A).
        int shardCount = props.matching().threadCount();
        return new DuplicateEventFilter(shardCount);
    }

    @Bean
    public SessionTradingStateCache sessionTradingStateCache(
            MarketProperties props) {
        var cache = new SessionTradingStateCache();
        // Pre-populate all configured instruments in CONTINUOUS state (default).
        // TradingScheduler and admin commands update state at runtime.
        props.instruments().forEach(i ->
            cache.setState(i.id(), TradingState.CONTINUOUS));
        return cache;
    }

    @Bean
    public QuiescenceMonitor quiescenceMonitor(
            SessionDispatcher sessionDispatcher,
            MarketProperties props) {
        return new QuiescenceMonitor(sessionDispatcher, props.session());
    }

    @Bean
    public SessionAdminCommandHandler sessionAdminCommandHandler(
            ParticipantSuspensionRegistry participantSuspensionRegistry,
            KillSwitchRegistry killSwitchRegistry,
            OrderContextStore orderContextStore) {
        return new SessionAdminCommandHandler(
            participantSuspensionRegistry,
            killSwitchRegistry,
            orderContextStore);
    }
}
```

### 4.3a SessionRegistryConfiguration

```java
@Configuration
public class SessionRegistryConfiguration {

    /**
     * Loads firm and participant configuration from YAML or JDBC source.
     * Must be instantiated before FirmRegistry and ParticipantRegistry so
     * that load() is called exactly once.
     */
    @Bean
    public FirmConfigLoader firmConfigLoader(
            MarketProperties props,
            @Autowired(required = false) DataSource dataSource) {
        return switch (props.config().source()) {
            case JDBC -> new JdbcFirmConfigLoader(dataSource);
            case YAML -> new YamlFirmConfigLoader(props);
        };
    }

    @Bean
    public FirmRegistry firmRegistry(FirmConfigLoader firmConfigLoader) {
        return firmConfigLoader.loadFirmRegistry();
    }

    @Bean
    public ParticipantRegistry participantRegistry(
            MarketProperties props,
            FirmConfigLoader firmConfigLoader) {
        return firmConfigLoader.loadParticipantRegistry(props.sessions().list());
    }

    @Bean
    public InstrumentRegistry instrumentRegistry(MarketProperties props) {
        var registry = new InstrumentRegistry();
        for (var cfg : props.instruments()) {
            registry.register(
                cfg.id(), cfg.symbol(), cfg.tickUnits(),           // decimals parsed to × 10⁹
                cfg.lowestPriceUnits(), cfg.highestPriceUnits(),
                cfg.minQty(), cfg.maxQty(),
                cfg.lotSize(), cfg.priceBand(),
                cfg.minDisplayQty(), cfg.shard());
        }
        return registry;
    }

    @Bean
    public AccountRegistry accountRegistry() {
        // Accounts assigned on first use; no startup seeding required.
        return new AccountRegistry();
    }
}
```

---

### 4.3b PreTradeConfiguration

```java
@Configuration
public class PreTradeConfiguration {

    // --- Feature 018: risk accumulators and limit resolution ---

    @Bean
    public OpenOrderTracker openOrderTracker() {
        return new OpenOrderTracker();
    }

    @Bean
    // Always created — firm-level accumulators are populated lazily from FirmConfigLoader
    public FirmOpenOrderTracker firmOpenOrderTracker() {
        return new FirmOpenOrderTracker();
    }

    @Bean
    public PositionStore positionStore() {
        return new PositionStore();
    }

    @Bean
    // Always created — firm-level accumulators are populated lazily from FirmConfigLoader
    public FirmPositionStore firmPositionStore() {
        return new FirmPositionStore();
    }

    @Bean
    public DailyVolumeStore dailyVolumeStore() {
        return new DailyVolumeStore();
    }

    @Bean
    // Always created — firm-level accumulators are populated lazily from FirmConfigLoader
    public FirmDailyVolumeStore firmDailyVolumeStore() {
        return new FirmDailyVolumeStore();
    }

    @Bean
    public ShortSaleStateCache shortSaleStateCache() {
        // Starts empty. Locate state is populated on first short-sell check.
        return new ShortSaleStateCache();
    }

    @Bean
    @ConditionalOnProperty(name = "market.rfq.enabled", havingValue = "true")
    public ActiveRfqSet activeRfqSet() {
        return new ActiveRfqSet();
    }

    @Bean
    public AccountRiskConfigRegistry accountRiskConfigRegistry(
            FirmConfigLoader firmConfigLoader) {
        // Loaded from same YAML/JDBC source as firm and participant config.
        return firmConfigLoader.loadAccountRiskConfig();
    }

    @Bean
    public LimitResolver limitResolver(
            MarketProperties props,
            InstrumentRegistry instrumentRegistry,
            ParticipantRegistry participantRegistry,
            FirmRegistry firmRegistry,
            AccountRiskConfigRegistry accountRiskConfigRegistry) {
        return new LimitResolver(
            props.risk(),
            instrumentRegistry,
            participantRegistry,
            firmRegistry,
            accountRiskConfigRegistry);
    }

    @Bean
    @ConditionalOnProperty(name = "market.config.source", havingValue = "JDBC")
    public RiskAccumulatorPersister riskAccumulatorPersister(
            MarketProperties props,
            DataSource dataSource,
            PositionStore positionStore,
            @Autowired(required = false) FirmPositionStore firmPositionStore,
            DailyVolumeStore dailyVolumeStore,
            @Autowired(required = false) FirmDailyVolumeStore firmDailyVolumeStore) {
        return new RiskAccumulatorPersister(
            props.risk().persist(),
            dataSource,
            positionStore, firmPositionStore,
            dailyVolumeStore, firmDailyVolumeStore);
    }

    @Bean
    @ConditionalOnProperty(name = "market.config.source", havingValue = "JDBC")
    public PositionLoader positionLoader(DataSource dataSource) {
        return new PositionLoader(dataSource);
    }

    @Bean
    @ConditionalOnProperty(name = "market.config.source", havingValue = "JDBC")
    public DailyVolumeLoader dailyVolumeLoader(DataSource dataSource) {
        return new DailyVolumeLoader(dataSource);
    }

    @Bean
    public RiskConfigReloader riskConfigReloader(
            FirmRegistry firmRegistry,
            ParticipantRegistry participantRegistry,
            @Autowired(required = false) DataSource dataSource,
            MarketProperties props) {
        return new RiskConfigReloader(
            firmRegistry, participantRegistry, dataSource, props.config().source());
    }

    @Bean
    public RiskAdminCommandHandler riskAdminCommandHandler(
            PositionStore positionStore,
            @Autowired(required = false) FirmPositionStore firmPositionStore,
            DailyVolumeStore dailyVolumeStore,
            @Autowired(required = false) FirmDailyVolumeStore firmDailyVolumeStore,
            @Autowired(required = false) RiskAccumulatorPersister riskAccumulatorPersister) {
        return new RiskAdminCommandHandler(
            positionStore, firmPositionStore,
            dailyVolumeStore, firmDailyVolumeStore,
            riskAccumulatorPersister);
    }

    // --- PreTradeValidator ---

    @Bean
    public PreTradeValidator preTradeValidator(
            MarketProperties props,
            InstrumentRegistry instrumentRegistry,
            LastTradePriceCache lastTradePriceCache,
            BestPriceCache bestPriceCache,
            MarketStateManager marketStateManager,
            SessionTradingStateCache sessionTradingStateCache,
            ParticipantRegistry participantRegistry,
            FirmRegistry firmRegistry,
            OpenOrderTracker openOrderTracker,
            @Autowired(required = false) FirmOpenOrderTracker firmOpenOrderTracker,
            PositionStore positionStore,
            DailyVolumeStore dailyVolumeStore,
            ShortSaleStateCache shortSaleStateCache,
            @Autowired(required = false) ActiveRfqSet activeRfqSet,
            KillSwitchRegistry killSwitchRegistry,
            ParticipantSuspensionRegistry participantSuspensionRegistry,
            @Autowired(required = false) RateLimitChecker rateLimitChecker,
            LimitResolver limitResolver) {
        return new PreTradeValidator(
            instrumentRegistry,
            lastTradePriceCache,
            bestPriceCache,
            marketStateManager,
            sessionTradingStateCache,
            participantRegistry,
            firmRegistry,
            openOrderTracker,
            firmOpenOrderTracker,
            positionStore,
            dailyVolumeStore,
            shortSaleStateCache,
            activeRfqSet,
            killSwitchRegistry,
            participantSuspensionRegistry,
            rateLimitChecker,
            limitResolver,
            props.preTrade());
    }
}
```

---

### 4.3c RateLimitConfiguration

Always active (T-0375). The throttle is wired whatever `market.rate-limit.enabled` says; the switch is a field of `RateLimitSettings`, read on each message, and runtime-adjustable (Feature 027 Rule RL-11).

| Bean | Built from |
|------|-----------|
| `RateLimitSettings` | `RateLimitProperties.defaults()` |
| `SessionRateLimitOverrides` | Every order-entry entry of `market.firms[].sessions[]` and `market.sessions.list[]` (not `DROP_COPY` or `MARKET_DATA`), with its `rate-limit` block (`SessionRateLimitProperties`), keyed by CompID pair |
| `RateLimitKeys`, `ConfigKeyRegistrar` | The venue keys and the per-session keys (`rate-limit.sessions.<sender>:<target>.<field>`), defaults the boot values |
| `MessageWeightTable` | `market.rate-limit.weights.*`, each left out taking its type's default |
| `RateLimitMetrics` | `MicrometerRateLimitMetrics` when a `MeterRegistry` exists, else `RateLimitMetrics.NOOP` |
| `RateLimitChecker` | The weight table, the settings and the metrics |
| `SessionRateLimitContextFactory` | The settings, the checker, the overrides and the extension defaults; logs the capacity-below-weight WARN at boot |
| `RateLimitConfigReloader` | The keys, the settings and the overrides; repeats the WARN after each capacity change |

`RateLimitSettingsValidator` (`com.soliscode.market.app`), run by `MarketConfigValidator`, refuses any `market.rate-limit.firm.*` property and any setting out of range at boot. `TestResetService` calls `RateLimitSettings.requestTestReset()` first, and at step 16 resets only the rate-limit keys whose value differs from their boot default.

The order-entry library's poller runs `ArtioMarketAcceptor::throttleDutyCycle` after each poll (`SessionArtioLibraryConfiguration`), which releases and expires queued messages.

### 4.3c-2 FixpConfiguration (T-0439, Feature 042)

`@Profile("session-active")`, `@ConditionalOnProperty(market.order-entry.fixp.enabled=true)`. The binary order-entry acceptor (FIXP 1.1 with SBE application messages, `market-session`'s `session.fixp`), bound from `FixpProperties` (`market.order-entry.fixp.*`, defaults in the tech design's Settings table).

| Bean | From |
|------|------|
| `FixpSessions` | The registry's sessions whose `protocol` is `FIXP`, from every source (`@DependsOn` `membershipBootstrap` and `firmConfigLoader`); two whose CompIDs differ only in case refused before either is opened; each `FixpSession.open`ed over the stores: `FixpStores.inMemory` in Topology A (`SINGLE_PROCESS`, or no topology), `FixpStores.mapped` under `market.persistence.session-path` otherwise (refused without one), each sized by `retention.*` and the matching shards (`EodConfiguration.matchingShards`) |
| `FixpOrderEntry` | `ArtioMarketAcceptor.orderEntrySessions()`, the sessions, one `FixpOrderRequests` over `orderEntryCore()` as requests and the throttle's replies, `SbeReportEncoder::new` |
| `FixpAcceptor` | `FixpProperties.settings()`, the sessions, a `FixpAuthenticator` over `PasswordAuthenticator` and `AuthFailureThrottler`, `logonGates()`, the venue clock, `System::nanoTime`, `FixpOrderEntry` as handler and listener; closed with the context, after the library poller that polls it |
| `FixpBinder` | Once the context is refreshed, refuses a port equal to one in `BoundPorts.planned()` (the port each acceptor and server records when it is created: order entry, drop copy, FIX market data, the SBE control plane, and HTTP and a management server on its own port in a web application), then binds, unless `market.session.mode=COLD_SPARE`, whose `SessionColdSpareController` binds it after the FIX order-entry engine when named active (a bind asked for before the refresh waits for it); records the port bound (`BoundPorts.FIXP`, the readiness file's `fixp-port`) |

Elsewhere: the order-entry library poller's `afterPoll` is the throttle's duty cycle then `fixpAcceptor.poll()` (`SessionArtioLibraryConfiguration`); the outbound poller takes the FIXP sinks (`addOrderEntrySinks`: after FIX's by session id, before them by participant and offline) and asks the acceptor for the end-of-day cut beside `DailySequenceReset` (`SessionConfiguration`); the order-entry authentication strategy refuses a FIXP session's Logon on the FIX ports, by the registry's protocol; a FIXP session an operator removes is `FixpAcceptor.remove`d, and the configured FIXP CompIDs are reserved against sessions added at runtime (`FixpConfiguration.bindToMembership`). `FixpSettingsValidator` (`com.soliscode.market.app`), run by `MarketConfigValidator` in every process role, refuses at boot: a FIXP session while `enabled` is false; a FIXP session's `session-type` other than `ORDER_ENTRY`, `rfq-role`, `rfq-cancel-on-disconnect`, `heartbeat-interval` or FIX dialect, and, for one from `market_sessions`, its RFQ columns off their defaults (SET-4, SET-5; `market.sessions.list[]` is not read under the JDBC source); a FIXP session's client CompID shared with another session under another acceptor CompID; with FIXP enabled (sessions or not), `FixpFieldLimits.problems` over the instruments and account names, and an open order of a FIXP session, from the order-context replay, whose ClOrdID, OrigClOrdID or Account does not fit its SBE field (design §5.3).

---

### 4.3d DropCopyConfiguration

Activated only when `market.drop-copy.enabled=true`.

```java
@Configuration
@ConditionalOnProperty(name = "market.drop-copy.enabled", havingValue = "true")
public class DropCopyConfiguration {

    @Bean
    public TradeReportIdGenerator tradeReportIdGenerator() {
        return new TradeReportIdGenerator();
    }

    @Bean
    public TradeCaptureReportBuilder tradeCaptureReportBuilder(
            OrderContextStore orderContextStore,
            TradeReportIdGenerator tradeReportIdGenerator) {
        return new TradeCaptureReportBuilder(
            orderContextStore, tradeReportIdGenerator);
    }

    @Bean
    public DropCopyDispatcher dropCopyDispatcher(FirmRegistry firmRegistry) {
        // firmIndex is a ConcurrentHashMap<Integer, CopyOnWriteArrayList<DropCopySessionState>>.
        // DropCopyConsumerThread (T-DC) is started by MarketAcceptor on first DROP_COPY session Logon.
        return new DropCopyDispatcher(firmRegistry);
    }
}
```

*T-0606 (ADR 064):* the code above is the design before T-0606. `DropCopyConfiguration` now wires `DropCopyService` (window, sessions, sender) for a gateway off a matching cluster; `TradeReportIdGenerator`, `DropCopyDispatcher` and the queues are gone. On a matching cluster drop copy is the `drop-copy` role: `DropCopyRoleConfiguration` (profile `drop-copy`: an Artio engine and library whose sessions `DropCopySessionHandler` takes, membership and reference data, `DropCopyService`) and `DropCopyRoleReader` (every shard's output from followers, on the `drop-copy-output` thread, from each shard's first record kept; it accepts Logons and is ready once caught up).

**When `market.drop-copy.enabled=false`:** `DropCopyDispatcher` and `TradeCaptureReportBuilder` are not created. `SessionConfiguration.marketAcceptor()` injects both as `@Autowired(required = false)`, receiving `null`. `MarketAcceptor` skips drop copy registration/fan-out when `dropCopyDispatcher` is null.

---

### 4.4 MatchingConfiguration

```java
@Configuration
public class MatchingConfiguration {

    @Bean
    public MatchingThreadPool matchingThreadPool(
            MarketProperties props,
            MdSbeInstrumentRouter instrumentRouter) {
        return new MatchingThreadPool(
            props.matching().threadCount(), instrumentRouter);
    }

    @Bean
    public MdSbeInstrumentRouter instrumentRouter(
            MarketProperties props,
            List<InstrumentProcessor> processors) {
        return new MdSbeInstrumentRouter(props.matching().threadCount(), processors);
    }

    @Bean
    public OrderManager orderManager(MarketProperties props) {
        return new OrderManager(
            props.matching().orderStatePoolSize(),
            props.matching().poolExhaustionPolicy());
    }

    @Bean
    public MatchingEngine matchingEngine(MarketProperties props) {
        return new ClobMatchingEngine(
            props.matching().cancelReplacePriority(),
            props.matching().selfMatchPrevention(),
            props.matching().marketOrderNoLiquidity(),
            props.matching().marketOrderPriceProtection(),
            props.matching().marketOrderCollar(),
            props.matching().iceberg());
    }

    @Bean
    public LeaseHolder matchingLeaseHolder(
            @Qualifier("matchingLeaseManager") LeaseManager leaseManager) {
        return new LeaseHolder(leaseManager);
    }

    /**
     * One InstrumentProcessor per matching shard. Each owns its OrderBook, StopList,
     * InstrumentStateStore, AuctionManager, CircuitBreakerMonitor for its assigned instruments.
     * The list is injected into MdSbeInstrumentRouter for dispatch.
     */
    @Bean
    public List<InstrumentProcessor> instrumentProcessors(
            MarketProperties props,
            OrderManager orderManager,
            MatchingEngine matchingEngine,
            LeaseHolder matchingLeaseHolder,
            CountersManager countersManager) {
        int shardCount = props.matching().threadCount();
        List<InstrumentProcessor> processors = new ArrayList<>(shardCount);
        for (int i = 0; i < shardCount; i++) {
            processors.add(new InstrumentProcessor(
                i, orderManager, matchingEngine,
                new InstrumentStateStore(),
                new AuctionManager(/* auctionStrategy from config */),
                props.matching().stopTriggerMode() == StopTriggerMode.DEFERRED
                    ? new StopList(/* DEFERRED params */) : new StopList(/* INLINE params */),
                matchingLeaseHolder, countersManager));
        }
        return processors;
    }

    /**
     * Handles sequenced admin commands from MdSbeInstrumentRouter (state transitions,
     * kill switch) AND direct admin queries (instrument state, book depth) from
     * AdminTransport in Topology A. Implements AdminCommandHandler interface.
     */
    @Bean
    public AdminCommandProcessor adminCommandProcessor(
            List<InstrumentProcessor> processors,
            OrderManager orderManager) {
        return new AdminCommandProcessor(processors, orderManager);
    }
}
```

### 4.5 RfqConfiguration

```java
@Configuration
@ConditionalOnProperty(name = "market.rfq.enabled", havingValue = "true")
public class RfqConfiguration {

    @Bean
    public RfqEngine rfqEngine(
            MarketProperties props,
            Transport<RfqCommand, RfqEvent> rfqTransport,
            Transport<MatchingCommand, MatchingEvent> matchingTransport,
            RfqLeaseHolder rfqLeaseHolder) {
        return new RfqEngine(
            rfqTransport, matchingTransport, rfqLeaseHolder,
            props.rfq().maxConcurrentRfqs(),
            props.rfq().maxDealers());
    }

    @Bean
    public QuoteWindowManager quoteWindowManager(MarketProperties props) {
        QuoteWindowStrategy strategy = switch (props.rfq().quoteWindow().defaultType()) {
            case TIMER -> new TimerWindowStrategy(
                props.rfq().quoteWindow().timerSeconds());
            case MIN_DEALER -> new MinDealerWindowStrategy();
            case REQUESTER_CLOSE -> new RequesterControlledStrategy();
            case FIRST_RESPONSE -> new FirstResponseStrategy();
        };
        return new QuoteWindowManager(strategy);
    }

    @Bean
    public QuoteSelector quoteSelector(MarketProperties props) {
        QuoteSelectionStrategy strategy = switch (
                props.rfq().quoteSelection().strategy()) {
            case BEST_PRICE -> new BestPriceStrategy();
            case BEST_PRICE_AND_SIZE -> new BestPriceAndSizeStrategy();
            case WEIGHTED -> new WeightedStrategy();
        };
        return new QuoteSelector(strategy);
    }

    // T-0313: the disclosure model has no bean of its own. RfqDealerPolicy reads
    // GroupableField RFQ_DISCLOSURE and RFQ_ANONYMOUS_MIN_DEALERS from each instrument's
    // resolved config (instrument, group, venue) and answers DealerPolicy.disclosure and
    // anonymousMinDealers. The engine's constructor takes no strategy.

    /**
     * Wires RfqTradeReporter as a fill-event producer.
     *
     * The fillEventQueue bean is created by MarketDataConfiguration when LAST_TRADE
     * or SESSION_STATS field groups are enabled. If neither is enabled, the queue
     * bean is absent and RfqTradeReporter receives null -- it skips the enqueue
     * entirely (no overhead when the feature is disabled).
     */
    @Bean
    public RfqTradeReporter rfqTradeReporter(
            Transport<MatchingCommand, MatchingEvent> matchingTransport,
            @Autowired(required = false) Queue<FillEvent> fillEventQueue) {
        return new RfqTradeReporter(matchingTransport, fillEventQueue);
    }

    @Bean
    public RfqLeaseHolder rfqLeaseHolder(
            @Qualifier("rfqLeaseManager") LeaseManager leaseManager) {
        return new RfqLeaseHolder(leaseManager);
    }
}
```

### 4.6 MarketDataConfiguration

```java
@Configuration
public class MarketDataConfiguration {

    /**
     * Optional fill-event queue. Created only when LAST_TRADE or SESSION_STATS
     * field groups are enabled (market.market-data.fields contains either value).
     *
     * Queue type selection:
     *   - If market.rfq.enabled=false: SpscArrayQueue (single producer -- matching only).
     *   - If market.rfq.enabled=true: MpscArrayQueue (two producers -- matching + RFQ).
     *
     * Capacity governed by market.market-data.rfq-fill-queue-capacity (default 4096).
     * Injected into BookChangeConsumer (consumer) and, when RFQ is enabled,
     * into RfqTradeReporter (producer) via RfqConfiguration.
     */
    /**
     * Created only when LAST_TRADE or SESSION_STATS field groups are enabled.
     * Uses typed MarketProperties.marketData().fields() list — not raw string match.
     */
    @Bean
    @Conditional(FillEventQueueCondition.class)  // checks props.marketData().fields() for LAST_TRADE or SESSION_STATS
    public Queue<FillEvent> fillEventQueue(
            MarketProperties props) {
        int capacity = props.marketData().rfqFillQueueCapacity(); // default 4096
        if (props.rfq() != null && props.rfq().enabled()) {
            // Both matching layer and RFQ thread may produce -- use MPSC
            return new MpscArrayQueue<>(capacity);
        }
        // Only matching layer produces -- SPSC sufficient
        return new SpscArrayQueue<>(capacity);
    }

    @Bean
    public BookChangeConsumer bookChangeConsumer(
            DepthCacheStore depthCacheStore,
            SnapshotEncoder snapshotEncoder,
            IoDispatcher ioDispatcher,
            SnapshotPublisher snapshotPublisher,
            MarketDataLeaseHolder marketDataLeaseHolder,
            @Autowired(required = false) Queue<FillEvent> fillEventQueue) {
        return new BookChangeConsumer(
            depthCacheStore, snapshotEncoder, ioDispatcher,
            snapshotPublisher, marketDataLeaseHolder, fillEventQueue);
    }

    @Bean
    public DepthCacheStore depthCacheStore(MarketProperties props) {
        int instrumentCount = props.instruments().size();
        var store = new DepthCacheStore(instrumentCount);
        Set<FieldGroup> enabledGroups = resolveFieldGroups(props);
        for (var instrument : props.instruments()) {
            store.register(
                instrument.id(),
                new DepthCacheEntry(props.marketData().depth(),
                    instrument.symbol(), enabledGroups));
        }
        return store;
    }

    @Bean
    public MarketDataAcceptor marketDataAcceptor(
            MarketProperties props,
            DepthCacheStore depthCacheStore,
            SubscriptionRegistry subscriptionRegistry,
            SnapshotPublisher snapshotPublisher,
            MarketDataLeaseHolder marketDataLeaseHolder) {
        return new MarketDataAcceptor(
            props.marketData().port(),
            depthCacheStore,
            subscriptionRegistry,
            snapshotPublisher,
            marketDataLeaseHolder);
    }

    @Bean
    public SubscriptionRegistry subscriptionRegistry() {
        return new SubscriptionRegistry();
    }

    @Bean
    public SnapshotPublisher snapshotPublisher(
            SnapshotEncoder snapshotEncoder,
            MarketDataLeaseHolder marketDataLeaseHolder) {
        return new SnapshotPublisher(snapshotEncoder, marketDataLeaseHolder);
    }

    @Bean
    public SnapshotEncoder snapshotEncoder(MarketProperties props) {
        Set<FieldGroup> enabledGroups = resolveFieldGroups(props);
        int maxBufferSize = 4096; // sufficient for depth-10 with all field groups
        return new SnapshotEncoder(enabledGroups, maxBufferSize);
    }

    @Bean
    public IoDispatcher ioDispatcher(
            MarketProperties props,
            SubscriptionRegistry subscriptionRegistry) {
        IoThread[] ioThreads = new IoThread[props.marketData().ioThreads()];
        for (int i = 0; i < ioThreads.length; i++) {
            ioThreads[i] = new IoThread(i);
        }
        return new IoDispatcher(ioThreads, subscriptionRegistry);
    }

    @Bean
    public MarketDataLeaseHolder marketDataLeaseHolder(
            @Qualifier("marketDataLeaseManager") LeaseManager leaseManager) {
        return new MarketDataLeaseHolder(leaseManager);
    }

    /**
     * Topology B/C only: monitors standby lag (distance behind primary's BookChanged stream).
     * Logs WARN when lag exceeds threshold. Read by AdminHealthAggregator for health queries.
     */
    @Bean
    @Profile({"topology-b", "topology-c"})
    public MarketDataStandbyLagMonitor marketDataStandbyLagMonitor(
            BookChangeConsumer bookChangeConsumer,
            MarketDataLeaseHolder marketDataLeaseHolder,
            MarketProperties props) {
        return new MarketDataStandbyLagMonitor(
            bookChangeConsumer, marketDataLeaseHolder,
            props.marketData().haLagWarnThreshold());
    }

    /**
     * Topology B/C only: gates acceptor startup and snapshot publishing until the
     * standby has caught up to within the lag threshold. On lease acquisition,
     * coordinates dump request → catch-up → acceptor start sequence.
     */
    @Bean
    @Profile({"topology-b", "topology-c"})
    public MarketDataHandoffGate marketDataHandoffGate(
            MarketDataStandbyLagMonitor lagMonitor,
            SnapshotPublisher snapshotPublisher,
            MarketDataAcceptor marketDataAcceptor,
            MarketDataLeaseHolder marketDataLeaseHolder) {
        return new MarketDataHandoffGate(
            lagMonitor, snapshotPublisher, marketDataAcceptor, marketDataLeaseHolder);
    }

    /** Resolves enabled FieldGroup set from market.market-data.fields config. */
    private Set<FieldGroup> resolveFieldGroups(MarketProperties props) {
        // DEPTH is always implicitly enabled. Additional groups come from config.
        // Implementation reads props.marketData().fields() list.
        return props.marketData().fields();
    }
}
```

### 4.7 AuditConfiguration

```java
@Configuration
public class AuditConfiguration {

    @Bean
    public AuditEventConsumer auditEventConsumer(
            TradeRecordWriter tradeRecordWriter) {
        return new AuditEventConsumer(tradeRecordWriter);
    }

    /**
     * Topology A: FileTradeRecordWriter (append-only rolling log file).
     * Topology B/C: JdbcTradeRecordWriter (INSERT...ON CONFLICT idempotency).
     * Selection based on persistence.enabled — Topology A has persistence=false.
     */
    @Bean
    @ConditionalOnProperty(name = "market.persistence.enabled", havingValue = "false", matchIfMissing = true)
    public TradeRecordWriter fileTradeRecordWriter() {
        return new FileTradeRecordWriter();
    }

    @Bean
    @ConditionalOnProperty(name = "market.persistence.enabled", havingValue = "true")
    public TradeRecordWriter jdbcTradeRecordWriter(DataSource dataSource) {
        return new JdbcTradeRecordWriter(dataSource);
    }
}
```

### 4.8 PersistenceConfiguration

Only instantiated in Topology B/C when `market.persistence.enabled = true`.

```java
@Configuration
@ConditionalOnProperty(name = "market.persistence.enabled", havingValue = "true")
public class PersistenceConfiguration {

    @Bean
    public SnapshotWriter snapshotWriter(
            MarketProperties props,
            MatchingThreadPool matchingThreadPool) {
        return new SnapshotWriter(
            props.persistence().snapshotPath(),
            matchingThreadPool);
    }

    @Bean
    public SnapshotLoader snapshotLoader(MarketProperties props) {
        return new SnapshotLoader(props.persistence().snapshotPath());
    }

    @Bean
    public SequencerLogReplayer sequencerLogReplayer(
            SequencerLogTransport sequencerLogTransport,
            WatermarkStore watermarkStore) {
        return new SequencerLogReplayer(
            sequencerLogTransport, watermarkStore);
    }

    @Bean
    public WatermarkStore watermarkStore(MarketProperties props) {
        return new WatermarkStore(props.persistence().eventLogPath());
    }

    @Bean
    public EventLogWriter eventLogWriter(MarketProperties props) {
        return new EventLogWriter(props.persistence().eventLogPath());
    }

    @Bean
    public BookChangedLogWriter bookChangedLogWriter(
            MarketProperties props) {
        return new BookChangedLogWriter(
            props.persistence().eventLogPath());
    }

    @Bean
    public AuditEventLogWatermark auditEventLogWatermark(
            MarketProperties props) {
        return new AuditEventLogWatermark(
            props.persistence().eventLogPath());
    }

    @Bean
    public SequenceNumberStore sequenceNumberStore(
            MarketProperties props) {
        return new SequenceNumberStore(
            props.persistence().commandLogPath());
    }

    @Bean
    public SessionEventLogWatermark sessionEventLogWatermark(
            MarketProperties props) {
        return new SessionEventLogWatermark(
            props.persistence().eventLogPath());
    }

    @Bean
    public EventLogCatchUpReader eventLogCatchUpReader(
            SessionEventLogWatermark watermark,
            ExecutionReportBuilder executionReportBuilder) {
        return new EventLogCatchUpReader(watermark, executionReportBuilder);
    }
}
```

### 4.9 MetricsConfiguration

```java
@Configuration
@ConditionalOnProperty(name = "market.metrics.enabled", havingValue = "true")
public class MetricsConfiguration {

    private static final int METADATA_LENGTH = 16 * 1024;
    private static final int VALUES_LENGTH = 16 * 1024;

    @Bean
    public CountersManager countersManager() {
        return new CountersManager(
            new UnsafeBuffer(new byte[METADATA_LENGTH]),
            new UnsafeBuffer(new byte[VALUES_LENGTH]));
    }

    // No registry beans -- those are provided by market-metrics-* modules
    // (PrometheusMetricsAutoConfiguration, StatsdMetricsAutoConfiguration)
}
```

### 4.10 Scheduled Components

```java
@Component
@ConditionalOnProperty(name = "market.metrics.enabled", havingValue = "true")
public class MetricsReporter {

    private final CountersManager countersManager;
    private final MeterRegistry meterRegistry;

    @Scheduled(fixedRateString =
        "${market.metrics.reporting-interval-seconds:10}000")
    public void report() {
        // reads off-heap counter slots via volatile-safe reads
        // computes rates, sliding-window latency min/max/mean
        // updates Micrometer registry gauges and counters
    }
}

@Component
@ConditionalOnProperty(name = "market.persistence.enabled",
    havingValue = "true")
public class SnapshotScheduler {

    private final SnapshotWriter snapshotWriter;

    @Scheduled(fixedRateString =
        "${market.persistence.snapshot-interval-seconds:300}000")
    public void snapshot() {
        snapshotWriter.takeSnapshot();
    }
}

@Component
// created only when trading-hours open/close crons are configured
public class TradingScheduler {

    private final MarketStateManager marketStateManager;

    @Scheduled(cron = "${market.pre-trade.trading-hours.open}",
        zone = "${market.pre-trade.trading-hours.timezone:UTC}")
    public void marketOpen() {
        marketStateManager.setOpen(true);
    }

    @Scheduled(cron = "${market.pre-trade.trading-hours.close}",
        zone = "${market.pre-trade.trading-hours.timezone:UTC}")
    public void marketClose() {
        marketStateManager.setOpen(false);
        // triggers cancel-all for all sessions
    }
}
```

### 4.11 Health Indicators

```java
@Component
public class RecoveryHealthIndicator implements HealthIndicator {

    private volatile boolean recoveryComplete = false;

    public void markRecoveryComplete() {
        this.recoveryComplete = true;
    }

    public boolean isUp() {
        return recoveryComplete;
    }

    @Override
    public Health health() {
        if (recoveryComplete) {
            return Health.up()
                .withDetail("state", "recovery-complete")
                .build();
        }
        return Health.down()
            .withDetail("state", "recovering")
            .build();
    }
}
```

Surfaces on `/actuator/health`. The session layer gates FIX Logon requests until `RecoveryHealthIndicator.isUp()` returns `true`. In Topology A, recovery completes immediately after context refresh. In Topology B/C, recovery completes after snapshot load + sequencer log replay + event log catch-up.

### 4.12 AdminConfiguration

```java
@Configuration
@ConditionalOnProperty(
    name = "market.admin.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class AdminConfiguration {

    /**
     * Typed property record for all market.admin.* keys.
     * Bound by Spring's @ConfigurationProperties mechanism.
     */
    @Bean
    @ConfigurationProperties(prefix = "market.admin")
    public AdminProperties adminProperties() {
        return new AdminProperties();
    }

    /**
     * Resolves symbol <-> instrumentId for admin command validation.
     * Loaded from MarketProperties.instruments at startup; immutable thereafter.
     */
    @Bean
    public AdminInstrumentResolver adminInstrumentResolver(
            MarketProperties props) {
        return new AdminInstrumentResolver(props.instruments());
    }

    /**
     * Structured audit logger for every admin command and its response.
     */
    @Bean
    public AdminCommandLogger adminCommandLogger() {
        return new AdminCommandLogger();
    }

    /**
     * Static translator: FIX field values -> AdminCommandType.
     */
    @Bean
    public AdminFIXTranslator adminFIXTranslator() {
        return new AdminFIXTranslator();
    }

    /**
     * Converts AdminResponse to Spring ResponseEntity with correct HTTP status.
     */
    @Bean
    public AdminResponseConverter adminResponseConverter() {
        return new AdminResponseConverter();
    }

    /**
     * Validates FIX Logon CompIDs against the authorized list.
     */
    @Bean
    public AdminCompIdValidator adminCompIdValidator(
            AdminProperties adminProperties) {
        return new AdminCompIdValidator(
            adminProperties.fix().authorizedCompIds());
    }

    /**
     * Fan-out QUERY_SYSTEM_HEALTH to all four target transports in parallel.
     */
    @Bean
    public AdminHealthAggregator adminHealthAggregator(
            @Qualifier("adminSequencerTransport") AdminTransport sequencerTransport,
            @Qualifier("adminSessionTransport") AdminTransport sessionTransport,
            @Qualifier("adminMatchingTransport") AdminTransport matchingTransport,
            @Qualifier("adminMarketDataTransport") AdminTransport marketDataTransport,
            AdminProperties adminProperties) {
        return new AdminHealthAggregator(
            sequencerTransport,
            sessionTransport,
            matchingTransport,
            marketDataTransport,
            adminProperties.transport().timeoutMs());
    }

    /**
     * Routes each AdminCommand to the correct AdminTransport target.
     */
    @Bean
    public AdminCommandRouter adminCommandRouter(
            @Qualifier("adminSequencerTransport") AdminTransport sequencerTransport,
            @Qualifier("adminSessionTransport") AdminTransport sessionTransport,
            @Qualifier("adminMatchingTransport") AdminTransport matchingTransport,
            @Qualifier("adminMarketDataTransport") AdminTransport marketDataTransport,
            AdminCommandLogger adminCommandLogger,
            AdminHealthAggregator adminHealthAggregator) {
        return new AdminCommandRouter(
            sequencerTransport,
            sessionTransport,
            matchingTransport,
            marketDataTransport,
            adminCommandLogger,
            adminHealthAggregator);
    }

    /**
     * QFJ MessageCracker that translates FIX admin messages -> AdminCommand.
     */
    @Bean
    public AdminFIXHandler adminFIXHandler(
            AdminCommandRouter adminCommandRouter,
            AdminInstrumentResolver adminInstrumentResolver,
            AdminFIXTranslator adminFIXTranslator) {
        return new AdminFIXHandler(
            adminCommandRouter,
            adminInstrumentResolver,
            adminFIXTranslator);
    }

    /**
     * Spring @RestController for /admin/** REST endpoints.
     * Carries Spring annotations as permitted for market-admin controllers.
     */
    @Bean
    public AdminRestController adminRestController(
            AdminCommandRouter adminCommandRouter,
            AdminInstrumentResolver adminInstrumentResolver,
            AdminResponseConverter adminResponseConverter) {
        return new AdminRestController(
            adminCommandRouter,
            adminInstrumentResolver,
            adminResponseConverter);
    }

    /**
     * QFJ ThreadedSocketAcceptor lifecycle wrapper for the admin FIX port.
     * initMethod/destroyMethod bound to start()/stop().
     */
    @Bean(initMethod = "start", destroyMethod = "stop")
    public AdminFIXAcceptor adminFIXAcceptor(
            AdminFIXHandler adminFIXHandler,
            AdminCompIdValidator adminCompIdValidator,
            AdminProperties adminProperties) {
        return new AdminFIXAcceptor(
            adminFIXHandler,
            adminCompIdValidator,
            adminProperties);
    }

    /**
     * Per-connection token-bucket rate limiter for admin commands (Rule AD-17).
     * Limits state-changing commands (types 1-13) to market.admin.command-rate-limit/s.
     * Kill switch commands (types 7-9) and read-only queries (types 14+) are exempt.
     */
    @Bean
    public AdminCommandRateLimiter adminCommandRateLimiter(
            AdminProperties adminProperties) {
        return new AdminCommandRateLimiter(adminProperties.commandRateLimit());
    }

    /**
     * Monotonic AtomicLong counter for AdminCommand correlationId generation.
     * Ensures uniqueness across concurrent FIX and REST sessions (Rule AD-9).
     */
    @Bean
    public AdminCorrelationIdGenerator adminCorrelationIdGenerator() {
        return new AdminCorrelationIdGenerator();
    }

    /**
     * On startup, queries blocked-targets list and emits WARN for each
     * blocked target (partial kill switch detection, Rule KS-15).
     */
    @Bean
    public AdminStartupChecker adminStartupChecker(
            @Qualifier("adminSessionTransport") AdminTransport sessionTransport) {
        return new AdminStartupChecker(sessionTransport);
    }

    // --- Transport beans: Topology A (InProcess) ---

    @Bean
    @Qualifier("adminSequencerTransport")
    @Profile("topology-a")
    public AdminTransport adminSequencerTransportInProcess(
            SequencerAdminCommandHandler sequencerAdminHandler) {
        return new InProcessAdminTransport(sequencerAdminHandler, "sequencer");
    }

    @Bean
    @Qualifier("adminSessionTransport")
    @Profile("topology-a")
    public AdminTransport adminSessionTransportInProcess(
            SessionAdminCommandHandler sessionAdminHandler) {
        return new InProcessAdminTransport(sessionAdminHandler, "session");
    }

    @Bean
    @Qualifier("adminMatchingTransport")
    @Profile("topology-a")
    public AdminTransport adminMatchingTransportInProcess(
            AdminCommandProcessor adminCommandProcessor) {
        // AdminCommandProcessor handles both sequenced commands (from MdSbeInstrumentRouter)
        // and direct admin queries (types 20-22) in Topology A.
        // It implements AdminCommandHandler for direct query dispatch.
        return new InProcessAdminTransport(adminCommandProcessor, "matching");
    }

    @Bean
    @Qualifier("adminMarketDataTransport")
    @Profile("topology-a")
    public AdminTransport adminMarketDataTransportInProcess(
            MarketDataQueryHandler marketDataQueryHandler) {
        // MarketDataQueryHandler handles read-only admin queries (QUERY_INSTRUMENT_STATE
        // routed to market-data for depth/subscription info). Implements AdminCommandHandler.
        // Defined in market-marketdata module; wired here.
        return new InProcessAdminTransport(marketDataQueryHandler, "marketdata");
    }

    // --- Transport beans: Topology B/C (Socket) ---

    @Bean
    @Qualifier("adminSequencerTransport")
    @Profile({"topology-b", "topology-c"})
    public AdminTransport adminSequencerTransportSocket(
            AdminProperties adminProperties) {
        return new SocketAdminTransport(
            adminProperties.transport().sequencerHost(),
            adminProperties.transport().sequencerPort(),
            adminProperties.transport().timeoutMs(),
            "sequencer");
    }

    @Bean
    @Qualifier("adminSessionTransport")
    @Profile({"topology-b", "topology-c"})
    public AdminTransport adminSessionTransportSocket(
            AdminProperties adminProperties) {
        return new SocketAdminTransport(
            adminProperties.transport().sessionHost(),
            adminProperties.transport().sessionPort(),
            adminProperties.transport().timeoutMs(),
            "session");
    }

    @Bean
    @Qualifier("adminMatchingTransport")
    @Profile({"topology-b", "topology-c"})
    public AdminTransport adminMatchingTransportSocket(
            AdminProperties adminProperties) {
        return new SocketAdminTransport(
            adminProperties.transport().matchingHost(),
            adminProperties.transport().matchingPort(),
            adminProperties.transport().timeoutMs(),
            "matching");
    }

    @Bean
    @Qualifier("adminMarketDataTransport")
    @Profile({"topology-b", "topology-c"})
    public AdminTransport adminMarketDataTransportSocket(
            AdminProperties adminProperties) {
        return new SocketAdminTransport(
            adminProperties.transport().marketDataHost(),
            adminProperties.transport().marketDataPort(),
            adminProperties.transport().timeoutMs(),
            "marketdata");
    }
}
```

**Bean summary:**

| Bean | Class | Topology |
|------|-------|---------|
| `adminProperties` | `AdminProperties` | Always |
| `adminInstrumentResolver` | `AdminInstrumentResolver` | Always |
| `adminCommandLogger` | `AdminCommandLogger` | Always |
| `adminFIXTranslator` | `AdminFIXTranslator` | Always |
| `adminResponseConverter` | `AdminResponseConverter` | Always |
| `adminCompIdValidator` | `AdminCompIdValidator` | Always |
| `adminHealthAggregator` | `AdminHealthAggregator` | Always |
| `adminCommandRouter` | `AdminCommandRouter` | Always |
| `adminFIXHandler` | `AdminFIXHandler` | Always |
| `adminRestController` | `AdminRestController` | Always |
| `adminFIXAcceptor` | `AdminFIXAcceptor` | Always |
| `adminSequencerTransport` | `InProcessAdminTransport` | Topology A |
| `adminSessionTransport` | `InProcessAdminTransport` | Topology A |
| `adminMatchingTransport` | `InProcessAdminTransport` | Topology A |
| `adminMarketDataTransport` | `InProcessAdminTransport` | Topology A |
| `adminSequencerTransport` | `SocketAdminTransport` | Topology B/C |
| `adminSessionTransport` | `SocketAdminTransport` | Topology B/C |
| `adminMatchingTransport` | `SocketAdminTransport` | Topology B/C |
| `adminMarketDataTransport` | `SocketAdminTransport` | Topology B/C |

---

## 5. Startup Sequence

### 5.1 Topology A (Single Process)

```
1.  SpringApplication.run()
2.  Set active profile: topology-a
3.  Load MarketProperties (YAML or JDBC)
4.  MarketConfigValidator runs (fail-fast on invalid config)
5.  Create InProcessTransport beans (matching, rfq, bookChanged, audit queues)
6.  Create InMemoryLeaseManager beans (matching, rfq, market-data)
7.  Create OrderContextStore, LastTradePriceCache (seeded from ReferencePriceStore),
    BestPriceCache, MarketStateManager
8.  Create PreTradeValidator, FIXTranslator
9.  Create OrderManager, ClobMatchingEngine, InstrumentProcessor(s),
    MdSbeInstrumentRouter, MatchingThreadPool
10. Create DepthCacheStore (pre-populated with one DepthCacheEntry per instrument), SubscriptionRegistry, SnapshotEncoder, IoDispatcher, SnapshotPublisher, BookChangeConsumer; create fillEventQueue (SpscArrayQueue or MpscArrayQueue) if LAST_TRADE or SESSION_STATS field group enabled
11. Create AuditEventConsumer, TradeRecordWriter
12. Create RfqEngine, QuoteWindowManager, QuoteSelector (if rfq.enabled)
13. Create MetricsReporter (if metrics.enabled), allocate Agrona CountersManager
14. Create TradingScheduler (if trading-hours configured)
15. Mark RecoveryHealthIndicator UP (immediate -- no replay needed)
16. Start MatchingThreadPool (begin draining inbound queue)
17. Start BookChangeConsumer thread
18. Start AuditEventConsumer thread
19. Start RFQ consumer thread (if rfq.enabled)
20. Start MarketDataAcceptor (FIX port B)
21. Start MarketAcceptor (FIX port A) -- now accepting Logon
22. Start GtdExpiryMonitor thread
23. Application ready
```

### 5.2 Topology B/C (Multi-Process)

```
1.  SpringApplication.run()
2.  Set active profile: topology-b or topology-c
3.  Load MarketProperties (YAML or JDBC; Flyway migrations if JDBC)
4.  MarketConfigValidator runs (fail-fast on invalid config)
5.  Create network transport beans (SocketTransport / HighPerfTransport)
    with @Retryable connection establishment
6.  Create SbeCodec / TextCodec
7.  Create SequencerLogTransport (Chronicle Queue tailer)
8.  Create EtcdLeaseManager beans (matching, rfq, market-data)
9.  --- PERSISTENCE RECOVERY ---
    a. SnapshotLoader: load latest valid snapshot per instrument
    b. WatermarkStore: read last confirmed sequencer-log position
    c. SequencerLogReplayer: replay sequencer log from snapshot position;
       skip seqNo <= last-applied; rebuild OrderBook + StopList
    d. OrderContextStore: rebuild from Chronicle Queue log (full replay)
    e. SessionEventLogWatermark: read last event-log position
    f. EventLogCatchUpReader: read matching-layer event log from watermark;
       process MatchingEvents into QFJ message store
    g. ReferencePriceStore.loadInto(LastTradePriceCache)
10. Mark RecoveryHealthIndicator UP
11. Start MatchingThreadPool (begin tailing sequencer log)
12. Start SequencerProcessor thread (begin draining inbound MPSC)
13. Start BookChangeConsumer thread (tailing BookChanged log/Aeron)
14. Start AuditEventConsumer thread (tailing event log from watermark)
15. Start RFQ consumer thread (if rfq.enabled)
16. Start MarketDataAcceptor (gated by market-data lease)
17. Start MarketAcceptor (FIX port A) -- now accepting Logon
18. Start GtdExpiryMonitor thread
19. LeaseHolder(s) begin tryAcquire loop / heartbeat
20. Application ready
```

---

## 6. Shutdown Sequence

Graceful shutdown follows a strict drain order. Triggered by `SIGTERM`, `ApplicationContext.close()`, or operator command. The sequence ensures no in-flight commands or events are lost.

```
1.  Close FIX acceptor port (no new Logons)
2.  Send FIX Logout to all connected sessions
3.  Trigger cancel-on-disconnect for each session
4.  Stop GtdExpiryMonitor (no new Cancel commands injected)
5.  Wait for all session threads to finish encoding final commands
    (MPSC inbound queue drained)
6.  Sequencer drains and flushes Chronicle Queue log (Topology B/C)
7.  Matching threads process all remaining sequenced commands to exhaustion
8.  Wait for all outbound SPSC queues to drain
    (all ExecutionReports delivered to session threads)
9.  ReferencePriceStore.persist(LastTradePriceCache)
    (writes current reference prices; runs after all fills processed)
10. Market Data Consumer drains BookChanged queue and fillEventQueue; flushes DepthCacheStore;
    closes Chronicle Queue tailer
11. Audit Consumer drains audit event queue; writes remaining fill records;
    advances and persists AuditEventLogWatermark
12. SnapshotScheduler takes a final snapshot (Topology B/C)
    (records clean checkpoint; log-trim candidate emitted)
13. LeaseHolder(s) release leases
14. Async Log Appender drains internal ring buffer; flushes all pending
    structured log entries
15. Process exits cleanly
```

**Key ordering rules:**
- GtdExpiryMonitor stops before session threads finish (step 4 before 5), preventing new Cancel commands after the MPSC queue is declared drained.
- Matching threads drain before Market Data Consumer and Audit Consumer (step 7 before 10-11); off-path queues may still contain events when matching threads signal done.
- Final snapshot runs after matching threads drain (step 12 after 7), guaranteeing the snapshot reflects a fully settled book.
- Async Log Appender drains last (step 14) -- structured log entries from every prior step are flushed before exit.
- In Topology A, steps 6 and 12 are no-ops (no sequencer thread; snapshot optional).

---

## 7. Profile Matrix

The `market.topology` property determines the active Spring profile. `MarketApplication` maps the enum value to a profile name at startup.

| `market.topology` | Profile | Transport | Codec | Sequencer | Persistence | Lease | Standby |
|-------------------|---------|-----------|-------|-----------|-------------|-------|---------|
| `SINGLE_PROCESS` | `topology-a` | `InProcessTransport` | None (object reference) | Embedded counter (no thread) | Disabled | `InMemoryLeaseManager` | N/A |
| `MULTI_PROCESS_LOCAL` | `topology-b` | `SocketTransport` or `HighPerfTransport` | `SbeCodec` or `TextCodec` | Dedicated `SequencerProcessor` thread | Enabled (Chronicle Queue) | `EtcdLeaseManager` (single-node etcd) | Active-passive |
| `MULTI_MACHINE` | `topology-c` | `SocketTransport` or `HighPerfTransport` | `SbeCodec` or `TextCodec` | Dedicated `SequencerProcessor` thread | Enabled (Chronicle Queue) | `EtcdLeaseManager` (3-node etcd cluster) | Active-passive |

### Profile-to-Bean Mapping

| Bean | `topology-a` | `topology-b` | `topology-c` |
|------|:---:|:---:|:---:|
| `InProcessTransport` | Yes | -- | -- |
| `SocketTransport` | -- | Yes | Yes |
| `HighPerfTransport` | -- | Optional | Optional |
| `SbeCodec` | -- | Yes | Yes |
| `TextCodec` | -- | Optional | Optional |
| `SequencerLogTransport` | -- | Yes | Yes |
| `BookChangedLogTransport` (Chronicle) | -- | Yes | -- |
| `BookChangedLogTransport` (Aeron) | -- | -- | Yes |
| `InMemoryLeaseManager` | Yes | -- | -- |
| `EtcdLeaseManager` | -- | Yes | Yes |
| `SnapshotWriter` | -- | Yes | Yes |
| `SnapshotLoader` | -- | Yes | Yes |
| `WatermarkStore` | -- | Yes | Yes |
| `EventLogWriter` | -- | Yes | Yes |
| `SequenceNumberStore` | -- | Yes | Yes |
| `AuditEventLogWatermark` | -- | Yes | Yes |

---

## 8. Feature Flag Matrix

| Property | Default | Effect When False/Absent |
|---------|---------|--------------------------|
| `market.rfq.enabled` | `false` | `RfqConfiguration` not loaded; no RFQ consumer thread, timer thread, or RFQ sequencer; RFQ transport beans not created |
| `market.metrics.enabled` | `false` | `MetricsConfiguration` not loaded; no `CountersManager`, no `MetricsReporter` thread; off-heap counters not allocated; overhead exactly zero |
| `market.persistence.enabled` | `false` | `PersistenceConfiguration` not loaded; no snapshot, no event log, no watermark, no crash recovery; valid only in Topology A |
| `market.pre-trade.price-band.enabled` | `false` | Price band pre-trade check skipped in `PreTradeValidator`; no reference-price lookup |
| `market.market-data.sink.enabled` | `false` | No `TimeSeriesSink` bean created; no `SinkThread`; `BookChangeConsumer` does not write to any external database |
| `market.admin.enabled` | `true` | When `false`, no admin interface beans created |
| `market.rate-limit.enabled` | `false` | Since T-0375 the throttle is wired whatever the switch says, and the switch is read on each message (Feature 027 Rule RL-11); with it off nothing is throttled. Order-to-trade monitoring runs when `market.rate-limit.otr.max-ratio` is set, whatever the switch says |
| `market.drop-copy.enabled` | `false` | `DropCopyConfiguration` not loaded; `DropCopyService` absent (T-0606; `DropCopyDispatcher` before it); no drop copy in the gateway. On a matching cluster `true` on a gateway is refused at start |
| `market.pre-trade.trading-hours` | absent | `TradingScheduler` not created; market is always open (`MarketStateManager` defaults to open) |
| `market.session.reference-price.store-type` | `NONE` | No reference price persistence; `LastTradePriceCache` starts empty; cold start has no price band protection until first trade |

---

## 9. Config Validation Rules

`MarketConfigValidator` runs as a `SmartInitializingSingleton` during `ApplicationContext` refresh, before any domain bean starts processing. All validations execute as a batch; all failures are reported together in a single exception message.

| Rule | Condition | Error Message |
|------|-----------|---------------|
| Topology-transport compatibility | `topology=SINGLE_PROCESS` and `transport.type != IN_PROCESS` | `"Topology A requires transport.type=IN_PROCESS"` |
| Topology-transport compatibility | `topology != SINGLE_PROCESS` and `transport.type = IN_PROCESS` | `"Topology B/C requires transport.type=SOCKET or HIGH_PERF"` |
| Topology-persistence compatibility | `topology=SINGLE_PROCESS` and `persistence.enabled=true` | `"Persistence is not supported in Topology A (single-process)"` |
| Topology-persistence requirement | `topology != SINGLE_PROCESS` and `persistence.enabled=false` | `"Persistence must be enabled in Topology B/C"` |
| HIGH_PERF codec restriction | `transport.type=HIGH_PERF` and `codec.type=TEXT` | `"TEXT codec is not compatible with HIGH_PERF transport (requires fixed-size binary frames)"` |
| Collar width-bps range | `market-order-price-protection=COLLAR` and `collar.width-bps < 1` | `"Collar width-bps must be >= 1; zero-width collar is not permitted (use market-order-price-protection=NONE to disable)"` |
| Price band width-bps range | `price-band.enabled=true` and `price-band.width-bps < 1` | `"Price band width-bps must be >= 1; zero-width band is not permitted (disable price-band instead)"` |
| Pool size vs max resting | `order-state-pool-size < max-resting-orders` | `"order-state-pool-size must be >= max-resting-orders"` |
| Reference price file path | `reference-price.store-type=FILE` and `file-path` absent | `"reference-price.file-path is required when store-type=FILE"` |
| Persistence paths | `persistence.enabled=true` and any path (`commandLogPath`, `eventLogPath`, `snapshotPath`) absent | `"persistence paths (commandLogPath, eventLogPath, snapshotPath) are required when persistence is enabled"` |
| JDBC datasource | `config.source=JDBC` and datasource URL absent | `"datasource.url is required when config.source=JDBC"` |
| etcd endpoints | `topology != SINGLE_PROCESS` and `lease.etcd.endpoints` empty | `"lease.etcd.endpoints required for Topology B/C"` |
| Instrument uniqueness | Duplicate `instrumentId` or `symbol` in instruments list | `"Duplicate instrument id/symbol: ..."` |
| Session uniqueness | Duplicate `(senderCompId, targetCompId)` pair | `"Duplicate session: ..."` |
| Market data depth | `market-data.depth < 1` | `"market-data.depth must be >= 1"` |
| Matching thread count | `matching.thread-count < 1` | `"matching.thread-count must be >= 1"` |
| Lease TTL range | `lease.ttl-seconds < 2` or `heartbeat-interval-seconds >= ttl-seconds / 2` | `"lease heartbeat-interval must be < ttl / 2"` |
| RFQ pool size | `rfq.enabled=true` and `rfq.max-concurrent-rfqs < 1` | `"rfq.max-concurrent-rfqs must be >= 1"` |
| Price-level cap range | `market.matching.max-price-levels-per-instrument < 1` | `"max-price-levels-per-instrument must be >= 1"` |
| Stop trigger batch size | `market.matching.stop-trigger-mode=DEFERRED` and `stop-trigger-batch-size < 1` | `"stop-trigger-batch-size must be >= 1"` |
| Admin REST bind-address wildcard | `topology` is `MULTI_PROCESS_LOCAL` or `MULTI_MACHINE` and `admin.rest.bind-address` resolves to `0.0.0.0` or `::` | `"Admin REST bind-address must not be a wildcard (0.0.0.0 or ::) in Topology B/C — bind to a management network interface"` |
| mTLS truststore required | `tls.require-client-cert=true` and `tls.truststore-path` absent | `"tls.truststore-path is required when require-client-cert is true"` |
| Admin transport TLS in Topology C | `topology=MULTI_MACHINE` and `admin.transport.tls.enabled=false` | WARN (not fatal): `"Admin transport TLS is disabled in Topology C — admin commands will traverse the network unencrypted"` |

```java
@Component
public class MarketConfigValidator implements SmartInitializingSingleton {

    private final MarketProperties props;

    @Override
    public void afterSingletonsInstantiated() {
        List<String> errors = new ArrayList<>();

        // Topology-transport compatibility
        if (props.topology() == Topology.SINGLE_PROCESS
                && props.transport().type() != TransportType.IN_PROCESS) {
            errors.add("Topology A requires transport.type=IN_PROCESS");
        }
        if (props.topology() != Topology.SINGLE_PROCESS
                && props.transport().type() == TransportType.IN_PROCESS) {
            errors.add(
                "Topology B/C requires transport.type=SOCKET or HIGH_PERF");
        }

        // ... all other validations (batch all errors) ...

        if (!errors.isEmpty()) {
            throw new IllegalStateException(
                "Configuration validation failed:\n  - "
                + String.join("\n  - ", errors));
        }
    }
}
```

---

## 10. Topology Wiring Differences

This section summarizes the concrete wiring differences across the three topologies.

### 10.1 Session-to-Sequencer Path

| Topology | Mechanism | Bean(s) |
|----------|-----------|---------|
| A | `InProcessTransport` wrapping `MpscArrayQueue`; embedded sequence counter; no separate thread | `matchingTransport` (InProcessTransport), `embeddedSequencer` |
| B | `SocketTransport` or `HighPerfTransport` to dedicated `SequencerProcessor` process; `SbeCodec` or `TextCodec` | `matchingTransport`, `matchingCodec`, `SequencerProcessor` (separate process) |
| C | Same as B; may cross machine boundary | Same as B |

### 10.2 Sequencer-to-Matching Path

| Topology | Mechanism | Bean(s) |
|----------|-----------|---------|
| A | Direct method call from embedded sequencer counter to `MdSbeInstrumentRouter`; no log | `embeddedSequencer`, `instrumentRouter` |
| B/C | `SequencerLogTransport` tailing Chronicle Queue command log | `sequencerLogTransport`, `instrumentRouter` |

### 10.3 Matching-to-Session (Event Return) Path

| Topology | Mechanism | Bean(s) |
|----------|-----------|---------|
| A | Per-session `SpscArrayQueue` within `InProcessTransport` | `matchingTransport` (shared bean) |
| B/C | Per-session `SpscArrayQueue` or `SocketTransport` (depending on process boundary); standby pre-establishes all connections at startup | `matchingTransport` |

### 10.4 Matching-to-Market-Data Path

| Topology | Mechanism | Bean(s) |
|----------|-----------|---------|
| A | In-memory `SpscArrayQueue` (`bookChangedQueue` bean) | `bookChangedQueue` |
| B | Chronicle Queue tailer (`BookChangedLogTransport`) on same filesystem | `bookChangedLogTransport`, `bookChangedLogWriter` |
| C | Aeron multicast (`BookChangedLogTransport`) across network | `bookChangedLogTransport` (Aeron variant) |

### 10.5 Matching-to-Audit Path

| Topology | Mechanism | Bean(s) |
|----------|-----------|---------|
| A | In-memory `SpscArrayQueue` (`auditQueue` bean) | `auditQueue` |
| B/C | Chronicle Queue event log tailer per shard; watermark-based catch-up | `auditEventLogWatermark`, `eventLogWriter` |

### 10.6 Lease Management

| Topology | Matching Lease | RFQ Lease | Market Data Lease |
|----------|---------------|-----------|-------------------|
| A | `InMemoryLeaseManager` (always held) | `InMemoryLeaseManager` | `InMemoryLeaseManager` |
| B | `EtcdLeaseManager` (single-node etcd, key `market/matching/lease/shard-N`) | `EtcdLeaseManager` (key `market/rfq/lease/shard-N`) | `EtcdLeaseManager` (key `market/market-data/lease`) |
| C | `EtcdLeaseManager` (3-node etcd cluster) | Same as B | Same as B |

### 10.7 Persistence

| Topology | Command Log | Event Log | Snapshots | Watermarks |
|----------|-------------|-----------|-----------|------------|
| A | None | None | None | None |
| B/C | Chronicle Queue (sequencer-owned) | Chronicle Queue (matching-owned) | Periodic disk snapshots per instrument | `WatermarkStore`, `AuditEventLogWatermark`, `SessionEventLogWatermark` |

### 10.8 A gateway on a matching cluster reads its state back (T-0513)

The design is ADR 056, sections 4, 5 and 7, with "As built: sections 4, 5 and 7". Topologies A, B and C use none of this.

**Removed with ADR 043's session replication:** `SessionReplicationConfiguration`, `SessionReplicationSettings`, `SessionReplicationArchive`, `SessionReplication`, `SessionJournalPublisher`, `SessionJournalFollower`, `SessionJournalRecords`, `SessionTakeover`, `FollowingRouting`, and their tests. `OrderEntrySessionStore` has no replicated kind any more, and `OeFixConfiguration.oeSessionSetup` is always `byVersion` (FIX 4.4 and FIXT.1.1).

| Class | Responsibility |
|---|---|
| `GatewayReadBackConfiguration` | The beans below, for a session process on a matching cluster. Settings: `market.session.read-back.replicas` (none: required; each replica's endpoint for gateways, `host:port,...`; the orchestrator's `ManifestHostResolver` sets it for both session roles), `market.session.read-back.allow-incomplete` (`false`), `market.session.read-back.kept-records` (1,000,000), `market.session.after-gateway-loss` (`reset`, the only value) |
| `GatewayReadBack` | The steps, at every start and at a takeover: choose a replica that is ready and complete (asking again until one is); open an epoch in each shard, which fences the gateway before, and keep each shard's output after its fence record; ask the replica for the state as of the fence, by the fence record's identity; build the state (`GatewayStateInstaller`); release the kept events after the answer's place. If a shard's kept events are lost, what was built is dropped and the steps start again from the ask, with the same epoch. `run` is called once, before either acceptor is bound: by `artioOeEngineBinder` and `FixpBinder` on an active process, and by the cold spare's callback when it is named |
| `GatewayStateInstaller` | Builds the state from the answer through `market-session`'s `ReadBackInstaller`, and sets the ids: an order id's count above the producer's highest count in the answer, a session's number above every one in the orders read back, the gateway's own `ExecID`s under its fence record's identity (`ExecIdGenerator.under`). Starts `WaitingReports`, gives the FIXP sessions their tails before the output is released, and gives the good-till-date orders to the expiry monitor once it is released |
| `GatewayLogons` | A participant's Logon on a matching cluster (ADR 056, section 5): a first Logon since the gateway's start that is not at `MsgSeqNum` 1 is refused with a Logout that has a text; the Logon is held, off the FIX engine's thread, while the session's waiting reports are fetched from a replica (5 seconds, else refused with a text); then the reports are sent on the outbound poller's thread and the logon entry goes to the shards. Reports that arrive meanwhile are held in the gateway, and sent after the tail. All of its state, and `WaitingReports`, belongs to the outbound poller's thread: `onLogon`, `connectionClosed`, `loggedOn`, `loggedOff`, a fetched tail and a Logon's time-out are handed to it (`betweenEvents`) and done in the order given; a Logout names its connection. A FIXP session's tail that no replica gives in three tries stops the start (`GatewayReadBackConfiguration.giveOwnReports`). |
| `OeLogonAuthenticationRef` | Holds the order-entry engine's Logon authentication once the engine is made, so that `GatewayLogons`, which is made after the engine, can be given to it |
| `OrderEntryLogonAuthenticationStrategy` | Its third step, after the credentials and the dialect, is `GatewayLogons` on a matching cluster (it was T-0269's Logon listener) |
| `SessionArtioLibraryConfiguration` | A gateway on a matching cluster keeps its order-entry sessions in working files that are new at every start, whatever `market.persistence.session-path` says, and logs a warning if the setting is given |
| `SessionColdSpareConfiguration` | A cold spare that is named active reads its state back first, then binds the FIX order-entry acceptor, then the binary one |
| `MatchingChannelCluster` | Each shard's transport holds its output during the read-back (`market-cluster`: `ClusterSessionTransport`, `KeptEvents`). A gateway that, after its release, has a hole in a shard's output that the leader cannot fill stops with the fenced exit's status and reads back at its next start |
| `MarketConfigValidator` | Each of the eleven `market.session.replication.*` keys stops the start, and the message names the key (`MarketConfigValidatorTest`) |

Tests: `GatewayReadBackTest`, `GatewayStateInstallerTest`, `GatewayLogonsTest`, `OrderEntryLogonAuthenticationStrategyTest`, `SessionArtioLibraryConfigurationTest`; over the FIX wire, `GatewayReadBackSystemTest`.

### 10.9 Breach levels and blocks from the log (T-0587)

ADR 059, with its "As built (T-0587)"; the session layer's classes are in `market-session.md`, "Breach levels and blocks from the log".

| Class | Responsibility |
|---|---|
| `BreachLevelsProperties` | Binds `market.risk.breach-levels.*`: the venue's list for `firm-open-exposure` and `firm-resting-orders`, and `firms.<firmId>.<limit>`. Off by default |
| `BreachLevelSettings` | The start checks (at most 8 levels; `at` 1 to 1,000, ascending and distinct; the action; `gap` 1 ms to 60 s on `throttle` only; `auto` on `alert` and `throttle` only; `release-below` below `at`; a firm id positive), run by `MarketConfigValidator` in every main venue process; `resolve` gives the `BreachLevelLists` |
| `BreachLevelConfiguration` | The decider's bean, off a cluster: a decider that applies locally when a level is set, else `BREACH_RELEASE` answers that nothing is set; registers the decider as the admin handler's `BreachReleases`, its meters, and its reset for `TestResetService`. On a cluster (T-0588) no gateway decides: `queuedToShardZero` sends a `BREACH_RELEASE` command to shard 0's transport and answers queued or not |
| `BreachDecision` | The decider's thread: the totals thread's tick with several gateways (`GatewayTotals`, which also gives it the copy), else a thread of its own, `breach-decider`, every 10 ms. On a cluster it starts once the read-back is done (`setReady`); elsewhere at once. The counter `session.breach-levels.decided{action,change}` |
| `SessionConfiguration` | `blockSweep`: the `BlockSweep` over the registry's `LogBlocks`, its venue cancels and suspended-order ends through the dispatcher; `followReleases` on a cluster; the gauge `session.breach-levels.firms{action}` and the counter `session.breach-levels.refused{action}`; the sweep set on the outbound poller |
| `GatewayStateInstaller` | Installs every shard's blocks and breach states from the answer into `LogBlocks`, then sweeps the open orders read back and ends suspended orders of a firm at `cancel-all` or `halt`, before the acceptor opens |
| `GatewayReadBackConfiguration` | Gives `BreachDecision` to the totals (several gateways) or starts its own thread (one gateway) |
| `TestResetService` | Also makes the decider forget its states |

Tests: `BreachLevelSettingsTest`, `BreachDecisionTest`, `GatewayStateInstallerTest`, `GatewayReadBackConfigurationTest`, `GatewayTotalsTest`, `TestResetServiceTest`.

### 10.10 The deciding replica (T-0588)

ADR 060, with its "As built". Profile `aggregation-replica`.

| Class | Responsibility |
|---|---|
| `BreachDeciderReplicaConfiguration` | Reads `market.aggregation.decider.*` (`mode` off, lease or always; the etcd settings and `lease-ttl` with `lease`); in mode off logs a WARN if levels are set, and makes nothing. Builds the firms' limits as a gateway resolves them at its start (a `LimitResolver` over `market.risk.*` and the membership; `market.pre-trade.max-firm-resting-orders`), the `DeciderWorker` (shard clients on answer streams 4280 + shard) and the `ReplicaDecider`. The gauges `aggregation.decider.holder`, `.wrong-version` and the counters `.fenced`, `.take-ups`, `.decided{action,change}` |
| `DeciderLease`, `EtcdDeciderLease` | The lease: etcd key `<prefix><region>/breach-decider`, created only if absent under an etcd lease of `lease-ttl` (a transaction on create revision 0), its create revision the token; renewed with `keepAliveOnce` every third of the TTL; lost once not renewed for the TTL; given up by revoking. `DeciderLease.always()`: token 0, never taken again once given up |
| `DeciderWorker` | The thread `breach-decider`: campaigns every 0.5 s while the replica is ready; connects a `ClusterCommandClient` as producer 4094 to each shard (`stopAtRestore`, `leaseToken`, `openEpoch`); publishes the holding once every shard has given an epoch, and each shard's fence record; sends what the applying thread queued under the holding in force (a bounded queue); gives everything up on a fence, a lost lease or any error, and for good on `WRONG_VERSION` |
| `ReplicaDecider` | The replica's `Step` on its applying thread: hands readiness and producer 4094's fence epochs to the worker; once the holding has every epoch and the replica's place is at or past each fence record, a new `BreachDecider` over the replica's `BlockStates` (`BreachReports`) and `Totals` (summed over producers) takes up; each step applies the pending releases newer than those it applied, and ticks |
| `AggregationReplicaConfiguration` | Sets the step on the `Replica` before it starts, and starts the worker |

Tests: `BreachDeciderReplicaConfigurationTest`, `DeciderWorkerTest`, `EtcdDeciderLeaseTest`, `ReplicaDeciderTest`, `BreachDecisionTest`.

---

## 11. Transport Reconnection

Network transports (`SocketTransport`, `HighPerfTransport`) use Spring Retry for connection establishment:

```java
@Configuration
@Profile({"topology-b", "topology-c"})
public class TransportRetryConfiguration {

    @Bean
    @Retryable(
        maxAttempts = 10,
        backoff = @Backoff(delay = 1000, multiplier = 2, maxDelay = 30000))
    public Transport<MatchingCommand, MatchingEvent> matchingTransport(...) {
        // connection logic that may throw on transient failure
    }
}
```

This eliminates hand-rolled retry loops. The exponential backoff prevents thundering-herd reconnection after a sequencer restart.

---

## 12. Configuration Loading

### 12.1 YAML Source (default)

```java
@Configuration
@ConditionalOnProperty(name = "market.config.source",
    havingValue = "YAML", matchIfMissing = true)
public class YamlMarketConfigLoader implements MarketConfigLoader {

    @Override
    public MarketProperties load() {
        // Spring Boot's standard @ConfigurationProperties binding
        // from application.yml / application-{profile}.yml
    }
}
```

### 12.2 JDBC Source

```java
@Configuration
@ConditionalOnProperty(name = "market.config.source", havingValue = "JDBC")
public class JdbcMarketConfigLoader implements MarketConfigLoader {

    private final MarketConfigRepository repository;

    @Override
    public MarketProperties load() {
        // Reads scalar properties from market_config_properties table
        // Reads instruments from market_instruments table
        // Reads sessions from market_sessions + market_session_instruments
        // Returns fully populated MarketProperties record
    }
}
```

The JDBC path activates Flyway migrations at startup to create/update the four config tables (`market_config_properties`, `market_instruments`, `market_sessions`, `market_session_instruments`). The `market.config.source` and `market.config.datasource.*` properties are always read from YAML (bootstrap section) since the JDBC source cannot bootstrap itself.

### 12.3 MarketConfigRepository

```java
// Not instantiated when source is YAML
public class MarketConfigRepository {

    private final JdbcTemplate jdbc;

    public Map<String, String> loadProperties() { ... }
    public List<InstrumentConfig> loadInstruments() { ... }
    public List<SessionConfig> loadSessions() { ... }
    public List<SessionInstrumentMapping> loadSessionInstruments() { ... }
}
```

---

## 13. MarketApplication Entry Point

```java
@SpringBootApplication
public class MarketApplication {

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(MarketApplication.class);

        // Read topology from system property or environment
        String topology = System.getProperty("market.topology",
            System.getenv().getOrDefault("MARKET_TOPOLOGY", "SINGLE_PROCESS"));

        // Map topology enum to Spring profile
        String profile = switch (topology) {
            case "SINGLE_PROCESS"       -> "topology-a";
            case "MULTI_PROCESS_LOCAL"  -> "topology-b";
            case "MULTI_MACHINE"        -> "topology-c";
            default -> throw new IllegalArgumentException(
                "Unknown topology: " + topology);
        };

        app.setAdditionalProfiles(profile);
        app.run(args);
    }
}
```

The topology value flows through three stages:
1. `market.topology` property selects the Spring profile (`topology-a`, `topology-b`, `topology-c`).
2. The profile activates the correct `@Configuration` class (`TopologyAConfiguration` or `TopologyBCConfiguration`).
3. Within each configuration class, `@ConditionalOnProperty` further selects transport type, codec type, and optional features.

---

## 14. Bean Lifecycle and Ordering

Spring bean initialization order is critical for correctness. The following `@DependsOn` and `SmartLifecycle` orderings are enforced:

| Phase | Components | Prerequisite |
|-------|-----------|-------------|
| 0 (earliest) | `MarketConfigValidator` | None -- must run before all other beans start |
| 1 | `MarketProperties`, config loaders | Config validator passed |
| 2 | Transport and codec beans | Properties available |
| 3 | Persistence recovery (Topology B/C) | Transport beans ready |
| 4 | Domain beans (session, matching, rfq, market-data, audit) | Recovery complete |
| 5 | `RecoveryHealthIndicator.markRecoveryComplete()` | All recovery steps finished |
| 6 | FIX acceptors (order-entry, market-data, RFQ) | Health indicator UP |
| 7 | Background threads (metrics, snapshots, GTD monitor) | Acceptors running |

`MarketAcceptor`, `MarketDataAcceptor`, and the RFQ FIX acceptor implement `SmartLifecycle` with a high phase value (e.g. `Integer.MAX_VALUE - 10`) to ensure they start last and stop first during shutdown.

### Artio engines on a shared media driver (T-0295)

Each Artio engine the venue launches (order entry, drop copy, market data, SBE control plane) gets two guards:

- **`DriverCounters.awaitStreamsFree`**, called just before `FixEngine.launch`. For an engine that logs messages (the order-entry engine; until T-0513 also an engine with session replication), it waits until no IPC publication on the engine's two library streams remains on its media driver. After 30 s it fails start-up with the publications listed. That is longer than Aeron's default client timeout plus its publication linger, so a crashed predecessor's publications are gone by then.
  - **Why it's needed.** An engine indexes every FIX message on its library streams. For each one, Artio waits for the message's archive recording with no limit (`RecordingIdLookup.getRecordingId`). A publication another engine left on those streams is never recorded by this engine. If that publication still holds unread messages, the new engine joins it there, and its indexer waits for good. The replayer shares the indexer's thread, so the framer blocks behind it: no session logs on, no library connects, and `FixEngine.close` never returns.
  - **When it can happen.** Aeron keeps a closed IPC publication until it is read to the end or lingers out (5 s by default), and keeps a dead client's publications until the driver times the client out. So an engine started right after another engine on the same streams closed or crashed is at risk. That includes the next Topology C test bundle on the fork's shared driver (the T-0295 incident), and a venue restarted quickly on a media driver that outlives it.
  - Only an engine that logs messages indexes them, so only it can wedge this way. An engine that logs nothing starts at once. That is needed because the market-data engines of the venue processes on one orchestrated host share the host's driver and the default streams 1 and 2 side by side.
  - A second engine that logs messages, configured on the same streams on one driver, now fails start-up instead of cross-talking. Engines side by side on one driver should use different streams (T-0199).
- **`ArchiverStallReporter`**, set as the engine's `archiverIdleStrategy`. Artio's waits (for a recording, for the framer to close) spin on this idle strategy. A thread that has waited 2 s is logged once at ERROR as `ARTIO ENGINE WAITING`, with its stack and the driver's publication, subscription and recording counters (`DriverCounters.describe`). A publication or image with no recording for its session is what the engine waits for. The wait itself is unchanged. Each thread also gets its own backoff state, where Artio shares one `BackoffIdleStrategy` across its archiver, framer and closing threads.

---

## 15. Auto-Configuration Modules

The following modules provide Spring Boot auto-configuration classes that activate when the module JAR is on the classpath:

| Module | Auto-Configuration Class | Activation |
|--------|------------------------|------------|
| `market-metrics-prometheus` | `PrometheusMetricsAutoConfiguration` | `@ConditionalOnClass(PrometheusMeterRegistry.class)` |
| `market-metrics-statsd` | `StatsdMetricsAutoConfiguration` | `@ConditionalOnClass(StatsdMeterRegistry.class)` |
| `market-sink-questdb` | `QuestDbSinkAutoConfiguration` | `@ConditionalOnProperty(name = "market.market-data.sink.type", havingValue = "questdb")` |
| `market-sink-timescaledb` | `TimescaleDbSinkAutoConfiguration` | `@ConditionalOnProperty(name = "market.market-data.sink.type", havingValue = "timescaledb")` |
| `market-sink-influxdb` | `InfluxDbSinkAutoConfiguration` | `@ConditionalOnProperty(name = "market.market-data.sink.type", havingValue = "influxdb")` |

These auto-configuration classes live in their respective modules (not in `market-app`). They are discovered via `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`. Adding or removing a backend requires only a Maven dependency change in `market-app/pom.xml` -- no code changes in `market-app`.

---

## 16. Dependencies

| Dependency | Type | Notes |
|-----------|------|-------|
| Spring Boot (`spring-boot-starter`, `spring-boot-starter-actuator`, `spring-boot-starter-webflux`) | Compile | Application lifecycle, DI, config binding, Actuator, management endpoints |
| Spring Retry (`spring-retry`) | Compile | `@Retryable` on transport connection |
| Spring JDBC (`spring-boot-starter-data-jdbc`) | Compile (optional) | Active only when `config.source=JDBC` |
| Flyway (`flyway-core`) | Compile (optional) | Active only when `config.source=JDBC` |
| PostgreSQL driver | Runtime (optional) | Production JDBC; H2 used in tests |
| `market-api` | Compile | Domain types and interfaces |
| `market-transport` | Compile | Transport and codec implementations |
| `market-session` | Compile | Session layer beans |
| `market-sequencer` | Compile | Sequencer beans |
| `market-matching` | Compile | Matching layer beans |
| `market-rfq` | Compile | RFQ layer beans |
| `market-marketdata` | Compile | Market data layer beans |
| `market-audit` | Compile | Audit layer beans |
| `market-metrics-prometheus` | Optional | Prometheus metrics export |
| `market-metrics-statsd` | Optional | StatsD metrics export |
| `market-sink-questdb` | Optional | QuestDB time-series sink |
| `market-sink-timescaledb` | Optional | TimescaleDB time-series sink |
| `market-sink-influxdb` | Optional | InfluxDB time-series sink |
| `market-admin` | Compile | Admin interface |
| Agrona | Runtime (transitive) | `CountersManager` for metrics, `UnsafeBuffer` |
| Micrometer | Runtime (transitive via Actuator) | `CompositeMeterRegistry` |
| Log4j2 | Runtime | Async logging appender |

---

## RFQ on a cluster of its own (T-0614)

ADR 066, section 7. `RfqClusterSettings` reads `market.rfq.cluster.*` and the mode (unset: `LOCAL` with persistence
and an event log, else `NONE`), with conditions for the beans of each mode. `RfqClusterConfiguration`:
`rfqClusterMember` (`LOCAL`, `MEMBER`: the engine built by `engineFactory`, launched on the venue clock),
`rfqClientDriver` (`REMOTE`), `rfqTransport` (`LOCAL`, `REMOTE`: connected, its epoch awaited, the start command
sent with `rfqRunSettings`), `rfqRequestLimit`, and `rfqOutputCopier` (`RfqOutputCopier`: follows RFQ's output
recording, appends each event to the gateway's journal stamped with its record, prints trades on gateway 1, and is
caught up before the poller starts). `RfqStores.gatewayCopy` holds the journal and the poller's position, no
command log, and refuses an earlier release's. `RfqConfiguration`'s engine, its threads and Topology B/C's
in-process transport are made only in mode `NONE`; the run's settings are a bean of their own. Gateway 1 alone
sends instrument states, and audit records RFQ there; end of day sends RFQ's cut wherever an RFQ venue outbox is
made.

*T-0617 (below): `rfqOutputCopier`, `RfqOutputCopier` and `RfqStores` are gone.*

## RFQ's consumers on its output (T-0617)

ADR 067. Every RFQ consumer reads RFQ's recorded output through `RfqOutput` (market-aggregation); the Chronicle RFQ
journal, command log and the gateway's copy are gone.

| Class | Responsibility |
|---|---|
| `RfqOutputEvents` | The gateway's response poller's reader of RFQ's output, polled on the poller's thread; a position is a record number. Its start reads from the first record and splits that one pass at the reported position; it waits for the output's first record or its end, and refuses the gateway's start after two minutes or on the reader's failure. On gateway 1 with a market-data pump it prints each RFQ trade once, after it has caught up. `takeUpVenueIds`: the producer's highest venue command id in RFQ's output, given to the `VenueCommandSender` when the start first reaches the end |
| `RfqGatewayDir` | The gateway's RFQ directory (`market.rfq.cluster.gateway-dir`, by default `<event-log-path>-rfq`) and its `session-position` (the reported record number, and RFQ's log's first incarnation in the first slot; on a new log the position 0 is forced before the incarnation). A directory holding `events` or `commands`, or `market.rfq.cluster.journal-path`, refuses the start, naming it |
| `RfqAuditSource` | Audit's RFQ source (market-audit §5.2): gateway 1 of RFQ's cluster, or the one-host `audit` role with `market.audit.rfq.record` (`AuditConfiguration`) |
| `RfqSettlementRecords` | RFQ's settlement source: legs as fills, `EOD_CUT` markers in a `DayEndIndex` of its own, by record number; built on every RFQ gateway and started by gateway 1's run; `latestMarkerDate` answers once it has caught up |
| `DropCopyRfqReader` | The `drop-copy` role's reader of RFQ's output (`DropCopyRoleConfiguration`): one pass from the first record, no place; pairs a trade's two legs by trade id and reports it through `RfqDropCopy`, each side's firm from its CompID; Logons and the role's readiness wait for it and the shards' reader |
| `MarketDataRfqPrints` | An orchestrated `market-data-primary`'s RFQ prints: its own `RfqOutput` on its own thread, each print handed through an `RfqTradePrintChannel` drained by `MarketDataClusterFeed` on its thread; market data's readiness does not wait for it |
| `RfqOutputReaderSettings` | `market.rfq.output.*` (`hosts`, `base-port`, `host`, `replay-endpoint`, `aeron-dir`) for the `audit` role, `drop-copy` and `market-data-primary`; no hosts, no RFQ read. The replica's `AggregationReplicaConfiguration` reads the same keys itself (an `RfqDriver` only when it reads RFQ) |
| `VenueCommandSender` | Each RFQ cut takes a new venue command id from the gateway's count; no RFQ cut is sent before both take-ups (the read-back's, where there is one, and RFQ's output's) |
| `EndOfDayRun` | Sends no RFQ cut until RFQ's settlement source has caught up, up to `market.eod.close-timeout`; past it the run is `FAILED` |
| `RfqSettingsValidator` | Refuses `market.rfq.cluster.journal-path`, naming `market.rfq.cluster.gateway-dir`; its `REBUILD` text names no command log |

Tests: `RfqOutputEventsTest`, `RfqGatewayDirTest`, `RfqChronicleLogsGoneTest`, `RfqAuditSourceTest`, `RfqSettlementRecordsTest`, `DropCopyRfqReaderTest`, `MarketDataRfqPrintsTest`, `VenueCommandSenderTest`, `EndOfDayRunTest`, `AuditConfigurationTest`, `AggregationReplicaConfigurationTest`, `RfqSettingsValidatorTest`; integration: `RfqConsumersFromTheOutputIT` (a real one-member RFQ cluster).

## Change Log

| Date | Issue | Change | Reason |
|------|-------|--------|--------|
| 2026-03-18 | AL-08 | In `§2` configuration class inventory and `§4.6 MarketDataConfiguration`, replaced all `DepthCache` bean references with `DepthCacheStore`. Updated `bookChangeConsumer`, `marketDataAcceptor`, and `snapshotPublisher` bean method signatures to use `DepthCacheStore` as the correct container class exposed by `market-marketdata`. | `market-marketdata` module exposes `DepthCacheStore` as the top-level container (backed by `Int2ObjectHashMap<DepthCacheEntry>`); `DepthCache` is not a class in that module. |
| 2026-03-18 | AL-05 | Added `fillEventQueue` bean definition to `§4.6 MarketDataConfiguration`. Queue is `SpscArrayQueue<FillEvent>` when only the matching layer produces (RFQ disabled) or `MpscArrayQueue<FillEvent>` when both matching and RFQ produce. Capacity governed by `market.market-data.rfq-fill-queue-capacity` (default 4096). Added `rfqTradeReporter` bean to `§4.5 RfqConfiguration` that injects the queue as a constructor parameter. `BookChangeConsumer` receives the queue as a constructor parameter (nullable -- absent when neither `LAST_TRADE` nor `SESSION_STATS` is enabled). Added `rfqFillQueueCapacity` field to `MarketData` property record. | Synthesis identified that `RfqTradeReporter` (market-rfq) publishes to a `SpscArrayQueue<FillEvent>` wired by market-app; the queue and its wiring were absent from the previous design. |
| 2026-03-18 | AL-05 | Expanded `§4.6 MarketDataConfiguration` bean method signatures to align with `BookChangeConsumer` constructor documented in `market-marketdata.md` §5.1: added `SnapshotEncoder`, `IoDispatcher`, and `MarketDataLeaseHolder` as explicit dependencies. Added `ioDispatcher` bean definition that constructs the `IoThread` array and `IoDispatcher`. | Existing bean method signatures were incomplete relative to the `BookChangeConsumer` class detail in the updated `market-marketdata` module design. |
| 2026-03-18 | AL-05 | Expanded `MarketData` property record with `ioThreads`, `poolSize`, `queueCapacity`, `fields`, and `rfqFillQueueCapacity` fields; expanded `SinkConfig` sub-record with `batchSize`, `flushIntervalMs`, `queueCapacity` fields to match `market-marketdata` §6 configuration table. | Property record was missing fields documented in `market-marketdata` §6. |
| 2026-03-18 | CM-06 | Added `§4.12 AdminConfiguration` section with a prominent design-pending note. Updated `§2` class inventory row for `AdminConfiguration` with a CM-06 note. | `market-admin` module design (Feature 021 prerequisite) is not yet available; acknowledgement prevents inconsistency between the wiring design and the undesigned module. |
| 2026-03-19 | AL-11 | Replaced the incomplete `PreTradeValidator` bean definition in `§4.3 SessionConfiguration` with the full 17-parameter constructor signature extracted from `market-session.md §5.4`: `InstrumentRegistry`, `LastTradePriceCache`, `BestPriceCache`, `MarketStateManager`, `SessionTradingStateCache`, `ParticipantRegistry`, `FirmRegistry`, `OpenOrderTracker`, `FirmOpenOrderTracker`, `PositionStore`, `DailyVolumeStore`, `ShortSaleStateCache`, `ActiveRfqSet`, `KillSwitchRegistry`, `ParticipantSuspensionRegistry`, `RateLimitChecker`, `MarketProperties.PreTrade`. | Previous definition supplied only 4 of the 17 required constructor parameters; the incomplete signature would fail to compile. |
| 2026-03-19 | AL-18 | Replaced the CM-06 "pending" placeholder in `§2` (AdminConfiguration inventory row) and `§4.12 AdminConfiguration` with full bean definitions derived from `market-admin.md`. All 11 always-on beans plus 8 topology-conditional transport beans are now fully specified. Removed the design-pending note. | `market-admin` module design is complete; the stale placeholder was misleading and the incomplete wiring would prevent the application from compiling. |
| 2026-03-20 | AL-11 | Completed the full resolution of AL-11. Added §4.3a `SessionRegistryConfiguration` (FirmConfigLoader, FirmRegistry, ParticipantRegistry, InstrumentRegistry, AccountRegistry), §4.3b `PreTradeConfiguration` (all Feature 018 risk accumulators, LimitResolver, RiskAccumulatorPersister, PositionLoader, DailyVolumeLoader, RiskConfigReloader, RiskAdminCommandHandler, and a properly-wired PreTradeValidator with all optional dependencies), §4.3c `RateLimitConfiguration` (MessageWeightTable, FirmTokenBucketRegistry, RateLimitChecker; conditional on market.rate-limit.enabled), §4.3d `DropCopyConfiguration` (TradeReportIdGenerator, TradeCaptureReportBuilder, DropCopyDispatcher; conditional on market.drop-copy.enabled). Expanded §4.3 SessionConfiguration: rewrote marketAcceptor() with full 14-parameter signature; added buildQfjSessionSettings() helper; added KillSwitchRegistry, KillSwitchNotifier, ParticipantSuspensionRegistry, PendingCancelAllRegistry, ExecIdGenerator, DuplicateEventFilter, SessionTradingStateCache, QuiescenceMonitor, SessionAdminCommandHandler beans. Removed the now-superseded PreTradeValidator bean from SessionConfiguration. Added RateLimit, Risk, DropCopy nested records and fields to MarketProperties. Added SessionRegistryConfiguration, PreTradeConfiguration, RateLimitConfiguration, DropCopyConfiguration rows to §2 class inventory. Added rate-limit and drop-copy rows to §8 feature flag matrix. Also added Rule DC-13 (Feature Enable Flag) to docs/system-design/features/017-drop-copy/requirements.md. | AL-11 was identified in the second synthesis pass as a critical implementation gap: market-app.md lacked factory methods for dozens of beans required by market-session and market-matching modules. This change adds all missing @Bean factories, introduces four new @Configuration classes, and aligns the property model with the expanded configuration surface. |
