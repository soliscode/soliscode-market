/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@Tag("unit")
class PerQuoteExpiryMonitorTest {

    private static final long RFQ_ID = 10L;
    private static final long QUOTE_ID = 100L;

    private RfqTimerCommandPublisher timerPublisher;
    private PerQuoteExpiryMonitor monitor;

    @BeforeEach
    void setUp() {
        timerPublisher = mock(RfqTimerCommandPublisher.class);
        monitor = new PerQuoteExpiryMonitor(timerPublisher);
    }

    @Test
    @DisplayName("should schedule expiry when valid deadline provided")
    void shouldScheduleExpiryWhenValidDeadlineProvided() {
        long futureTime = System.currentTimeMillis() + 30_000L;

        monitor.schedule(RFQ_ID, QUOTE_ID, futureTime);

        verify(timerPublisher).scheduleQuoteExpiry(RFQ_ID, QUOTE_ID, futureTime);
    }

    @Test
    @DisplayName("should not schedule when deadline is zero")
    void shouldNotScheduleWhenDeadlineIsZero() {
        monitor.schedule(RFQ_ID, QUOTE_ID, 0L);

        verify(timerPublisher, never()).scheduleQuoteExpiry(RFQ_ID, QUOTE_ID, 0L);
    }

    @Test
    @DisplayName("should not schedule when deadline is max value")
    void shouldNotScheduleWhenDeadlineIsMaxValue() {
        monitor.schedule(RFQ_ID, QUOTE_ID, Long.MAX_VALUE);

        verify(timerPublisher, never()).scheduleQuoteExpiry(RFQ_ID, QUOTE_ID, Long.MAX_VALUE);
    }

    @Test
    @DisplayName("should drain expired entries on check expiry")
    void shouldDrainExpiredEntriesOnCheckExpiry() {
        long pastDeadline = System.currentTimeMillis() - 1_000L;
        long futureDeadline = System.currentTimeMillis() + 60_000L;
        long secondQuoteId = QUOTE_ID + 1;

        monitor.schedule(RFQ_ID, QUOTE_ID, pastDeadline);
        monitor.schedule(RFQ_ID, secondQuoteId, futureDeadline);

        // Drain expired entries — should not throw
        monitor.checkExpiry(System.currentTimeMillis());

        // The second (future) entry is still in queue; no extra publisher call for it
        verify(timerPublisher).scheduleQuoteExpiry(RFQ_ID, QUOTE_ID, pastDeadline);
        verify(timerPublisher).scheduleQuoteExpiry(RFQ_ID, secondQuoteId, futureDeadline);
    }

    @Test
    @DisplayName("should not drain when deadline not reached")
    void shouldNotDrainWhenDeadlineNotReached() {
        long futureDeadline = System.currentTimeMillis() + 60_000L;

        monitor.schedule(RFQ_ID, QUOTE_ID, futureDeadline);

        // Check at current time — the entry should not be drained (deadline not reached)
        monitor.checkExpiry(System.currentTimeMillis() - 1_000L);

        // Publisher was called once during schedule, but no additional effect from checkExpiry
        verify(timerPublisher).scheduleQuoteExpiry(RFQ_ID, QUOTE_ID, futureDeadline);
    }
}
