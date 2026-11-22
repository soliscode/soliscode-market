/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelReplaceRequestBuilder;

import uk.co.real_logic.artio.builder.Encoder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for cancel/replace (amend) effects on time priority.
///
/// Covers quantity-decrease preserving priority and quantity-increase
/// resetting priority. These are fundamental CLOB rules: reducing quantity
/// is a passive amendment that keeps the order's place in the queue, while
/// increasing quantity is treated as a new order for priority purposes.
///
/// T-0131 — transport migrated to Artio.
class TopologyCCancelReplaceFieldValidationSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /// Decreasing quantity on a cancel/replace preserves time priority.
    ///
    /// CLIENT1 buys 200@100 (rests first). CLIENT2 buys 100@100 (rests second).
    /// CLIENT1 amends quantity down to 150. CLIENT3 sells 100@100.
    /// CLIENT1 should fill first because quantity decrease preserves priority.
    @Test
    @DisplayName("cancel replace quantity down preserves priority")
    void cancelReplaceQuantityDownPreservesPriority() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        ArtioFixTestClient client3 = additionalArtioOrderEntryClient("ARTIOCCLIENT3");

        String buy1Id = UUID.randomUUID().toString().substring(0, 8);
        String buy2Id = UUID.randomUUID().toString().substring(0, 8);
        String replaceId = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT1: buy 200@100 (first in queue)
        Encoder buy1 = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buy1Id)
                .symbol("GS")
                .side('1')
                .orderType('2')
                .quantity("200")
                .price("100")
                .build();

        artioOrderEntryClient.send(buy1);
        assertThat(artioOrderEntryClient.awaitExecReport(buy1Id, TIMEOUT)).isNew();

        // CLIENT2: buy 100@100 (second in queue)
        Encoder buy2 = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buy2Id)
                .symbol("GS")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        client2.send(buy2);
        assertThat(client2.awaitExecReport(buy2Id, TIMEOUT)).isNew();

        // CLIENT1: amend quantity DOWN from 200 to 150 (preserves priority)
        Encoder replace = ArtioOrderCancelReplaceRequestBuilder.create()
                .origClOrdId(buy1Id)
                .clOrdId(replaceId)
                .symbol("GS")
                .side('1')
                .orderType('2')
                .quantity(new BigDecimal("150"))
                .price(new BigDecimal("100"))
                .build();

        artioOrderEntryClient.send(replace);
        FixView replaceReport = artioOrderEntryClient.awaitExecReportWithType(replaceId, '5', TIMEOUT);
        assertThat(replaceReport)
                .hasExecType('5')
                .hasClOrdId(replaceId)
                .hasLeavesQty(new BigDecimal("150"));

        // CLIENT3: sell 100@100 — should match CLIENT1 first (priority preserved)
        Encoder sell = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("GS")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        client3.send(sell);

        // CLIENT1 should receive the fill (earlier order, priority preserved after qty decrease)
        FixView buy1Fill = artioOrderEntryClient.awaitExecReportWithType(replaceId, 'F', TIMEOUT);
        assertThat(buy1Fill)
                .hasExecType('F')
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(new BigDecimal("50"))
                .hasFillQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"));

        // CLIENT3 (seller) should also receive a fill
        FixView sellFill = client3.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(sellFill)
                .hasExecType('F')
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO)
                .hasFillQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"));
    }

    /// Increasing quantity on a cancel/replace resets time priority.
    ///
    /// CLIENT1 buys 100@100 (rests first). CLIENT2 buys 100@100 (rests second).
    /// CLIENT1 amends quantity UP to 300. CLIENT3 sells 100@100.
    /// CLIENT2 should fill first because CLIENT1's quantity increase reset its priority
    /// to the back of the queue.
    @Test
    @DisplayName("cancel replace quantity up resets priority")
    void cancelReplaceQuantityUpResetsPriority() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        ArtioFixTestClient client3 = additionalArtioOrderEntryClient("ARTIOCCLIENT3");

        String buy1Id = UUID.randomUUID().toString().substring(0, 8);
        String buy2Id = UUID.randomUUID().toString().substring(0, 8);
        String replaceId = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT1: buy 100@100 (first in queue)
        Encoder buy1 = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buy1Id)
                .symbol("GS")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        artioOrderEntryClient.send(buy1);
        assertThat(artioOrderEntryClient.awaitExecReport(buy1Id, TIMEOUT)).isNew();

        // CLIENT2: buy 100@100 (second in queue)
        Encoder buy2 = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buy2Id)
                .symbol("GS")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        client2.send(buy2);
        assertThat(client2.awaitExecReport(buy2Id, TIMEOUT)).isNew();

        // CLIENT1: amend quantity UP from 100 to 300 (resets priority to back of queue)
        Encoder replace = ArtioOrderCancelReplaceRequestBuilder.create()
                .origClOrdId(buy1Id)
                .clOrdId(replaceId)
                .symbol("GS")
                .side('1')
                .orderType('2')
                .quantity(new BigDecimal("300"))
                .price(new BigDecimal("100"))
                .build();

        artioOrderEntryClient.send(replace);
        FixView replaceReport = artioOrderEntryClient.awaitExecReportWithType(replaceId, '5', TIMEOUT);
        assertThat(replaceReport)
                .hasExecType('5')
                .hasClOrdId(replaceId)
                .hasLeavesQty(new BigDecimal("300"));

        // CLIENT3: sell 100@100 — should match CLIENT2 first (CLIENT1 lost priority)
        Encoder sell = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("GS")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        client3.send(sell);

        // CLIENT2 should receive the fill (it now has priority over amended CLIENT1)
        FixView buy2Fill = client2.awaitExecReportWithType(buy2Id, 'F', TIMEOUT);
        assertThat(buy2Fill)
                .hasExecType('F')
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO)
                .hasFillQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"));

        // CLIENT3 (seller) should also receive a fill
        FixView sellFill = client3.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(sellFill)
                .hasExecType('F')
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO)
                .hasFillQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"));
    }
}
