package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.TradingState;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.OrderCancelRequestBuilder;

import quickfix.Message;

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
class TradingStateSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final int INSTRUMENT_AAPL = 1;
    private static final int INSTRUMENT_MSFT = 2;

    @Autowired
    private SessionTradingStateCache sessionTradingStateCache;

    @BeforeEach
    void ensureContinuous() {
        sessionTradingStateCache.setState(INSTRUMENT_AAPL, TradingState.CONTINUOUS);
        sessionTradingStateCache.setState(INSTRUMENT_MSFT, TradingState.CONTINUOUS);
    }

    @AfterEach
    void restoreContinuous() {
        sessionTradingStateCache.setState(INSTRUMENT_AAPL, TradingState.CONTINUOUS);
        sessionTradingStateCache.setState(INSTRUMENT_MSFT, TradingState.CONTINUOUS);
    }

    @Test
    void continuousToHalted_rejectsNewOrders_allowsCancels() {
        /// Submit a resting buy in CONTINUOUS.
        String restingId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(restingId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("90").build());
        Message restAck = orderEntryClient.awaitExecReport(restingId, TIMEOUT);
        assertThat(getCharField(restAck, 150))
                .as("ExecType (tag 150) before HALT")
                .isEqualTo('0');

        // Halt AAPL via the session-layer state cache.
        sessionTradingStateCache.setState(INSTRUMENT_AAPL, TradingState.HALTED);

        /// A new order is rejected at PreTradeValidator step 3.
        String rejectedId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(rejectedId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("89").build());
        Message rejected = orderEntryClient.awaitExecReport(rejectedId, TIMEOUT);
        assertThat(getCharField(rejected, 150))
                .as("ExecType (tag 150) for NEW order while HALTED")
                .isEqualTo('8');
        assertThat(stringField(rejected, 58))
                .as("Tag 58 (Text) for HALTED rejection")
                .contains("not available");

        /// Cancel of the resting order is still permitted (PreTradeValidator skips
        /// step 3 for cancels per Rule PH-1).
        String cancelId = uniqueId();
        orderEntryClient.send(OrderCancelRequestBuilder.create()
                .clOrdId(cancelId).origClOrdId(restingId).symbol("AAPL")
                .side('1').build());
        Message cancelResponse = orderEntryClient.awaitExecReport(cancelId, TIMEOUT);
        assertThat(getCharField(cancelResponse, 150))
                .as("ExecType (tag 150) for cancel during HALTED")
                .isEqualTo('4');
    }

    @Test
    void haltedToContinuous_resumesOrderEntry() {
        sessionTradingStateCache.setState(INSTRUMENT_AAPL, TradingState.HALTED);

        /// While halted: rejected.
        String haltedId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(haltedId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("85").build());
        Message rejected = orderEntryClient.awaitExecReport(haltedId, TIMEOUT);
        assertThat(getCharField(rejected, 150))
                .as("ExecType (tag 150) while HALTED")
                .isEqualTo('8');

        // Resume to CONTINUOUS.
        sessionTradingStateCache.setState(INSTRUMENT_AAPL, TradingState.CONTINUOUS);

        // Now accepted.
        String acceptedId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(acceptedId).symbol("AAPL").side('1').orderType('2')
                .quantity("20").price("88").build());
        Message ack = orderEntryClient.awaitExecReport(acceptedId, TIMEOUT);
        assertThat(getCharField(ack, 150))
                .as("ExecType (tag 150) after resume")
                .isEqualTo('0');
    }

    @Test
    void singleInstrumentHalted_doesNotAffectOther() {
        // Halt MSFT only — AAPL must continue accepting orders. The session-layer
        // state cache is per-instrument, so this isolation is genuine end-to-end.
        sessionTradingStateCache.setState(INSTRUMENT_MSFT, TradingState.HALTED);

        String aaplId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(aaplId).symbol("AAPL").side('1').orderType('2')
                .quantity("15").price("92").build());
        Message aaplAck = orderEntryClient.awaitExecReport(aaplId, TIMEOUT);
        assertThat(getCharField(aaplAck, 150))
                .as("ExecType (tag 150) on AAPL while only MSFT halted")
                .isEqualTo('0');

        String msftId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(msftId).symbol("MSFT").side('1').orderType('2')
                .quantity("15").price("92").build());
        Message msftReject = orderEntryClient.awaitExecReport(msftId, TIMEOUT);
        assertThat(getCharField(msftReject, 150))
                .as("ExecType (tag 150) on MSFT while halted")
                .isEqualTo('8');
    }

    @Test
    void suspendedState_rejectsNewOrders() {
        sessionTradingStateCache.setState(INSTRUMENT_AAPL, TradingState.SUSPENDED);

        String rejectedId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(rejectedId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("87").build());
        Message rejected = orderEntryClient.awaitExecReport(rejectedId, TIMEOUT);
        assertThat(getCharField(rejected, 150))
                .as("ExecType (tag 150) while SUSPENDED")
                .isEqualTo('8');
        assertThat(stringField(rejected, 58))
                .as("Tag 58 (Text) for SUSPENDED rejection")
                .contains("not available");
    }

    @Test
    void closedState_rejectsAllOrderEntry() {
        sessionTradingStateCache.setState(INSTRUMENT_AAPL, TradingState.CLOSED);

        String rejectedId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(rejectedId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("87").build());
        Message rejected = orderEntryClient.awaitExecReport(rejectedId, TIMEOUT);
        assertThat(getCharField(rejected, 150))
                .as("ExecType (tag 150) while CLOSED")
                .isEqualTo('8');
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
