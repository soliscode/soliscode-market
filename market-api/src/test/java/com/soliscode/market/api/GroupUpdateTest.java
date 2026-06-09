package com.soliscode.market.api;

import java.time.Duration;
import java.util.Set;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class GroupUpdateTest {

    private static GroupUpdate empty() {
        return new GroupUpdate(null,
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep());
    }

    @Test
    void isEmpty_allUnset_isTrue() {
        assertThat(empty().isEmpty()).isTrue();
    }

    @Test
    void isEmpty_name_flipsToFalse() {
        GroupUpdate u = new GroupUpdate("new name",
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep());
        assertThat(u.isEmpty()).isFalse();
    }

    @Test
    void isEmpty_eachOverrideField_flipsToFalse() {
        for (int i = 0; i < 8; i++) {
            assertThat(withOverride(i).isEmpty())
                    .as("override index %d should flip isEmpty to false", i)
                    .isFalse();
        }
    }

    private static GroupUpdate withOverride(final int idx) {
        FieldOverride<?>[] o = {
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep()
        };
        o[idx] = FieldOverride.clear();
        @SuppressWarnings("unchecked")
        FieldOverride<String> sched = (FieldOverride<String>) o[0];
        @SuppressWarnings("unchecked")
        FieldOverride<Duration> win = (FieldOverride<Duration>) o[1];
        @SuppressWarnings("unchecked")
        FieldOverride<Set<String>> dealers = (FieldOverride<Set<String>>) o[2];
        @SuppressWarnings("unchecked")
        FieldOverride<String> band = (FieldOverride<String>) o[3];
        @SuppressWarnings("unchecked")
        FieldOverride<RiskLimitsConfig> risk = (FieldOverride<RiskLimitsConfig>) o[4];
        @SuppressWarnings("unchecked")
        FieldOverride<Set<TradingMode>> elig = (FieldOverride<Set<TradingMode>>) o[5];
        @SuppressWarnings("unchecked")
        FieldOverride<RfqWindowType> winType = (FieldOverride<RfqWindowType>) o[6];
        @SuppressWarnings("unchecked")
        FieldOverride<Integer> minDealers = (FieldOverride<Integer>) o[7];
        return new GroupUpdate(null, sched, win, dealers, band, risk, elig, winType, minDealers);
    }

    @Test
    void backCompat7ArgCtor_leavesT0161FieldsKeep() {
        GroupUpdate u = new GroupUpdate("name",
                FieldOverride.set("sched"), FieldOverride.set(Duration.ofSeconds(5)),
                FieldOverride.set(Set.of("D1")), FieldOverride.set("band"),
                FieldOverride.set(new RiskLimitsConfig(1L, null, null)),
                FieldOverride.set(Set.of(TradingMode.RFQ)));
        assertThat(u.rfqQuoteWindowType().isKeep()).isTrue();
        assertThat(u.rfqMinDealers().isKeep()).isTrue();
        assertThat(u.name()).isEqualTo("name");
        assertThat(u.tradingScheduleJson().value()).isEqualTo("sched");
        assertThat(u.isEmpty()).isFalse();
    }
}
