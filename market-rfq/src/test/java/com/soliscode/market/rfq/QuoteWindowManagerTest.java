/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.QuoteWindowStrategy;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.Transport;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class QuoteWindowManagerTest {

    private static final long NOW = 1_800_000_000_000L;
    /// T-0361: a strategy that takes the requested expiry as the close.
    private static final QuoteWindowStrategy ECHO = new QuoteWindowStrategy() {
        @Override public long onRfqOpened(final long rfqId, final int instrumentId, final long requestedExpiry) {
            return requestedExpiry > 0 ? requestedExpiry : NOW + 30_000L;
        }
        @Override public boolean onQuoteReceived(final long rfqId, final int quoteCount) { return false; }
    };

    private final RecordingTransport recordingTransport = new RecordingTransport();
    private final RfqTimerCommandPublisher timerPublisher = new RfqTimerCommandPublisher(recordingTransport);

    // --- AC-RFQ-09/10/11: Window management ---

    @Test
    @DisplayName("should delegate on quote received to strategy")
    void shouldDelegateOnQuoteReceivedToStrategy() {
        QuoteWindowStrategy strategy = new StubStrategy(0, true);
        QuoteWindowManager manager = new QuoteWindowManager(strategy, timerPublisher, 120);
        boolean close = manager.onQuoteReceived(1L, 1);
        assertThat(close).isTrue();
    }

    @Test
    @DisplayName("should return false when strategy returns false")
    void shouldReturnFalseWhenStrategyReturnsFalse() {
        QuoteWindowStrategy strategy = new StubStrategy(0, false);
        QuoteWindowManager manager = new QuoteWindowManager(strategy, timerPublisher, 120);
        boolean close = manager.onQuoteReceived(1L, 2);
        assertThat(close).isFalse();
    }

    @Test
    @DisplayName("should compute deadline from strategy")
    void shouldComputeDeadlineFromStrategy() {
        long expectedDeadline = System.currentTimeMillis() + 30_000;
        QuoteWindowStrategy strategy = new StubStrategy(expectedDeadline, false);
        QuoteWindowManager manager = new QuoteWindowManager(strategy, timerPublisher, 120);
        long deadline = manager.openWindow(1L, 42, 0, System.currentTimeMillis());
        assertThat(deadline).isEqualTo(expectedDeadline);
    }

    @Test
    @DisplayName("should cap deadline at max timer seconds")
    void shouldCapDeadlineAtMaxTimerSeconds() {
        long farFuture = System.currentTimeMillis() + 999_000;
        QuoteWindowStrategy strategy = new StubStrategy(farFuture, false);
        QuoteWindowManager manager = new QuoteWindowManager(strategy, timerPublisher, 120);
        long deadline = manager.openWindow(1L, 42, 0, System.currentTimeMillis());

        long maxDeadline = System.currentTimeMillis() + 120_000 + 1000; // 1s tolerance
        assertThat(deadline).isLessThanOrEqualTo(maxDeadline);
    }

    @Test
    @DisplayName("should accept requester expiry within max")
    void shouldAcceptRequesterExpiryWithinMax() {
        long requestedExpiry = System.currentTimeMillis() + 60_000;
        QuoteWindowStrategy strategy = new StubStrategy(requestedExpiry, false);
        QuoteWindowManager manager = new QuoteWindowManager(strategy, timerPublisher, 120);
        long deadline = manager.openWindow(1L, 42, requestedExpiry, System.currentTimeMillis());
        assertThat(deadline).isEqualTo(requestedExpiry);
    }

    @Test
    @DisplayName("should schedule timer when strategy returns finite deadline")
    void shouldScheduleTimerWhenStrategyReturnsFiniteDeadline() {
        long expectedDeadline = System.currentTimeMillis() + 30_000;
        QuoteWindowStrategy strategy = new StubStrategy(expectedDeadline, false);
        QuoteWindowManager manager = new QuoteWindowManager(strategy, timerPublisher, 120);
        manager.openWindow(1L, 42, 0, System.currentTimeMillis());
        timerPublisher.fireExpired(expectedDeadline);
        assertThat(recordingTransport.sent).hasSize(1);
    }

    // --- T-0361 (Rule W-1): the minimum ---

    @Test
    @DisplayName("a requested expiry closer than the minimum is raised to it before the strategy sees it")
    void aRequestedExpiryCloserThanTheMinimumIsRaisedToIt() {
        QuoteWindowManager manager = new QuoteWindowManager(ECHO, timerPublisher, 120);
        manager.setMinTimerSeconds(10);

        assertThat(manager.openWindow(1L, 42, NOW + 1_000L, NOW)).isEqualTo(NOW + 10_000L);
        assertThat(manager.openWindow(2L, 42, NOW + 10_000L, NOW)).as("at the minimum").isEqualTo(NOW + 10_000L);
        assertThat(manager.openWindow(3L, 42, NOW + 50_000L, NOW)).as("above it").isEqualTo(NOW + 50_000L);
    }

    @Test
    @DisplayName("the maximum still cuts a requested expiry with a minimum set, and no expiry is left alone")
    void theMaximumStillCutsARequestedExpiryAndNoExpiryIsLeftAlone() {
        QuoteWindowManager manager = new QuoteWindowManager(ECHO, timerPublisher, 120);
        manager.setMinTimerSeconds(60);

        assertThat(manager.openWindow(1L, 42, NOW + 999_000L, NOW)).isEqualTo(NOW + 120_000L);
        assertThat(manager.openWindow(2L, 42, 0, NOW)).as("the strategy's own window").isEqualTo(NOW + 30_000L);
    }

    @Test
    @DisplayName("no minimum by default, and a negative one is taken as none")
    void noMinimumByDefaultAndANegativeOneIsTakenAsNone() {
        QuoteWindowManager manager = new QuoteWindowManager(ECHO, timerPublisher, 120);
        assertThat(manager.openWindow(1L, 42, NOW + 1L, NOW)).isEqualTo(NOW + 1L);

        manager.setMinTimerSeconds(-5);
        assertThat(manager.openWindow(2L, 42, NOW + 1L, NOW)).isEqualTo(NOW + 1L);
    }

    // --- ADR 065 (T-0310): the window from the RFQ's own facts and the logged time ---

    @Test
    @DisplayName("a timer window closes its duration after the logged time, capped, and arms nothing itself")
    void aTimerWindowClosesItsDurationAfterTheLoggedTimeCappedAndArmsNothingItself() {
        QuoteWindowManager manager = new QuoteWindowManager(120);
        assertThat(manager.openWindow(1L, 42, RfqWindowType.TIMER, 30_000L, 0L, NOW)).isEqualTo(NOW + 30_000L);
        assertThat(manager.openWindow(2L, 42, RfqWindowType.TIMER, 999_000L, 0L, NOW)).isEqualTo(NOW + 120_000L);
        assertThat(manager.openWindow(3L, 42, RfqWindowType.TIMER, 0L, 0L, NOW)).as("no duration: the cap")
                .isEqualTo(NOW + 120_000L);
        manager.setMaxTimerSeconds(60);
        assertThat(manager.openWindow(4L, 42, RfqWindowType.TIMER, 90_000L, 0L, NOW)).isEqualTo(NOW + 60_000L);
        timerPublisher.fireExpired(Long.MAX_VALUE);
        assertThat(recordingTransport.sent).isEmpty();
    }

    @Test
    @DisplayName("the requests expire time sets the close whatever the type, raised to the minimum")
    void theRequestsExpireTimeSetsTheCloseWhateverTheType() {
        QuoteWindowManager manager = new QuoteWindowManager(120);
        manager.setMinTimerSeconds(10);
        assertThat(manager.openWindow(1L, 42, RfqWindowType.REQUESTER_CLOSE, 0L, NOW + 50_000L, NOW))
                .isEqualTo(NOW + 50_000L);
        assertThat(manager.openWindow(2L, 42, RfqWindowType.MIN_DEALER, 30_000L, NOW + 1_000L, NOW))
                .isEqualTo(NOW + 10_000L);
        assertThat(manager.openWindow(3L, 42, RfqWindowType.REQUESTER_CLOSE, 30_000L, 0L, NOW))
                .as("the requester closes it: the cap is its bound").isEqualTo(NOW + 120_000L);
    }

    @Test
    @DisplayName("a quote closes a min dealer window at its minimum and a first response window at once")
    void aQuoteClosesAMinDealerWindowAtItsMinimumAndAFirstResponseWindowAtOnce() {
        QuoteWindowManager manager = new QuoteWindowManager(120);
        assertThat(manager.onQuoteReceived(1L, RfqWindowType.MIN_DEALER, 2, 1)).isFalse();
        assertThat(manager.onQuoteReceived(1L, RfqWindowType.MIN_DEALER, 2, 2)).isTrue();
        assertThat(manager.onQuoteReceived(1L, RfqWindowType.FIRST_RESPONSE, 5, 1)).isTrue();
        assertThat(manager.onQuoteReceived(1L, RfqWindowType.TIMER, 1, 9)).isFalse();
        assertThat(manager.onQuoteReceived(1L, RfqWindowType.REQUESTER_CLOSE, 1, 9)).isFalse();
        assertThat(manager.onQuoteReceived(1L, null, 1, 9)).as("no type and no strategy").isFalse();
        manager.onRfqClosed(1L);
    }

    /// Stub QuoteWindowStrategy that returns fixed values.
    private static class StubStrategy implements QuoteWindowStrategy {
        private final long deadlineToReturn;
        private final boolean closeOnQuote;

        StubStrategy(final long deadlineToReturnArg, final boolean closeOnQuoteArg) {
            this.deadlineToReturn = deadlineToReturnArg;
            this.closeOnQuote = closeOnQuoteArg;
        }

        @Override
        public long onRfqOpened(final long rfqId, final int instrumentId, final long requestedExpiry) {
            return deadlineToReturn;
        }

        @Override
        public boolean onQuoteReceived(final long rfqId, final int tradeableQuoteCount) {
            return closeOnQuote;
        }
    }

    /// Minimal Transport that records sent commands.
    private static final class RecordingTransport implements Transport<RfqCommand, RfqEvent> {
        final List<RfqCommand> sent = new ArrayList<>();

        @Override
        public boolean send(final RfqCommand command) {
            sent.add(command);
            return true;
        }

        @Override
        public @Nullable RfqEvent poll() {
            return null;
        }

        @Override
        public int drain(final Consumer<RfqEvent> handler, final int limit) {
            return 0;
        }

        @Override
        public void close() {
        }
    }
}
