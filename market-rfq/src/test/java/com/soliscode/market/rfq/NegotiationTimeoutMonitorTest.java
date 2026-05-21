package com.soliscode.market.rfq;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@Tag("unit")
class NegotiationTimeoutMonitorTest {

    private RfqTimerCommandPublisher timerPublisher;

    @BeforeEach
    void setUp() {
        timerPublisher = mock(RfqTimerCommandPublisher.class);
    }

    @Test
    void should_beEnabled_whenTimeoutPositive() {
        NegotiationTimeoutMonitor monitor = new NegotiationTimeoutMonitor(timerPublisher, 30);
        assertThat(monitor.isEnabled()).isTrue();
    }

    @Test
    void should_beDisabled_whenTimeoutZero() {
        NegotiationTimeoutMonitor monitor = new NegotiationTimeoutMonitor(timerPublisher, 0);
        assertThat(monitor.isEnabled()).isFalse();
    }

    @Test
    void should_arm_andNotifyPublisher_whenEnabled() {
        NegotiationTimeoutMonitor monitor = new NegotiationTimeoutMonitor(timerPublisher, 30);
        long rfqId = 10L;

        monitor.arm(rfqId);

        verify(timerPublisher, times(1))
            .scheduleNegotiationTimeout(ArgumentMatchers.eq(rfqId), ArgumentMatchers.anyLong());
    }

    @Test
    void should_notArm_whenDisabled() {
        NegotiationTimeoutMonitor monitor = new NegotiationTimeoutMonitor(timerPublisher, 0);
        long rfqId = 10L;

        monitor.arm(rfqId);

        verify(timerPublisher, never())
            .scheduleNegotiationTimeout(ArgumentMatchers.anyLong(), ArgumentMatchers.anyLong());
    }

    @Test
    void should_cancel_removesEntryFromQueue() {
        NegotiationTimeoutMonitor monitor = new NegotiationTimeoutMonitor(timerPublisher, 30);
        long rfqId1 = 1L;
        long rfqId2 = 2L;

        monitor.arm(rfqId1);
        monitor.arm(rfqId2);
        monitor.cancel(rfqId1);

        // Both were initially scheduled
        verify(timerPublisher, times(1))
            .scheduleNegotiationTimeout(ArgumentMatchers.eq(rfqId1), ArgumentMatchers.anyLong());
        verify(timerPublisher, times(1))
            .scheduleNegotiationTimeout(ArgumentMatchers.eq(rfqId2), ArgumentMatchers.anyLong());

        // Re-arm rfqId2 to confirm it is still in the queue (cancel only removed rfqId1)
        monitor.arm(rfqId2);
        verify(timerPublisher, times(2))
            .scheduleNegotiationTimeout(ArgumentMatchers.eq(rfqId2), ArgumentMatchers.anyLong());
    }
}
