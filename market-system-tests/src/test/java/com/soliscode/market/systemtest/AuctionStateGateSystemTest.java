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

import quickfix.Message;

import static org.assertj.core.api.Assertions.assertThat;

/// Phase D.1 system tests for auction and suspension state-gate behavior.
///
/// Verifies that admin-driven state transitions to auction and suspension
/// states produce the correct order-entry behavior at the FIX wire level:
///
///
///   - `OPENING_AUCTION` (collecting phase) — limit orders are accepted
///       and accumulate in the book (the book is NOT frozen during collecting;
///       `InstrumentStateStore.isBookFrozen()` returns false when
///       subPhase != UNCROSSING).
///   - `SUSPENDED` — all new orders are rejected (both at the session
///       layer via `PreTradeValidator` step 3 and at the matching layer
///       via `isBookFrozen()`).
///
///
/// The five full auction lifecycle tests (uncrossing, imbalance, post-close
/// wind-down, auction-only TIF) remain deferred until a `TradingScheduler`
/// lands that can drive the COLLECTING → UNCROSSING → CONTINUOUS progression.
/// See Phase D deferral note in `docs/implementation-gap-plan.md`.
class AuctionStateGateSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final int AAPL_INSTRUMENT_ID = 1;

    @Autowired
    private AdminCommandRouter adminCommandRouter;

    @AfterEach
    void resumeInstrument() {
        adminCommandRouter.route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.RESUME_INSTRUMENT.wireValue())
                        .withInstrumentId(AAPL_INSTRUMENT_ID)
                        .withCorrelationId(0L),
                "test-cleanup");
    }

    /// AC-MP-08 state-gate: transitioning to OPENING_AUCTION (collecting phase)
    /// allows limit orders to accumulate in the book. The book is not frozen
    /// during collecting — only during UNCROSSING.
    @Test
    void openingAuction_collectingPhase_acceptsLimitOrders() {
        /// Transition to OPENING_AUCTION.
        AdminResponse response = adminCommandRouter.route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.RESUME_INSTRUMENT_AUCTION.wireValue())
                        .withInstrumentId(AAPL_INSTRUMENT_ID)
                        .withCorrelationId(1L),
                "test-operator");
        assertThat(response.status())
                .as("auction transition response status")
                .isEqualTo(AdminResponseStatus.OK.wireValue());

        /// Limit order should be accepted during collecting phase.
        String buyId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build());
        Message ack = orderEntryClient.awaitExecReport(buyId, TIMEOUT);
        assertThat(getCharField(ack, 150))
                .as("ExecType during OPENING_AUCTION collecting phase")
                .isEqualTo('0');
    }

    /// AC-AD-06 end-to-end: SUSPEND_INSTRUMENT via the admin router transitions
    /// the instrument to SUSPENDED; subsequent orders are rejected by
    /// PreTradeValidator step 3 ("Instrument not available for trading: SUSPENDED").
    @Test
    void suspendInstrument_rejectsAllNewOrders() {
        /// Suspend the instrument.
        AdminResponse response = adminCommandRouter.route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.SUSPEND_INSTRUMENT.wireValue())
                        .withInstrumentId(AAPL_INSTRUMENT_ID)
                        .withCorrelationId(2L),
                "test-operator");
        assertThat(response.status())
                .as("suspend response status")
                .isEqualTo(AdminResponseStatus.OK.wireValue());

        /// New order should be rejected.
        String orderId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("90").build());
        Message rejected = orderEntryClient.awaitExecReport(orderId, TIMEOUT);
        assertThat(getCharField(rejected, 150))
                .as("ExecType while suspended")
                .isEqualTo('8');
        assertThat(stringField(rejected, 58))
                .as("rejection text should mention SUSPENDED state")
                .containsIgnoringCase("SUSPENDED");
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
