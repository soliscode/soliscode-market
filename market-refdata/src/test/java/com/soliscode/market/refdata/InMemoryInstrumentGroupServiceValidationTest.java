/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.refdata;

import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ChangeSource;
import com.soliscode.market.api.ConfigRole;
import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.GroupUpdate;
import com.soliscode.market.api.InstrumentGroup;
import com.soliscode.market.api.NewGroupRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RiskLimitsConfig;

import static com.soliscode.market.refdata.RecordWith.with;
import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for the ingress checks of [InMemoryInstrumentGroupService]: each rejection of a
/// create, update and delete, in the order the checks run, and who may change which fields.
@Tag("unit")
class InMemoryInstrumentGroupServiceValidationTest {

    private static final Principal OPERATOR = new Principal("op", Set.of(ConfigRole.VENUE_OPERATOR.name()), "test");
    private static final Principal RISK = new Principal("risk", Set.of(ConfigRole.RISK_ADMIN.name()), "test");
    private static final Principal ANON = new Principal("anon", Set.of(), "test");

    private static final NewGroupRequest CREATE = new NewGroupRequest("G1", "Group 1", null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    private static final GroupUpdate NO_CHANGE = new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(),
            FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
            FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
            FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
            FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
            FieldOverride.keep());
    private static final GroupUpdate RENAME = with(NO_CHANGE, "name", "Renamed");
    private static final GroupUpdate RISK_LIMITS = with(NO_CHANGE, "riskLimits",
            FieldOverride.set(RiskLimitsConfig.EMPTY));

    private InMemoryInstrumentGroupService service;

    @BeforeEach
    void setUp() {
        service = new InMemoryInstrumentGroupService();
        service.applyGroupCreated(InMemoryInstrumentGroupService.buildGroup(CREATE, 0L), OPERATOR, ChangeSource.REST);
    }

    @Test
    @DisplayName("create: missing request, reason or role, then each field rule in order")
    void validateCreateGroup() {
        assertThat(service.validateCreateGroup(null, OPERATOR, "r")).hasMessage("request must not be null");
        assertThat(service.validateCreateGroup(CREATE, OPERATOR, " "))
                .hasMessage("MISSING_REASON: reason must not be blank");
        assertThat(service.validateCreateGroup(CREATE, null, "r"))
                .hasMessage("FORBIDDEN: principal lacks VENUE_OPERATOR role");
        assertThat(service.validateCreateGroup(CREATE, RISK, "r"))
                .hasMessage("FORBIDDEN: principal lacks VENUE_OPERATOR role");
        assertThat(service.validateCreateGroup(with(CREATE, "groupId", " "), OPERATOR, "r"))
                .hasMessage("INVALID_REQUEST: groupId must not be blank");
        assertThat(service.validateCreateGroup(with(CREATE, "name", ""), OPERATOR, "r"))
                .hasMessage("INVALID_REQUEST: name must not be blank");
        assertThat(service.validateCreateGroup(with(CREATE, "contractMultiplier", 0L), OPERATOR, "r"))
                .hasMessage("INVALID_REQUEST: contract multiplier must be 1 or more; got 0");
        assertThat(service.validateCreateGroup(with(CREATE, "rfqMinQuoteSize", -1L), OPERATOR, "r"))
                .hasMessage("INVALID_REQUEST: RFQ minimum quote size must be 0 or more; got -1");
        assertThat(service.validateCreateGroup(with(CREATE, "rfqDealersPerRequestMin", 0), OPERATOR, "r"))
                .hasMessage("INVALID_REQUEST: rfq dealers-per-request min must be 1 or more; got 0");
        assertThat(service.validateCreateGroup(with(CREATE, "rfqDealersPerRequestMax", 0), OPERATOR, "r"))
                .hasMessage("INVALID_REQUEST: rfq dealers-per-request max must be 1 or more; got 0");
        assertThat(service.validateCreateGroup(with(CREATE, "rfqAnonymousMinDealers", 0), OPERATOR, "r"))
                .hasMessage("INVALID_REQUEST: rfq anonymization min-dealers must be 1 or more; got 0");

        NewGroupRequest valid = with(with(with(CREATE, "groupId", "G2"), "contractMultiplier", 1L),
                "rfqMinQuoteSize", 0L);
        assertThat(service.validateCreateGroup(valid, OPERATOR, "r")).isNull();
    }

    @Test
    @DisplayName("update: missing or empty update, reason, then the values it sets")
    void validateUpdateGroupValues() {
        assertThat(service.validateUpdateGroup("G1", null, OPERATOR, "r")).hasMessage("update must not be null");
        assertThat(service.validateUpdateGroup("G1", NO_CHANGE, OPERATOR, "r"))
                .hasMessage("INVALID_REQUEST: update must not be empty");
        assertThat(service.validateUpdateGroup("G1", RENAME, OPERATOR, null))
                .hasMessage("MISSING_REASON: reason must not be blank");
        assertThat(service.validateUpdateGroup("G1", with(NO_CHANGE, "contractMultiplier", FieldOverride.set(0L)),
                OPERATOR, "r")).hasMessage("INVALID_REQUEST: contract multiplier must be 1 or more; got 0");
        assertThat(service.validateUpdateGroup("G1", with(NO_CHANGE, "rfqMinQuoteSize", FieldOverride.set(-2L)),
                OPERATOR, "r")).hasMessage("INVALID_REQUEST: RFQ minimum quote size must be 0 or more; got -2");
        assertThat(service.validateUpdateGroup("G1",
                with(NO_CHANGE, "rfqDealersPerRequestMin", FieldOverride.set(0)), OPERATOR, "r"))
                .hasMessage("INVALID_REQUEST: rfq dealers-per-request min must be 1 or more; got 0");
        assertThat(service.validateUpdateGroup("G1",
                with(NO_CHANGE, "rfqDealersPerRequestMax", FieldOverride.set(0)), OPERATOR, "r"))
                .hasMessage("INVALID_REQUEST: rfq dealers-per-request max must be 1 or more; got 0");
        assertThat(service.validateUpdateGroup("G1",
                with(NO_CHANGE, "rfqAnonymousMinDealers", FieldOverride.set(0)), OPERATOR, "r"))
                .hasMessage("INVALID_REQUEST: rfq anonymization min-dealers must be 1 or more; got 0");
        // Clearing a value is not checked against its bounds.
        assertThat(service.validateUpdateGroup("G1", with(NO_CHANGE, "contractMultiplier", FieldOverride.clear()),
                OPERATOR, "r")).isNull();
    }

    @Test
    @DisplayName("update: an unknown group passes; an update that would make the group invalid is refused")
    void validateUpdateGroupPostState() {
        assertThat(service.validateUpdateGroup("NOPE", RENAME, OPERATOR, "r")).isNull();
        assertThat(service.validateUpdateGroup(null, RENAME, OPERATOR, "r")).isNull();
        assertThat(service.validateUpdateGroup("G1", RENAME, OPERATOR, "r")).isNull();

        Throwable blankName = service.validateUpdateGroup("G1", with(NO_CHANGE, "name", " "), OPERATOR, "r");
        assertThat(blankName).isInstanceOf(IllegalArgumentException.class).hasMessage("name must not be blank");
        assertThat(service.findGroup("G1").map(InstrumentGroup::name)).hasValue("Group 1");
    }

    @Test
    @DisplayName("update: a venue operator may change anything; a risk admin only the risk limits")
    void validateUpdateGroupRoles() {
        String forbidden = "FORBIDDEN: principal lacks required role for these fields";
        assertThat(service.validateUpdateGroup("G1", RENAME, null, "r")).hasMessage(forbidden);
        assertThat(service.validateUpdateGroup("G1", RENAME, OPERATOR, "r")).isNull();
        assertThat(service.validateUpdateGroup("G1", RISK_LIMITS, OPERATOR, "r")).isNull();

        assertThat(service.validateUpdateGroup("G1", RISK_LIMITS, RISK, "r")).isNull();
        assertThat(service.validateUpdateGroup("G1", with(NO_CHANGE, "riskLimits", FieldOverride.clear()), RISK, "r"))
                .isNull();
        assertThat(service.validateUpdateGroup("G1", RENAME, RISK, "r")).hasMessage(forbidden);
        assertThat(service.validateUpdateGroup("G1", with(RISK_LIMITS, "name", "Renamed"), RISK, "r"))
                .hasMessage(forbidden);
        assertThat(service.validateUpdateGroup("G1",
                with(RISK_LIMITS, "rfqQuoteLife", FieldOverride.clear()), RISK, "r")).hasMessage(forbidden);
        assertThat(service.validateUpdateGroup("G1",
                with(RISK_LIMITS, "tradingScheduleJson", FieldOverride.set("{}")), RISK, "r")).hasMessage(forbidden);
        assertThat(service.validateUpdateGroup("G1",
                with(NO_CHANGE, "rfqMinQuoteSize", FieldOverride.set(5L)), RISK, "r")).hasMessage(forbidden);
        assertThat(service.validateUpdateGroup("G1", RISK_LIMITS, ANON, "r")).hasMessage(forbidden);
    }

    @Test
    @DisplayName("delete: blank id, reason, role, then valid")
    void validateDeleteGroup() {
        assertThat(service.validateDeleteGroup(null, OPERATOR, "r"))
                .hasMessage("INVALID_REQUEST: groupId must not be blank");
        assertThat(service.validateDeleteGroup(" ", OPERATOR, "r"))
                .hasMessage("INVALID_REQUEST: groupId must not be blank");
        assertThat(service.validateDeleteGroup("G1", OPERATOR, ""))
                .hasMessage("MISSING_REASON: reason must not be blank");
        assertThat(service.validateDeleteGroup("G1", null, "r"))
                .hasMessage("FORBIDDEN: principal lacks VENUE_OPERATOR role");
        assertThat(service.validateDeleteGroup("G1", RISK, "r"))
                .hasMessage("FORBIDDEN: principal lacks VENUE_OPERATOR role");
        assertThat(service.validateDeleteGroup("G1", OPERATOR, "r")).isNull();
        Principal wildcard = new Principal("root", Set.of("*"), "test");
        assertThat(service.validateDeleteGroup("G1", wildcard, "r")).isNull();
    }
}
