/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.instrument;

import java.time.Duration;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ChangeSource;
import com.soliscode.market.api.GroupableField;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentConfigOverrides;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.app.config.InstrumentGroupsProperties;
import com.soliscode.market.app.config.RfqProperties;
import com.soliscode.market.refdata.InMemoryInstrumentGroupService;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InstrumentEffectiveConfigResolver;
import com.soliscode.market.rfq.strategy.TimerWindowStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// End-to-end test for three-tier RFQ quote-window resolution (instrument →
/// group → venue) all the way through `TimerWindowStrategy.onRfqOpened`.
///
/// T-0162: the per-instrument (Tier 1) override now lives on
/// `Instrument.configOverrides()` (seeded from `market.instruments[].rfq.quote-window`
/// by `InstrumentConfiguration.InstrumentBootstrap` in production), rather than
/// being read out of `InstrumentsProperties` by the resolver wiring. The
/// `seedInstrument` helper therefore carries the per-instrument window on the
/// instrument's overrides, exactly as the bootstrap would.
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
    @DisplayName("venue default applies when no override")
    void venueDefaultAppliesWhenNoOverride() {
        Cfg props = propsWithRfqWindow(15);

        InstrumentEffectiveConfigResolver resolver = wireResolver(props);
        seedInstrument(1, "AAPL", "DEFAULT", null);
        resolver.rebuildForInstrument(1, ChangeSource.STARTUP_BASELINE);

        TimerWindowStrategy strategy = new TimerWindowStrategy(15, resolver);
        long deadline = strategy.onRfqOpened(100L, 1, 0);

        assertThat(deadline).isBetween(
                System.currentTimeMillis() + 14_000L,
                System.currentTimeMillis() + 16_000L);
    }

    @Test
    @DisplayName("group tier wins over venue")
    void groupTierWinsOverVenue() {
        Cfg props = propsWithGroups(15,
                groupConfig("FAST", Duration.ofSeconds(7)));

        InstrumentEffectiveConfigResolver resolver = wireResolver(props);
        seedInstrument(1, "AAPL", "FAST", null);
        resolver.rebuildForInstrument(1, ChangeSource.STARTUP_BASELINE);

        Duration window = resolver.effectiveValue(1, GroupableField.RFQ_QUOTE_WINDOW);
        assertThat(window).isEqualTo(Duration.ofSeconds(7));

        TimerWindowStrategy strategy = new TimerWindowStrategy(15, resolver);
        long deadline = strategy.onRfqOpened(100L, 1, 0);
        assertThat(deadline).isBetween(
                System.currentTimeMillis() + 6_000L,
                System.currentTimeMillis() + 8_000L);
    }

    @Test
    @DisplayName("instrument tier wins over group and venue")
    void instrumentTierWinsOverGroupAndVenue() {
        Cfg props = propsWithGroups(15,
                groupConfig("FAST", Duration.ofSeconds(7)));

        InstrumentEffectiveConfigResolver resolver = wireResolver(props);
        seedInstrument(1, "AAPL", "FAST", Duration.ofSeconds(3));
        resolver.rebuildForInstrument(1, ChangeSource.STARTUP_BASELINE);

        Duration window = resolver.effectiveValue(1, GroupableField.RFQ_QUOTE_WINDOW);
        assertThat(window).isEqualTo(Duration.ofSeconds(3));

        TimerWindowStrategy strategy = new TimerWindowStrategy(15, resolver);
        long deadline = strategy.onRfqOpened(100L, 1, 0);
        assertThat(deadline).isBetween(
                System.currentTimeMillis() + 2_000L,
                System.currentTimeMillis() + 4_000L);
    }

    @Test
    @DisplayName("two instruments in different groups resolve different windows")
    void twoInstrumentsInDifferentGroupsResolveDifferentWindows() {
        Cfg props = propsWithGroups(15,
                groupConfig("FAST", Duration.ofSeconds(5)),
                groupConfig("SLOW", Duration.ofSeconds(60)));

        InstrumentEffectiveConfigResolver resolver = wireResolver(props);
        seedInstrument(1, "AAPL", "FAST", null);
        seedInstrument(2, "TSLA", "SLOW", null);
        resolver.rebuildForInstrument(1, ChangeSource.STARTUP_BASELINE);
        resolver.rebuildForInstrument(2, ChangeSource.STARTUP_BASELINE);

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
    @DisplayName("instrument override wins even when instrument has no group")
    void instrumentOverrideWinsEvenWhenInstrumentHasNoGroup() {
        // Instrument is in DEFAULT group (no group override) but has an
        // explicit per-instrument override. Tier-1 (instrument) > tier-3 (venue).
        Cfg props = propsWithRfqWindow(15);

        InstrumentEffectiveConfigResolver resolver = wireResolver(props);
        seedInstrument(1, "AAPL", "DEFAULT", Duration.ofSeconds(2));
        resolver.rebuildForInstrument(1, ChangeSource.STARTUP_BASELINE);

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
                instrumentService, groupSvc, props.rfq(), 1, null);
    }

    /// Per-subsystem property roots the wiring under test consumes.
    private record Cfg(
            RfqProperties rfq,
            InstrumentGroupsProperties groups) { }

    /// Seeds an instrument, carrying an optional per-instrument RFQ quote-window
    /// override on `configOverrides` — exactly as `InstrumentBootstrap` does
    /// when `market.instruments[].rfq.quote-window` is set.
    private void seedInstrument(final int id, final String symbol, final String groupId,
                                final @Nullable Duration perInstrumentWindow) {
        InstrumentConfigOverrides overrides = perInstrumentWindow != null
                ? new InstrumentConfigOverrides(null, perInstrumentWindow, null, null, null, null, null, null)
                : InstrumentConfigOverrides.NONE;
        Instrument inst = new Instrument(
                id, symbol, 100L, 0L, 0L, 1L, 0L, TradingMode.BOTH,
                1L, 0L, false, null, 0, 0L, false, false, groupId, 0L, 0L, overrides);
        instrumentService.applyInstrumentCreated(inst, Principal.SYSTEM);
    }

    private static InstrumentGroupsProperties.GroupConfig groupConfig(
            final String groupId, final Duration window) {
        return new InstrumentGroupsProperties.GroupConfig(
                groupId, groupId, null, window, null, null, null, null);
    }

    private static Cfg propsWithRfqWindow(final int venueWindowSeconds) {
        return propsBuilder(venueWindowSeconds, List.of());
    }

    private static Cfg propsWithGroups(final int venueWindowSeconds,
            final InstrumentGroupsProperties.GroupConfig... groups) {
        return propsBuilder(venueWindowSeconds, List.of(groups));
    }

    private static Cfg propsBuilder(
            final int venueWindowSeconds,
            final List<InstrumentGroupsProperties.GroupConfig> groups) {
        RfqProperties rfq = new RfqProperties(
                true, 100, 5,
                new RfqProperties.QuoteWindow(
                        RfqProperties.QuoteWindow.WindowType.TIMER,
                        venueWindowSeconds, 1),
                null, null, null, null, 30, null);
        InstrumentGroupsProperties ig = groups.isEmpty()
                ? new InstrumentGroupsProperties(null, null, null)
                : new InstrumentGroupsProperties(null, null, groups);
        return new Cfg(rfq, ig);
    }
}
