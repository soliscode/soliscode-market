/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq.strategy;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.InstrumentGroup;
import com.soliscode.market.api.InstrumentGroupCatalog;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.RiskLimitsConfig;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.refdata.InstrumentEffectiveConfigResolver;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class TimerWindowStrategyTest {

    @Test
    @DisplayName("should return deadline based on timer seconds")
    void shouldReturnDeadlineBasedOnTimerSeconds() {
        TimerWindowStrategy strategy = new TimerWindowStrategy(30);
        long before = System.currentTimeMillis();
        long deadline = strategy.onRfqOpened(1L, 1, 0);
        long after = System.currentTimeMillis();
        assertThat(deadline).isBetween(before + 30_000, after + 30_000);
    }

    @Test
    @DisplayName("should accept requester expiry when supplied")
    void shouldAcceptRequesterExpiryWhenSupplied() {
        TimerWindowStrategy strategy = new TimerWindowStrategy(30);
        long requestedExpiry = System.currentTimeMillis() + 20_000;
        long deadline = strategy.onRfqOpened(1L, 1, requestedExpiry);
        assertThat(deadline).isEqualTo(requestedExpiry);
    }

    @Test
    @DisplayName("should never close on quote receipt")
    void shouldNeverCloseOnQuoteReceipt() {
        TimerWindowStrategy strategy = new TimerWindowStrategy(30);
        assertThat(strategy.onQuoteReceived(1L, 1)).isFalse();
        assertThat(strategy.onQuoteReceived(1L, 5)).isFalse();
    }

    // ------------------------------------------------------------------
    // Feature 033 — per-instrument override via resolver
    // ------------------------------------------------------------------

    @Test
    @DisplayName("should use resolver duration when instrument has override")
    void shouldUseResolverDurationWhenInstrumentHasOverride() {
        InstrumentEffectiveConfigResolver resolver = newResolverReturning(
                1, Duration.ofSeconds(7), Duration.ofSeconds(15));
        TimerWindowStrategy strategy = new TimerWindowStrategy(30, resolver);

        long before = System.currentTimeMillis();
        long deadline = strategy.onRfqOpened(1L, 1, 0);
        long after = System.currentTimeMillis();

        assertThat(deadline).isBetween(before + 7_000, after + 7_000);
    }

    @Test
    @DisplayName("should use venue default when instrument has no override")
    void shouldUseVenueDefaultWhenInstrumentHasNoOverride() {
        // Per-instrument override absent; resolver walks to venue tier.
        InstrumentEffectiveConfigResolver resolver = newResolverReturning(
                1, null, Duration.ofSeconds(20));
        TimerWindowStrategy strategy = new TimerWindowStrategy(30, resolver);

        long before = System.currentTimeMillis();
        long deadline = strategy.onRfqOpened(1L, 1, 0);
        long after = System.currentTimeMillis();

        // Resolver-provided venue default wins over the static 30s — the
        // resolver IS the source of truth for the effective window.
        assertThat(deadline).isBetween(before + 20_000, after + 20_000);
    }

    @Test
    @DisplayName("should fall back to static timer when resolver throws")
    void shouldFallBackToStaticTimerWhenResolverThrows() {
        InstrumentEffectiveConfigResolver resolver = throwingResolver();
        TimerWindowStrategy strategy = new TimerWindowStrategy(30, resolver);

        long before = System.currentTimeMillis();
        long deadline = strategy.onRfqOpened(1L, 1, 0);
        long after = System.currentTimeMillis();

        assertThat(deadline).isBetween(before + 30_000, after + 30_000);
    }

    @Test
    @DisplayName("should honor requester expiry even with resolver present")
    void shouldHonorRequesterExpiryEvenWithResolverPresent() {
        InstrumentEffectiveConfigResolver resolver = newResolverReturning(
                1, Duration.ofSeconds(7), Duration.ofSeconds(15));
        TimerWindowStrategy strategy = new TimerWindowStrategy(30, resolver);

        long requestedExpiry = System.currentTimeMillis() + 50_000;
        long deadline = strategy.onRfqOpened(1L, 1, requestedExpiry);

        assertThat(deadline).isEqualTo(requestedExpiry);
    }

    // --- helpers ---

    private static InstrumentEffectiveConfigResolver newResolverReturning(
            final int instrumentId,
            final java.time.@Nullable Duration instrumentOverride,
            final Duration venueDefault) {
        return new InstrumentEffectiveConfigResolver(
                id -> id == instrumentId
                        ? new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                                "DEFAULT", null, instrumentOverride, null, null, null, null)
                        : null,
                emptyCatalog(),
                staticVenueDefaults(venueDefault));
    }

    private static InstrumentEffectiveConfigResolver throwingResolver() {
        return new InstrumentEffectiveConfigResolver(
                id -> { throw new RuntimeException("resolver boom"); },
                emptyCatalog(),
                staticVenueDefaults(Duration.ofSeconds(15)));
    }

    private static InstrumentGroupCatalog emptyCatalog() {
        return new InstrumentGroupCatalog() {
            @Override public Optional<InstrumentGroup>
                    find(final String groupId) { return Optional.empty(); }
            @Override public Collection<InstrumentGroup>
                    all() { return List.of(); }
            @Override public Set<Integer> instrumentsInGroup(final String groupId) {
                return Set.of();
            }
        };
    }

    private static InstrumentEffectiveConfigResolver.VenueDefaultsLookup staticVenueDefaults(
            final Duration rfqWindow) {
        return new InstrumentEffectiveConfigResolver.VenueDefaultsLookup() {
            @Override public String tradingScheduleJson() { return null; }
            @Override public Duration rfqQuoteWindow() { return rfqWindow; }
            @Override public Set<String> rfqDealers() { return Set.of(); }
            @Override public String priceBandJson() { return null; }
            @Override public RiskLimitsConfig riskLimits() { return RiskLimitsConfig.EMPTY; }
            @Override public Set<TradingMode> sessionTypeEligibility() {
                return Set.of(TradingMode.ORDER, TradingMode.RFQ);
            }
            @Override public RfqWindowType rfqQuoteWindowType() {
                return RfqWindowType.TIMER;
            }
            @Override public int rfqMinDealers() {
                return 1;
            }
        };
    }
}
