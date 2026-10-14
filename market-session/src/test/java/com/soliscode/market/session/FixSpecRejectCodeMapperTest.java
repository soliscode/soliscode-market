package com.soliscode.market.session;

import java.util.EnumSet;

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
    void unsupportedOrderCharacteristic_mapsTo11(final RejectCause cause) {
        assertThat(mapper.ordRejReason(cause)).isEqualTo(11);
    }

    @ParameterizedTest
    @EnumSource(value = RejectCause.class, names = {
            "WRONG_TRADING_PHASE",
            "AUCTION_FREEZE"
    })
    void phaseAndFreezeRejections_mapTo4(final RejectCause cause) {
        assertThat(mapper.ordRejReason(cause)).isEqualTo(4);
    }

    @Test
    void killSwitchActive_mapsTo2_exchangeClosed() {
        assertThat(mapper.ordRejReason(RejectCause.KILL_SWITCH_ACTIVE)).isEqualTo(2);
    }

    /// T-0260: a refusal for a limit on open orders is "Exceeds limit".
    @Test
    void exceedsLimit_mapsTo3() {
        assertThat(mapper.ordRejReason(RejectCause.EXCEEDS_LIMIT)).isEqualTo(3);
    }

    @Test
    void unknownSymbol_mapsTo1() {
        assertThat(mapper.ordRejReason(RejectCause.UNKNOWN_SYMBOL)).isEqualTo(1);
    }

    @Test
    void duplicateClOrdId_mapsTo6() {
        assertThat(mapper.ordRejReason(RejectCause.DUPLICATE_CLORDID)).isEqualTo(6);
    }

    @ParameterizedTest
    @EnumSource(value = RejectCause.class, names = {
            "VALIDATION_FAILED",
            "INTERNAL_ERROR",
            "OTHER"
    })
    void catchAllCauses_mapTo0(final RejectCause cause) {
        assertThat(mapper.ordRejReason(cause)).isEqualTo(0);
    }

    /// Defence-in-depth: ensure the test enum coverage matches
    /// `RejectCause.values()`. If a future task adds a new cause,
    /// the exhaustive switch in `FixSpecRejectCodeMapper.defaultFor`
    /// will compile-fail — but this test catches the case of a
    /// "default returned but never asserted" drift.
    @Test
    void everyCause_isCovered_byThisTest() {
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
                RejectCause.UNKNOWN_SYMBOL,
                RejectCause.DUPLICATE_CLORDID,
                RejectCause.EXCEEDS_LIMIT,
                RejectCause.VALIDATION_FAILED,
                RejectCause.INTERNAL_ERROR,
                RejectCause.OTHER);
        assertThat(covered).containsExactlyInAnyOrder(RejectCause.values());
    }
}
