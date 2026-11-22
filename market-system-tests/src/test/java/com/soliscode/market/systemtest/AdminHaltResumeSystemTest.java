/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// Phase C.1 system tests for admin halt/resume instrument (Feature 021).
///
/// Drives the matching-layer state transition via `AdminCommandRouter`
/// which now routes through the live `sequencerAdminTransport` bridge
/// (no longer a no-op). The bridge calls
/// [com.soliscode.market.matching.AdminCommandProcessor.onCommand] and
/// mirrors the state to
/// [com.soliscode.market.session.SessionTradingStateCache] so
/// `PreTradeValidator` rejects orders when the instrument is halted.
///
/// These tests were deferred by Phase 7.1 because both
/// `sequencerAdminTransport` and `matchingAdminTransport` were
/// no-op stubs.
///
/// T-0131 wave-3 migration — Admin commands flow via the in-process
/// `AdminCommandRouter` (unchanged); order entry becomes Artio-native.
class AdminHaltResumeSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final int AAPL_INSTRUMENT_ID = 1;

    @Autowired
    private AdminCommandRouter adminCommandRouter;

    @AfterEach
    void resumeInstrument() {
        // Always resume after each test so subsequent tests start clean.
        adminCommandRouter.route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.RESUME_INSTRUMENT.wireValue())
                        .withInstrumentId(AAPL_INSTRUMENT_ID)
                        .withCorrelationId(0L),
                "test-cleanup");
    }

    /// AC-AD-03 end-to-end: HALT_INSTRUMENT via the admin router transitions
    /// the instrument to HALTED; subsequent NewOrderSingle is rejected by
    /// PreTradeValidator; cancels of resting orders are still permitted.
    @Test
    @DisplayName("admin halt instrument blocks further orders")
    void adminHaltInstrumentBlocksFurtherOrders() {
        /// Place a resting buy before halt.
        String restingId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(restingId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("90").build(), restingId);
        FixView restAck = artioOrderEntryClient.awaitExecReport(restingId, TIMEOUT);
        assertThat(restAck.getChar(FixTags.EXEC_TYPE))
                .as("ExecType before halt")
                .isEqualTo('0');

        /// HALT the instrument via the admin router.
        AdminResponse haltResponse = adminCommandRouter.route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.HALT_INSTRUMENT.wireValue())
                        .withInstrumentId(AAPL_INSTRUMENT_ID)
                        .withCorrelationId(1L),
                "test-operator");
        assertThat(haltResponse.status())
                .as("halt response status")
                .isEqualTo(AdminResponseStatus.OK.wireValue());

        /// New order should be rejected (instrument halted).
        String rejectedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(rejectedId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("89").build(), rejectedId);
        FixView rejected = artioOrderEntryClient.awaitExecReport(rejectedId, TIMEOUT);
        assertThat(rejected.getChar(FixTags.EXEC_TYPE))
                .as("ExecType while halted")
                .isEqualTo('8');
        assertThat(rejected.isSetField(FixTags.TEXT) ? rejected.getString(FixTags.TEXT) : "")
                .as("rejection text should mention trading state")
                .containsIgnoringCase("not available");

        /// Cancel of the resting order should still succeed.
        String cancelId = uniqueId();
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .clOrdId(cancelId).origClOrdId(restingId).symbol("AAPL")
                .side('1').build(), cancelId);
        FixView cancelAck = artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT);
        assertThat(cancelAck.getChar(FixTags.EXEC_TYPE))
                .as("ExecType for cancel while halted")
                .isEqualTo('4');
    }

    /// AC-AD-04 end-to-end: RESUME_INSTRUMENT after a halt restores order entry.
    @Test
    @DisplayName("admin resume instrument restores order entry")
    void adminResumeInstrumentRestoresOrderEntry() {
        // Halt first.
        adminCommandRouter.route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.HALT_INSTRUMENT.wireValue())
                        .withInstrumentId(AAPL_INSTRUMENT_ID)
                        .withCorrelationId(2L),
                "test-operator");

        // Confirm halted.
        String haltedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(haltedId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("85").build(), haltedId);
        FixView haltedMsg = artioOrderEntryClient.awaitExecReport(haltedId, TIMEOUT);
        assertThat(haltedMsg.getChar(FixTags.EXEC_TYPE))
                .as("ExecType while halted")
                .isEqualTo('8');

        // Resume.
        AdminResponse resumeResponse = adminCommandRouter.route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.RESUME_INSTRUMENT.wireValue())
                        .withInstrumentId(AAPL_INSTRUMENT_ID)
                        .withCorrelationId(3L),
                "test-operator");
        assertThat(resumeResponse.status())
                .as("resume response status")
                .isEqualTo(AdminResponseStatus.OK.wireValue());

        /// New order should now be accepted.
        String acceptedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(acceptedId).symbol("AAPL").side('1').orderType('2')
                .quantity("20").price("88").build(), acceptedId);
        FixView ack = artioOrderEntryClient.awaitExecReport(acceptedId, TIMEOUT);
        assertThat(ack.getChar(FixTags.EXEC_TYPE))
                .as("ExecType after resume")
                .isEqualTo('0');
    }

    /// -------------------------------------------------------------------------
    /// Helpers
    /// -------------------------------------------------------------------------

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
