/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;

@Tag("unit")
class EodMetricsTest {

    @Test
    @DisplayName("should not throw when disabled")
    void shouldNotThrowWhenDisabled() {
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
    @DisplayName("should not throw when enabled")
    void shouldNotThrowWhenEnabled() {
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
