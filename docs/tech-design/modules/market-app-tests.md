# Test Design: market-app

> Source: `docs/tech-design/modules/market-app.md`, `docs/system-design/components/application/overview.md`, `docs/tech-design/reference/build-and-test.md`, `docs/tech-design/reference/java-conventions.md`, `docs/tech-design/reference/framework-patterns.md`, `docs/system-design/system/constitution.md`, ADR 001
> Test framework: JUnit 5 + AssertJ + Mockito + Spring Boot Test

---

## Scope

`market-app` is a pure wiring module — it contains no business logic. Its testable responsibilities are:

1. **Config loading and validation** — `MarketProperties` binding, `MarketConfigValidator` rules, `YamlMarketConfigLoader`, `JdbcMarketConfigLoader`
2. **Application context assembly** — correct beans are present (or absent) per topology profile and feature flags
3. **Profile and topology selection** — `MarketApplication` maps topology enum to Spring profile; `TopologyAConfiguration` and `TopologyBCConfiguration` activate the correct transport/codec/lease beans
4. **Conditional bean activation** — `RfqConfiguration`, `PersistenceConfiguration`, `MetricsConfiguration`, `AdminConfiguration`, etc. respect their `@ConditionalOnProperty` guards
5. **Startup sequencing** — `RecoveryHealthIndicator` starts DOWN and transitions UP; `MarketConfigValidator` runs before domain beans start
6. **Scheduled tasks** — `MetricsReporter`, `SnapshotScheduler`, `TradingScheduler` fire at the correct intervals and invoke the correct collaborators
7. **Health endpoint** — `/actuator/health` reflects `RecoveryHealthIndicator` state

---

## Test Class Inventory

| Test Class | Package | Category | Tests | Purpose |
|------------|---------|----------|-------|---------|
| `MarketConfigValidatorTest` | `com.soliscode.market.app` | unit | ~30 | Validates all `MarketConfigValidator` rules individually and in batch |
| `FixpSettingsValidatorTest` | `com.soliscode.market.app` | unit | 12 | T-0439 (Feature 042 SET-1, SET-4, SET-5, design §5.3): each start-up refusal of the binary order-entry settings, naming the session: a FIXP session while disabled, roles, FIX settings, the JDBC source leaving the list unread, a client CompID a FIXP session shares, the field limits, open orders that do not fit; built from what the process has |
| `FixpConfigurationTest` | `com.soliscode.market.app.config` | unit | 10 | T-0439: the FIXP sessions from the registry, CompIDs differing in case refused before any is opened, the stores per topology, the acceptor and its sinks over the FIX acceptor's seams bound over loopback, the port clash, the cold spare, a bind asked for before the refresh, one CompID configured twice, a FIXP session removed through the membership; the properties' defaults |
| `FixpWiringTest` | `com.soliscode.market.app.config` | unit | 5 | T-0439: the library poller's duty cycle then the FIXP poll, the FIX ports' refusal from the registry, the outbound poller's FIXP sinks and end-of-day cut, the cold spare's takeover order |
| `FixpPropertiesTest` | `com.soliscode.market.app.config` | unit | 3 | T-0439: every `market.order-entry.fixp` key binds; a value out of range refused; a session's `protocol` binds |
| `MarketPropertiesBindingTest` | `com.soliscode.market.app` | unit | ~15 | Validates `MarketProperties` binds correctly from YAML sources |
| `TopologyAContextTest` | `com.soliscode.market.app` | integration | ~20 | Verifies Topology A context loads with correct beans present and absent |
| `TopologyBCContextTest` | `com.soliscode.market.app` | integration | ~15 | Verifies Topology B/C context loads with correct beans present and absent |
| `FeatureFlagContextTest` | `com.soliscode.market.app` | integration | ~18 | Verifies conditional beans activate/suppress correctly per feature flags |
| `MarketApplicationProfileTest` | `com.soliscode.market.app` | unit | ~6 | Verifies topology-to-profile mapping in `MarketApplication.main()` |
| `RecoveryHealthIndicatorTest` | `com.soliscode.market.app` | unit | ~5 | Verifies health indicator lifecycle: DOWN until `markRecoveryComplete()` |
| `JdbcMarketConfigLoaderTest` | `com.soliscode.market.app` | integration | ~12 | Verifies JDBC config loading reads all four config tables correctly |
| `MarketConfigRepositoryTest` | `com.soliscode.market.app` | integration | ~10 | Verifies `MarketConfigRepository` maps SQL rows to config objects |
| `TradingSchedulerTest` | `com.soliscode.market.app` | unit | ~4 | Verifies `TradingScheduler` calls `MarketStateManager` on open/close |
| `MetricsReporterTest` | `com.soliscode.market.app` | unit | ~5 | Verifies `MetricsReporter.report()` reads Agrona counters and updates Micrometer |
| `SnapshotSchedulerTest` | `com.soliscode.market.app` | unit | ~3 | Verifies `SnapshotScheduler.snapshot()` delegates to `SnapshotWriter` |
| `AdminConfigurationContextTest` | `com.soliscode.market.app` | integration | ~10 | Verifies `AdminConfiguration` wires correct `AdminTransport` type per profile |

---

## Fixtures and Builders

### `MarketPropertiesFixture`

**Purpose:** Produces pre-built `MarketProperties` instances covering common valid and invalid configurations without YAML parsing.
**Used by:** `MarketConfigValidatorTest`, `TradingSchedulerTest`, `MetricsReporterTest`, `SnapshotSchedulerTest`

**Key methods:**
- `topologyA()` — minimal valid Topology A properties (IN_PROCESS transport, persistence disabled, no etcd)
- `topologyB()` — minimal valid Topology B properties (SOCKET transport, persistence enabled, etcd configured)
- `withPersistenceEnabled(boolean)` — override persistence flag
- `withTransportType(TransportType)` — override transport type
- `withCollarEnabled(int widthBps)` — enable COLLAR price protection with given width
- `withPriceBandEnabled(int widthBps)` — enable price band with given width
- `withPoolSize(int poolSize, int maxRestingOrders)` — set pool and max-resting-orders for pool-size validation
- `withRfqEnabled(int maxConcurrentRfqs)` — enable RFQ with given pool size
- `withInstruments(InstrumentConfig...)` — supply custom instrument list (for duplicate detection)
- `withSessions(SessionConfig...)` — supply custom session list (for duplicate detection)
- `withMissingPersistencePaths()` — persistence enabled but paths null/blank
- `withMissingEtcdEndpoints()` — Topology B but etcd endpoints empty
- `withReferencePriceFile(String filePath)` — set store type FILE with given path
- `withReferencePriceFileNoPath()` — set store type FILE but leave path null

### `TestApplicationYaml`

**Purpose:** Provides minimal `application.yml` content strings for use with `@SpringBootTest` and `@TestPropertySource` to spin up sliced Spring contexts quickly.
**Used by:** `TopologyAContextTest`, `TopologyBCContextTest`, `FeatureFlagContextTest`, `AdminConfigurationContextTest`, `JdbcMarketConfigLoaderTest`

**Key methods:**
- `topologyAMinimal()` — returns YAML string for Topology A, no persistence, one instrument
- `topologyAWithRfq()` — Topology A with `market.rfq.enabled=true`
- `topologyAWithMetrics()` — Topology A with `market.metrics.enabled=true`
- `topologyAWithPersistence()` — intentionally invalid (persistence + Topology A); used for negative tests
- `jdbcSourceBootstrap()` — bootstrap section for JDBC config source with H2 URL

### `H2ConfigSchema`

**Purpose:** SQL scripts that create and seed the four JDBC config tables (`market_config_properties`, `market_instruments`, `market_sessions`, `market_session_instruments`) in H2 for `JdbcMarketConfigLoaderTest` and `MarketConfigRepositoryTest`.
**Used by:** `JdbcMarketConfigLoaderTest`, `MarketConfigRepositoryTest`

**Key methods:**
- `createSchema()` — DDL for all four tables compatible with H2
- `seedMinimalTopologyA()` — inserts minimal valid Topology A config rows
- `seedWithDuplicateInstrument()` — inserts two rows with identical `id` for negative tests
- `seedWithDuplicateSession()` — inserts duplicate `(sender_comp_id, target_comp_id)` pair

---

## Unit Tests

### `MarketConfigValidatorTest`

**Tests:** `MarketConfigValidator`
**Mocks:** None — constructed with `MarketPropertiesFixture`-built properties; `afterSingletonsInstantiated()` called directly.

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_pass_when_topologyA_with_inProcessTransport` | Valid Topology A config | No exception thrown |
| `should_fail_when_topologyA_with_socketTransport` | `SINGLE_PROCESS` + `SOCKET` | Exception contains `"Topology A requires transport.type=IN_PROCESS"` |
| `should_fail_when_topologyA_with_highPerfTransport` | `SINGLE_PROCESS` + `HIGH_PERF` | Exception contains `"Topology A requires transport.type=IN_PROCESS"` |
| `should_fail_when_topologyBC_with_inProcessTransport` | `MULTI_PROCESS_LOCAL` + `IN_PROCESS` | Exception contains `"Topology B/C requires transport.type=SOCKET or HIGH_PERF"` |
| `should_fail_when_topologyA_and_persistenceEnabled` | `SINGLE_PROCESS` + `persistence.enabled=true` | Exception contains `"Persistence is not supported in Topology A"` |
| `should_fail_when_topologyBC_and_persistenceDisabled` | `MULTI_PROCESS_LOCAL` + `persistence.enabled=false` | Exception contains `"Persistence must be enabled in Topology B/C"` |
| `should_fail_when_highPerf_with_textCodec` | `HIGH_PERF` + `TEXT` codec | Exception contains `"TEXT codec is not compatible with HIGH_PERF transport"` |
| `should_pass_when_highPerf_with_sbeCodec` | `HIGH_PERF` + `SBE` codec | No exception thrown |
| `should_fail_when_collarEnabled_and_widthBpsZero` | `COLLAR` + `widthBps=0` | Exception contains `"Collar width-bps must be >= 1"` |
| `should_fail_when_collarEnabled_and_widthBpsNegative` | `COLLAR` + `widthBps=-1` | Exception contains `"Collar width-bps must be >= 1"` |
| `should_pass_when_collarEnabled_and_widthBpsOne` | `COLLAR` + `widthBps=1` | No exception thrown |
| `should_fail_when_priceBandEnabled_and_widthBpsZero` | `price-band.enabled=true` + `widthBps=0` | Exception contains `"Price band width-bps must be >= 1"` |
| `should_fail_when_poolSizeLessThanMaxRestingOrders` | `poolSize=99`, `maxRestingOrders=100` | Exception contains `"order-state-pool-size must be >= max-resting-orders"` |
| `should_pass_when_poolSizeEqualsMaxRestingOrders` | `poolSize=100`, `maxRestingOrders=100` | No exception thrown |
| `should_fail_when_referencePriceFile_and_pathAbsent` | `store-type=FILE`, no path | Exception contains `"reference-price.file-path is required when store-type=FILE"` |
| `should_pass_when_referencePriceFile_and_pathPresent` | `store-type=FILE`, path set | No exception thrown |
| `should_fail_when_persistenceEnabled_and_commandLogPathAbsent` | Persistence paths partially absent | Exception contains persistence path message |
| `should_fail_when_jdbcSource_and_datasourceUrlAbsent` | `config.source=JDBC`, no URL | Exception contains `"datasource.url is required when config.source=JDBC"` |
| `should_fail_when_topologyBC_and_etcdEndpointsEmpty` | Topology B + empty etcd list | Exception contains `"lease.etcd.endpoints required for Topology B/C"` |
| `should_fail_when_duplicateInstrumentId` | Two instruments with same `id` | Exception contains `"Duplicate instrument id"` |
| `should_fail_when_duplicateInstrumentSymbol` | Two instruments with same `symbol` | Exception contains `"Duplicate instrument"` |
| `should_fail_when_duplicateSession` | Two sessions with same `(senderCompId, targetCompId)` | Exception contains `"Duplicate session"` |
| `should_fail_when_marketDataDepthLessThanOne` | `depth=0` | Exception contains `"market-data.depth must be >= 1"` |
| `should_fail_when_matchingThreadCountZero` | `thread-count=0` | Exception contains `"matching.thread-count must be >= 1"` |
| `shouldFailWhenLeaseTtlTooShort` | `ttl-seconds=1` | Exception contains lease TTL range message |
| `shouldFailWhenHeartbeatIntervalTooLarge` | `heartbeat >= ttl/2` | Exception contains `"lease heartbeat-interval must be < ttl / 2"` |
| `should_fail_when_rfqEnabled_and_maxConcurrentRfqsZero` | `rfq.enabled=true`, `max-concurrent-rfqs=0` | Exception contains `"rfq.max-concurrent-rfqs must be >= 1"` |
| `should_report_all_violations_in_single_exception` | Multiple rule violations at once | Single exception message contains all error strings |

### `MarketPropertiesBindingTest`

**Tests:** `MarketProperties` record binding via `@ConfigurationProperties`
**Mocks:** None — uses `ApplicationContextRunner` with inline property sources.

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_bind_topology_enum_from_yaml` | `market.topology=SINGLE_PROCESS` in YAML | `props.topology() == Topology.SINGLE_PROCESS` |
| `should_bind_topology_multiProcessLocal` | `MULTI_PROCESS_LOCAL` | `props.topology() == Topology.MULTI_PROCESS_LOCAL` |
| `should_bind_transportType_inProcess` | `market.transport.type=IN_PROCESS` | `props.transport().type() == IN_PROCESS` |
| `should_bind_codecType_sbe` | `market.codec.type=SBE` | `props.codec().type() == SBE` |
| `should_bind_instrument_list` | YAML instruments list with 2 entries | `props.instruments().size() == 2`; id/symbol/tick populated |
| `should_bind_session_list` | YAML sessions list with 1 entry | `props.sessions().list().get(0)` has correct `senderCompId` and `cancelOnDisconnect` |
| `should_bind_rfq_quoteWindow_timer` | `market.rfq.quote-window.default-type=TIMER` | `props.rfq().quoteWindow().defaultType() == WindowType.TIMER` |
| `should_bind_persistence_paths` | YAML persistence section | `commandLogPath`, `eventLogPath`, `snapshotPath` non-null |
| `should_default_metrics_to_disabled` | `market.metrics.enabled` absent | `props.metrics().enabled() == false` |
| `should_default_rfq_to_disabled` | `market.rfq.enabled` absent | `props.rfq().enabled() == false` |
| `should_bind_lease_etcd_endpoints` | YAML list of etcd endpoints | `props.lease().etcd().endpoints()` contains expected URLs |
| `should_bind_nullable_instrument_fields` | instrument with no `lowest-price`, no `highest-price` | `lowestPrice()` and `highestPrice()` return null |
| `should_bind_session_allowedInstruments_wildcard` | `allowed-instruments: "*"` | `props.sessions().list().get(0).allowedInstruments().equals("*")` |
| `should_reject_unknown_topology_value` | `market.topology=INVALID_VALUE` | binding throws `BindException` or context fails to load |
| `should_bind_admin_enabled_default_true` | `market.admin.enabled` absent | `props.admin().enabled() == true` |

### `MarketApplicationProfileTest`

**Tests:** Profile selection logic in `MarketApplication.main()` — specifically the topology-to-profile mapping.
**Mocks:** `SpringApplication` to capture the profile set before `run()` is called.

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_set_topologyA_profile_for_SINGLE_PROCESS` | `market.topology=SINGLE_PROCESS` system property | Active profile is `topology-a` |
| `should_set_topologyB_profile_for_MULTI_PROCESS_LOCAL` | `market.topology=MULTI_PROCESS_LOCAL` | Active profile is `topology-b` |
| `should_set_topologyC_profile_for_MULTI_MACHINE` | `market.topology=MULTI_MACHINE` | Active profile is `topology-c` |
| `shouldDefaultToSingleProcessWhenNoProperty` | No `market.topology` property or env var | Active profile is `topology-a` |
| `shouldThrowForUnknownTopology` | `market.topology=UNKNOWN` | `IllegalArgumentException` with message containing `"Unknown topology"` |
| `should_prefer_system_property_over_env_var` | Both set to different values | Profile uses system property value |

### `RecoveryHealthIndicatorTest`

**Tests:** `RecoveryHealthIndicator`
**Mocks:** None.

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_return_DOWN_on_construction` | Freshly constructed indicator | `health().getStatus() == Status.DOWN` |
| `should_return_DOWN_detail_recovering` | Before `markRecoveryComplete()` | `health().getDetails().get("state").equals("recovering")` |
| `should_return_UP_after_markRecoveryComplete` | After `markRecoveryComplete()` called | `health().getStatus() == Status.UP` |
| `should_return_UP_detail_recovery_complete` | After `markRecoveryComplete()` | `health().getDetails().get("state").equals("recovery-complete")` |
| `isUp_returns_false_before_completion` | Before `markRecoveryComplete()` | `isUp() == false` |

### `TradingSchedulerTest`

**Tests:** `TradingScheduler`
**Mocks:** `MarketStateManager`

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_set_marketOpen_on_marketOpen_call` | `marketOpen()` invoked directly | `marketStateManager.setOpen(true)` called once |
| `should_set_marketClosed_on_marketClose_call` | `marketClose()` invoked directly | `marketStateManager.setOpen(false)` called once |
| `should_not_interact_with_stateManager_on_construction` | Object constructed | No interactions with `MarketStateManager` |
| `should_set_open_independently_of_close` | Both methods called separately | Each call invokes the correct `setOpen` argument |

### `MetricsReporterTest`

**Tests:** `MetricsReporter`
**Mocks:** `CountersManager`, `MeterRegistry`

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_read_counters_and_update_registry_on_report` | `report()` invoked | `countersManager.getCounterValue()` called; `meterRegistry` gauge/counter updated |
| `should_not_throw_when_countersManager_returns_zero` | All counter slots at zero | `report()` completes without exception |
| `should_not_throw_when_registry_unavailable` | Registry is null (metrics disabled scenario) | `report()` guards null registry gracefully |
| `should_compute_fill_rate_between_report_calls` | Counter incremented between two `report()` calls | Rate metric reflects delta, not absolute count |
| `should_update_latency_min_max_on_report` | Latency counter slots populated | Min and max gauges updated with slot values |

### `SnapshotSchedulerTest`

**Tests:** `SnapshotScheduler`
**Mocks:** `SnapshotWriter`

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_delegate_to_snapshotWriter_on_snapshot` | `snapshot()` called | `snapshotWriter.takeSnapshot()` invoked exactly once |
| `should_not_throw_when_snapshotWriter_completes` | Normal completion | No exception propagated |
| `should_propagate_exception_from_snapshotWriter` | `SnapshotWriter` throws | Exception propagates from `snapshot()` (scheduler logs and continues) |

---

## Integration Tests

Integration tests use Spring Boot's `@SpringBootTest` with `webEnvironment = NONE` plus minimal mocks for domain beans that would require network or file I/O. H2 is used in place of PostgreSQL for JDBC tests. Domain module beans (`ClobMatchingEngine`, `MarketAcceptor`, etc.) are replaced with `@MockBean` instances to keep context startup fast and side-effect free.

### `TopologyAContextTest`

**Scope:** `market-app` `TopologyAConfiguration` + all always-on `@Configuration` classes
**Setup:** `@SpringBootTest` with `topology-a` profile, `TestApplicationYaml.topologyAMinimal()` properties, all domain module classes replaced with `@MockBean`.

| Method | Scenario | What Is Verified |
|--------|----------|----------------|
| `should_create_inProcessTransport_bean` | Topology A context | `Transport<MatchingCommand, MatchingEvent>` bean is `InProcessTransport` |
| `should_not_create_sbeCodec_bean` | Topology A context | No `Codec<MatchingCommand, MatchingEvent>` bean in context |
| `should_create_inMemoryLeaseManager_for_matching` | Topology A context | `matchingLeaseManager` bean is `InMemoryLeaseManager` |
| `should_create_inMemoryLeaseManager_for_marketData` | Topology A context | `marketDataLeaseManager` bean is `InMemoryLeaseManager` |
| `should_create_embeddedSequencer_bean` | Topology A context | `SequencerProcessor` bean present |
| `should_not_create_sequencerLogTransport_bean` | Topology A context | No `SequencerLogTransport` bean |
| `should_not_create_snapshotWriter_when_persistence_disabled` | `persistence.enabled=false` (default) | No `SnapshotWriter` bean |
| `should_not_create_rfqEngine_when_rfq_disabled` | `rfq.enabled=false` (default) | No `RfqEngine` bean |
| `should_create_bookChangedQueue_spsc_bean` | Topology A, RFQ disabled | `bookChangedQueue` bean is `SpscArrayQueue` |
| `should_not_create_metricsReporter_when_metrics_disabled` | `metrics.enabled=false` | No `MetricsReporter` bean |
| `should_create_recoveryHealthIndicator_bean` | Always | `RecoveryHealthIndicator` bean present |
| `should_create_orderContextStore_bean` | Always | `OrderContextStore` bean present |
| `should_create_sessionConfiguration_beans` | Always | `FIXTranslator`, `PreTradeValidator`, `ExecutionReportBuilder` beans present |
| `should_create_matchingConfiguration_beans` | Always | `MatchingEngine`, `OrderManager`, `MdSbeInstrumentRouter` beans present |
| `should_mark_recoveryHealthIndicator_UP_at_startup_in_topology_a` | Topology A startup | `RecoveryHealthIndicator.isUp() == true` after context refresh |
| `should_create_adminConfiguration_beans_when_admin_enabled` | `admin.enabled=true` (default) | `AdminCommandRouter`, `AdminFIXAcceptor` beans present |
| `should_not_create_adminConfiguration_beans_when_admin_disabled` | `market.admin.enabled=false` | No `AdminCommandRouter` bean |
| `should_create_inProcessAdminTransport_for_all_four_targets` | Topology A with admin enabled | All four `AdminTransport` qualifier beans are `InProcessAdminTransport` |
| `should_create_depthCacheStore_with_instrument_entries` | Instruments list in config | `DepthCacheStore` bean with entries for each configured instrument |
| `should_create_auditConfiguration_beans` | Always | `AuditEventConsumer`, `TradeRecordWriter` beans present |

### `TopologyBCContextTest`

**Scope:** `market-app` `TopologyBCConfiguration` + all always-on classes
**Setup:** `@SpringBootTest` with `topology-b` profile, persistence enabled, SOCKET transport, mock etcd, H2, all domain beans `@MockBean`.

| Method | Scenario | What Is Verified |
|--------|----------|----------------|
| `should_create_socketTransport_bean_for_topologyB` | Topology B, `transport.type=SOCKET` | `Transport` bean is `SocketTransport` |
| `should_create_sbeCodec_bean_for_topologyB` | Topology B | `Codec` bean is `SbeCodec` |
| `should_create_etcdLeaseManager_for_matching` | Topology B | `matchingLeaseManager` bean is `EtcdLeaseManager` |
| `should_create_sequencerLogTransport_bean` | Topology B | `SequencerLogTransport` bean present |
| `should_create_persistenceConfiguration_beans_when_enabled` | `persistence.enabled=true` | `SnapshotWriter`, `SnapshotLoader`, `WatermarkStore`, `EventLogWriter`, `SequenceNumberStore` beans present |
| `should_create_socketAdminTransport_for_all_four_targets_in_topologyBC` | Topology B | All four `AdminTransport` qualifier beans are `SocketAdminTransport` |
| `should_not_create_inProcessTransport_bean_in_topologyBC` | Topology B | No `InProcessTransport` bean of matching command type |
| `should_create_bookChangedLogTransport_chronicle_for_topologyB` | Topology B | `BookChangedLogTransport` is Chronicle variant |
| `should_create_bookChangedLogTransport_aeron_for_topologyC` | Topology C | `BookChangedLogTransport` is Aeron variant |
| `should_create_rfqLeaseManager_when_rfq_enabled_in_topologyB` | Topology B, `rfq.enabled=true` | `rfqLeaseManager` bean is `EtcdLeaseManager` |
| `should_fail_startup_when_topologyBC_transport_is_inProcess` | `transport.type=IN_PROCESS` in Topology B | Context refresh fails with `IllegalStateException` containing topology compatibility message |
| `should_fail_startup_when_topologyBC_persistence_disabled` | `persistence.enabled=false` in Topology B | Context refresh fails with persistence requirement message |
| `should_create_auditEventLogWatermark_bean` | Topology B | `AuditEventLogWatermark` bean present |
| `should_create_sessionEventLogWatermark_bean` | Topology B | `SessionEventLogWatermark` bean present |
| `should_create_eventLogCatchUpReader_bean` | Topology B | `EventLogCatchUpReader` bean present |

### `FeatureFlagContextTest`

**Scope:** Conditional bean activation in `market-app` across feature flags
**Setup:** `ApplicationContextRunner` (no servlet, fast) with minimal mocked infrastructure.

| Method | Scenario | What Is Verified |
|--------|----------|----------------|
| `should_create_rfqConfiguration_beans_when_rfq_enabled` | `market.rfq.enabled=true` | `RfqEngine`, `QuoteWindowManager`, `QuoteSelector`, `DealerRouter`, `RfqLeaseHolder` beans present |
| `should_not_create_rfqConfiguration_beans_when_rfq_disabled` | `market.rfq.enabled=false` (default) | No `RfqEngine` bean |
| `should_create_timerWindowStrategy_when_quoteWindow_TIMER` | `rfq.quote-window.default-type=TIMER` | `QuoteWindowManager` bean built with `TimerWindowStrategy` |
| `should_create_minDealerWindowStrategy_when_quoteWindow_MIN_DEALER` | `rfq.quote-window.default-type=MIN_DEALER` | `QuoteWindowManager` built with `MinDealerWindowStrategy` |
| `should_create_bestPriceStrategy_when_quoteSelection_BEST_PRICE` | `rfq.quote-selection.strategy=BEST_PRICE` | `QuoteSelector` built with `BestPriceStrategy` |
| `RfqDealerPolicyTest.withTheResolverEachInstrumentsResolvedDisclosureModelAndAnonymousMinimumApply` | `rfq.anonymization.strategy` and `min-dealers` at venue, group and instrument (T-0313) | `RfqDealerPolicy.disclosure` and `anonymousMinDealers` answer each instrument's resolved values; without the resolver, the venue's |
| `should_create_metricsConfiguration_when_metrics_enabled` | `market.metrics.enabled=true` | `CountersManager`, `MetricsReporter` beans present |
| `should_not_create_metricsConfiguration_when_metrics_disabled` | `market.metrics.enabled=false` | No `CountersManager` bean |
| `should_create_persistenceConfiguration_beans_when_enabled` | `persistence.enabled=true` + Topology B | `SnapshotScheduler` bean present with correct dependency |
| `should_not_create_snapshotScheduler_when_persistence_disabled` | `persistence.enabled=false` | No `SnapshotScheduler` bean |
| `should_not_create_tradingScheduler_when_trading_hours_absent` | No `market.pre-trade.trading-hours` property | No `TradingScheduler` bean |
| `should_create_tradingScheduler_when_trading_hours_configured` | Open/close crons present | `TradingScheduler` bean present |
| `should_create_referencePriceStore_none_when_storeType_NONE` | `store-type=NONE` | `ReferencePriceStore` is no-op implementation |
| `should_create_fileReferencePriceStore_when_storeType_FILE` | `store-type=FILE` + path set | `ReferencePriceStore` is `FileReferencePriceStore` |
| `should_create_jdbcReferencePriceStore_when_storeType_JDBC` | `store-type=JDBC` + JDBC config | `ReferencePriceStore` is `JdbcReferencePriceStore` |
| `should_create_mpscFillEventQueue_when_rfq_and_lastTrade_enabled` | `rfq.enabled=true`, `LAST_TRADE` field group | `fillEventQueue` bean is `MpscArrayQueue` (two producers) |
| `should_create_spscFillEventQueue_when_rfq_disabled_and_lastTrade_enabled` | `rfq.enabled=false`, `LAST_TRADE` field group | `fillEventQueue` bean is `SpscArrayQueue` (one producer) |
| `should_not_create_fillEventQueue_when_depth_only_field_group` | Only `DEPTH` field group | No `fillEventQueue` bean |

### `JdbcMarketConfigLoaderTest`

**Scope:** `JdbcMarketConfigLoader` + `MarketConfigRepository`
**Setup:** H2 in-memory database; `H2ConfigSchema` seeds data before each test.

| Method | Scenario | What Is Verified |
|--------|----------|----------------|
| `should_load_topology_from_market_config_properties_table` | `topology=SINGLE_PROCESS` in DB | `props.topology() == Topology.SINGLE_PROCESS` |
| `should_load_instruments_from_market_instruments_table` | Two instruments seeded | `props.instruments().size() == 2`; id, symbol, tickSize correct |
| `should_load_sessions_from_market_sessions_table` | One session seeded | `props.sessions().list().size() == 1`; senderCompId, heartbeatInterval correct |
| `should_load_allowed_instruments_from_session_instruments_table` | Session with two instruments | `allowedInstruments` contains both instrument IDs |
| `should_set_allowedInstruments_wildcard_for_session_with_no_rows` | Session with no rows in `market_session_instruments` | `allowedInstruments == "*"` |
| `should_load_nullable_instrument_fields_as_null` | Instrument with no `minPrice` | `minPrice()` returns null |
| `should_apply_flyway_migrations_on_startup` | Fresh H2 DB, JDBC config source | Schema tables created by Flyway before load |
| `should_fail_when_market_config_properties_table_missing` | Flyway migrations not run | Meaningful `DataAccessException` or startup failure |
| `should_load_cancelOnDisconnect_default_true` | Session row with `cancel_on_disconnect=NULL` | Default value `true` applied |
| `should_load_firm_config_from_market_firm_config_table` | Firm config rows present | Firm exposure and notional caps loaded into `FirmRegistry` (firm rate limits removed, T-0375) |
| `should_load_all_four_tables_in_single_load_call` | All tables seeded | All properties, instruments, sessions, session-instruments loaded in one call to `load()` |
| `should_fail_gracefully_when_jdbc_connection_fails` | H2 not available | Meaningful exception; startup does not hang |

### `MarketConfigRepositoryTest`

**Scope:** `MarketConfigRepository` SQL mapping
**Setup:** H2 in-memory database; `H2ConfigSchema` seeds data.

| Method | Scenario | What Is Verified |
|--------|----------|----------------|
| `should_return_empty_map_when_no_config_properties_rows` | Empty `market_config_properties` | `loadProperties()` returns empty map |
| `should_map_all_property_rows_to_map_entries` | Three rows seeded | `loadProperties()` returns map with all three keys |
| `should_load_instruments_with_all_fields` | Instrument with all columns set | Returned `InstrumentConfig` has correct `id`, `symbol`, `tickSize`, `minPrice`, `maxPrice`, `minQty`, `maxQty`, `lotSize` |
| `should_load_session_instruments_mappings` | Session-instrument rows | `loadSessionInstruments()` returns mapping for correct `(senderCompId, targetCompId)` pair |
| `should_return_empty_list_when_no_instruments` | Empty `market_instruments` | `loadInstruments()` returns empty list |
| `should_handle_null_price_columns` | Instrument with null `min_price` | `minPrice` field is null in returned record |
| `should_handle_null_min_display_qty` | Instrument with null `min_display_qty` | `minDisplayQty()` returns null |
| `should_load_sessions_with_default_heartbeat` | Row with null `heartbeat_interval` | Default value (30) applied |
| `should_load_firm_config_for_known_firms` | Firm config rows seeded | All firm config keys loaded |
| `should_return_empty_firm_config_when_no_rows` | Empty `market_firm_config` | `loadFirmConfig()` returns empty map |

### `AdminConfigurationContextTest`

**Scope:** `AdminConfiguration` bean wiring — especially the four `AdminTransport` qualifier beans
**Setup:** `ApplicationContextRunner` with mocked `SequencerAdminCommandHandler`, `SessionAdminCommandHandler`, etc.

| Method | Scenario | What Is Verified |
|--------|----------|----------------|
| `should_create_all_admin_beans_when_admin_enabled` | Default (`admin.enabled=true`) | `AdminCommandRouter`, `AdminFIXAcceptor`, `AdminRestController`, `AdminHealthAggregator` beans present |
| `should_not_create_admin_beans_when_admin_disabled` | `market.admin.enabled=false` | No `AdminCommandRouter` bean |
| `should_wire_inProcessAdminTransport_for_all_targets_in_topologyA` | Topology A | All four `@Qualifier` `AdminTransport` beans are `InProcessAdminTransport` |
| `should_wire_socketAdminTransport_for_all_targets_in_topologyBC` | Topology B | All four `@Qualifier` `AdminTransport` beans are `SocketAdminTransport` |
| `should_create_adminInstrumentResolver_with_instrument_count` | Two instruments in config | `AdminInstrumentResolver` built with both instruments |
| `should_create_adminCompIdValidator_with_authorized_comp_ids` | `admin.fix.authorized-comp-ids` in config | `AdminCompIdValidator` built with those IDs |
| `should_create_adminHealthAggregator_with_four_transports` | All four transports present | `AdminHealthAggregator` wired with all four qualifiers |
| `should_create_adminCommandLogger_bean` | Admin enabled | `AdminCommandLogger` bean present |
| `should_create_adminFIXAcceptor_with_init_destroy_lifecycle` | Admin enabled | Bean has correct `initMethod=start`, `destroyMethod=stop` annotations |
| `should_wire_adminFIXHandler_to_commandRouter` | Admin enabled | `AdminFIXHandler` receives `AdminCommandRouter` dependency |

---

## Performance Tests (JMH)

`market-app` contains no hot-path logic. No JMH benchmarks belong here. Performance-sensitive logic is in `market-matching` (CLOB engine, `OrderBook`, `StopList`) and `market-session` (`PreTradeValidator`). Those modules own their own benchmarks.

The only performance-adjacent concern in `market-app` is Spring context startup time. This is measured as an integration test metric, not a JMH benchmark.

### `ContextStartupTimeTest`

**Target:** Spring `ApplicationContext` refresh duration
**Metric:** Wall time from `SpringApplication.run()` start to `ApplicationReadyEvent`
**Baseline:** Topology A context with all mocked domain beans should load in < 5 seconds on developer hardware

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_start_topologyA_context_within_five_seconds` | Full mocked Topology A context | Context ready event fires within 5 000 ms |

---

## Acceptance Criteria Coverage

The constitution defines success criteria (numbered 1–17) and NFRs. Those directly exercisable through `market-app` tests are:

| AC / NFR ID | Test Class | Test Method(s) | Notes |
|-------------|-----------|----------------|-------|
| SC-4 (layer isolation — no annotations in domain modules) | `TopologyAContextTest` | `should_create_sessionConfiguration_beans`, `should_create_matchingConfiguration_beans` | Verified indirectly: if domain modules had Spring annotations they would register duplicate beans and break context; compile-time enforcement via module dependency graph |
| SC-5 (recovery gates Logon) | `TopologyAContextTest` | `should_mark_recoveryHealthIndicator_UP_at_startup_in_topology_a` | In Topology A recovery is immediate; Topology B/C recovery gate is tested via health indicator state |
| SC-7 (swap CLOB for stub requires no changes outside wiring) | `TopologyAContextTest` | `should_create_matchingConfiguration_beans` | `MatchingEngine` interface injected via DI; `@MockBean` substitution demonstrates swappability at test time |
| SC-9 (throughput benchmark ≥ 10 000 orders/sec) | Not tested in `market-app` | — | Belongs in `market-matching` JMH benchmarks |
| N-06 (modules independently unit-testable) | All test classes | All unit tests | Demonstrated by tests running without Spring context and without wiring other modules |
| NFR / Startup sequencing | `TopologyAContextTest` | `should_mark_recoveryHealthIndicator_UP_at_startup_in_topology_a` | Health DOWN before recovery, UP after |
| Config validation batch reporting | `MarketConfigValidatorTest` | `should_report_all_violations_in_single_exception` | All errors in one exception per spec |
| Topology A — no persistence beans | `TopologyAContextTest` | `should_not_create_snapshotWriter_when_persistence_disabled` | |
| Topology A — no codec bean | `TopologyAContextTest` | `should_not_create_sbeCodec_bean` | |
| Topology B/C — persistence required | `TopologyBCContextTest` | `should_fail_startup_when_topologyBC_persistence_disabled` | |
| HIGH_PERF + TEXT codec rejected | `MarketConfigValidatorTest` | `should_fail_when_highPerf_with_textCodec` | |
| MPSC vs SPSC fill event queue selection | `FeatureFlagContextTest` | `should_create_mpscFillEventQueue_when_rfq_and_lastTrade_enabled`, `should_create_spscFillEventQueue_when_rfq_disabled_and_lastTrade_enabled` | |
| RFQ disabled by default | `FeatureFlagContextTest` | `should_not_create_rfqConfiguration_beans_when_rfq_disabled` | |
| Admin enabled by default | `TopologyAContextTest` | `should_create_adminConfiguration_beans_when_admin_enabled` | |
| JDBC config loading from four tables | `JdbcMarketConfigLoaderTest` | `should_load_all_four_tables_in_single_load_call` | |
| Flyway migrations applied before load | `JdbcMarketConfigLoaderTest` | `should_apply_flyway_migrations_on_startup` | |
| Topology-to-profile mapping | `MarketApplicationProfileTest` | All six methods | |
| Recovery indicator DOWN/UP lifecycle | `RecoveryHealthIndicatorTest` | All five methods | |

---

## Test Configuration

### Topology A unit/integration test profile (`src/test/resources/application-test.yml`)

```yaml
market:
  topology: SINGLE_PROCESS
  config:
    source: YAML
  transport:
    type: IN_PROCESS
    inbound-queue-capacity: 64
    outbound-queue-capacity: 64
  persistence:
    enabled: false
  metrics:
    enabled: false
  rfq:
    enabled: false
  admin:
    enabled: true
    fix:
      authorized-comp-ids: [ADMIN]
    transport:
      timeout-ms: 100
  order-entry:
    port: 0
  market-data:
    port: 0
    depth: 1
    pool-size: 4
    queue-capacity: 16
    rfq-fill-queue-capacity: 64
    sink:
      enabled: false
  matching:
    thread-count: 1
    cancel-replace-priority: RESET_ON_ANY_CHANGE
    self-match-prevention: NONE
    market-order-no-liquidity: CANCEL
    market-order-price-protection: NONE
    order-state-pool-size: 1000
    pool-exhaustion-policy: REJECT
    iceberg:
      display-priority-rule: SAME_PRIORITY
  pre-trade:
    max-resting-orders: 1000
    price-band:
      enabled: false
  session:
    store-type: MEMORY
    reference-price:
      store-type: NONE
  sessions:
    heartbeat-policy: SERVER_WINS
    seq-num-reset-policy: CONTINUE
    double-logon-policy: FORCE_LOGOUT_OLD
    min-heartbeat-interval: 5
    list:
      - sender-comp-id: MARKET
        target-comp-id: CLIENT1
        heartbeat-interval: 30
        cancel-on-disconnect: true
        allowed-instruments: "*"
  instruments:
    - id: 1
      symbol: AAPL
      tick: "0.0001"
      shard: 0
  lease:
    type: IN_MEMORY
    ttl-seconds: 10
    heartbeat-interval-seconds: 3
```

### H2 JDBC test profile (`src/test/resources/application-jdbc-test.yml`)

```yaml
spring:
  datasource:
    url: jdbc:h2:mem:market-test;DB_CLOSE_DELAY=-1;MODE=PostgreSQL
    driver-class-name: org.h2.Driver
    username: sa
    password:
  flyway:
    enabled: true
    locations: classpath:db/migration

market:
  config:
    source: JDBC
    datasource:
      url: jdbc:h2:mem:market-test;DB_CLOSE_DELAY=-1;MODE=PostgreSQL
      username: sa
      password:
```

### JUnit tag definitions (`src/test/resources/junit-platform.properties`)

```properties
junit.jupiter.extensions.autodetection.enabled=true
# Run only unit tests in CI fast path:
#   mvn test -Dgroups=unit
# Run integration tests:
#   mvn test -Dgroups=integration
# Run all:
#   mvn test
```

Tests are tagged with `@Tag("unit")`, `@Tag("integration")`, or `@Tag("perf")` on the class level to allow selective execution via `-Dgroups=`.

---

## Gaps and Risks

| Gap | Mitigation |
|-----|-----------|
| **Spring Boot context startup with real domain beans** — a fully wired context using real `ClobMatchingEngine`, `MarketAcceptor` (network), and Chronicle Queue would be slow and require external infrastructure. Tests use `@MockBean` for all domain module beans, verifying wiring correctness without exercising domain logic. | Domain logic is independently tested in `market-matching`, `market-session`, etc. Context tests verify DI wiring only. |
| **Topology B/C etcd dependency** — `EtcdLeaseManager` requires a running etcd cluster. `TopologyBCContextTest` uses a mock `LeaseManager` bean to sidestep the real etcd client. | Actual etcd integration is tested in the `market-matching` HA integration tests. |
| **`TradingScheduler` cron scheduling** — verifying cron expressions fire at the correct calendar time is brittle in unit tests. The unit tests only verify that the `marketOpen()` / `marketClose()` methods call the correct `MarketStateManager` method. | Cron expression correctness (correct weekday/time) is treated as a deployment configuration concern, verified manually in staging. |
| **`MetricsReporter` actual Agrona counter bridging** — verifying that off-heap counter slots are bridged accurately into Micrometer requires a real `CountersManager`. The unit test uses a spy, not a mock, for `CountersManager` to allow real counter allocation and reads. | Full metric accuracy is verified in `market-matching` benchmarks and observability integration tests. |
| **Flyway migration compatibility with H2** — some PostgreSQL DDL features (e.g. `REFERENCES` foreign keys, certain column defaults) may behave differently in H2's PostgreSQL compatibility mode. | Review migration scripts for H2 compatibility; use `H2Mode=PostgreSQL` and suppress unsupported features with H2-specific SQL guards if needed. |
| **`@ConditionalOnExpression` for `fillEventQueue`** — the SpEL expression `"'${...}'.contains('LAST_TRADE') or '${...}'.contains('SESSION_STATS')"` is not a standard `@ConditionalOnProperty` and is harder to test via `ApplicationContextRunner`. | `FeatureFlagContextTest` exercises this via three explicit property combinations (LAST_TRADE only, SESSION_STATS only, DEPTH only). |
| **Shutdown sequence ordering** — the 15-step shutdown sequence (ADR-based drain order) is not directly testable via Spring context tests. | Drain ordering is verified in multi-module integration tests (`integration` scope, separate test design document). |
