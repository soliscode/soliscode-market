package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static org.assertj.core.api.Assertions.assertThat;

/// System tests for trade bust and trade correction (Feature 022, AC-BC-01 / AC-BC-02).
///
/// Uses the standard `topology-a` profile. Two clients cross to generate a fill;
/// the test reads the TradeReportID (tag 1003) from the fill execution report,
/// then routes a BUST_TRADE or CORRECT_TRADE admin command via `AdminCommandRouter`.
/// Both sides must receive the appropriate ExecType ('H' for bust, 'G' for correct)
/// with ExecRefID (tag 19) equal to the original fill ID.
class TradeBustSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @Autowired
    private AdminCommandRouter adminCommandRouter;

    private FixTestClient client2;

    @AfterEach
    void stopExtraClients() {
        if (client2 != null) {
            client2.stop();
            client2 = null;
        }
    }

    /// AC-BC-01: busting a fully-filled trade produces BustCancel (ExecType='H') on both sides.
    ///
    /// Both orders were fully filled (leavesQty=0), so after bust the session-layer
    /// position is reversed: cumQty drops back to 0 and leavesQty is restored to the
    /// original order quantity.
    @Test
    void bustTrade_emitsBustCancelOnBothSides() {
        client2 = additionalOrderEntryClient("CLIENT2");

        String buyId  = uniqueId();
        String sellId = uniqueId();

        // CLIENT1 rests buy 10@100
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build());
        orderEntryClient.awaitExecReport(buyId, TIMEOUT); // ack (ExecType='0')

        // CLIENT2 crosses with sell 10@100 — fills both sides
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("10").price("100").build());

        Message buyFill  = orderEntryClient.awaitExecReportWithType(buyId,  'F', TIMEOUT);
        Message sellFill = client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);

        // TradeReportID (tag 1003) carries the fill ID set by ClobMatchingEngine
        String tradeReportId = stringField(buyFill, 1003);
        assertThat(tradeReportId)
                .as("buy fill must carry a TradeReportID")
                .isNotEmpty();
        long fillId = Long.parseLong(tradeReportId);
        assertThat(stringField(sellFill, 1003))
                .as("sell fill TradeReportID must match buy fill")
                .isEqualTo(tradeReportId);

        // Route BUST_TRADE command — fill ID uses fixed-point identity (raw counter)
        adminCommandRouter.route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.BUST_TRADE.wireValue())
                        .withFillId(fillId)
                        .withCorrelationId(1L),
                "test-operator");

        // Both sides receive ExecType='H' (TradeCancel / BustCancel)
        Message buyBust  = orderEntryClient.awaitExecReportWithType(buyId,  'H', TIMEOUT);
        Message sellBust = client2.awaitExecReportWithType(sellId, 'H', TIMEOUT);

        // ExecRefID (tag 19) = original fill ID
        assertThat(stringField(buyBust, 19))
                .as("buy bust ExecRefID must reference the original fill")
                .isEqualTo(tradeReportId);
        assertThat(stringField(sellBust, 19))
                .as("sell bust ExecRefID must reference the original fill")
                .isEqualTo(tradeReportId);

        // OrdStatus for a fully-filled order that was busted back to open
        assertThat(getCharField(buyBust, 39))
                .as("buy bust OrdStatus: leavesQty restored → New (0)")
                .isEqualTo('0');
        assertThat(getCharField(sellBust, 39))
                .as("sell bust OrdStatus: leavesQty restored → New (0)")
                .isEqualTo('0');
    }

    /// AC-BC-02: correcting a fill produces BustCorrect (ExecType='G') on both sides
    /// with the adjusted price reflected in the report.
    @Test
    void correctTrade_emitsBustCorrectOnBothSides() {
        client2 = additionalOrderEntryClient("CLIENT2");

        String buyId  = uniqueId();
        String sellId = uniqueId();

        // CLIENT1 rests buy 10@100
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build());
        orderEntryClient.awaitExecReport(buyId, TIMEOUT);

        // CLIENT2 crosses with sell 10@100
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("10").price("100").build());

        Message buyFill = orderEntryClient.awaitExecReportWithType(buyId,  'F', TIMEOUT);
        client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);

        String tradeReportId = stringField(buyFill, 1003);
        assertThat(tradeReportId)
                .as("buy fill must carry a TradeReportID")
                .isNotEmpty();
        long fillId = Long.parseLong(tradeReportId);

        // Correct fill price from 100 to 99 (fixed-point × 10,000 = 990,000)
        long correctedPriceFixed = 99 * 10_000L;
        adminCommandRouter.route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.CORRECT_TRADE.wireValue())
                        .withFillId(fillId)
                        .withCorrectedPrice(correctedPriceFixed)
                        .withCorrelationId(2L),
                "test-operator");

        // Both sides receive ExecType='G' (TradeCorrect / BustCorrect)
        Message buyCorrect  = orderEntryClient.awaitExecReportWithType(buyId,  'G', TIMEOUT);
        Message sellCorrect = client2.awaitExecReportWithType(sellId, 'G', TIMEOUT);

        // ExecRefID (tag 19) = original fill ID
        assertThat(stringField(buyCorrect, 19))
                .as("buy correct ExecRefID must reference the original fill ID")
                .isEqualTo(tradeReportId);
        assertThat(stringField(sellCorrect, 19))
                .as("sell correct ExecRefID must reference the original fill ID")
                .isEqualTo(tradeReportId);

        // Corrected LastPx = 99.0
        assertThat(getDoubleField(buyCorrect, 31))
                .as("buy correct LastPx must equal corrected price")
                .isEqualTo(99.0);
        assertThat(getDoubleField(sellCorrect, 31))
                .as("sell correct LastPx must equal corrected price")
                .isEqualTo(99.0);
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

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

    private static double getDoubleField(final Message msg, final int tag) {
        try {
            return msg.getDouble(tag);
        } catch (quickfix.FieldNotFound e) {
            throw new AssertionError("Field " + tag + " not found in " + msg, e);
        }
    }
}
