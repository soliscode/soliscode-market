package com.soliscode.market.session;

import org.assertj.core.data.Offset;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class WeightedTokenBucketTest {

    @Test
    void should_startFull_afterConstruction() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 10.0);
        assertThat(bucket.utilizationPct()).isCloseTo(100.0, Offset.offset(1.0));
    }

    @Test
    void should_consumeTokens_whenAvailable() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 10.0);
        assertThat(bucket.tryConsume(10.0)).isTrue();
    }

    @Test
    void should_rejectConsume_whenInsufficient() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(10.0, 0.0);
        assertThat(bucket.tryConsume(11.0)).isFalse();
    }

    @Test
    void should_decreaseUtilization_afterConsumption() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 0.0);
        bucket.tryConsume(50.0);
        assertThat(bucket.utilizationPct()).isCloseTo(50.0, Offset.offset(5.0));
    }

    @Test
    void should_refundTokens() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 0.0);
        bucket.tryConsume(50.0);
        bucket.refund(50.0);
        assertThat(bucket.utilizationPct()).isCloseTo(100.0, Offset.offset(5.0));
    }

    @Test
    void should_notExceedCapacity_onRefund() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 0.0);
        bucket.refund(1000.0);
        assertThat(bucket.utilizationPct()).isCloseTo(100.0, Offset.offset(1.0));
    }

    @Test
    void should_allowBurstUpToCapacity() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 0.0);
        for (int i = 0; i < 10; i++) {
            assertThat(bucket.tryConsume(10.0)).isTrue();
        }
        assertThat(bucket.tryConsume(1.0)).isFalse();
    }

    @Test
    void should_consumeFractionalWeights() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(1.0, 0.0);
        assertThat(bucket.tryConsume(0.5)).isTrue();
        assertThat(bucket.tryConsume(0.5)).isTrue();
        assertThat(bucket.tryConsume(0.1)).isFalse();
    }

    @Test
    void should_fireWarning_whenBelowThreshold() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 0.0);
        bucket.tryConsume(90.0);
        assertThat(bucket.shouldFireWarning(20.0)).isTrue();
    }

    @Test
    void should_notFireWarningTwice_inSameCycle() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 0.0);
        bucket.tryConsume(90.0);
        assertThat(bucket.shouldFireWarning(20.0)).isTrue();
        assertThat(bucket.shouldFireWarning(20.0)).isFalse();
    }

    @Test
    void should_reportWarningFiredThisCycle() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 0.0);
        assertThat(bucket.isWarningFiredThisCycle()).isFalse();
        bucket.tryConsume(90.0);
        bucket.shouldFireWarning(20.0);
        assertThat(bucket.isWarningFiredThisCycle()).isTrue();
    }

    @Test
    void should_notFireWarning_whenAboveThreshold() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 0.0);
        assertThat(bucket.shouldFireWarning(20.0)).isFalse();
    }
}
