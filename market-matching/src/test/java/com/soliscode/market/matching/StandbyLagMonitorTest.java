/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicLong;

import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// Tests for `StandbyLagMonitor`: lag computation, threshold warnings, counter updates.
/// Covers AC-MHA-3 (standby lag monitoring), AC-MHA-7 (lag metric published).
@Tag("unit")
class StandbyLagMonitorTest {

    private static final int VALUES_LENGTH = 4096 * 64;
    private static final int METADATA_LENGTH = VALUES_LENGTH * 4;

    private CountersManager countersManager;
    private int lagSequencesSlot;
    private int lagAlertCounterSlot;

    @BeforeEach
    void setUp() {
        countersManager = new CountersManager(
                new UnsafeBuffer(ByteBuffer.allocateDirect(METADATA_LENGTH)),
                new UnsafeBuffer(ByteBuffer.allocateDirect(VALUES_LENGTH)));
        lagSequencesSlot = countersManager.allocate("test.lag.sequences");
        lagAlertCounterSlot = countersManager.allocate("test.lag.alert.total");
    }

    /// Creates a minimal `InstrumentProcessor`[] where each entry only
    /// needs to answer `InstrumentProcessor.lastAppliedSeqNo()` for the
    /// lag-monitor logic under test. Mockito's inline mock-maker (default
    /// since v5) handles the `final` class — avoiding the deprecated
    /// [sun.misc.Unsafe.allocateInstance] previously used here.
    private InstrumentProcessor[] createProcessorsWithSeqNos(final long... seqNos) {
        InstrumentProcessor[] processors = new InstrumentProcessor[seqNos.length];
        for (int i = 0; i < seqNos.length; i++) {
            InstrumentProcessor proc = mock(InstrumentProcessor.class);
            when(proc.lastAppliedSeqNo()).thenReturn(seqNos[i]);
            processors[i] = proc;
        }
        return processors;
    }

    // AC-MHA-3: checkLag computes correct lag as tail - lastAppliedSeqNo
    @Test
    @DisplayName("should compute correct lag when processors lag behind tail")
    void shouldComputeCorrectLagWhenProcessorsLagBehindTail() throws Exception {
        long tailSeqNo = 100L;
        InstrumentProcessor[] processors = createProcessorsWithSeqNos(90L, 95L, 80L);

        StandbyLagMonitor monitor = new StandbyLagMonitor(
                () -> tailSeqNo, processors, 50, 100, countersManager,
                lagSequencesSlot, lagAlertCounterSlot);

        monitor.checkLag();

        // Max lag is tail(100) - min(80) = 20
        assertThat(countersManager.getCounterValue(lagSequencesSlot)).isEqualTo(20L);
        // No threshold breach (threshold=50, max lag=20)
        assertThat(countersManager.getCounterValue(lagAlertCounterSlot)).isEqualTo(0L);
    }

    // AC-MHA-7: lag metric reflects maximum lag across all processors
    @Test
    @DisplayName("should record max lag across all processors")
    void shouldRecordMaxLagAcrossAllProcessors() throws Exception {
        InstrumentProcessor[] processors = createProcessorsWithSeqNos(50L, 70L, 30L);

        StandbyLagMonitor monitor = new StandbyLagMonitor(
                () -> 100L, processors, 200, 100, countersManager,
                lagSequencesSlot, lagAlertCounterSlot);

        monitor.checkLag();

        // Max lag = 100 - 30 = 70
        assertThat(countersManager.getCounterValue(lagSequencesSlot)).isEqualTo(70L);
    }

    // AC-MHA-3: warns when lag exceeds threshold
    @Test
    @DisplayName("should increment alert counter when lag exceeds threshold")
    void shouldIncrementAlertCounterWhenLagExceedsThreshold() throws Exception {
        InstrumentProcessor[] processors = createProcessorsWithSeqNos(10L, 50L);

        // Threshold = 30; processor[0] lag=90, processor[1] lag=50
        StandbyLagMonitor monitor = new StandbyLagMonitor(
                () -> 100L, processors, 30, 100, countersManager,
                lagSequencesSlot, lagAlertCounterSlot);

        monitor.checkLag();

        // Both processors exceed threshold (90 > 30 and 50 > 30)
        assertThat(countersManager.getCounterValue(lagAlertCounterSlot)).isEqualTo(2L);
        assertThat(countersManager.getCounterValue(lagSequencesSlot)).isEqualTo(90L);
    }

    @Test
    @DisplayName("should not increment alert counter when lag exactly at threshold")
    void shouldNotIncrementAlertCounterWhenLagExactlyAtThreshold() throws Exception {
        InstrumentProcessor[] processors = createProcessorsWithSeqNos(70L);

        // lag = 100 - 70 = 30, threshold = 30 => not exceeded (> not >=)
        StandbyLagMonitor monitor = new StandbyLagMonitor(
                () -> 100L, processors, 30, 100, countersManager,
                lagSequencesSlot, lagAlertCounterSlot);

        monitor.checkLag();

        assertThat(countersManager.getCounterValue(lagAlertCounterSlot)).isEqualTo(0L);
    }

    @Test
    @DisplayName("should skip null processors")
    void shouldSkipNullProcessors() {
        InstrumentProcessor[] processors = new InstrumentProcessor[3];
        processors[0] = null;
        InstrumentProcessor mid = mock(InstrumentProcessor.class);
        when(mid.lastAppliedSeqNo()).thenReturn(95L);
        processors[1] = mid;
        processors[2] = null;

        StandbyLagMonitor monitor = new StandbyLagMonitor(
                () -> 100L, processors, 50, 100, countersManager,
                lagSequencesSlot, lagAlertCounterSlot);

        monitor.checkLag();

        // Only processor[1] counted: lag = 100 - 95 = 5
        assertThat(countersManager.getCounterValue(lagSequencesSlot)).isEqualTo(5L);
    }

    @Test
    @DisplayName("should handle zero lag")
    void shouldHandleZeroLag() throws Exception {
        InstrumentProcessor[] processors = createProcessorsWithSeqNos(100L);

        StandbyLagMonitor monitor = new StandbyLagMonitor(
                () -> 100L, processors, 10, 100, countersManager,
                lagSequencesSlot, lagAlertCounterSlot);

        monitor.checkLag();

        assertThat(countersManager.getCounterValue(lagSequencesSlot)).isEqualTo(0L);
        assertThat(countersManager.getCounterValue(lagAlertCounterSlot)).isEqualTo(0L);
    }

    @Test
    @DisplayName("should update lag gauge on subsequent calls")
    void shouldUpdateLagGaugeOnSubsequentCalls() {
        AtomicLong tailPosition = new AtomicLong(100L);
        InstrumentProcessor[] processors = createProcessorsWithSeqNos(80L);

        StandbyLagMonitor monitor = new StandbyLagMonitor(
                tailPosition::get, processors, 50, 100, countersManager,
                lagSequencesSlot, lagAlertCounterSlot);

        monitor.checkLag();
        assertThat(countersManager.getCounterValue(lagSequencesSlot)).isEqualTo(20L);

        // Processor catches up — re-stub the mock's getter (calling the void
        // setter on a mock is a no-op).
        when(processors[0].lastAppliedSeqNo()).thenReturn(98L);
        monitor.checkLag();
        assertThat(countersManager.getCounterValue(lagSequencesSlot)).isEqualTo(2L);
    }

    @Test
    @DisplayName("should accumulate alert counter across multiple checks")
    void shouldAccumulateAlertCounterAcrossMultipleChecks() throws Exception {
        InstrumentProcessor[] processors = createProcessorsWithSeqNos(10L);

        // Threshold = 5; lag = 90 => always exceeds
        StandbyLagMonitor monitor = new StandbyLagMonitor(
                () -> 100L, processors, 5, 100, countersManager,
                lagSequencesSlot, lagAlertCounterSlot);

        monitor.checkLag();
        monitor.checkLag();
        monitor.checkLag();

        assertThat(countersManager.getCounterValue(lagAlertCounterSlot)).isEqualTo(3L);
    }

    @Test
    @DisplayName("should stop run loop when stop called")
    void shouldStopRunLoopWhenStopCalled() throws Exception {
        InstrumentProcessor[] processors = createProcessorsWithSeqNos(90L);

        StandbyLagMonitor monitor = new StandbyLagMonitor(
                () -> 100L, processors, 50, 10, countersManager,
                lagSequencesSlot, lagAlertCounterSlot);

        Thread t = new Thread(monitor);
        t.setDaemon(true);
        t.start();

        // Signal stop immediately; the monitor should exit after the next sleep cycle
        monitor.stop();
        t.join(2000);

        assertThat(t.isAlive()).isFalse();
    }
}
