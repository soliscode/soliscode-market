/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.IntPredicate;
import java.util.function.ToIntFunction;

import javax.sql.DataSource;

import org.jctools.queues.MpscArrayQueue;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.GroupableField;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.QuotePresentation;
import com.soliscode.market.api.QuoteSelectionStrategy;
import com.soliscode.market.api.QuoteWindowStrategy;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqEventReader;
import com.soliscode.market.api.RfqTradePrintSink;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.marketdata.MdEventPump;
import com.soliscode.market.marketdata.RfqTradePrintChannel;
import com.soliscode.market.refdata.InstrumentEffectiveConfigResolver;
import com.soliscode.market.rfq.DealerRouter;
import com.soliscode.market.rfq.QuoteTypeEnforcer;
import com.soliscode.market.rfq.RfqCommandConsumer;
import com.soliscode.market.rfq.RfqEngine;
import com.soliscode.market.rfq.RfqEventPublisher;
import com.soliscode.market.rfq.RfqLeaseHolder;
import com.soliscode.market.rfq.RfqListSettings;
import com.soliscode.market.rfq.RfqProcessorPool;
import com.soliscode.market.rfq.RfqTimerCommandPublisher;
import com.soliscode.market.rfq.RfqTimerThread;
import com.soliscode.market.rfq.RfqTradeReporter;
import com.soliscode.market.rfq.strategy.BestPriceAndSizeStrategy;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.FirstResponseStrategy;
import com.soliscode.market.rfq.strategy.MinDealerWindowStrategy;
import com.soliscode.market.rfq.strategy.PerInstrumentWindowStrategy;
import com.soliscode.market.rfq.strategy.RequesterControlledStrategy;
import com.soliscode.market.rfq.strategy.TimerWindowStrategy;
import com.soliscode.market.rfq.strategy.WeightedStrategy;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.ArtioRfqResponsePoller;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.DealerListLoader;
import com.soliscode.market.session.DropCopyDispatcher;
import com.soliscode.market.session.FirmConfigLoader;
import com.soliscode.market.session.KillSwitchRegistry;
import com.soliscode.market.session.LastTradePriceCache;
import com.soliscode.market.session.LimitResolver;
import com.soliscode.market.session.MutableRfqCommand;
import com.soliscode.market.session.OeOutboundSender;
import com.soliscode.market.session.OfflineSessions;
import com.soliscode.market.session.PositionFillHandler;
import com.soliscode.market.session.PositionStore;
import com.soliscode.market.session.RejectCodeMapper;
import com.soliscode.market.session.RfqContextLog;
import com.soliscode.market.session.RfqIds;
import com.soliscode.market.session.RfqLogonGate;
import com.soliscode.market.session.RfqPreTradeRisk;
import com.soliscode.market.session.RfqTradeDownstream;
import com.soliscode.market.session.RfqTradesInFlight;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.transport.inprocess.InProcessTransport;

/// Wires the RFQ engine and all supporting beans.
///
/// Active only when `market.rfq.enabled=true`.
@Configuration
@Profile({"rfq-active", "rfq-standby"})
@ConditionalOnProperty(name = "market.rfq.enabled", havingValue = "true")
public class RfqConfiguration {

    /// T-0304: the default of `market.rfq.quote-window.max-timer-seconds` (Feature 011; was 300).
    public static final long DEFAULT_MAX_TIMER_SECONDS = 120L;

    private static final Logger LOG = LoggerFactory.getLogger(RfqConfiguration.class);
    /// T-0342: the setting giving what a QuoteRequest without QuoteType (537) asks for.
    private static final String REQUEST_DEFAULT_KEY = "market.rfq.quote-type.request-default";

    /// Creates RFQ configuration.
    public RfqConfiguration() {}

    /// Creates the RFQ lease holder.
    ///
    /// @param rfqLeaseManager RFQ lease manager
    /// @return RFQ lease holder
    @Bean
    public RfqLeaseHolder rfqLeaseHolder(
            final @Qualifier("rfqLeaseManager") LeaseManager rfqLeaseManager) {
        return new RfqLeaseHolder(rfqLeaseManager);
    }

    /// Creates the quote type enforcer.
    ///
    /// @param rfq RFQ properties
    /// @param requireSpec T-0304 (Feature 011 Rule QT-1): whether a Quote must state its QuoteType
    ///     (537); one that does not is refused ("QuoteType required")
    /// @param requestDefault T-0342 (Feature 011 Rule QT-1): what a QuoteRequest without QuoteType
    ///     (537) asks for: TRADEABLE (the default), and an indicative quote on it is refused, or
    ///     INDICATIVE, and dealers may send indicative quotes as well
    /// @return quote type enforcer
    @Bean
    public QuoteTypeEnforcer quoteTypeEnforcer(final RfqProperties rfq,
            final @Value("${market.rfq.quote-type.require-dealer-specification:false}") boolean requireSpec,
            final @Value("${" + REQUEST_DEFAULT_KEY + ":TRADEABLE}") String requestDefault) {
        // market-rfq's codes (QuoteType, tag 537): 0 indicative, 1 tradeable (T-0280).
        RfqProperties.QuoteType quoteType = rfq.quoteType() != null
                ? rfq.quoteType() : RfqProperties.QuoteType.defaults();
        int defaultQuoteType = switch (quoteType.defaultValue()) {
            case INDICATIVE -> 0;
            case TRADEABLE  -> 1;
        };
        RfqProperties.QuoteType.QuoteTypeDefault asked = requestDefault(requestDefault);
        if (asked == null) {
            throw new IllegalStateException(
                    REQUEST_DEFAULT_KEY + " must be INDICATIVE or TRADEABLE: " + requestDefault);
        }
        return new QuoteTypeEnforcer(requireSpec, defaultQuoteType,
                asked == RfqProperties.QuoteType.QuoteTypeDefault.INDICATIVE ? 0 : 1);
    }

    /// T-0342: the value of `market.rfq.quote-type.request-default`.
    ///
    /// @param value the setting as given
    /// @return the value, or `null` when it is neither INDICATIVE nor TRADEABLE (in any case)
    public static RfqProperties.QuoteType.@Nullable QuoteTypeDefault requestDefault(final String value) {
        for (final RfqProperties.QuoteType.QuoteTypeDefault v : RfqProperties.QuoteType.QuoteTypeDefault.values()) {
            if (v.name().equalsIgnoreCase(value.trim())) {
                return v;
            }
        }
        return null;
    }

    /// Creates the RFQ processor pool.
    ///
    /// @param rfq RFQ properties
    /// @param quoteTypeEnforcer quote type enforcer
    /// @return RFQ processor pool
    @Bean
    public RfqProcessorPool rfqProcessorPool(final RfqProperties rfq, final QuoteTypeEnforcer quoteTypeEnforcer) {
        return new RfqProcessorPool(rfq.maxConcurrentRfqs(), rfq.maxDealers(), quoteTypeEnforcer);
    }

    /// Creates the RFQ command consumer.
    ///
    /// @param rfqTransport RFQ transport
    /// @return RFQ command consumer
    @SuppressWarnings({"unchecked", "rawtypes"})
    @Bean
    public RfqCommandConsumer rfqCommandConsumer(
            final Transport<RfqCommand, RfqEvent> rfqTransport) {
        // In Topology A, drain from the InProcessTransport's internal command queue
        // so commands sent via rfqTransport.send() reach the engine.
        if (rfqTransport instanceof InProcessTransport ipt) {
            return new RfqCommandConsumer(
                    (RfqCommandConsumer.DrainFunction) (handler, limit) ->
                            ipt.drainCommands((Consumer) handler, limit));
        }
        // Fallback: standalone queue (Topology B/C would wire differently)
        return new RfqCommandConsumer(new MpscArrayQueue<>(4096));
    }

    /// ADR 048 (T-0306): RFQ's command log, event journal and context log: next to the event log with
    /// persistence (Topology B/C), an in-memory journal without (Topology A).
    ///
    /// @param persistence the persistence settings
    /// @param capacity the in-memory journal's size (`market.transport.event-journal-capacity`)
    /// @return the stores
    @Bean(destroyMethod = "close")
    RfqStores rfqStores(final PersistenceProperties persistence,
            final @Value("${market.transport.event-journal-capacity:65536}") int capacity) {
        String eventLogPath = persistence.eventLogPath();
        return persistence.enabled() && eventLogPath != null && !eventLogPath.isBlank()
                ? RfqStores.durable(eventLogPath) : RfqStores.inMemory(capacity);
    }

    /// Creates the RFQ event publisher, writing to the RFQ event journal (ADR 048).
    ///
    /// @param rfqStores the RFQ stores
    /// @param rfqLeaseManager RFQ lease manager
    /// @return RFQ event publisher
    @Bean
    public RfqEventPublisher rfqEventPublisher(
            final RfqStores rfqStores,
            final @Qualifier("rfqLeaseManager")
            LeaseManager rfqLeaseManager) {
        return new RfqEventPublisher(rfqStores.journal(), rfqLeaseManager);
    }

    /// Creates the RFQ timer command publisher.
    ///
    /// @param rfqTransport RFQ transport
    /// @return timer command publisher
    @Bean
    public RfqTimerCommandPublisher rfqTimerCommandPublisher(
            final Transport<RfqCommand, RfqEvent> rfqTransport) {
        return new RfqTimerCommandPublisher(rfqTransport);
    }

    /// Creates and populates the dealer list loader.
    ///
    /// @param configSource config-source properties
    /// @param instrumentsProps instrument catalog properties
    /// @param sessionRegistry participant registry
    /// @param firmConfigLoader firm config loader
    /// @param dataSource application data source (optional)
    /// @param dealerIdMap shared CompID → dealer-id map the loader populates
    /// @param effectiveConfigResolver the instrument → group → venue configuration, when wired: then
    ///     the YAML lists are the instruments' own overrides, not loaded here (T-0304)
    /// @return dealer list loader
    @Bean
    @DependsOn("membershipBootstrap")
    public DealerListLoader dealerListLoader(
            final ConfigSourceProperties configSource,
            final InstrumentsProperties instrumentsProps,
            final SessionRegistry sessionRegistry,
            final FirmConfigLoader firmConfigLoader,
            final @Autowired(required = false) DataSource dataSource,
            final ConcurrentHashMap<String, Integer> dealerIdMap,
            final @Autowired(required = false) InstrumentEffectiveConfigResolver effectiveConfigResolver) {
        // firmConfigLoader dependency ensures SessionRegistry is populated before
        // we try to resolve dealer CompIDs to session IDs.
        var loader = new DealerListLoader(sessionRegistry, dealerIdMap);

        boolean useJdbc = configSource.source() == ConfigSourceProperties.Source.JDBC;
        if (useJdbc && dataSource != null) {
            loadDealersFromJdbc(loader, dataSource);
        }

        // Load from YAML instrument configs. T-0304: with the effective-config resolver they are the
        // instruments' own overrides (InstrumentBootstrap), resolved when each RFQ opens instead.
        if (!useJdbc && effectiveConfigResolver == null) {
            addSettingsDealers(loader, instrumentsProps);
        }
        return loader;
    }

    /// The dealer lists of the JDBC source ([#dealerListLoader]).
    ///
    /// @param loader the loader
    /// @param dataSource the venue's database
    static void loadDealersFromJdbc(final DealerListLoader loader, final DataSource dataSource) {
        try (Connection conn = dataSource.getConnection()) {
            loader.loadFromJdbc(conn);
        } catch (final SQLException e) {
            throw new IllegalStateException("Failed to load RFQ dealer lists from JDBC", e);
        }
    }

    /// The dealer lists of the instruments' settings (`market.instruments[*].rfq.dealers`,
    /// [#dealerListLoader]).
    ///
    /// @param loader the loader
    /// @param instrumentsProps the instruments' settings
    static void addSettingsDealers(final DealerListLoader loader, final InstrumentsProperties instrumentsProps) {
        if (instrumentsProps.instruments() == null) {
            return;
        }
        for (final var inst : instrumentsProps.instruments()) {
            if (inst.rfq() != null && inst.rfq().dealers() != null) {
                for (final String dealerCompId : inst.rfq().dealers()) {
                    loader.addDealer(inst.id(), dealerCompId);
                }
            }
        }
    }

    /// T-0311 (RQ-11): the firms' RFQ dealer relationships: `market.firms[*].rfq-dealer-firms`, or on
    /// the JDBC source the `market_firm_rfq_dealer_firms` table.
    ///
    /// @param configSource where the venue's configuration is kept
    /// @param firms the `market.firms` settings
    /// @param dataSource the venue's database, on the JDBC source
    /// @return the relationships
    @Bean
    public RfqDealerRelationships rfqDealerRelationships(final ConfigSourceProperties configSource,
            final ObjectProvider<FirmsProperties> firms, final @Autowired(required = false) DataSource dataSource) {
        if (configSource.source() == ConfigSourceProperties.Source.JDBC && dataSource != null) {
            try (Connection conn = dataSource.getConnection()) {
                return RfqDealerRelationships.fromDatabase(conn);
            } catch (final SQLException e) {
                throw new IllegalStateException("Failed to load the firms' RFQ dealer relationships", e);
            }
        }
        return RfqDealerRelationships.fromSettings(firms.getIfAvailable());
    }

    /// T-0308 (RQ-8, Feature 011 Rule RK): the risk check the RFQ engine makes on both sides of each
    /// trade ([RfqPreTradeRisk]): the order path's limits, stores and kill switch, with a dealer's firm
    /// and session from its dealer id (a requester's firm comes with its QuoteRequest). Every lookup
    /// here is safe on the RFQ engine thread: the dealer-id map and the CompID → session-id index are
    /// concurrent, and `RfqDealerPolicy` is the engine's.
    ///
    /// @param killSwitchRegistry the kill switch
    /// @param membershipService the firms, for suspension
    /// @param limitResolver the limits
    /// @param positionStore the positions
    /// @param dailyVolumeStore the daily volume
    /// @param sessionRegistry the session registry
    /// @param dealerIdMap the shared CompID → dealer-id map
    /// @param dealerPolicy a dealer's firm ([RfqDealerPolicy#firmOf])
    /// @param effectiveConfig each instrument's price basis and multiplier, when wired
    /// @return the risk check
    @Bean
    public RfqPreTradeRisk rfqPreTradeRisk(final KillSwitchRegistry killSwitchRegistry,
            final MembershipService membershipService, final LimitResolver limitResolver,
            final PositionStore positionStore, final DailyVolumeStore dailyVolumeStore,
            final SessionRegistry sessionRegistry, final ConcurrentHashMap<String, Integer> dealerIdMap,
            final RfqDealerPolicy dealerPolicy,
            final ObjectProvider<InstrumentEffectiveConfigResolver> effectiveConfig) {
        RfqPreTradeRisk risk = new RfqPreTradeRisk(killSwitchRegistry, membershipService, limitResolver,
                positionStore, dailyVolumeStore, new RfqTradesInFlight(),
                dealerPolicy::firmOf,
                dealerId -> sessionOfDealer(dealerIdMap, sessionRegistry, dealerId));
        InstrumentEffectiveConfigResolver resolver = effectiveConfig.getIfAvailable();
        if (resolver != null) {
            risk.setNotionalBasisLookup(resolver);
        }
        return risk;
    }

    /// T-0308: a dealer's session ([#rfqPreTradeRisk]): the session of the CompID the dealer-id map
    /// gives it; a dealer the map doesn't name is known by its session id.
    ///
    /// @param dealerIdMap the shared CompID → dealer-id map
    /// @param sessionRegistry the session registry
    /// @param dealerId the dealer id
    /// @return the session id, or `RfqPreTradeRisk.NO_SESSION`
    static int sessionOfDealer(final Map<String, Integer> dealerIdMap, final SessionRegistry sessionRegistry,
            final int dealerId) {
        for (final Map.Entry<String, Integer> e : dealerIdMap.entrySet()) {
            if (e.getValue() == dealerId) {
                return Math.max(RfqPreTradeRisk.NO_SESSION, sessionRegistry.sessionIdForCompId(e.getKey()));
            }
        }
        return dealerId < DealerListLoader.DEALER_ID_BASE ? dealerId : RfqPreTradeRisk.NO_SESSION;
    }

    /// T-0308 (Rule RK-4): `market.rfq.risk.dealer-limit-refusal`, whether a trade refused for the
    /// dealer's limits withdraws its quote.
    static boolean withdrawOnDealerLimit(final String value) {
        return switch (value) {
            case "KEEP_QUOTE" -> false;
            case "WITHDRAW_QUOTE" -> true;
            default -> throw new IllegalStateException("market.rfq.risk.dealer-limit-refusal must be KEEP_QUOTE or "
                    + "WITHDRAW_QUOTE: " + value);
        };
    }

    /// T-0311 (RQ-11): the RFQ engine's dealer policy ([RfqDealerPolicy]).
    ///
    /// @param sessionRegistry the session registry
    /// @param dealerIdMap the shared CompID → dealer-id map
    /// @param relationships the firms' relationships
    /// @param effectiveConfigResolver the instrument → group → venue configuration, when wired
    /// @param rfq the RFQ settings (`max-dealers`, the venue's window type, the venue's disclosure model,
    ///            anonymous minimum and dealer-feedback level)
    /// @param venueMin `market.rfq.dealers-per-request.min`
    /// @param venueMax `market.rfq.dealers-per-request.max`; 0 when left out, meaning `max-dealers`
    /// @return the policy
    @Bean
    public RfqDealerPolicy rfqDealerPolicy(final SessionRegistry sessionRegistry,
            final ConcurrentHashMap<String, Integer> dealerIdMap, final RfqDealerRelationships relationships,
            final @Autowired(required = false) InstrumentEffectiveConfigResolver effectiveConfigResolver,
            final RfqProperties rfq,
            final @Value("${market.rfq.dealers-per-request.min:1}") int venueMin,
            final @Value("${market.rfq.dealers-per-request.max:0}") int venueMax) {
        RfqWindowType windowType = venueWindowType(rfq.quoteWindow());
        RfqProperties.Anonymization anonymization = rfq.anonymization() != null
                ? rfq.anonymization() : RfqProperties.Anonymization.defaults();
        return new RfqDealerPolicy(sessionRegistry, dealerIdMap, relationships, effectiveConfigResolver,
                venueMin, venueMax > 0 ? venueMax : rfq.maxDealers(), windowType, anonymization.strategy(),
                anonymization.minDealers(), Objects.requireNonNull(rfq.dealerFeedback()),
                !Boolean.FALSE.equals(rfq.showSizeToDealers()), rfq.minQuoteSize(),
                Objects.requireNonNull(rfq.quoteLife()));
    }

    /// The venue's quote window type ([#rfqDealerPolicy]): TIMER unless set.
    ///
    /// @param window `market.rfq.quote-window`, or `null`
    /// @return the type
    static RfqWindowType venueWindowType(final RfqProperties.@Nullable QuoteWindow window) {
        return window != null && window.defaultType() != null
                ? RfqWindowType.valueOf(window.defaultType().name()) : RfqWindowType.TIMER;
    }

    /// Creates the dealer router. T-0304 (Features 033, 039): with the effective-config resolver,
    /// each RFQ's dealers are resolved when it opens (instrument, then the database's list, then
    /// group, then by `market.rfq.no-dealer-list` every dealer logged on or none: [RfqDealerLists]);
    /// without it, the lists loaded at start-up.
    ///
    /// @param dealerListLoader dealer list loader
    /// @param effectiveConfigResolver the instrument → group → venue configuration, when wired
    /// @param dealerIdMap the shared CompID → dealer-id map
    /// @param rfq the RFQ settings (`no-dealer-list`)
    /// @return dealer router
    @Bean
    public DealerRouter dealerRouter(final DealerListLoader dealerListLoader,
            final @Autowired(required = false) InstrumentEffectiveConfigResolver effectiveConfigResolver,
            final ConcurrentHashMap<String, Integer> dealerIdMap, final RfqProperties rfq) {
        if (effectiveConfigResolver != null) {
            return new DealerRouter(new RfqDealerLists(effectiveConfigResolver,
                    dealerListLoader.buildInstrumentDealerMap(), dealerIdMap, rfq.noDealerList()));
        }
        return new DealerRouter(dealerListLoader.buildInstrumentDealerMap(),
                                dealerListLoader.buildAllDealers());
    }

    /// T-0307 (Feature 011 Rule MD-1, ADR 049): the channel the RFQ engine prints its trades into,
    /// drained by the market-data event pump of this process (every primary runs one). Sized by
    /// `market.market-data.rfq-fill-queue-capacity`, rounded up to a power of two.
    ///
    /// @param marketData the market-data settings
    /// @return the channel
    @Bean
    public RfqTradePrintChannel rfqTradePrintChannel(final ObjectProvider<MarketDataProperties> marketData) {
        MarketDataProperties md = marketData.getIfAvailable();
        int requested = md != null && md.rfqFillQueueCapacity() > 0 ? md.rfqFillQueueCapacity() : 1024;
        return new RfqTradePrintChannel(Math.max(2, Integer.highestOneBit(requested - 1) << 1));
    }

    /// Creates the RFQ trade reporter: each trade's print, once, into the market-data channel, while
    /// the engine holds its lease (T-0307).
    ///
    /// @param channel the print channel
    /// @param rfqLeaseManager RFQ lease manager
    /// @param mdEventPump the market-data event pump, where this process runs one: without it, prints
    ///        go nowhere rather than fill a channel nothing drains
    /// @return RFQ trade reporter
    @Bean
    public RfqTradeReporter rfqTradeReporter(final RfqTradePrintChannel channel,
            final @Qualifier("rfqLeaseManager") LeaseManager rfqLeaseManager,
            final ObjectProvider<MdEventPump> mdEventPump) {
        RfqTradePrintSink sink = mdEventPump.getIfAvailable() != null ? channel : RfqTradePrintSink.NONE;
        return new RfqTradeReporter(sink, rfqLeaseManager::isHeld);
    }

    /// Creates the RFQ engine with all strategies and configuration.
    ///
    /// @param rfq RFQ properties
    /// @param processorPool RFQ processor pool
    /// @param commandConsumer command consumer
    /// @param eventPublisher event publisher
    /// @param dealerRouter dealer router
    /// @param tradeReporter trade reporter
    /// @param leaseHolder lease holder
    /// @param timerCommandPublisher timer command publisher
    /// @param quoteTypeEnforcer quote type enforcer
    /// @param effectiveConfigResolver per-instrument effective-config resolver
    ///     (null when group-tier config is disabled)
    /// @param venueClock the venue clock RFQ windows and timeouts run on (T-0218)
    /// @param maxPerRequesterInstrument the limit on live RFQs per requester and instrument (T-0301)
    /// @param allowDealerQuoteUpdate whether a dealer's new quote replaces its live one (T-0303)
    /// @param maxTimerSeconds the cap on a request's ExpireTime and on every RFQ timer (T-0303)
    /// @param minTimerSeconds T-0361: the shortest window a request's ExpireTime may give (Rule W-1)
    /// @param priceWeight T-0304: the WEIGHTED strategy's weight on price, when given
    /// @param sizeWeight T-0304: the WEIGHTED strategy's weight on size, when given
    /// @param rfqStores ADR 048: the RFQ command log and event journal
    /// @param restartOpenRfqs ADR 048: what a restart does with an open RFQ (`market.rfq.restart.open-rfqs`)
    /// @param dealerPolicy T-0311: the firms behind the dealers, the relationships and the bounds
    /// @param riskCheck T-0308: both sides' risk, checked before each trade
    /// @param dealerLimitRefusal T-0308: `market.rfq.risk.dealer-limit-refusal`
    /// @param bestExecutionMaxQuotes T-0309: `market.rfq.best-execution.max-quotes`, 0 when unset
    /// @param environment T-0355: the list settings (`market.rfq.list.*`)
    /// @return RFQ engine
    @Bean
    public RfqEngine rfqEngine(
            final RfqProperties rfq,
            final RfqProcessorPool processorPool,
            final RfqCommandConsumer commandConsumer,
            final RfqEventPublisher eventPublisher,
            final DealerRouter dealerRouter,
            final RfqTradeReporter tradeReporter,
            final RfqLeaseHolder leaseHolder,
            final RfqTimerCommandPublisher timerCommandPublisher,
            final QuoteTypeEnforcer quoteTypeEnforcer,
            final @Autowired(required = false) InstrumentEffectiveConfigResolver effectiveConfigResolver,
            final VenueClock venueClock,
            final @Value("${market.rfq.max-concurrent-rfqs-per-requester-instrument:1}")
                    int maxPerRequesterInstrument,
            final @Value("${market.rfq.allow-dealer-quote-update:true}") boolean allowDealerQuoteUpdate,
            final @Value("${market.rfq.quote-window.max-timer-seconds:120}") long maxTimerSeconds,
            final @Value("${market.rfq.quote-window.min-timer-seconds:0}") long minTimerSeconds,
            final @Value("${market.rfq.quote-selection.weighted.price-weight:#{null}}") @Nullable Double priceWeight,
            final @Value("${market.rfq.quote-selection.weighted.size-weight:#{null}}") @Nullable Double sizeWeight,
            final RfqStores rfqStores,
            final @Value("${market.rfq.restart.open-rfqs:END}") String restartOpenRfqs,
            final RfqDealerPolicy dealerPolicy,
            final RfqPreTradeRisk riskCheck,
            final @Value("${market.rfq.risk.dealer-limit-refusal:KEEP_QUOTE}") String dealerLimitRefusal,
            final @Value("${market.rfq.best-execution.max-quotes:0}") int bestExecutionMaxQuotes,
            final Environment environment) {

        int maxRfqs = rfq.maxConcurrentRfqs();
        // T-0304 (Feature 011 Rule NEG-0): a setting, off by default (was on whenever EXPLICIT).
        boolean allowNegotiation = rfq.allowNegotiation();
        // T-0304 (Rule TE-4): 0 EXACT, 1 DEALER_QUANTITY, 2 MINIMUM (was always EXACT).
        int quantityMatchingPolicy = quantityMatchingPolicy(Objects.requireNonNull(rfq.quantityMatching()));
        int executionMode = executionModeCode(rfq.executionMode());
        // T-0303 (Feature 011 Rule TE-8): 0, the default, arms no selection timeout (it used to be
        // read as 10 s, and the timer was never armed).
        int selectionTimeoutSeconds = Math.max(0, rfq.selectionTimeoutSeconds());
        // T-0304: 0, the default, is the only value start-up accepts until T-0318 arms the timer
        // (was a hard-coded 5 s that was never armed).
        int negotiationTimeoutSeconds = Math.max(0, rfq.negotiationTimeoutSeconds());

        // Quote window strategy — Feature 033 wires the per-instrument
        // resolver into TimerWindowStrategy so RFQ_QUOTE_WINDOW overrides
        // walk the three-tier (instrument → group → venue) chain.
        var windowStrategy = resolveWindowStrategy(rfq, effectiveConfigResolver, venueClock);

        // Quote selection strategy
        var selectionStrategy = resolveSelectionStrategy(rfq, priceWeight, sizeWeight);

        RfqEngine engine = new RfqEngine(
                processorPool,
                commandConsumer,
                eventPublisher,
                windowStrategy,
                selectionStrategy,
                dealerRouter,
                tradeReporter,
                leaseHolder,
                timerCommandPublisher,
                quoteTypeEnforcer,
                maxRfqs,
                allowDealerQuoteUpdate,
                allowNegotiation,
                quantityMatchingPolicy,
                executionMode,
                selectionTimeoutSeconds,
                negotiationTimeoutSeconds,
                maxTimerSeconds > 0 ? maxTimerSeconds : DEFAULT_MAX_TIMER_SECONDS,
                venueClock);
        // T-0355 (Rule RF-LS): how a list is decided and its dealers invited, its window and selection timeout.
        RfqListConfig lists = RfqListConfig.from(environment);
        engine.setListSettings(new RfqListSettings(lists.rejectWholeList(), lists.wholeListInvitation(),
                lists.quoteWindowSeconds(), lists.selectionTimeoutSeconds()));
        // T-0361 (Rule W-1): a request's ExpireTime closer than the minimum is raised to it (start-up
        // refuses a negative minimum or one above the maximum, RfqSettingsValidator).
        engine.setMinWindowSeconds(Math.max(0L, minTimerSeconds));
        // T-0301 (Feature 011 Rule RF-D-2): live RFQs per requester and instrument (0 = no limit).
        engine.setMaxConcurrentRfqsPerRequesterInstrument(Math.max(0, maxPerRequesterInstrument));
        // T-0363: what a disconnect ended is reported while the session layer remembers its RFQ.
        engine.setRememberedRfqs(RfqIds.REMEMBERED_RFQS);
        // T-0303: only dealers logged on are invited (the acceptor reports logons and disconnects).
        engine.setTrackDealerSessions(true);
        // T-0311 (RQ-11): named dealers, the requester firms' relationships and the bounds.
        engine.setDealerPolicy(dealerPolicy);
        // T-0308 (RQ-8): both sides' limits, kill switch and suspension before each trade.
        engine.setRiskCheck(riskCheck, withdrawOnDealerLimit(dealerLimitRefusal));
        // T-0303: LIVE or SEALED presentation, per instrument → group → venue (Feature 033).
        engine.setSealedPresentation(sealedPresentation(effectiveConfigResolver, rfq.quotePresentation()));
        // T-0309 (RQ-9): each RFQ's best-execution record, its quotes listed up to the cap (start-up
        // refuses a cap below max-dealers or above the record's, RfqSettingsValidator), naming the
        // strategy and this run's start, before recovery journals any partial record.
        String strategyName = selectionStrategyName(rfq.quoteSelection());
        engine.configureBestExecution(
                RfqProperties.bestExecutionMaxQuotes(rfq.maxDealers(), bestExecutionMaxQuotes),
                strategyName, venueClock.millis());
        // ADR 048: every command numbered and logged; with persistence, the last runs' journal read
        // back and, under END, each RFQ open at the restart ended, before the engine takes a command.
        engine.setCommandLog(rfqStores.commandLog());
        if (rfqStores.isDurable()) {
            recover(engine, rfqStores, restartOpenRfqs);
        }
        return engine;
    }

    /// T-0304 (Rule TE-4): the engine's code for how a quote's size is matched.
    ///
    /// @param matching `market.rfq.quantity-matching`
    /// @return 0 EXACT, 1 DEALER_QUANTITY, 2 MINIMUM
    static int quantityMatchingPolicy(final RfqProperties.QuantityMatching matching) {
        return switch (matching) {
            case EXACT           -> 0;
            case DEALER_QUANTITY -> 1;
            case MINIMUM         -> 2;
        };
    }

    /// The engine's code for the execution mode: 1 AUTO_BEST, 0 otherwise (EXPLICIT).
    ///
    /// @param mode `market.rfq.execution-mode`, or `null`
    /// @return the code
    static int executionModeCode(final RfqProperties.@Nullable ExecutionMode mode) {
        return mode == RfqProperties.ExecutionMode.AUTO_BEST ? 1 : 0;
    }

    /// T-0309: the selection strategy a best-execution record names: BEST_PRICE unless set.
    ///
    /// @param selection `market.rfq.quote-selection`, or `null`
    /// @return the strategy's name
    static String selectionStrategyName(final RfqProperties.@Nullable QuoteSelection selection) {
        return selection != null ? selection.strategy().name() : "BEST_PRICE";
    }

    /// T-0303: whether an instrument's quotes are presented SEALED: its own, its group's or the
    /// venue's presentation (Feature 033), LIVE unless set.
    ///
    /// @param resolver the instrument → group → venue configuration, when wired
    /// @param venuePresentation `market.rfq.quote-presentation`, or `null`
    /// @return the test, by instrument id
    static IntPredicate sealedPresentation(final @Nullable InstrumentEffectiveConfigResolver resolver,
            final @Nullable QuotePresentation venuePresentation) {
        QuotePresentation venue = venuePresentation != null ? venuePresentation : QuotePresentation.LIVE;
        return instrumentId -> {
            QuotePresentation p = resolver != null
                    ? resolver.effectiveValue(instrumentId, GroupableField.RFQ_QUOTE_PRESENTATION)
                    : null;
            return (p != null ? p : venue) == QuotePresentation.SEALED;
        };
    }

    /// ADR 048: the last runs' journal read back into the engine and, under END, each RFQ open at the
    /// restart ended.
    ///
    /// @param engine the engine
    /// @param rfqStores the durable stores
    /// @param restartOpenRfqs `market.rfq.restart.open-rfqs`
    static void recover(final RfqEngine engine, final RfqStores rfqStores, final String restartOpenRfqs) {
        try (RfqEventReader reader = rfqStores.journal().readerAfter(0L)) {
            rfqStores.recoveredTail(engine.recover(reader));
        }
        if ("END".equalsIgnoreCase(restartOpenRfqs.trim())) {
            engine.restart();
        }
    }

    /// Daemon thread firing the RFQ timers: quote windows, selection timeouts and quote expiries.
    ///
    /// @param timerCommandPublisher timer command publisher
    /// @param venueClock the venue clock timers are compared against (T-0218)
    /// @param rfq RFQ properties: the timers and quote expiries fired per tick (T-0304)
    /// @return RFQ timer thread
    @Bean(initMethod = "start", destroyMethod = "stop")
    public RfqTimerThread rfqTimerThread(final RfqTimerCommandPublisher timerCommandPublisher,
            final VenueClock venueClock, final RfqProperties rfq) {
        return new RfqTimerThread(timerCommandPublisher, 50L, venueClock, rfq.timerBatchSize(),
                rfq.expiryBatchSize());
    }

    /// Daemon thread running the RFQ engine's command drain loop.
    ///
    /// T-0139: `destroyMethod = "interrupt"` so the loop — which runs until its
    /// thread is interrupted ([RfqEngine#run] checks
    /// `Thread.currentThread().isInterrupted()`) — terminates when the context
    /// closes. Without it every `@DirtiesContext`- and Topology-C-bundle-torn-
    /// down context leaked its `rfq-engine` daemon, and the accumulated idle
    /// pollers oversubscribed the test cores alongside the book-change leak.
    /// `LockSupport.parkNanos` (the idle action) returns on interrupt, so the
    /// loop observes the interrupt promptly.
    ///
    /// @param rfqEngine RFQ engine
    /// @return RFQ engine daemon thread
    @Bean(destroyMethod = "stopAndJoin")
    public Thread rfqEngineThread(final RfqEngine rfqEngine) {
        EngineThread t = new EngineThread(rfqEngine);
        t.setDaemon(true);
        t.start();
        return t;
    }

    /// ADR 048: the RFQ engine's thread, stopped and waited for before its command log and event
    /// journal close, so that no command is half applied when they do.
    static final class EngineThread extends Thread {
        private final RfqEngine engine;

        EngineThread(final RfqEngine engineArg) {
            super(engineArg::run, "rfq-engine");
            this.engine = engineArg;
        }

        /// Stops the engine's loop between commands and waits for it to end; interrupts it only if it
        /// has not ended within 5 s.
        void stopAndJoin() {
            engine.stop();
            try {
                join(5_000L);
                if (isAlive()) {
                    interrupt();
                    join(1_000L);
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /// T-0303 (Feature 011 Rule DC-3): the dealers whose quotes are being withdrawn after their
    /// disconnect, shared by the acceptor (which refuses their logon) and the response poller (which
    /// opens the gate when the engine is done).
    ///
    /// @param acceptor the order-entry acceptor
    /// @return the gate
    @Bean
    public RfqLogonGate rfqLogonGate(final ArtioMarketAcceptor acceptor) {
        RfqLogonGate gate = new RfqLogonGate();
        acceptor.setRfqLogonGate(gate);
        return gate;
    }

    /// T-0303 (Feature 011 Rule RF-TS): RFQs follow the order book. When an instrument leaves
    /// continuous trading its open RFQs end: the engine is told on every state change that is not
    /// CONTINUOUS (a halt or suspension, or a close or break).
    ///
    /// @param stateCache the session layer's trading-state cache
    /// @param rfqTransport the RFQ engine's inbound transport
    /// @return the registered listener
    @Bean
    public SessionTradingStateCache.TransitionListener rfqInstrumentStateListener(
            final SessionTradingStateCache stateCache, final Transport<RfqCommand, RfqEvent> rfqTransport) {
        SessionTradingStateCache.TransitionListener listener = (instrumentId, state, reasonCode, nanos) -> {
            MutableRfqCommand cmd = new MutableRfqCommand();
            if (state == TradingState.CONTINUOUS) {
                cmd.commandType(11 /* INSTRUMENT_OPEN */).instrumentId(instrumentId);
            } else {
                cmd.commandType(9 /* INSTRUMENT_CLOSED */).instrumentId(instrumentId)
                        .side(state == TradingState.HALTED || state == TradingState.SUSPENDED ? 1 : 0);
            }
            if (!rfqTransport.send(cmd)) {
                LOG.error("RFQ engine not told instrument {} is now {} (queue full)", instrumentId, state);
            }
        };
        stateCache.addTransitionListener(listener);
        return listener;
    }

    /// Daemon thread draining the RFQ outbound queue and delivering FIX
    /// messages via Artio. T-0129 slice 4b — wires
    /// [ArtioRfqResponsePoller] against
    /// [ArtioMarketAcceptor#idToSessionMap].
    ///
    /// ADR 048: reads the RFQ event journal from the position it last reported. With persistence, the
    /// RFQ context log is replayed first, and every event the last run journaled but did not report is
    /// sent (to the participants' sessions held offline) before this returns: the session layer's
    /// recovery, which opens logons, waits for it.
    ///
    /// @param rfqStores the RFQ stores
    /// @param rfqEngine the RFQ engine, whose start-up (recovery, restart) comes first
    /// @param engineBinder the order-entry engine's binder, which holds the known sessions offline
    /// @param acceptor Artio market acceptor (source of the live `Session` map)
    /// @param sessionRegistry participant registry
    /// @param rfqIds the RFQ ids shared with the translator (T-0301)
    /// @param instrumentService the instruments, for each message's Instrument component (T-0302)
    /// @param venueClock the venue clock (T-0302)
    /// @param tradingSessions the trading dates for a fill's TradeDate, when scheduling runs (T-0302)
    /// @param rfqLogonGate the dealers' logon gate, opened when their quotes are withdrawn (T-0303)
    /// @param offlineSessions the sessions held offline for logged-off participants (T-0237, T-0303)
    /// @param dealerIdMap dealer CompIDs to the ids the engine knows them by (T-0303)
    /// @param positionFillHandler daily volume and positions (T-0307)
    /// @param lastTradePriceCache the last trade prices: the RFQ slot (T-0307, Rule MD-3)
    /// @param dropCopyDispatcher drop copy, where it is on (T-0307)
    /// @param membershipService the accounts' names, for Account (1) (T-0307)
    /// @param riskCheck T-0308: told when a trade has been counted, so it is no longer in flight
    /// @param rejectCodeMapper T-0308: the venue's reject codes, for a refused acceptance (ADR 021)
    /// @param oeOutboundSender T-0182: sends each message in its session's dialect
    /// @param environment T-0355: the list settings (`market.rfq.list.*`)
    /// @return RFQ response poller
    @Bean(initMethod = "start", destroyMethod = "stop")
    // T-0355: the instruments are seeded first, so that what the start-up catch-up sends (an RFQ the
    // restart ended, a line of a list among them) names each instrument by its Symbol, not its id.
    // T-0182: nothing is reported before the check of moved participants.
    @DependsOn({"instrumentBootstrap", "orderContextRecovery"})
    public ArtioRfqResponsePoller rfqResponsePoller(
            final RfqStores rfqStores,
            final RfqEngine rfqEngine,
            final @Qualifier("artioOeEngineBinder")
            ObjectProvider<SessionArtioLibraryConfiguration.EngineBinder> engineBinder,
            final ArtioMarketAcceptor acceptor,
            final SessionRegistry sessionRegistry,
            final RfqIds rfqIds,
            final InstrumentService instrumentService,
            final VenueClock venueClock,
            final ObjectProvider<TradingSessions> tradingSessions,
            final RfqLogonGate rfqLogonGate,
            final ObjectProvider<OfflineSessions> offlineSessions,
            final ConcurrentHashMap<String, Integer> dealerIdMap,
            final PositionFillHandler positionFillHandler,
            final LastTradePriceCache lastTradePriceCache,
            final ObjectProvider<DropCopyDispatcher> dropCopyDispatcher,
            final MembershipService membershipService,
            final RfqPreTradeRisk riskCheck,
            final RejectCodeMapper rejectCodeMapper,
            final OeOutboundSender oeOutboundSender,
            final Environment environment) {
        replayContextLog(rfqStores, rfqIds);
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(
                rfqStores.journal().readerAfter(rfqStores.pollerStart()), acceptor.idToSessionMap(), sessionRegistry,
                oeOutboundSender);
        poller.setReportedSink(rfqStores::reported);
        // T-0301: each client's own RFQ ids on the messages it is sent.
        poller.setRfqIds(rfqIds);
        // T-0355: whether a PER_LINE invitation of a list's line carries the list's id in RFQReqID (644).
        poller.setPerLineListId(RfqListConfig.from(environment).perLineListId());
        // T-0303: the poller opens a dealer's logon gate when its quotes are withdrawn.
        poller.setRfqLogonGate(rfqLogonGate);
        // T-0303: an RFQ ExecutionReport for a participant that is away goes to its session held
        // offline (T-0237), found by CompID; a dealer's from its dealer id.
        OfflineSessions offline = offlineSessions.getIfAvailable();
        if (offline != null) {
            poller.setOfflineRoute(offline::sessionFor, acceptor::sessionForParticipant,
                    dealerId -> compIdOfDealer(dealerIdMap, dealerId));
        }
        // T-0302: the Instrument component, TransactTime and the fill's TradeDate (T-0291).
        poller.setInstruments(instrumentService);
        poller.setVenueClock(venueClock);
        poller.setTradingDates(tradingSessions.getIfAvailable());
        // T-0307 (RQ-7, ADR 049): each RFQ ExecutionReport's Account, and what the session layer does
        // with each trade (drop copy, daily volume and positions, the RFQ last price), before the
        // start-up catch-up reads the last run's events.
        IntFunction<@Nullable String> accountNames = id -> membershipService.findAccount(id)
                .map(Account::name).orElse(null);
        poller.setAccountNames(accountNames);
        poller.setRejectCodeMapper(rejectCodeMapper);
        // T-0313 (RQ-13): a participant's firm from its CompID, for the Parties that name the other side
        // and for drop copy.
        ToIntFunction<@Nullable String> firmOfCompId = compId -> firmOfCompId(sessionRegistry, compId);
        poller.setFirms(firmOfCompId);
        RfqTradeDownstream downstream = new RfqTradeDownstream(positionFillHandler, lastTradePriceCache,
                dropCopyDispatcher.getIfAvailable(), firmOfCompId,
                accountNames,
                instrumentId -> instrumentService.findInstrument(instrumentId).map(Instrument::symbol)
                        .orElse(Integer.toString(instrumentId)),
                venueClock::millis);
        // T-0308 (design "Trades in flight"): settled once both legs are counted.
        downstream.setSettled(riskCheck::settled);
        poller.addTradeListener(downstream);
        if (rfqStores.isDurable()) {
            engineBinder.getIfAvailable(); // the known sessions are held offline once it has bound
            poller.catchUp();
        }
        return poller;
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /// ADR 048: with persistence, the RFQ context log is replayed into the RFQ ids and then written
    /// to by them ([#rfqResponsePoller]).
    ///
    /// @param rfqStores the RFQ stores
    /// @param rfqIds the RFQ ids
    static void replayContextLog(final RfqStores rfqStores, final RfqIds rfqIds) {
        RfqContextLog contextLog = rfqStores.contextLog();
        if (contextLog != null) {
            contextLog.replayInto(rfqIds);
            rfqIds.setContextLog(contextLog);
        }
    }

    /// T-0303: a dealer's CompID, by the dealer id the engine knows it by.
    ///
    /// @param dealerIdMap the shared CompID → dealer-id map
    /// @param dealerId the dealer id
    /// @return the CompID, or `null` when the map doesn't name it
    static @Nullable String compIdOfDealer(final Map<String, Integer> dealerIdMap, final int dealerId) {
        for (final var entry : dealerIdMap.entrySet()) {
            if (entry.getValue() == dealerId) {
                return entry.getKey();
            }
        }
        return null;
    }

    /// T-0313 (RQ-13): a participant's firm from its CompID; 0 when unknown.
    ///
    /// @param sessionRegistry the session registry
    /// @param compId the participant's CompID, or `null`
    /// @return the firm id, or 0
    static int firmOfCompId(final SessionRegistry sessionRegistry, final @Nullable String compId) {
        if (compId == null) {
            return 0;
        }
        SessionRegistry.SessionInfo info = sessionRegistry.findByTargetCompId(compId);
        return info != null ? info.firmId() : 0;
    }

    static QuoteWindowStrategy resolveWindowStrategy(
            final @Nullable RfqProperties rfq,
            final @Nullable InstrumentEffectiveConfigResolver resolver,
            final VenueClock venueClock) {
        RfqProperties.QuoteWindow window = rfq != null && rfq.quoteWindow() != null
                ? rfq.quoteWindow() : RfqProperties.QuoteWindow.defaults();
        long timerSeconds = window.timerSeconds();
        int minDealers = window.minDealers();
        RfqProperties.QuoteWindow.WindowType type = window.defaultType();
        // T-0161 (Feature 039): when the effective-config resolver is present,
        // resolve the window-type + min-dealers + timer per instrument
        // (instrument → group → venue), so an operator can set MIN_DEALER on a
        // group at runtime. Falls back to the boot-time venue-wide choice when
        // no resolver is wired.
        if (resolver != null) {
            return new PerInstrumentWindowStrategy(resolver, timerSeconds, venueClock);
        }
        return switch (type) {
            case TIMER            -> new TimerWindowStrategy(timerSeconds, null, venueClock);
            case MIN_DEALER       -> new MinDealerWindowStrategy(minDealers, timerSeconds, venueClock);
            case REQUESTER_CLOSE  -> new RequesterControlledStrategy(timerSeconds, venueClock);
            case FIRST_RESPONSE   -> new FirstResponseStrategy(timerSeconds, venueClock);
        };
    }

    static QuoteSelectionStrategy resolveSelectionStrategy(
            final @Nullable RfqProperties rfq, final @Nullable Double priceWeight,
            final @Nullable Double sizeWeight) {
        if (rfq == null || rfq.quoteSelection()
            == null) {
            return new BestPriceStrategy();
        }
        return switch (rfq.quoteSelection().strategy()) {
            case BEST_PRICE          -> new BestPriceStrategy();
            case BEST_PRICE_AND_SIZE -> new BestPriceAndSizeStrategy();
            // T-0304: the configured weights (was a hard-coded 0.7 / 0.3); start-up fails without them
            // (MarketConfigValidator).
            case WEIGHTED            -> {
                if (priceWeight == null || sizeWeight == null) {
                    throw new IllegalStateException("market.rfq.quote-selection.weighted.price-weight and "
                            + "size-weight are required when strategy=WEIGHTED");
                }
                yield new WeightedStrategy(priceWeight, sizeWeight);
            }
        };
    }
}
