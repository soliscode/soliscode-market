package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static org.assertj.core.api.Assertions.assertThat;

/// Topology C port of {@code TradeBustSystemTest} (Feature 022, AC-BC-01 / AC-BC-02).
///
/// Admin commands are routed via the bean from the primary context rather
/// than {@code @Autowired} (not available in the topology-C harness).
@Tag("system")
class TopologyCTradeBustSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private FixTestClient client2;

    private static AdminCommandRouter adminCommandRouter() {
        return primaryContext().getBean(AdminCommandRouter.class);
    }

    @AfterEach
    void stopExtraClients() {
        // Cached client managed by the harness — don't call stop() here.
        client2 = null;
    }

    @Test
    void bustTrade_emitsBustCancelOnBothSides() {
        client2 = additionalOrderEntryClient("CCLIENT2");

        String buyId  = uniqueId();
        String sellId = uniqueId();

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build());
        orderEntryClient.awaitExecReport(buyId, TIMEOUT);

        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("10").price("100").build());

        Message buyFill  = orderEntryClient.awaitExecReportWithType(buyId,  'F', TIMEOUT);
        Message sellFill = client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);

        String tradeReportId = stringField(buyFill, 1003);
        assertThat(tradeReportId)
                .as("buy fill must carry a TradeReportID")
                .isNotEmpty();
        long fillId = Long.parseLong(tradeReportId);
        assertThat(stringField(sellFill, 1003))
                .as("sell fill TradeReportID must match buy fill")
                .isEqualTo(tradeReportId);

        adminCommandRouter().route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.BUST_TRADE.wireValue())
                        .withFillId(fillId)
                        .withCorrelationId(1L),
                "test-operator");

        Message buyBust  = orderEntryClient.awaitExecReportWithType(buyId,  'H', TIMEOUT);
        Message sellBust = client2.awaitExecReportWithType(sellId, 'H', TIMEOUT);

        assertThat(stringField(buyBust, 19))
                .as("buy bust ExecRefID must reference the original fill")
                .isEqualTo(tradeReportId);
        assertThat(stringField(sellBust, 19))
                .as("sell bust ExecRefID must reference the original fill")
                .isEqualTo(tradeReportId);

        assertThat(getCharField(buyBust, 39))
                .as("buy bust OrdStatus: leavesQty restored → New (0)")
                .isEqualTo('0');
        assertThat(getCharField(sellBust, 39))
                .as("sell bust OrdStatus: leavesQty restored → New (0)")
                .isEqualTo('0');
    }

    @Test
    void correctTrade_emitsBustCorrectOnBothSides() {
        client2 = additionalOrderEntryClient("CCLIENT2");

        String buyId  = uniqueId();
        String sellId = uniqueId();

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build());
        orderEntryClient.awaitExecReport(buyId, TIMEOUT);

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

        long correctedPriceFixed = 99 * 10_000L;
        adminCommandRouter().route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.CORRECT_TRADE.wireValue())
                        .withFillId(fillId)
                        .withCorrectedPrice(correctedPriceFixed)
                        .withCorrelationId(2L),
                "test-operator");

        Message buyCorrect  = orderEntryClient.awaitExecReportWithType(buyId,  'G', TIMEOUT);
        Message sellCorrect = client2.awaitExecReportWithType(sellId, 'G', TIMEOUT);

        assertThat(stringField(buyCorrect, 19))
                .as("buy correct ExecRefID must reference the original fill ID")
                .isEqualTo(tradeReportId);
        assertThat(stringField(sellCorrect, 19))
                .as("sell correct ExecRefID must reference the original fill ID")
                .isEqualTo(tradeReportId);

        assertThat(getDoubleField(buyCorrect, 31))
                .as("buy correct LastPx must equal corrected price")
                .isEqualTo(99.0);
        assertThat(getDoubleField(sellCorrect, 31))
                .as("sell correct LastPx must equal corrected price")
                .isEqualTo(99.0);
    }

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
