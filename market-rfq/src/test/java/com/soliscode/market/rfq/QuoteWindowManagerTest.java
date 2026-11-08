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
import com.soliscode.market.api.Transport;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class QuoteWindowManagerTest {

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
        long deadline = manager.openWindow(1L, 42, 0);
        assertThat(deadline).isEqualTo(expectedDeadline);
    }

    @Test
    @DisplayName("should cap deadline at max timer seconds")
    void shouldCapDeadlineAtMaxTimerSeconds() {
        long farFuture = System.currentTimeMillis() + 999_000;
        QuoteWindowStrategy strategy = new StubStrategy(farFuture, false);
        QuoteWindowManager manager = new QuoteWindowManager(strategy, timerPublisher, 120);
        long deadline = manager.openWindow(1L, 42, 0);

        long maxDeadline = System.currentTimeMillis() + 120_000 + 1000; // 1s tolerance
        assertThat(deadline).isLessThanOrEqualTo(maxDeadline);
    }

    @Test
    @DisplayName("should accept requester expiry within max")
    void shouldAcceptRequesterExpiryWithinMax() {
        long requestedExpiry = System.currentTimeMillis() + 60_000;
        QuoteWindowStrategy strategy = new StubStrategy(requestedExpiry, false);
        QuoteWindowManager manager = new QuoteWindowManager(strategy, timerPublisher, 120);
        long deadline = manager.openWindow(1L, 42, requestedExpiry);
        assertThat(deadline).isEqualTo(requestedExpiry);
    }

    @Test
    @DisplayName("should schedule timer when strategy returns finite deadline")
    void shouldScheduleTimerWhenStrategyReturnsFiniteDeadline() {
        long expectedDeadline = System.currentTimeMillis() + 30_000;
        QuoteWindowStrategy strategy = new StubStrategy(expectedDeadline, false);
        QuoteWindowManager manager = new QuoteWindowManager(strategy, timerPublisher, 120);
        manager.openWindow(1L, 42, 0);
        timerPublisher.fireExpired(expectedDeadline);
        assertThat(recordingTransport.sent).hasSize(1);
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
