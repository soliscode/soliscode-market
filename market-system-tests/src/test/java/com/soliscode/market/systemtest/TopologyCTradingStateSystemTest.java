/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.TradingState;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// System tests for per-instrument trading state transitions
/// (Feature 016, Phase 2.1 of the system test coverage plan).
///
/// Drives the session-layer pre-trade enforcement
/// (`PreTradeValidator` step 3) by mutating
/// `SessionTradingStateCache` directly. The cache is the per-instrument
/// trading-state view that the session layer reads on every inbound order.
/// It is the same path the production `TradingScheduler` writes to via
/// `PhaseChange` events. This isolates the session-layer guard end-to-end
/// over the FIX wire while the matching-layer pre-order state guard is exercised
/// in [com.soliscode.market.matching.InstrumentProcessorStateTransitionTest]
/// at the unit level.
///
/// T-0131 — transport migrated to Artio.
class TopologyCTradingStateSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    /// DOW is this test's owned symbol (T-0015 instrument allocation); id 24
    /// per `application-topology-c-primary.yml`.
    private static final int INSTRUMENT_DOW = 24;
    private static final int INSTRUMENT_MSFT = 2;

    private SessionTradingStateCache sessionTradingStateCache() {
        return primaryContext().getBean(SessionTradingStateCache.class);
    }

    @BeforeEach
    void ensureContinuous() {
        sessionTradingStateCache().setState(INSTRUMENT_DOW, TradingState.CONTINUOUS);
        sessionTradingStateCache().setState(INSTRUMENT_MSFT, TradingState.CONTINUOUS);
    }

    @AfterEach
    void restoreContinuous() {
        sessionTradingStateCache().setState(INSTRUMENT_DOW, TradingState.CONTINUOUS);
        sessionTradingStateCache().setState(INSTRUMENT_MSFT, TradingState.CONTINUOUS);
    }

    @Test
    @DisplayName("continuous to halted rejects new orders allows cancels")
    void continuousToHaltedRejectsNewOrdersAllowsCancels() {
        /// Submit a resting buy in CONTINUOUS.
        String restingId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(restingId).symbol("DOW").side('1').orderType('2')
                .quantity("100").price("90").build());
        FixView restAck = artioOrderEntryClient.awaitExecReport(restingId, TIMEOUT);
        assertThat(execType(restAck))
                .as("ExecType (tag 150) before HALT")
                .isEqualTo('0');

        // Halt AAPL via the session-layer state cache.
        sessionTradingStateCache().setState(INSTRUMENT_DOW, TradingState.HALTED);

        /// A new order is rejected at PreTradeValidator step 3.
        String rejectedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(rejectedId).symbol("DOW").side('1').orderType('2')
                .quantity("50").price("89").build());
        FixView rejected = artioOrderEntryClient.awaitExecReport(rejectedId, TIMEOUT);
        assertThat(execType(rejected))
                .as("ExecType (tag 150) for NEW order while HALTED")
                .isEqualTo('8');
        assertThat(stringField(rejected, FixTags.TEXT))
                .as("Tag 58 (Text) for HALTED rejection")
                .contains("not available");

        /// Cancel of the resting order is still permitted (PreTradeValidator skips
        /// step 3 for cancels per Rule PH-1).
        String cancelId = uniqueId();
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .clOrdId(cancelId).origClOrdId(restingId).symbol("DOW")
                .side('1').build());
        FixView cancelResponse = artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT);
        assertThat(execType(cancelResponse))
                .as("ExecType (tag 150) for cancel during HALTED")
                .isEqualTo('4');
    }

    @Test
    @DisplayName("halted to continuous resumes order entry")
    void haltedToContinuousResumesOrderEntry() {
        sessionTradingStateCache().setState(INSTRUMENT_DOW, TradingState.HALTED);

        /// While halted: rejected.
        String haltedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(haltedId).symbol("DOW").side('1').orderType('2')
                .quantity("10").price("85").build());
        FixView rejected = artioOrderEntryClient.awaitExecReport(haltedId, TIMEOUT);
        assertThat(execType(rejected))
                .as("ExecType (tag 150) while HALTED")
                .isEqualTo('8');

        // Resume to CONTINUOUS.
        sessionTradingStateCache().setState(INSTRUMENT_DOW, TradingState.CONTINUOUS);

        // Now accepted.
        String acceptedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(acceptedId).symbol("DOW").side('1').orderType('2')
                .quantity("20").price("88").build());
        FixView ack = artioOrderEntryClient.awaitExecReport(acceptedId, TIMEOUT);
        assertThat(execType(ack))
                .as("ExecType (tag 150) after resume")
                .isEqualTo('0');
    }

    @Test
    @DisplayName("single instrument halted does not affect other")
    void singleInstrumentHaltedDoesNotAffectOther() {
        // Halt MSFT only — DOW must continue accepting orders. The session-layer
        // state cache is per-instrument, so this isolation is genuine end-to-end.
        sessionTradingStateCache().setState(INSTRUMENT_MSFT, TradingState.HALTED);

        String dowId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(dowId).symbol("DOW").side('1').orderType('2')
                .quantity("15").price("92").build());
        FixView dowAck = artioOrderEntryClient.awaitExecReport(dowId, TIMEOUT);
        assertThat(execType(dowAck))
                .as("ExecType (tag 150) on DOW while only MSFT halted")
                .isEqualTo('0');

        String msftId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(msftId).symbol("MSFT").side('1').orderType('2')
                .quantity("15").price("92").build());
        FixView msftReject = artioOrderEntryClient.awaitExecReport(msftId, TIMEOUT);
        assertThat(execType(msftReject))
                .as("ExecType (tag 150) on MSFT while halted")
                .isEqualTo('8');
    }

    @Test
    @DisplayName("suspended state rejects new orders")
    void suspendedStateRejectsNewOrders() {
        sessionTradingStateCache().setState(INSTRUMENT_DOW, TradingState.SUSPENDED);

        String rejectedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(rejectedId).symbol("DOW").side('1').orderType('2')
                .quantity("10").price("87").build());
        FixView rejected = artioOrderEntryClient.awaitExecReport(rejectedId, TIMEOUT);
        assertThat(execType(rejected))
                .as("ExecType (tag 150) while SUSPENDED")
                .isEqualTo('8');
        assertThat(stringField(rejected, FixTags.TEXT))
                .as("Tag 58 (Text) for SUSPENDED rejection")
                .contains("not available");
    }

    @Test
    @DisplayName("closed state rejects all order entry")
    void closedStateRejectsAllOrderEntry() {
        sessionTradingStateCache().setState(INSTRUMENT_DOW, TradingState.CLOSED);

        String rejectedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(rejectedId).symbol("DOW").side('1').orderType('2')
                .quantity("10").price("87").build());
        FixView rejected = artioOrderEntryClient.awaitExecReport(rejectedId, TIMEOUT);
        assertThat(execType(rejected))
                .as("ExecType (tag 150) while CLOSED")
                .isEqualTo('8');
    }

    /// -------------------------------------------------------------------------
    /// Helpers
    /// -------------------------------------------------------------------------

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static char execType(final FixView view) {
        if (!view.isSetField(FixTags.EXEC_TYPE)) {
            throw new AssertionError("ExecType (tag 150) not set on " + view);
        }
        return view.getString(FixTags.EXEC_TYPE).charAt(0);
    }

    private static String stringField(final FixView view, final int tag) {
        return view.isSetField(tag) ? view.getString(tag) : "";
    }
}
