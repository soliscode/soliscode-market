/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.TradingState;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for `AdminCommandProcessor`'s instrument state-transition path
/// (Feature 021 — Operator Admin API).
///
/// Drives the matching-layer admin entry point with each of the six
/// state-mutating `AdminCommandType` values
/// (HALT_INSTRUMENT, RESUME_INSTRUMENT, RESUME_INSTRUMENT_AUCTION,
/// SUSPEND_INSTRUMENT, UNSUSPEND_INSTRUMENT, TRIGGER_INTRADAY_AUCTION) and
/// asserts that `InstrumentStateStore.getState()` reflects the expected
/// target state. Also covers the broadcast (instrumentId = -1) path that fans
/// a single command across all per-shard state stores, and the out-of-range
/// instrumentId guard.
///
/// The existing `AdminCommandProcessorTest` only covers BUST_TRADE and
/// CORRECT_TRADE; this class fills the gap for AC-AD-01..AC-AD-08 and AC-AD-13.
@Tag("unit")
class AdminCommandProcessorHaltResumeTest {

    private InstrumentStateStore aapl;   // index 0
    private InstrumentStateStore msft;   // index 1
    private InstrumentStateStore goog;   // index 2
    private AdminCommandProcessor processor;

    @BeforeEach
    void setUp() {
        aapl = new InstrumentStateStore(0, TradingState.CONTINUOUS);
        msft = new InstrumentStateStore(1, TradingState.CONTINUOUS);
        goog = new InstrumentStateStore(2, TradingState.CONTINUOUS);

        InstrumentStateStore[] stores = { aapl, msft, goog };
        // No-arg processors[] is fine — only kill-switch fan-out uses it, not state mutation.
        processor = new AdminCommandProcessor(stores, new InstrumentProcessor[0]);
    }

    // ----- AC-AD-01: HALT_INSTRUMENT transitions a single instrument to HALTED -----

    @Test
    @DisplayName("should halt single instrument when halt instrument received")
    void shouldHaltSingleInstrumentWhenHaltInstrumentReceived() {
        processor.onCommand(1L, instrumentCommand(AdminCommandType.HALT_INSTRUMENT, 0));

        assertThat(aapl.getState()).isEqualTo(TradingState.HALTED);
        assertThat(msft.getState()).as("other instruments untouched").isEqualTo(TradingState.CONTINUOUS);
        assertThat(goog.getState()).isEqualTo(TradingState.CONTINUOUS);
    }

    // ----- AC-AD-02: RESUME_INSTRUMENT returns HALTED instrument to CONTINUOUS -----

    @Test
    @DisplayName("should resume halted instrument when resume instrument received")
    void shouldResumeHaltedInstrumentWhenResumeInstrumentReceived() {
        processor.onCommand(1L, instrumentCommand(AdminCommandType.HALT_INSTRUMENT, 0));
        assertThat(aapl.getState()).isEqualTo(TradingState.HALTED);

        processor.onCommand(2L, instrumentCommand(AdminCommandType.RESUME_INSTRUMENT, 0));

        assertThat(aapl.getState()).isEqualTo(TradingState.CONTINUOUS);
    }

    // ----- AC-AD-03: RESUME_INSTRUMENT_AUCTION takes HALTED → OPENING_AUCTION -----

    @Test
    @DisplayName("should resume via auction when resume instrument auction received")
    void shouldResumeViaAuctionWhenResumeInstrumentAuctionReceived() {
        processor.onCommand(1L, instrumentCommand(AdminCommandType.HALT_INSTRUMENT, 0));

        processor.onCommand(2L, instrumentCommand(AdminCommandType.RESUME_INSTRUMENT_AUCTION, 0));

        assertThat(aapl.getState()).isEqualTo(TradingState.OPENING_AUCTION);
    }

    // ----- AC-AD-04: SUSPEND_INSTRUMENT moves CONTINUOUS → SUSPENDED -----

    @Test
    @DisplayName("should suspend instrument when suspend instrument received")
    void shouldSuspendInstrumentWhenSuspendInstrumentReceived() {
        processor.onCommand(1L, instrumentCommand(AdminCommandType.SUSPEND_INSTRUMENT, 1));

        assertThat(msft.getState()).isEqualTo(TradingState.SUSPENDED);
    }

    // ----- AC-AD-05: UNSUSPEND_INSTRUMENT moves SUSPENDED → CONTINUOUS -----

    @Test
    @DisplayName("should unsuspend instrument when unsuspend instrument received")
    void shouldUnsuspendInstrumentWhenUnsuspendInstrumentReceived() {
        processor.onCommand(1L, instrumentCommand(AdminCommandType.SUSPEND_INSTRUMENT, 2));
        assertThat(goog.getState()).isEqualTo(TradingState.SUSPENDED);

        processor.onCommand(2L, instrumentCommand(AdminCommandType.UNSUSPEND_INSTRUMENT, 2));

        assertThat(goog.getState()).isEqualTo(TradingState.CONTINUOUS);
    }

    // ----- AC-AD-06: TRIGGER_INTRADAY_AUCTION moves CONTINUOUS → INTRADAY_AUCTION ----

    @Test
    @DisplayName("should trigger intraday auction when trigger intraday auction received")
    void shouldTriggerIntradayAuctionWhenTriggerIntradayAuctionReceived() {
        processor.onCommand(1L, instrumentCommand(AdminCommandType.TRIGGER_INTRADAY_AUCTION, 0));

        assertThat(aapl.getState()).isEqualTo(TradingState.INTRADAY_AUCTION);
        assertThat(aapl.getIntradayAuctionCount())
                .as("intraday auction counter must increment on entry")
                .isEqualTo(1);
    }

    // ----- AC-AD-07: instrumentId = -1 broadcasts to every state store -----

    @Test
    @DisplayName("should halt all instruments when broadcast instrument id minus one")
    void shouldHaltAllInstrumentsWhenBroadcastInstrumentIdMinusOne() {
        processor.onCommand(1L, instrumentCommand(AdminCommandType.HALT_INSTRUMENT, -1));

        assertThat(aapl.getState()).isEqualTo(TradingState.HALTED);
        assertThat(msft.getState()).isEqualTo(TradingState.HALTED);
        assertThat(goog.getState()).isEqualTo(TradingState.HALTED);
    }

    // ----- AC-AD-08: out-of-range instrumentId is a no-op (warning logged) -----

    @Test
    @DisplayName("should ignore command when instrument id out of range")
    void shouldIgnoreCommandWhenInstrumentIdOutOfRange() {
        processor.onCommand(1L, instrumentCommand(AdminCommandType.HALT_INSTRUMENT, 99));

        assertThat(aapl.getState()).isEqualTo(TradingState.CONTINUOUS);
        assertThat(msft.getState()).isEqualTo(TradingState.CONTINUOUS);
        assertThat(goog.getState()).isEqualTo(TradingState.CONTINUOUS);
    }

    // ----- AC-AD-13: state stores apply transitions independently per instrument -----

    @Test
    @DisplayName("should apply transitions independently per instrument")
    void shouldApplyTransitionsIndependentlyPerInstrument() {
        processor.onCommand(1L, instrumentCommand(AdminCommandType.HALT_INSTRUMENT, 0));
        processor.onCommand(2L, instrumentCommand(AdminCommandType.SUSPEND_INSTRUMENT, 1));
        processor.onCommand(3L, instrumentCommand(AdminCommandType.TRIGGER_INTRADAY_AUCTION, 2));

        assertThat(aapl.getState()).isEqualTo(TradingState.HALTED);
        assertThat(msft.getState()).isEqualTo(TradingState.SUSPENDED);
        assertThat(goog.getState()).isEqualTo(TradingState.INTRADAY_AUCTION);
    }

    /// -------------------------------------------------------------------------
    /// Helpers
    /// -------------------------------------------------------------------------

    private static AdminCommand instrumentCommand(final AdminCommandType type, final int instrumentId) {
        int wire = type.wireValue();
        return new AdminCommand() {
            @Override public int commandType()   { return wire; }
            @Override public int sessionId()     { return 0; }
            @Override public int instrumentId()  { return instrumentId; }
            @Override public int firmId()        { return 0; }
            @Override public int accountId()     { return 0; }
            @Override public long parameter()    { return 0L; }
            @Override public long correlationId(){ return 0L; }
        };
    }
}
