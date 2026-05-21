package com.soliscode.market.admin.fix;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AdminCommandType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class AdminFIXTranslatorTest {

    private final AdminFIXTranslator translator = new AdminFIXTranslator();

    // ------------------------------------------------------------------
    // fromSecurityTradingStatus
    // ------------------------------------------------------------------

    @Test
    void securityTradingStatus_2_halt() {
        assertThat(translator.fromSecurityTradingStatus(2, 0))
                .isEqualTo(AdminCommandType.HALT_INSTRUMENT.wireValue());
    }

    @Test
    void securityTradingStatus_3_suspend() {
        assertThat(translator.fromSecurityTradingStatus(3, 0))
                .isEqualTo(AdminCommandType.SUSPEND_INSTRUMENT.wireValue());
    }

    @Test
    void securityTradingStatus_17_resume() {
        assertThat(translator.fromSecurityTradingStatus(17, 0))
                .isEqualTo(AdminCommandType.RESUME_INSTRUMENT.wireValue());
    }

    @Test
    void securityTradingStatus_21_subReq1_triggerAuction() {
        assertThat(translator.fromSecurityTradingStatus(21, 1))
                .isEqualTo(AdminCommandType.TRIGGER_INTRADAY_AUCTION.wireValue());
    }

    @Test
    void securityTradingStatus_21_subReq0_resumeViaAuction() {
        assertThat(translator.fromSecurityTradingStatus(21, 0))
                .isEqualTo(AdminCommandType.RESUME_INSTRUMENT_AUCTION.wireValue());
    }

    @Test
    void securityTradingStatus_100_unsuspend() {
        assertThat(translator.fromSecurityTradingStatus(100, 0))
                .isEqualTo(AdminCommandType.UNSUSPEND_INSTRUMENT.wireValue());
    }

    @Test
    void securityTradingStatus_unknown_throws() {
        assertThatThrownBy(() -> translator.fromSecurityTradingStatus(999, 0))
                .isInstanceOf(UnknownAdminCommandException.class)
                .hasMessageContaining("999");
    }

    // ------------------------------------------------------------------
    // fromUserRequestType
    // ------------------------------------------------------------------

    @Test
    void userRequestType_4_killSwitchSession() {
        assertThat(translator.fromUserRequestType(4))
                .isEqualTo(AdminCommandType.KILL_SWITCH_SESSION.wireValue());
    }

    @Test
    void userRequestType_5_suspendParticipant() {
        assertThat(translator.fromUserRequestType(5))
                .isEqualTo(AdminCommandType.SUSPEND_PARTICIPANT.wireValue());
    }

    @Test
    void userRequestType_6_unsuspendParticipant() {
        assertThat(translator.fromUserRequestType(6))
                .isEqualTo(AdminCommandType.UNSUSPEND_PARTICIPANT.wireValue());
    }

    @Test
    void userRequestType_7_querySessionDetail() {
        assertThat(translator.fromUserRequestType(7))
                .isEqualTo(AdminCommandType.QUERY_SESSION_DETAIL.wireValue());
    }

    @Test
    void userRequestType_8_unblockSession() {
        assertThat(translator.fromUserRequestType(8))
                .isEqualTo(AdminCommandType.UNBLOCK_TARGET.wireValue());
    }

    @Test
    void userRequestType_9_unblockFirm() {
        assertThat(translator.fromUserRequestType(9))
                .isEqualTo(AdminCommandType.UNBLOCK_TARGET.wireValue());
    }

    @Test
    void userRequestType_10_unblockAccount() {
        assertThat(translator.fromUserRequestType(10))
                .isEqualTo(AdminCommandType.UNBLOCK_TARGET.wireValue());
    }

    @Test
    void userRequestType_11_queryBlocked() {
        assertThat(translator.fromUserRequestType(11))
                .isEqualTo(AdminCommandType.QUERY_BLOCKED.wireValue());
    }

    @Test
    void userRequestType_12_updateConfigTyped() {
        assertThat(translator.fromUserRequestType(12))
                .isEqualTo(AdminCommandType.UPDATE_CONFIG_TYPED.wireValue());
    }

    @Test
    void userRequestType_13_resetConfigTyped() {
        assertThat(translator.fromUserRequestType(13))
                .isEqualTo(AdminCommandType.RESET_CONFIG_TYPED.wireValue());
    }

    @Test
    void userRequestType_unknown_throws() {
        assertThatThrownBy(() -> translator.fromUserRequestType(99))
                .isInstanceOf(UnknownAdminCommandException.class)
                .hasMessageContaining("99");
    }

    // ------------------------------------------------------------------
    // isConfigCommand
    // ------------------------------------------------------------------

    @Test
    void isConfigCommand_updateConfigTyped_true() {
        assertThat(translator.isConfigCommand(AdminCommandType.UPDATE_CONFIG_TYPED.wireValue()))
                .isTrue();
    }

    @Test
    void isConfigCommand_resetConfigTyped_true() {
        assertThat(translator.isConfigCommand(AdminCommandType.RESET_CONFIG_TYPED.wireValue()))
                .isTrue();
    }

    @Test
    void isConfigCommand_halt_false() {
        assertThat(translator.isConfigCommand(AdminCommandType.HALT_INSTRUMENT.wireValue()))
                .isFalse();
    }

    @Test
    void isConfigCommand_killSwitch_false() {
        assertThat(translator.isConfigCommand(AdminCommandType.KILL_SWITCH_SESSION.wireValue()))
                .isFalse();
    }

    // --- MassActionType (1373) — T-0029 Phase D ---

    @Test
    void fromMassActionType_suspend_mapsToSuspendParticipant() {
        assertThat(translator.fromMassActionType('1'))
                .isEqualTo(AdminCommandType.SUSPEND_PARTICIPANT.wireValue());
    }

    @Test
    void fromMassActionType_release_mapsToUnsuspendParticipant() {
        assertThat(translator.fromMassActionType('2'))
                .isEqualTo(AdminCommandType.UNSUSPEND_PARTICIPANT.wireValue());
    }

    @Test
    void fromMassActionType_cancel_mapsToKillSwitchSession() {
        assertThat(translator.fromMassActionType('3'))
                .isEqualTo(AdminCommandType.KILL_SWITCH_SESSION.wireValue());
    }

    @Test
    void fromMassActionType_unknownValue_throws() {
        assertThatThrownBy(() -> translator.fromMassActionType('9'))
                .isInstanceOf(UnknownAdminCommandException.class)
                .hasMessageContaining("MassActionType");
    }

    // --- MassActionScope (1374) ---

    @Test
    void fromMassActionScope_allOrders_isSupported() {
        assertThat(translator.fromMassActionScope(7))
                .isEqualTo(AdminCommandType.KILL_SWITCH_SESSION.wireValue());
    }

    @Test
    void fromMassActionScope_perSecurity_isUnsupportedInV1() {
        assertThatThrownBy(() -> translator.fromMassActionScope(1))
                .isInstanceOf(UnknownAdminCommandException.class)
                .hasMessageContaining("MassActionScope");
    }
}
