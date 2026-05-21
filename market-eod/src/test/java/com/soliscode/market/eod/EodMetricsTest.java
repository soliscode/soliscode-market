package com.soliscode.market.eod;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;

@Tag("unit")
class EodMetricsTest {

    @Test
    void should_notThrow_whenDisabled() {
        EodMetrics metrics = new EodMetrics();
        assertThatCode(() -> {
            metrics.incrementFillsAccumulated();
            metrics.incrementBustsApplied();
            metrics.incrementCorrectionsApplied();
            metrics.incrementSettlementFilesWritten();
            metrics.recordProcessingDurationMs(100L);
        }).doesNotThrowAnyException();
    }

    @Test
    void should_notThrow_whenEnabled() {
        EodMetrics metrics = new EodMetrics(true);
        assertThatCode(() -> {
            metrics.incrementFillsAccumulated();
            metrics.incrementBustsApplied();
            metrics.incrementCorrectionsApplied();
            metrics.incrementSettlementFilesWritten();
            metrics.recordProcessingDurationMs(100L);
        }).doesNotThrowAnyException();
    }
}
