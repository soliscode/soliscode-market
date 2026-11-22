/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0259 — a market-data session's own conflation interval, from its session entry under a firm
/// or in the venue's session list.
@Tag("unit")
class MdSessionConflationTest {

    @Test
    @DisplayName("a sessions own interval is read from a firm or the session list")
    void aSessionsOwnIntervalIsReadFromAFirmOrTheSessionList() {
        FirmsProperties firms = new FirmsProperties(List.of(new FirmsProperties.Firm("F", 1, false, List.of(
                session("CONFLATED", 250L), session("EVERY", 0L), session("VENUES", null)))));
        SessionsProperties sessions = sessions(List.of(session("LISTED", 100L)));

        MdSessionConflation conflation = MdSessionConflation.from(firms, sessions);

        assertThat(conflation.nanosFor("CONFLATED")).isEqualTo(250_000_000L);
        assertThat(conflation.nanosFor("EVERY")).as("0: every update, even on a conflating venue").isZero();
        assertThat(conflation.nanosFor("VENUES")).as("none of its own").isEqualTo(-1L);
        assertThat(conflation.nanosFor("LISTED")).isEqualTo(100_000_000L);
        assertThat(conflation.nanosFor("UNKNOWN")).isEqualTo(-1L);
        assertThat(conflation.size()).isEqualTo(3);
    }

    @Test
    @DisplayName("a negative interval is refused naming the session")
    void aNegativeIntervalIsRefusedNamingTheSession() {
        FirmsProperties firms = new FirmsProperties(List.of(new FirmsProperties.Firm("F", 1, false,
                List.of(session("BAD", -5L)))));

        assertThatThrownBy(() -> MdSessionConflation.from(firms, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.firms[F].sessions[BAD].conflation-interval-millis");
    }

    private static SessionsProperties.SessionConfig session(final String compId, final Long millis) {
        return new SessionsProperties.SessionConfig(null, compId, 30, false, null, "MARKET_DATA", millis);
    }

    private static SessionsProperties sessions(final List<SessionsProperties.SessionConfig> list) {
        return new SessionsProperties(SessionsProperties.HeartbeatPolicy.values()[0],
                SessionsProperties.SeqNumResetPolicy.values()[0], SessionsProperties.DoubleLogonPolicy.values()[0],
                5, 5, 60, 300, "MARKET", list, null);
    }
}
