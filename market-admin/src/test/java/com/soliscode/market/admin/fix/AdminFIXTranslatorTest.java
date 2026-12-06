/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.fix;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.BreachLimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class AdminFIXTranslatorTest {

    private final AdminFIXTranslator translator = new AdminFIXTranslator();

    // ------------------------------------------------------------------
    // fromSecurityTradingStatus
    // ------------------------------------------------------------------

    @Test
    @DisplayName("security trading status 2 halt")
    void securityTradingStatus2Halt() {
        assertThat(translator.fromSecurityTradingStatus(2, 0))
                .isEqualTo(AdminCommandType.HALT_INSTRUMENT.wireValue());
    }

    @Test
    @DisplayName("security trading status 3 suspend")
    void securityTradingStatus3Suspend() {
        assertThat(translator.fromSecurityTradingStatus(3, 0))
                .isEqualTo(AdminCommandType.SUSPEND_INSTRUMENT.wireValue());
    }

    @Test
    @DisplayName("security trading status 17 resume")
    void securityTradingStatus17Resume() {
        assertThat(translator.fromSecurityTradingStatus(17, 0))
                .isEqualTo(AdminCommandType.RESUME_INSTRUMENT.wireValue());
    }

    @Test
    @DisplayName("security trading status 21 sub req 1 trigger auction")
    void securityTradingStatus21SubReq1TriggerAuction() {
        assertThat(translator.fromSecurityTradingStatus(21, 1))
                .isEqualTo(AdminCommandType.TRIGGER_INTRADAY_AUCTION.wireValue());
    }

    @Test
    @DisplayName("security trading status 21 sub req 0 resume via auction")
    void securityTradingStatus21SubReq0ResumeViaAuction() {
        assertThat(translator.fromSecurityTradingStatus(21, 0))
                .isEqualTo(AdminCommandType.RESUME_INSTRUMENT_AUCTION.wireValue());
    }

    @Test
    @DisplayName("security trading status 100 unsuspend")
    void securityTradingStatus100Unsuspend() {
        assertThat(translator.fromSecurityTradingStatus(100, 0))
                .isEqualTo(AdminCommandType.UNSUSPEND_INSTRUMENT.wireValue());
    }

    @Test
    @DisplayName("security trading status unknown throws")
    void securityTradingStatusUnknownThrows() {
        assertThatThrownBy(() -> translator.fromSecurityTradingStatus(999, 0))
                .isInstanceOf(UnknownAdminCommandException.class)
                .hasMessageContaining("999");
    }

    // ------------------------------------------------------------------
    // fromUserRequestType
    // ------------------------------------------------------------------

    @Test
    @DisplayName("user request type 4 kill switch session")
    void userRequestType4KillSwitchSession() {
        assertThat(translator.fromUserRequestType(4))
                .isEqualTo(AdminCommandType.KILL_SWITCH_SESSION.wireValue());
    }

    @Test
    @DisplayName("user request type 5 suspend participant")
    void userRequestType5SuspendParticipant() {
        assertThat(translator.fromUserRequestType(5))
                .isEqualTo(AdminCommandType.SUSPEND_PARTICIPANT.wireValue());
    }

    @Test
    @DisplayName("user request type 6 unsuspend participant")
    void userRequestType6UnsuspendParticipant() {
        assertThat(translator.fromUserRequestType(6))
                .isEqualTo(AdminCommandType.UNSUSPEND_PARTICIPANT.wireValue());
    }

    @Test
    @DisplayName("user request type 7 query session detail")
    void userRequestType7QuerySessionDetail() {
        assertThat(translator.fromUserRequestType(7))
                .isEqualTo(AdminCommandType.QUERY_SESSION_DETAIL.wireValue());
    }

    @Test
    @DisplayName("user request type 8 unblock session")
    void userRequestType8UnblockSession() {
        assertThat(translator.fromUserRequestType(8))
                .isEqualTo(AdminCommandType.UNBLOCK_TARGET.wireValue());
    }

    @Test
    @DisplayName("user request type 9 unblock firm")
    void userRequestType9UnblockFirm() {
        assertThat(translator.fromUserRequestType(9))
                .isEqualTo(AdminCommandType.UNBLOCK_TARGET.wireValue());
    }

    @Test
    @DisplayName("user request type 10 unblock account")
    void userRequestType10UnblockAccount() {
        assertThat(translator.fromUserRequestType(10))
                .isEqualTo(AdminCommandType.UNBLOCK_TARGET.wireValue());
    }

    @Test
    @DisplayName("user request type 11 query blocked")
    void userRequestType11QueryBlocked() {
        assertThat(translator.fromUserRequestType(11))
                .isEqualTo(AdminCommandType.QUERY_BLOCKED.wireValue());
    }

    @Test
    @DisplayName("user request type 12 update config typed")
    void userRequestType12UpdateConfigTyped() {
        assertThat(translator.fromUserRequestType(12))
                .isEqualTo(AdminCommandType.UPDATE_CONFIG_TYPED.wireValue());
    }

    @Test
    @DisplayName("user request type 13 reset config typed")
    void userRequestType13ResetConfigTyped() {
        assertThat(translator.fromUserRequestType(13))
                .isEqualTo(AdminCommandType.RESET_CONFIG_TYPED.wireValue());
    }

    @Test
    @DisplayName("T-0587: user request type 14 breach release, its firm and limit in Username")
    void userRequestType14BreachRelease() {
        assertThat(translator.fromUserRequestType(14)).isEqualTo(AdminCommandType.BREACH_RELEASE.wireValue());
        assertThat(translator.breachRelease("7:firm-open-exposure"))
                .isEqualTo(new AdminFIXTranslator.BreachTarget(7, BreachLimit.FIRM_OPEN_EXPOSURE));
        assertThat(translator.breachRelease(" 8 : 2 "))
                .isEqualTo(new AdminFIXTranslator.BreachTarget(8, BreachLimit.FIRM_RESTING_ORDERS));
        assertThat(translator.breachRelease(null)).isNull();
        assertThat(translator.breachRelease("7")).isNull();
        assertThat(translator.breachRelease(":1")).isNull();
        assertThat(translator.breachRelease("x:1")).isNull();
        assertThat(translator.breachRelease("0:1")).isNull();
        assertThat(translator.breachRelease("7:venue")).isNull();
    }

    @Test
    @DisplayName("user request type unknown throws")
    void userRequestTypeUnknownThrows() {
        assertThatThrownBy(() -> translator.fromUserRequestType(99))
                .isInstanceOf(UnknownAdminCommandException.class)
                .hasMessageContaining("99");
    }

    // ------------------------------------------------------------------
    // isConfigCommand
    // ------------------------------------------------------------------

    @Test
    @DisplayName("is config command update config typed true")
    void isConfigCommandUpdateConfigTypedTrue() {
        assertThat(translator.isConfigCommand(AdminCommandType.UPDATE_CONFIG_TYPED.wireValue()))
                .isTrue();
    }

    @Test
    @DisplayName("is config command reset config typed true")
    void isConfigCommandResetConfigTypedTrue() {
        assertThat(translator.isConfigCommand(AdminCommandType.RESET_CONFIG_TYPED.wireValue()))
                .isTrue();
    }

    @Test
    @DisplayName("is config command halt false")
    void isConfigCommandHaltFalse() {
        assertThat(translator.isConfigCommand(AdminCommandType.HALT_INSTRUMENT.wireValue()))
                .isFalse();
    }

    @Test
    @DisplayName("is config command kill switch false")
    void isConfigCommandKillSwitchFalse() {
        assertThat(translator.isConfigCommand(AdminCommandType.KILL_SWITCH_SESSION.wireValue()))
                .isFalse();
    }

    // --- MassActionType (1373) — T-0029 Phase D ---

    @Test
    @DisplayName("from mass action type suspend maps to suspend participant")
    void fromMassActionTypeSuspendMapsToSuspendParticipant() {
        assertThat(translator.fromMassActionType('1'))
                .isEqualTo(AdminCommandType.SUSPEND_PARTICIPANT.wireValue());
    }

    @Test
    @DisplayName("from mass action type release maps to unsuspend participant")
    void fromMassActionTypeReleaseMapsToUnsuspendParticipant() {
        assertThat(translator.fromMassActionType('2'))
                .isEqualTo(AdminCommandType.UNSUSPEND_PARTICIPANT.wireValue());
    }

    @Test
    @DisplayName("from mass action type cancel maps to kill switch session")
    void fromMassActionTypeCancelMapsToKillSwitchSession() {
        assertThat(translator.fromMassActionType('3'))
                .isEqualTo(AdminCommandType.KILL_SWITCH_SESSION.wireValue());
    }

    @Test
    @DisplayName("from mass action type unknown value throws")
    void fromMassActionTypeUnknownValueThrows() {
        assertThatThrownBy(() -> translator.fromMassActionType('9'))
                .isInstanceOf(UnknownAdminCommandException.class)
                .hasMessageContaining("MassActionType");
    }

    // --- MassActionScope (1374) ---

    @Test
    @DisplayName("from mass action scope all orders is supported")
    void fromMassActionScopeAllOrdersIsSupported() {
        assertThat(translator.fromMassActionScope(7))
                .isEqualTo(AdminCommandType.KILL_SWITCH_SESSION.wireValue());
    }

    @Test
    @DisplayName("from mass action scope per security is unsupported in V1")
    void fromMassActionScopePerSecurityIsUnsupportedInV1() {
        assertThatThrownBy(() -> translator.fromMassActionScope(1))
                .isInstanceOf(UnknownAdminCommandException.class)
                .hasMessageContaining("MassActionScope");
    }
}
