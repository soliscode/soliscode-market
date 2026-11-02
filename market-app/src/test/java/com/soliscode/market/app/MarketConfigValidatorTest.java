package com.soliscode.market.app;

import java.util.List;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.app.config.AdminProperties;
import com.soliscode.market.app.config.CodecProperties;
import com.soliscode.market.app.config.ConfigSourceProperties;
import com.soliscode.market.app.config.DropCopyProperties;
import com.soliscode.market.app.config.FeatureSetValidator;
import com.soliscode.market.app.config.InstrumentGroupsProperties;
import com.soliscode.market.app.config.InstrumentsProperties;
import com.soliscode.market.app.config.LeaseProperties;
import com.soliscode.market.app.config.MarketDataProperties;
import com.soliscode.market.app.config.MatchingProperties;
import com.soliscode.market.app.config.PersistenceProperties;
import com.soliscode.market.app.config.PreTradeProperties;
import com.soliscode.market.app.config.QuiescenceProperties;
import com.soliscode.market.app.config.RfqProperties;
import com.soliscode.market.app.config.SessionStoreProperties;
import com.soliscode.market.app.config.SessionsProperties;
import com.soliscode.market.app.config.TopologyProperties;
import com.soliscode.market.app.config.TradingScheduleProperties;
import com.soliscode.market.app.config.TransportProperties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for MarketConfigValidator validation rules.
/// Tests construct the per-subsystem properties records directly
/// (no Spring context needed) — T-0145 replacement for the old
/// monolithic `MarketProperties` fixtures.
@Tag("unit")
class MarketConfigValidatorTest {

    /// -------------------------------------------------------------------------
    /// Helpers to build minimal valid Topology A props
    /// -------------------------------------------------------------------------

    @SuppressWarnings("NullAway")
    private static TransportProperties inProcess() {
        return new TransportProperties(
                TransportProperties.TransportType.IN_PROCESS,
                null, 0, null, 0, 4096, 4096);
    }

    @SuppressWarnings("NullAway")
    private static TransportProperties socketTransport() {
        return new TransportProperties(
                TransportProperties.TransportType.SOCKET,
                "localhost", 7001, "localhost", 7002, 4096, 4096);
    }

    @SuppressWarnings("NullAway")
    private static PersistenceProperties noPersistence() {
        return new PersistenceProperties(false, 0, null, null, null);
    }

    private static PersistenceProperties validPersistence() {
        return new PersistenceProperties(
                true, 60, "/tmp/cmd", "/tmp/evt", "/tmp/snap");
    }

    @SuppressWarnings("NullAway")
    private static LeaseProperties validLease() {
        return new LeaseProperties(
                LeaseProperties.LeaseType.IN_MEMORY,
                30, 5, null);
    }

    private static LeaseProperties etcdLease() {
        return new LeaseProperties(
                LeaseProperties.LeaseType.ETCD,
                30, 5,
                new LeaseProperties.EtcdConfig(List.of("localhost:2379")));
    }

    @SuppressWarnings("NullAway")
    private static MatchingProperties validMatching() {
        return MarketPropertiesStubs.defaultMatching();
    }

    @SuppressWarnings("NullAway")
    private static MatchingProperties matching(
            final @Nullable Integer threadCount,
            final @Nullable Integer orderStatePoolSize,
            final @Nullable Integer maxPriceLevels,
            final int stopTriggerBatchSize,
            final MatchingProperties.@Nullable MarketOrderCollar collar,
            final MatchingProperties.MarketOrderPriceProtection protection) {
        return new MatchingProperties(
                threadCount,
                MatchingProperties.CancelReplacePriority.RESET_ON_ANY_CHANGE,
                MatchingProperties.SelfMatchPrevention.NONE,
                MatchingProperties.MarketOrderNoLiquidity.CANCEL,
                protection,
                collar,
                orderStatePoolSize,
                MatchingProperties.PoolExhaustionPolicy.REJECT,
                maxPriceLevels,
                null,
                MatchingProperties.StopTriggerMode.DEFERRED,
                stopTriggerBatchSize,
                5, 10, null, null, null, null, null, null, null, null);
    }

    @SuppressWarnings("NullAway")
    private static MarketDataProperties validMarketData() {
        return new MarketDataProperties(
                0, 5, 1, 256, 4096, List.of(), 256, null);
    }

    /// Mutable per-subsystem fixture; defaults form a valid Topology A
    /// configuration. Tests override individual roots before validating.
    @SuppressWarnings("NullAway")
    private static final class Cfg {
        private @Nullable MarketTopology topology = MarketTopology.SINGLE_PROCESS;
        private TransportProperties transport = inProcess();
        private CodecProperties codec = new CodecProperties(null);
        private MatchingProperties matching = validMatching();
        private MarketDataProperties marketData = validMarketData();
        private PreTradeProperties preTrade = new PreTradeProperties(0, null, null, null, null, null);
        private SessionStoreProperties sessionStore =
                new SessionStoreProperties(null, null, null, null);
        private SessionsProperties sessions = new SessionsProperties(
                null, null, null, 0, 0, 0, 0, null, null);
        private PersistenceProperties persistence = noPersistence();
        private ConfigSourceProperties configSource = new ConfigSourceProperties(null, null);
        private LeaseProperties lease = validLease();
        private InstrumentsProperties instruments = new InstrumentsProperties(null);
        private TradingScheduleProperties tradingSchedule = new TradingScheduleProperties(
                null, null, null, null, null, null, null, null, null, null);
        private RfqProperties rfq = new RfqProperties(
                false, 0, 0, null, null, null, null, null, 0, false);
        private AdminProperties admin = new AdminProperties(
                false, null, null, null, 0, null);
        private DropCopyProperties dropCopy = new DropCopyProperties(false, 0, 0, null);
        private QuiescenceProperties quiescence = new QuiescenceProperties(0, 0, 0);
        private InstrumentGroupsProperties instrumentGroups =
                new InstrumentGroupsProperties(null, null, null);
        private org.springframework.core.env.@Nullable Environment environment;

        /// Switches the fixture to a valid Topology B shape (socket
        /// transport, etcd lease, persistence enabled, quiescence set).
        private Cfg topologyB() {
            topology = MarketTopology.MULTI_PROCESS_LOCAL;
            transport = socketTransport();
            lease = etcdLease();
            persistence = validPersistence();
            quiescence = new QuiescenceProperties(5, 0, 0);
            return this;
        }

        private MarketConfigValidator validator() {
            return new MarketConfigValidator(
                    new TopologyProperties(topology),
                    transport, codec, matching, marketData, preTrade,
                    sessionStore, sessions, persistence, configSource,
                    lease, instruments, tradingSchedule, admin, dropCopy, quiescence,
                    instrumentGroups,
                    new com.soliscode.market.refdata.InMemorySystemConfigService(),
                    MarketFeatureSet.empty(), new FeatureSetValidator(),
                    environment);
        }
    }

    private static org.springframework.core.env.Environment environment(final String key, final String value) {
        org.springframework.core.env.StandardEnvironment env = new org.springframework.core.env.StandardEnvironment();
        env.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("test",
                java.util.Map.of(key, value)));
        return env;
    }

    private void assertValidates(final Cfg cfg) {
        assertThatCode(cfg.validator()::afterSingletonsInstantiated)
                .doesNotThrowAnyException();
    }

    private void assertFails(final Cfg cfg, final String messageFragment) {
        assertThatThrownBy(cfg.validator()::afterSingletonsInstantiated)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(messageFragment);
    }

    /// -------------------------------------------------------------------------
    /// Tests
    /// -------------------------------------------------------------------------

    /// T-0253: an unknown settlement mode stops the venue, naming its key, whether or not
    /// settlement is configured.
    @Test
    void anUnknownSettlementMode_isRefused_namingTheKey() {
        Cfg venue = new Cfg();
        venue.environment = environment("market.eod.settlement-mode", "WEEKLY");
        assertFails(venue, "market.eod.settlement-mode: 'WEEKLY' is not EOD_BATCH or CONTINUOUS");

        Cfg instrument = new Cfg();
        instrument.instruments = new InstrumentsProperties(java.util.List.of(new InstrumentsProperties.InstrumentConfig(
                1, "AAPL", 1, null, null, null, null, null, null, null, 0, null, null, null, null,
                new InstrumentsProperties.InstrumentConfig.EodInstrument(2, "ROLLING"))));
        assertFails(instrument, "market.instruments[AAPL].eod.settlement-mode: 'ROLLING'");
    }

    /// T-0253: the continuous settlement scan's keys are retired; setting one stops the venue.
    @Test
    void theRetiredContinuousSettlementKeys_areRefused() {
        Cfg cfg = new Cfg();
        cfg.environment = environment("market.eod.continuous-settlement-enabled", "true");
        assertFails(cfg, "market.eod.continuous-settlement-enabled was retired by T-0253");

        Cfg modes = new Cfg();
        modes.environment = environment("market.eod.settlement-mode", "continuous");
        assertValidates(modes);
    }

    /// T-0248: `market.eod.trigger-mode` and `market.eod.reset-time` were never read and are retired;
    /// setting one stops the venue, naming it.
    @Test
    void theRetiredEndOfDayTriggerKeys_areRefused() {
        Cfg mode = new Cfg();
        mode.environment = environment("market.eod.trigger-mode", "ADMIN_CUT");
        assertFails(mode, "market.eod.trigger-mode was retired by T-0248");

        Cfg reset = new Cfg();
        reset.environment = environment("market.eod.reset-time", "18:00");
        assertFails(reset, "market.eod.reset-time was retired by T-0248");

        Cfg cut = new Cfg();
        cut.environment = environment("market.eod.admin-cut-time", "17:00");
        assertValidates(cut);
    }

    /// T-0304: Spring wires the RFQ settings' checks into start-up: a context holding the
    /// validator, with a retired RFQ key set, does not start.
    @Test
    void theRfqChecks_areWiredIntoStartUp() {
        Cfg cfg = new Cfg();
        try (var ctx = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            ctx.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                    "test", java.util.Map.of("market.rfq.fix-port", "9879")));
            ctx.registerBean(TopologyProperties.class, () -> new TopologyProperties(cfg.topology));
            ctx.registerBean(TransportProperties.class, () -> cfg.transport);
            ctx.registerBean(CodecProperties.class, () -> cfg.codec);
            ctx.registerBean(MatchingProperties.class, () -> cfg.matching);
            ctx.registerBean(MarketDataProperties.class, () -> cfg.marketData);
            ctx.registerBean(PreTradeProperties.class, () -> cfg.preTrade);
            ctx.registerBean(SessionStoreProperties.class, () -> cfg.sessionStore);
            ctx.registerBean(SessionsProperties.class, () -> cfg.sessions);
            ctx.registerBean(PersistenceProperties.class, () -> cfg.persistence);
            ctx.registerBean(ConfigSourceProperties.class, () -> cfg.configSource);
            ctx.registerBean(LeaseProperties.class, () -> cfg.lease);
            ctx.registerBean(InstrumentsProperties.class, () -> cfg.instruments);
            ctx.registerBean(TradingScheduleProperties.class, () -> cfg.tradingSchedule);
            ctx.registerBean(AdminProperties.class, () -> cfg.admin);
            ctx.registerBean(DropCopyProperties.class, () -> cfg.dropCopy);
            ctx.registerBean(QuiescenceProperties.class, () -> cfg.quiescence);
            ctx.registerBean(InstrumentGroupsProperties.class, () -> cfg.instrumentGroups);
            ctx.registerBean(RfqProperties.class, () -> cfg.rfq);
            ctx.registerBean(com.soliscode.market.api.SystemConfigService.class,
                    () -> new com.soliscode.market.refdata.InMemorySystemConfigService());
            ctx.registerBean(MarketFeatureSet.class, MarketFeatureSet::empty);
            ctx.registerBean(FeatureSetValidator.class, () -> new FeatureSetValidator());
            ctx.registerBean(MarketConfigValidator.class);

            assertThatThrownBy(ctx::refresh)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("market.rfq.fix-port was retired by ADR 047");
        }
    }

    @Test
    void should_pass_when_topologyA_withInProcessTransport() {
        assertValidates(new Cfg());
    }

    @Test
    void should_fail_when_topologyA_withSocketTransport() {
        Cfg cfg = new Cfg();
        cfg.transport = socketTransport();
        assertFails(cfg, "Topology A requires transport.type=IN_PROCESS");
    }

    @Test
    void should_fail_when_topologyA_withPersistenceEnabled() {
        Cfg cfg = new Cfg();
        cfg.persistence = validPersistence();
        assertFails(cfg, "Persistence is not supported in Topology A");
    }

    @Test
    void should_fail_when_collarWidthBpsIsZero() {
        Cfg cfg = new Cfg();
        cfg.matching = matching(1, 1000, 100, 10,
                new MatchingProperties.MarketOrderCollar(
                        MatchingProperties.MarketOrderCollar.CollarReference.LAST_TRADE, 0),
                MatchingProperties.MarketOrderPriceProtection.COLLAR);
        assertFails(cfg, "Collar width-bps must be >= 1");
    }

    @Test
    void should_fail_when_marketDataDepthIsZero() {
        Cfg cfg = new Cfg();
        cfg.marketData = new MarketDataProperties(
                0, 0, 1, 256, 4096, List.of(), 256, null);
        assertFails(cfg, "market-data.depth must be >= 1");
    }

    @Test
    void should_fail_when_matchingThreadCountIsZero() {
        Cfg cfg = new Cfg();
        cfg.matching = matching(0, 1000, 100, 10, null,
                MatchingProperties.MarketOrderPriceProtection.NONE);
        assertFails(cfg, "matching.thread-count must be >= 1");
    }

    @Test
    void should_fail_when_matchingThreadCountAboveOne() {
        // T-0202: every shard would consume the same inbound command queue (T-0203).
        Cfg cfg = new Cfg();
        cfg.matching = matching(2, 1000, 100, 10, null,
                MatchingProperties.MarketOrderPriceProtection.NONE);
        assertFails(cfg, "matching.thread-count must be 1");
    }

    @Test
    void should_fail_when_leaseTtlTooShort() {
        // heartbeat=5, ttl=9 => heartbeat >= ttl/2 (5 >= 4.5) => fail
        Cfg cfg = new Cfg();
        cfg.lease = new LeaseProperties(
                LeaseProperties.LeaseType.IN_MEMORY, 9, 5, null);
        assertFails(cfg, "lease heartbeat-interval must be < ttl / 2");
    }

    @Test
    void should_fail_when_leaseTtlLessThan2() {
        Cfg cfg = new Cfg();
        cfg.lease = new LeaseProperties(
                LeaseProperties.LeaseType.IN_MEMORY, 1, 0, null);
        assertFails(cfg, "lease heartbeat-interval must be < ttl / 2");
    }

    /// T-0338: a schedule given in part is checked with the venue's defaults for what it leaves out.
    @Test
    void should_pass_when_aScheduleIsGivenInPart() {
        Cfg cfg = new Cfg();
        cfg.instruments = boundInstruments(java.util.Map.of(
                "market.instruments[0].schedule.opening-uncross-time", "09:30:00",
                "market.instruments[0].schedule.open-time", "09:30:01"));
        assertValidates(cfg);
    }

    /// T-0338: a time given that the venue's defaults put out of order is named by its key.
    @Test
    void should_fail_when_aScheduleGivenInPartIsOutOfOrderWithTheDefaults() {
        Cfg cfg = new Cfg();
        cfg.instruments = boundInstruments(java.util.Map.of("market.instruments[0].schedule.open-time", "16:00"));
        assertFails(cfg, "market.instruments[MSFT].schedule.pre-close-time 15:55 is before the open"
                + " (left out, so the venue's default: opening-uncross-time, pre-close-time, closing-uncross-time,"
                + " post-close-end-time)");
    }

    /// The instruments as Spring binds them from YAML, which leaves an omitted schedule time null.
    private static InstrumentsProperties boundInstruments(final java.util.Map<String, String> schedule) {
        java.util.Map<String, String> props = new java.util.HashMap<>(schedule);
        props.put("market.instruments[0].id", "1");
        props.put("market.instruments[0].symbol", "MSFT");
        props.put("market.instruments[0].tick", "0.01");
        return new org.springframework.boot.context.properties.bind.Binder(
                new org.springframework.boot.context.properties.source.MapConfigurationPropertySource(props))
                .bind("market", InstrumentsProperties.class).get();
    }

    @Test
    void should_fail_when_duplicateInstrumentIds() {
        var inst1 = new InstrumentsProperties.InstrumentConfig(
                1, "AAPL", 1, null, null, null, null, null, null, null, 0, null, null, null);
        var inst2 = new InstrumentsProperties.InstrumentConfig(
                1, "MSFT", 1, null, null, null, null, null, null, null, 0, null, null, null);
        Cfg cfg = new Cfg();
        cfg.instruments = new InstrumentsProperties(List.of(inst1, inst2));
        assertFails(cfg, "Duplicate instrument id: 1");
    }

    @Test
    void should_fail_when_duplicateInstrumentSymbols() {
        var inst1 = new InstrumentsProperties.InstrumentConfig(
                1, "AAPL", 1, null, null, null, null, null, null, null, 0, null, null, null);
        var inst2 = new InstrumentsProperties.InstrumentConfig(
                2, "AAPL", 1, null, null, null, null, null, null, null, 0, null, null, null);
        Cfg cfg = new Cfg();
        cfg.instruments = new InstrumentsProperties(List.of(inst1, inst2));
        assertFails(cfg, "Duplicate instrument symbol: AAPL");
    }

    @Test
    void should_fail_when_aContractMultiplierIsBelowOne() {
        // T-0289: on an instrument and on a group.
        var inst = new InstrumentsProperties.InstrumentConfig(
                1, "UST10Y", 1, null, null, null, null, null, null, null, 0, null, null, null,
                null, null, null, com.soliscode.market.api.PriceBasis.PERCENT_OF_PAR, 0L);
        Cfg cfg = new Cfg();
        cfg.instruments = new InstrumentsProperties(List.of(inst));
        assertFails(cfg, "market.instruments[UST10Y].contract-multiplier must be 1 or more; got 0");
        var g = new InstrumentGroupsProperties.GroupConfig(
                "UST", "Treasuries", null, null, null, null, null, null,
                com.soliscode.market.api.PriceBasis.PERCENT_OF_PAR, -1L);
        Cfg groups = new Cfg();
        groups.instrumentGroups = new InstrumentGroupsProperties(null, null, List.of(g));
        assertFails(groups, "market.instrument-groups.groups[UST].contract-multiplier must be 1 or more; got -1");
    }

    /// T-0290 (ADR 046): an instrument at the venue's 9 decimals, its prices as decimals.
    @SuppressWarnings("NullAway")
    private static InstrumentsProperties.InstrumentConfig priced(final Integer tickSize, final Long minPrice,
            final Long maxPrice, final String tick, final String lowest, final String highest) {
        return new InstrumentsProperties.InstrumentConfig(1, "UST10Y", tickSize, minPrice, maxPrice, null, null,
                null, null, null, 0, null, null, null, null, null, null, null, null, tick, lowest, highest);
    }

    private static Cfg withInstrument(final InstrumentsProperties.InstrumentConfig inst) {
        Cfg cfg = new Cfg();
        cfg.instruments = new InstrumentsProperties(List.of(inst));
        return cfg;
    }

    @Test
    void theRetiredRawPriceKeys_areRefused_withTheDecimalToSet() {
        assertFails(withInstrument(priced(100, null, null, null, null, null)),
                "market.instruments[UST10Y].tick-size was retired by T-0290 (ADR 046): tick-size: 100 is 0.01;"
                        + " set tick: \"0.01\"");
        assertFails(withInstrument(priced(null, 10_000L, null, "0.01", null, null)),
                "min-price: 10000 is 1; set lowest-price: \"1\"");
        assertFails(withInstrument(priced(null, null, 10_000_000L, "0.01", null, null)),
                "max-price: 10000000 is 1000; set highest-price: \"1000\"");
    }

    @Test
    void aTick_isRequired_andMustBeAPositiveDecimalTheVenueCanHold() {
        assertFails(withInstrument(priced(null, null, null, null, null, null)),
                "market.instruments[UST10Y].tick is required");
        assertFails(withInstrument(priced(null, null, null, "0", null, null)), ".tick must be positive");
        assertFails(withInstrument(priced(null, null, null, "0.0000000001", null, null)), ".tick");
        assertFails(withInstrument(priced(null, null, null, "a cent", null, null)), ".tick");
    }

    @Test
    void binaryTicks_andDecimalLimits_validate() {
        for (String tick : new String[] {"0.00390625", "0.0078125", "0.015625", "0.01", "1"}) {
            assertValidates(withInstrument(priced(null, null, null, tick, "0.00390625", "200")));
        }
    }

    /// Feature 041 RD-2 (T-0294): reference data is checked at start-up, naming the field.
    @Test
    void anInstrumentsReferenceData_isValidated_andACusipIdentifiesOneInstrument() {
        InstrumentsProperties.InstrumentConfig.ReferenceConfig good = new InstrumentsProperties.InstrumentConfig
                .ReferenceConfig("TNOTE", "91282CJL6", com.soliscode.market.api.SecurityIdSource.CUSIP, "4.5",
                "2033-11-15", null, "USD");
        assertValidates(withInstrument(withReference(1, "UST10Y", good)));

        var badDigit = new InstrumentsProperties.InstrumentConfig.ReferenceConfig(null, "91282CJL7",
                com.soliscode.market.api.SecurityIdSource.CUSIP, null, null, null, null);
        assertFails(withInstrument(withReference(1, "UST10Y", badDigit)),
                "market.instruments[UST10Y].reference.security-id 91282CJL7 has the wrong check digit");

        var badDate = new InstrumentsProperties.InstrumentConfig.ReferenceConfig(null, null, null, null,
                "15/11/2033", null, null);
        assertFails(withInstrument(withReference(1, "UST10Y", badDate)),
                "market.instruments[UST10Y].reference.maturity-date 15/11/2033 is not a date (YYYY-MM-DD)");

        Cfg twice = new Cfg();
        twice.instruments = new InstrumentsProperties(List.of(withReference(1, "UST10Y", good),
                withReference(2, "UST10Y-OLD", good)));
        assertFails(twice, "market.instruments[UST10Y-OLD].reference.security-id 91282CJL6 also identifies UST10Y");
    }

    @SuppressWarnings("NullAway")
    private static InstrumentsProperties.InstrumentConfig withReference(final int id, final String symbol,
            final InstrumentsProperties.InstrumentConfig.ReferenceConfig reference) {
        return new InstrumentsProperties.InstrumentConfig(id, symbol, null, null, null, null, null, null, null, null,
                0, null, null, null, null, null, null, null, null, "0.00390625", null, null, reference);
    }

    @Test
    void aLowestPriceAboveTheHighest_isRefused() {
        assertFails(withInstrument(priced(null, null, null, "0.01", "200", "100")),
                ".lowest-price 200 is above highest-price 100");
    }

    // ------------------------------------------------------------------
    // Feature 033 — instrument-group validation
    // ------------------------------------------------------------------

    @Test
    void should_fail_when_duplicateGroupIds() {
        var g1 = new InstrumentGroupsProperties.GroupConfig(
                "G1", "Group 1", null, null, null, null, null, null);
        var g2 = new InstrumentGroupsProperties.GroupConfig(
                "G1", "Group 1 again", null, null, null, null, null, null);
        Cfg cfg = new Cfg();
        cfg.instrumentGroups = new InstrumentGroupsProperties(null, null, List.of(g1, g2));
        assertFails(cfg, "Duplicate instrument-group id: G1");
    }

    @Test
    void should_fail_when_blankGroupName() {
        var g = new InstrumentGroupsProperties.GroupConfig(
                "G1", "", null, null, null, null, null, null);
        Cfg cfg = new Cfg();
        cfg.instrumentGroups = new InstrumentGroupsProperties(null, null, List.of(g));
        assertFails(cfg, "name must not be blank");
    }

    @Test
    void should_fail_when_instrumentReferencesUnknownGroup() {
        var inst = new InstrumentsProperties.InstrumentConfig(
                1, "AAPL", 1, null, null, null, null, null, null, null, 0, null, null,
                "UNKNOWN_GROUP");
        Cfg cfg = new Cfg();
        cfg.instruments = new InstrumentsProperties(List.of(inst));
        assertFails(cfg, "references unknown group: UNKNOWN_GROUP");
    }

    @Test
    void should_pass_when_instrumentInDeclaredGroup() {
        var g = new InstrumentGroupsProperties.GroupConfig(
                "US_LC", "US Large Cap", null, null, null, null, null, null);
        var inst = new InstrumentsProperties.InstrumentConfig(
                1, "AAPL", 1, null, null, null, null, null, null, null, 0, null, null,
                "US_LC");
        Cfg cfg = new Cfg();
        cfg.instrumentGroups = new InstrumentGroupsProperties(null, null, List.of(g));
        cfg.instruments = new InstrumentsProperties(List.of(inst));
        assertValidates(cfg);
    }

    @Test
    void should_fail_when_perInstrumentRfqWindowIsZero() {
        var rfq = new InstrumentsProperties.InstrumentConfig.RfqInstrumentConfig(
                List.of(), java.time.Duration.ZERO);
        var inst = new InstrumentsProperties.InstrumentConfig(
                1, "AAPL", 1, null, null, null, null, null, null, null, 0, null, rfq,
                null);
        Cfg cfg = new Cfg();
        cfg.instruments = new InstrumentsProperties(List.of(inst));
        assertFails(cfg, "rfq.quote-window must be a positive duration");
    }

    @Test
    void should_fail_when_perInstrumentRfqWindowIsNegative() {
        var rfq = new InstrumentsProperties.InstrumentConfig.RfqInstrumentConfig(
                List.of(), java.time.Duration.ofSeconds(-5));
        var inst = new InstrumentsProperties.InstrumentConfig(
                1, "AAPL", 1, null, null, null, null, null, null, null, 0, null, rfq,
                null);
        Cfg cfg = new Cfg();
        cfg.instruments = new InstrumentsProperties(List.of(inst));
        assertFails(cfg, "rfq.quote-window must be a positive duration");
    }

    @Test
    void should_pass_when_perInstrumentRfqWindowIsPositive() {
        var rfq = new InstrumentsProperties.InstrumentConfig.RfqInstrumentConfig(
                List.of(), java.time.Duration.ofSeconds(10));
        var inst = new InstrumentsProperties.InstrumentConfig(
                1, "AAPL", 1, null, null, null, null, null, null, null, 0, null, rfq,
                null);
        Cfg cfg = new Cfg();
        cfg.instruments = new InstrumentsProperties(List.of(inst));
        assertValidates(cfg);
    }

    @Test
    void should_pass_when_instrumentImplicitlyInDefault() {
        var inst = new InstrumentsProperties.InstrumentConfig(
                1, "AAPL", 1, null, null, null, null, null, null, null, 0, null, null,
                null);
        Cfg cfg = new Cfg();
        cfg.instruments = new InstrumentsProperties(List.of(inst));
        assertValidates(cfg);
    }

    @Test
    void should_fail_when_duplicateSessions() {
        var sess1 = new SessionsProperties.SessionConfig("MARKET", "TRADER1", 30, false, null, null);
        var sess2 = new SessionsProperties.SessionConfig("MARKET", "TRADER1", 30, false, null, null);
        Cfg cfg = new Cfg();
        cfg.sessions = new SessionsProperties(
                SessionsProperties.HeartbeatPolicy.SERVER_WINS,
                SessionsProperties.SeqNumResetPolicy.CONTINUE,
                SessionsProperties.DoubleLogonPolicy.REJECT_NEW,
                10, 3, 60, 300,
                "MARKET",
                List.of(sess1, sess2));
        assertFails(cfg, "Duplicate session: MARKET:TRADER1");
    }

    @Test
    void should_validate_when_rfqEnabled_withMaxConcurrentRfqsLeftOut() {
        // T-0280: left out, it takes its default rather than refusing start-up.
        Cfg cfg = new Cfg();
        cfg.rfq = new RfqProperties(
                true, 0, 5, null, null, null, null, null, 30, false);
        assertThat(cfg.rfq.maxConcurrentRfqs()).isEqualTo(RfqProperties.DEFAULT_MAX_CONCURRENT_RFQS);
        assertValidates(cfg);
    }

    @Test
    void should_fail_when_priceBandEnabled_withZeroWidthBps() {
        var priceBand = new PreTradeProperties.PriceBand(
                true, PreTradeProperties.PriceBand.PriceBandReference.LAST_TRADE, 0);
        Cfg cfg = new Cfg();
        cfg.preTrade = new PreTradeProperties(1000, priceBand, null, null, null, null);
        assertFails(cfg, "Price band width-bps must be >= 1");
    }

    @Test
    void should_collectMultipleErrors_when_multipleValidationsFail() {
        Cfg cfg = new Cfg();
        cfg.matching = matching(
                0,    // thread-count 0 — error
                1000,
                0,    // price-level-cap 0 — error
                10, null,
                MatchingProperties.MarketOrderPriceProtection.NONE);
        assertThatThrownBy(cfg.validator()::afterSingletonsInstantiated)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("matching.thread-count must be >= 1")
                .hasMessageContaining("max-price-levels-per-instrument must be >= 1");
    }

    @Test
    void should_fail_when_jdbcSource_withoutDatasourceUrl() {
        Cfg cfg = new Cfg();
        cfg.configSource = new ConfigSourceProperties(
                ConfigSourceProperties.Source.JDBC,
                new ConfigSourceProperties.DatasourceConfig(null, null, null));
        assertFails(cfg, "datasource.url is required when config.source=JDBC");
    }

    @Test
    @SuppressWarnings("NullAway")
    void should_fail_when_persistenceEnabled_withMissingPaths() {
        Cfg cfg = new Cfg().topologyB();
        cfg.persistence = new PersistenceProperties(
                true, 60, null, null, null); // missing paths
        assertFails(cfg, "persistence paths");
    }

    @Test
    @SuppressWarnings("NullAway")
    void should_fail_when_referencePriceFileStore_withoutFilePath() {
        var refPrice = new SessionStoreProperties.ReferencePrice(
                SessionStoreProperties.ReferencePrice.ReferencePriceStoreType.FILE, null);
        Cfg cfg = new Cfg();
        cfg.sessionStore = new SessionStoreProperties(
                SessionStoreProperties.StoreType.MEMORY, null, null, refPrice);
        assertFails(cfg, "reference-price.file-path is required");
    }

    /// T-0260: the pool is checked against the venue-wide limit, which every order counts toward.
    @Test
    void should_fail_when_poolSizeSmallerThanMaxVenueRestingOrders() {
        Cfg cfg = new Cfg();
        cfg.matching = matching(1, 100, 100, 10, null,
                MatchingProperties.MarketOrderPriceProtection.NONE);
        cfg.preTrade = new PreTradeProperties(0, null, null, null, null, 200); // venue limit > pool
        assertFails(cfg, "order-state-pool-size must be >= max-venue-resting-orders");
    }

    /// T-0260: a per-session limit above the pool is allowed: the venue-wide limit (by default the
    /// pool's size) keeps the pool from running out.
    @Test
    void should_pass_when_perSessionLimitExceedsThePool() {
        Cfg cfg = new Cfg();
        cfg.matching = matching(1, 100, 100, 10, null,
                MatchingProperties.MarketOrderPriceProtection.NONE);
        cfg.preTrade = new PreTradeProperties(20_000, null, null, null, 50_000, null);
        assertValidates(cfg);
    }

    @Test
    @SuppressWarnings("NullAway")
    void should_fail_when_topologyA_withHighPerfTransport() {
        Cfg cfg = new Cfg();
        cfg.transport = new TransportProperties(
                TransportProperties.TransportType.HIGH_PERF,
                null, 0, null, 0, 4096, 4096);
        assertFails(cfg, "Topology A requires transport.type=IN_PROCESS");
    }

    @Test
    void should_fail_when_topologyBC_withInProcessTransport() {
        Cfg cfg = new Cfg().topologyB();
        cfg.transport = inProcess();
        assertFails(cfg, "Topology B/C requires transport.type=SOCKET or HIGH_PERF");
    }

    @Test
    void should_fail_when_topologyBC_withPersistenceDisabled() {
        Cfg cfg = new Cfg().topologyB();
        cfg.persistence = noPersistence();
        assertFails(cfg, "Persistence must be enabled in Topology B/C");
    }

    @Test
    void should_fail_when_highPerf_withTextCodec() {
        Cfg cfg = new Cfg().topologyB();
        cfg.transport = new TransportProperties(
                TransportProperties.TransportType.HIGH_PERF,
                "localhost", 7001, "localhost", 7002, 4096, 4096);
        cfg.codec = new CodecProperties(CodecProperties.CodecType.TEXT);
        assertFails(cfg, "TEXT codec is not compatible with HIGH_PERF transport");
    }

    @Test
    void should_pass_when_highPerf_withSbeCodec() {
        Cfg cfg = new Cfg().topologyB();
        cfg.transport = new TransportProperties(
                TransportProperties.TransportType.HIGH_PERF,
                "localhost", 7001, "localhost", 7002, 4096, 4096);
        cfg.codec = new CodecProperties(CodecProperties.CodecType.SBE);
        assertValidates(cfg);
    }

    @Test
    void should_fail_when_collarEnabled_andWidthBpsNegative() {
        Cfg cfg = new Cfg();
        cfg.matching = matching(1, 1000, 100, 10,
                new MatchingProperties.MarketOrderCollar(
                        MatchingProperties.MarketOrderCollar.CollarReference.LAST_TRADE, -1),
                MatchingProperties.MarketOrderPriceProtection.COLLAR);
        assertFails(cfg, "Collar width-bps must be >= 1");
    }

    @Test
    void should_pass_when_collarEnabled_andWidthBpsOne() {
        Cfg cfg = new Cfg();
        cfg.matching = matching(1, 1000, 100, 10,
                new MatchingProperties.MarketOrderCollar(
                        MatchingProperties.MarketOrderCollar.CollarReference.LAST_TRADE, 1),
                MatchingProperties.MarketOrderPriceProtection.COLLAR);
        assertValidates(cfg);
    }

    @Test
    void should_pass_when_poolSizeEqualsMaxVenueRestingOrders() {
        Cfg cfg = new Cfg();
        cfg.matching = matching(1, 100, 100, 10, null,
                MatchingProperties.MarketOrderPriceProtection.NONE);
        cfg.preTrade = new PreTradeProperties(100, null, null, null, null, 100);
        assertValidates(cfg);
    }

    @Test
    @SuppressWarnings("NullAway")
    void should_pass_when_referencePriceFile_andPathPresent() {
        var refPrice = new SessionStoreProperties.ReferencePrice(
                SessionStoreProperties.ReferencePrice.ReferencePriceStoreType.FILE,
                "/tmp/ref.dat");
        Cfg cfg = new Cfg();
        cfg.sessionStore = new SessionStoreProperties(
                SessionStoreProperties.StoreType.MEMORY, null, null, refPrice);
        assertValidates(cfg);
    }

    @Test
    void should_fail_when_topologyBC_andEtcdEndpointsEmpty() {
        Cfg cfg = new Cfg().topologyB();
        cfg.lease = new LeaseProperties(
                LeaseProperties.LeaseType.ETCD,
                30, 5,
                new LeaseProperties.EtcdConfig(List.of()));
        assertFails(cfg, "lease.etcd.endpoints required for Topology B/C");
    }

    @Test
    void should_fail_when_heartbeatIntervalTooLarge() {
        // heartbeat=10, ttl=20 => heartbeat >= ttl/2 (10 >= 10) => fail
        Cfg cfg = new Cfg();
        cfg.lease = new LeaseProperties(
                LeaseProperties.LeaseType.IN_MEMORY, 20, 10, null);
        assertFails(cfg, "lease heartbeat-interval must be < ttl / 2");
    }

    @Test
    void should_fail_when_stopTriggerDeferred_withZeroBatchSize() {
        Cfg cfg = new Cfg();
        cfg.matching = matching(1, 1000, 100,
                0, // batch-size = 0 — error
                null, MatchingProperties.MarketOrderPriceProtection.NONE);
        assertFails(cfg, "stop-trigger-batch-size must be >= 1");
    }

    /// -------------------------------------------------------------------------
    /// Feature 026 Phase 4 — incremental config + subscription cap validation
    /// -------------------------------------------------------------------------

    @SuppressWarnings("NullAway")
    private static MarketDataProperties marketDataWithIncremental(
            final MarketDataProperties.Incremental inc) {
        return new MarketDataProperties(
                0, 5, 1, 256, 4096, List.of(), 256, null, inc);
    }

    @SuppressWarnings("NullAway")
    private static MarketDataProperties marketDataWithLimit(
            final @Nullable Integer maxSubscriptionsPerSession) {
        return new MarketDataProperties(
                0, 5, 1, 256, 4096, List.of(), 256, null, null,
                maxSubscriptionsPerSession);
    }

    private static Cfg topologyAWith(final MarketDataProperties md) {
        Cfg cfg = new Cfg();
        cfg.marketData = md;
        return cfg;
    }

    @Test
    void should_pass_when_incrementalEnabled_withValidConfig() {
        var inc = new MarketDataProperties.Incremental(
                /*enabled=*/true, /*maxDeltaEntries=*/32,
                /*deltaBufferSize=*/0, /*relayDeltaQueueCapacity=*/64);
        assertValidates(topologyAWith(marketDataWithIncremental(inc)));
    }

    @Test
    void should_validate_when_incrementalEnabled_withMaxDeltaEntriesLeftOut() {
        // T-0280: left out, it takes its default rather than refusing start-up.
        var inc = new MarketDataProperties.Incremental(
                true, 0, 0, 64);
        assertThat(inc.maxDeltaEntries()).isEqualTo(MarketDataProperties.Incremental.DEFAULT_MAX_DELTA_ENTRIES);
        assertValidates(topologyAWith(marketDataWithIncremental(inc)));
    }

    @Test
    void should_fail_when_incrementalEnabled_withNegativeDeltaBufferSize() {
        var inc = new MarketDataProperties.Incremental(
                true, 32, -1, 64);
        assertFails(topologyAWith(marketDataWithIncremental(inc)),
                "market-data.incremental.delta-buffer-size must be >= 0");
    }

    @Test
    void should_fail_when_incrementalEnabled_withDeltaBufferSizeBelowMinimum() {
        // max-delta-entries=32, ORDER_COUNT disabled → minimum = 20 + 32*20 = 660
        var inc = new MarketDataProperties.Incremental(
                true, 32, /*deltaBufferSize=*/100, 64);
        assertFails(topologyAWith(marketDataWithIncremental(inc)),
                "below the computed minimum (660 bytes for max-delta-entries=32");
    }

    @Test
    void should_validate_when_incrementalEnabled_withRelayQueueCapacityLeftOut() {
        // T-0280: left out, it takes its default rather than refusing start-up.
        var inc = new MarketDataProperties.Incremental(
                true, 32, 0, 0);
        assertThat(inc.relayDeltaQueueCapacity())
                .isEqualTo(MarketDataProperties.Incremental.DEFAULT_RELAY_DELTA_QUEUE_CAPACITY);
        assertValidates(topologyAWith(marketDataWithIncremental(inc)));
    }

    @Test
    void should_skip_incrementalValidation_whenDisabled() {
        // enabled=false: any maxDeltaEntries / buffer-size value is ignored.
        var inc = new MarketDataProperties.Incremental(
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

    @SuppressWarnings("NullAway")
    private static MarketDataProperties marketDataWithSymbolLimit(
            final @Nullable Integer maxSymbolsPerRequest) {
        return new MarketDataProperties(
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

    @Test
    void should_fail_when_topologyBC_andQuiescenceAbsent() {
        Cfg cfg = new Cfg().topologyB();
        // T-0145: an absent market.quiescence block binds all-zero.
        cfg.quiescence = new QuiescenceProperties(0, 0, 0);
        assertFails(cfg, "quiescence.min-quiet-seconds is required in Topology B/C");
    }

    @Test
    void should_fail_when_topologyBC_andMinQuietSecondsZero() {
        Cfg cfg = new Cfg().topologyB();
        cfg.quiescence = new QuiescenceProperties(0, 0, 0);
        assertFails(cfg, "quiescence.min-quiet-seconds is required in Topology B/C");
    }

    @Test
    void should_pass_when_topologyBC_andQuiescenceValid() {
        Cfg cfg = new Cfg().topologyB();
        cfg.quiescence = new QuiescenceProperties(5, 30, 30);
        assertValidates(cfg);
    }

    @Test
    void should_pass_when_topologyA_andQuiescenceAbsent() {
        assertValidates(new Cfg());
    }
}
