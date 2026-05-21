package com.soliscode.market.marketdata;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class HandoffResultTest {

    @Test
    void should_haveThreeValues() {
        assertThat(HandoffResult.values()).hasSize(3);
    }

    @Test
    void should_containExpectedValues() {
        assertThat(HandoffResult.valueOf("OK")).isEqualTo(HandoffResult.OK);
        assertThat(HandoffResult.valueOf("LAG_TOO_HIGH")).isEqualTo(HandoffResult.LAG_TOO_HIGH);
        assertThat(HandoffResult.valueOf("NOT_PRIMARY")).isEqualTo(HandoffResult.NOT_PRIMARY);
    }
}
