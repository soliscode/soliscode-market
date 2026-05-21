package com.soliscode.market.api;

import java.time.Duration;
import java.util.Objects;
import java.util.Set;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class InstrumentGroupTest {

    @Test
    void construct_validFields_succeeds() {
        InstrumentGroup g = new InstrumentGroup(
                "US_LARGE_CAP", "US Large Cap", null,
                Duration.ofSeconds(30), Set.of("CLIENT2"), null, null, null,
                100L, 200L);
        assertThat(g.groupId()).isEqualTo("US_LARGE_CAP");
        assertThat(g.name()).isEqualTo("US Large Cap");
        assertThat(g.rfqQuoteWindow()).isEqualTo(Duration.ofSeconds(30));
        assertThat(g.rfqDealers()).containsExactly("CLIENT2");
    }

    @Test
    void construct_blankGroupId_throws() {
        assertThatThrownBy(() -> new InstrumentGroup(
                " ", "name", null, null, null, null, null, null, 0L, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("blank");
    }

    @Test
    void construct_invalidGroupIdCharacters_throws() {
        assertThatThrownBy(() -> new InstrumentGroup(
                "bad id with spaces", "name", null, null, null, null, null, null, 0L, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("alphanumeric");
    }

    @Test
    void construct_groupIdAllowsAlnumDashUnderscore() {
        // Should not throw
        new InstrumentGroup("US-LARGE_CAP-1", "x", null, null, null, null, null, null, 0L, 0L);
    }

    @Test
    void construct_blankName_throws() {
        assertThatThrownBy(() -> new InstrumentGroup(
                "G1", "", null, null, null, null, null, null, 0L, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("name");
    }

    @Test
    void withRfqQuoteWindow_replacesOnlyThatField() {
        InstrumentGroup base = new InstrumentGroup(
                "G1", "name", "sched-json", Duration.ofSeconds(30),
                Set.of("D1"), "band-json",
                new RiskLimitsConfig(1000L, null, null), Set.of(TradingMode.RFQ),
                100L, 100L);
        InstrumentGroup updated = base.withRfqQuoteWindow(Duration.ofSeconds(60), 200L);
        assertThat(updated.rfqQuoteWindow()).isEqualTo(Duration.ofSeconds(60));
        assertThat(updated.tradingScheduleJson()).isEqualTo("sched-json");
        assertThat(updated.rfqDealers()).containsExactly("D1");
        assertThat(updated.priceBandJson()).isEqualTo("band-json");
        RiskLimitsConfig limits = Objects.requireNonNull(updated.riskLimits());
        assertThat(limits.maxOrderNotional()).isEqualTo(1000L);
        assertThat(updated.sessionTypeEligibility()).containsExactly(TradingMode.RFQ);
        assertThat(updated.updatedAtNanos()).isEqualTo(200L);
        assertThat(updated.createdAtNanos()).isEqualTo(100L);
    }

    @Test
    void withRfqQuoteWindow_nullClearsOverride() {
        InstrumentGroup base = new InstrumentGroup(
                "G1", "n", null, Duration.ofSeconds(30), null, null, null, null, 0L, 0L);
        InstrumentGroup cleared = base.withRfqQuoteWindow(null, 1L);
        assertThat(cleared.rfqQuoteWindow()).isNull();
    }

    @Test
    void withName_blankName_throws() {
        InstrumentGroup base = new InstrumentGroup(
                "G1", "n", null, null, null, null, null, null, 0L, 0L);
        assertThatThrownBy(() -> base.withName("", 1L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void defaultGroupIdConstant_matchesExpectedString() {
        assertThat(InstrumentGroup.DEFAULT_GROUP_ID).isEqualTo("DEFAULT");
    }
}
