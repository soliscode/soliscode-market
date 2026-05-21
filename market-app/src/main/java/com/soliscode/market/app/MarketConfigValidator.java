package com.soliscode.market.app;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.PropertySource;
import org.springframework.stereotype.Component;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigKeyCatalog;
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
import com.soliscode.market.app.config.FeatureSetValidator;
import com.soliscode.market.app.config.LegacyFeatureAliasResolver;
import com.soliscode.market.marketdata.FieldGroup;

/// Validates `MarketProperties` during `ApplicationContext` refresh,
/// after all singleton beans have been instantiated but before any domain processing starts.
///
/// All validation failures are collected and reported together in a single
/// `IllegalStateException`. Warning-level issues (e.g. Topology C admin TLS disabled)
/// are logged but do not abort startup.
@Component
public class MarketConfigValidator implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(MarketConfigValidator.class);

    private final MarketProperties props;
    private final SystemConfigService systemConfigService;
    private final MarketFeatureSet featureSet;
    private final FeatureSetValidator featureSetValidator;
    private final @Nullable Environment environment;

    /// Creates a config validator for the given properties. Feature 031
    /// Phase 2: `systemConfigService` supplies the catalog + baseline
    /// snapshot for typed-key validation at startup. Feature 034:
    /// `featureSet` and `featureSetValidator` enforce the venue feature
    /// catalog dependency rules at startup; `environment` lets the
    /// validator detect legacy-key contradictions by inspecting raw
    /// property sources (the [LegacyFeatureAliasResolver] projection
    /// hides them from `props`).
    ///
    /// @param propsArg               market properties to validate
    /// @param systemConfigServiceArg the typed-key service (providing catalog + snapshot)
    /// @param featureSetArg          resolved venue feature catalog
    /// @param featureSetValidatorArg dependency-rule validator for the catalog
    /// @param environmentArg         Spring environment for raw property-source inspection
    public MarketConfigValidator(final MarketProperties propsArg,
                                 final SystemConfigService systemConfigServiceArg,
                                 final MarketFeatureSet featureSetArg,
                                 final FeatureSetValidator featureSetValidatorArg,
                                 final @Nullable Environment environmentArg) {
        this.props = propsArg;
        this.systemConfigService = systemConfigServiceArg;
        this.featureSet = featureSetArg;
        this.featureSetValidator = featureSetValidatorArg;
        this.environment = environmentArg;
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
        validateSessionUniqueness(errors);
        validateMarketDataDepth(errors);
        validateIncrementalConfig(errors);
        validateSubscriptionLimitConfig(errors);
        validateSymbolsPerRequestConfig(errors);
        validateMatchingThreadCount(errors);
        validateLeaseTtl(errors);
        validateRfqPoolSize(errors);
        validatePriceLevelCap(errors);
        validateStopTriggerBatchSize(errors);
        validateAdminRestBindAddress(errors);
        validateMtlsTruststore(errors);
        validateDropCopyStorePath(errors);
        validatePegConfig(errors);
        validateQuiescenceConfig(errors);
        validateTypedConfigKeys(errors);
        validateInstrumentGroups(errors);
        validateFeatureCatalog(errors);
        detectLegacyAliasContradictions(errors);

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

    /// -------------------------------------------------------------------------
    /// Validation methods
    /// -------------------------------------------------------------------------

    private void validateTopologyTransportCompatibility(final List<String> errors) {
        if (props.topology() == null || props.transport()
            == null
                || props.transport().type() == null) {
            return;
        }
        // ROLE_DRIVEN (T-0091): role profile is the source of truth; the
        // JVM's transport type is dictated by its role-gated transport
        // config, not by a topology-bundle expectation.
        if (props.topology() == MarketProperties.Topology.ROLE_DRIVEN) {
            return;
        }
        if (props.topology()
            == MarketProperties.Topology.SINGLE_PROCESS
                && props.transport().type() != MarketProperties.TransportConfig.TransportType.IN_PROCESS) {
            errors.add("Topology A requires transport.type=IN_PROCESS");
        }
        if (props.topology()
            != MarketProperties.Topology.SINGLE_PROCESS
                && props.transport().type() == MarketProperties.TransportConfig.TransportType.IN_PROCESS) {
            errors.add("Topology B/C requires transport.type=SOCKET or HIGH_PERF");
        }
    }

    private void validateTopologyPersistenceCompatibility(final List<String> errors) {
        if (props.topology() == null || props.persistence()
            == null) {
            return;
        }
        // ROLE_DRIVEN: persistence is a per-role concern, not topology-wide.
        if (props.topology() == MarketProperties.Topology.ROLE_DRIVEN) {
            return;
        }
        if (props.topology()
            == MarketProperties.Topology.SINGLE_PROCESS
                && props.persistence().enabled()) {
            errors.add("Persistence is not supported in Topology A (single-process)");
        }
        if (props.topology()
            != MarketProperties.Topology.SINGLE_PROCESS
                && !props.persistence().enabled()) {
            errors.add("Persistence must be enabled in Topology B/C");
        }
    }

    private void validateCodecCompatibility(final List<String> errors) {
        if (props.transport() == null || props.codec()
            == null) {
            return;
        }
        if (props.transport().type()
            == MarketProperties.TransportConfig.TransportType.HIGH_PERF
                && props.codec().type() == MarketProperties.CodecConfig.CodecType.TEXT) {
            errors.add("TEXT codec is not compatible with HIGH_PERF transport"
                    + " (requires fixed-size binary frames)");
        }
    }

    private void validateCollarConfig(final List<String> errors) {
        if (props.matching() == null) {
            return;
        }
        if (props.matching().marketOrderPriceProtection()
                == MarketProperties.Matching.MarketOrderPriceProtection.COLLAR) {
            int widthBps = (props.matching().marketOrderCollar() != null)
                    ? props.matching().marketOrderCollar().widthBps()
                    : 0;
            if (widthBps < 1) {
                errors.add("Collar width-bps must be >= 1; zero-width collar is not permitted"
                        + " (use market-order-price-protection=NONE to disable)");
            }
        }
    }

    private void validatePriceBandConfig(final List<String> errors) {
        if (props.preTrade() == null || props.preTrade().priceBand() == null) {
            return;
        }
        if (props.preTrade().priceBand().enabled()
                && props.preTrade().priceBand().widthBps() < 1) {
            errors.add("Price band width-bps must be >= 1;"
                    + " zero-width band is not permitted (disable price-band instead)");
        }
    }

    private void validatePoolSizes(final List<String> errors) {
        if (props.matching() == null || props.preTrade() == null) {
            return;
        }
        int poolSize = props.matching().orderStatePoolSize();
        int maxResting = props.preTrade().maxRestingOrders();
        if (poolSize > 0 && maxResting > 0 && poolSize < maxResting) {
            errors.add("order-state-pool-size must be >= max-resting-orders");
        }
    }

    private void validateReferencePricePath(final List<String> errors) {
        if (props.session() == null || props.session().referencePrice() == null) {
            return;
        }
        if (props.session().referencePrice().storeType()
                == MarketProperties.SessionStore.ReferencePrice.ReferencePriceStoreType.FILE
                && (props.session().referencePrice().filePath() == null
                        || props.session().referencePrice().filePath().isBlank())) {
            errors.add("reference-price.file-path is required when store-type=FILE");
        }
    }

    private void validatePersistencePaths(final List<String> errors) {
        if (props.persistence() == null || !props.persistence().enabled()) {
            return;
        }
        boolean commandLogMissing = props.persistence().commandLogPath() == null
                || props.persistence().commandLogPath().isBlank();
        boolean eventLogMissing   = props.persistence().eventLogPath() == null
                || props.persistence().eventLogPath().isBlank();
        boolean snapshotMissing   = props.persistence().snapshotPath() == null
                || props.persistence().snapshotPath().isBlank();
        if (commandLogMissing || eventLogMissing || snapshotMissing) {
            errors.add("persistence paths (commandLogPath, eventLogPath, snapshotPath)"
                    + " are required when persistence is enabled");
        }
    }

    private void validateJdbcDatasource(final List<String> errors) {
        if (props.config()
            == null
                || props.config().source() != MarketProperties.ConfigSource.Source.JDBC) {
            return;
        }
        if (props.config().datasource()
            == null
                || props.config().datasource().url() == null
                || props.config().datasource().url().isBlank()) {
            errors.add("datasource.url is required when config.source=JDBC");
        }
    }

    private void validateEtcdEndpoints(final List<String> errors) {
        if (props.topology() == null
                || props.topology()
                == MarketProperties.Topology.SINGLE_PROCESS) {
            return;
        }
        // etcd endpoints only required when lease type is ETCD.
        // Topology B with IN_MEMORY leases does not need etcd.
        if (props.lease() != null
                && props.lease().type()
                == MarketProperties.Lease.LeaseType.IN_MEMORY) {
            return;
        }
        if (props.lease() == null || props.lease().etcd()
                == null
                || props.lease().etcd().endpoints() == null
                || props.lease().etcd().endpoints()
                        .isEmpty()) {
            errors.add(
                    "lease.etcd.endpoints required for"
                            + " Topology B/C with etcd lease");
        }
    }

    private void validateInstrumentUniqueness(final List<String> errors) {
        if (props.instruments() == null) {
            return;
        }
        Set<Integer> ids     = new HashSet<>();
        Set<String>  symbols = new HashSet<>();
        for (var inst : props.instruments()) {
            if (!ids.add(inst.id())) {
                errors.add("Duplicate instrument id: " + inst.id());
            }
            if (inst.symbol()
                != null && !symbols.add(inst.symbol())) {
                errors.add("Duplicate instrument symbol: " + inst.symbol());
            }
        }
    }

    private void validateSessionUniqueness(final List<String> errors) {
        if (props.sessions() == null || props.sessions().list() == null) {
            return;
        }
        Set<String> pairs = new HashSet<>();
        for (var sess : props.sessions().list()) {
            String key = sess.senderCompId() + ":" + sess.targetCompId();
            if (!pairs.add(key)) {
                errors.add("Duplicate session: " + key);
            }
        }
    }

    private void validateMarketDataDepth(final List<String> errors) {
        if (props.marketData() != null && props.marketData().depth()
            < 1) {
            errors.add("market-data.depth must be >= 1");
        }
    }

    /// Feature 026: validates the `Incremental` nested record when enabled.
    /// Disabled (`incremental == null` or `enabled=false`) is treated as
    /// "feature off" and skipped — matching the runtime contract that the
    /// matching layer still emits `BookDelta` events but the market-data
    /// layer discards them (Rule IMD-14).
    private void validateIncrementalConfig(final List<String> errors) {
        if (props.marketData() == null
                || props.marketData().incremental() == null
                || !props.marketData().incremental().enabled()) {
            return;
        }
        var inc = props.marketData().incremental();

        if (inc.maxDeltaEntries() < 1) {
            errors.add("market-data.incremental.max-delta-entries must be >= 1");
        }
        if (inc.relayDeltaQueueCapacity() < 1) {
            errors.add(
                    "market-data.incremental.relay-delta-queue-capacity must be >= 1");
        }
        if (inc.deltaBufferSize() < 0) {
            errors.add(
                    "market-data.incremental.delta-buffer-size must be >= 0"
                            + " (0 = compute from max-delta-entries)");
        } else if (inc.deltaBufferSize() > 0 && inc.maxDeltaEntries() >= 1) {
            // Tech-design §3.1 buffer formula:
            //   header (20 bytes) + max-delta-entries × per-entry-size
            //   per-entry-size = 28 if ORDER_COUNT enabled, else 20
            boolean orderCount = props.marketData().fields() != null
                    && props.marketData().fields().contains(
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
        if (props.marketData() == null
                || props.marketData().maxSubscriptionsPerSession() == null) {
            return;
        }
        if (props.marketData().maxSubscriptionsPerSession() < 1) {
            errors.add(
                    "market-data.max-subscriptions-per-session must be >= 1"
                            + " when configured (omit the key for unlimited)");
        }
    }

    /// Feature 006 Rule D-20 (second clause): when
    /// `max-symbols-per-request` is configured it must be a positive integer.
    /// Absent (`null`) means unlimited and is the default.
    private void validateSymbolsPerRequestConfig(final List<String> errors) {
        if (props.marketData() == null
                || props.marketData().maxSymbolsPerRequest() == null) {
            return;
        }
        if (props.marketData().maxSymbolsPerRequest() < 1) {
            errors.add(
                    "market-data.max-symbols-per-request must be >= 1"
                            + " when configured (omit the key for unlimited)");
        }
    }

    private void validateMatchingThreadCount(final List<String> errors) {
        if (props.matching() != null && props.matching().threadCount()
            < 1) {
            errors.add("matching.thread-count must be >= 1");
        }
    }

    private void validateLeaseTtl(final List<String> errors) {
        if (props.lease() == null) {
            return;
        }
        int ttl       = props.lease().ttlSeconds();
        int heartbeat = props.lease().heartbeatIntervalSeconds();
        if (ttl < 2 || heartbeat >= ttl / 2) {
            errors.add("lease heartbeat-interval must be < ttl / 2");
        }
    }

    private void validateRfqPoolSize(final List<String> errors) {
        if (props.rfq() == null || !props.rfq().enabled()) {
            return;
        }
        if (props.rfq().maxConcurrentRfqs()
            < 1) {
            errors.add("rfq.max-concurrent-rfqs must be >= 1");
        }
    }

    private void validatePriceLevelCap(final List<String> errors) {
        if (props.matching() != null && props.matching().maxPriceLevelsPerInstrument()
            < 1) {
            errors.add("max-price-levels-per-instrument must be >= 1");
        }
    }

    private void validateStopTriggerBatchSize(final List<String> errors) {
        if (props.matching() == null) {
            return;
        }
        if (props.matching().stopTriggerMode()
                == MarketProperties.Matching.StopTriggerMode.DEFERRED
                && props.matching().stopTriggerBatchSize() < 1) {
            errors.add("stop-trigger-batch-size must be >= 1");
        }
    }

    private void validateAdminRestBindAddress(final List<String> errors) {
        if (props.topology()
            == null
                || props.topology() == MarketProperties.Topology.SINGLE_PROCESS) {
            return;
        }
        if (props.admin() == null || props.admin().rest() == null) {
            return;
        }
        String bindAddress = props.admin().rest().bindAddress();
        if ("0.0.0.0".equals(bindAddress)
            || "::".equals(bindAddress)) {
            errors.add("Admin REST bind-address must not be a wildcard (0.0.0.0 or ::) in"
                    + " Topology B/C — bind to a management network interface");
        }
    }

    @SuppressWarnings("UnusedVariable") // errors reserved for future truststore-validation accumulation
    private void validateMtlsTruststore(final List<String> errors) {
        if (props.sessions() == null) {
            return;
        }
        // TLS config is at the top level; check indirectly via presence of tls record
        // Full TLS record validation is done if tls bean is present
        // Lightweight check: if a tls record exists with requireClientCert=true, truststore is needed
        // (MarketProperties.Tls is not yet in the current record; skipped until implemented)
    }

    /// Drop-copy is persistence-backed: `FileStoreFactory` needs a concrete
    /// directory so seqnums and outbound messages survive reconnects. Fail
    /// startup if drop-copy is enabled without `market.drop-copy.store-path`
    /// configured, since missing config would silently fall back to whatever
    /// QFJ decides (typically cwd) and lose the intended persistence guarantee.
    private void validateDropCopyStorePath(final List<String> errors) {
        MarketProperties.DropCopy dc = props.dropCopy();
        if (dc == null || !dc.enabled()) {
            return;
        }
        if (dc.storePath() == null || dc.storePath().isBlank()) {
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
        for (ConfigKey<?> key : catalog.all()) {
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
        } catch (Exception e) {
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
        if (props.matching() == null || props.matching().peg() == null) {
            return;
        }
        MarketProperties.Matching.Peg peg = props.matching().peg();
        if (!peg.enabled()) {
            return;
        }
        if (peg.enabledTypes() == null || peg.enabledTypes().isEmpty()) {
            errors.add("market.matching.peg.enabled-types must contain at least one"
                    + " type when peg is enabled");
        }
        int depth = peg.repriceCascadeDepthLimit();
        if (depth < 1 || depth > 64) {
            errors.add("market.matching.peg.reprice-cascade-depth-limit must be in range [1, 64]");
        }
        if (peg.defaultTickSize() < 0) {
            errors.add("market.matching.peg.default-tick-size must be >= 0"
                    + " (0 means use engine default of 1)");
        }
    }

    /// Feature 033 — instrument-group startup validation.
    ///
    /// Validates: (1) every YAML group has a unique non-blank groupId; (2) every
    /// `market.instruments[].groupId` references a known group or DEFAULT;
    /// (3) the reserved DEFAULT group cannot be redeclared with diverging values
    /// (WARN, not FATAL — operators may have legitimate reasons).
    private void validateInstrumentGroups(final List<String> errors) {
        MarketProperties.InstrumentGroups ig = props.instrumentGroups();
        Set<String> known = new HashSet<>();
        // DEFAULT is always implicitly known.
        known.add(ig != null ? ig.defaultGroupIdOrDefault() : "DEFAULT");

        if (ig != null && ig.groups() != null) {
            Set<String> seen = new HashSet<>();
            for (MarketProperties.InstrumentGroups.GroupConfig g : ig.groups()) {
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

        if (props.instruments() != null) {
            for (MarketProperties.InstrumentConfig inst : props.instruments()) {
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
        if (props.topology() != MarketProperties.Topology.MULTI_MACHINE) {
            return;
        }
        if (props.admin() == null || props.admin().transport()
            == null
                || props.admin().transport().tls() == null) {
            return;
        }
        if (!props.admin().transport().tls().enabled()) {
            log.warn("Admin transport TLS is disabled in Topology C"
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
        if (props.topology() == null
                || props.topology() == MarketProperties.Topology.SINGLE_PROCESS) {
            return;
        }
        if (props.quiescence() == null || props.quiescence().minQuietSeconds() <= 0) {
            errors.add("quiescence.min-quiet-seconds is required in Topology B/C"
                    + " (must be > 0)");
        }
    }

    private void warnRecoveryTimeoutMismatch() {
        if (props.quiescence() == null) {
            return;
        }
        if (props.quiescence().matchingRecoveryTimeoutSeconds() > 0
                && props.quiescence().sessionRecoveryTimeoutSeconds() == 0) {
            log.warn("Recovery timeout mismatch: matching-recovery-timeout-seconds={} but"
                    + " session-recovery-timeout-seconds=0 — session catch-up has no timeout"
                    + " and may hang if the event log is unavailable",
                    props.quiescence().matchingRecoveryTimeoutSeconds());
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
    /// hides explicit-empty cases from `props.features()`, so we have
    /// to inspect raw property sources to see the operator's literal
    /// YAML. Skipped when no environment is supplied (test isolation).
    private void detectLegacyAliasContradictions(final List<String> errors) {
        if (!(environment instanceof ConfigurableEnvironment configurable)) {
            return;
        }
        // Iterate property sources EXCEPT the projection from
        // LegacyFeatureAliasResolver — we need the operator's literal
        // YAML, not the projected union.
        if (legacySaysTrue(configurable, "market.rfq.enabled")
                && operatorExplicitlyEmpty(configurable, "market.features.quote-management")) {
            errors.add("Configuration contradiction: legacy market.rfq.enabled=true conflicts "
                    + "with market.features.quote-management not containing RFQ. "
                    + "Remove the legacy key.");
        }
        if (legacySaysTrue(configurable, "market.drop-copy.enabled")
                && operatorExplicitlyOmits(configurable,
                        "market.features.auxiliary-channels", "DROP_COPY")) {
            errors.add("Configuration contradiction: legacy market.drop-copy.enabled=true "
                    + "conflicts with market.features.auxiliary-channels not containing "
                    + "DROP_COPY. Remove the legacy key.");
        }
        if (legacySaysTrue(configurable, "market.market-data.incremental.enabled")
                && operatorExplicitlyOmits(configurable,
                        "market.features.market-data", "INCREMENTAL")) {
            errors.add("Configuration contradiction: legacy "
                    + "market.market-data.incremental.enabled=true conflicts with "
                    + "market.features.market-data not containing INCREMENTAL. "
                    + "Remove the legacy key.");
        }
        if (legacySaysTrue(configurable, "market.admin.fix.enabled")
                && operatorExplicitlyOmits(configurable,
                        "market.features.auxiliary-channels", "ADMIN_FIX")) {
            errors.add("Configuration contradiction: legacy market.admin.fix.enabled=true "
                    + "conflicts with market.features.auxiliary-channels not containing "
                    + "ADMIN_FIX. Remove the legacy key.");
        }
        if (legacySaysTrue(configurable, "market.admin.rest.enabled")
                && operatorExplicitlyOmits(configurable,
                        "market.features.auxiliary-channels", "ADMIN_REST")) {
            errors.add("Configuration contradiction: legacy market.admin.rest.enabled=true "
                    + "conflicts with market.features.auxiliary-channels not containing "
                    + "ADMIN_REST. Remove the legacy key.");
        }
    }

    /// Returns `true` only if `key` is set to a truthy value in some
    /// property source other than the legacy-alias projection. (We must
    /// not see our own projection — that would always say `true`
    /// whenever the catalog key is set.)
    private static boolean legacySaysTrue(final ConfigurableEnvironment env, final String key) {
        for (PropertySource<?> ps : env.getPropertySources()) {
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
        for (PropertySource<?> ps : env.getPropertySources()) {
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

    /// True if some non-projection source declares the catalog key with
    /// zero elements (`market.features.quote-management: []`). This is
    /// the explicit-empty case Rule R-07 calls out as FATAL when paired
    /// with a legacy=true.
    ///
    /// Spring binds an empty YAML list to no indexed properties, so there is
    /// no portable signal for "operator wrote `[]`" — the common contradictory
    /// pattern is "operator wrote a list missing the expected value", which
    /// `operatorExplicitlyOmits` already detects. This method delegates to
    /// that path; an earlier draft enumerated property sources to look for an
    /// explicit-empty marker but no such marker exists.
    private static boolean operatorExplicitlyEmpty(final ConfigurableEnvironment env, final String key) {
        return operatorExplicitlyOmits(env, key, "RFQ");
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
        for (E v : all) {
            if (!enabled.contains(v)) {
                continue;
            }
            if (v.status() instanceof FeatureStatus.Unimplemented u) {
                log.warn("Feature {}.{} is enabled in config but not yet implemented ({}); "
                        + "requests will be rejected with the canonical FIX reject code.",
                        v.category(), v.name(), u.taskId());
            }
        }
    }
}
