/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.IntPredicate;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

import javax.sql.DataSource;

import org.jctools.queues.MpscArrayQueue;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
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
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqEventJournal;
import com.soliscode.market.api.RfqEventReader;
import com.soliscode.market.api.RfqRunSettings;
import com.soliscode.market.api.RfqTradePrintSink;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.marketdata.MdEventPump;
import com.soliscode.market.marketdata.RfqTradePrintChannel;
import com.soliscode.market.refdata.InstrumentEffectiveConfigResolver;
import com.soliscode.market.rfq.QuoteTypeEnforcer;
import com.soliscode.market.rfq.RfqCommandConsumer;
import com.soliscode.market.rfq.RfqCommandSource;
import com.soliscode.market.rfq.RfqEngine;
import com.soliscode.market.rfq.RfqEventComparator;
import com.soliscode.market.rfq.RfqEventPublisher;
import com.soliscode.market.rfq.RfqLeaseHolder;
import com.soliscode.market.rfq.RfqProcessorPool;
import com.soliscode.market.rfq.RfqTimerCommandPublisher;
import com.soliscode.market.rfq.RfqTimerThread;
import com.soliscode.market.rfq.RfqTradeReporter;
import com.soliscode.market.rfq.strategy.BestPriceAndSizeStrategy;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.WeightedStrategy;
import com.soliscode.market.session.ArtioFixTranslator;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.ArtioRfqResponsePoller;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.DealerListLoader;
import com.soliscode.market.session.DropCopyService;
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
import com.soliscode.market.session.RfqCommandOutbox;
import com.soliscode.market.session.RfqIds;
import com.soliscode.market.session.RfqLogonGate;
import com.soliscode.market.session.RfqPreTradeRisk;
import com.soliscode.market.session.RfqRiskAnswers;
import com.soliscode.market.session.RfqTotalsRebuild;
import com.soliscode.market.session.RfqTradeDownstream;
import com.soliscode.market.session.RfqTradesInFlight;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.transport.inprocess.InMemoryRfqEventJournal;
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
    @Conditional(RfqClusterSettings.InMemory.class)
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

    /// Topology A's RFQ event journal, in memory (ADR 048). T-0617 (ADR 067, section 7): off Topology A, RFQ runs on
    /// a cluster of its own, whose output its consumers read; no RFQ journal is kept on disk.
    ///
    /// @param capacity the journal's size (`market.transport.event-journal-capacity`)
    /// @return the journal
    @Conditional(RfqClusterSettings.InMemory.class)
    @Bean
    RfqEventJournal rfqEventJournal(final @Value("${market.transport.event-journal-capacity:65536}") int capacity) {
        return new InMemoryRfqEventJournal(capacity);
    }

    /// Creates the RFQ event publisher, writing to the RFQ event journal (ADR 048).
    ///
    /// @param rfqEventJournal the RFQ event journal
    /// @param rfqLeaseManager RFQ lease manager
    /// @return RFQ event publisher
    @Conditional(RfqClusterSettings.InMemory.class)
    @Bean
    public RfqEventPublisher rfqEventPublisher(
            final RfqEventJournal rfqEventJournal,
            final @Qualifier("rfqLeaseManager")
            LeaseManager rfqLeaseManager) {
        return new RfqEventPublisher(rfqEventJournal, rfqLeaseManager);
    }

    /// Creates the RFQ timer command publisher.
    ///
    /// @param rfqTransport RFQ transport
    /// @return timer command publisher
    @Conditional(RfqClusterSettings.InMemory.class)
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
            final @Autowired(required = false) InstrumentEffectiveConfigResolver effectiveConfigResolver) {
        // firmConfigLoader dependency ensures SessionRegistry is populated before the dealers' CompIDs are
        // checked against it.
        var loader = new DealerListLoader(sessionRegistry);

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

    /// T-0308 (RQ-8, Feature 011 Rule RK), ADR 065 (T-0310, section 6): the risk check of both sides of each
    /// RFQ trade, which the requester's gateway makes when the engine asks ([RfqPreTradeRisk]): the order
    /// path's limits, stores and kill switch. The response poller answers on its own thread.
    ///
    /// @param killSwitchRegistry the kill switch
    /// @param membershipService the firms, for suspension
    /// @param limitResolver the limits
    /// @param positionStore the positions
    /// @param dailyVolumeStore the daily volume
    /// @param effectiveConfig each instrument's price basis and multiplier, when wired
    /// @return the risk check
    @Bean
    public RfqPreTradeRisk rfqPreTradeRisk(final KillSwitchRegistry killSwitchRegistry,
            final MembershipService membershipService, final LimitResolver limitResolver,
            final PositionStore positionStore, final DailyVolumeStore dailyVolumeStore,
            final ObjectProvider<InstrumentEffectiveConfigResolver> effectiveConfig) {
        RfqPreTradeRisk risk = new RfqPreTradeRisk(killSwitchRegistry, membershipService, limitResolver,
                positionStore, dailyVolumeStore, new RfqTradesInFlight());
        InstrumentEffectiveConfigResolver resolver = effectiveConfig.getIfAvailable();
        if (resolver != null) {
            risk.setNotionalBasisLookup(resolver);
        }
        return risk;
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

    /// T-0311 (RQ-11): the venue's dealer policy ([RfqDealerPolicy]), which the gateway reads when it sends a
    /// QuoteRequest (ADR 065).
    ///
    /// @param sessionRegistry the session registry
    /// @param relationships the firms' relationships
    /// @param effectiveConfigResolver the instrument → group → venue configuration, when wired
    /// @param rfq the RFQ settings (`max-dealers`, the venue's window type, the venue's disclosure model,
    ///            anonymous minimum and dealer-feedback level)
    /// @param venueMin `market.rfq.dealers-per-request.min`
    /// @param venueMax `market.rfq.dealers-per-request.max`; 0 when left out, meaning `max-dealers`
    /// @return the policy
    @Bean
    public RfqDealerPolicy rfqDealerPolicy(final SessionRegistry sessionRegistry,
            final RfqDealerRelationships relationships,
            final @Autowired(required = false) InstrumentEffectiveConfigResolver effectiveConfigResolver,
            final RfqProperties rfq,
            final @Value("${market.rfq.dealers-per-request.min:1}") int venueMin,
            final @Value("${market.rfq.dealers-per-request.max:0}") int venueMax) {
        RfqWindowType windowType = venueWindowType(rfq.quoteWindow());
        RfqProperties.Anonymization anonymization = rfq.anonymization() != null
                ? rfq.anonymization() : RfqProperties.Anonymization.defaults();
        return new RfqDealerPolicy(sessionRegistry, relationships, effectiveConfigResolver,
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

    /// ADR 065 (T-0310, section 3): the facts each QuoteRequest opens under, which the gateway resolves and
    /// carries in its entry ([RfqGatewayTerms]); set on the translator. T-0304 (Features 033, 039): with the
    /// effective-config resolver, each instrument's dealers are resolved when a request is sent (instrument,
    /// then the database's list, then group, then by `market.rfq.no-dealer-list` every dealer logged on or
    /// none: [RfqDealerLists]); without it, the lists loaded at start-up (an instrument with none gets every
    /// dealer any list names).
    ///
    /// @param policy the dealer policy
    /// @param relationships the firms' relationships
    /// @param dealerListLoader the dealer lists loaded at start-up
    /// @param effectiveConfigResolver the instrument → group → venue configuration, when wired
    /// @param rfq the RFQ settings (`no-dealer-list`, `quote-window`, `quote-presentation`)
    /// @param translator the order-entry translator, which carries the facts in each QuoteRequest's entry
    /// @return the terms
    @Bean
    public RfqGatewayTerms rfqEntryTerms(final RfqDealerPolicy policy, final RfqDealerRelationships relationships,
            final DealerListLoader dealerListLoader,
            final @Autowired(required = false) InstrumentEffectiveConfigResolver effectiveConfigResolver,
            final RfqProperties rfq, final ArtioFixTranslator translator) {
        Map<Integer, List<String>> loaded = dealerListLoader.buildInstrumentDealerMap();
        IntFunction<RfqDealerLists.Dealers> dealers = effectiveConfigResolver != null
                ? new RfqDealerLists(effectiveConfigResolver, loaded, rfq.noDealerList())::dealersFor
                : fixedDealers(loaded);
        RfqProperties.QuoteWindow window = rfq.quoteWindow() != null ? rfq.quoteWindow()
                : RfqProperties.QuoteWindow.defaults();
        RfqGatewayTerms terms = new RfqGatewayTerms(policy, relationships, dealers, effectiveConfigResolver, window,
                sealedPresentation(effectiveConfigResolver, rfq.quotePresentation()));
        translator.setEntryTerms(terms);
        return terms;
    }

    /// T-0304: an instrument's dealers without the effective-config resolver: its list loaded at start-up,
    /// else every dealer any list names.
    ///
    /// @param loaded the lists loaded at start-up, by instrument
    /// @return the dealers, by instrument
    static IntFunction<RfqDealerLists.Dealers> fixedDealers(final Map<Integer, List<String>> loaded) {
        Set<String> all = new TreeSet<>();
        loaded.values().forEach(all::addAll);
        RfqDealerLists.Dealers everyListed = RfqDealerLists.listed(all);
        return instrumentId -> {
            List<String> own = loaded.get(instrumentId);
            return own != null ? RfqDealerLists.listed(own) : everyListed;
        };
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

    /// ADR 065 (T-0310, section 3): the venue's settings for the run, which the start command carries: the
    /// engine's in Topology A, the start command a gateway sends RFQ's cluster at its start (T-0614).
    ///
    /// @param rfq the RFQ properties
    /// @param quoteTypeEnforcer the quote type rules
    /// @param maxPerRequesterInstrument `market.rfq.max-concurrent-rfqs-per-requester-instrument`
    /// @param allowDealerQuoteUpdate `market.rfq.allow-dealer-quote-update`
    /// @param maxTimerSeconds `market.rfq.quote-window.max-timer-seconds`
    /// @param minTimerSeconds `market.rfq.quote-window.min-timer-seconds`
    /// @param priceWeight the WEIGHTED strategy's weight on price, when given
    /// @param sizeWeight the WEIGHTED strategy's weight on size, when given
    /// @param restartOpenRfqs `market.rfq.restart.open-rfqs`
    /// @param dealerLimitRefusal `market.rfq.risk.dealer-limit-refusal`
    /// @param bestExecutionMaxQuotes `market.rfq.best-execution.max-quotes`
    /// @param riskAnswerTimeout `market.rfq.risk.answer-timeout`
    /// @param environment the list settings
    /// @return the run's settings
    @Bean
    public RfqRunSettings rfqRunSettings(
            final RfqProperties rfq,
            final QuoteTypeEnforcer quoteTypeEnforcer,
            final @Value("${market.rfq.max-concurrent-rfqs-per-requester-instrument:1}")
                    int maxPerRequesterInstrument,
            final @Value("${market.rfq.allow-dealer-quote-update:true}") boolean allowDealerQuoteUpdate,
            final @Value("${market.rfq.quote-window.max-timer-seconds:120}") long maxTimerSeconds,
            final @Value("${market.rfq.quote-window.min-timer-seconds:0}") long minTimerSeconds,
            final @Value("${market.rfq.quote-selection.weighted.price-weight:#{null}}") @Nullable Double priceWeight,
            final @Value("${market.rfq.quote-selection.weighted.size-weight:#{null}}") @Nullable Double sizeWeight,
            final @Value("${market.rfq.restart.open-rfqs:END}") String restartOpenRfqs,
            final @Value("${market.rfq.risk.dealer-limit-refusal:KEEP_QUOTE}") String dealerLimitRefusal,
            final @Value("${market.rfq.best-execution.max-quotes:0}") int bestExecutionMaxQuotes,
            final @Value("${market.rfq.risk.answer-timeout:2s}") Duration riskAnswerTimeout,
            final Environment environment) {
        return runSettings(rfq, quoteTypeEnforcer, new RunValues(maxPerRequesterInstrument,
                allowDealerQuoteUpdate, maxTimerSeconds > 0 ? maxTimerSeconds : DEFAULT_MAX_TIMER_SECONDS,
                Math.max(0L, minTimerSeconds), priceWeight, sizeWeight, restartOpenRfqs, dealerLimitRefusal,
                bestExecutionMaxQuotes, riskAnswerTimeout.toMillis()), RfqListConfig.from(environment));
    }

    /// Creates the RFQ engine, and starts it (ADR 065, T-0310): the start command applied with the run's settings
    /// ([#runSettings]), before the engine takes any other command (Topology A: nothing of an earlier run is kept).
    ///
    /// @param rfq RFQ properties
    /// @param processorPool RFQ processor pool
    /// @param commandConsumer command consumer
    /// @param eventPublisher event publisher
    /// @param tradeReporter trade reporter
    /// @param leaseHolder lease holder
    /// @param timerCommandPublisher timer command publisher
    /// @param quoteTypeEnforcer quote type enforcer
    /// @param venueClock the venue clock each command's logged time is read from (T-0218)
    /// @param settings ADR 065: the run's settings ([#rfqRunSettings]), which the start command carries
    /// @param priceWeight T-0304: the WEIGHTED strategy's weight on price, when given
    /// @param sizeWeight T-0304: the WEIGHTED strategy's weight on size, when given
    /// @param rfqEventJournal ADR 048: the RFQ event journal
    /// @return RFQ engine
    @Conditional(RfqClusterSettings.InMemory.class)
    @Bean
    public RfqEngine rfqEngine(
            final RfqProperties rfq,
            final RfqProcessorPool processorPool,
            final RfqCommandConsumer commandConsumer,
            final RfqEventPublisher eventPublisher,
            final RfqTradeReporter tradeReporter,
            final RfqLeaseHolder leaseHolder,
            final RfqTimerCommandPublisher timerCommandPublisher,
            final QuoteTypeEnforcer quoteTypeEnforcer,
            final VenueClock venueClock,
            final RfqRunSettings settings,
            final @Value("${market.rfq.quote-selection.weighted.price-weight:#{null}}") @Nullable Double priceWeight,
            final @Value("${market.rfq.quote-selection.weighted.size-weight:#{null}}") @Nullable Double sizeWeight,
            final RfqEventJournal rfqEventJournal) {
        // The engine's construction values are the run's settings too; the start command carries them.
        RfqEngine engine = new RfqEngine(
                processorPool,
                commandConsumer,
                eventPublisher,
                resolveSelectionStrategy(rfq, priceWeight, sizeWeight),
                tradeReporter,
                leaseHolder,
                timerCommandPublisher,
                quoteTypeEnforcer,
                rfq.maxConcurrentRfqs(),
                settings.allowDealerQuoteUpdate(),
                settings.allowNegotiation(),
                settings.quantityMatchingPolicy(),
                settings.executionMode(),
                settings.selectionTimeoutSeconds(),
                settings.negotiationTimeoutSeconds(),
                settings.maxTimerSeconds(),
                venueClock);
        // T-0308 (RQ-8), ADR 065 (section 6): both sides' limits, kill switch and suspension before each trade
        // are the requester's gateway's, which answers the engine's risk checks.
        // ADR 065: the start, with the run's settings.
        start(engine, rfqEventJournal, settings);
        return engine;
    }

    /// ADR 065 (T-0310): the values of the run's settings that come from `@Value` settings.
    ///
    /// @param maxPerRequesterInstrument `market.rfq.max-concurrent-rfqs-per-requester-instrument`
    /// @param allowDealerQuoteUpdate `market.rfq.allow-dealer-quote-update`
    /// @param maxTimerSeconds `market.rfq.quote-window.max-timer-seconds`, resolved
    /// @param minTimerSeconds `market.rfq.quote-window.min-timer-seconds`
    /// @param priceWeight the WEIGHTED strategy's weight on price, when given
    /// @param sizeWeight the WEIGHTED strategy's weight on size, when given
    /// @param restartOpenRfqs `market.rfq.restart.open-rfqs`
    /// @param dealerLimitRefusal `market.rfq.risk.dealer-limit-refusal`
    /// @param bestExecutionMaxQuotes `market.rfq.best-execution.max-quotes`, 0 when unset
    /// @param riskAnswerTimeoutMs `market.rfq.risk.answer-timeout`, milliseconds
    record RunValues(int maxPerRequesterInstrument, boolean allowDealerQuoteUpdate, long maxTimerSeconds,
                     long minTimerSeconds, @Nullable Double priceWeight, @Nullable Double sizeWeight,
                     String restartOpenRfqs, String dealerLimitRefusal, int bestExecutionMaxQuotes,
                     long riskAnswerTimeoutMs) { }

    /// ADR 065 (T-0310, section 3): the venue's settings for the run, carried in its start command, so that a
    /// replay applies each run's settings from that run's start command.
    ///
    /// @param rfq the RFQ properties
    /// @param quoteTypeEnforcer the quote type rules, as [#quoteTypeEnforcer] made them
    /// @param values the `@Value` settings
    /// @param lists the list settings
    /// @return the run's settings
    static RfqRunSettings runSettings(final RfqProperties rfq, final QuoteTypeEnforcer quoteTypeEnforcer,
            final RunValues values, final RfqListConfig lists) {
        RfqProperties.QuoteSelection selection = rfq.quoteSelection();
        int strategy = selection == null ? RfqRunSettings.SELECTION_BEST_PRICE : switch (selection.strategy()) {
            case BEST_PRICE -> RfqRunSettings.SELECTION_BEST_PRICE;
            case BEST_PRICE_AND_SIZE -> RfqRunSettings.SELECTION_BEST_PRICE_AND_SIZE;
            case WEIGHTED -> RfqRunSettings.SELECTION_WEIGHTED;
        };
        boolean weighted = strategy == RfqRunSettings.SELECTION_WEIGHTED;
        Double price = values.priceWeight();
        Double size = values.sizeWeight();
        return new RfqRunSettings(
                "REBUILD".equalsIgnoreCase(values.restartOpenRfqs().trim()) ? RfqRunSettings.RESTART_REBUILD
                        : RfqRunSettings.RESTART_END,
                rfq.maxConcurrentRfqs(), rfq.maxDealers(), Math.max(0, values.maxPerRequesterInstrument()),
                RfqProperties.bestExecutionMaxQuotes(rfq.maxDealers(), values.bestExecutionMaxQuotes()),
                values.maxTimerSeconds(), values.minTimerSeconds(), Math.max(1L, values.maxTimerSeconds()) * 1000L,
                // T-0303 (Rule TE-8): 0, the default, arms no selection timeout.
                Math.max(0, rfq.selectionTimeoutSeconds()), Math.max(0, rfq.negotiationTimeoutSeconds()),
                values.riskAnswerTimeoutMs(), rfq.allowNegotiation(), values.allowDealerQuoteUpdate(),
                quantityMatchingPolicy(Objects.requireNonNull(rfq.quantityMatching())),
                executionModeCode(rfq.executionMode()), quoteTypeEnforcer.requiresSpecification(),
                quoteTypeEnforcer.defaultQuoteType(), quoteTypeEnforcer.requestDefaultQuoteType(), strategy,
                weighted && price != null ? price : 0d, weighted && size != null ? size : 0d,
                lists.rejectWholeList(), lists.wholeListInvitation(), lists.quoteWindowSeconds(),
                lists.selectionTimeoutSeconds(), RfqIds.REMEMBERED_RFQS, true,
                withdrawOnDealerLimit(values.dealerLimitRefusal()) ? RfqRunSettings.DEALER_LIMIT_WITHDRAW_QUOTE
                        : RfqRunSettings.DEALER_LIMIT_KEEP_QUOTE);
    }

    /// ADR 065 (T-0310, section 5): the engine's start in Topology A: no command is replayed (nothing of an earlier
    /// run is kept: T-0617, ADR 067 section 7); then the start command.
    ///
    /// @param engine the engine
    /// @param journal the in-memory journal
    /// @param settings the run's settings
    static void start(final RfqEngine engine, final RfqEventJournal journal, final RfqRunSettings settings) {
        try (RfqEventReader reader = journal.readerAfter(0L)) {
            engine.start(RfqCommandSource.EMPTY, reader, RfqEventComparator.FIELDS, settings);
        }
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

    /// Daemon thread firing the RFQ timers: quote windows, selection timeouts and quote expiries.
    ///
    /// @param timerCommandPublisher timer command publisher
    /// @param venueClock the venue clock timers are compared against (T-0218)
    /// @param rfq RFQ properties: the timers and quote expiries fired per tick (T-0304)
    /// @return RFQ timer thread
    @Conditional(RfqClusterSettings.InMemory.class)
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
    @Conditional(RfqClusterSettings.InMemory.class)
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

    /// ADR 065 (T-0310, section 2): the venue's own commands to the RFQ engine, an instrument closed or opened
    /// and the end of day's cut, never dropped for a full queue: kept, and offered again (by the response
    /// poller, at each pass) before any later one.
    ///
    /// @param rfqTransport the RFQ engine's inbound transport
    /// @return the outbox
    @Bean
    public RfqCommandOutbox rfqVenueCommands(final Transport<RfqCommand, RfqEvent> rfqTransport) {
        return new RfqCommandOutbox(rfqTransport);
    }

    /// T-0303 (Feature 011 Rule RF-TS): RFQs follow the order book. When an instrument leaves
    /// continuous trading its open RFQs end: the engine is told on every state change that is not
    /// CONTINUOUS (a halt or suspension, or a close or break). ADR 065: never dropped.
    ///
    /// @param stateCache the session layer's trading-state cache
    /// @param rfqVenueCommands the venue's outbox to the RFQ engine
    /// @param environment the settings: on RFQ's cluster, this gateway's producer id
    /// @return the registered listener
    @Bean
    public SessionTradingStateCache.TransitionListener rfqInstrumentStateListener(
            final SessionTradingStateCache stateCache, final RfqCommandOutbox rfqVenueCommands,
            final Environment environment) {
        // T-0614 (ADR 066, section 5): on RFQ's cluster gateway 1 alone sends the states, so that they reach the
        // log in the order they happened.
        boolean sends = !RfqClusterSettings.modeOf(environment).clustered()
                || environment.getProperty(RfqClusterSettings.PREFIX + "producer-id", Integer.class, 1) == 1;
        SessionTradingStateCache.TransitionListener listener = (instrumentId, state, reasonCode, nanos) -> {
            if (!sends) {
                return;
            }
            MutableRfqCommand cmd = new MutableRfqCommand();
            if (state == TradingState.CONTINUOUS) {
                cmd.commandType(11 /* INSTRUMENT_OPEN */).instrumentId(instrumentId);
            } else {
                cmd.commandType(9 /* INSTRUMENT_CLOSED */).instrumentId(instrumentId)
                        .side(state == TradingState.HALTED || state == TradingState.SUSPENDED ? 1 : 0);
            }
            rfqVenueCommands.send(cmd);
        };
        stateCache.addTransitionListener(listener);
        return listener;
    }

    /// Daemon thread draining the RFQ outbound queue and delivering FIX
    /// messages via Artio. T-0129 slice 4b — wires
    /// [ArtioRfqResponsePoller] against
    /// [ArtioMarketAcceptor#idToSessionMap].
    ///
    /// ADR 048: reads RFQ's events from the position it last reported. ADR 065 (T-0310, section 4): first it reads
    /// them from the first record for the participants and the clients' ids, delivering nothing. T-0617 (ADR 067,
    /// section 2): on RFQ's cluster it reads RFQ's output in one pass from its first record: the records up to the
    /// reported position (a record number) taken in, every one after it sent (to the participants' sessions held
    /// offline) before this returns: the session layer's recovery, which opens logons, waits for it. Topology A
    /// reads its in-memory journal from its first record, delivering it live. It answers the engine's risk checks
    /// (section 6) and offers again the commands the acceptor and the venue keep for a full queue (section 2).
    ///
    /// @param rfqEventJournal Topology A's in-memory journal
    /// @param rfqOutputEvents the gateway's reader of RFQ's output (on RFQ's cluster, T-0617)
    /// @param rfqEngine the RFQ engine, whose start-up (recovery, restart) comes first (Topology A)
    /// @param engineBinder the order-entry engine's binder, which holds the known sessions offline
    /// @param acceptor Artio market acceptor (source of the live `Session` map)
    /// @param sessionRegistry participant registry
    /// @param rfqIds the RFQ ids shared with the translator (T-0301)
    /// @param instrumentService the instruments, for each message's Instrument component (T-0302)
    /// @param venueClock the venue clock (T-0302)
    /// @param tradingSessions the trading dates for a fill's TradeDate, when scheduling runs (T-0302)
    /// @param rfqLogonGate the dealers' logon gate, opened when their quotes are withdrawn (T-0303)
    /// @param offlineSessions the sessions held offline for logged-off participants (T-0237, T-0303)
    /// @param positionFillHandler daily volume and positions (T-0307)
    /// @param lastTradePriceCache the last trade prices: the RFQ slot (T-0307, Rule MD-3)
    /// @param dropCopyService drop copy, where it is on (T-0307; T-0606)
    /// @param membershipService the accounts' names, for Account (1) (T-0307)
    /// @param riskCheck T-0308, ADR 065: checks both legs of each trade the engine asks about
    /// @param rfqTransport ADR 065: the RFQ engine's inbound transport, for the risk answers
    /// @param rfqVenueCommands ADR 065: the venue's outbox to the engine, offered again at each pass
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
            final ObjectProvider<RfqEventJournal> rfqEventJournal,
            final ObjectProvider<RfqOutputEvents> rfqOutputEvents,
            final ObjectProvider<RfqEngine> rfqEngine,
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
            final PositionFillHandler positionFillHandler,
            final LastTradePriceCache lastTradePriceCache,
            final ObjectProvider<DropCopyService> dropCopyService,
            final MembershipService membershipService,
            final RfqPreTradeRisk riskCheck,
            final Transport<RfqCommand, RfqEvent> rfqTransport,
            final RfqCommandOutbox rfqVenueCommands,
            final RejectCodeMapper rejectCodeMapper,
            final OeOutboundSender oeOutboundSender,
            final Environment environment) {
        // The engine's start (Topology A), or RFQ's output read to its first record (on RFQ's cluster), comes first.
        rfqEngine.getIfAvailable();
        RfqOutputEvents output = rfqOutputEvents.getIfAvailable();
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(pollerReader(output, rfqEventJournal),
                acceptor.idToSessionMap(), sessionRegistry, oeOutboundSender);
        // ADR 065 (section 4): the participants and the clients' ids, from the journal's first record.
        poller.setRfqIds(rfqIds);
        // ADR 065 (sections 2 and 6): the risk answers, and the commands kept for a full queue.
        RfqRiskAnswers riskAnswers = new RfqRiskAnswers(riskCheck, new RfqCommandOutbox(rfqTransport), rfqIds,
                sessionRegistry::sessionIdForCompId);
        // T-0614 (ADR 066, section 5): with several gateways, each delivers to and answers for its own
        // participants: the sessions reference data assigns to it.
        Predicate<String> own = ownCompIds(environment, sessionRegistry);
        riskAnswers.setOwnCompIds(own);
        poller.setOwnCompIds(own);
        poller.setRiskAnswers(riskAnswers);
        takeInContext(poller, output, rfqEventJournal, positionFillHandler);
        poller.addOutbox(acceptor.rfqSessionCommands());
        poller.addOutbox(rfqVenueCommands);
        // T-0355: whether a PER_LINE invitation of a list's line carries the list's id in RFQReqID (644).
        poller.setPerLineListId(RfqListConfig.from(environment).perLineListId());
        // T-0303: the poller opens a dealer's logon gate when its quotes are withdrawn.
        poller.setRfqLogonGate(rfqLogonGate);
        // T-0303: an RFQ ExecutionReport for a participant that is away goes to its session held
        // offline (T-0237), found by CompID (ADR 065: the participant number's PARTICIPANT record).
        OfflineSessions offline = offlineSessions.getIfAvailable();
        if (offline != null) {
            poller.setOfflineRoute(offline::sessionFor, acceptor::sessionForParticipant);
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
                dropCopyService.getIfAvailable(), firmOfCompId,
                accountNames,
                instrumentId -> instrumentService.findInstrument(instrumentId).map(Instrument::symbol)
                        .orElse(Integer.toString(instrumentId)),
                venueClock::millis);
        poller.addTradeListener(downstream);
        if (output != null) {
            engineBinder.getIfAvailable(); // the known sessions are held offline once it has bound
            poller.catchUp();
        }
        return poller;
    }

    /// What the response poller reads: on RFQ's cluster, the gateway's reader of RFQ's output (T-0617, ADR 067
    /// section 2); in Topology A, the in-memory journal from its first record.
    ///
    /// @param output the gateway's reader of RFQ's output, or `null` in Topology A
    /// @param journal Topology A's journal
    /// @return the reader
    static RfqEventReader pollerReader(final @Nullable RfqOutputEvents output,
            final ObjectProvider<RfqEventJournal> journal) {
        return output != null ? output : journal.getObject().readerAfter(0L);
    }

    /// The poller's start's context (ADR 065, section 4). T-0617 (ADR 067, section 2): on RFQ's cluster, the first
    /// part of one pass over RFQ's output, up to the reported position, whose trades count in positions and volumes
    /// (ADR 066, section 9; a matching cluster's read-back keeps RFQ's share: `PositionFillHandler.resetKeepingRfq`),
    /// the reported position then kept; in Topology A, the in-memory journal from its first record.
    ///
    /// @param poller the poller
    /// @param output the gateway's reader of RFQ's output, or `null` in Topology A
    /// @param journal Topology A's journal, read where there is no reader of RFQ's output
    /// @param positionFillHandler the positions and daily volumes
    static void takeInContext(final ArtioRfqResponsePoller poller, final @Nullable RfqOutputEvents output,
            final ObjectProvider<RfqEventJournal> journal, final PositionFillHandler positionFillHandler) {
        if (output != null) {
            long start = output.startPosition();
            poller.setTotalsRebuild(new RfqTotalsRebuild(positionFillHandler, start));
            // The sink first: a new gateway's start reports the output's end it took in (ADR 067, section 2).
            poller.setReportedSink(output::reported);
            poller.takeInContextUpTo(start);
            return;
        }
        poller.setTotalsRebuild(new RfqTotalsRebuild(positionFillHandler, 0L));
        try (RfqEventReader fromStart = journal.getObject().readerAfter(0L)) {
            poller.takeInContext(fromStart);
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /// T-0614 (ADR 066, section 5): with several gateways, whether a CompID's session is this gateway's (reference
    /// data assigns each session to one); `null` with one gateway, which serves every session.
    ///
    /// @param environment the settings: the gateways, this one's producer id
    /// @param sessionRegistry the sessions
    /// @return the predicate, or `null`
    static @Nullable Predicate<String> ownCompIds(final Environment environment,
            final SessionRegistry sessionRegistry) {
        if (environment.getProperty("market.session.gateways", Integer.class, 1) <= 1) {
            return null;
        }
        int gateway = environment.getProperty(RfqClusterSettings.PREFIX + "producer-id", Integer.class, 1);
        return compId -> {
            SessionRegistry.SessionInfo info = sessionRegistry.findByTargetCompId(compId);
            return info != null && info.gateway() == gateway;
        };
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
