package com.soliscode.market.session;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `DailyVolumeRecord`: fill tracking, reset, limit checks.
@Tag("unit")
class DailyVolumeRecordTest {

    @Test
    void should_startAtZero_when_defaultConstructed() {
        DailyVolumeRecord record = new DailyVolumeRecord();
        assertThat(record.dailyCumQty()).isZero();
        assertThat(record.dailyCumNotional()).isZero();
    }

    @Test
    void should_initializeWithGivenValues() {
        DailyVolumeRecord record = new DailyVolumeRecord(100L, 500_000L);
        assertThat(record.dailyCumQty()).isEqualTo(100L);
        assertThat(record.dailyCumNotional()).isEqualTo(500_000L);
    }

    @Test
    void should_accumulateFills() {
        DailyVolumeRecord record = new DailyVolumeRecord();
        record.addFill(50L, 250_000L);
        record.addFill(30L, 150_000L);
        assertThat(record.dailyCumQty()).isEqualTo(80L);
        assertThat(record.dailyCumNotional()).isEqualTo(400_000L);
    }

    @Test
    void should_resetToZero() {
        DailyVolumeRecord record = new DailyVolumeRecord(100L, 500_000L);
        record.reset();
        assertThat(record.dailyCumQty()).isZero();
        assertThat(record.dailyCumNotional()).isZero();
    }

    // --- checkLimits ---

    @Test
    void should_passLimits_when_allDisabled() {
        DailyVolumeRecord record = new DailyVolumeRecord(1000L, 10_000_000L);
        assertThat(record.checkLimits(500L, 2_500_000L, -1, -1)).isTrue();
    }

    // AC-PT-73: daily qty limit breach
    @Test
    void should_reject_when_projectedQtyExceedsMax() {
        DailyVolumeRecord record = new DailyVolumeRecord(90L, 0L);
        assertThat(record.checkLimits(20L, 0L, 100L, -1)).isFalse();
    }

    @Test
    void should_accept_when_projectedQtyWithinMax() {
        DailyVolumeRecord record = new DailyVolumeRecord(90L, 0L);
        assertThat(record.checkLimits(10L, 0L, 100L, -1)).isTrue();
    }

    // AC-PT-74: daily notional limit breach
    @Test
    void should_reject_when_projectedNotionalExceedsMax() {
        DailyVolumeRecord record = new DailyVolumeRecord(0L, 900_000L);
        assertThat(record.checkLimits(0L, 200_000L, -1, 1_000_000L)).isFalse();
    }

    @Test
    void should_accept_when_projectedNotionalWithinMax() {
        DailyVolumeRecord record = new DailyVolumeRecord(0L, 900_000L);
        assertThat(record.checkLimits(0L, 100_000L, -1, 1_000_000L)).isTrue();
    }

    @Test
    void should_accept_when_limitsAreZero() {
        DailyVolumeRecord record = new DailyVolumeRecord(1000L, 10_000_000L);
        assertThat(record.checkLimits(500L, 2_500_000L, 0, 0)).isTrue();
    }
}
