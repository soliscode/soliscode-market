/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.PropertySource;
import org.springframework.stereotype.Component;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigKeyCatalog;
import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.api.ValidationResult;
import com.soliscode.market.api.features.AuxChannelFeature;
import com.soliscode.market.api.features.CatalogValue;
import com.soliscode.market.api.features.CrossMultilegFeature;
import com.soliscode.market.api.features.ExecInstFeature;
import com.soliscode.market.api.features.FeatureStatus;
import com.soliscode.market.api.features.MarketDataFeature;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.api.features.MassOpFeature;
import com.soliscode.market.api.features.OrderTypeFeature;
import com.soliscode.market.api.features.PegTypeFeature;
import com.soliscode.market.api.features.PostTradeFeature;
import com.soliscode.market.api.features.PreTradeFeature;
import com.soliscode.market.api.features.QuoteFeature;
import com.soliscode.market.api.features.SessionLayerFeature;
import com.soliscode.market.api.features.SideFeature;
import com.soliscode.market.api.features.TifFeature;
import com.soliscode.market.app.config.AdminProperties;
import com.soliscode.market.app.config.BreachLevelSettings;
import com.soliscode.market.app.config.CodecProperties;
import com.soliscode.market.app.config.ConfigSourceProperties;
import com.soliscode.market.app.config.DropCopyProperties;
import com.soliscode.market.app.config.FeatureSetValidator;
import com.soliscode.market.app.config.FirmsProperties;
import com.soliscode.market.app.config.FixpProperties;
import com.soliscode.market.app.config.GatewayCountCheck;
import com.soliscode.market.app.config.InstrumentGroupsProperties;
import com.soliscode.market.app.config.InstrumentsProperties;
import com.soliscode.market.app.config.LeaseProperties;
import com.soliscode.market.app.config.LegacyFeatureAliasResolver;
import com.soliscode.market.app.config.MarketDataProperties;
import com.soliscode.market.app.config.MarketTopology;
import com.soliscode.market.app.config.MatchingProperties;
import com.soliscode.market.app.config.OeFixProperties;
import com.soliscode.market.app.config.PersistenceProperties;
import com.soliscode.market.app.config.PreTradeProperties;
import com.soliscode.market.app.config.QuiescenceProperties;
import com.soliscode.market.app.config.RateLimitProperties;
import com.soliscode.market.app.config.RfqProperties;
import com.soliscode.market.app.config.SessionStoreProperties;
import com.soliscode.market.app.config.SessionsProperties;
import com.soliscode.market.app.config.SettlementModes;
import com.soliscode.market.app.config.TopologyProperties;
import com.soliscode.market.app.config.TradingScheduleProperties;
import com.soliscode.market.app.config.TransportProperties;
import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.SessionRegistry;

/// Validates the per-subsystem market properties during `ApplicationContext`
/// refresh, after all singleton beans have been instantiated but before any
/// domain processing starts.
///
/// T-0145: the former monolithic `MarketProperties` root is split into
/// per-subsystem `@ConfigurationProperties` records; this validator injects
/// the individual roots and runs the same cross-subsystem checks as before.
///
/// All validation failures are collected and reported together in a single
/// `IllegalStateException`. Warning-level issues (e.g. Topology C admin TLS
/// disabled) are logged but do not abort startup.
@Component
public class MarketConfigValidator implements SmartInitializingSingleton {

    private static final Logger LOG = LoggerFactory.getLogger(MarketConfigValidator.class);

    /// Rule R-07's legacy toggles, each with the catalog value it stands for.
    /// T-0513: the keys of `market.session.replication.*`, each of which now stops the start.
    private static final List<String> RETIRED_SESSION_REPLICATION = List.of("enabled", "archive-dir",
            "archive-control-endpoint", "peer-archive-control-endpoint", "replay-endpoint", "archive-id",
            "journal-stream-id", "replay-stream-id", "local-control-stream-id", "outbound-margin",
            "sequence-interval-ms");

    private static final List<LegacyAlias> LEGACY_ALIASES = List.of(
            new LegacyAlias("market.rfq.enabled", "market.features.quote-management", "RFQ"),
            new LegacyAlias("market.drop-copy.enabled", "market.features.auxiliary-channels", "DROP_COPY"),
            new LegacyAlias("market.market-data.incremental.enabled", "market.features.market-data", "INCREMENTAL"),
            new LegacyAlias("market.admin.fix.enabled", "market.features.auxiliary-channels", "ADMIN_FIX"),
            new LegacyAlias("market.admin.rest.enabled", "market.features.auxiliary-channels", "ADMIN_REST"));

    private final @Nullable MarketTopology topology;
    private final TransportProperties transport;
    private final CodecProperties codec;
    private final MatchingProperties matching;
    private final MarketDataProperties marketData;
    private final PreTradeProperties preTrade;
    private final SessionStoreProperties sessionStore;
    private final SessionsProperties sessions;
    private final PersistenceProperties persistence;
    private final ConfigSourceProperties configSource;
    private final LeaseProperties lease;
    private final InstrumentsProperties instrumentsProps;
    private final TradingScheduleProperties tradingSchedule;
    private final AdminProperties admin;
    private final DropCopyProperties dropCopy;
    private final QuiescenceProperties quiescence;
    private final InstrumentGroupsProperties instrumentGroups;
    private final SystemConfigService systemConfigService;
    private final MarketFeatureSet featureSet;
    private final FeatureSetValidator featureSetValidator;
    private final @Nullable Environment environment;
    /// T-0304: the RFQ settings' checks (Feature 011), when wired.
    private @Nullable RfqSettingsValidator rfqSettings;
    /// T-0375: the throttle settings' checks (Feature 027), when wired.
    private @Nullable RateLimitSettingsValidator rateLimitSettings;
    private @Nullable Supplier<FixpSettingsValidator> fixpSettings;

    /// Creates a config validator over the per-subsystem properties roots.
    /// Feature 031 Phase 2: `systemConfigService` supplies the catalog +
    /// baseline snapshot for typed-key validation at startup. Feature 034:
    /// `featureSet` and `featureSetValidator` enforce the venue feature
    /// catalog dependency rules at startup; `environment` lets the
    /// validator detect legacy-key contradictions by inspecting raw
    /// property sources (the [LegacyFeatureAliasResolver] projection
    /// hides them from the bound records).
    ///
    /// @param topologyProps          topology selector
    /// @param transportArg           transport properties
    /// @param codecArg               codec properties
    /// @param matchingArg            matching properties
    /// @param marketDataArg          market data properties
    /// @param preTradeArg            pre-trade properties
    /// @param sessionStoreArg        session-store properties
    /// @param sessionsArg            session policy properties
    /// @param persistenceArg         persistence properties
    /// @param configSourceArg        config-source properties
    /// @param leaseArg               lease properties
    /// @param instrumentsArg         instrument catalog properties
    /// @param tradingScheduleArg     the venue's trading schedule (its defaults for instrument schedules)
    /// @param adminArg               admin properties
    /// @param dropCopyArg            drop-copy properties
    /// @param quiescenceArg          quiescence properties
    /// @param instrumentGroupsArg    instrument-groups properties
    /// @param systemConfigServiceArg the typed-key service (providing catalog + snapshot)
    /// @param featureSetArg          resolved venue feature catalog
    /// @param featureSetValidatorArg dependency-rule validator for the catalog
    /// @param environmentArg         Spring environment for raw property-source inspection
    public MarketConfigValidator(final TopologyProperties topologyProps,
                                 final TransportProperties transportArg,
                                 final CodecProperties codecArg,
                                 final MatchingProperties matchingArg,
                                 final MarketDataProperties marketDataArg,
                                 final PreTradeProperties preTradeArg,
                                 final SessionStoreProperties sessionStoreArg,
                                 final SessionsProperties sessionsArg,
                                 final PersistenceProperties persistenceArg,
                                 final ConfigSourceProperties configSourceArg,
                                 final LeaseProperties leaseArg,
                                 final InstrumentsProperties instrumentsArg,
                                 final TradingScheduleProperties tradingScheduleArg,
                                 final AdminProperties adminArg,
                                 final DropCopyProperties dropCopyArg,
                                 final QuiescenceProperties quiescenceArg,
                                 final InstrumentGroupsProperties instrumentGroupsArg,
                                 final SystemConfigService systemConfigServiceArg,
                                 final MarketFeatureSet featureSetArg,
                                 final FeatureSetValidator featureSetValidatorArg,
                                 final @Nullable Environment environmentArg) {
        this.topology = topologyProps.topology();
        this.transport = transportArg;
        this.codec = codecArg;
        this.matching = matchingArg;
        this.marketData = marketDataArg;
        this.preTrade = preTradeArg;
        this.sessionStore = sessionStoreArg;
        this.sessions = sessionsArg;
        this.persistence = persistenceArg;
        this.configSource = configSourceArg;
        this.lease = leaseArg;
        this.instrumentsProps = instrumentsArg;
        this.tradingSchedule = tradingScheduleArg;
        this.admin = adminArg;
        this.dropCopy = dropCopyArg;
        this.quiescence = quiescenceArg;
        this.instrumentGroups = instrumentGroupsArg;
        this.systemConfigService = systemConfigServiceArg;
        this.featureSet = featureSetArg;
        this.featureSetValidator = featureSetValidatorArg;
        this.environment = environmentArg;
    }

    /// T-0304: wires Feature 011's start-up checks of the RFQ settings ([RfqSettingsValidator]),
    /// whose refusals are reported with the others.
    ///
    /// @param rfq the RFQ settings
    /// @param firms the configured firms, when bound
    @Autowired(required = false)
    public void setRfqSettings(final RfqProperties rfq, final ObjectProvider<FirmsProperties> firms) {
        this.rfqSettings = new RfqSettingsValidator(rfq, instrumentsProps, instrumentGroups, sessions,
                firms.getIfAvailable(), environment);
    }

    /// T-0375: wires Feature 027's start-up checks of the throttle's settings
    /// ([RateLimitSettingsValidator]), whose refusals are reported with the others.
    ///
    /// @param rateLimit the rate-limit settings
    /// @param firms the configured firms, when bound
    @Autowired(required = false)
    public void setRateLimitSettings(final RateLimitProperties rateLimit,
                                     final ObjectProvider<FirmsProperties> firms) {
        this.rateLimitSettings = new RateLimitSettingsValidator(rateLimit, sessions, firms.getIfAvailable(),
                environment);
    }

    /// T-0439: wires Feature 042's start-up checks of the binary order-entry settings
    /// ([FixpSettingsValidator]), whose refusals are reported with the others. They are made when the
    /// checks run, once every session source has been loaded and the orders recovered.
    ///
    /// @param fixp the binary order-entry settings
    /// @param firms the configured firms, when bound
    /// @param oeFix the FIX dialects, when bound
    /// @param registry the sessions of every source, where the session layer runs
    /// @param instruments the instruments, where there are any
    /// @param membership the accounts, where there are any
    /// @param orders the orders the session layer recovered, where it runs
    @Autowired(required = false)
    public void setFixpSettings(final FixpProperties fixp, final ObjectProvider<FirmsProperties> firms,
                                final ObjectProvider<OeFixProperties> oeFix,
                                final ObjectProvider<SessionRegistry> registry,
                                final ObjectProvider<InstrumentService> instruments,
                                final ObjectProvider<MembershipService> membership,
                                final ObjectProvider<OrderContextStore> orders) {
        this.fixpSettings = () -> FixpSettingsValidator.of(fixp, sessions,
                configSource.source() == ConfigSourceProperties.Source.JDBC, firms.getIfAvailable(),
                oeFix.getIfAvailable(), registry.getIfAvailable(), instruments.getIfAvailable(),
                membership.getIfAvailable(), orders.getIfAvailable());
    }

    @Override
    public void afterSingletonsInstantiated() {
        List<String> errors = new ArrayList<>();

        validateTopologyTransportCompatibility(errors);
        validateTopologyPersistenceCompatibility(errors);
        validateCodecCompatibility(errors);
        validateCollarConfig(errors);
        validatePriceBandConfig(errors);
        validatePoolSizes(errors);
        validateReferencePricePath(errors);
        validatePersistencePaths(errors);
        validateJdbcDatasource(errors);
        validateEtcdEndpoints(errors);
        validateInstrumentUniqueness(errors);
        validateContractMultipliers(errors);
        validateInstrumentPrices(errors);
        validateInstrumentReferences(errors);
        validateSchedules(errors);
        validateSessionUniqueness(errors);
        validateMarketDataDepth(errors);
        validateIncrementalConfig(errors);
        validateSubscriptionLimitConfig(errors);
        validateSymbolsPerRequestConfig(errors);
        validateMatchingThreadCount(errors);
        validateLeaseTtl(errors);
        validatePriceLevelCap(errors);
        validateStopTriggerBatchSize(errors);
        validateAdminRestBindAddress(errors);
        validateDropCopyStorePath(errors);
        validatePegConfig(errors);
        validateQuiescenceConfig(errors);
        validateTypedConfigKeys(errors);
        validateInstrumentGroups(errors);
        validateFeatureCatalog(errors);
        validateSettlementModes(errors);
        validateRetiredSessionReplication(errors);
        if (environment != null) {
            GatewayCountCheck.validate(environment, sessions, dropCopy.enabled(), errors); // T-0522
            BreachLevelSettings.validate(environment, errors); // T-0587
        }
        detectLegacyAliasContradictions(errors);
        if (rfqSettings != null) {
            rfqSettings.validate(errors);
        }
        if (rateLimitSettings != null) {
            rateLimitSettings.validate(errors);
        }
        if (fixpSettings != null) {
            fixpSettings.get().validate(errors);
        }

        // Warning-only checks
        warnAdminTransportTlsTopologyC();
        warnRecoveryTimeoutMismatch();
        warnUnimplementedFeatures();

        if (!errors.isEmpty()) {
            throw new IllegalStateException(
                    "Configuration validation failed:\n  - "
                    + String.join("\n  - ", errors));
        }
    }

    // -------------------------------------------------------------------------
    // Validation methods
    // -------------------------------------------------------------------------

    /// T-0513 (ADR 056, section 7): the order-entry session replication of ADR 043 is removed, and
    /// its settings with it. A process that is given one of them does not start, and names it: it
    /// opens no replication archive and reads no journal recording.
    private void validateRetiredSessionReplication(final List<String> errors) {
        if (environment == null) {
            return;
        }
        for (final String key : RETIRED_SESSION_REPLICATION) {
            String name = "market.session.replication." + key;
            if (environment.containsProperty(name)) {
                errors.add(name + " was removed by T-0513 (ADR 056): the session journal and the spare's replay "
                        + "are gone, and a gateway on a matching cluster reads its state back from an aggregation "
                        + "replica (market.session.read-back.replicas). Remove the setting; the directory that "
                        + "market.session.replication.archive-dir named is no longer read and can be deleted");
            }
        }
    }

    /// T-0253: settlement modes are `EOD_BATCH` or `CONTINUOUS`, and the continuous settlement
    /// scan's keys are retired. Checked whether or not settlement is configured.
    private void validateSettlementModes(final List<String> errors) {
        String venueMode = environment == null ? null : environment.getProperty("market.eod.settlement-mode");
        try {
            SettlementModes.continuousInstruments(venueMode, instrumentsProps);
        } catch (final IllegalStateException e) {
            errors.add(e.getMessage());
        }
        if (environment != null) {
            for (final String key : SettlementModes.RETIRED_KEYS) {
                if (environment.containsProperty(key)) {
                    errors.add(key + " was retired by T-0253: a CONTINUOUS instrument's fills are in the "
                            + "end-of-day settlement file of the date they mature; set market.eod.settlement-mode "
                            + "or market.instruments[*].eod.settlement-mode instead");
                }
            }
            // T-0248: never read; the trigger and the end-of-day run took their place.
            if (environment.containsProperty("market.eod.trigger-mode")) {
                errors.add("market.eod.trigger-mode was retired by T-0248: set market.eod.trigger "
                        + "(SCHEDULE, MANUAL or ADMIN_CUT, with market.eod.admin-cut-time)");
            }
            if (environment.containsProperty("market.eod.reset-time")) {
                errors.add("market.eod.reset-time was retired by T-0248: the daily volume counters are reset by "
                        + "each end-of-day run (market.eod.trigger, market.eod.admin-cut-time)");
            }
            // T-0523 (ADR 061): the business date is in each matching shard's state, not in a file.
            if (environment.containsProperty("market.eod.state-dir")) {
                errors.add("market.eod.state-dir was retired by T-0523: the closed business date is kept by each "
                        + "matching shard, in its snapshot (ADR 061); remove the setting");
            }
        }
    }

    private void validateTopologyTransportCompatibility(final List<String> errors) {
        if (topology == null || transport.type() == null) {
            return;
        }
        // ROLE_DRIVEN (T-0091): role profile is the source of truth; the
        // JVM's transport type is dictated by its role-gated transport
        // config, not by a topology-bundle expectation.
        if (topology == MarketTopology.ROLE_DRIVEN) {
            return;
        }
        if (topology == MarketTopology.SINGLE_PROCESS
                && transport.type() != TransportProperties.TransportType.IN_PROCESS) {
            errors.add("Topology A requires transport.type=IN_PROCESS");
        }
        if (topology != MarketTopology.SINGLE_PROCESS
                && transport.type() == TransportProperties.TransportType.IN_PROCESS) {
            errors.add("Topology B/C requires transport.type=SOCKET or HIGH_PERF");
        }
    }

    private void validateTopologyPersistenceCompatibility(final List<String> errors) {
        if (topology == null) {
            return;
        }
        // ROLE_DRIVEN: persistence is a per-role concern, not topology-wide.
        if (topology == MarketTopology.ROLE_DRIVEN) {
            return;
        }
        if (topology == MarketTopology.SINGLE_PROCESS
                && persistence.enabled()) {
            errors.add("Persistence is not supported in Topology A (single-process)");
        }
        if (topology != MarketTopology.SINGLE_PROCESS
                && !persistence.enabled()) {
            errors.add("Persistence must be enabled in Topology B/C");
        }
    }

    private void validateCodecCompatibility(final List<String> errors) {
        if (transport.type() == null || codec.type() == null) {
            return;
        }
        if (transport.type() == TransportProperties.TransportType.HIGH_PERF
                && codec.type() == CodecProperties.CodecType.TEXT) {
            errors.add("TEXT codec is not compatible with HIGH_PERF transport"
                    + " (requires fixed-size binary frames)");
        }
    }

    private void validateCollarConfig(final List<String> errors) {
        if (matching.marketOrderPriceProtection()
                == MatchingProperties.MarketOrderPriceProtection.COLLAR) {
            int widthBps = (matching.marketOrderCollar() != null)
                    ? matching.marketOrderCollar().widthBps()
                    : 0;
            if (widthBps < 1) {
                errors.add("Collar width-bps must be >= 1; zero-width collar is not permitted"
                        + " (use market-order-price-protection=NONE to disable)");
            }
        }
    }

    private void validatePriceBandConfig(final List<String> errors) {
        if (preTrade.priceBand() == null) {
            return;
        }
        if (preTrade.priceBand().enabled()
                && preTrade.priceBand().widthBps() < 1) {
            errors.add("Price band width-bps must be >= 1;"
                    + " zero-width band is not permitted (disable price-band instead)");
        }
    }

    /// T-0260: every open order of the venue holds one of the matching layer's order states, so
    /// the venue-wide resting-order limit must not exceed the pool. The per-session and per-firm
    /// limits are not checked against it: many sessions share the pool.
    private void validatePoolSizes(final List<String> errors) {
        int poolSize = matching.orderStatePoolSize();
        Integer maxVenue = preTrade.maxVenueRestingOrders();
        if (poolSize > 0 && maxVenue != null && maxVenue > 0 && poolSize < maxVenue) {
            errors.add("order-state-pool-size must be >= max-venue-resting-orders");
        }
    }

    private void validateReferencePricePath(final List<String> errors) {
        if (sessionStore.referencePrice() == null) {
            return;
        }
        if (sessionStore.referencePrice().storeType()
                == SessionStoreProperties.ReferencePrice.ReferencePriceStoreType.FILE
                && (sessionStore.referencePrice().filePath() == null
                        || sessionStore.referencePrice().filePath().isBlank())) {
            errors.add("reference-price.file-path is required when store-type=FILE");
        }
    }

    private void validatePersistencePaths(final List<String> errors) {
        if (!persistence.enabled()) {
            return;
        }
        if (isBlank(persistence.commandLogPath()) || isBlank(persistence.eventLogPath())
                || isBlank(persistence.snapshotPath())) {
            errors.add("persistence paths (commandLogPath, eventLogPath, snapshotPath)"
                    + " are required when persistence is enabled");
        }
    }

    private static boolean isBlank(final @Nullable String value) {
        return value == null || value.isBlank();
    }

    private void validateJdbcDatasource(final List<String> errors) {
        if (configSource.source() != ConfigSourceProperties.Source.JDBC) {
            return;
        }
        if (configSource.datasource() == null
                || configSource.datasource().url() == null
                || configSource.datasource().url().isBlank()) {
            errors.add("datasource.url is required when config.source=JDBC");
        }
    }

    private void validateEtcdEndpoints(final List<String> errors) {
        if (topology == null
                || topology == MarketTopology.SINGLE_PROCESS) {
            return;
        }
        // etcd endpoints only required when lease type is ETCD.
        // Topology B with IN_MEMORY leases does not need etcd.
        if (lease.type() == LeaseProperties.LeaseType.IN_MEMORY) {
            return;
        }
        if (lease.etcd() == null
                || lease.etcd().endpoints() == null
                || lease.etcd().endpoints().isEmpty()) {
            errors.add(
                    "lease.etcd.endpoints required for"
                            + " Topology B/C with etcd lease");
        }
    }

    private void validateInstrumentUniqueness(final List<String> errors) {
        if (instrumentsProps.instruments() == null) {
            return;
        }
        Set<Integer> ids     = new HashSet<>();
        Set<String>  symbols = new HashSet<>();
        for (final var inst : instrumentsProps.instruments()) {
            if (!ids.add(inst.id())) {
                errors.add("Duplicate instrument id: " + inst.id());
            }
            if (inst.symbol() != null && !symbols.add(inst.symbol())) {
                errors.add("Duplicate instrument symbol: " + inst.symbol());
            }
        }
    }

    /// T-0290 (ADR 046): every instrument states its tick, and its price limits, as decimals the
    /// venue can hold at 9 decimals; the raw-unit keys are refused with the decimal to set instead.
    private void validateInstrumentPrices(final List<String> errors) {
        if (instrumentsProps.instruments() == null) {
            return;
        }
        for (final var inst : instrumentsProps.instruments()) {
            String at = "market.instruments[" + inst.symbol() + "]";
            if (!refuseRawUnitPrices(errors, at, inst)) {
                checkDecimalPrices(errors, at, inst);
            }
        }
    }

    /// T-0290: refuses each raw-unit price key the instrument sets, with the decimal to set instead.
    ///
    /// @return whether the instrument sets any
    private static boolean refuseRawUnitPrices(final List<String> errors, final String at,
                                               final InstrumentsProperties.InstrumentConfig inst) {
        if (inst.tickSize() != null) {
            String decimal = InstrumentsProperties.InstrumentConfig.fromRawUnits(inst.tickSize());
            errors.add(at + ".tick-size was retired by T-0290 (ADR 046): tick-size: " + inst.tickSize()
                    + " is " + decimal + "; set tick: \"" + decimal + "\"");
        }
        if (inst.minPrice() != null) {
            String decimal = InstrumentsProperties.InstrumentConfig.fromRawUnits(inst.minPrice());
            errors.add(at + ".min-price was retired by T-0290 (ADR 046): min-price: " + inst.minPrice() + " is "
                    + decimal + "; set lowest-price: \"" + decimal + "\"");
        }
        if (inst.maxPrice() != null) {
            String decimal = InstrumentsProperties.InstrumentConfig.fromRawUnits(inst.maxPrice());
            errors.add(at + ".max-price was retired by T-0290 (ADR 046): max-price: " + inst.maxPrice() + " is "
                    + decimal + "; set highest-price: \"" + decimal + "\"");
        }
        return inst.tickSize() != null || inst.minPrice() != null || inst.maxPrice() != null;
    }

    /// T-0290: the instrument's tick and price limits are decimals the venue can hold.
    private static void checkDecimalPrices(final List<String> errors, final String at,
                                           final InstrumentsProperties.InstrumentConfig inst) {
        if (inst.tick() == null) {
            errors.add(at + ".tick is required: the price increment as a decimal, e.g. \"0.01\"");
        }
        long tick = price(errors, at + ".tick", inst.tick());
        if (inst.tick() != null && tick <= 0) {
            errors.add(at + ".tick must be positive; got " + inst.tick());
        }
        long lowest = price(errors, at + ".lowest-price", inst.lowestPrice());
        long highest = price(errors, at + ".highest-price", inst.highestPrice());
        if (lowest > 0 && highest > 0 && lowest > highest) {
            errors.add(at + ".lowest-price " + inst.lowestPrice() + " is above highest-price "
                    + inst.highestPrice());
        }
    }

    /// T-0291: each instrument's schedule has its times in session order and a session shorter than
    /// 24 hours, counting a session that opens the previous day from its evening open. T-0338: the
    /// schedule checked is the one the venue runs, with the venue's defaults for the keys it leaves out.
    private void validateSchedules(final List<String> errors) {
        if (instrumentsProps.instruments() == null) {
            return;
        }
        for (final var inst : instrumentsProps.instruments()) {
            if (inst.schedule() == null) {
                continue;
            }
            String at = "market.instruments[" + inst.symbol() + "].schedule";
            List<String> leftOut = inst.schedule().timesLeftOut(tradingSchedule);
            InstrumentsProperties.InstrumentConfig.Schedule resolved = inst.scheduleWith(tradingSchedule);
            if (!leftOut.isEmpty()) {
                LOG.info("{} leaves out {}: the venue's defaults apply (open {}, opening uncross {}, pre-close {},"
                        + " closing uncross {}, post-close end {})", at, String.join(", ", leftOut),
                        resolved.openTime(), resolved.openingUncross(), resolved.preClose(),
                        resolved.closingUncross(), resolved.postCloseEndTime());
            }
            String defaults = leftOut.isEmpty() ? ""
                    : " (left out, so the venue's default: " + String.join(", ", leftOut) + ")";
            for (final String problem : resolved.problems()) {
                errors.add(at + "." + problem + defaults);
            }
        }
    }

    /// Feature 041 RD-2 (T-0294): each instrument's reference data is well formed, and a security
    /// id identifies one instrument.
    private void validateInstrumentReferences(final List<String> errors) {
        if (instrumentsProps.instruments() == null) {
            return;
        }
        Map<String, String> seen = new HashMap<>();
        for (final var inst : instrumentsProps.instruments()) {
            String at = "market.instruments[" + inst.symbol() + "].reference";
            InstrumentReference reference;
            try {
                reference = inst.referenceOrNone();
            } catch (final IllegalArgumentException e) {
                errors.add(at + "." + e.getMessage());
                continue;
            }
            for (final String problem : reference.problems()) {
                errors.add(at + "." + problem);
            }
            if (reference.securityId() != null && reference.securityIdSource() != null) {
                String key = reference.securityIdSource() + " " + reference.securityId();
                String other = seen.putIfAbsent(key, inst.symbol());
                if (other != null) {
                    errors.add(at + ".security-id " + reference.securityId() + " also identifies " + other);
                }
            }
        }
    }

    /// The configured decimal as a price, or 0 when absent or refused (the refusal is added).
    private static long price(final List<String> errors, final String key, final @Nullable String decimal) {
        if (decimal == null) {
            return 0L;
        }
        try {
            return PriceScale.parse(decimal);
        } catch (final IllegalArgumentException e) {
            errors.add(key + " " + e.getMessage());
            return 0L;
        }
    }

    /// T-0289: a contract multiplier, on an instrument or a group, is 1 or more.
    private void validateContractMultipliers(final List<String> errors) {
        if (instrumentsProps.instruments() != null) {
            for (final var inst : instrumentsProps.instruments()) {
                Long m = inst.contractMultiplier();
                if (m != null && m < 1) {
                    errors.add("market.instruments[" + inst.symbol() + "].contract-multiplier must be 1 or more; got "
                            + m);
                }
            }
        }
        if (instrumentGroups.groups() != null) {
            for (final InstrumentGroupsProperties.GroupConfig g : instrumentGroups.groups()) {
                Long m = g.contractMultiplier();
                if (m != null && m < 1) {
                    errors.add("market.instrument-groups.groups[" + g.groupId()
                            + "].contract-multiplier must be 1 or more; got " + m);
                }
            }
        }
    }

    private void validateSessionUniqueness(final List<String> errors) {
        if (sessions.list() == null) {
            return;
        }
        Set<String> pairs = new HashSet<>();
        for (final var sess : sessions.list()) {
            String key = sess.senderCompId() + ":" + sess.targetCompId();
            if (!pairs.add(key)) {
                errors.add("Duplicate session: " + key);
            }
        }
    }

    private void validateMarketDataDepth(final List<String> errors) {
        if (marketData.depth() < 1) {
            errors.add("market-data.depth must be >= 1");
        }
    }

    /// Feature 026: validates the `Incremental` nested record when enabled.
    /// Disabled (`incremental == null` or `enabled=false`) is treated as
    /// "feature off" and skipped — matching the runtime contract that the
    /// matching layer still emits `BookDelta` events but the market-data
    /// layer discards them (Rule IMD-14).
    private void validateIncrementalConfig(final List<String> errors) {
        if (marketData.incremental() == null
                || !marketData.incremental().enabled()) {
            return;
        }
        var inc = marketData.incremental();

        if (inc.deltaBufferSize() < 0) {
            errors.add(
                    "market-data.incremental.delta-buffer-size must be >= 0"
                            + " (0 = compute from max-delta-entries)");
        } else if (inc.deltaBufferSize() > 0) {
            // Tech-design §3.1 buffer formula:
            //   header (20 bytes) + max-delta-entries × per-entry-size
            //   per-entry-size = 28 if ORDER_COUNT enabled, else 20
            boolean orderCount = marketData.fields() != null
                    && marketData.fields().contains(
                            FieldGroup.ORDER_COUNT);
            int perEntry = orderCount ? 28 : 20;
            int minSize = 20 + inc.maxDeltaEntries() * perEntry;
            if (inc.deltaBufferSize() < minSize) {
                errors.add(
                        "market-data.incremental.delta-buffer-size ("
                                + inc.deltaBufferSize()
                                + ") is below the computed minimum (" + minSize
                                + " bytes for max-delta-entries="
                                + inc.maxDeltaEntries()
                                + ", order-count=" + orderCount + ")");
            }
        }
    }

    /// Feature 006 Rule D-20 / Feature 026 Rule IMD-11: when
    /// `max-subscriptions-per-session` is configured it must be a positive
    /// integer. Absent (`null`) means unlimited and is the default.
    private void validateSubscriptionLimitConfig(final List<String> errors) {
        if (marketData.maxSubscriptionsPerSession() == null) {
            return;
        }
        if (marketData.maxSubscriptionsPerSession() < 1) {
            errors.add(
                    "market-data.max-subscriptions-per-session must be >= 1"
                            + " when configured (omit the key for unlimited)");
        }
    }

    /// Feature 006 Rule D-20 (second clause): when
    /// `max-symbols-per-request` is configured it must be a positive integer.
    /// Absent (`null`) means unlimited and is the default.
    private void validateSymbolsPerRequestConfig(final List<String> errors) {
        if (marketData.maxSymbolsPerRequest() == null) {
            return;
        }
        if (marketData.maxSymbolsPerRequest() < 1) {
            errors.add(
                    "market-data.max-symbols-per-request must be >= 1"
                            + " when configured (omit the key for unlimited)");
        }
    }

    private void validateMatchingThreadCount(final List<String> errors) {
        if (matching.threadCount() < 1) {
            errors.add("matching.thread-count must be >= 1");
        } else if (matching.threadCount() > 1) {
            // T-0202: every matching thread would consume the same inbound command queue (an MPSC
            // queue in-process; the whole Chronicle queue per shard in multi-process), so commands
            // would be lost or applied twice. Multi-shard routing is T-0203.
            errors.add("matching.thread-count must be 1: multi-shard matching is not supported yet"
                    + " (every shard would consume the same inbound command queue; see T-0203)");
        }
    }

    private void validateLeaseTtl(final List<String> errors) {
        if (lease.ttlSeconds() == 0 && lease.heartbeatIntervalSeconds() == 0) {
            // Absent market.lease block (T-0145: the bean always exists;
            // all-zero is the absent-block signature) — skip, matching the
            // pre-split null-block behaviour.
            return;
        }
        int ttl       = lease.ttlSeconds();
        int heartbeat = lease.heartbeatIntervalSeconds();
        if (ttl < 2 || heartbeat >= ttl / 2) {
            errors.add("lease heartbeat-interval must be < ttl / 2");
        }
    }

    private void validatePriceLevelCap(final List<String> errors) {
        if (matching.maxPriceLevelsPerInstrument() < 1) {
            errors.add("max-price-levels-per-instrument must be >= 1");
        }
    }

    private void validateStopTriggerBatchSize(final List<String> errors) {
        if (matching.stopTriggerMode()
                == MatchingProperties.StopTriggerMode.DEFERRED
                && matching.stopTriggerBatchSize() < 1) {
            errors.add("stop-trigger-batch-size must be >= 1");
        }
    }

    private void validateAdminRestBindAddress(final List<String> errors) {
        if (topology == null || topology == MarketTopology.SINGLE_PROCESS) {
            return;
        }
        if (admin.rest() == null) {
            return;
        }
        String bindAddress = admin.rest().bindAddress();
        if ("0.0.0.0".equals(bindAddress)
            || "::".equals(bindAddress)) {
            errors.add("Admin REST bind-address must not be a wildcard (0.0.0.0 or ::) in"
                    + " Topology B/C — bind to a management network interface");
        }
    }

    /// Drop-copy is persistence-backed: `FileStoreFactory` needs a concrete
    /// directory so seqnums and outbound messages survive reconnects. Fail
    /// startup if drop-copy is enabled without `market.drop-copy.store-path`
    /// configured, since missing config would silently fall back to whatever
    /// QFJ decides (typically cwd) and lose the intended persistence guarantee.
    private void validateDropCopyStorePath(final List<String> errors) {
        if (!dropCopy.enabled()) {
            return;
        }
        if (dropCopy.storePath() == null || dropCopy.storePath().isBlank()) {
            errors.add("market.drop-copy.store-path must be set when drop-copy "
                    + "is enabled (FileStore persistence requires a configured directory)");
        }
    }

    /// Feature 031 Phase 2: runs every typed `ConfigKey<?>` validator
    /// against the process's baseline snapshot at startup. Ensures that
    /// anything the validator would reject at runtime is also rejected at
    /// startup — one quality bar for configuration values regardless of
    /// how they arrive (YAML, command log replay, operator mutation).
    ///
    /// @param errors accumulator for failure messages
    private void validateTypedConfigKeys(final List<String> errors) {
        if (systemConfigService == null) {
            return;
        }
        ConfigKeyCatalog catalog = systemConfigService.catalog();
        if (catalog == null) {
            return;
        }
        for (final ConfigKey<?> key : catalog.all()) {
            String error = runValidator(key);
            if (error != null) {
                errors.add(error);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private <T> @Nullable String runValidator(final ConfigKey<T> key) {
        T baseline;
        try {
            baseline = systemConfigService.get(key);
        } catch (final Exception e) {
            return "typed key '" + key.name() + "' — baseline read failed: "
                    + e.getMessage();
        }
        if (baseline == null) {
            // Absence of a baseline is permitted (some keys only have a
            // runtime override path); nothing to validate.
            return null;
        }
        ValidationResult vr = ((ConfigKey<Object>) key).validator()
                .validate(baseline, systemConfigService.snapshot());
        if (!vr.valid()) {
            String code = vr.code() != null ? vr.code() : "INVALID";
            String reason = vr.reason() != null ? vr.reason() : "<no reason>";
            return "typed key '" + key.name() + "' failed baseline validation: "
                    + code + " — " + reason;
        }
        return null;
    }

    private void validatePegConfig(final List<String> errors) {
        if (matching.peg() == null) {
            return;
        }
        MatchingProperties.Peg peg = matching.peg();
        if (!peg.enabled()) {
            return;
        }
        if (peg.repriceCascadeDepthLimit() > 64) {
            errors.add("market.matching.peg.reprice-cascade-depth-limit must be at most 64");
        }
        if (peg.defaultTickSize() != 0) {
            errors.add("market.matching.peg.default-tick-size was retired by T-0290 (ADR 046): a peg order uses"
                    + " its instrument's tick (market.instruments[*].tick); remove it");
        }
    }

    /// Feature 033 — instrument-group startup validation.
    ///
    /// Validates: (1) every YAML group has a unique non-blank groupId; (2) every
    /// `market.instruments[].groupId` references a known group or DEFAULT;
    /// (3) the reserved DEFAULT group cannot be redeclared with diverging values
    /// (WARN, not FATAL — operators may have legitimate reasons).
    private void validateInstrumentGroups(final List<String> errors) {
        Set<String> known = new HashSet<>();
        // DEFAULT is always implicitly known.
        known.add(instrumentGroups.defaultGroupIdOrDefault());
        validateGroupDeclarations(errors, known);
        validateInstrumentGroupReferences(errors, known);
    }

    /// Feature 033: each declared group has a unique, non-blank id and a name; adds each to `known`.
    private void validateGroupDeclarations(final List<String> errors, final Set<String> known) {
        if (instrumentGroups.groups() != null) {
            Set<String> seen = new HashSet<>();
            for (final InstrumentGroupsProperties.GroupConfig g : instrumentGroups.groups()) {
                if (g == null) {
                    continue;
                }
                String gid = g.groupId();
                if (gid == null || gid.isBlank()) {
                    errors.add("market.instrument-groups.groups[].group-id"
                            + " must not be blank");
                    continue;
                }
                if (!seen.add(gid)) {
                    errors.add("Duplicate instrument-group id: " + gid);
                    continue;
                }
                if (g.name() == null || g.name().isBlank()) {
                    errors.add("market.instrument-groups.groups[" + gid
                            + "].name must not be blank");
                }
                known.add(gid);
            }
        }
    }

    /// Feature 033: each instrument's group is known; T-0012: its RFQ quote window is positive.
    private void validateInstrumentGroupReferences(final List<String> errors, final Set<String> known) {
        if (instrumentsProps.instruments() != null) {
            for (final InstrumentsProperties.InstrumentConfig inst : instrumentsProps.instruments()) {
                if (inst == null) {
                    continue;
                }
                if (inst.groupId() != null && !inst.groupId().isBlank()
                        && !known.contains(inst.groupId())) {
                    errors.add("market.instruments[id=" + inst.id()
                            + "].group-id references unknown group: " + inst.groupId());
                }
                // T-0012 — validate per-instrument RFQ quote-window override.
                if (inst.rfq() != null && inst.rfq().quoteWindow() != null) {
                    Duration w = inst.rfq().quoteWindow();
                    if (w.isZero() || w.isNegative()) {
                        errors.add("market.instruments[id=" + inst.id()
                                + "].rfq.quote-window must be a positive duration"
                                + " (got " + w + ")");
                    }
                }
            }
        }
    }

    private void warnAdminTransportTlsTopologyC() {
        if (topology != MarketTopology.MULTI_MACHINE) {
            return;
        }
        if (admin.transport() == null
                || admin.transport().tls() == null) {
            return;
        }
        if (!admin.transport().tls().enabled()) {
            LOG.warn("Admin transport TLS is disabled in Topology C"
                    + " — admin commands will traverse the network unencrypted");
        }
    }

    /// Verifies that any non-SINGLE_PROCESS deployment configures a positive
    /// `market.quiescence.min-quiet-seconds`. The quiescence window is the
    /// minimum interval the primary observes a quiet command-log before it
    /// allows quiescence-driven failover to proceed; without it the failover
    /// path can declare quiescence on a momentary lull rather than a real
    /// drain. The check is intentionally fail-fast at boot — a mis-configured
    /// production cluster would otherwise fail mysteriously during failover.
    ///
    /// Test profiles for Topology B/C MUST set this — typical test value is
    /// `1` (see `application-topology-b.yml`, `application-restart-test.yml`,
    /// `application-session-restart-test.yml`). Defaulting at the binding
    /// layer was deliberately rejected (T-0049) because it would defeat the
    /// fail-fast guarantee in production.
    private void validateQuiescenceConfig(final List<String> errors) {
        if (topology == null || topology == MarketTopology.SINGLE_PROCESS) {
            return;
        }
        if (quiescence.minQuietSeconds() <= 0) {
            errors.add("quiescence.min-quiet-seconds is required in Topology B/C"
                    + " (must be > 0)");
        }
    }

    private void warnRecoveryTimeoutMismatch() {
        if (quiescence.matchingRecoveryTimeoutSeconds() > 0
                && quiescence.sessionRecoveryTimeoutSeconds() == 0) {
            LOG.warn("Recovery timeout mismatch: matching-recovery-timeout-seconds={} but"
                    + " session-recovery-timeout-seconds=0 — session catch-up has no timeout"
                    + " and may hang if the event log is unavailable",
                    quiescence.matchingRecoveryTimeoutSeconds());
        }
    }

    /// Runs the venue feature catalog dependency-rule table (Feature 034).
    /// Each violation is added as a separate error to the batch so a single
    /// fail-fast exception names every rule that was breached.
    private void validateFeatureCatalog(final List<String> errors) {
        errors.addAll(featureSetValidator.validate(featureSet));
    }

    /// Detects R-07 conflicts: a legacy single-concern toggle is set to
    /// `true` while the corresponding `market.features.*` entry is
    /// *explicitly* disabled (i.e. present in YAML and missing the
    /// expected value). The [LegacyFeatureAliasResolver] projection
    /// hides explicit-empty cases from the bound records, so we have
    /// to inspect raw property sources to see the operator's literal
    /// YAML. Skipped when no environment is supplied (test isolation).
    private void detectLegacyAliasContradictions(final List<String> errors) {
        if (!(environment instanceof ConfigurableEnvironment configurable)) {
            return;
        }
        // Iterate property sources EXCEPT the projection from
        // LegacyFeatureAliasResolver — we need the operator's literal
        // YAML, not the projected union.
        for (final LegacyAlias alias : LEGACY_ALIASES) {
            if (legacySaysTrue(configurable, alias.legacyKey())
                    && operatorExplicitlyOmits(configurable, alias.featureKey(), alias.value())) {
                errors.add("Configuration contradiction: legacy " + alias.legacyKey() + "=true conflicts with "
                        + alias.featureKey() + " not containing " + alias.value() + ". Remove the legacy key.");
            }
        }
    }

    /// Returns `true` only if `key` is set to a truthy value in some
    /// property source other than the legacy-alias projection. (We must
    /// not see our own projection — that would always say `true`
    /// whenever the catalog key is set.)
    private static boolean legacySaysTrue(final ConfigurableEnvironment env, final String key) {
        for (final PropertySource<?> ps : env.getPropertySources()) {
            if (LegacyFeatureAliasResolver.PROPERTY_SOURCE_NAME.equals(ps.getName())) {
                continue;
            }
            if (!ps.containsProperty(key)) {
                continue;
            }
            Object raw = ps.getProperty(key);
            if (raw == null) {
                return false;
            }
            String s = raw.toString().trim().toLowerCase(Locale.ROOT);
            return s.equals("true");
        }
        return false;
    }

    /// True if some non-projection property source has the catalog key
    /// `key[0]` (i.e. operator wrote at least one element) but the
    /// expected value is missing from any element. False if the catalog
    /// key is absent from non-projection sources entirely (operator
    /// didn't declare it — there's no contradiction, just an alias).
    private static boolean operatorExplicitlyOmits(final ConfigurableEnvironment env, final String key,
                                                   final String expectedValue) {
        boolean operatorDeclaredKey = false;
        boolean expectedFound = false;
        Locale root = Locale.ROOT;
        for (final PropertySource<?> ps : env.getPropertySources()) {
            if (LegacyFeatureAliasResolver.PROPERTY_SOURCE_NAME.equals(ps.getName())) {
                continue;
            }
            for (int i = 0; i < 64; i++) {
                String indexedKey = key + "[" + i + "]";
                if (!ps.containsProperty(indexedKey)) {
                    break;
                }
                operatorDeclaredKey = true;
                Object raw = ps.getProperty(indexedKey);
                if (raw != null
                        && raw.toString().trim().toUpperCase(root).equals(expectedValue)) {
                    expectedFound = true;
                }
            }
            if (operatorDeclaredKey) {
                break;
            }
        }
        return operatorDeclaredKey && !expectedFound;
    }

    /// Logs a startup WARN per enabled catalog value whose
    /// `FeatureStatus` is `Unimplemented(taskId)`. Operators see one
    /// line per unimplemented feature naming the owning BOARD task and
    /// the rejection contract.
    private void warnUnimplementedFeatures() {
        warnUnimplementedIn(featureSet.orderTypes(),       OrderTypeFeature.values());
        warnUnimplementedIn(featureSet.timeInForce(),      TifFeature.values());
        warnUnimplementedIn(featureSet.sides(),            SideFeature.values());
        warnUnimplementedIn(featureSet.pegTypes(),         PegTypeFeature.values());
        warnUnimplementedIn(featureSet.execInst(),         ExecInstFeature.values());
        warnUnimplementedIn(featureSet.massOperations(),   MassOpFeature.values());
        warnUnimplementedIn(featureSet.quoteManagement(),  QuoteFeature.values());
        warnUnimplementedIn(featureSet.crossAndMultileg(), CrossMultilegFeature.values());
        warnUnimplementedIn(featureSet.postTrade(),        PostTradeFeature.values());
        warnUnimplementedIn(featureSet.marketData(),       MarketDataFeature.values());
        warnUnimplementedIn(featureSet.preTrade(),         PreTradeFeature.values());
        warnUnimplementedIn(featureSet.sessionLayer(),     SessionLayerFeature.values());
        warnUnimplementedIn(featureSet.auxChannels(),      AuxChannelFeature.values());
    }

    private static <E extends Enum<E> & CatalogValue> void warnUnimplementedIn(
            final Set<E> enabled, final E[] all) {
        for (final E v : all) {
            if (!enabled.contains(v)) {
                continue;
            }
            if (v.status() instanceof FeatureStatus.Unimplemented u) {
                LOG.warn("Feature {}.{} is enabled in config but not yet implemented ({}); "
                        + "requests will be rejected with the canonical FIX reject code.",
                        v.category(), v.name(), u.taskId());
            }
        }
    }

    /// A legacy single-concern toggle and the catalog value it stands for (Rule R-07).
    ///
    /// For `market.rfq.enabled` the contradiction R-07 calls FATAL is an explicitly empty
    /// `market.features.quote-management: []`. Spring binds an empty YAML list to no indexed
    /// properties, so there is no portable signal for "operator wrote `[]`"; the common
    /// contradictory pattern, a list missing the expected value, is what is detected, as for the
    /// other toggles.
    ///
    /// @param legacyKey the legacy toggle
    /// @param featureKey the catalog key
    /// @param value the catalog value the toggle stands for
    private record LegacyAlias(String legacyKey, String featureKey, String value) {
    }
}
