package com.soliscode.market.session;

import org.assertj.core.data.Offset;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class WeightedTokenBucketTest {

    @Test
    @DisplayName("should start full after construction")
    void shouldStartFullAfterConstruction() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 10.0);
        assertThat(bucket.utilizationPct()).isCloseTo(100.0, Offset.offset(1.0));
    }

    @Test
    @DisplayName("should consume tokens when available")
    void shouldConsumeTokensWhenAvailable() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 10.0);
        assertThat(bucket.tryConsume(10.0)).isTrue();
    }

    @Test
    @DisplayName("should reject consume when insufficient")
    void shouldRejectConsumeWhenInsufficient() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(10.0, 0.0);
        assertThat(bucket.tryConsume(11.0)).isFalse();
    }

    @Test
    @DisplayName("should decrease utilization after consumption")
    void shouldDecreaseUtilizationAfterConsumption() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 0.0);
        bucket.tryConsume(50.0);
        assertThat(bucket.utilizationPct()).isCloseTo(50.0, Offset.offset(5.0));
    }

    @Test
    @DisplayName("should refund tokens")
    void shouldRefundTokens() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 0.0);
        bucket.tryConsume(50.0);
        bucket.refund(50.0);
        assertThat(bucket.utilizationPct()).isCloseTo(100.0, Offset.offset(5.0));
    }

    @Test
    @DisplayName("should not exceed capacity on refund")
    void shouldNotExceedCapacityOnRefund() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 0.0);
        bucket.refund(1000.0);
        assertThat(bucket.utilizationPct()).isCloseTo(100.0, Offset.offset(1.0));
    }

    @Test
    @DisplayName("should allow burst up to capacity")
    void shouldAllowBurstUpToCapacity() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 0.0);
        for (int i = 0; i < 10; i++) {
            assertThat(bucket.tryConsume(10.0)).isTrue();
        }
        assertThat(bucket.tryConsume(1.0)).isFalse();
    }

    @Test
    @DisplayName("should consume fractional weights")
    void shouldConsumeFractionalWeights() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(1.0, 0.0);
        assertThat(bucket.tryConsume(0.5)).isTrue();
        assertThat(bucket.tryConsume(0.5)).isTrue();
        assertThat(bucket.tryConsume(0.1)).isFalse();
    }

    @Test
    @DisplayName("should fire warning when below threshold")
    void shouldFireWarningWhenBelowThreshold() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 0.0);
        bucket.tryConsume(90.0);
        assertThat(bucket.shouldFireWarning(20.0)).isTrue();
    }

    @Test
    @DisplayName("should not fire warning twice in same cycle")
    void shouldNotFireWarningTwiceInSameCycle() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 0.0);
        bucket.tryConsume(90.0);
        assertThat(bucket.shouldFireWarning(20.0)).isTrue();
        assertThat(bucket.shouldFireWarning(20.0)).isFalse();
    }

    @Test
    @DisplayName("should report warning fired this cycle")
    void shouldReportWarningFiredThisCycle() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 0.0);
        assertThat(bucket.isWarningFiredThisCycle()).isFalse();
        bucket.tryConsume(90.0);
        bucket.shouldFireWarning(20.0);
        assertThat(bucket.isWarningFiredThisCycle()).isTrue();
    }

    @Test
    @DisplayName("should not fire warning when above threshold")
    void shouldNotFireWarningWhenAboveThreshold() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 0.0);
        assertThat(bucket.shouldFireWarning(20.0)).isFalse();
    }
}
