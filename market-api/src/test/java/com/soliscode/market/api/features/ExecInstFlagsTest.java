package com.soliscode.market.api.features;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class ExecInstFlagsTest {

    @Test
    void parse_nullOrEmpty_isNoneMask() {
        assertThat(ExecInstFlags.parse(null)).isEqualTo(ExecInstFlags.NONE);
        assertThat(ExecInstFlags.parse("")).isEqualTo(ExecInstFlags.NONE);
        assertThat(ExecInstFlags.parse("   ")).isEqualTo(ExecInstFlags.NONE);
    }

    @Test
    void parse_singleFlag_matchesBitConstant() {
        assertThat(ExecInstFlags.parse("G")).isEqualTo(ExecInstFlags.AON);
        assertThat(ExecInstFlags.parse("6")).isEqualTo(ExecInstFlags.PDI);
        assertThat(ExecInstFlags.parse("E")).isEqualTo(ExecInstFlags.DNI);
        assertThat(ExecInstFlags.parse("F")).isEqualTo(ExecInstFlags.DNR);
        assertThat(ExecInstFlags.parse("S")).isEqualTo(ExecInstFlags.SUSPEND);
        assertThat(ExecInstFlags.parse("d")).isEqualTo(ExecInstFlags.CINB);
    }

    @Test
    void parse_multipleFlags_orsBitsTogether() {
        Integer mask = ExecInstFlags.parse("G E F");
        assertThat(mask).isEqualTo(
                ExecInstFlags.AON | ExecInstFlags.DNI | ExecInstFlags.DNR);
    }

    @Test
    void parse_unrecognisedFlag_returnsNull() {
        assertThat(ExecInstFlags.parse("Z")).isNull();
        assertThat(ExecInstFlags.parse("G Z")).isNull();
        // multi-character token is rejected
        assertThat(ExecInstFlags.parse("GG")).isNull();
    }

    @Test
    void has_returnsCorrectBit() {
        int mask = ExecInstFlags.AON | ExecInstFlags.PDI;
        assertThat(ExecInstFlags.has(mask, ExecInstFeature.AON)).isTrue();
        assertThat(ExecInstFlags.has(mask, ExecInstFeature.PDI)).isTrue();
        assertThat(ExecInstFlags.has(mask, ExecInstFeature.DNI)).isFalse();
        assertThat(ExecInstFlags.has(mask, ExecInstFeature.SUSPEND)).isFalse();
    }

    @Test
    void bit_returnsSingleBitForEachFeature() {
        assertThat(ExecInstFlags.bit(ExecInstFeature.AON)).isEqualTo(ExecInstFlags.AON);
        assertThat(ExecInstFlags.bit(ExecInstFeature.PDI)).isEqualTo(ExecInstFlags.PDI);
        assertThat(ExecInstFlags.bit(ExecInstFeature.DNI)).isEqualTo(ExecInstFlags.DNI);
        assertThat(ExecInstFlags.bit(ExecInstFeature.DNR)).isEqualTo(ExecInstFlags.DNR);
        assertThat(ExecInstFlags.bit(ExecInstFeature.SUSPEND)).isEqualTo(ExecInstFlags.SUSPEND);
        assertThat(ExecInstFlags.bit(ExecInstFeature.CINB)).isEqualTo(ExecInstFlags.CINB);
    }

    @Test
    void toFixString_roundTripsParse() {
        assertThat(ExecInstFlags.toFixString(ExecInstFlags.NONE)).isEmpty();
        assertThat(ExecInstFlags.toFixString(ExecInstFlags.AON)).isEqualTo("G");
        assertThat(ExecInstFlags.toFixString(
                ExecInstFlags.AON | ExecInstFlags.DNI | ExecInstFlags.DNR))
                .isEqualTo("G E F");
        // Round-trip through parse
        int original = ExecInstFlags.PDI | ExecInstFlags.SUSPEND | ExecInstFlags.CINB;
        assertThat(ExecInstFlags.parse(ExecInstFlags.toFixString(original)))
                .isEqualTo(original);
    }
}
