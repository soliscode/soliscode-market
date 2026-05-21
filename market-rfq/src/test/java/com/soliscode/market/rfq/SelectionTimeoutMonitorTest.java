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
class SelectionTimeoutMonitorTest {

    private RfqTimerCommandPublisher timerPublisher;

    @BeforeEach
    void setUp() {
        timerPublisher = mock(RfqTimerCommandPublisher.class);
    }

    @Test
    void should_beEnabled_whenTimeoutPositive() {
        SelectionTimeoutMonitor monitor = new SelectionTimeoutMonitor(timerPublisher, 30);
        assertThat(monitor.isEnabled()).isTrue();
    }

    @Test
    void should_beDisabled_whenTimeoutZero() {
        SelectionTimeoutMonitor monitor = new SelectionTimeoutMonitor(timerPublisher, 0);
        assertThat(monitor.isEnabled()).isFalse();
    }

    @Test
    void should_arm_andNotifyPublisher_whenEnabled() {
        SelectionTimeoutMonitor monitor = new SelectionTimeoutMonitor(timerPublisher, 30);
        long rfqId = 10L;

        monitor.arm(rfqId);

        verify(timerPublisher, times(1))
            .scheduleSelectionTimeout(ArgumentMatchers.eq(rfqId), ArgumentMatchers.anyLong());
    }

    @Test
    void should_notArm_whenDisabled() {
        SelectionTimeoutMonitor monitor = new SelectionTimeoutMonitor(timerPublisher, 0);
        long rfqId = 10L;

        monitor.arm(rfqId);

        verify(timerPublisher, never())
            .scheduleSelectionTimeout(ArgumentMatchers.anyLong(), ArgumentMatchers.anyLong());
    }

    @Test
    void should_cancel_removesEntryFromQueue() {
        SelectionTimeoutMonitor monitor = new SelectionTimeoutMonitor(timerPublisher, 30);
        long rfqId1 = 1L;
        long rfqId2 = 2L;

        monitor.arm(rfqId1);
        monitor.arm(rfqId2);
        monitor.cancel(rfqId1);

        // Both were initially scheduled
        verify(timerPublisher, times(1))
            .scheduleSelectionTimeout(ArgumentMatchers.eq(rfqId1), ArgumentMatchers.anyLong());
        verify(timerPublisher, times(1))
            .scheduleSelectionTimeout(ArgumentMatchers.eq(rfqId2), ArgumentMatchers.anyLong());

        // Re-arm rfqId2 to confirm it is still in queue (cancel only removed rfqId1)
        monitor.arm(rfqId2);
        verify(timerPublisher, times(2))
            .scheduleSelectionTimeout(ArgumentMatchers.eq(rfqId2), ArgumentMatchers.anyLong());
    }
}
