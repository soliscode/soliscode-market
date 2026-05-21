package com.soliscode.market.app;

import java.time.Duration;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import com.soliscode.market.api.EntryPolicy;
import com.soliscode.market.api.RejectCause;
import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.session.ExecInstCancelReplacePolicy;
import com.soliscode.market.session.MassCancelTotalAffectedSemantics;
import com.soliscode.market.session.RateLimitChecker;
import com.soliscode.market.session.RejectCodePreset;

/// Typed nested Java record bound via `@ConfigurationProperties(prefix = "market")`.
///
/// Single source of truth for all `market.*` configuration in the application context.
/// Validated by `config.MarketConfigValidator` before any domain bean starts
/// processing.
///
/// @param topology deployment topology
/// @param config configuration source settings
/// @param matching matching engine settings
/// @param orderEntry order entry port settings
/// @param marketData market data broadcast settings
/// @param preTrade pre-trade validation settings
/// @param transport transport layer settings
/// @param codec codec settings
/// @param metrics metrics export settings
/// @param persistence persistence layer settings
/// @param sessions FIX session policies
/// @param session session store settings
/// @param rfq RFQ engine settings
/// @param lease lease manager settings
/// @param sequencer sequencer settings
/// @param admin admin interface settings
/// @param rateLimit rate limiting settings
/// @param risk pre-trade risk settings
/// @param dropCopy drop copy broadcast settings
/// @param eod end-of-day settings
/// @param instruments instrument definitions
/// @param firms firm definitions
/// @param tradingSchedule daily trading schedule
/// @param features venue feature catalog (Feature 034)
@ConfigurationProperties(prefix = "market")
@SuppressWarnings("SameNameButDifferent") // intentional: nested Firm and PriceBandReference differ by parent context
public record MarketProperties(
        Topology topology,
        @Nullable ConfigSource config,
        Matching matching,
        @Nullable OrderEntry orderEntry,
        MarketData marketData,
        @Nullable PreTrade preTrade,
        TransportConfig transport,
        @Nullable CodecConfig codec,
        @Nullable Metrics metrics,
        Persistence persistence,
        @Nullable Sessions sessions,
        @Nullable SessionStore session,
        @Nullable Rfq rfq,
        Lease lease,
        @Nullable Sequencer sequencer,
        @Nullable Admin admin,
        @Nullable RateLimit rateLimit,
        @Nullable Risk risk,
        @Nullable DropCopy dropCopy,
        @Nullable Eod eod,
        @Nullable List<InstrumentConfig> instruments,
        @Nullable List<Firm> firms,
        @Nullable TradingSchedule tradingSchedule,
        @Nullable Quiescence quiescence,
        @Nullable InstrumentGroups instrumentGroups,
        @Nullable FeaturesConfig features
) {

    // -------------------------------------------------------------------------
    // Convenience accessors
    // -------------------------------------------------------------------------

    /// Returns a flat list of ALL session configs from both firm-nested sessions
    /// and infrastructure sessions. Each entry carries the resolved acceptor
    /// CompID (from `market.sessions.acceptor-comp-id` or the per-session
    /// override). Used by acceptor beans to build the QFJ session list.
    ///
    /// @return merged session config list
    public List<SessionConfig> allSessions() {
        String defaultAcceptor = sessions != null && sessions.acceptorCompId() != null
                ? sessions.acceptorCompId() : "MARKET";
        var result = new ArrayList<SessionConfig>();

        if (firms != null) {
            for (Firm firm : firms) {
                if (firm.sessions() != null) {
                    for (SessionConfig s : firm.sessions()) {
                        result.add(withAcceptor(s, defaultAcceptor));
                    }
                }
            }
        }
        if (sessions != null && sessions.list() != null) {
            for (SessionConfig s : sessions.list()) {
                result.add(withAcceptor(s, defaultAcceptor));
            }
        }
        return result;
    }

    private static SessionConfig withAcceptor(final SessionConfig s, final String defaultAcceptor) {
        if (s.senderCompId() != null) {
            return s;
        }
        return new SessionConfig(
                defaultAcceptor, s.targetCompId(), s.heartbeatInterval(),
                s.cancelOnDisconnect(), s.allowedInstruments(), s.sessionType());
    }

    // -------------------------------------------------------------------------
    // Enums
    // -------------------------------------------------------------------------

    /// Deployment topology.
    public enum Topology {
        /// All layers in one JVM.
        SINGLE_PROCESS,
        /// Multiple processes on a single host (legacy monolithic test profile).
        MULTI_PROCESS_LOCAL,
        /// Feature 026 Phase E2a: Topology B primary process — hosts matching +
        /// session + primary market-data, writes to the Chronicle relay channel.
        MULTI_PROCESS_LOCAL_PRIMARY,
        /// Feature 026 Phase E2a: Topology B relay process — tails the
        /// Chronicle relay channel, hosts only the market-data FIX acceptor.
        MULTI_PROCESS_LOCAL_RELAY,
        /// Distributed across machines (legacy monolithic test profile).
        MULTI_MACHINE,
        /// Phase F (planned): Topology C primary process over Aeron MDC.
        MULTI_MACHINE_PRIMARY,
        /// Phase F (planned): Topology C relay process over Aeron MDC.
        MULTI_MACHINE_RELAY,
        /// T-0093 / F-036: orchestrator-driven launch where the role profile
        /// (e.g. `matching-primary`) supplied via `--spring.profiles.active`
        /// is the source of truth. `MarketApplication.main` skips its
        /// topology-profile injection so the JVM activates only its role's
        /// `@Configuration` classes via the per-role gates. Requires
        /// role-gated transport configs (deferred to T-0091).
        ROLE_DRIVEN
    }

    // -------------------------------------------------------------------------
    // Nested records
    // -------------------------------------------------------------------------

    /// Configuration source settings.
    ///
    /// @param source source type (YAML or JDBC)
    /// @param datasource JDBC datasource settings
    public record ConfigSource(
            Source source,
            DatasourceConfig datasource
    ) {
        /// Configuration source type.
        public enum Source {
            /// YAML file source.
            YAML,
            /// JDBC database source.
            JDBC
        }
    }

    /// JDBC datasource connection settings.
    ///
    /// @param url JDBC URL
    /// @param username database username
    /// @param password database password
    public record DatasourceConfig(
            @Nullable String url,
            @Nullable String username,
            @Nullable String password
    ) {}

    /// Matching engine configuration.
    ///
    /// @param threadCount number of matching threads
    /// @param cancelReplacePriority cancel-replace priority policy
    /// @param selfMatchPrevention self-match prevention mode
    /// @param marketOrderNoLiquidity market order behavior when no liquidity
    /// @param marketOrderPriceProtection market order price protection mode
    /// @param marketOrderCollar market order collar settings
    /// @param orderStatePoolSize pre-allocated order state pool size
    /// @param poolExhaustionPolicy behavior when pool is exhausted
    /// @param maxPriceLevelsPerInstrument max price levels per instrument
    /// @param stopTriggerMode stop order trigger mode
    /// @param stopTriggerBatchSize stop trigger batch size
    /// @param stopCascadeDepthLimit max stop cascade depth
    /// @param stopTriggerFanOutLimit max stop trigger fan-out
    /// @param iceberg iceberg order settings
    /// @param peg peg order settings (Feature 025); null disables peg orders
    /// @param auction auction settings (Feature 035); null = STRICT defaults
    public record Matching(
            int threadCount,
            CancelReplacePriority cancelReplacePriority,
            SelfMatchPrevention selfMatchPrevention,
            MarketOrderNoLiquidity marketOrderNoLiquidity,
            MarketOrderPriceProtection marketOrderPriceProtection,
            @Nullable MarketOrderCollar marketOrderCollar,
            int orderStatePoolSize,
            PoolExhaustionPolicy poolExhaustionPolicy,
            int maxPriceLevelsPerInstrument,
            StopTriggerMode stopTriggerMode,
            int stopTriggerBatchSize,
            int stopCascadeDepthLimit,
            int stopTriggerFanOutLimit,
            @Nullable IcebergConfig iceberg,
            @Nullable Peg peg,
            @Nullable Auction auction
    ) {
        /// Canonical constructor — `@ConstructorBinding` is required because
        /// the record declares an additional convenience constructor below;
        /// without it Spring's record binding silently produces a null
        /// `Matching` value under mixed CLI+YAML sources. See
        /// `feedback_record_constructor_binding.md`.
        @ConstructorBinding
        public Matching { }

        /// Pre-Feature-035 convenience constructor that defaults `auction`
        /// to null (uses STRICT entry policy with freezes disabled).
        /// Preserves source compatibility with existing call sites.
        public Matching(final int threadCountArg,
                        final CancelReplacePriority cancelReplacePriorityArg,
                        final SelfMatchPrevention selfMatchPreventionArg,
                        final MarketOrderNoLiquidity marketOrderNoLiquidityArg,
                        final MarketOrderPriceProtection marketOrderPriceProtectionArg,
                        final @Nullable MarketOrderCollar marketOrderCollarArg,
                        final int orderStatePoolSizeArg,
                        final PoolExhaustionPolicy poolExhaustionPolicyArg,
                        final int maxPriceLevelsPerInstrumentArg,
                        final StopTriggerMode stopTriggerModeArg,
                        final int stopTriggerBatchSizeArg,
                        final int stopCascadeDepthLimitArg,
                        final int stopTriggerFanOutLimitArg,
                        final @Nullable IcebergConfig icebergArg,
                        final @Nullable Peg pegArg) {
            this(threadCountArg, cancelReplacePriorityArg, selfMatchPreventionArg,
                    marketOrderNoLiquidityArg, marketOrderPriceProtectionArg,
                    marketOrderCollarArg, orderStatePoolSizeArg, poolExhaustionPolicyArg,
                    maxPriceLevelsPerInstrumentArg, stopTriggerModeArg,
                    stopTriggerBatchSizeArg, stopCascadeDepthLimitArg,
                    stopTriggerFanOutLimitArg, icebergArg, pegArg, null);
        }
        /// Cancel-replace time priority policy.
        public enum CancelReplacePriority {
            /// Reset priority on any change.
            RESET_ON_ANY_CHANGE,
            /// Preserve priority on quantity decrease only.
            PRESERVE_ON_DECREASE_ONLY
        }

        /// Self-match prevention mode.
        public enum SelfMatchPrevention {
            /// Disabled.
            NONE,
            /// Cancel the aggressive order.
            CANCEL_AGGRESSIVE,
            /// Cancel the resting order.
            CANCEL_RESTING,
            /// Cancel both orders.
            CANCEL_BOTH
        }

        /// Market order behavior when no liquidity exists.
        public enum MarketOrderNoLiquidity {
            /// Cancel the order.
            CANCEL,
            /// Hold the order on the book.
            HOLD,
            /// Reject if book is empty.
            REJECT_IF_EMPTY
        }

        /// Market order price protection mode.
        public enum MarketOrderPriceProtection {
            /// No protection.
            NONE,
            /// Collar-based protection.
            COLLAR
        }

        /// Behavior when the order state pool is exhausted.
        public enum PoolExhaustionPolicy {
            /// Reject new orders.
            REJECT,
            /// Throw an exception.
            THROW
        }

        /// Stop order trigger evaluation mode.
        public enum StopTriggerMode {
            /// Deferred batch evaluation.
            DEFERRED,
            /// Inline evaluation.
            INLINE
        }

        /// Market order collar settings.
        ///
        /// @param reference collar reference price source
        /// @param widthBps collar width in basis points
        public record MarketOrderCollar(
                CollarReference reference,
                int widthBps
        ) {
            /// Collar reference price source.
            public enum CollarReference {
                /// Use last trade price.
                LAST_TRADE,
                /// Use best opposite price.
                BEST_OPPOSITE
            }
        }

        /// Iceberg order configuration.
        ///
        /// @param displayPriorityRule display quantity priority rule
        public record IcebergConfig(
                DisplayPriorityRule displayPriorityRule
        ) {
            /// Display quantity priority rule for iceberg orders.
            public enum DisplayPriorityRule {
                /// Same priority as hidden quantity.
                SAME_PRIORITY,
                /// Display quantity gets higher priority.
                DISPLAY_FIRST
            }
        }

        /// Peg order configuration (Feature 025).
        ///
        /// @param enabled whether peg orders are globally enabled
        /// @param enabledTypes enabled peg type names (BID_PEG, ASK_PEG, MID_PEG, MARKET_PEG)
        /// @param offsetMode offset restriction policy
        /// @param unavailableReferenceAction action when reference price is unavailable
        /// @param nonContinuousPhaseAction action during non-continuous trading phases
        /// @param repriceCascadeDepthLimit maximum reprice cascade depth; must be in [1, 64]
        /// @param defaultTickSize market-wide default tick size in fixed-point units (10_000 = 1.0000);
        ///        per-instrument tickSize overrides this; 0 means use engine default of 1
        public record Peg(
                boolean enabled,
                @Nullable List<String> enabledTypes,
                @Nullable OffsetMode offsetMode,
                @Nullable UnavailableReferenceAction unavailableReferenceAction,
                @Nullable NonContinuousPhaseAction nonContinuousPhaseAction,
                int repriceCascadeDepthLimit,
                long defaultTickSize
        ) {
            /// Offset restriction policy for peg orders.
            public enum OffsetMode {
                /// No offset permitted.
                NO_OFFSET,
                /// Only positive (buy-improving) offsets.
                POSITIVE_ONLY,
                /// Any signed offset.
                ANY_OFFSET
            }

            /// Action when the reference price is unavailable.
            public enum UnavailableReferenceAction {
                /// Accept the order and hold it dormant.
                ACCEPT_AND_HOLD,
                /// Reject the order.
                REJECT
            }

            /// Action during non-continuous trading phases.
            public enum NonContinuousPhaseAction {
                /// Hold existing peg orders dormant.
                HOLD_DORMANT,
                /// Reject new peg orders.
                REJECT
            }
        }

        /// Auction settings (Feature 035). Drives the venue-wide auction
        /// entry policy (`STRICT` or `STAGED`), the new-order/cancel freeze
        /// windows, and the per-instrument pending-queue capacity.
        ///
        /// @param entryPolicy           Auction entry policy
        ///                              (`STRICT` or `STAGED`); defaults to
        ///                              `STRICT` when null
        /// @param newOrderFreezeMillis  New-order freeze window in
        ///                              milliseconds before the uncross
        ///                              deadline (`0` disables the gate);
        ///                              must be `>= 0`
        /// @param cancelFreezeMillis    Cancel freeze window in
        ///                              milliseconds before the uncross
        ///                              deadline (`0` disables the gate);
        ///                              must be `>= 0`
        /// @param pendingQueueCapacity  Per-instrument pending-queue
        ///                              capacity used by `STAGED` entry
        ///                              policy; defaults to `4096` when
        ///                              `<= 0`
        public record Auction(
                @Nullable EntryPolicy entryPolicy,
                long newOrderFreezeMillis,
                long cancelFreezeMillis,
                int pendingQueueCapacity
        ) {
            /// Canonical constructor — `@ConstructorBinding` is required
            /// because the record declares an additional convenience
            /// constructor below; without it Spring's record binding
            /// silently produces null under mixed CLI+YAML sources. See
            /// `feedback_record_constructor_binding.md`.
            @ConstructorBinding
            public Auction {
                if (entryPolicy == null) {
                    entryPolicy = EntryPolicy.STRICT;
                }
                if (newOrderFreezeMillis < 0) {
                    throw new IllegalArgumentException(
                            "market.matching.auction.new-order-freeze-millis must be >= 0, got "
                                    + newOrderFreezeMillis);
                }
                if (cancelFreezeMillis < 0) {
                    throw new IllegalArgumentException(
                            "market.matching.auction.cancel-freeze-millis must be >= 0, got "
                                    + cancelFreezeMillis);
                }
                if (pendingQueueCapacity <= 0) {
                    pendingQueueCapacity = 4096;
                }
            }

            /// Convenience constructor returning the default
            /// (`STRICT`, both freezes disabled, queue capacity 4096).
            /// Used by tests and unconfigured deployments.
            public Auction() {
                this(EntryPolicy.STRICT, 0L, 0L, 4096);
            }

            /// Returns the resolved entry policy, never null. The
            /// canonical constructor coerces null to STRICT but
            /// jspecify's `@Nullable` accessor forces an explicit
            /// non-null read here.
            public EntryPolicy resolvedEntryPolicy() {
                return entryPolicy != null ? entryPolicy : EntryPolicy.STRICT;
            }
        }
    }

    /// Order entry port configuration.
    ///
    /// @param port TCP port for order entry
    public record OrderEntry(int port) {}

    /// Market data broadcast configuration.
    ///
    /// @param port TCP port for market data
    /// @param depth book depth levels
    /// @param ioThreads number of IO threads
    /// @param poolSize buffer pool size
    /// @param queueCapacity outbound queue capacity
    /// @param fields enabled field groups
    /// @param rfqFillQueueCapacity RFQ fill queue capacity
    /// @param sink market data sink settings
    /// @param incremental incremental market-data (Feature 026) settings; null = disabled
    /// @param maxSubscriptionsPerSession optional cap on concurrent active
    ///   subscriptions per FIX session (Feature 006 Rule D-20, Feature 026
    ///   Rule IMD-11); `null` means unlimited
    /// @param maxSymbolsPerRequest optional cap on `NoRelatedSym` entries
    ///   per `MarketDataRequest (35=V)` (Feature 006 Rule D-20, AC-MD-51);
    ///   `null` means unlimited
    /// @param relayChannel relay-channel transport settings (Feature 026
    ///   Phase E); null disables multi-process relay fan-out
    public record MarketData(
            int port,
            int depth,
            int ioThreads,
            int poolSize,
            int queueCapacity,
            List<FieldGroup> fields,
            int rfqFillQueueCapacity,
            @Nullable SinkConfig sink,
            @Nullable Incremental incremental,
            @Nullable Integer maxSubscriptionsPerSession,
            @Nullable Integer maxSymbolsPerRequest,
            @Nullable RelayChannel relayChannel
    ) {
        /// Canonical constructor — Spring Boot's `@ConstructorBinding` is
        /// required because the record declares additional convenience
        /// constructors. Without this annotation Spring's record binding is
        /// ambiguous and silently produces a `null` `MarketData` value when
        /// multiple constructors are present.
        @ConstructorBinding
        public MarketData {
        }

        /// Legacy convenience constructor (Feature 006, pre-026) — defaults
        /// `incremental` to null (feature disabled), both caps to null
        /// (unlimited), and `relayChannel` to null (relay disabled).
        public MarketData(final int portArg, final int depthArg, final int ioThreadsArg, final int poolSizeArg,
                          final int queueCapacityArg,
                          final List<FieldGroup> fieldsArg,
                          final int rfqFillQueueCapacityArg,
                          final @Nullable SinkConfig sinkArg) {
            this(portArg, depthArg, ioThreadsArg, poolSizeArg, queueCapacityArg, fieldsArg,
                 rfqFillQueueCapacityArg, sinkArg, null, null, null, null);
        }

        /// Convenience constructor that accepts incremental config but defaults
        /// both caps and relay channel to null.
        public MarketData(final int portArg, final int depthArg, final int ioThreadsArg, final int poolSizeArg,
                          final int queueCapacityArg,
                          final List<FieldGroup> fieldsArg,
                          final int rfqFillQueueCapacityArg,
                          final @Nullable SinkConfig sinkArg,
                          final @Nullable Incremental incrementalArg) {
            this(portArg, depthArg, ioThreadsArg, poolSizeArg, queueCapacityArg, fieldsArg,
                 rfqFillQueueCapacityArg, sinkArg, incrementalArg, null, null, null);
        }

        /// Convenience constructor (incremental + per-session subscription cap)
        /// that defaults `maxSymbolsPerRequest` and `relayChannel` to null.
        public MarketData(final int portArg, final int depthArg, final int ioThreadsArg, final int poolSizeArg,
                          final int queueCapacityArg,
                          final List<FieldGroup> fieldsArg,
                          final int rfqFillQueueCapacityArg,
                          final @Nullable SinkConfig sinkArg,
                          final @Nullable Incremental incrementalArg,
                          final @Nullable Integer maxSubscriptionsPerSessionArg) {
            this(portArg, depthArg, ioThreadsArg, poolSizeArg, queueCapacityArg, fieldsArg,
                 rfqFillQueueCapacityArg, sinkArg, incrementalArg,
                 maxSubscriptionsPerSessionArg, null, null);
        }

        /// Convenience constructor (incremental + both caps) that defaults
        /// `relayChannel` to null.
        public MarketData(final int portArg, final int depthArg, final int ioThreadsArg, final int poolSizeArg,
                          final int queueCapacityArg,
                          final List<FieldGroup> fieldsArg,
                          final int rfqFillQueueCapacityArg,
                          final @Nullable SinkConfig sinkArg,
                          final @Nullable Incremental incrementalArg,
                          final @Nullable Integer maxSubscriptionsPerSessionArg,
                          final @Nullable Integer maxSymbolsPerRequestArg) {
            this(portArg, depthArg, ioThreadsArg, poolSizeArg, queueCapacityArg, fieldsArg,
                 rfqFillQueueCapacityArg, sinkArg, incrementalArg,
                 maxSubscriptionsPerSessionArg, maxSymbolsPerRequestArg, null);
        }

        /// Market data sink configuration.
        ///
        /// @param enabled whether sink is enabled
        /// @param type sink type identifier
        /// @param batchSize flush batch size
        /// @param flushIntervalMs flush interval in milliseconds
        /// @param queueCapacity sink queue capacity
        public record SinkConfig(
                boolean enabled,
                String type,
                int batchSize,
                int flushIntervalMs,
                int queueCapacity
        ) {}

        /// Incremental market-data feed (Feature 026) settings.
        ///
        /// @param enabled whether the incremental feed is active
        /// @param maxDeltaEntries maximum per-level entries per `BookDelta`
        /// @param deltaBufferSize pre-allocated per-buffer size (0 = compute from `maxDeltaEntries`)
        /// @param relayDeltaQueueCapacity relay channel delta queue capacity (per relay process)
        public record Incremental(
                boolean enabled,
                int maxDeltaEntries,
                int deltaBufferSize,
                int relayDeltaQueueCapacity
        ) {
            /// Returns a disabled configuration with recommended defaults.
            ///
            /// @return a disabled `Incremental` config
            public static Incremental disabled() {
                return new Incremental(false, 32, 0, 64);
            }
        }

        /// Relay-channel transport settings (Feature 026 Phase E). Selects the
        /// physical `RelayChannel` implementation between the primary and
        /// relay market-data processes and supplies implementation-specific
        /// parameters. `NONE` disables multi-process relay fan-out; the
        /// primary process publishes nothing on a relay channel and no relay
        /// process is expected. `CHRONICLE` uses `SingleChronicleQueue` for
        /// co-located primary/relay (Topology B). `AERON` uses Aeron MDC over
        /// the same `MediaDriver` as the matching→market-data BookChanged
        /// stream (Topology C).
        ///
        /// @param mode channel implementation selector
        /// @param chronicle Chronicle-Queue specific settings (required when `mode=CHRONICLE`)
        /// @param aeron Aeron MDC specific settings (required when `mode=AERON`)
        public record RelayChannel(
                Mode mode,
                @Nullable Chronicle chronicle,
                @Nullable Aeron aeron
        ) {
            /// `RelayChannel` implementation selector.
            public enum Mode {
                /// No relay channel — primary publishes nothing; no relay process.
                NONE,
                /// Chronicle Queue single-file writer/tailer (Topology B).
                CHRONICLE,
                /// Aeron MDC publication/subscription (Topology C).
                AERON
            }

            /// Returns a disabled relay-channel configuration.
            ///
            /// @return a `NONE`-mode config with empty sub-records
            public static RelayChannel disabled() {
                return new RelayChannel(Mode.NONE, null, null);
            }

            /// Chronicle-Queue specific settings.
            ///
            /// @param path filesystem path to the queue directory — created if
            ///     absent; shared between the primary writer and all relay
            ///     tailers
            /// @param rollCycle roll cycle name (e.g. `DAILY`, `HOURLY`,
            ///     `MINUTELY`); must match one of
            ///     `net.openhft.chronicle.queue.rollcycles.LegacyRollCycles`
            /// @param sourceId source identifier baked into the queue for
            ///     multi-writer detection; typical values are small positive
            ///     ints
            public record Chronicle(
                    String path,
                    String rollCycle,
                    int sourceId
            ) {}

            /// Aeron MDC specific settings.
            ///
            /// @param channel Aeron channel URI (e.g.
            ///     `aeron:udp?endpoint=primary-host:40456|control=primary-host:40457|control-mode=dynamic`
            ///     for MDC, or `aeron:ipc` for co-located)
            /// @param streamId Aeron stream identifier — distinct from the
            ///     BookChanged stream ID on the same MediaDriver
            /// @param mediaDriverDir optional path to the Aeron media driver
            ///     directory; when `null` the Aeron default directory is used.
            ///     Set in test harnesses that launch an embedded
            ///     `MediaDriver` and pass the directory via CLI arg.
            /// @param driverTimeoutMs Aeron client driver-liveness timeout in
            ///     milliseconds; {@code 0} uses the Aeron default (10 000 ms).
            ///     Increase in test harnesses where context initialization
            ///     takes longer than the default timeout.
            /// @param archive optional Aeron Archive settings; when present the
            ///     primary records its publication and relay late-joiners replay
            ///     missed frames before subscribing to the live stream.
            public record Aeron(
                    String channel,
                    int streamId,
                    @Nullable String mediaDriverDir,
                    long driverTimeoutMs,
                    @Nullable ArchiveSettings archive
            ) {}

            /// Aeron Archive connection settings used by both the primary
            /// (to start recording) and the relay (to replay missed frames).
            ///
            /// @param controlChannel archive control-request channel URI
            ///     (e.g. `aeron:ipc` for co-located, UDP for multi-process)
            /// @param controlStreamId archive control-request stream identifier
            /// @param replayChannel channel URI the archive sends replayed
            ///     frames to; must be reachable from the relay process
            /// @param replayStreamId stream identifier for replayed frames
            public record ArchiveSettings(
                    String controlChannel,
                    int controlStreamId,
                    String replayChannel,
                    int replayStreamId
            ) {}
        }

    }

    /// Pre-trade validation configuration.
    ///
    /// @param maxRestingOrders max resting orders per session
    /// @param priceBand price band settings
    /// @param tradingHours trading hours settings
    public record PreTrade(
            int maxRestingOrders,
            @Nullable PriceBand priceBand,
            @Nullable TradingHours tradingHours
    ) {
        /// Price band validation settings.
        ///
        /// @param enabled whether price bands are enabled
        /// @param reference price band reference source
        /// @param widthBps band width in basis points
        public record PriceBand(
                boolean enabled,
                PriceBandReference reference,
                int widthBps
        ) {
            /// Price band reference source.
            public enum PriceBandReference {
                /// Use last trade price.
                LAST_TRADE,
                /// Use best opposite price.
                BEST_OPPOSITE
            }
        }

        /// Trading hours configuration.
        ///
        /// @param open market open time
        /// @param close market close time
        /// @param timezone IANA timezone
        public record TradingHours(
                String open,
                String close,
                String timezone
        ) {}
    }

    /// Transport layer configuration.
    ///
    /// @param type transport type
    /// @param matchingHost matching engine host
    /// @param matchingPort matching engine port
    /// @param marketDataHost market data host
    /// @param marketDataPort market data port
    /// @param inboundQueueCapacity inbound queue capacity
    /// @param outboundQueueCapacity outbound queue capacity
    public record TransportConfig(
            TransportType type,
            @Nullable String matchingHost,
            int matchingPort,
            @Nullable String marketDataHost,
            int marketDataPort,
            int inboundQueueCapacity,
            int outboundQueueCapacity
    ) {
        /// Transport implementation type.
        public enum TransportType {
            /// In-process pass-by-reference.
            IN_PROCESS,
            /// TCP socket transport.
            SOCKET,
            /// High-performance transport (Aeron/DPDK).
            HIGH_PERF
        }
    }

    /// Codec configuration.
    ///
    /// @param type codec type
    public record CodecConfig(
            CodecType type
    ) {
        /// Codec implementation type.
        public enum CodecType {
            /// Simple Binary Encoding.
            SBE,
            /// Human-readable text codec.
            TEXT
        }
    }

    /// Metrics export configuration.
    ///
    /// @param enabled whether metrics are enabled
    /// @param reportingIntervalSeconds reporting interval
    /// @param latencySampleRate latency sampling rate
    /// @param export export settings
    public record Metrics(
            boolean enabled,
            int reportingIntervalSeconds,
            int latencySampleRate,
            MetricsExport export
    ) {
        /// Metrics export target configuration.
        ///
        /// @param types export target types (e.g. prometheus, jmx)
        public record MetricsExport(
                List<String> types
        ) {}
    }

    /// Persistence layer configuration.
    ///
    /// @param enabled whether persistence is enabled
    /// @param snapshotIntervalSeconds snapshot interval
    /// @param commandLogPath path to command log
    /// @param eventLogPath path to event log
    /// @param snapshotPath path to snapshots
    public record Persistence(
            boolean enabled,
            int snapshotIntervalSeconds,
            @Nullable String commandLogPath,
            @Nullable String eventLogPath,
            @Nullable String snapshotPath
    ) {}

    /// TLS configuration.
    ///
    /// @param keystorePath path to keystore
    /// @param keystorePassword keystore password
    /// @param truststorePath path to truststore
    /// @param truststorePassword truststore password
    /// @param requireClientCert whether mTLS is required
    /// @param minProtocol minimum TLS protocol version
    public record Tls(
            String keystorePath,
            String keystorePassword,
            String truststorePath,
            String truststorePassword,
            boolean requireClientCert,
            String minProtocol
    ) {}

    /// FIX session policy configuration.
    ///
    /// @param heartbeatPolicy heartbeat negotiation policy
    /// @param seqNumResetPolicy sequence number reset policy
    /// @param doubleLogonPolicy duplicate logon policy
    /// @param minHeartbeatInterval minimum heartbeat interval
    /// @param maxAuthFailures max auth failures before lockout
    /// @param authFailureWindowSeconds auth failure window
    /// @param authLockoutSeconds lockout duration
    /// @param acceptorCompId default acceptor CompID
    /// @param list infrastructure session list
    /// @param gtcCarryOver Feature 029 / ADR-019. When `true` (default),
    ///        GTC orders survive the EOD `CANCEL_ALL_DAY` boundary and
    ///        are re-validated at next-day PRE_OPEN. When `false`, GTC
    ///        is treated equivalently to DAY and cancelled at EOD cut.
    ///        The `true` default matches FIX 4.4 GTC semantics and
    ///        industry convention (NYSE/Nasdaq/LSE). Pre-existing F-029
    ///        tests authored against the prior `false` default need an
    ///        explicit `gtc-carry-over: false` profile override.
    public record Sessions(
            HeartbeatPolicy heartbeatPolicy,
            SeqNumResetPolicy seqNumResetPolicy,
            DoubleLogonPolicy doubleLogonPolicy,
            int minHeartbeatInterval,
            int maxAuthFailures,
            int authFailureWindowSeconds,
            int authLockoutSeconds,
            String acceptorCompId,
            List<SessionConfig> list,
            @Nullable Boolean gtcCarryOver
    ) {
        /// Canonical constructor — `@ConstructorBinding` is required
        /// because the record declares an additional convenience
        /// constructor below; without it Spring's record binding
        /// silently produces null under mixed CLI+YAML sources. See
        /// `feedback_record_constructor_binding.md`.
        @ConstructorBinding
        public Sessions { }

        /// Pre-Feature-035 convenience constructor that defaults
        /// `gtcCarryOver` to null (interpreted as the new default
        /// `true` per [#gtcCarryOverOrDefault()]). Preserves
        /// source compatibility with existing call sites.
        public Sessions(final HeartbeatPolicy heartbeatPolicyArg,
                        final SeqNumResetPolicy seqNumResetPolicyArg,
                        final DoubleLogonPolicy doubleLogonPolicyArg,
                        final int minHeartbeatIntervalArg,
                        final int maxAuthFailuresArg,
                        final int authFailureWindowSecondsArg,
                        final int authLockoutSecondsArg,
                        final String acceptorCompIdArg,
                        final List<SessionConfig> listArg) {
            this(heartbeatPolicyArg, seqNumResetPolicyArg, doubleLogonPolicyArg,
                    minHeartbeatIntervalArg, maxAuthFailuresArg,
                    authFailureWindowSecondsArg, authLockoutSecondsArg,
                    acceptorCompIdArg, listArg, null);
        }

        /// Returns the resolved `gtcCarryOver` flag, defaulting to
        /// `true` when null (ADR-019).
        ///
        /// @return resolved gtc-carry-over policy
        public boolean gtcCarryOverOrDefault() {
            return gtcCarryOver == null ? true : gtcCarryOver;
        }

        /// Heartbeat interval negotiation policy.
        public enum HeartbeatPolicy {
            /// Server value wins.
            SERVER_WINS,
            /// Client value wins.
            CLIENT_WINS
        }

        /// Sequence number reset policy at logon.
        public enum SeqNumResetPolicy {
            /// Continue from last known.
            CONTINUE,
            /// Reset on every logon.
            RESET_ON_LOGON,
            /// Honor the ResetSeqNumFlag in Logon.
            HONOR_RESET_FLAG
        }

        /// Policy for duplicate logon from the same CompID.
        public enum DoubleLogonPolicy {
            /// Force logout the existing session.
            FORCE_LOGOUT_OLD,
            /// Reject the new logon.
            REJECT_NEW
        }
    }

    /// Session configuration for a single FIX session (used in both firm-nested
    /// and infrastructure session lists).
    ///
    /// @param senderCompId acceptor CompID (sender side)
    /// @param targetCompId initiator CompID (target side)
    /// @param heartbeatInterval heartbeat interval in seconds
    /// @param cancelOnDisconnect whether to cancel orders on disconnect
    /// @param allowedInstruments comma-separated allowed instrument IDs
    /// @param sessionType session type (ORDER_ENTRY, MARKET_DATA, DROP_COPY)
    public record SessionConfig(
            @Nullable String senderCompId,
            String targetCompId,
            int heartbeatInterval,
            boolean cancelOnDisconnect,
            @Nullable String allowedInstruments,
            @Nullable String sessionType
    ) {}

    /// Firm definition with nested session list. Sessions inherit the firm's
    /// identity; drop-copy and order-entry sessions under the same firm share
    /// a firmId for TCR fan-out and risk aggregation.
    ///
    /// `id` is optional -- when absent, the loader assigns a monotonic
    /// integer starting from 1. When present (e.g. from JDBC), the explicit
    /// value is used.
    ///
    /// @param name firm display name
    /// @param id optional explicit firm ID
    /// @param smpEnabled whether self-match prevention is enabled
    /// @param sessions FIX sessions belonging to this firm
    public record Firm(
            String name,
            Integer id,
            boolean smpEnabled,
            List<SessionConfig> sessions
    ) {}

    /// Session store configuration.
    ///
    /// @param storeType store implementation type
    /// @param storePath file store directory path
    /// @param logPath FIX message log directory path
    /// @param referencePrice reference price store settings
    public record SessionStore(
            StoreType storeType,
            @Nullable String storePath,
            @Nullable String logPath,
            @Nullable ReferencePrice referencePrice,
            @Nullable ExecInst execInst,
            @Nullable MassCancel massCancel,
            @Nullable RejectCodes rejectCodes
    ) {
        /// Canonical constructor — Spring Boot's `@ConstructorBinding`
        /// is required because this record exposes a convenience
        /// constructor below; without it the binder silently produces
        /// `null` under mixed CLI+YAML sources.
        @ConstructorBinding
        public SessionStore { }

        /// Convenience constructor without the T-0043 `execInst` and
        /// T-0041 `massCancel` blocks — preserves call sites that
        /// predate those fields. Defaults both to `null`, which
        /// `FIXTranslator` and `SessionHandler` interpret as
        /// `REJECT_ON_CHANGE` and `DISPATCHED` respectively.
        public SessionStore(
                final StoreType storeTypeArg,
                final @Nullable String storePathArg,
                final @Nullable String logPathArg,
                final @Nullable ReferencePrice referencePriceArg) {
            this(storeTypeArg, storePathArg, logPathArg, referencePriceArg, null, null, null);
        }

        /// Convenience constructor without the T-0041 `massCancel`
        /// block — preserves call sites that predate the field but
        /// already supplied the T-0043 `execInst` block.
        public SessionStore(
                final StoreType storeTypeArg,
                final @Nullable String storePathArg,
                final @Nullable String logPathArg,
                final @Nullable ReferencePrice referencePriceArg,
                final @Nullable ExecInst execInstArg) {
            this(storeTypeArg, storePathArg, logPathArg, referencePriceArg, execInstArg, null, null);
        }

        /// Convenience constructor without the T-0054 `rejectCodes`
        /// block. Preserves call sites that predate the field. When
        /// null, the platform defaults to the FIX-spec preset.
        public SessionStore(
                final StoreType storeTypeArg,
                final @Nullable String storePathArg,
                final @Nullable String logPathArg,
                final @Nullable ReferencePrice referencePriceArg,
                final @Nullable ExecInst execInstArg,
                final @Nullable MassCancel massCancelArg) {
            this(storeTypeArg, storePathArg, logPathArg, referencePriceArg, execInstArg, massCancelArg, null);
        }

        /// Session store implementation type.
        public enum StoreType {
            /// File-based store.
            FILE,
            /// In-memory store.
            MEMORY
        }

        /// `ExecInst` (FIX tag 18) policy block under
        /// `market.session.exec-inst`. T-0043 introduces
        /// `cancel-replace-policy`; further keys may follow as more
        /// ExecInst-related behaviour becomes configurable.
        ///
        /// @param cancelReplacePolicy policy for ExecInst on 35=G
        public record ExecInst(
                @Nullable
                ExecInstCancelReplacePolicy cancelReplacePolicy
        ) {
            @ConstructorBinding
            public ExecInst { }
        }

        /// `OrderMassCancelRequest (35=q)` response policy block under
        /// `market.session.mass-cancel`. T-0041 introduces
        /// `total-affected-semantics` (controls the semantics of tag
        /// 533 on the 35=r summary) and `confirmation-timeout-seconds`
        /// (only consulted when semantics = `CONFIRMED`).
        ///
        /// @param totalAffectedSemantics  one of `DISPATCHED` (default,
        ///                                matches T-0029 behaviour),
        ///                                `REQUESTED`, or `CONFIRMED`
        /// @param confirmationTimeoutSeconds  upper bound on how long
        ///                                the deferred 35=r summary
        ///                                will wait for per-order ER=4
        ///                                confirmations under
        ///                                `CONFIRMED` semantics; on
        ///                                expiry, the partial count is
        ///                                emitted with `Text(58)`
        ///                                noting incompleteness.
        ///                                Defaults to 5 when null.
        public record MassCancel(
                @Nullable MassCancelTotalAffectedSemantics totalAffectedSemantics,
                @Nullable Integer confirmationTimeoutSeconds
        ) {
            @ConstructorBinding
            public MassCancel { }

            /// Convenience constructor without the confirmation
            /// timeout — the caller relies on the default (5s).
            public MassCancel(final @Nullable MassCancelTotalAffectedSemantics totalAffectedSemanticsArg) {
                this(totalAffectedSemanticsArg, null);
            }
        }

        /// Reference price store configuration.
        ///
        /// @param storeType store implementation type
        /// @param filePath file path for FILE store type
        public record ReferencePrice(
                ReferencePriceStoreType storeType,
                @Nullable String filePath
        ) {
            /// Reference price store implementation type.
            public enum ReferencePriceStoreType {
                /// No reference price store.
                NONE,
                /// File-based store.
                FILE,
                /// JDBC-backed store.
                JDBC
            }
        }

        /// Per-venue `OrdRejReason` mapping under
        /// `market.session.reject-codes` (T-0054 / ADR 021). The
        /// `preset` selects a named bundle (`fix-spec` default,
        /// `nyse-style`, `nasdaq-style`, `cme-style`); `overrides`
        /// applies per-cause integer overrides on top of the preset.
        ///
        /// @param preset    named preset bundle; defaults to
        ///                  `fix-spec` when null
        /// @param overrides per-cause overrides keyed by `RejectCause`
        ///                  enum name; null permitted (= no overrides)
        public record RejectCodes(
                @Nullable RejectCodePreset preset,
                @Nullable Map<RejectCause, Integer> overrides
        ) {
            @ConstructorBinding
            public RejectCodes { }
        }
    }

    /// RFQ engine configuration.
    ///
    /// @param enabled whether RFQ is enabled
    /// @param maxConcurrentRfqs max concurrent RFQ sessions
    /// @param maxDealers max dealers per RFQ
    /// @param quoteWindow quote window settings
    /// @param quoteType quote type settings
    /// @param quoteSelection quote selection strategy settings
    /// @param anonymization anonymization strategy settings
    /// @param executionMode execution mode
    /// @param selectionTimeoutSeconds selection timeout
    /// @param doneAwayNotification whether to notify done-away dealers
    public record Rfq(
            boolean enabled,
            int maxConcurrentRfqs,
            int maxDealers,
            @Nullable QuoteWindow quoteWindow,
            @Nullable QuoteType quoteType,
            @Nullable QuoteSelection quoteSelection,
            @Nullable Anonymization anonymization,
            @Nullable ExecutionMode executionMode,
            int selectionTimeoutSeconds,
            boolean doneAwayNotification
    ) {
        /// RFQ execution mode.
        public enum ExecutionMode {
            /// Requester explicitly selects a quote.
            EXPLICIT,
            /// Auto-execute best quote.
            AUTO_BEST
        }

        /// Quote collection window settings.
        ///
        /// @param defaultType default window type
        /// @param timerSeconds timer duration in seconds
        /// @param minDealers minimum dealers before close
        public record QuoteWindow(
                WindowType defaultType,
                int timerSeconds,
                int minDealers
        ) {
            /// Quote window close strategy.
            public enum WindowType {
                /// Fixed timer.
                TIMER,
                /// Close when min dealers reached.
                MIN_DEALER,
                /// Requester controls close.
                REQUESTER_CLOSE,
                /// Close on first response.
                FIRST_RESPONSE
            }
        }

        /// Quote type settings.
        ///
        /// @param defaultValue default quote type
        public record QuoteType(
                QuoteTypeDefault defaultValue
        ) {
            /// Default quote type.
            public enum QuoteTypeDefault {
                /// Indicative (non-binding) quotes.
                INDICATIVE,
                /// Tradeable (firm) quotes.
                TRADEABLE
            }
        }

        /// Quote selection strategy settings.
        ///
        /// @param strategy selection strategy
        public record QuoteSelection(
                SelectionStrategy strategy
        ) {
            /// Quote selection strategy.
            public enum SelectionStrategy {
                /// Select by best price.
                BEST_PRICE,
                /// Select by best price and size.
                BEST_PRICE_AND_SIZE,
                /// Weighted scoring.
                WEIGHTED
            }
        }

        /// Anonymization strategy settings.
        ///
        /// @param strategy anonymization strategy
        public record Anonymization(
                AnonymizationStrategy strategy
        ) {
            /// Counterparty anonymization strategy.
            public enum AnonymizationStrategy {
                /// Full disclosure of counterparties.
                FULL_DISCLOSURE,
                /// Fully anonymous.
                ANONYMOUS,
                /// Disclosed after trade.
                POST_TRADE
            }
        }
    }

    /// Lease manager configuration.
    ///
    /// @param type lease implementation type
    /// @param ttlSeconds lease TTL in seconds
    /// @param heartbeatIntervalSeconds heartbeat interval
    /// @param etcd etcd connection settings
    public record Lease(
            LeaseType type,
            int ttlSeconds,
            int heartbeatIntervalSeconds,
            @Nullable EtcdConfig etcd
    ) {
        /// Lease implementation type.
        public enum LeaseType {
            /// In-memory lease (single process).
            IN_MEMORY,
            /// Etcd-backed distributed lease.
            ETCD
        }

        /// Etcd connection configuration.
        ///
        /// @param endpoints etcd endpoint URLs
        public record EtcdConfig(
                List<String> endpoints
        ) {}
    }

    /// Sequencer connection configuration.
    ///
    /// @param connectTimeoutMs connection timeout
    /// @param backoffInitialMs initial backoff delay
    /// @param backoffMaxMs maximum backoff delay
    /// @param startupMaxWaitSeconds max startup wait
    /// @param drainTimeoutMs drain timeout
    public record Sequencer(
            int connectTimeoutMs,
            int backoffInitialMs,
            int backoffMaxMs,
            int startupMaxWaitSeconds,
            int drainTimeoutMs
    ) {}

    /// Admin interface configuration.
    ///
    /// @param enabled whether admin is enabled
    /// @param fix FIX admin session settings
    /// @param rest REST admin settings
    /// @param transport admin transport settings
    /// @param commandRateLimit max admin commands per second
    /// @param broadcast admin broadcast log config (Feature 031 Phase 2;
    ///                  null disables cross-process propagation)
    public record Admin(
            boolean enabled,
            AdminFix fix,
            AdminRest rest,
            AdminTransportConfig transport,
            int commandRateLimit,
            @Nullable AdminBroadcast broadcast
    ) {
        /// Canonical constructor — Spring Boot's `@ConstructorBinding` is
        /// required because the record declares an additional convenience
        /// constructor. Without this annotation Spring's record binding is
        /// ambiguous and silently produces a `null` `Admin` value.
        @ConstructorBinding
        public Admin {
        }

        /// Legacy five-arg constructor — broadcast defaults to null
        /// (disabled), matching pre-Phase-2 behavior.
        public Admin(final boolean enabledArg, final AdminFix fixArg, final AdminRest restArg,
                     final AdminTransportConfig transportArg, final int commandRateLimitArg) {
            this(enabledArg, fixArg, restArg, transportArg, commandRateLimitArg, null);
        }

        /// Admin broadcast log settings. Drives cross-process propagation
        /// of typed config mutations in Topology B/C. Each process opens
        /// the queue at `logPath`; the primary writes, every other
        /// process tails.
        ///
        /// @param logPath       Chronicle Queue directory path (required)
        /// @param mode          `PRIMARY` = write-only (primary process);
        ///                      `TAILER` = read-only (relay/standby);
        ///                      `DISABLED` = no wiring
        /// @param parkNanosOnIdle tailer park-between-polls duration
        public record AdminBroadcast(
                String logPath,
                BroadcastMode mode,
                long parkNanosOnIdle
        ) {}

        /// Discriminator for how a process interacts with the admin
        /// broadcast log.
        public enum BroadcastMode {
            /// Writer only — the primary process in Topology B/C.
            PRIMARY,
            /// Reader only — relay/standby processes.
            TAILER,
            /// No wiring — Topology A, or explicitly disabled.
            DISABLED
        }
        /// Admin FIX session settings.
        ///
        /// @param port admin FIX port
        /// @param authorizedCompIds authorized CompIDs
        public record AdminFix(
                int port,
                List<String> authorizedCompIds
        ) {}

        /// Admin REST API settings.
        ///
        /// @param port REST port
        /// @param bindAddress bind address
        /// @param credentialsPath credentials file path
        /// @param maxAuthFailures max auth failures
        /// @param authLockoutSeconds lockout duration
        /// @param apiKey API key for authentication
        /// @param principalName audit name recorded on mutations made via
        ///                      this API key (default `rest-admin` when unset).
        ///                      Feature 031 Phase 2
        /// @param roles         role strings granted to the API-key principal.
        ///                      Entries are compared against
        ///                      `ConfigKey.requiredRole` at mutation time.
        ///                      Use `VENUE_OPERATOR` for a permissive default,
        ///                      or an empty list to refuse every typed config
        ///                      change. Feature 031 Phase 2
        public record AdminRest(
                int port,
                String bindAddress,
                String credentialsPath,
                int maxAuthFailures,
                int authLockoutSeconds,
                String apiKey,
                String principalName,
                List<String> roles
        ) {
            /// Canonical constructor — Spring Boot's `@ConstructorBinding`
            /// is required because the record declares an additional
            /// convenience constructor.
            @ConstructorBinding
            public AdminRest {
            }

            /// Legacy 6-arg constructor — principals/roles default to a
            /// VENUE_OPERATOR service identity for backwards-compat with
            /// pre-Phase-2 deployments that pre-date the role model.
            public AdminRest(final int portArg, final String bindAddressArg,
                             final String credentialsPathArg, final int maxAuthFailuresArg,
                             final int authLockoutSecondsArg, final String apiKeyArg) {
                this(portArg, bindAddressArg, credentialsPathArg, maxAuthFailuresArg,
                        authLockoutSecondsArg, apiKeyArg,
                        "rest-admin",
                        List.of("VENUE_OPERATOR"));
            }
        }

        /// Admin transport settings for inter-process communication.
        ///
        /// @param type transport type
        /// @param timeoutMs request timeout
        /// @param sessionHost session layer host
        /// @param sessionPort session layer port
        /// @param sequencerHost sequencer host
        /// @param sequencerPort sequencer port
        /// @param matchingHost matching engine host
        /// @param matchingPort matching engine port
        /// @param marketDataHost market data host
        /// @param marketDataPort market data port
        /// @param tls TLS settings
        public record AdminTransportConfig(
                String type,
                int timeoutMs,
                String sessionHost,
                int sessionPort,
                String sequencerHost,
                int sequencerPort,
                String matchingHost,
                int matchingPort,
                String marketDataHost,
                int marketDataPort,
                AdminTransportTls tls
        ) {
            /// Admin transport TLS settings.
            ///
            /// @param enabled whether TLS is enabled
            public record AdminTransportTls(
                    boolean enabled
            ) {}
        }
    }

    /// Rate limiting configuration.
    ///
    /// @param enabled whether rate limiting is enabled
    /// @param session per-session rate limit settings
    /// @param firm per-firm rate limit settings
    /// @param weights message type weights
    /// @param warningThresholdPct warning threshold percentage
    /// @param otr order-to-trade ratio settings
    public record RateLimit(
            boolean enabled,
            Session session,
            Firm firm,
            Weights weights,
            Double warningThresholdPct,
            Otr otr
    ) {
        /// Per-session token bucket settings.
        ///
        /// @param capacity bucket capacity
        /// @param refillPerSecond refill rate per second
        public record Session(
                Integer capacity,
                Integer refillPerSecond
        ) {}

        /// Per-firm token bucket settings.
        ///
        /// @param enabled whether firm rate limiting is enabled
        /// @param capacity bucket capacity
        /// @param refillPerSecond refill rate per second
        /// @param allowLazyBuckets allow lazy bucket creation at runtime
        public record Firm(
                boolean enabled,
                Integer capacity,
                Integer refillPerSecond,
                boolean allowLazyBuckets
        ) {}

        /// Message type weight factors for rate limiting.
        ///
        /// @param newOrder new order weight
        /// @param cancel cancel weight
        /// @param cancelReplace cancel-replace weight
        /// @param quoteRequest quote request weight
        /// @param quote quote weight
        /// @param quoteResponse quote response weight
        /// @param quoteCancel quote cancel weight
        public record Weights(
                double newOrder,
                double cancel,
                double cancelReplace,
                double quoteRequest,
                double quote,
                double quoteResponse,
                double quoteCancel
        ) {}

        /// Order-to-trade ratio monitoring settings.
        ///
        /// @param windowSeconds monitoring window
        /// @param maxRatio max allowed ratio
        /// @param action action when ratio exceeded
        public record Otr(
                int windowSeconds,
                Double maxRatio,
                RateLimitChecker.OtrAction action
        ) {}
    }

    /// Pre-trade risk limit configuration.
    ///
    /// @param maxNetLongPosition max net long position
    /// @param maxNetShortPosition max net short position
    /// @param maxGrossPosition max gross position
    /// @param maxDailyQty max daily quantity
    /// @param maxDailyNotional max daily notional
    /// @param maxOpenExposure max open exposure per session
    /// @param maxFirmOpenExposure max open exposure per firm
    /// @param maxOrderNotional max single order notional
    /// @param persist risk state persistence settings
    public record Risk(
            long maxNetLongPosition,
            long maxNetShortPosition,
            long maxGrossPosition,
            long maxDailyQty,
            long maxDailyNotional,
            long maxOpenExposure,
            long maxFirmOpenExposure,
            long maxOrderNotional,
            Persist persist
    ) {
        /// Risk state persistence settings.
        ///
        /// @param enabled whether risk persistence is enabled
        /// @param flushIntervalMs flush interval in milliseconds
        public record Persist(
                boolean enabled,
                int flushIntervalMs
        ) {}
    }

    /// Drop copy broadcast configuration.
    ///
    /// @param enabled whether drop copy is enabled
    /// @param port drop copy FIX port
    /// @param queueSize per-session queue size
    /// @param storePath QFJ FileStore directory path
    public record DropCopy(
            boolean enabled,
            int port,
            int queueSize,
            String storePath
    ) {}

    /// End-of-day configuration.
    ///
    /// @param outputDir settlement output directory
    /// @param adminCutTime admin cut time (HH:mm)
    /// @param timezone IANA timezone
    /// @param continuousSettlementEnabled whether continuous settlement is on
    public record Eod(
            String outputDir,
            String adminCutTime,
            String timezone,
            boolean continuousSettlementEnabled
    ) {}

    /// Daily trading schedule. The scheduler drives instruments through:
    /// PRE_OPEN, OPENING_AUCTION(COLLECTING), OPENING_AUCTION(UNCROSSING),
    /// then auto CONTINUOUS, CLOSING_AUCTION(COLLECTING),
    /// CLOSING_AUCTION(UNCROSSING), auto CLOSED, POST_CLOSE.
    ///
    /// All times are in the configured timezone. Per-instrument overrides
    /// replace individual phase times while keeping the same phase sequence.
    ///
    /// @param timezone IANA timezone for all schedule times
    /// @param preOpen pre-open phase start time
    /// @param openingAuctionCollecting opening auction collecting start time
    /// @param openingAuctionUncrossing opening auction uncrossing start time
    /// @param closingAuctionCollecting closing auction collecting start time
    /// @param closingAuctionUncrossing closing auction uncrossing start time
    /// @param postClose post-close phase start time
    /// @param intradayAuctions intraday auction definitions
    /// @param overrides per-instrument schedule overrides
    public record TradingSchedule(
            String timezone,
            String preOpen,
            String openingAuctionCollecting,
            String openingAuctionUncrossing,
            String closingAuctionCollecting,
            String closingAuctionUncrossing,
            String postClose,
            List<IntradayAuction> intradayAuctions,
            List<ScheduleOverride> overrides
    ) {
        /// Intraday auction definition.
        ///
        /// @param time auction start time
        /// @param collectingDurationSeconds collecting phase duration
        public record IntradayAuction(
                String time,
                int collectingDurationSeconds
        ) {}

        /// Per-instrument schedule override.
        ///
        /// @param instruments instrument IDs to override
        /// @param preOpen overridden pre-open time
        /// @param openingAuctionCollecting overridden opening auction time
        /// @param openingAuctionUncrossing overridden uncrossing time
        /// @param closingAuctionCollecting overridden closing auction time
        /// @param closingAuctionUncrossing overridden closing uncrossing time
        /// @param postClose overridden post-close time
        public record ScheduleOverride(
                List<Integer> instruments,
                String preOpen,
                String openingAuctionCollecting,
                String openingAuctionUncrossing,
                String closingAuctionCollecting,
                String closingAuctionUncrossing,
                String postClose
        ) {}
    }

    /// Per-instrument configuration.
    ///
    /// @param id instrument ID
    /// @param symbol instrument symbol
    /// @param tickSize minimum tick size
    /// @param minPrice minimum price
    /// @param maxPrice maximum price
    /// @param minQty minimum order quantity
    /// @param maxQty maximum order quantity
    /// @param lotSize lot size
    /// @param priceBand per-instrument price band settings
    /// @param minDisplayQty minimum display quantity for iceberg orders
    /// @param shard matching shard assignment
    /// @param tradingMode trading mode (ORDER, RFQ, BOTH)
    /// @param rfq per-instrument RFQ settings
    /// @param groupId Feature 033 instrument-group assignment; null →
    ///        `InstrumentGroup.DEFAULT_GROUP_ID`
    /// @param schedule Feature 035 per-instrument trading schedule;
    ///        null = inherit `Schedule.equityDefaults()`
    public record InstrumentConfig(
            int id,
            String symbol,
            int tickSize,
            @Nullable Long minPrice,
            @Nullable Long maxPrice,
            @Nullable Long minQty,
            @Nullable Long maxQty,
            @Nullable Integer lotSize,
            @Nullable PriceBandInstrument priceBand,
            @Nullable Integer minDisplayQty,
            int shard,
            @Nullable String tradingMode,
            @Nullable RfqInstrumentConfig rfq,
            @Nullable String groupId,
            @Nullable Schedule schedule
    ) {
        /// Canonical constructor — `@ConstructorBinding` is required
        /// because the record declares additional convenience
        /// constructors; without it Spring's record binding silently
        /// produces null under mixed CLI+YAML sources.
        @ConstructorBinding
        public InstrumentConfig { }

        /// Pre-Feature-035 convenience constructor preserving the
        /// 14-arg shape (no `schedule`). Defaults `schedule` to null;
        /// callers should resolve via [#scheduleOrDefault()] which
        /// returns equity-style defaults when absent.
        public InstrumentConfig(final int idArg,
                                final String symbolArg,
                                final int tickSizeArg,
                                final @Nullable Long minPriceArg,
                                final @Nullable Long maxPriceArg,
                                final @Nullable Long minQtyArg,
                                final @Nullable Long maxQtyArg,
                                final @Nullable Integer lotSizeArg,
                                final @Nullable PriceBandInstrument priceBandArg,
                                final @Nullable Integer minDisplayQtyArg,
                                final int shardArg,
                                final @Nullable String tradingModeArg,
                                final @Nullable RfqInstrumentConfig rfqArg,
                                final @Nullable String groupIdArg) {
            this(idArg, symbolArg, tickSizeArg, minPriceArg, maxPriceArg, minQtyArg, maxQtyArg,
                    lotSizeArg, priceBandArg, minDisplayQtyArg, shardArg, tradingModeArg,
                    rfqArg, groupIdArg, null);
        }

        /// Returns the resolved per-instrument schedule, falling back
        /// to [Schedule#equityDefaults()] when not configured.
        public Schedule scheduleOrDefault() {
            return schedule != null ? schedule : Schedule.equityDefaults();
        }

        /// Per-instrument trading schedule (Feature 035 / TD-24).
        /// All times are in the venue zone supplied by
        /// `market.trading-schedule.timezone`. The `intradayAuctionTimes`
        /// list may be empty for instruments without intraday auctions.
        ///
        /// @param openTime               opening continuous-trading start
        /// @param openingUncrossTime     opening-auction uncross moment
        /// @param preCloseTime           pre-close phase start
        /// @param closingUncrossTime     closing-auction uncross moment
        /// @param postCloseEndTime       post-close phase end (CLOSED)
        /// @param intradayAuctionTimes   ordered list of intraday auction times
        public record Schedule(
                LocalTime openTime,
                LocalTime openingUncrossTime,
                LocalTime preCloseTime,
                LocalTime closingUncrossTime,
                LocalTime postCloseEndTime,
                @Nullable List<LocalTime> intradayAuctionTimes
        ) {
            /// Canonical constructor — `@ConstructorBinding` is required
            /// because the record exposes a convenience constructor; per
            /// the project's nested-record fragility note.
            @ConstructorBinding
            public Schedule {
                if (intradayAuctionTimes == null) {
                    intradayAuctionTimes = List.of();
                }
            }

            /// Returns equity-style US-ET defaults: 09:30 open,
            /// 09:30:30 opening-uncross, 15:55 pre-close, 16:00
            /// closing-uncross, 16:30 post-close end, no intraday
            /// auctions.
            public static Schedule equityDefaults() {
                return new Schedule(
                        LocalTime.of(9, 30),
                        LocalTime.of(9, 30, 30),
                        LocalTime.of(15, 55),
                        LocalTime.of(16, 0),
                        LocalTime.of(16, 30),
                        List.of());
            }

            /// Returns the resolved intraday auction list, never null.
            public List<LocalTime> intradayAuctionTimesOrEmpty() {
                return intradayAuctionTimes != null ? intradayAuctionTimes : List.of();
            }
        }
        /// Per-instrument price band settings.
        ///
        /// @param enabled whether price bands are enabled
        /// @param reference price band reference source
        /// @param widthBps band width in basis points
        public record PriceBandInstrument(
                boolean enabled,
                PriceBandReference reference,
                int widthBps
        ) {
            /// Price band reference source.
            public enum PriceBandReference {
                /// Use last trade price.
                LAST_TRADE,
                /// Use best opposite price.
                BEST_OPPOSITE
            }
        }

        /// Per-instrument RFQ configuration.
        ///
        /// @param dealers     CompIDs of dealers eligible for this instrument
        /// @param quoteWindow optional per-instrument RFQ quote-window override
        ///                    (Feature 033 / T-0012). Wins over the group-tier
        ///                    override and the venue default when set.
        public record RfqInstrumentConfig(
                List<String> dealers,
                @Nullable Duration quoteWindow
        ) {

            /// Canonical constructor — must be `@ConstructorBinding` per the
            /// `feedback_record_constructor_binding.md` auto-memory: any
            /// MarketProperties nested record with multiple constructors
            /// silently binds nested fields to null without it.
            @ConstructorBinding
            public RfqInstrumentConfig {}

            /// Legacy constructor preserving the pre-T-0012 single-arg shape
            /// so existing call sites and tests don't break. Defaults
            /// `quoteWindow` to null (no per-instrument override).
            ///
            /// @param dealersArg CompIDs of dealers eligible for this instrument
            public RfqInstrumentConfig(final List<String> dealersArg) {
                this(dealersArg, null);
            }
        }
    }

    /// Quiescence configuration for planned primary handoff (Topology B/C).
    ///
    /// @param minQuietSeconds minimum seconds with zero active orders before a
    ///        planned handoff is allowed; required in Topology B/C
    /// @param matchingRecoveryTimeoutSeconds maximum seconds to wait for matching
    ///        layer recovery to complete (0 = no timeout)
    /// @param sessionRecoveryTimeoutSeconds maximum seconds to wait for session
    ///        layer catch-up to complete (0 = no timeout)
    public record Quiescence(
            int minQuietSeconds,
            int matchingRecoveryTimeoutSeconds,
            int sessionRecoveryTimeoutSeconds
    ) {}

    /// Feature 033 — Instrument Groups configuration block.
    ///
    /// Defines the venue-wide group catalog and the assignment between
    /// instruments and groups. The implicit `DEFAULT` group is
    /// auto-materialized at startup; YAML may declare `DEFAULT` explicitly
    /// (a WARN fires if its values diverge from venue defaults — see
    /// `MarketConfigValidator`).
    ///
    /// @param defaultGroupId       implicit-DEFAULT group id (default `"DEFAULT"`)
    /// @param propagationTimeoutMs wait bound on `CompletableFuture` returned
    ///                             from create/update/delete (default 5000ms)
    /// @param groups               YAML-declared group catalog
    public record InstrumentGroups(
            @Nullable String defaultGroupId,
            @Nullable Long propagationTimeoutMs,
            @Nullable List<GroupConfig> groups
    ) {

        /// Canonical constructor — Spring Boot's `@ConstructorBinding` is
        /// required. Per the auto-memory note `feedback_record_constructor_binding.md`,
        /// any record under `MarketProperties` with multiple constructors
        /// silently binds nested fields to null without it.
        @ConstructorBinding
        public InstrumentGroups {}

        /// Returns the effective default group id with the implicit fallback applied.
        public String defaultGroupIdOrDefault() {
            return defaultGroupId != null ? defaultGroupId : "DEFAULT";
        }

        /// Returns the effective propagation timeout with the implicit fallback applied.
        public long propagationTimeoutMsOrDefault() {
            return propagationTimeoutMs != null ? propagationTimeoutMs : 5000L;
        }

        /// Per-group YAML record — mirrors the closed group-able field set on
        /// `com.soliscode.market.api.InstrumentGroup`. All fields are nullable
        /// at the YAML tier; null means "no override at the group tier" and
        /// `InstrumentEffectiveConfigResolver` resolves through to the venue
        /// default for instruments assigned to this group.
        ///
        /// @param groupId               group identifier (non-blank, alnum + `_` + `-`)
        /// @param name                  operator-readable group name
        /// @param tradingScheduleJson   optional schedule override (opaque JSON)
        /// @param rfqQuoteWindow        optional RFQ quote-window override
        /// @param rfqDealers            optional RFQ dealer allow-list (CompId set)
        /// @param priceBandJson         optional price-band override (opaque JSON)
        /// @param riskLimits            optional risk-limit overrides
        /// @param sessionTypeEligibility optional session-type eligibility filter
        public record GroupConfig(
                String groupId,
                String name,
                @Nullable String tradingScheduleJson,
                @Nullable Duration rfqQuoteWindow,
                @Nullable Set<String> rfqDealers,
                @Nullable String priceBandJson,
                @Nullable RiskLimitsYaml riskLimits,
                @Nullable Set<String> sessionTypeEligibility
        ) {}

        /// YAML view of `com.soliscode.market.api.RiskLimitsConfig`. v1
        /// placeholder shape — F-018 owns the schema.
        ///
        /// @param maxOrderNotional optional cap on a single order's notional value
        /// @param maxDailyNotional optional cap on cumulative daily notional
        /// @param maxOrderRate     optional cap on order rate (orders per second)
        public record RiskLimitsYaml(
                @Nullable Long maxOrderNotional,
                @Nullable Long maxDailyNotional,
                @Nullable Integer maxOrderRate
        ) {}
    }

    /// Feature 034 — Venue feature catalog. Each field is a YAML list of
    /// SCREAMING_SNAKE_CASE enum constant names from the corresponding
    /// `com.soliscode.market.api.features.*Feature` enum. Default per
    /// category is empty (feature off).
    ///
    /// Bound to `market.features.*`. Converted to an immutable
    /// `MarketFeatureSet` by `FeatureCatalogConfiguration`. The
    /// `FeatureSetValidator` runs the dependency-rule table against the
    /// resolved set in `MarketConfigValidator`.
    ///
    /// `@ConstructorBinding` is mandatory per the project's nested-record
    /// landmine — see auto-memory note `feedback_record_constructor_binding.md`
    /// and [framework-patterns.md] for the reasoning.
    ///
    /// @param orderTypes        enabled values from `OrderTypeFeature`
    /// @param timeInForce       enabled values from `TifFeature`
    /// @param sides             enabled values from `SideFeature`
    /// @param pegTypes          enabled values from `PegTypeFeature`
    /// @param execInst          enabled values from `ExecInstFeature`
    /// @param massOperations    enabled values from `MassOpFeature`
    /// @param quoteManagement   enabled values from `QuoteFeature`
    /// @param crossAndMultileg  enabled values from `CrossMultilegFeature`
    /// @param postTrade         enabled values from `PostTradeFeature`
    /// @param marketData        enabled values from `MarketDataFeature`
    /// @param preTrade          enabled values from `PreTradeFeature`
    /// @param sessionLayer      enabled values from `SessionLayerFeature`
    /// @param auxiliaryChannels enabled values from `AuxChannelFeature`
    public record FeaturesConfig(
            @Nullable List<String> orderTypes,
            @Nullable List<String> timeInForce,
            @Nullable List<String> sides,
            @Nullable List<String> pegTypes,
            @Nullable List<String> execInst,
            @Nullable List<String> massOperations,
            @Nullable List<String> quoteManagement,
            @Nullable List<String> crossAndMultileg,
            @Nullable List<String> postTrade,
            @Nullable List<String> marketData,
            @Nullable List<String> preTrade,
            @Nullable List<String> sessionLayer,
            @Nullable List<String> auxiliaryChannels
    ) {

        /// Canonical constructor. `@ConstructorBinding` is required because
        /// the record declares a convenience zero-arg factory below; without
        /// the annotation Spring's record binding silently produces null for
        /// every field. See auto-memory `feedback_record_constructor_binding.md`.
        @ConstructorBinding
        public FeaturesConfig {}

        /// Returns a `FeaturesConfig` whose every category is null (i.e.
        /// the platform's default-disabled state). Useful for tests and as
        /// the fallback when `market.features` is absent from YAML.
        ///
        /// @return an empty (all-null) features config
        public static FeaturesConfig empty() {
            return new FeaturesConfig(
                    null, null, null, null, null,
                    null, null, null, null, null,
                    null, null, null);
        }
    }
}
