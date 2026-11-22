/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.admin;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AdminCommandType;

import static org.assertj.core.api.Assertions.assertThat;

/// Pins the wire contract for the T-0091 Phase C-2 market-state admin
/// commands: `MARKET_STATE_OPEN` and `MARKET_STATE_CLOSE`.
///
/// These are session-layer-direct admin commands the `TradingScheduler` (in
/// `admin-active` after Phase C-3) publishes via `AdminBroadcastChannel` to
/// open or close the venue-wide market gate. `session-active` consumers
/// (Phase C-5) apply them by calling `MarketStateManager.open()` / `.close()`.
///
/// Flag semantics:
///
///   - **sequenced=false** — not routed through the matching sequencer.
///     The market gate is a session-layer boolean (`MarketStateManager`); no
///     matching-engine state transitions are involved.
///   - **stateMutating=true** — changes durable session-layer state.
///   - **killSwitch=false** — not a participant kill action.
@Tag("unit")
class MarketStateAdminCommandTest {

    @Test
    @DisplayName("market state open has stable wire value and flags")
    void marketStateOpenHasStableWireValueAndFlags() {
        AdminCommandType t = AdminCommandType.MARKET_STATE_OPEN;

        assertThat(t.wireValue()).isEqualTo(15);
        assertThat(t.isSequenced()).isFalse();
        assertThat(t.isStateMutating()).isTrue();
        assertThat(t.isKillSwitch()).isFalse();
    }

    @Test
    @DisplayName("market state close has stable wire value and flags")
    void marketStateCloseHasStableWireValueAndFlags() {
        AdminCommandType t = AdminCommandType.MARKET_STATE_CLOSE;

        assertThat(t.wireValue()).isEqualTo(16);
        assertThat(t.isSequenced()).isFalse();
        assertThat(t.isStateMutating()).isTrue();
        assertThat(t.isKillSwitch()).isFalse();
    }

    @Test
    @DisplayName("market state open round trips through admin broadcast frame")
    void marketStateOpenRoundTripsThroughAdminBroadcastFrame() {
        byte[] scratch = new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];
        int len = AdminBroadcastFrame.encode(
            scratch,
            (byte) AdminCommandType.MARKET_STATE_OPEN.wireValue(),
            /*correlationId*/ 42L,
            /*wallClockNanos*/ 1_700_000_000_000_000_000L,
            "scheduler",
            List.of("VENUE_OPERATOR"),
            "scheduled open",
            // The frame requires ≥1 entry; for MARKET_STATE the payload is
            // the boolean target state. Phase C-3 / C-5 finalise the
            // convention; for now we carry one marker entry to exercise the
            // encode/decode path.
            List.of(new AdminBroadcastFrame.Entry(
                "market.state",
                AdminBroadcastFrame.TypeTag.BOOLEAN,
                AdminBroadcastFrame.encodeBoolean(true))));

        AdminBroadcastFrame.Decoded decoded = AdminBroadcastFrame.decode(scratch, 0, len);

        assertThat(decoded.commandType())
            .isEqualTo((byte) AdminCommandType.MARKET_STATE_OPEN.wireValue());
        assertThat(decoded.correlationId()).isEqualTo(42L);
        assertThat(decoded.principalName()).isEqualTo("scheduler");
        assertThat(decoded.reason()).isEqualTo("scheduled open");
        assertThat(decoded.entries()).hasSize(1);
        assertThat(decoded.entries().get(0).keyName()).isEqualTo("market.state");
        assertThat(decoded.entries().get(0).asBoolean()).isTrue();
    }

    @Test
    @DisplayName("market state close round trips through admin broadcast frame")
    void marketStateCloseRoundTripsThroughAdminBroadcastFrame() {
        byte[] scratch = new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];
        int len = AdminBroadcastFrame.encode(
            scratch,
            (byte) AdminCommandType.MARKET_STATE_CLOSE.wireValue(),
            /*correlationId*/ 43L,
            /*wallClockNanos*/ 1_700_000_000_000_000_000L,
            "scheduler",
            List.of("VENUE_OPERATOR"),
            "scheduled close",
            List.of(new AdminBroadcastFrame.Entry(
                "market.state",
                AdminBroadcastFrame.TypeTag.BOOLEAN,
                AdminBroadcastFrame.encodeBoolean(false))));

        AdminBroadcastFrame.Decoded decoded = AdminBroadcastFrame.decode(scratch, 0, len);

        assertThat(decoded.commandType())
            .isEqualTo((byte) AdminCommandType.MARKET_STATE_CLOSE.wireValue());
        assertThat(decoded.reason()).isEqualTo("scheduled close");
        assertThat(decoded.entries().get(0).asBoolean()).isFalse();
    }

    @Test
    @DisplayName("wire values 15 and 16 are distinct and unused elsewhere")
    void wireValues15And16AreDistinctAndUnusedElsewhere() {
        // Belt-and-suspenders: if a future contributor assigns 15 or 16 to
        // a different command, this test fails fast.
        for (final AdminCommandType t : AdminCommandType.values()) {
            if (t == AdminCommandType.MARKET_STATE_OPEN
                || t == AdminCommandType.MARKET_STATE_CLOSE) {
                continue;
            }
            assertThat(t.wireValue()).isNotIn(15, 16);
        }
    }
}
