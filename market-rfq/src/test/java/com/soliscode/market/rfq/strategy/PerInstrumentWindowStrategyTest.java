/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq.strategy;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.EffectiveConfigLookup;
import com.soliscode.market.api.GroupableField;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.VenueClock;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 039 (T-0161): the window type, the MIN_DEALER threshold and the timer resolved per
/// instrument, each falling back when the instrument's configuration names none.
@Tag("unit")
class PerInstrumentWindowStrategyTest {

    private static final long NOW = 1_800_000_000_000L;
    private static final long DEFAULT_TIMER_SECONDS = 30L;
    private static final int TIMER = 1;
    private static final int MIN_DEALER = 2;
    private static final int FIRST_RESPONSE = 3;
    private static final int REQUESTER_CLOSE = 4;
    private static final int UNCONFIGURED = 5;
    private static final int MIN_DEALER_UNSET = 6;
    private static final int MIN_DEALER_ZERO = 7;

    private final VenueClock clock = new VenueClock() {
        @Override public long millis() { return NOW; }
        @Override public double rate() { return 1.0d; }
        @Override public void onAdjust(final Runnable listener) { }
    };

    /// Each instrument's configured fields; an absent one resolves to `null`, as no tier defines it.
    private final Map<Integer, Map<GroupableField<?>, Object>> config = new HashMap<>();
    private final EffectiveConfigLookup lookup = new EffectiveConfigLookup() {
        @Override
        public <T> @Nullable T effectiveValue(final int instrumentId, final GroupableField<T> field) {
            Map<GroupableField<?>, Object> fields = config.get(instrumentId);
            return fields == null ? null : field.type().cast(fields.get(field));
        }
    };
    private final PerInstrumentWindowStrategy strategy;

    PerInstrumentWindowStrategyTest() {
        set(TIMER, GroupableField.RFQ_QUOTE_WINDOW_TYPE, RfqWindowType.TIMER);
        set(TIMER, GroupableField.RFQ_QUOTE_WINDOW, Duration.ofSeconds(10));
        set(MIN_DEALER, GroupableField.RFQ_QUOTE_WINDOW_TYPE, RfqWindowType.MIN_DEALER);
        set(MIN_DEALER, GroupableField.RFQ_MIN_DEALERS, 3);
        set(MIN_DEALER, GroupableField.RFQ_QUOTE_WINDOW, Duration.ZERO);
        set(FIRST_RESPONSE, GroupableField.RFQ_QUOTE_WINDOW_TYPE, RfqWindowType.FIRST_RESPONSE);
        set(REQUESTER_CLOSE, GroupableField.RFQ_QUOTE_WINDOW_TYPE, RfqWindowType.REQUESTER_CLOSE);
        set(MIN_DEALER_UNSET, GroupableField.RFQ_QUOTE_WINDOW_TYPE, RfqWindowType.MIN_DEALER);
        set(MIN_DEALER_ZERO, GroupableField.RFQ_QUOTE_WINDOW_TYPE, RfqWindowType.MIN_DEALER);
        set(MIN_DEALER_ZERO, GroupableField.RFQ_MIN_DEALERS, 0);
        strategy = new PerInstrumentWindowStrategy(lookup, DEFAULT_TIMER_SECONDS, clock);
    }

    private <T> void set(final int instrumentId, final GroupableField<T> field, final T value) {
        config.computeIfAbsent(instrumentId, i -> new HashMap<>()).put(field, value);
    }

    @Test
    @DisplayName("a timer window closes at the instruments own duration and never on a quote")
    void aTimerWindowClosesAtTheInstrumentsOwnDurationAndNeverOnAQuote() {
        assertThat(strategy.onRfqOpened(1L, TIMER, 0L)).isEqualTo(NOW + 10_000L);
        assertThat(strategy.onQuoteReceived(1L, 100)).isFalse();
    }

    @Test
    @DisplayName("an instrument with no window type or duration has a timer window of the default duration")
    void anInstrumentWithNoWindowTypeOrDurationHasATimerWindowOfTheDefaultDuration() {
        assertThat(strategy.onRfqOpened(1L, UNCONFIGURED, 0L)).isEqualTo(NOW + DEFAULT_TIMER_SECONDS * 1000L);
        assertThat(strategy.onQuoteReceived(1L, 1)).isFalse();
    }

    @Test
    @DisplayName("a min dealer window closes once its threshold is reached and forgets the rfq")
    void aMinDealerWindowClosesOnceItsThresholdIsReachedAndForgetsTheRfq() {
        // A zero duration falls back to the default.
        assertThat(strategy.onRfqOpened(1L, MIN_DEALER, 0L)).isEqualTo(NOW + DEFAULT_TIMER_SECONDS * 1000L);

        assertThat(strategy.onQuoteReceived(1L, 2)).isFalse();
        assertThat(strategy.onQuoteReceived(1L, 3)).isTrue();
        assertThat(strategy.onQuoteReceived(1L, 3)).as("forgotten once closed").isFalse();
    }

    @Test
    @DisplayName("a min dealer window with no threshold or one of zero closes on the first quote")
    void aMinDealerWindowWithNoThresholdOrOneOfZeroClosesOnTheFirstQuote() {
        strategy.onRfqOpened(1L, MIN_DEALER_UNSET, 0L);
        strategy.onRfqOpened(2L, MIN_DEALER_ZERO, 0L);

        assertThat(strategy.onQuoteReceived(1L, 0)).isFalse();
        assertThat(strategy.onQuoteReceived(1L, 1)).isTrue();
        assertThat(strategy.onQuoteReceived(2L, 1)).isTrue();
    }

    @Test
    @DisplayName("a first response window closes on the first quote")
    void aFirstResponseWindowClosesOnTheFirstQuote() {
        strategy.onRfqOpened(1L, FIRST_RESPONSE, 0L);

        assertThat(strategy.onQuoteReceived(1L, 0)).isFalse();
        assertThat(strategy.onQuoteReceived(1L, 1)).isTrue();
    }

    @Test
    @DisplayName("a requester close window has no close but its bound and never closes on a quote")
    void aRequesterCloseWindowHasNoCloseButItsBoundAndNeverClosesOnAQuote() {
        assertThat(strategy.onRfqOpened(1L, REQUESTER_CLOSE, 0L)).isEqualTo(Long.MAX_VALUE);
        assertThat(strategy.onQuoteReceived(1L, 5)).isFalse();
    }

    @Test
    @DisplayName("the requests expire time sets the close whatever the window type")
    void theRequestsExpireTimeSetsTheCloseWhateverTheWindowType() {
        long expiry = NOW + 5_000L;
        assertThat(strategy.onRfqOpened(1L, TIMER, expiry)).isEqualTo(expiry);
        assertThat(strategy.onRfqOpened(2L, REQUESTER_CLOSE, expiry)).isEqualTo(expiry);
        assertThat(strategy.onRfqOpened(3L, MIN_DEALER, expiry)).isEqualTo(expiry);
        // The threshold still applies to an RFQ with its own expiry.
        assertThat(strategy.onQuoteReceived(3L, 3)).isTrue();
    }

    @Test
    @DisplayName("an rfq that ended before its threshold is forgotten")
    void anRfqThatEndedBeforeItsThresholdIsForgotten() {
        strategy.onRfqOpened(1L, FIRST_RESPONSE, 0L);

        strategy.onRfqClosed(1L);

        assertThat(strategy.onQuoteReceived(1L, 1)).isFalse();
    }
}
