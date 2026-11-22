/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RejectCause;
import com.soliscode.market.session.RejectCodeMapper;
import com.soliscode.market.session.RejectCodePreset;

import static org.assertj.core.api.Assertions.assertThat;

/// Verifies `SessionConfiguration.buildRejectCodeMapper(...)`
/// resolves the configured `RejectCodePreset` + per-cause
/// overrides into the right wire codes (T-0054 Phase 3 / ADR 021).
/// The Spring `@Bean` factory thin-wraps this helper so the
/// configuration-binding contract is what the helper tests cover
/// — actual property binding is exercised by Spring on context
/// refresh and is verified by the existing `MarketConfigValidator`
/// pipeline.
@Tag("unit")
class RejectCodeMapperConfigurationTest {

    @Test
    @DisplayName("null config block yields fix spec defaults")
    void nullConfigBlockYieldsFixSpecDefaults() {
        RejectCodeMapper mapper = SessionConfiguration.buildRejectCodeMapper(null);
        assertThat(mapper.ordRejReason(RejectCause.WRONG_TRADING_PHASE)).isEqualTo(4);
        assertThat(mapper.ordRejReason(RejectCause.AUCTION_FREEZE)).isEqualTo(4);
        assertThat(mapper.ordRejReason(RejectCause.UNSUPPORTED_ORDER_TYPE)).isEqualTo(11);
        assertThat(mapper.ordRejReason(RejectCause.UNKNOWN_SYMBOL)).isEqualTo(1);
    }

    @Test
    @DisplayName("preset without overrides applies preset table")
    void presetWithoutOverridesAppliesPresetTable() {
        RejectCodeMapper mapper = SessionConfiguration.buildRejectCodeMapper(
                new SessionStoreProperties.RejectCodes(
                        RejectCodePreset.NYSE_STYLE, (java.util.Map<RejectCause, Integer>) null));
        assertThat(mapper.ordRejReason(RejectCause.WRONG_TRADING_PHASE)).isEqualTo(8);
        assertThat(mapper.ordRejReason(RejectCause.AUCTION_FREEZE)).isEqualTo(8);
        assertThat(mapper.ordRejReason(RejectCause.UNSUPPORTED_ORDER_TYPE)).isEqualTo(11);
    }

    @Test
    @DisplayName("overrides without preset applies fix spec plus overrides")
    void overridesWithoutPresetAppliesFixSpecPlusOverrides() {
        RejectCodeMapper mapper = SessionConfiguration.buildRejectCodeMapper(
                new SessionStoreProperties.RejectCodes(
                        (RejectCodePreset) null,
                        Map.of(RejectCause.UNKNOWN_SYMBOL, 99)));
        // FIX-spec default for UNKNOWN_SYMBOL is 1; override flips to 99.
        assertThat(mapper.ordRejReason(RejectCause.UNKNOWN_SYMBOL)).isEqualTo(99);
        // Other causes unchanged.
        assertThat(mapper.ordRejReason(RejectCause.WRONG_TRADING_PHASE)).isEqualTo(4);
    }

    @Test
    @DisplayName("preset and overrides overrides win")
    void presetAndOverridesOverridesWin() {
        RejectCodeMapper mapper = SessionConfiguration.buildRejectCodeMapper(
                new SessionStoreProperties.RejectCodes(
                        RejectCodePreset.NYSE_STYLE,
                        Map.of(RejectCause.AUCTION_FREEZE, 99)));
        // NYSE preset says AUCTION_FREEZE = 8; operator override forces 99.
        assertThat(mapper.ordRejReason(RejectCause.AUCTION_FREEZE)).isEqualTo(99);
        // Other NYSE causes still apply.
        assertThat(mapper.ordRejReason(RejectCause.WRONG_TRADING_PHASE)).isEqualTo(8);
    }

    @Test
    @DisplayName("empty reject codes block yields fix spec defaults")
    void emptyRejectCodesBlockYieldsFixSpecDefaults() {
        RejectCodeMapper mapper = SessionConfiguration.buildRejectCodeMapper(
                new SessionStoreProperties.RejectCodes(
                        (RejectCodePreset) null, (java.util.Map<RejectCause, Integer>) null));
        assertThat(mapper.ordRejReason(RejectCause.WRONG_TRADING_PHASE)).isEqualTo(4);
    }

    @Test
    @DisplayName("cme preset picks up exec inst override")
    void cmePresetPicksUpExecInstOverride() {
        RejectCodeMapper mapper = SessionConfiguration.buildRejectCodeMapper(
                new SessionStoreProperties.RejectCodes(
                        RejectCodePreset.CME_STYLE, (java.util.Map<RejectCause, Integer>) null));
        assertThat(mapper.ordRejReason(RejectCause.UNSUPPORTED_EXEC_INST)).isEqualTo(99);
    }
}
