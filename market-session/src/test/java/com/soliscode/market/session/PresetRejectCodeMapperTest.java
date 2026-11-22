/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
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
    @DisplayName("fix spec matches fix spec reject code mapper")
    void fixSpecMatchesFixSpecRejectCodeMapper() {
        RejectCodeMapper preset = new PresetRejectCodeMapper(RejectCodePreset.FIX_SPEC);
        RejectCodeMapper baseline = new FixSpecRejectCodeMapper();
        for (final RejectCause c : RejectCause.values()) {
            assertThat(preset.ordRejReason(c))
                    .as("FIX_SPEC preset should match baseline for %s", c)
                    .isEqualTo(baseline.ordRejReason(c));
        }
    }

    // ------------------------------------------------------------------
    // NYSE_STYLE
    // ------------------------------------------------------------------

    @Test
    @DisplayName("nyse style phase and freeze and coherence map to 8")
    void nyseStylePhaseAndFreezeAndCoherenceMapTo8() {
        RejectCodeMapper m = new PresetRejectCodeMapper(RejectCodePreset.NYSE_STYLE);
        assertThat(m.ordRejReason(RejectCause.WRONG_TRADING_PHASE)).isEqualTo(8);
        assertThat(m.ordRejReason(RejectCause.AUCTION_FREEZE)).isEqualTo(8);
        assertThat(m.ordRejReason(RejectCause.INCOHERENT_TIF_ORDTYPE)).isEqualTo(8);
        assertThat(m.ordRejReason(RejectCause.MISSING_REQUIRED_PRICE)).isEqualTo(8);
    }

    @Test
    @DisplayName("nyse style other causes remain at fix spec defaults")
    void nyseStyleOtherCausesRemainAtFixSpecDefaults() {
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
    @DisplayName("nasdaq style phase freeze and order type map to 8")
    void nasdaqStylePhaseFreezeAndOrderTypeMapTo8() {
        RejectCodeMapper m = new PresetRejectCodeMapper(RejectCodePreset.NASDAQ_STYLE);
        assertThat(m.ordRejReason(RejectCause.WRONG_TRADING_PHASE)).isEqualTo(8);
        assertThat(m.ordRejReason(RejectCause.AUCTION_FREEZE)).isEqualTo(8);
        assertThat(m.ordRejReason(RejectCause.UNSUPPORTED_ORDER_TYPE)).isEqualTo(8);
    }

    @Test
    @DisplayName("nasdaq style does not conflate coherence and price presence")
    void nasdaqStyleDoesNotConflateCoherenceAndPricePresence() {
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
    @DisplayName("cme style unsupported exec inst maps to 99")
    void cmeStyleUnsupportedExecInstMapsTo99() {
        RejectCodeMapper m = new PresetRejectCodeMapper(RejectCodePreset.CME_STYLE);
        assertThat(m.ordRejReason(RejectCause.UNSUPPORTED_EXEC_INST)).isEqualTo(99);
    }

    @Test
    @DisplayName("cme style other causes remain at fix spec defaults")
    void cmeStyleOtherCausesRemainAtFixSpecDefaults() {
        RejectCodeMapper m = new PresetRejectCodeMapper(RejectCodePreset.CME_STYLE);
        assertThat(m.ordRejReason(RejectCause.WRONG_TRADING_PHASE)).isEqualTo(4);
        assertThat(m.ordRejReason(RejectCause.UNSUPPORTED_ORDER_TYPE)).isEqualTo(11);
        assertThat(m.ordRejReason(RejectCause.AUCTION_FREEZE)).isEqualTo(4);
    }

    // ------------------------------------------------------------------
    // EXCEEDS_LIMIT (T-0264)
    // ------------------------------------------------------------------

    @Test
    @DisplayName("every preset reports a limit refusal as 3 not as the phases code")
    void everyPresetReportsALimitRefusalAs3NotAsThePhasesCode() {
        for (final RejectCodePreset preset : RejectCodePreset.values()) {
            RejectCodeMapper m = new PresetRejectCodeMapper(preset);
            assertThat(m.ordRejReason(RejectCause.EXCEEDS_LIMIT)).as("%s", preset).isEqualTo(3);
        }
    }

    @Test
    @DisplayName("a limit refusals code can be overridden")
    void aLimitRefusalsCodeCanBeOverridden() {
        RejectCodeMapper m = new PresetRejectCodeMapper(RejectCodePreset.NYSE_STYLE,
                Map.of(RejectCause.EXCEEDS_LIMIT, 99));
        assertThat(m.ordRejReason(RejectCause.EXCEEDS_LIMIT)).isEqualTo(99);
    }

    // ------------------------------------------------------------------
    // Per-cause overrides
    // ------------------------------------------------------------------

    @Test
    @DisplayName("per cause override wins over preset")
    void perCauseOverrideWinsOverPreset() {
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
    @DisplayName("per cause override over fix spec works")
    void perCauseOverrideOverFixSpecWorks() {
        // Operator wants UNKNOWN_SYMBOL = 99 instead of FIX-spec's 1.
        RejectCodeMapper m = new PresetRejectCodeMapper(
                RejectCodePreset.FIX_SPEC,
                Map.of(RejectCause.UNKNOWN_SYMBOL, 99));
        assertThat(m.ordRejReason(RejectCause.UNKNOWN_SYMBOL)).isEqualTo(99);
        // Other causes unaffected.
        assertThat(m.ordRejReason(RejectCause.WRONG_TRADING_PHASE)).isEqualTo(4);
    }

    @Test
    @DisplayName("empty override map is permitted")
    void emptyOverrideMapIsPermitted() {
        RejectCodeMapper m = new PresetRejectCodeMapper(
                RejectCodePreset.NYSE_STYLE, Map.of());
        assertThat(m.ordRejReason(RejectCause.WRONG_TRADING_PHASE)).isEqualTo(8);
    }
}
