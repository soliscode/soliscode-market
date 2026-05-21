package com.soliscode.market.rfq;

import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class DealerRouterTest {

    @Test
    void should_returnPerInstrumentDealers_whenConfigured() {
        int[] dealers = {1, 2, 3};
        DealerRouter router = new DealerRouter(Map.of(1, dealers), new int[]{10, 20});
        assertThat(router.resolveEligibleDealers(1)).containsExactly(1, 2, 3);
    }

    @Test
    void should_fallbackToAllDealers_whenNoPerInstrumentConfig() {
        int[] all = {10, 20};
        DealerRouter router = new DealerRouter(Map.of(), all);
        assertThat(router.resolveEligibleDealers(99)).containsExactly(10, 20);
    }

    @Test
    void should_returnEmpty_whenNoDealersConfigured() {
        DealerRouter router = new DealerRouter(Map.of(), new int[]{});
        assertThat(router.resolveEligibleDealers(1)).isEmpty();
    }

    @Test
    void should_returnCorrectDealers_forDifferentInstruments() {
        DealerRouter router = new DealerRouter(
                Map.of(1, new int[]{1, 2}, 2, new int[]{3, 4}),
                new int[]{99});
        assertThat(router.resolveEligibleDealers(1)).containsExactly(1, 2);
        assertThat(router.resolveEligibleDealers(2)).containsExactly(3, 4);
        assertThat(router.resolveEligibleDealers(3)).containsExactly(99);
    }
}
