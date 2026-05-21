package com.soliscode.market.api;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class SideTest {

    @Test
    void should_haveCorrectWireValue_forBuy() {
        assertThat(Side.BUY.wireValue()).isEqualTo(0);
    }

    @Test
    void should_haveCorrectWireValue_forSell() {
        assertThat(Side.SELL.wireValue()).isEqualTo(1);
    }

    @Test
    void should_haveExactlyTwoValues() {
        assertThat(Side.values()).hasSize(2);
    }

    @Test
    void should_beRetrievableByOrdinal() {
        assertThat(Side.values()[0]).isEqualTo(Side.BUY);
        assertThat(Side.values()[1]).isEqualTo(Side.SELL);
    }
}
