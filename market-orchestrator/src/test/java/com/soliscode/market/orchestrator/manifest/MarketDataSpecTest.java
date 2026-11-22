/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.manifest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0266 — a market-data process's supervised role names its number.
class MarketDataSpecTest {

    @Test
    @DisplayName("a process role names its number and parses back")
    void aProcessRoleNamesItsNumberAndParsesBack() {
        assertThat(MarketDataSpec.processRole(7)).isEqualTo("market-data-7");
        assertThat(MarketDataSpec.processOf("market-data-7")).isEqualTo(7);
        assertThat(MarketDataSpec.processOf("market-data-primary")).isEqualTo(-1);
        assertThat(RoleSpec.ofProcess("market-data-7")).isEqualTo(RoleSpec.MARKET_DATA);
        assertThat(RoleSpec.ofProcess("market-data-primary")).isEqualTo(RoleSpec.MARKET_DATA_PRIMARY);
    }

    @Test
    @DisplayName("the ports have defaults")
    void thePortsHaveDefaults() {
        MarketDataSpec spec = new MarketDataSpec(3, 1);
        assertThat(spec.processBasePort()).isEqualTo(MarketDataSpec.DEFAULT_PROCESS_BASE_PORT);
        assertThat(spec.slotBasePort()).isEqualTo(MarketDataSpec.DEFAULT_SLOT_BASE_PORT);
        assertThat(spec.processes()).isEqualTo(4);
    }
}
