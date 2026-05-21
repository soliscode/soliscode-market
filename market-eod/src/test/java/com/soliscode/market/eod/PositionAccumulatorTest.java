package com.soliscode.market.eod;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class PositionAccumulatorTest {

    @Test
    void should_startWithZero() {
        PositionAccumulator acc = new PositionAccumulator();
        assertThat(acc.longQty).isEqualTo(0L);
        assertThat(acc.shortQty).isEqualTo(0L);
        assertThat(acc.settledFillCount).isEqualTo(0);
    }

    @Test
    void should_computeNetQty() {
        PositionAccumulator acc = new PositionAccumulator();
        acc.longQty = 100;
        acc.shortQty = 40;
        assertThat(acc.netQty()).isEqualTo(60L);
    }

    @Test
    void should_computeGrossTraded() {
        PositionAccumulator acc = new PositionAccumulator();
        acc.longQty = 100;
        acc.shortQty = 40;
        assertThat(acc.grossTraded()).isEqualTo(140L);
    }

    @Test
    void should_resetAllFields() {
        PositionAccumulator acc = new PositionAccumulator();
        acc.longQty = 100;
        acc.shortQty = 40;
        acc.settledFillCount = 5;
        acc.reset();
        assertThat(acc.longQty).isEqualTo(0L);
        assertThat(acc.shortQty).isEqualTo(0L);
        assertThat(acc.settledFillCount).isEqualTo(0);
    }

    @Test
    void should_handleNegativeNetQty() {
        PositionAccumulator acc = new PositionAccumulator();
        acc.longQty = 30;
        acc.shortQty = 100;
        assertThat(acc.netQty()).isEqualTo(-70L);
    }
}
