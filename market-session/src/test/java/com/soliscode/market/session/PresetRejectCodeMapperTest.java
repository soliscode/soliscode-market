package com.soliscode.market.session;

import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RejectCause;

import static org.assertj.core.api.Assertions.assertThat;

/// Verifies each `RejectCodePreset` overlays the documented
/// distinguishing causes on top of the FIX-spec defaults, and that
/// per-cause overrides have the final word.
@Tag("unit")
class PresetRejectCodeMapperTest {

    // ------------------------------------------------------------------
    // FIX_SPEC
    // ------------------------------------------------------------------

    @Test
    void fixSpec_matchesFixSpecRejectCodeMapper() {
        RejectCodeMapper preset = new PresetRejectCodeMapper(RejectCodePreset.FIX_SPEC);
        RejectCodeMapper baseline = new FixSpecRejectCodeMapper();
        for (RejectCause c : RejectCause.values()) {
            assertThat(preset.ordRejReason(c))
                    .as("FIX_SPEC preset should match baseline for %s", c)
                    .isEqualTo(baseline.ordRejReason(c));
        }
    }

    // ------------------------------------------------------------------
    // NYSE_STYLE
    // ------------------------------------------------------------------

    @Test
    void nyseStyle_phaseAndFreezeAndCoherence_mapTo8() {
        RejectCodeMapper m = new PresetRejectCodeMapper(RejectCodePreset.NYSE_STYLE);
        assertThat(m.ordRejReason(RejectCause.WRONG_TRADING_PHASE)).isEqualTo(8);
        assertThat(m.ordRejReason(RejectCause.AUCTION_FREEZE)).isEqualTo(8);
        assertThat(m.ordRejReason(RejectCause.INCOHERENT_TIF_ORDTYPE)).isEqualTo(8);
        assertThat(m.ordRejReason(RejectCause.MISSING_REQUIRED_PRICE)).isEqualTo(8);
    }

    @Test
    void nyseStyle_otherCauses_remainAtFixSpecDefaults() {
        RejectCodeMapper m = new PresetRejectCodeMapper(RejectCodePreset.NYSE_STYLE);
        assertThat(m.ordRejReason(RejectCause.UNSUPPORTED_ORDER_TYPE)).isEqualTo(11);
        assertThat(m.ordRejReason(RejectCause.UNKNOWN_SYMBOL)).isEqualTo(1);
        assertThat(m.ordRejReason(RejectCause.DUPLICATE_CLORDID)).isEqualTo(6);
        assertThat(m.ordRejReason(RejectCause.KILL_SWITCH_ACTIVE)).isEqualTo(2);
    }

    // ------------------------------------------------------------------
    // NASDAQ_STYLE
    // ------------------------------------------------------------------

    @Test
    void nasdaqStyle_phaseFreezeAndOrderType_mapTo8() {
        RejectCodeMapper m = new PresetRejectCodeMapper(RejectCodePreset.NASDAQ_STYLE);
        assertThat(m.ordRejReason(RejectCause.WRONG_TRADING_PHASE)).isEqualTo(8);
        assertThat(m.ordRejReason(RejectCause.AUCTION_FREEZE)).isEqualTo(8);
        assertThat(m.ordRejReason(RejectCause.UNSUPPORTED_ORDER_TYPE)).isEqualTo(8);
    }

    @Test
    void nasdaqStyle_doesNotConflate_coherenceAndPricePresence() {
        // Nasdaq keeps INCOHERENT_TIF_ORDTYPE and MISSING_REQUIRED_PRICE
        // at FIX-spec `=11` (unlike NYSE which moves them to `=8`).
        RejectCodeMapper m = new PresetRejectCodeMapper(RejectCodePreset.NASDAQ_STYLE);
        assertThat(m.ordRejReason(RejectCause.INCOHERENT_TIF_ORDTYPE)).isEqualTo(11);
        assertThat(m.ordRejReason(RejectCause.MISSING_REQUIRED_PRICE)).isEqualTo(11);
    }

    // ------------------------------------------------------------------
    // CME_STYLE
    // ------------------------------------------------------------------

    @Test
    void cmeStyle_unsupportedExecInst_mapsTo99() {
        RejectCodeMapper m = new PresetRejectCodeMapper(RejectCodePreset.CME_STYLE);
        assertThat(m.ordRejReason(RejectCause.UNSUPPORTED_EXEC_INST)).isEqualTo(99);
    }

    @Test
    void cmeStyle_otherCauses_remainAtFixSpecDefaults() {
        RejectCodeMapper m = new PresetRejectCodeMapper(RejectCodePreset.CME_STYLE);
        assertThat(m.ordRejReason(RejectCause.WRONG_TRADING_PHASE)).isEqualTo(4);
        assertThat(m.ordRejReason(RejectCause.UNSUPPORTED_ORDER_TYPE)).isEqualTo(11);
        assertThat(m.ordRejReason(RejectCause.AUCTION_FREEZE)).isEqualTo(4);
    }

    // ------------------------------------------------------------------
    // EXCEEDS_LIMIT (T-0264)
    // ------------------------------------------------------------------

    @Test
    void everyPreset_reportsALimitRefusalAs3_notAsThePhasesCode() {
        for (RejectCodePreset preset : RejectCodePreset.values()) {
            RejectCodeMapper m = new PresetRejectCodeMapper(preset);
            assertThat(m.ordRejReason(RejectCause.EXCEEDS_LIMIT)).as("%s", preset).isEqualTo(3);
        }
    }

    @Test
    void aLimitRefusalsCode_canBeOverridden() {
        RejectCodeMapper m = new PresetRejectCodeMapper(RejectCodePreset.NYSE_STYLE,
                Map.of(RejectCause.EXCEEDS_LIMIT, 99));
        assertThat(m.ordRejReason(RejectCause.EXCEEDS_LIMIT)).isEqualTo(99);
    }

    // ------------------------------------------------------------------
    // Per-cause overrides
    // ------------------------------------------------------------------

    @Test
    void perCauseOverride_winsOverPreset() {
        // Operator overrides AUCTION_FREEZE → 99 even though NYSE
        // preset would map it to 8.
        RejectCodeMapper m = new PresetRejectCodeMapper(
                RejectCodePreset.NYSE_STYLE,
                Map.of(RejectCause.AUCTION_FREEZE, 99));
        assertThat(m.ordRejReason(RejectCause.AUCTION_FREEZE)).isEqualTo(99);
        // Other NYSE-styled causes still apply.
        assertThat(m.ordRejReason(RejectCause.WRONG_TRADING_PHASE)).isEqualTo(8);
    }

    @Test
    void perCauseOverride_overFixSpec_works() {
        // Operator wants UNKNOWN_SYMBOL = 99 instead of FIX-spec's 1.
        RejectCodeMapper m = new PresetRejectCodeMapper(
                RejectCodePreset.FIX_SPEC,
                Map.of(RejectCause.UNKNOWN_SYMBOL, 99));
        assertThat(m.ordRejReason(RejectCause.UNKNOWN_SYMBOL)).isEqualTo(99);
        // Other causes unaffected.
        assertThat(m.ordRejReason(RejectCause.WRONG_TRADING_PHASE)).isEqualTo(4);
    }

    @Test
    void emptyOverrideMap_isPermitted() {
        RejectCodeMapper m = new PresetRejectCodeMapper(
                RejectCodePreset.NYSE_STYLE, Map.of());
        assertThat(m.ordRejReason(RejectCause.WRONG_TRADING_PHASE)).isEqualTo(8);
    }
}
