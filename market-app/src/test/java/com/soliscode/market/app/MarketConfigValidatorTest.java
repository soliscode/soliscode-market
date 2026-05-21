package com.soliscode.market.app;

import java.util.List;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.app.config.FeatureCatalogConfiguration;
import com.soliscode.market.app.config.FeatureSetValidator;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for MarketConfigValidator validation rules.
/// Tests use MarketProperties directly (no Spring context needed).
@Tag("unit")
class MarketConfigValidatorTest {

    /// -------------------------------------------------------------------------
    /// Helpers to build minimal valid Topology A props
    /// -------------------------------------------------------------------------

    @SuppressWarnings("NullAway")
    private static MarketProperties.TransportConfig inProcess() {
        return new MarketProperties.TransportConfig(
                MarketProperties.TransportConfig.TransportType.IN_PROCESS,
                null, 0, null, 0, 4096, 4096);
    }

    @SuppressWarnings("NullAway")
    private static MarketProperties.Persistence noPersistence() {
        return new MarketProperties.Persistence(false, 0, null, null, null);
    }

    @SuppressWarnings("NullAway")
    private static MarketProperties.Lease validLease() {
        return new MarketProperties.Lease(
                MarketProperties.Lease.LeaseType.IN_MEMORY,
                30, 5, null);
    }

    @SuppressWarnings("NullAway")
    private static MarketProperties.Matching validMatching() {
        return new MarketProperties.Matching(
                1,
                MarketProperties.Matching.CancelReplacePriority.RESET_ON_ANY_CHANGE,
                MarketProperties.Matching.SelfMatchPrevention.NONE,
                MarketProperties.Matching.MarketOrderNoLiquidity.CANCEL,
                MarketProperties.Matching.MarketOrderPriceProtection.NONE,
                null,
                1000,
                MarketProperties.Matching.PoolExhaustionPolicy.REJECT,
                100,
                MarketProperties.Matching.StopTriggerMode.DEFERRED,
                10,
                5,
                10,
                null, null);
    }

    @SuppressWarnings("NullAway")
    private static MarketProperties.MarketData validMarketData() {
        return new MarketProperties.MarketData(
                0, 5, 1, 256, 4096, List.of(), 256, null);
    }

    @SuppressWarnings("NullAway")
    private static MarketProperties topologyA() {
        return new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS,
                null,
                validMatching(),
                null,
                validMarketData(),
                null,
                inProcess(),
                null,
                null,
                noPersistence(),
                null,
                null,
                null,
                validLease(),
                null,
                null,
                null,
                null,
                null,
                null,
                null, null, null, null, null, null);
    }

    private void assertValidates(final MarketProperties props) {
        MarketConfigValidator validator = new MarketConfigValidator(
                props, newInMemoryConfigService(),
                resolveFeatureSet(props), new FeatureSetValidator(),
                /* environment */ null);
        assertThatCode(validator::afterSingletonsInstantiated).doesNotThrowAnyException();
    }

    private void assertFails(final MarketProperties props, final String messageFragment) {
        MarketConfigValidator validator = new MarketConfigValidator(
                props, newInMemoryConfigService(),
                resolveFeatureSet(props), new FeatureSetValidator(),
                /* environment */ null);
        assertThatThrownBy(validator::afterSingletonsInstantiated)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(messageFragment);
    }

    private static com.soliscode.market.api.SystemConfigService newInMemoryConfigService() {
        return new com.soliscode.market.api.InMemorySystemConfigService();
    }

    /// Builds the resolved venue feature catalog from the props block,
    /// or [MarketFeatureSet#empty] when `props.features()` is null.
    /// Mirrors what `FeatureCatalogConfiguration#marketFeatureSet` does
    /// in production wiring, so the validator under test sees the same
    /// resolved set it would see in a real Spring context.
    private static MarketFeatureSet resolveFeatureSet(final MarketProperties props) {
        return new FeatureCatalogConfiguration().marketFeatureSet(props);
    }

    /// -------------------------------------------------------------------------
    /// Tests
    /// -------------------------------------------------------------------------

    @Test
    void should_pass_when_topologyA_withInProcessTransport() {
        assertValidates(topologyA());
    }

    @Test
    void should_fail_when_topologyA_withSocketTransport() {
        var transport = new MarketProperties.TransportConfig(
                MarketProperties.TransportConfig.TransportType.SOCKET,
                null, 0, null, 0, 4096, 4096);
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, validMatching(), null,
                validMarketData(), null, transport, null, null, noPersistence(),
                null, null, null, validLease(), null, null, null, null, null, null, null, null, null, null, null, null);
        assertFails(props, "Topology A requires transport.type=IN_PROCESS");
    }

    @Test
    void should_fail_when_topologyA_withPersistenceEnabled() {
        var persistence = new MarketProperties.Persistence(
                true, 60, "/tmp/cmd", "/tmp/evt", "/tmp/snap");
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, validMatching(), null,
                validMarketData(), null, inProcess(), null, null, persistence,
                null, null, null, validLease(), null, null, null, null, null, null, null, null, null, null, null, null);
        assertFails(props, "Persistence is not supported in Topology A");
    }

    @Test
    void should_fail_when_collarWidthBpsIsZero() {
        var collar = new MarketProperties.Matching.MarketOrderCollar(
                MarketProperties.Matching.MarketOrderCollar.CollarReference.LAST_TRADE, 0);
        var matching = new MarketProperties.Matching(
                1,
                MarketProperties.Matching.CancelReplacePriority.RESET_ON_ANY_CHANGE,
                MarketProperties.Matching.SelfMatchPrevention.NONE,
                MarketProperties.Matching.MarketOrderNoLiquidity.CANCEL,
                MarketProperties.Matching.MarketOrderPriceProtection.COLLAR,
                collar,
                1000,
                MarketProperties.Matching.PoolExhaustionPolicy.REJECT,
                100,
                MarketProperties.Matching.StopTriggerMode.DEFERRED,
                10,
                5,
                10,
                null, null);
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, matching, null,
                validMarketData(), null, inProcess(), null, null, noPersistence(),
                null, null, null, validLease(), null, null, null, null, null, null, null, null, null, null, null, null);
        assertFails(props, "Collar width-bps must be >= 1");
    }

    @Test
    void should_fail_when_marketDataDepthIsZero() {
        var marketData = new MarketProperties.MarketData(
                0, 0, 1, 256, 4096, List.of(), 256, null);
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, validMatching(), null,
                marketData, null, inProcess(), null, null, noPersistence(),
                null, null, null, validLease(), null, null, null, null, null, null, null, null, null, null, null, null);
        assertFails(props, "market-data.depth must be >= 1");
    }

    @Test
    @SuppressWarnings("NullAway")
    void should_fail_when_matchingThreadCountIsZero() {
        var matching = new MarketProperties.Matching(
                0,
                MarketProperties.Matching.CancelReplacePriority.RESET_ON_ANY_CHANGE,
                MarketProperties.Matching.SelfMatchPrevention.NONE,
                MarketProperties.Matching.MarketOrderNoLiquidity.CANCEL,
                MarketProperties.Matching.MarketOrderPriceProtection.NONE,
                null,
                1000,
                MarketProperties.Matching.PoolExhaustionPolicy.REJECT,
                100,
                MarketProperties.Matching.StopTriggerMode.DEFERRED,
                10,
                5,
                10,
                null, null);
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, matching, null,
                validMarketData(), null, inProcess(), null, null, noPersistence(),
                null, null, null, validLease(), null, null, null, null, null, null, null, null, null, null, null, null);
        assertFails(props, "matching.thread-count must be >= 1");
    }

    @Test
    @SuppressWarnings("NullAway")
    void should_fail_when_leaseTtlTooShort() {
        // heartbeat=5, ttl=9 => heartbeat >= ttl/2 (5 >= 4.5) => fail
        var lease = new MarketProperties.Lease(
                MarketProperties.Lease.LeaseType.IN_MEMORY, 9, 5, null);
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, validMatching(), null,
                validMarketData(), null, inProcess(), null, null, noPersistence(),
                null, null, null, lease, null, null, null, null, null, null, null, null, null, null, null, null);
        assertFails(props, "lease heartbeat-interval must be < ttl / 2");
    }

    @Test
    void should_fail_when_leaseTtlLessThan2() {
        var lease = new MarketProperties.Lease(
                MarketProperties.Lease.LeaseType.IN_MEMORY, 1, 0, null);
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, validMatching(), null,
                validMarketData(), null, inProcess(), null, null, noPersistence(),
                null, null, null, lease, null, null, null, null, null, null, null, null, null, null, null, null);
        assertFails(props, "lease heartbeat-interval must be < ttl / 2");
    }

    @Test
    void should_fail_when_duplicateInstrumentIds() {
        var inst1 = new MarketProperties.InstrumentConfig(
                1, "AAPL", 1, null, null, null, null, null, null, null, 0, null, null, null);
        var inst2 = new MarketProperties.InstrumentConfig(
                1, "MSFT", 1, null, null, null, null, null, null, null, 0, null, null, null);
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, validMatching(), null,
                validMarketData(), null, inProcess(), null, null, noPersistence(),
                null, null, null, validLease(), null, null, null, null, null, null,
                List.of(inst1, inst2), null, null, null, null, null);
        assertFails(props, "Duplicate instrument id: 1");
    }

    @Test
    void should_fail_when_duplicateInstrumentSymbols() {
        var inst1 = new MarketProperties.InstrumentConfig(
                1, "AAPL", 1, null, null, null, null, null, null, null, 0, null, null, null);
        var inst2 = new MarketProperties.InstrumentConfig(
                2, "AAPL", 1, null, null, null, null, null, null, null, 0, null, null, null);
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, validMatching(), null,
                validMarketData(), null, inProcess(), null, null, noPersistence(),
                null, null, null, validLease(), null, null, null, null, null, null,
                List.of(inst1, inst2), null, null, null, null, null);
        assertFails(props, "Duplicate instrument symbol: AAPL");
    }

    // ------------------------------------------------------------------
    // Feature 033 — instrument-group validation
    // ------------------------------------------------------------------

    @Test
    void should_fail_when_duplicateGroupIds() {
        var g1 = new MarketProperties.InstrumentGroups.GroupConfig(
                "G1", "Group 1", null, null, null, null, null, null);
        var g2 = new MarketProperties.InstrumentGroups.GroupConfig(
                "G1", "Group 1 again", null, null, null, null, null, null);
        var ig = new MarketProperties.InstrumentGroups(null, null, List.of(g1, g2));
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, validMatching(), null,
                validMarketData(), null, inProcess(), null, null, noPersistence(),
                null, null, null, validLease(), null, null, null, null, null, null,
                null, null, null, null, ig, null);
        assertFails(props, "Duplicate instrument-group id: G1");
    }

    @Test
    void should_fail_when_blankGroupName() {
        var g = new MarketProperties.InstrumentGroups.GroupConfig(
                "G1", "", null, null, null, null, null, null);
        var ig = new MarketProperties.InstrumentGroups(null, null, List.of(g));
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, validMatching(), null,
                validMarketData(), null, inProcess(), null, null, noPersistence(),
                null, null, null, validLease(), null, null, null, null, null, null,
                null, null, null, null, ig, null);
        assertFails(props, "name must not be blank");
    }

    @Test
    void should_fail_when_instrumentReferencesUnknownGroup() {
        var inst = new MarketProperties.InstrumentConfig(
                1, "AAPL", 1, null, null, null, null, null, null, null, 0, null, null,
                "UNKNOWN_GROUP");
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, validMatching(), null,
                validMarketData(), null, inProcess(), null, null, noPersistence(),
                null, null, null, validLease(), null, null, null, null, null, null,
                List.of(inst), null, null, null, null, null);
        assertFails(props, "references unknown group: UNKNOWN_GROUP");
    }

    @Test
    void should_pass_when_instrumentInDeclaredGroup() {
        var g = new MarketProperties.InstrumentGroups.GroupConfig(
                "US_LC", "US Large Cap", null, null, null, null, null, null);
        var ig = new MarketProperties.InstrumentGroups(null, null, List.of(g));
        var inst = new MarketProperties.InstrumentConfig(
                1, "AAPL", 1, null, null, null, null, null, null, null, 0, null, null,
                "US_LC");
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, validMatching(), null,
                validMarketData(), null, inProcess(), null, null, noPersistence(),
                null, null, null, validLease(), null, null, null, null, null, null,
                List.of(inst), null, null, null, ig, null);
        assertValidates(props);
    }

    @Test
    void should_fail_when_perInstrumentRfqWindowIsZero() {
        var rfq = new MarketProperties.InstrumentConfig.RfqInstrumentConfig(
                List.of(), java.time.Duration.ZERO);
        var inst = new MarketProperties.InstrumentConfig(
                1, "AAPL", 1, null, null, null, null, null, null, null, 0, null, rfq,
                null);
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, validMatching(), null,
                validMarketData(), null, inProcess(), null, null, noPersistence(),
                null, null, null, validLease(), null, null, null, null, null, null,
                List.of(inst), null, null, null, null, null);
        assertFails(props, "rfq.quote-window must be a positive duration");
    }

    @Test
    void should_fail_when_perInstrumentRfqWindowIsNegative() {
        var rfq = new MarketProperties.InstrumentConfig.RfqInstrumentConfig(
                List.of(), java.time.Duration.ofSeconds(-5));
        var inst = new MarketProperties.InstrumentConfig(
                1, "AAPL", 1, null, null, null, null, null, null, null, 0, null, rfq,
                null);
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, validMatching(), null,
                validMarketData(), null, inProcess(), null, null, noPersistence(),
                null, null, null, validLease(), null, null, null, null, null, null,
                List.of(inst), null, null, null, null, null);
        assertFails(props, "rfq.quote-window must be a positive duration");
    }

    @Test
    void should_pass_when_perInstrumentRfqWindowIsPositive() {
        var rfq = new MarketProperties.InstrumentConfig.RfqInstrumentConfig(
                List.of(), java.time.Duration.ofSeconds(10));
        var inst = new MarketProperties.InstrumentConfig(
                1, "AAPL", 1, null, null, null, null, null, null, null, 0, null, rfq,
                null);
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, validMatching(), null,
                validMarketData(), null, inProcess(), null, null, noPersistence(),
                null, null, null, validLease(), null, null, null, null, null, null,
                List.of(inst), null, null, null, null, null);
        assertValidates(props);
    }

    @Test
    void should_pass_when_instrumentImplicitlyInDefault() {
        var inst = new MarketProperties.InstrumentConfig(
                1, "AAPL", 1, null, null, null, null, null, null, null, 0, null, null,
                null);
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, validMatching(), null,
                validMarketData(), null, inProcess(), null, null, noPersistence(),
                null, null, null, validLease(), null, null, null, null, null, null,
                List.of(inst), null, null, null, null, null);
        assertValidates(props);
    }

    @Test
    void should_fail_when_duplicateSessions() {
        var sess1 = new MarketProperties.SessionConfig("MARKET", "TRADER1", 30, false, null, null);
        var sess2 = new MarketProperties.SessionConfig("MARKET", "TRADER1", 30, false, null, null);
        var sessions = new MarketProperties.Sessions(
                MarketProperties.Sessions.HeartbeatPolicy.SERVER_WINS,
                MarketProperties.Sessions.SeqNumResetPolicy.CONTINUE,
                MarketProperties.Sessions.DoubleLogonPolicy.REJECT_NEW,
                10, 3, 60, 300,
                "MARKET",
                List.of(sess1, sess2));
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, validMatching(), null,
                validMarketData(), null, inProcess(), null, null, noPersistence(),
                sessions, null, null, validLease(), null, null, null, null, null, null,
                null, null, null, null, null, null);
        assertFails(props, "Duplicate session: MARKET:TRADER1");
    }

    @Test
    void should_fail_when_rfqEnabled_withZeroMaxConcurrentRfqs() {
        var rfq = new MarketProperties.Rfq(
                true, 0, 5, null, null, null, null, null, 30, false);
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, validMatching(), null,
                validMarketData(), null, inProcess(), null, null, noPersistence(),
                null, null, rfq, validLease(), null, null, null, null, null, null, null, null, null, null, null, null);
        assertFails(props, "rfq.max-concurrent-rfqs must be >= 1");
    }

    @Test
    void should_fail_when_priceBandEnabled_withZeroWidthBps() {
        var priceBand = new MarketProperties.PreTrade.PriceBand(
                true, MarketProperties.PreTrade.PriceBand.PriceBandReference.LAST_TRADE, 0);
        var preTrade = new MarketProperties.PreTrade(1000, priceBand, null);
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, validMatching(), null,
                validMarketData(), preTrade, inProcess(), null, null, noPersistence(),
                null, null, null, validLease(), null, null, null, null, null, null, null, null, null, null, null, null);
        assertFails(props, "Price band width-bps must be >= 1");
    }

    @Test
    void should_collectMultipleErrors_when_multipleValidationsFail() {
        var matching = new MarketProperties.Matching(
                0, // thread-count 0 — error
                MarketProperties.Matching.CancelReplacePriority.RESET_ON_ANY_CHANGE,
                MarketProperties.Matching.SelfMatchPrevention.NONE,
                MarketProperties.Matching.MarketOrderNoLiquidity.CANCEL,
                MarketProperties.Matching.MarketOrderPriceProtection.NONE,
                null, 1000,
                MarketProperties.Matching.PoolExhaustionPolicy.REJECT,
                0, // price-level-cap 0 — error
                MarketProperties.Matching.StopTriggerMode.DEFERRED,
                10, 5, 10, null, null);
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, matching, null,
                validMarketData(), null, inProcess(), null, null, noPersistence(),
                null, null, null, validLease(), null, null, null, null, null, null, null, null, null, null, null, null);
        assertThatThrownBy(new MarketConfigValidator(props, newInMemoryConfigService(),
                resolveFeatureSet(props), new FeatureSetValidator(), null)
                ::afterSingletonsInstantiated)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("matching.thread-count must be >= 1")
                .hasMessageContaining("max-price-levels-per-instrument must be >= 1");
    }

    @Test
    void should_fail_when_jdbcSource_withoutDatasourceUrl() {
        var config = new MarketProperties.ConfigSource(
                MarketProperties.ConfigSource.Source.JDBC,
                new MarketProperties.DatasourceConfig(null, null, null));
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, config, validMatching(), null,
                validMarketData(), null, inProcess(), null, null, noPersistence(),
                null, null, null, validLease(), null, null, null, null, null, null, null, null, null, null, null, null);
        assertFails(props, "datasource.url is required when config.source=JDBC");
    }

    @Test
    void should_fail_when_persistenceEnabled_withMissingPaths() {
        var persistence = new MarketProperties.Persistence(
                true, 60, null, null, null); // missing paths
        // also need non-A topology to avoid persistence-not-supported-in-A error
        var transport = new MarketProperties.TransportConfig(
                MarketProperties.TransportConfig.TransportType.SOCKET,
                "localhost", 7001, "localhost", 7002, 4096, 4096);
        var lease = new MarketProperties.Lease(
                MarketProperties.Lease.LeaseType.ETCD,
                30, 5,
                new MarketProperties.Lease.EtcdConfig(List.of("localhost:2379")));
        var props = new MarketProperties(
                MarketProperties.Topology.MULTI_PROCESS_LOCAL, null, validMatching(), null,
                validMarketData(), null, transport, null, null, persistence,
                null, null, null, lease, null, null, null, null, null, null, null, null, null, null, null, null);
        assertFails(props, "persistence paths");
    }

    @Test
    void should_fail_when_referencePriceFileStore_withoutFilePath() {
        var refPrice = new MarketProperties.SessionStore.ReferencePrice(
                MarketProperties.SessionStore.ReferencePrice.ReferencePriceStoreType.FILE, null);
        var sessionStore = new MarketProperties.SessionStore(
                MarketProperties.SessionStore.StoreType.MEMORY, null, null, refPrice);
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, validMatching(), null,
                validMarketData(), null, inProcess(), null, null, noPersistence(),
                null, sessionStore, null, validLease(), null, null, null, null, null, null,
                null, null, null, null, null, null);
        assertFails(props, "reference-price.file-path is required");
    }

    @Test
    void should_fail_when_poolSizeSmallerThanMaxRestingOrders() {
        var matching = new MarketProperties.Matching(
                1,
                MarketProperties.Matching.CancelReplacePriority.RESET_ON_ANY_CHANGE,
                MarketProperties.Matching.SelfMatchPrevention.NONE,
                MarketProperties.Matching.MarketOrderNoLiquidity.CANCEL,
                MarketProperties.Matching.MarketOrderPriceProtection.NONE,
                null,
                100, // pool size
                MarketProperties.Matching.PoolExhaustionPolicy.REJECT,
                100,
                MarketProperties.Matching.StopTriggerMode.DEFERRED,
                10, 5, 10, null, null);
        var preTrade = new MarketProperties.PreTrade(200, null, null); // max-resting > pool
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, matching, null,
                validMarketData(), preTrade, inProcess(), null, null, noPersistence(),
                null, null, null, validLease(), null, null, null, null, null, null, null, null, null, null, null, null);
        assertFails(props, "order-state-pool-size must be >= max-resting-orders");
    }

    @Test
    void should_fail_when_topologyA_withHighPerfTransport() {
        var transport = new MarketProperties.TransportConfig(
                MarketProperties.TransportConfig.TransportType.HIGH_PERF,
                null, 0, null, 0, 4096, 4096);
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, validMatching(), null,
                validMarketData(), null, transport, null, null, noPersistence(),
                null, null, null, validLease(), null, null, null, null, null, null, null, null, null, null, null, null);
        assertFails(props, "Topology A requires transport.type=IN_PROCESS");
    }

    @Test
    void should_fail_when_topologyBC_withInProcessTransport() {
        var lease = new MarketProperties.Lease(
                MarketProperties.Lease.LeaseType.ETCD,
                30, 5,
                new MarketProperties.Lease.EtcdConfig(java.util.List.of("localhost:2379")));
        var persistence = new MarketProperties.Persistence(
                true, 60, "/tmp/cmd", "/tmp/evt", "/tmp/snap");
        var props = new MarketProperties(
                MarketProperties.Topology.MULTI_PROCESS_LOCAL, null, validMatching(), null,
                validMarketData(), null, inProcess(), null, null, persistence,
                null, null, null, lease, null, null, null, null, null, null, null, null, null, null, null, null);
        assertFails(props, "Topology B/C requires transport.type=SOCKET or HIGH_PERF");
    }

    @Test
    void should_fail_when_topologyBC_withPersistenceDisabled() {
        var transport = new MarketProperties.TransportConfig(
                MarketProperties.TransportConfig.TransportType.SOCKET,
                "localhost", 7001, "localhost", 7002, 4096, 4096);
        var lease = new MarketProperties.Lease(
                MarketProperties.Lease.LeaseType.ETCD,
                30, 5,
                new MarketProperties.Lease.EtcdConfig(java.util.List.of("localhost:2379")));
        var props = new MarketProperties(
                MarketProperties.Topology.MULTI_PROCESS_LOCAL, null, validMatching(), null,
                validMarketData(), null, transport, null, null, noPersistence(),
                null, null, null, lease, null, null, null, null, null, null, null, null, null, null, null, null);
        assertFails(props, "Persistence must be enabled in Topology B/C");
    }

    @Test
    void should_fail_when_highPerf_withTextCodec() {
        var transport = new MarketProperties.TransportConfig(
                MarketProperties.TransportConfig.TransportType.HIGH_PERF,
                "localhost", 7001, "localhost", 7002, 4096, 4096);
        var codecConfig = new MarketProperties.CodecConfig(
                MarketProperties.CodecConfig.CodecType.TEXT);
        var lease = new MarketProperties.Lease(
                MarketProperties.Lease.LeaseType.ETCD,
                30, 5,
                new MarketProperties.Lease.EtcdConfig(java.util.List.of("localhost:2379")));
        var persistence = new MarketProperties.Persistence(
                true, 60, "/tmp/cmd", "/tmp/evt", "/tmp/snap");
        var props = new MarketProperties(
                MarketProperties.Topology.MULTI_PROCESS_LOCAL, null, validMatching(), null,
                validMarketData(), null, transport, codecConfig, null, persistence,
                null, null, null, lease, null, null, null, null, null, null, null, null, null, null, null, null);
        assertFails(props, "TEXT codec is not compatible with HIGH_PERF transport");
    }

    @Test
    void should_pass_when_highPerf_withSbeCodec() {
        var transport = new MarketProperties.TransportConfig(
                MarketProperties.TransportConfig.TransportType.HIGH_PERF,
                "localhost", 7001, "localhost", 7002, 4096, 4096);
        var codecConfig = new MarketProperties.CodecConfig(
                MarketProperties.CodecConfig.CodecType.SBE);
        var lease = new MarketProperties.Lease(
                MarketProperties.Lease.LeaseType.ETCD,
                30, 5,
                new MarketProperties.Lease.EtcdConfig(java.util.List.of("localhost:2379")));
        var persistence = new MarketProperties.Persistence(
                true, 60, "/tmp/cmd", "/tmp/evt", "/tmp/snap");
        var quiescence = new MarketProperties.Quiescence(5, 0, 0);
        var props = new MarketProperties(
                MarketProperties.Topology.MULTI_PROCESS_LOCAL, null, validMatching(), null,
                validMarketData(), null, transport, codecConfig, null, persistence,
                null, null, null, lease, null, null, null, null, null, null, null, null, null, quiescence, null, null);
        assertValidates(props);
    }

    @Test
    void should_fail_when_collarEnabled_andWidthBpsNegative() {
        var collar = new MarketProperties.Matching.MarketOrderCollar(
                MarketProperties.Matching.MarketOrderCollar.CollarReference.LAST_TRADE, -1);
        var matching = new MarketProperties.Matching(
                1,
                MarketProperties.Matching.CancelReplacePriority.RESET_ON_ANY_CHANGE,
                MarketProperties.Matching.SelfMatchPrevention.NONE,
                MarketProperties.Matching.MarketOrderNoLiquidity.CANCEL,
                MarketProperties.Matching.MarketOrderPriceProtection.COLLAR,
                collar,
                1000,
                MarketProperties.Matching.PoolExhaustionPolicy.REJECT,
                100,
                MarketProperties.Matching.StopTriggerMode.DEFERRED,
                10,
                5,
                10,
                null, null);
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, matching, null,
                validMarketData(), null, inProcess(), null, null, noPersistence(),
                null, null, null, validLease(), null, null, null, null, null, null, null, null, null, null, null, null);
        assertFails(props, "Collar width-bps must be >= 1");
    }

    @Test
    void should_pass_when_collarEnabled_andWidthBpsOne() {
        var collar = new MarketProperties.Matching.MarketOrderCollar(
                MarketProperties.Matching.MarketOrderCollar.CollarReference.LAST_TRADE, 1);
        var matching = new MarketProperties.Matching(
                1,
                MarketProperties.Matching.CancelReplacePriority.RESET_ON_ANY_CHANGE,
                MarketProperties.Matching.SelfMatchPrevention.NONE,
                MarketProperties.Matching.MarketOrderNoLiquidity.CANCEL,
                MarketProperties.Matching.MarketOrderPriceProtection.COLLAR,
                collar,
                1000,
                MarketProperties.Matching.PoolExhaustionPolicy.REJECT,
                100,
                MarketProperties.Matching.StopTriggerMode.DEFERRED,
                10,
                5,
                10,
                null, null);
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, matching, null,
                validMarketData(), null, inProcess(), null, null, noPersistence(),
                null, null, null, validLease(), null, null, null, null, null, null, null, null, null, null, null, null);
        assertValidates(props);
    }

    @Test
    void should_pass_when_poolSizeEqualsMaxRestingOrders() {
        var matching = new MarketProperties.Matching(
                1,
                MarketProperties.Matching.CancelReplacePriority.RESET_ON_ANY_CHANGE,
                MarketProperties.Matching.SelfMatchPrevention.NONE,
                MarketProperties.Matching.MarketOrderNoLiquidity.CANCEL,
                MarketProperties.Matching.MarketOrderPriceProtection.NONE,
                null,
                100, // pool size equals max-resting
                MarketProperties.Matching.PoolExhaustionPolicy.REJECT,
                100,
                MarketProperties.Matching.StopTriggerMode.DEFERRED,
                10, 5, 10, null, null);
        var preTrade = new MarketProperties.PreTrade(100, null, null);
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, matching, null,
                validMarketData(), preTrade, inProcess(), null, null, noPersistence(),
                null, null, null, validLease(), null, null, null, null, null, null, null, null, null, null, null, null);
        assertValidates(props);
    }

    @Test
    void should_pass_when_referencePriceFile_andPathPresent() {
        var refPrice = new MarketProperties.SessionStore.ReferencePrice(
                MarketProperties.SessionStore.ReferencePrice.ReferencePriceStoreType.FILE, "/tmp/ref.dat");
        var sessionStore = new MarketProperties.SessionStore(
                MarketProperties.SessionStore.StoreType.MEMORY, null, null, refPrice);
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, validMatching(), null,
                validMarketData(), null, inProcess(), null, null, noPersistence(),
                null, sessionStore, null, validLease(), null, null, null, null, null, null,
                null, null, null, null, null, null);
        assertValidates(props);
    }

    @Test
    void should_fail_when_topologyBC_andEtcdEndpointsEmpty() {
        var transport = new MarketProperties.TransportConfig(
                MarketProperties.TransportConfig.TransportType.SOCKET,
                "localhost", 7001, "localhost", 7002, 4096, 4096);
        var persistence = new MarketProperties.Persistence(
                true, 60, "/tmp/cmd", "/tmp/evt", "/tmp/snap");
        var lease = new MarketProperties.Lease(
                MarketProperties.Lease.LeaseType.ETCD,
                30, 5,
                new MarketProperties.Lease.EtcdConfig(java.util.List.of()));
        var props = new MarketProperties(
                MarketProperties.Topology.MULTI_PROCESS_LOCAL, null, validMatching(), null,
                validMarketData(), null, transport, null, null, persistence,
                null, null, null, lease, null, null, null, null, null, null, null, null, null, null, null, null);
        assertFails(props, "lease.etcd.endpoints required for Topology B/C");
    }

    @Test
    void should_fail_when_heartbeatIntervalTooLarge() {
        // heartbeat=10, ttl=20 => heartbeat >= ttl/2 (10 >= 10) => fail
        var lease = new MarketProperties.Lease(
                MarketProperties.Lease.LeaseType.IN_MEMORY, 20, 10, null);
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, validMatching(), null,
                validMarketData(), null, inProcess(), null, null, noPersistence(),
                null, null, null, lease, null, null, null, null, null, null, null, null, null, null, null, null);
        assertFails(props, "lease heartbeat-interval must be < ttl / 2");
    }

    @Test
    void should_fail_when_stopTriggerDeferred_withZeroBatchSize() {
        var matching = new MarketProperties.Matching(
                1,
                MarketProperties.Matching.CancelReplacePriority.RESET_ON_ANY_CHANGE,
                MarketProperties.Matching.SelfMatchPrevention.NONE,
                MarketProperties.Matching.MarketOrderNoLiquidity.CANCEL,
                MarketProperties.Matching.MarketOrderPriceProtection.NONE,
                null,
                1000,
                MarketProperties.Matching.PoolExhaustionPolicy.REJECT,
                100,
                MarketProperties.Matching.StopTriggerMode.DEFERRED,
                0, // batch-size = 0 — error
                5, 10, null, null);
        var props = new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS, null, matching, null,
                validMarketData(), null, inProcess(), null, null, noPersistence(),
                null, null, null, validLease(), null, null, null, null, null, null, null, null, null, null, null, null);
        assertFails(props, "stop-trigger-batch-size must be >= 1");
    }

    /// -------------------------------------------------------------------------
    /// Feature 026 Phase 4 — incremental config + subscription cap validation
    /// -------------------------------------------------------------------------

    @SuppressWarnings("NullAway")
    private static MarketProperties.MarketData marketDataWithIncremental(
            final MarketProperties.MarketData.Incremental inc) {
        return new MarketProperties.MarketData(
                0, 5, 1, 256, 4096, List.of(), 256, null, inc);
    }

    private static MarketProperties.MarketData marketDataWithLimit(
            final @Nullable Integer maxSubscriptionsPerSession) {
        return new MarketProperties.MarketData(
                0, 5, 1, 256, 4096, List.of(), 256, null, null,
                maxSubscriptionsPerSession);
    }

    @SuppressWarnings("NullAway")
    private static MarketProperties topologyAWith(final MarketProperties.MarketData md) {
        return new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS,
                null, validMatching(), null, md, null,
                inProcess(), null, null, noPersistence(),
                null, null, null, validLease(), null, null, null, null,
                null, null, null, null, null, null, null, null);
    }

    @Test
    void should_pass_when_incrementalEnabled_withValidConfig() {
        var inc = new MarketProperties.MarketData.Incremental(
                /*enabled=*/true, /*maxDeltaEntries=*/32,
                /*deltaBufferSize=*/0, /*relayDeltaQueueCapacity=*/64);
        assertValidates(topologyAWith(marketDataWithIncremental(inc)));
    }

    @Test
    void should_fail_when_incrementalEnabled_withZeroMaxDeltaEntries() {
        var inc = new MarketProperties.MarketData.Incremental(
                true, 0, 0, 64);
        assertFails(topologyAWith(marketDataWithIncremental(inc)),
                "market-data.incremental.max-delta-entries must be >= 1");
    }

    @Test
    void should_fail_when_incrementalEnabled_withNegativeDeltaBufferSize() {
        var inc = new MarketProperties.MarketData.Incremental(
                true, 32, -1, 64);
        assertFails(topologyAWith(marketDataWithIncremental(inc)),
                "market-data.incremental.delta-buffer-size must be >= 0");
    }

    @Test
    void should_fail_when_incrementalEnabled_withDeltaBufferSizeBelowMinimum() {
        // max-delta-entries=32, ORDER_COUNT disabled → minimum = 20 + 32*20 = 660
        var inc = new MarketProperties.MarketData.Incremental(
                true, 32, /*deltaBufferSize=*/100, 64);
        assertFails(topologyAWith(marketDataWithIncremental(inc)),
                "below the computed minimum (660 bytes for max-delta-entries=32");
    }

    @Test
    void should_fail_when_incrementalEnabled_withZeroRelayQueueCapacity() {
        var inc = new MarketProperties.MarketData.Incremental(
                true, 32, 0, 0);
        assertFails(topologyAWith(marketDataWithIncremental(inc)),
                "market-data.incremental.relay-delta-queue-capacity must be >= 1");
    }

    @Test
    void should_skip_incrementalValidation_whenDisabled() {
        // enabled=false: any maxDeltaEntries / buffer-size value is ignored.
        var inc = new MarketProperties.MarketData.Incremental(
                false, 0, -1, 0);
        assertValidates(topologyAWith(marketDataWithIncremental(inc)));
    }

    @Test
    void should_pass_when_subscriptionLimitUnconfigured() {
        assertValidates(topologyAWith(marketDataWithLimit(null)));
    }

    @Test
    void should_pass_when_subscriptionLimitPositive() {
        assertValidates(topologyAWith(marketDataWithLimit(10)));
    }

    @Test
    void should_fail_when_subscriptionLimitZero() {
        assertFails(topologyAWith(marketDataWithLimit(0)),
                "market-data.max-subscriptions-per-session must be >= 1");
    }

    @Test
    void should_fail_when_subscriptionLimitNegative() {
        assertFails(topologyAWith(marketDataWithLimit(-5)),
                "market-data.max-subscriptions-per-session must be >= 1");
    }

    private static MarketProperties.MarketData marketDataWithSymbolLimit(
            final @Nullable Integer maxSymbolsPerRequest) {
        return new MarketProperties.MarketData(
                0, 5, 1, 256, 4096, List.of(), 256, null, null, null,
                maxSymbolsPerRequest);
    }

    @Test
    void should_pass_when_maxSymbolsPerRequestUnconfigured() {
        assertValidates(topologyAWith(marketDataWithSymbolLimit(null)));
    }

    @Test
    void should_pass_when_maxSymbolsPerRequestPositive() {
        assertValidates(topologyAWith(marketDataWithSymbolLimit(16)));
    }

    @Test
    void should_fail_when_maxSymbolsPerRequestZero() {
        assertFails(topologyAWith(marketDataWithSymbolLimit(0)),
                "market-data.max-symbols-per-request must be >= 1");
    }

    @Test
    void should_fail_when_maxSymbolsPerRequestNegative() {
        assertFails(topologyAWith(marketDataWithSymbolLimit(-3)),
                "market-data.max-symbols-per-request must be >= 1");
    }

    /// -------------------------------------------------------------------------
    /// Feature 014 / T-0003 — quiescence config validation
    /// -------------------------------------------------------------------------

    @SuppressWarnings("NullAway")
    private static MarketProperties topologyBWith(
            final MarketProperties.@org.jspecify.annotations.Nullable Quiescence quiescence) {
        var transport = new MarketProperties.TransportConfig(
                MarketProperties.TransportConfig.TransportType.SOCKET,
                "localhost", 7001, "localhost", 7002, 4096, 4096);
        var lease = new MarketProperties.Lease(
                MarketProperties.Lease.LeaseType.ETCD,
                30, 5,
                new MarketProperties.Lease.EtcdConfig(java.util.List.of("localhost:2379")));
        var persistence = new MarketProperties.Persistence(
                true, 60, "/tmp/cmd", "/tmp/evt", "/tmp/snap");
        return new MarketProperties(
                MarketProperties.Topology.MULTI_PROCESS_LOCAL, null, validMatching(), null,
                validMarketData(), null, transport, null, null, persistence,
                null, null, null, lease, null, null, null, null, null, null, null, null, null,
                quiescence, null, null);
    }

    @Test
    void should_fail_when_topologyBC_andQuiescenceNull() {
        assertFails(topologyBWith(null),
                "quiescence.min-quiet-seconds is required in Topology B/C");
    }

    @Test
    void should_fail_when_topologyBC_andMinQuietSecondsZero() {
        assertFails(topologyBWith(new MarketProperties.Quiescence(0, 0, 0)),
                "quiescence.min-quiet-seconds is required in Topology B/C");
    }

    @Test
    void should_pass_when_topologyBC_andQuiescenceValid() {
        assertValidates(topologyBWith(new MarketProperties.Quiescence(5, 30, 30)));
    }

    @Test
    void should_pass_when_topologyA_andQuiescenceNull() {
        assertValidates(topologyA());
    }
}
