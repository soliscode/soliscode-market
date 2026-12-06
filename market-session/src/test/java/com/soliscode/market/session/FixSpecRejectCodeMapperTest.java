/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.EnumSet;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.soliscode.market.api.RejectCause;

import static org.assertj.core.api.Assertions.assertThat;

/// Verifies the `fix-spec` preset (`FixSpecRejectCodeMapper`)
/// produces the documented default `OrdRejReason` for every
/// `RejectCause`. The exhaustive `switch` in `defaultFor` is the
/// compile-time regression guard for "new cause added without a
/// default"; this test is the runtime regression guard for "default
/// value drift".
///
/// Default values are sourced from ADR 021 (`docs/system-design/
/// system/decisions/021-configurable-reject-codes.md`).
@Tag("unit")
class FixSpecRejectCodeMapperTest {

    private final RejectCodeMapper mapper = new FixSpecRejectCodeMapper();

    @ParameterizedTest
    @EnumSource(value = RejectCause.class, names = {
            "INCOHERENT_TIF_ORDTYPE",
            "MISSING_REQUIRED_PRICE",
            "SPURIOUS_PRICE",
            "INCOHERENT_STOP_TIF",
            "UNSUPPORTED_ORDER_TYPE",
            "UNSUPPORTED_TIME_IN_FORCE",
            "UNSUPPORTED_SIDE",
            "UNSUPPORTED_EXEC_INST",
            "UNSUPPORTED_PEG_TYPE",
            "INVALID_HANDL_INST"
    })
    @DisplayName("unsupported order characteristic maps to 11")
    void unsupportedOrderCharacteristicMapsTo11(final RejectCause cause) {
        assertThat(mapper.ordRejReason(cause)).isEqualTo(11);
    }

    @ParameterizedTest
    @EnumSource(value = RejectCause.class, names = {
            "WRONG_TRADING_PHASE",
            "AUCTION_FREEZE"
    })
    @DisplayName("phase and freeze rejections map to 4")
    void phaseAndFreezeRejectionsMapTo4(final RejectCause cause) {
        assertThat(mapper.ordRejReason(cause)).isEqualTo(4);
    }

    @Test
    @DisplayName("kill switch active maps to 2 exchange closed")
    void killSwitchActiveMapsTo2ExchangeClosed() {
        assertThat(mapper.ordRejReason(RejectCause.KILL_SWITCH_ACTIVE)).isEqualTo(2);
        assertThat(mapper.ordRejReason(RejectCause.BREACH_LEVEL)).isEqualTo(99); // T-0587: Other
    }

    /// T-0260: a refusal for a limit on open orders is "Exceeds limit".
    @Test
    @DisplayName("exceeds limit maps to 3")
    void exceedsLimitMapsTo3() {
        assertThat(mapper.ordRejReason(RejectCause.EXCEEDS_LIMIT)).isEqualTo(3);
    }

    @Test
    @DisplayName("unknown symbol maps to 1")
    void unknownSymbolMapsTo1() {
        assertThat(mapper.ordRejReason(RejectCause.UNKNOWN_SYMBOL)).isEqualTo(1);
    }

    @Test
    @DisplayName("duplicate cl ord id maps to 6")
    void duplicateClOrdIdMapsTo6() {
        assertThat(mapper.ordRejReason(RejectCause.DUPLICATE_CLORDID)).isEqualTo(6);
    }

    @ParameterizedTest
    @EnumSource(value = RejectCause.class, names = {
            "VALIDATION_FAILED",
            "INTERNAL_ERROR",
            "OTHER"
    })
    @DisplayName("catch all causes map to 0")
    void catchAllCausesMapTo0(final RejectCause cause) {
        assertThat(mapper.ordRejReason(cause)).isEqualTo(0);
    }

    /// Defence-in-depth: ensure the test enum coverage matches
    /// `RejectCause.values()`. If a future task adds a new cause,
    /// the exhaustive switch in `FixSpecRejectCodeMapper.defaultFor`
    /// will compile-fail — but this test catches the case of a
    /// "default returned but never asserted" drift.
    @Test
    @DisplayName("a missing or unreadable field is 99 and an unsupported one 11, in every preset, unless overridden")
    void aMissingRequiredFieldIs99AndAnUnsupportedOneIs11InEveryPreset() {
        for (final RejectCodePreset preset : RejectCodePreset.values()) {
            RejectCodeMapper codes = new PresetRejectCodeMapper(preset);
            assertThat(codes.ordRejReason(RejectCause.REQUIRED_FIELD_MISSING)).as("%s", preset).isEqualTo(99);
            assertThat(codes.ordRejReason(RejectCause.UNSUPPORTED_REQUEST_FIELD)).as("%s", preset).isEqualTo(11);
            assertThat(codes.ordRejReason(RejectCause.INVALID_REQUEST_FIELD)).as("%s", preset).isEqualTo(99);
            RejectCodeMapper overridden = new PresetRejectCodeMapper(preset, java.util.Map.of(
                    RejectCause.REQUIRED_FIELD_MISSING, 5, RejectCause.UNSUPPORTED_REQUEST_FIELD, 0,
                    RejectCause.INVALID_REQUEST_FIELD, 4));
            assertThat(overridden.ordRejReason(RejectCause.REQUIRED_FIELD_MISSING)).as("%s", preset).isEqualTo(5);
            assertThat(overridden.ordRejReason(RejectCause.UNSUPPORTED_REQUEST_FIELD)).as("%s", preset).isZero();
            assertThat(overridden.ordRejReason(RejectCause.INVALID_REQUEST_FIELD)).as("%s", preset).isEqualTo(4);
        }
        assertThat(new PresetRejectCodeMapper(RejectCodePreset.CME_STYLE)
                .ordRejReason(RejectCause.UNSUPPORTED_EXEC_INST)).as("why it has a cause of its own").isEqualTo(99);
    }

    @Test
    @DisplayName("T-0482: an unsupported PriceType is 11 in every preset, unless overridden")
    void anUnsupportedPriceTypeIs11InEveryPreset() {
        assertThat(new FixSpecRejectCodeMapper().ordRejReason(RejectCause.UNSUPPORTED_PRICE_TYPE)).isEqualTo(11);
        for (final RejectCodePreset preset : RejectCodePreset.values()) {
            assertThat(new PresetRejectCodeMapper(preset).ordRejReason(RejectCause.UNSUPPORTED_PRICE_TYPE))
                    .as("%s", preset).isEqualTo(11);
            assertThat(new PresetRejectCodeMapper(preset, java.util.Map.of(RejectCause.UNSUPPORTED_PRICE_TYPE, 99))
                    .ordRejReason(RejectCause.UNSUPPORTED_PRICE_TYPE)).as("%s", preset).isEqualTo(99);
        }
    }

    @Test
    @DisplayName("T-0485: an unsupported trading session is 11 in every preset, unless overridden")
    void anUnsupportedTradingSessionIs11InEveryPreset() {
        RejectCause cause = RejectCause.UNSUPPORTED_TRADING_SESSION;
        assertThat(new FixSpecRejectCodeMapper().ordRejReason(cause)).isEqualTo(11);
        for (final RejectCodePreset preset : RejectCodePreset.values()) {
            assertThat(new PresetRejectCodeMapper(preset).ordRejReason(cause)).as("%s", preset).isEqualTo(11);
            assertThat(new PresetRejectCodeMapper(preset, java.util.Map.of(cause, 99)).ordRejReason(cause))
                    .as("%s", preset).isEqualTo(99);
        }
    }

    @Test
    @DisplayName("T-0483: an unsupported QtyType is 11 in every preset, unless overridden")
    void anUnsupportedQtyTypeIs11InEveryPreset() {
        assertThat(new FixSpecRejectCodeMapper().ordRejReason(RejectCause.UNSUPPORTED_QTY_TYPE)).isEqualTo(11);
        for (final RejectCodePreset preset : RejectCodePreset.values()) {
            assertThat(new PresetRejectCodeMapper(preset).ordRejReason(RejectCause.UNSUPPORTED_QTY_TYPE))
                    .as("%s", preset).isEqualTo(11);
            assertThat(new PresetRejectCodeMapper(preset, java.util.Map.of(RejectCause.UNSUPPORTED_QTY_TYPE, 99))
                    .ordRejReason(RejectCause.UNSUPPORTED_QTY_TYPE)).as("%s", preset).isEqualTo(99);
        }
    }

    @Test
    @DisplayName("T-0520: an order too long for a log entry is 99 in every preset, unless overridden")
    void anOrderTooLongForAnEntryIs99InEveryPreset() {
        for (final RejectCodePreset preset : RejectCodePreset.values()) {
            assertThat(new PresetRejectCodeMapper(preset).ordRejReason(RejectCause.ORDER_TOO_LONG)).as("%s", preset)
                    .isEqualTo(99);
            assertThat(new PresetRejectCodeMapper(preset, java.util.Map.of(RejectCause.ORDER_TOO_LONG, 3))
                    .ordRejReason(RejectCause.ORDER_TOO_LONG)).as("%s", preset).isEqualTo(3);
        }
    }

    @Test
    @DisplayName("every cause is covered by this test")
    void everyCauseIsCoveredByThisTest() {
        EnumSet<RejectCause> covered = EnumSet.of(
                RejectCause.INCOHERENT_TIF_ORDTYPE,
                RejectCause.MISSING_REQUIRED_PRICE,
                RejectCause.SPURIOUS_PRICE,
                RejectCause.INCOHERENT_STOP_TIF,
                RejectCause.UNSUPPORTED_ORDER_TYPE,
                RejectCause.UNSUPPORTED_TIME_IN_FORCE,
                RejectCause.UNSUPPORTED_SIDE,
                RejectCause.UNSUPPORTED_EXEC_INST,
                RejectCause.UNSUPPORTED_PEG_TYPE,
                RejectCause.INVALID_HANDL_INST,
                RejectCause.WRONG_TRADING_PHASE,
                RejectCause.AUCTION_FREEZE,
                RejectCause.KILL_SWITCH_ACTIVE,
                RejectCause.BREACH_LEVEL,
                RejectCause.UNKNOWN_SYMBOL,
                RejectCause.DUPLICATE_CLORDID,
                RejectCause.EXCEEDS_LIMIT,
                RejectCause.VALIDATION_FAILED,
                RejectCause.INTERNAL_ERROR,
                RejectCause.OTHER,
                RejectCause.REQUIRED_FIELD_MISSING,
                RejectCause.UNSUPPORTED_REQUEST_FIELD,
                RejectCause.INVALID_REQUEST_FIELD,
                RejectCause.ORDER_TOO_LONG,
                RejectCause.UNSUPPORTED_PRICE_TYPE,
                RejectCause.UNSUPPORTED_QTY_TYPE,
                RejectCause.UNSUPPORTED_TRADING_SESSION);
        assertThat(covered).containsExactlyInAnyOrder(RejectCause.values());
    }
}
