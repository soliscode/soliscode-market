/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0522 (ADR 057, section 5): a gateway refuses the sessions of another.
@Tag("unit")
class GatewayAssignmentTest {

    @Test
    @DisplayName("a session of this gateway, or one reference data does not know, passes; another's is refused")
    void anotherGatewaysSessionIsRefused() {
        Map<String, Integer> gateways = Map.of("A", 1, "B", 2);
        GatewayAssignment one = new GatewayAssignment(1, compId -> gateways.getOrDefault(compId, 0));

        assertThat(one.ownGateway()).isEqualTo(1);
        assertThat(one.refusal("A")).isNull();
        assertThat(one.refusal("UNKNOWN")).as("left to the other checks").isNull();
        assertThat(one.refusal("B")).isEqualTo("Session B is served by gateway 2, not by this gateway (1): log on "
                + "to gateway 2");
    }
}
