/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// Topology C port of {@code TradeBustSystemTest} (Feature 022, AC-BC-01 / AC-BC-02).
///
/// Admin commands are routed via the bean from the primary context rather
/// than {@code @Autowired} (not available in the topology-C harness).
///
/// T-0131 — transport migrated to Artio.
@Tag("system")
class TopologyCTradeBustSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private static AdminCommandRouter adminCommandRouter() {
        return primaryContext().getBean(AdminCommandRouter.class);
    }

    @Test
    @DisplayName("bust trade emits bust cancel on both sides")
    void bustTradeEmitsBustCancelOnBothSides() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String buyId  = uniqueId();
        String sellId = uniqueId();

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build());
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("10").price("100").build());

        FixView buyFill  = artioOrderEntryClient.awaitExecReportWithType(buyId,  'F', TIMEOUT);
        FixView sellFill = client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);

        String tradeReportId = stringField(buyFill, FixTags.TRADE_REPORT_ID);
        assertThat(tradeReportId)
                .as("buy fill must carry a TradeReportID")
                .isNotEmpty();
        long fillId = Long.parseLong(tradeReportId);
        assertThat(stringField(sellFill, FixTags.TRADE_REPORT_ID))
                .as("sell fill TradeReportID must match buy fill")
                .isEqualTo(tradeReportId);

        adminCommandRouter().route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.BUST_TRADE.wireValue())
                        .withFillId(fillId)
                        .withCorrelationId(1L),
                "test-operator");

        FixView buyBust  = artioOrderEntryClient.awaitExecReportWithType(buyId,  'H', TIMEOUT);
        FixView sellBust = client2.awaitExecReportWithType(sellId, 'H', TIMEOUT);

        assertThat(stringField(buyBust, FixTags.EXEC_REF_ID))
                .as("buy bust ExecRefID must reference the original fill")
                .isEqualTo(tradeReportId);
        assertThat(stringField(sellBust, FixTags.EXEC_REF_ID))
                .as("sell bust ExecRefID must reference the original fill")
                .isEqualTo(tradeReportId);

        assertThat(charField(buyBust, FixTags.ORD_STATUS))
                .as("buy bust OrdStatus: leavesQty restored → New (0)")
                .isEqualTo('0');
        assertThat(charField(sellBust, FixTags.ORD_STATUS))
                .as("sell bust OrdStatus: leavesQty restored → New (0)")
                .isEqualTo('0');
    }

    @Test
    @DisplayName("correct trade emits bust correct on both sides")
    void correctTradeEmitsBustCorrectOnBothSides() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String buyId  = uniqueId();
        String sellId = uniqueId();

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build());
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("10").price("100").build());

        FixView buyFill = artioOrderEntryClient.awaitExecReportWithType(buyId,  'F', TIMEOUT);
        client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);

        String tradeReportId = stringField(buyFill, FixTags.TRADE_REPORT_ID);
        assertThat(tradeReportId)
                .as("buy fill must carry a TradeReportID")
                .isNotEmpty();
        long fillId = Long.parseLong(tradeReportId);

        long correctedPriceFixed = 99L * PriceScale.UNIT;
        adminCommandRouter().route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.CORRECT_TRADE.wireValue())
                        .withFillId(fillId)
                        .withCorrectedPrice(correctedPriceFixed)
                        .withCorrelationId(2L),
                "test-operator");

        FixView buyCorrect  = artioOrderEntryClient.awaitExecReportWithType(buyId,  'G', TIMEOUT);
        FixView sellCorrect = client2.awaitExecReportWithType(sellId, 'G', TIMEOUT);

        assertThat(stringField(buyCorrect, FixTags.EXEC_REF_ID))
                .as("buy correct ExecRefID must reference the original fill ID")
                .isEqualTo(tradeReportId);
        assertThat(stringField(sellCorrect, FixTags.EXEC_REF_ID))
                .as("sell correct ExecRefID must reference the original fill ID")
                .isEqualTo(tradeReportId);

        assertThat(new BigDecimal(stringField(buyCorrect, FixTags.LAST_PX)))
                .as("buy correct LastPx must equal corrected price")
                .isEqualByComparingTo(new BigDecimal("99"));
        assertThat(new BigDecimal(stringField(sellCorrect, FixTags.LAST_PX)))
                .as("sell correct LastPx must equal corrected price")
                .isEqualByComparingTo(new BigDecimal("99"));
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static char charField(final FixView view, final int tag) {
        if (!view.isSetField(tag)) {
            throw new AssertionError("Field " + tag + " not set on " + view);
        }
        return view.getString(tag).charAt(0);
    }

    private static String stringField(final FixView view, final int tag) {
        return view.isSetField(tag) ? view.getString(tag) : "";
    }
}
