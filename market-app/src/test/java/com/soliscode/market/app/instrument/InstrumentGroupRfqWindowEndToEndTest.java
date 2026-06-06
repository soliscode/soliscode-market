package com.soliscode.market.app.instrument;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.GroupableField;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.app.config.InstrumentGroupsProperties;
import com.soliscode.market.app.config.InstrumentsProperties;
import com.soliscode.market.app.config.RfqProperties;
import com.soliscode.market.refdata.InMemoryInstrumentGroupService;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InstrumentEffectiveConfigResolver;
import com.soliscode.market.rfq.strategy.TimerWindowStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0012 end-to-end test: exercises three-tier RFQ quote-window
/// resolution (instrument-level → group-level → venue-level) all the way
/// through `TimerWindowStrategy.onRfqOpened`. Constructs the production
/// `InstrumentGroupConfiguration` beans against real properties records
/// instances so the per-instrument YAML override path is exercised.
@Tag("unit")
class InstrumentGroupRfqWindowEndToEndTest {

    private final InstrumentGroupConfiguration cfg = new InstrumentGroupConfiguration();

    @SuppressWarnings("NullAway")
    private InMemoryInstrumentService instrumentService;

    @BeforeEach
    void setUp() {
        instrumentService = new InMemoryInstrumentService();
    }

    @Test
    void venueDefault_appliesWhenNoOverride() {
        Cfg props = propsWithRfqWindow(15);

        InstrumentEffectiveConfigResolver resolver = wireResolver(props);
        seedInstrument(1, "AAPL", "DEFAULT");
        resolver.rebuildForInstrument(1, com.soliscode.market.api.ChangeSource.STARTUP_BASELINE);

        TimerWindowStrategy strategy = new TimerWindowStrategy(15, resolver);
        long deadline = strategy.onRfqOpened(100L, 1, 0);

        assertThat(deadline).isBetween(
                System.currentTimeMillis() + 14_000L,
                System.currentTimeMillis() + 16_000L);
    }

    @Test
    void groupTier_winsOverVenue() {
        Cfg props = propsWithGroups(15,
                groupConfig("FAST", Duration.ofSeconds(7)));

        InstrumentEffectiveConfigResolver resolver = wireResolver(props);
        seedInstrument(1, "AAPL", "FAST");
        resolver.rebuildForInstrument(1, com.soliscode.market.api.ChangeSource.STARTUP_BASELINE);

        Duration window = resolver.effectiveValue(1, GroupableField.RFQ_QUOTE_WINDOW);
        assertThat(window).isEqualTo(Duration.ofSeconds(7));

        TimerWindowStrategy strategy = new TimerWindowStrategy(15, resolver);
        long deadline = strategy.onRfqOpened(100L, 1, 0);
        assertThat(deadline).isBetween(
                System.currentTimeMillis() + 6_000L,
                System.currentTimeMillis() + 8_000L);
    }

    @Test
    void instrumentTier_winsOverGroupAndVenue() {
        Cfg props = propsBuilder(15,
                List.of(groupConfig("FAST", Duration.ofSeconds(7))),
                List.of(instrumentConfig(1, "AAPL", "FAST", Duration.ofSeconds(3))));

        InstrumentEffectiveConfigResolver resolver = wireResolver(props);
        seedInstrument(1, "AAPL", "FAST");
        resolver.rebuildForInstrument(1, com.soliscode.market.api.ChangeSource.STARTUP_BASELINE);

        Duration window = resolver.effectiveValue(1, GroupableField.RFQ_QUOTE_WINDOW);
        assertThat(window).isEqualTo(Duration.ofSeconds(3));

        TimerWindowStrategy strategy = new TimerWindowStrategy(15, resolver);
        long deadline = strategy.onRfqOpened(100L, 1, 0);
        assertThat(deadline).isBetween(
                System.currentTimeMillis() + 2_000L,
                System.currentTimeMillis() + 4_000L);
    }

    @Test
    void twoInstrumentsInDifferentGroups_resolveDifferentWindows() {
        Cfg props = propsBuilder(15,
                List.of(
                        groupConfig("FAST", Duration.ofSeconds(5)),
                        groupConfig("SLOW", Duration.ofSeconds(60))),
                List.of(
                        instrumentConfig(1, "AAPL", "FAST", null),
                        instrumentConfig(2, "TSLA", "SLOW", null)));

        InstrumentEffectiveConfigResolver resolver = wireResolver(props);
        seedInstrument(1, "AAPL", "FAST");
        seedInstrument(2, "TSLA", "SLOW");
        resolver.rebuildForInstrument(1, com.soliscode.market.api.ChangeSource.STARTUP_BASELINE);
        resolver.rebuildForInstrument(2, com.soliscode.market.api.ChangeSource.STARTUP_BASELINE);

        TimerWindowStrategy strategy = new TimerWindowStrategy(15, resolver);
        long aaplDeadline = strategy.onRfqOpened(100L, 1, 0);
        long tslaDeadline = strategy.onRfqOpened(101L, 2, 0);

        // AAPL uses FAST group's 5s; TSLA uses SLOW group's 60s.
        assertThat(aaplDeadline).isBetween(
                System.currentTimeMillis() + 4_000L,
                System.currentTimeMillis() + 6_000L);
        assertThat(tslaDeadline).isBetween(
                System.currentTimeMillis() + 59_000L,
                System.currentTimeMillis() + 61_000L);
    }

    @Test
    void instrumentOverride_winsEvenWhenInstrumentHasNoGroup() {
        // Instrument is in DEFAULT group (no group override) but has an
        // explicit per-instrument override. Tier-1 (instrument) > tier-3 (venue).
        Cfg props = propsBuilder(15,
                List.of(),
                List.of(instrumentConfig(1, "AAPL", null, Duration.ofSeconds(2))));

        InstrumentEffectiveConfigResolver resolver = wireResolver(props);
        seedInstrument(1, "AAPL", "DEFAULT");
        resolver.rebuildForInstrument(1, com.soliscode.market.api.ChangeSource.STARTUP_BASELINE);

        TimerWindowStrategy strategy = new TimerWindowStrategy(15, resolver);
        long deadline = strategy.onRfqOpened(100L, 1, 0);
        assertThat(deadline).isBetween(
                System.currentTimeMillis() + 1_000L,
                System.currentTimeMillis() + 3_000L);
    }

    // --- helpers ---

    private InstrumentEffectiveConfigResolver wireResolver(final Cfg props) {
        InMemoryInstrumentGroupService groupSvc = cfg.inMemoryInstrumentGroupService(
                instrumentService, props.groups());
        return cfg.instrumentEffectiveConfigResolver(
                instrumentService, groupSvc, props.rfq(), props.instruments());
    }

    /// Per-subsystem property roots the wiring under test consumes (T-0145
    /// replacement for the old monolithic MarketProperties test fixture).
    private record Cfg(
            RfqProperties rfq,
            InstrumentGroupsProperties groups,
            InstrumentsProperties instruments) { }

    private void seedInstrument(final int id, final String symbol, final String groupId) {
        Instrument inst = new Instrument(
                id, symbol, 100L, 0L, 0L, 1L, 0L, TradingMode.BOTH,
                1L, 0L, false, null, 0, 0L, false, false, groupId, 0L, 0L);
        instrumentService.applyInstrumentCreated(inst, Principal.SYSTEM);
    }

    private static InstrumentGroupsProperties.GroupConfig groupConfig(
            final String groupId, final Duration window) {
        return new InstrumentGroupsProperties.GroupConfig(
                groupId, groupId, null, window, null, null, null, null);
    }

    private static InstrumentsProperties.InstrumentConfig instrumentConfig(
            final int id, final String symbol, final @org.jspecify.annotations.Nullable String groupId,
            final @org.jspecify.annotations.Nullable Duration perInstrumentWindow) {
        InstrumentsProperties.InstrumentConfig.RfqInstrumentConfig rfq =
                perInstrumentWindow != null
                        ? new InstrumentsProperties.InstrumentConfig.RfqInstrumentConfig(
                                List.of(), perInstrumentWindow)
                        : null;
        return new InstrumentsProperties.InstrumentConfig(
                id, symbol, 100, null, null, null, null, null, null, null,
                0, "BOTH", rfq, groupId);
    }

    private static Cfg propsWithRfqWindow(final int venueWindowSeconds) {
        return propsBuilder(venueWindowSeconds, List.of(), List.of());
    }

    private static Cfg propsWithGroups(final int venueWindowSeconds,
            final InstrumentGroupsProperties.GroupConfig... groups) {
        return propsBuilder(venueWindowSeconds, List.of(groups), List.of());
    }

    private static Cfg propsBuilder(
            final int venueWindowSeconds,
            final List<InstrumentGroupsProperties.GroupConfig> groups,
            final List<InstrumentsProperties.InstrumentConfig> instruments) {
        RfqProperties rfq = new RfqProperties(
                true, 100, 5,
                new RfqProperties.QuoteWindow(
                        RfqProperties.QuoteWindow.WindowType.TIMER,
                        venueWindowSeconds, 1),
                null, null, null, null, 30, false);
        InstrumentGroupsProperties ig = groups.isEmpty()
                ? new InstrumentGroupsProperties(null, null, null)
                : new InstrumentGroupsProperties(null, null, groups);
        return new Cfg(rfq, ig,
                new InstrumentsProperties(instruments.isEmpty() ? null : instruments));
    }
}
