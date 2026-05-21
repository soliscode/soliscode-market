package com.soliscode.market.session;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `PositionRecord`: fill tracking, reset, limit checks.
@Tag("unit")
class PositionRecordTest {

    @Test
    void should_startAtZero_when_defaultConstructed() {
        PositionRecord record = new PositionRecord();
        assertThat(record.longQty()).isZero();
        assertThat(record.shortQty()).isZero();
        assertThat(record.netQty()).isZero();
        assertThat(record.grossQty()).isZero();
    }

    @Test
    void should_initializeWithGivenValues_when_parameterizedConstructor() {
        PositionRecord record = new PositionRecord(100L, 50L);
        assertThat(record.longQty()).isEqualTo(100L);
        assertThat(record.shortQty()).isEqualTo(50L);
        assertThat(record.netQty()).isEqualTo(50L);
        assertThat(record.grossQty()).isEqualTo(150L);
    }

    @Test
    void should_incrementLongQty_when_buyFill() {
        PositionRecord record = new PositionRecord();
        // Buy
        record.addFill(0, 100L);
        assertThat(record.longQty()).isEqualTo(100L);
        assertThat(record.shortQty()).isZero();
    }

    @Test
    void should_incrementShortQty_when_sellFill() {
        PositionRecord record = new PositionRecord();
        // Sell
        record.addFill(1, 75L);
        assertThat(record.shortQty()).isEqualTo(75L);
        assertThat(record.longQty()).isZero();
    }

    @Test
    void should_accumulateMultipleFills() {
        PositionRecord record = new PositionRecord();
        record.addFill(0, 100L);
        record.addFill(0, 50L);
        record.addFill(1, 30L);
        assertThat(record.longQty()).isEqualTo(150L);
        assertThat(record.shortQty()).isEqualTo(30L);
        assertThat(record.netQty()).isEqualTo(120L);
        assertThat(record.grossQty()).isEqualTo(180L);
    }

    @Test
    void should_resetToGivenValues() {
        PositionRecord record = new PositionRecord(200L, 100L);
        record.reset(10L, 5L);
        assertThat(record.longQty()).isEqualTo(10L);
        assertThat(record.shortQty()).isEqualTo(5L);
    }

    // --- checkLimits ---

    @Test
    void should_passLimits_when_allDisabled() {
        PositionRecord record = new PositionRecord(100L, 100L);
        assertThat(record.checkLimits(0, 1000L, -1, -1, -1)).isTrue();
    }

    // AC-PT-67: net long position limit
    @Test
    void should_rejectBuy_when_projectedNetLongExceedsMax() {
        PositionRecord record = new PositionRecord(90L, 0L);
        // Buying 20 => projectedLong=110, net=110, maxNetLong=100
        assertThat(record.checkLimits(0, 20L, 100L, -1, -1)).isFalse();
    }

    @Test
    void should_acceptBuy_when_projectedNetLongWithinMax() {
        PositionRecord record = new PositionRecord(90L, 0L);
        assertThat(record.checkLimits(0, 10L, 100L, -1, -1)).isTrue();
    }

    // AC-PT-68: net short position limit
    @Test
    void should_rejectSell_when_projectedNetShortExceedsMax() {
        PositionRecord record = new PositionRecord(0L, 90L);
        // Selling 20 => projectedShort=110, -net=110, maxNetShort=100
        assertThat(record.checkLimits(1, 20L, -1, 100L, -1)).isFalse();
    }

    @Test
    void should_acceptSell_when_projectedNetShortWithinMax() {
        PositionRecord record = new PositionRecord(0L, 90L);
        assertThat(record.checkLimits(1, 10L, -1, 100L, -1)).isTrue();
    }

    // AC-PT-69: gross position limit
    @Test
    void should_reject_when_projectedGrossExceedsMax() {
        PositionRecord record = new PositionRecord(50L, 40L);
        // Buying 20 => projectedGross = 70 + 40 = 110, maxGross=100
        assertThat(record.checkLimits(0, 20L, -1, -1, 100L)).isFalse();
    }

    @Test
    void should_accept_when_projectedGrossWithinMax() {
        PositionRecord record = new PositionRecord(50L, 40L);
        assertThat(record.checkLimits(0, 10L, -1, -1, 100L)).isTrue();
    }

    @Test
    void should_accept_when_limitIsExactlyZero() {
        // 0 means check disabled
        PositionRecord record = new PositionRecord(1000L, 1000L);
        assertThat(record.checkLimits(0, 1000L, 0, 0, 0)).isTrue();
    }
}
