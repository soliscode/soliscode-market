/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0266 — each market-data session's slot, from its reference-data entry.
class MarketDataSlotAssignmentsTest {

    @Test
    @DisplayName("a sessions slot is its market data slot and one without has none")
    void aSessionsSlotIsItsMarketDataSlotAndOneWithoutHasNone() {
        SessionsProperties sessions = new SessionsProperties(null, null, null, 0, 0, 0, 0, "VENUE",
                List.of(session("MD1", 2), session("MD2", null)));
        MarketDataSlotAssignments assignments = MarketDataSlotAssignments.from(null, sessions);
        assertThat(assignments.slotOf("MD1")).isEqualTo(2);
        assertThat(assignments.slotOf("MD2")).isEqualTo(-1);
        assertThat(assignments.all()).containsOnlyKeys("MD1");
    }

    @Test
    @DisplayName("a negative slot is refused")
    void aNegativeSlotIsRefused() {
        SessionsProperties sessions = new SessionsProperties(null, null, null, 0, 0, 0, 0, "VENUE",
                List.of(session("MD1", -1)));
        assertThatThrownBy(() -> MarketDataSlotAssignments.from(null, sessions))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("MD1");
    }

    @Test
    @DisplayName("a firms sessions are read with the infrastructure sessions")
    void aFirmsSessionsAreReadWithTheInfrastructureSessions() {
        FirmsProperties firms = new FirmsProperties(List.of(
                new FirmsProperties.Firm("A", 1, false, List.of(session("FA1", 0), session("FA2", null))),
                new FirmsProperties.Firm("B", 2, false, null)));
        SessionsProperties sessions = new SessionsProperties(null, null, null, 0, 0, 0, 0, "VENUE", null);

        MarketDataSlotAssignments assignments = MarketDataSlotAssignments.from(firms, sessions);

        assertThat(assignments.all()).containsExactlyEntriesOf(java.util.Map.of("FA1", 0));
        assertThat(MarketDataSlotAssignments.from(new FirmsProperties(null), null).all()).isEmpty();
    }

    @Test
    @DisplayName("a firms negative slot is refused naming the firm")
    void aFirmsNegativeSlotIsRefusedNamingTheFirm() {
        FirmsProperties firms = new FirmsProperties(List.of(
                new FirmsProperties.Firm("A", 1, false, List.of(session("FA1", -2)))));

        assertThatThrownBy(() -> MarketDataSlotAssignments.from(firms, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("market.firms[A].sessions[FA1].market-data-slot: -2 is negative");
    }

    private static SessionsProperties.SessionConfig session(final String compId, final Integer slot) {
        return new SessionsProperties.SessionConfig(null, compId, 30, false, null, "MARKET_DATA", null, slot);
    }
}
