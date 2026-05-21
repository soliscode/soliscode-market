package com.soliscode.market.audit;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;

@Tag("unit")
class AuditMetricsTest {

    @Test
    void should_notThrow_whenDisabled() {
        AuditMetrics metrics = new AuditMetrics();
        assertThatCode(() -> {
            metrics.incrementTradeRecordsWritten();
            metrics.incrementEventsProcessed();
            metrics.incrementEventsSkipped();
            metrics.incrementWriteErrors();
            metrics.incrementWatermarkAdvances();
            metrics.incrementCorruptEntries();
            metrics.incrementWatermarkGap();
            metrics.incrementCatchupEventsProcessed();
        }).doesNotThrowAnyException();
    }

    @Test
    void should_notThrow_whenEnabled() {
        AuditMetrics metrics = new AuditMetrics(true);
        assertThatCode(() -> {
            metrics.incrementTradeRecordsWritten();
            metrics.incrementEventsProcessed();
            metrics.incrementEventsSkipped();
            metrics.incrementWriteErrors();
        }).doesNotThrowAnyException();
    }

    @Test
    void should_constructWithBooleanFalse() {
        AuditMetrics metrics = new AuditMetrics(false);
        assertThatCode(metrics::incrementTradeRecordsWritten).doesNotThrowAnyException();
    }
}
