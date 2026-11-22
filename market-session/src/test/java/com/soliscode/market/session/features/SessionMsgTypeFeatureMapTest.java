/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.features;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.features.CrossMultilegFeature;
import com.soliscode.market.api.features.MassOpFeature;
import com.soliscode.market.api.features.PostTradeFeature;
import com.soliscode.market.api.features.QuoteFeature;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class SessionMsgTypeFeatureMapTest {

    @Test
    void massCancelMsgTypeMapsToMassCancelFeature() {
        assertThat(SessionMsgTypeFeatureMap.lookup("q"))
                .isEqualTo(MassOpFeature.MASS_CANCEL);
    }

    @Test
    void massStatusMsgTypeMapsToMassStatusFeature() {
        assertThat(SessionMsgTypeFeatureMap.lookup("AF"))
                .isEqualTo(MassOpFeature.MASS_STATUS);
    }

    @Test
    void quoteRequestMsgTypeMapsToRfqFeature() {
        assertThat(SessionMsgTypeFeatureMap.lookup("R"))
                .isEqualTo(QuoteFeature.RFQ);
    }

    @Test
    void massQuoteMsgTypeMapsToMassQuoteFeature() {
        assertThat(SessionMsgTypeFeatureMap.lookup("i"))
                .isEqualTo(QuoteFeature.MASS_QUOTE);
    }

    @Test
    void multilegMsgTypeMapsToMultilegFeature() {
        assertThat(SessionMsgTypeFeatureMap.lookup("AB"))
                .isEqualTo(CrossMultilegFeature.MULTILEG);
        assertThat(SessionMsgTypeFeatureMap.lookup("AC"))
                .isEqualTo(CrossMultilegFeature.MULTILEG);
    }

    @Test
    void allocationMsgTypeMapsToAllocationFeature() {
        assertThat(SessionMsgTypeFeatureMap.lookup("J"))
                .isEqualTo(PostTradeFeature.ALLOCATION);
        assertThat(SessionMsgTypeFeatureMap.lookup("AS"))
                .isEqualTo(PostTradeFeature.ALLOCATION);
    }

    @Test
    void confirmationMsgTypeMapsToConfirmationFeature() {
        assertThat(SessionMsgTypeFeatureMap.lookup("AK"))
                .isEqualTo(PostTradeFeature.CONFIRMATION);
    }

    @Test
    @DisplayName("baseline fix msg type is not mapped returns null")
    void baselineFixMsgTypeIsNotMappedReturnsNull() {
        // D / F / G / H are FIX 4.4 baseline order-entry messages,
        // never catalog-gated.
        assertThat(SessionMsgTypeFeatureMap.lookup("D")).isNull();
        assertThat(SessionMsgTypeFeatureMap.lookup("F")).isNull();
        assertThat(SessionMsgTypeFeatureMap.lookup("G")).isNull();
    }

    @Test
    void unknownMsgTypeReturnsNull() {
        assertThat(SessionMsgTypeFeatureMap.lookup("ZZ")).isNull();
        assertThat(SessionMsgTypeFeatureMap.lookup("")).isNull();
    }

    @Test
    @DisplayName("mass action is in session map and flagged admin only")
    void massActionIsInSessionMapAndFlaggedAdminOnly() {
        // CA (OrderMassActionRequest) was admin-only-not-in-session
        // before T-0042. T-0042 added it to the session map AND to the
        // admin-only set so the catalog gate produces the right
        // BusinessRejectReason=6 (Application Not Available) when an
        // order-entry session sends 35=CA against a venue that enables
        // MASS_ACTION.
        assertThat(SessionMsgTypeFeatureMap.lookup("CA"))
                .isEqualTo(MassOpFeature.MASS_ACTION);
        assertThat(SessionMsgTypeFeatureMap.isAdminOnly("CA")).isTrue();
    }

    @Test
    void businessPortMsgTypesAreNotAdminOnly() {
        // Other catalog-gated business-port MsgTypes are NOT admin-only.
        assertThat(SessionMsgTypeFeatureMap.isAdminOnly("q")).isFalse();
        assertThat(SessionMsgTypeFeatureMap.isAdminOnly("AF")).isFalse();
        assertThat(SessionMsgTypeFeatureMap.isAdminOnly("R")).isFalse();
        assertThat(SessionMsgTypeFeatureMap.isAdminOnly("AB")).isFalse();
    }

    @Test
    void unknownMsgTypeIsNotAdminOnly() {
        assertThat(SessionMsgTypeFeatureMap.isAdminOnly("ZZ")).isFalse();
        assertThat(SessionMsgTypeFeatureMap.isAdminOnly("")).isFalse();
    }
}
