package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.Transport;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class RfqTimerCommandPublisherTest {

    private final List<RfqCommand> sentCommands = new ArrayList<>();
    private boolean transportReturns = true;

    private final Transport<RfqCommand, RfqEvent> capturingTransport =
            new Transport<>() {
                @Override public boolean send(final RfqCommand cmd) {
                    sentCommands.add(cmd);
                    return transportReturns;
                }
                @Override public RfqEvent poll() { return null; }
                @Override public int drain(final @NonNull Consumer<RfqEvent> h, final int limit) { return 0; }
                @Override public void close() {}
            };

    private RfqTimerCommandPublisher publisher;

    @BeforeEach
    void setUp() {
        publisher = new RfqTimerCommandPublisher(capturingTransport);
    }

    @Test
    void fireExpired_sendsWindowExpiry_whenDeadlinePassed() {
        long now = System.currentTimeMillis();
        publisher.scheduleWindowExpiry(1L, now - 100);

        publisher.fireExpired(now);

        assertThat(sentCommands).hasSize(1);
        RfqCommand cmd = sentCommands.get(0);
        assertThat(cmd.commandType()).isEqualTo(5); // TIMER_EXPIRY
        assertThat(cmd.rfqId()).isEqualTo(1L);
        assertThat(cmd.timerType()).isEqualTo(1); // WINDOW_EXPIRED
    }

    @Test
    void fireExpired_sendsQuoteExpiry_withCorrectQuoteId() {
        long now = System.currentTimeMillis();
        publisher.scheduleQuoteExpiry(2L, 999L, now - 50);

        publisher.fireExpired(now);

        assertThat(sentCommands).hasSize(1);
        RfqCommand cmd = sentCommands.get(0);
        assertThat(cmd.rfqId()).isEqualTo(2L);
        assertThat(cmd.quoteId()).isEqualTo(999L);
        assertThat(cmd.timerType()).isEqualTo(2); // QUOTE_EXPIRED
    }

    @Test
    void fireExpired_sendsSelectionTimeout() {
        long now = System.currentTimeMillis();
        publisher.scheduleSelectionTimeout(3L, now - 1);

        publisher.fireExpired(now);

        assertThat(sentCommands).hasSize(1);
        assertThat(sentCommands.get(0).timerType()).isEqualTo(3); // SELECTION_TIMEOUT
    }

    @Test
    void fireExpired_sendsNegotiationTimeout() {
        long now = System.currentTimeMillis();
        publisher.scheduleNegotiationTimeout(4L, now - 1);

        publisher.fireExpired(now);

        assertThat(sentCommands).hasSize(1);
        assertThat(sentCommands.get(0).timerType()).isEqualTo(4); // NEGOTIATION_TIMEOUT
    }

    @Test
    void fireExpired_doesNotFire_whenDeadlineIsInFuture() {
        long now = System.currentTimeMillis();
        publisher.scheduleWindowExpiry(5L, now + 60_000);

        publisher.fireExpired(now);

        assertThat(sentCommands).isEmpty();
    }

    @Test
    void fireExpired_firesMultiple_inDeadlineOrder() {
        long now = System.currentTimeMillis();
        publisher.scheduleSelectionTimeout(10L, now - 200);
        publisher.scheduleWindowExpiry(11L, now - 100);

        publisher.fireExpired(now);

        assertThat(sentCommands).hasSize(2);
        assertThat(sentCommands.get(0).rfqId()).isEqualTo(10L); // earlier deadline first
        assertThat(sentCommands.get(1).rfqId()).isEqualTo(11L);
    }

    @Test
    void fireExpired_logsWarn_whenTransportReturnsFalse() {
        transportReturns = false;
        long now = System.currentTimeMillis();
        publisher.scheduleWindowExpiry(6L, now - 1);

        // Must not throw even when send returns false
        publisher.fireExpired(now);

        assertThat(sentCommands).hasSize(1); // send was still called
    }
}
