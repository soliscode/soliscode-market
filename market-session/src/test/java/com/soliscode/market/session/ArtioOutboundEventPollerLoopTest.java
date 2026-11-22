/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.EventLogTailer;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.Transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0425: the outbound-event poller's poll loop: events from the transport or, once its reader
/// may be opened, from the event journal; a pause and the test reset's skip to the journal's tail;
/// an event the routing holds back; an event that throws; and the warning of a lag behind the
/// journal's tail. Each event is a BEST_PRICES marker, whose routing is seen in the best-price cache.
@Tag("unit")
class ArtioOutboundEventPollerLoopTest {

    private static final long WAIT_MILLIS = 5_000L;

    private final BestPriceCache prices = new BestPriceCache(64);
    private final Transport<MatchingCommand, MatchingEvent> transport = transport();
    private final ArrayDeque<MatchingEvent> fromTransport = new ArrayDeque<>();
    private @Nullable ArtioOutboundEventPoller poller;

    @AfterEach
    void tearDown() {
        if (poller != null) {
            poller.stop();
        }
    }

    @Test
    @DisplayName("without a journal the poller routes what the transport delivers")
    void withoutAJournalThePollerRoutesTheTransportsEvents() {
        synchronized (fromTransport) {
            fromTransport.add(bestPrices(1, 101L));
        }
        start(newPoller());

        awaitBid(1, 101L);
    }

    @Test
    @DisplayName("the journal's reader is opened only once it may be, and its events are routed")
    void theJournalsReaderIsOpenedOnlyOnceItMayBe() {
        FakeTailer tailer = new FakeTailer();
        tailer.add(bestPrices(2, 202L));
        AtomicBoolean ready = new AtomicBoolean();
        AtomicInteger opened = new AtomicInteger();
        ArtioOutboundEventPoller p = newPoller();
        p.setEventJournal(() -> {
            opened.incrementAndGet();
            return tailer;
        }, ready::get, null);
        start(p);

        sleep(50L);
        assertThat(opened).as("not before the rebuild is done").hasValue(0);
        ready.set(true);
        awaitBid(2, 202L);
        assertThat(opened).hasValue(1);
    }

    @Test
    @DisplayName("while paused nothing is routed, and the reset's skip passes over the journal's events")
    void whilePausedNothingIsRoutedAndTheSkipPassesOverTheJournal() {
        FakeTailer tailer = new FakeTailer();
        ArtioOutboundEventPoller p = newPoller();
        p.setEventJournal(() -> tailer, () -> true, null);
        start(p);
        tailer.add(bestPrices(3, 1L));
        awaitBid(3, 1L);

        p.pause();
        tailer.add(bestPrices(3, 2L));
        sleep(50L);
        assertThat(prices.getBestBid(3)).as("paused").isEqualTo(1L);
        assertThat(p.skipJournalToTail(Duration.ofMillis(WAIT_MILLIS))).isTrue();
        p.resume();
        tailer.add(bestPrices(3, 3L));
        awaitBid(3, 3L);
        assertThat(tailer.polledAll()).isTrue();
    }

    @Test
    @DisplayName("the reset's skip with no journal reader open only clears the request")
    void theSkipWithNoReaderOnlyClearsTheRequest() {
        start(newPoller());
        assertThat(poller().skipJournalToTail(Duration.ofMillis(WAIT_MILLIS))).isTrue();
    }

    @Test
    @DisplayName("an event the routing holds back is routed once admitted")
    void anEventTheRoutingHoldsBackIsRoutedOnceAdmitted() {
        AtomicBoolean admit = new AtomicBoolean();
        ArtioOutboundEventPoller p = newPoller();
        p.setRouting(new ReplicaRouting() {
            @Override
            public boolean admit(final MatchingEvent event) {
                return admit.get();
            }

            @Override
            public boolean following() {
                return true;
            }

            @Override
            public boolean uncertain(final MatchingEvent event) {
                return false;
            }
        });
        synchronized (fromTransport) {
            fromTransport.add(bestPrices(4, 404L));
        }
        start(p);

        sleep(50L);
        assertThat(prices.getBestBid(4)).as("held").isNotEqualTo(404L);
        admit.set(true);
        awaitBid(4, 404L);
    }

    @Test
    @DisplayName("an event that throws does not stop the loop")
    void anEventThatThrowsDoesNotStopTheLoop() {
        MatchingEvent broken = mock(MatchingEvent.class);
        when(broken.eventType()).thenThrow(new IllegalStateException("broken event"));
        synchronized (fromTransport) {
            fromTransport.add(broken);
            fromTransport.add(bestPrices(5, 505L));
        }
        start(newPoller());

        awaitBid(5, 505L);
    }

    @Test
    @DisplayName("a poller behind the journal's tail measures and publishes its lag")
    void aPollerBehindTheTailMeasuresItsLag() {
        FakeTailer tailer = new FakeTailer();
        tailer.tail = 1_000L;
        ArtioOutboundEventPoller p = newPoller();
        p.setJournalLagAlertMillis(1L);
        p.setEventJournal(() -> tailer, () -> true, null);
        sleep(20L); // the poller has not been at the tail since it was made
        for (int i = 1; i <= 300; i++) {
            tailer.add(bestPrices(6, i));
        }
        start(p);

        awaitBid(6, 300L);
        assertThat(tailer.tailReads.get()).as("measured at its 256th event and again when it warned")
                .isGreaterThanOrEqualTo(2);
    }

    @Test
    @DisplayName("a poller whose lag cannot be measured goes on routing")
    void aPollerWhoseLagCannotBeMeasuredGoesOnRouting() {
        FakeTailer tailer = new FakeTailer();
        tailer.tailFails = true;
        ArtioOutboundEventPoller p = newPoller();
        p.setJournalLagAlertMillis(1L);
        p.setEventJournal(() -> tailer, () -> true, null);
        sleep(20L);
        for (int i = 1; i <= 300; i++) {
            tailer.add(bestPrices(7, i));
        }
        start(p);

        awaitBid(7, 300L);
        assertThat(tailer.tailReads.get()).isPositive();
        assertThat(p.journalLagEvents()).isZero();
    }

    @Test
    @DisplayName("a poller at the journal's tail every 256 events counts as caught up")
    void aPollerAtTheTailCountsAsCaughtUp() {
        FakeTailer tailer = new FakeTailer();
        tailer.tail = -1L; // unknown: measured as no lag
        ArtioOutboundEventPoller p = newPoller();
        p.setEventJournal(() -> tailer, () -> true, null);
        for (int i = 1; i <= 300; i++) {
            tailer.add(bestPrices(8, i));
        }
        start(p);

        awaitBid(8, 300L);
        assertThat(tailer.tailReads.get()).as("only the check at its 256th event").isEqualTo(1);
        assertThat(p.journalLagEvents()).isZero();
    }

    // --------------------------------------------------------------- helpers

    private ArtioOutboundEventPoller newPoller() {
        ArtioOutboundEventPoller p = new ArtioOutboundEventPoller(transport, new OrderContextStore(),
                mock(ArtioExecutionReportBuilder.class), new HashMap<>(), mock(PendingCancelAllRegistry.class),
                null, null, null, null, mock(ArtioMarketAcceptor.class), participant -> null,
                mock(OeOutboundSender.class));
        p.setBestPriceCache(prices);
        return p;
    }

    private void start(final ArtioOutboundEventPoller p) {
        poller = p;
        p.start();
    }

    private ArtioOutboundEventPoller poller() {
        assertThat(poller).isNotNull();
        return java.util.Objects.requireNonNull(poller);
    }

    @SuppressWarnings("unchecked")
    private Transport<MatchingCommand, MatchingEvent> transport() {
        Transport<MatchingCommand, MatchingEvent> t = mock(Transport.class);
        when(t.poll()).thenAnswer(invocation -> {
            synchronized (fromTransport) {
                return fromTransport.poll();
            }
        });
        return t;
    }

    private void awaitBid(final int instrumentId, final long bid) {
        await(() -> prices.getBestBid(instrumentId) == bid);
        assertThat(prices.getBestBid(instrumentId)).isEqualTo(bid);
    }

    private static void await(final BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + WAIT_MILLIS;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            sleep(2L);
        }
    }

    private static void sleep(final long millis) {
        LockSupport.parkNanos(millis * 1_000_000L);
    }

    private static MatchingEvent bestPrices(final int instrumentId, final long bid) {
        MatchingEvent event = mock(MatchingEvent.class);
        when(event.eventType()).thenReturn(EventType.BEST_PRICES.wireValue());
        when(event.orderId()).thenReturn((long) instrumentId);
        when(event.fillPrice()).thenReturn(bid);
        when(event.fillQuantity()).thenReturn(bid + 1);
        return event;
    }

    /// A journal reader over a queue the test fills; its position is the count of events read.
    private static final class FakeTailer implements EventLogTailer {
        private final ArrayDeque<MatchingEvent> events = new ArrayDeque<>();
        private volatile long position;
        private volatile long tail;
        private volatile boolean tailFails;
        private final AtomicInteger tailReads = new AtomicInteger();

        synchronized void add(final MatchingEvent event) {
            events.add(event);
        }

        synchronized boolean polledAll() {
            return events.isEmpty();
        }

        @Override
        public synchronized @Nullable MatchingEvent poll() {
            MatchingEvent event = events.poll();
            if (event != null) {
                position++;
            }
            return event;
        }

        @Override
        public long currentPosition() {
            return position;
        }

        @Override
        public long tailPosition() {
            tailReads.incrementAndGet();
            if (tailFails) {
                throw new IllegalStateException("no tail");
            }
            return tail;
        }
    }
}
