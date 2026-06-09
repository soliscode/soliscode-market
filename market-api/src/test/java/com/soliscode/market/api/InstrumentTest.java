package com.soliscode.market.api;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class InstrumentTest {

    private static Instrument base() {
        return new Instrument(
                1, "AAPL", 100L, 0L, 0L, 1L, 0L,
                TradingMode.ORDER, 1L, 0L, false, null, 0, 0L,
                false, false, "DEFAULT", 1_000_000L, 1_000_000L);
    }

    @Test
    void constructor_rejects_nonPositiveId() {
        assertThatThrownBy(() -> new Instrument(
                0, "SYM", 100L, 0L, 0L, 1L, 0L,
                TradingMode.ORDER, 1L, 0L, false, null, 0, 0L,
                false, false, "DEFAULT", 0L, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("instrument id must be positive");
    }

    @Test
    void constructor_rejects_blankSymbol() {
        assertThatThrownBy(() -> new Instrument(
                1, "  ", 100L, 0L, 0L, 1L, 0L,
                TradingMode.ORDER, 1L, 0L, false, null, 0, 0L,
                false, false, "DEFAULT", 0L, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("instrument symbol must not be blank");
    }

    @Test
    void constructor_rejects_nonPositiveTickSize() {
        assertThatThrownBy(() -> new Instrument(
                1, "SYM", 0L, 0L, 0L, 1L, 0L,
                TradingMode.ORDER, 1L, 0L, false, null, 0, 0L,
                false, false, "DEFAULT", 0L, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("tickSize must be positive");
    }

    @Test
    void constructor_rejects_nonPositiveLotSize() {
        assertThatThrownBy(() -> new Instrument(
                1, "SYM", 100L, 0L, 0L, 0L, 0L,
                TradingMode.ORDER, 1L, 0L, false, null, 0, 0L,
                false, false, "DEFAULT", 0L, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("lotSize must be positive");
    }

    @Test
    void withHalted_setsHaltedTrue_andUpdatesTimestamp() {
        Instrument halted = base().withHalted(2_000_000L);
        assertThat(halted.halted()).isTrue();
        assertThat(halted.suspended()).isFalse();
        assertThat(halted.updatedAtNanos()).isEqualTo(2_000_000L);
        assertThat(halted.id()).isEqualTo(1);
    }

    @Test
    void withResumed_setsHaltedFalse_andUpdatesTimestamp() {
        Instrument halted = base().withHalted(2_000_000L);
        Instrument resumed = halted.withResumed(3_000_000L);
        assertThat(resumed.halted()).isFalse();
        assertThat(resumed.updatedAtNanos()).isEqualTo(3_000_000L);
    }

    @Test
    void withSuspended_setsSuspendedTrue_andUpdatesTimestamp() {
        Instrument suspended = base().withSuspended(5_000_000L);
        assertThat(suspended.suspended()).isTrue();
        assertThat(suspended.halted()).isFalse();
        assertThat(suspended.updatedAtNanos()).isEqualTo(5_000_000L);
    }

    @Test
    void withUnsuspended_setsSuspendedFalse_andUpdatesTimestamp() {
        Instrument suspended = base().withSuspended(5_000_000L);
        Instrument unsuspended = suspended.withUnsuspended(6_000_000L);
        assertThat(unsuspended.suspended()).isFalse();
        assertThat(unsuspended.updatedAtNanos()).isEqualTo(6_000_000L);
    }

    @Test
    void withHalted_preservesOtherFields() {
        Instrument inst = base();
        Instrument halted = inst.withHalted(99L);
        assertThat(halted.symbol()).isEqualTo(inst.symbol());
        assertThat(halted.tickSize()).isEqualTo(inst.tickSize());
        assertThat(halted.lotSize()).isEqualTo(inst.lotSize());
        assertThat(halted.createdAtNanos()).isEqualTo(inst.createdAtNanos());
    }

    @Test
    void constructor_rejects_blankGroupId() {
        assertThatThrownBy(() -> new Instrument(
                1, "SYM", 100L, 0L, 0L, 1L, 0L,
                TradingMode.ORDER, 1L, 0L, false, null, 0, 0L,
                false, false, "  ", 0L, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("groupId must not be blank");
    }

    @Test
    void constructor_normalizes_nullConfigOverrides_toNone() {
        Instrument inst = new Instrument(
                1, "SYM", 100L, 0L, 0L, 1L, 0L,
                TradingMode.ORDER, 1L, 0L, false, null, 0, 0L,
                false, false, "DEFAULT", 0L, 0L, null);
        assertThat(inst.configOverrides()).isEqualTo(InstrumentConfigOverrides.NONE);
    }

    @Test
    void backCompat20ArgCtor_defaultsConfigOverridesToNone() {
        assertThat(base().configOverrides()).isEqualTo(InstrumentConfigOverrides.NONE);
    }

    @Test
    void withGroupId_changesGroup_stampsTimestamp_preservesSiblings() {
        Instrument inst = base().withGroupId("G2", 7_000_000L);
        assertThat(inst.groupId()).isEqualTo("G2");
        assertThat(inst.updatedAtNanos()).isEqualTo(7_000_000L);
        assertThat(inst.createdAtNanos()).isEqualTo(1_000_000L);
        assertThat(inst.symbol()).isEqualTo("AAPL");
    }

    @Test
    void withGroupId_blank_throws() {
        assertThatThrownBy(() -> base().withGroupId("  ", 1L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("groupId must not be blank");
    }

    @Test
    void withConfigOverrides_setsOverrides_stampsTimestamp_preservesSiblings() {
        InstrumentConfigOverrides ovr = new InstrumentConfigOverrides(
                "sched", null, null, null, null, null, null, null);
        Instrument inst = base().withConfigOverrides(ovr, 8_000_000L);
        assertThat(inst.configOverrides()).isEqualTo(ovr);
        assertThat(inst.configOverrides().isEmpty()).isFalse();
        assertThat(inst.updatedAtNanos()).isEqualTo(8_000_000L);
        assertThat(inst.createdAtNanos()).isEqualTo(1_000_000L);
        assertThat(inst.groupId()).isEqualTo("DEFAULT");
    }

    @Test
    void withConfigOverrides_none_clearsOverrides() {
        Instrument withOvr = base().withConfigOverrides(
                new InstrumentConfigOverrides("sched", null, null, null, null, null, null, null), 1L);
        Instrument cleared = withOvr.withConfigOverrides(InstrumentConfigOverrides.NONE, 2L);
        assertThat(cleared.configOverrides().isEmpty()).isTrue();
        assertThat(cleared.updatedAtNanos()).isEqualTo(2L);
    }
}
