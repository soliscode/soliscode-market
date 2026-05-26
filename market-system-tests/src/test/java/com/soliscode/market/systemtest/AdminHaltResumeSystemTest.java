package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.OrderCancelRequestBuilder;

import quickfix.Message;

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
    void admin_haltInstrument_blocksFurtherOrders() {
        /// Place a resting buy before halt.
        String restingId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(restingId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("90").build());
        Message restAck = orderEntryClient.awaitExecReport(restingId, TIMEOUT);
        assertThat(getCharField(restAck, 150))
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
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(rejectedId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("89").build());
        Message rejected = orderEntryClient.awaitExecReport(rejectedId, TIMEOUT);
        assertThat(getCharField(rejected, 150))
                .as("ExecType while halted")
                .isEqualTo('8');
        assertThat(stringField(rejected, 58))
                .as("rejection text should mention trading state")
                .containsIgnoringCase("not available");

        /// Cancel of the resting order should still succeed.
        String cancelId = uniqueId();
        orderEntryClient.send(OrderCancelRequestBuilder.create()
                .clOrdId(cancelId).origClOrdId(restingId).symbol("AAPL")
                .side('1').build());
        Message cancelAck = orderEntryClient.awaitExecReport(cancelId, TIMEOUT);
        assertThat(getCharField(cancelAck, 150))
                .as("ExecType for cancel while halted")
                .isEqualTo('4');
    }

    /// AC-AD-04 end-to-end: RESUME_INSTRUMENT after a halt restores order entry.
    @Test
    void admin_resumeInstrument_restoresOrderEntry() {
        // Halt first.
        adminCommandRouter.route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.HALT_INSTRUMENT.wireValue())
                        .withInstrumentId(AAPL_INSTRUMENT_ID)
                        .withCorrelationId(2L),
                "test-operator");

        // Confirm halted.
        String haltedId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(haltedId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("85").build());
        Message haltedMsg = orderEntryClient.awaitExecReport(haltedId, TIMEOUT);
        assertThat(getCharField(haltedMsg, 150))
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
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(acceptedId).symbol("AAPL").side('1').orderType('2')
                .quantity("20").price("88").build());
        Message ack = orderEntryClient.awaitExecReport(acceptedId, TIMEOUT);
        assertThat(getCharField(ack, 150))
                .as("ExecType after resume")
                .isEqualTo('0');
    }

    /// -------------------------------------------------------------------------
    /// Helpers
    /// -------------------------------------------------------------------------

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static char getCharField(final Message msg, final int tag) {
        try {
            return msg.getChar(tag);
        } catch (quickfix.FieldNotFound e) {
            throw new AssertionError("Field " + tag + " not found in " + msg, e);
        }
    }

    private static String stringField(final Message msg, final int tag) {
        try {
            return msg.getString(tag);
        } catch (quickfix.FieldNotFound e) {
            return "";
        }
    }
}
