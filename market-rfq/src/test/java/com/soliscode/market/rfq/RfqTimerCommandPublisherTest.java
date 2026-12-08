/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.Transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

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

    /// T-0304: `timer-batch-size` caps the timers fired per tick; the rest fire on the next ticks,
    /// in deadline order.
    @Test
    @DisplayName("fire expired fires at most the timer batch and the rest next tick")
    void fireExpiredFiresAtMostTheTimerBatchAndTheRestNextTick() {
        long now = 1_000_000L;
        for (long rfq = 1; rfq <= 5; rfq++) {
            publisher.scheduleWindowExpiry(rfq, now - 100 + rfq);
        }

        assertThat(publisher.fireExpired(now, 3, 50)).isEqualTo(3);
        assertThat(sentCommands).extracting(RfqCommand::rfqId).containsExactly(1L, 2L, 3L);
        assertThat(publisher.fireExpired(now, 3, 50)).isEqualTo(2);
        assertThat(sentCommands).extracting(RfqCommand::rfqId).containsExactly(1L, 2L, 3L, 4L, 5L);
    }

    /// T-0304: `expiry-batch-size` caps the quote expiries fired per tick. A quote expiry beyond it
    /// stays at the head of the queue, so the timers behind it wait for the next tick too.
    @Test
    @DisplayName("fire expired fires at most the expiry batch of quote expiries")
    void fireExpiredFiresAtMostTheExpiryBatchOfQuoteExpiries() {
        long now = 1_000_000L;
        publisher.scheduleQuoteExpiry(1L, 11L, now - 50);
        publisher.scheduleQuoteExpiry(1L, 12L, now - 40);
        publisher.scheduleQuoteExpiry(1L, 13L, now - 30);
        publisher.scheduleWindowExpiry(2L, now - 20);

        assertThat(publisher.fireExpired(now, 50, 2)).isEqualTo(2);
        assertThat(sentCommands).extracting(RfqCommand::quoteId).containsExactly(11L, 12L);
        assertThat(publisher.fireExpired(now, 50, 2)).isEqualTo(2);
        assertThat(sentCommands).extracting(RfqCommand::quoteId).containsExactly(11L, 12L, 13L, 0L);
        assertThat(publisher.fireExpired(now, 50, 2)).isZero();
    }

    @Test
    @DisplayName("fire expired sends window expiry when deadline passed")
    void fireExpiredSendsWindowExpiryWhenDeadlinePassed() {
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
    @DisplayName("fire expired sends quote expiry with correct quote id")
    void fireExpiredSendsQuoteExpiryWithCorrectQuoteId() {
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
    @DisplayName("fire expired sends selection timeout")
    void fireExpiredSendsSelectionTimeout() {
        long now = System.currentTimeMillis();
        publisher.scheduleSelectionTimeout(3L, now - 1);

        publisher.fireExpired(now);

        assertThat(sentCommands).hasSize(1);
        assertThat(sentCommands.get(0).timerType()).isEqualTo(3); // SELECTION_TIMEOUT
    }

    @Test
    @DisplayName("fire expired sends negotiation timeout")
    void fireExpiredSendsNegotiationTimeout() {
        long now = System.currentTimeMillis();
        publisher.scheduleNegotiationTimeout(4L, now - 1);

        publisher.fireExpired(now);

        assertThat(sentCommands).hasSize(1);
        assertThat(sentCommands.get(0).timerType()).isEqualTo(4); // NEGOTIATION_TIMEOUT
    }

    @Test
    @DisplayName("fire expired does not fire when deadline is in future")
    void fireExpiredDoesNotFireWhenDeadlineIsInFuture() {
        long now = System.currentTimeMillis();
        publisher.scheduleWindowExpiry(5L, now + 60_000);

        publisher.fireExpired(now);

        assertThat(sentCommands).isEmpty();
    }

    @Test
    @DisplayName("fire expired fires multiple in deadline order")
    void fireExpiredFiresMultipleInDeadlineOrder() {
        long now = System.currentTimeMillis();
        publisher.scheduleSelectionTimeout(10L, now - 200);
        publisher.scheduleWindowExpiry(11L, now - 100);

        publisher.fireExpired(now);

        assertThat(sentCommands).hasSize(2);
        assertThat(sentCommands.get(0).rfqId()).isEqualTo(10L); // earlier deadline first
        assertThat(sentCommands.get(1).rfqId()).isEqualTo(11L);
    }

    @Test
    @DisplayName("fire expired logs warn when transport returns false")
    void fireExpiredLogsWarnWhenTransportReturnsFalse() {
        transportReturns = false;
        long now = System.currentTimeMillis();
        publisher.scheduleWindowExpiry(6L, now - 1);

        // Must not throw even when send returns false
        publisher.fireExpired(now);

        assertThat(sentCommands).hasSize(1); // send was still called
    }

    /// T-0361 (Rule Q-S-6's tie): at the same deadline the window close fires before a quote expiry,
    /// whatever the order they were armed in, also with an earlier timer queued (a heap keeps no order
    /// between equal keys: with [A, W, Q] queued, taking A could put Q ahead of W).
    @Test
    @DisplayName("at the same deadline the window close fires before a quote expiry")
    void atTheSameDeadlineTheWindowCloseFiresBeforeAQuoteExpiry() {
        long deadline = 1_000_000L;
        publisher.scheduleWindowExpiry(9L, deadline - 1);
        publisher.scheduleQuoteExpiry(1L, 11L, deadline);
        publisher.scheduleWindowExpiry(1L, deadline);
        publisher.scheduleQuoteExpiry(1L, 12L, deadline);

        publisher.fireExpired(deadline);

        assertThat(sentCommands).extracting(RfqCommand::rfqId, RfqCommand::timerType)
                .containsExactly(tuple(9L, 1), tuple(1L, 1),
                        tuple(1L, 2), tuple(1L, 2));
    }


    /// ADR 065 (T-0310): a due timer is never dropped for a full queue: it is kept and offered again at the
    /// next pass, in deadline order, and the pass never blocks; each timer command carries its deadline.
    @Test
    @DisplayName("a due timer is kept for a full queue and offered again at the next pass with its deadline")
    void aDueTimerIsKeptForAFullQueueAndOfferedAgainAtTheNextPassWithItsDeadline() {
        java.util.List<RfqCommand> taken = new java.util.ArrayList<>();
        boolean[] full = {true};
        RfqTimerCommandPublisher timers = new RfqTimerCommandPublisher(new Transport<>() {
            @Override public boolean send(final RfqCommand command) {
                if (full[0]) {
                    return false;
                }
                taken.add(command);
                return true;
            }
            @Override public @org.jspecify.annotations.Nullable RfqEvent poll() { return null; }
            @Override public int drain(final java.util.function.Consumer<RfqEvent> handler, final int limit) {
                return 0;
            }
            @Override public void close() { }
        });
        timers.scheduleWindowExpiry(1L, 100L);
        timers.scheduleSelectionTimeout(2L, 200L, 3L);

        assertThat(timers.fireExpired(1_000L, 10, 10)).isZero();
        assertThat(timers.keptForFullQueue()).isEqualTo(1L);
        assertThat(timers.pendingTimerCount()).isEqualTo(2);

        full[0] = false;
        assertThat(timers.fireExpired(1_000L, 10, 10)).isEqualTo(2);
        assertThat(taken).extracting(RfqCommand::rfqId, RfqCommand::timerType, RfqCommand::expireTimeMs)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(1L, 1, 100L),
                        org.assertj.core.groups.Tuple.tuple(2L, 3, 200L));
        assertThat(taken.get(1).quoteId()).as("the selection generation").isEqualTo(3L);
    }
}
