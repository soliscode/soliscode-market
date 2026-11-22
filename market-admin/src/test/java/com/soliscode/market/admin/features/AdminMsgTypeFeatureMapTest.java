/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.features;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.features.MassOpFeature;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AdminMsgTypeFeatureMapTest {

    @Test
    void massActionMapsToMassActionFeature() {
        // FIX 35=CA (OrderMassActionRequest) is the only admin-port
        // catalog-gated MsgType in v1.
        assertThat(AdminMsgTypeFeatureMap.lookup("CA"))
                .isEqualTo(MassOpFeature.MASS_ACTION);
    }

    @Test
    void unknownMsgTypeReturnsNull() {
        assertThat(AdminMsgTypeFeatureMap.lookup("ZZ")).isNull();
        assertThat(AdminMsgTypeFeatureMap.lookup("")).isNull();
    }

    @Test
    void sessionPortMsgTypesAreNotInAdminMap() {
        // Admin map MUST NOT include MsgTypes that belong to the
        // session ports — they are gated by SessionMsgTypeFeatureMap
        // in market-session.
        assertThat(AdminMsgTypeFeatureMap.lookup("q")).isNull();   // MassCancel — session
        assertThat(AdminMsgTypeFeatureMap.lookup("R")).isNull();   // QuoteRequest — session
        assertThat(AdminMsgTypeFeatureMap.lookup("AB")).isNull();  // MultilegOrder — session
    }
}
