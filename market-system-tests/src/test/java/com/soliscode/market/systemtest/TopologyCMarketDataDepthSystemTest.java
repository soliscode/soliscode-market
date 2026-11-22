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

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import static com.soliscode.market.test.assertion.FixViewMarketDataIncrementalAssert.ENTRY_TYPE_ASK;
import static com.soliscode.market.test.assertion.FixViewMarketDataIncrementalAssert.ENTRY_TYPE_BID;
import static com.soliscode.market.test.assertion.FixViewMarketDataIncrementalAssert.UPDATE_ACTION_DELETE;
import static com.soliscode.market.test.assertion.FixViewMarketDataIncrementalAssert.UPDATE_ACTION_NEW;
import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;
import static com.soliscode.market.test.assertion.MarketAssertions.assertThatIncremental;

/// T-0015: Market-data depth tests on Topology C
/// (primary + relay split over Aeron IPC).
///
/// Mirrors `TopologyBMarketDataDepthSystemTest` but uses the production
/// topology-C wiring (`incremental.enabled: true`) — the engine emits
/// `BookDelta` → `35=X` incremental refreshes for routine book changes,
/// rather than full `BookChanged` → `35=W` snapshots. Each test asserts
/// on incremental refresh content (ADD action, side, price, size) which
/// is semantically equivalent to the `35=W` depth-level assertions in
/// the topology-A/B tests.
///
/// T-0131 — transport migrated to Artio.
@Tag("system")
class TopologyCMarketDataDepthSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /// Subscribe, rest a buy 100@99 — incremental refresh shows ADD bid 99/100.
    @Test
    @DisplayName("buy order produces add bid incremental refresh")
    void buyOrderProducesAddBidIncrementalRefresh() throws Exception {
        artioMarketDataClient.subscribeIncremental("MSFT");
        artioMarketDataClient.awaitSnapshot("MSFT", TIMEOUT);  // initial empty baseline

        String id = uid();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id).symbol("MSFT").side('1')
                .orderType('2').quantity("100").price("99").build());
        assertThat(artioOrderEntryClient.awaitExecReport(id, TIMEOUT)).isNew().hasClOrdId(id);

        FixView inc = artioMarketDataClient.awaitIncremental("MSFT", TIMEOUT);
        assertThatIncremental(inc).hasAddBidAt(new BigDecimal("99"), new BigDecimal("100"));
    }

    /// Three buy orders at distinct prices — each produces its own ADD bid
    /// incremental refresh.
    @Test
    @DisplayName("multiple buy orders each produces add bid refresh")
    void multipleBuyOrdersEachProducesAddBidRefresh() throws Exception {
        artioMarketDataClient.subscribeIncremental("MSFT");
        artioMarketDataClient.awaitSnapshot("MSFT", TIMEOUT);

        String id1 = uid();
        String id2 = uid();
        String id3 = uid();

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("MSFT").side('1')
                .orderType('2').quantity("100").price("87").build());
        artioOrderEntryClient.awaitExecReport(id1, TIMEOUT);
        assertIncrementalAdd(ENTRY_TYPE_BID, new BigDecimal("87"), new BigDecimal("100"));

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("MSFT").side('1')
                .orderType('2').quantity("200").price("88").build());
        artioOrderEntryClient.awaitExecReport(id2, TIMEOUT);
        assertIncrementalAdd(ENTRY_TYPE_BID, new BigDecimal("88"), new BigDecimal("200"));

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id3).symbol("MSFT").side('1')
                .orderType('2').quantity("150").price("89").build());
        artioOrderEntryClient.awaitExecReport(id3, TIMEOUT);
        assertIncrementalAdd(ENTRY_TYPE_BID, new BigDecimal("89"), new BigDecimal("150"));
    }

    /// Rest then cancel — first an ADD then a DELETE incremental refresh.
    @Test
    @DisplayName("cancelled order produces delete incremental refresh")
    void cancelledOrderProducesDeleteIncrementalRefresh() throws Exception {
        artioMarketDataClient.subscribeIncremental("MSFT");
        artioMarketDataClient.awaitSnapshot("MSFT", TIMEOUT);

        String orderId = uid();
        String cancelId = uid();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("MSFT").side('1')
                .orderType('2').quantity("100").price("65").build());
        artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);
        assertIncrementalAdd(ENTRY_TYPE_BID, new BigDecimal("65"), new BigDecimal("100"));

        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .origClOrdId(orderId).clOrdId(cancelId).symbol("MSFT").side('1').build());
        artioOrderEntryClient.awaitExecReportWithType(cancelId, '4', TIMEOUT);

        FixView inc = artioMarketDataClient.awaitIncremental("MSFT", TIMEOUT);
        // DELETE action when level cleared. MDEntrySize on a DELETE delta is
        // typically reported as 0 by the matching engine — the test asserts
        // the action + side + price; size is informational.
        assertThatIncremental(inc)
                .hasEntry(UPDATE_ACTION_DELETE, ENTRY_TYPE_BID,
                        new BigDecimal("65"), BigDecimal.ZERO);
    }

    /// Resting bid and ask from two sessions — each produces an ADD on its
    /// respective side.
    @Test
    @DisplayName("bid and ask from two sessions each produces add refresh")
    void bidAndAskFromTwoSessionsEachProducesAddRefresh() throws Exception {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        artioMarketDataClient.subscribeIncremental("MSFT");
        artioMarketDataClient.awaitSnapshot("MSFT", TIMEOUT);

        String buyId = uid();
        String sellId = uid();

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("MSFT").side('1')
                .orderType('2').quantity("100").price("75").build());
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);
        assertIncrementalAdd(ENTRY_TYPE_BID, new BigDecimal("75"), new BigDecimal("100"));

        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("MSFT").side('2')
                .orderType('2').quantity("100").price("125").build());
        client2.awaitExecReport(sellId, TIMEOUT);
        assertIncrementalAdd(ENTRY_TYPE_ASK, new BigDecimal("125"), new BigDecimal("100"));
    }

    private void assertIncrementalAdd(final char expectedSide,
                                      final BigDecimal expectedPx,
                                      final BigDecimal expectedSize) throws Exception {
        FixView inc = artioMarketDataClient.awaitIncremental("MSFT", TIMEOUT);
        assertThatIncremental(inc)
                .hasEntry(UPDATE_ACTION_NEW, expectedSide, expectedPx, expectedSize);
    }

    private static String uid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
