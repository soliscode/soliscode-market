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

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;
import static com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot;

/// System test: fill removes level from book, MarketDataSnapshotFullRefresh shows correct depth.
///
/// T-0131 wave-1 migration — order entry now Artio-native; T-0131
/// MD-client wave migrated the snapshot path onto `artioMarketDataClient`.
class MarketDataAfterFillSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /// ST-019: ARTIOCLIENT1 posts a sell 100@100. Subscribe to market data and
    /// confirm the ask level appears. ARTIOCLIENT2 buys 100@100 to fully fill
    /// the sell. Await a snapshot showing the ask level is gone.
    @Test
    void snapshotUpdatesAfterFillRemovesLevel() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String sellId = UUID.randomUUID().toString().substring(0, 8);
        String buyId = UUID.randomUUID().toString().substring(0, 8);

        // ARTIOCLIENT1 posts a resting sell
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("100").build(), sellId);
        artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);

        // Subscribe and confirm the ask appears
        artioMarketDataClient.subscribe("AAPL");
        FixView snapshot = artioMarketDataClient.awaitSnapshotWith("AAPL", 0, 1, TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasSymbol("AAPL")
                .hasAskLevels(1)
                .hasAskAtPrice(new BigDecimal("100"), new BigDecimal("100"));

        // ARTIOCLIENT2 sends an aggressive buy that fills the resting sell
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build(), buyId);

        // Both sides receive fill reports
        FixView buyFill = client2.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(buyFill).isFill();

        FixView sellFill = artioOrderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(sellFill).isFill();

        // Snapshot should now show empty ask side
        FixView updatedSnapshot = artioMarketDataClient.awaitSnapshotWith("AAPL", 0, 0, TIMEOUT);
        assertThatSnapshot(updatedSnapshot).hasSymbol("AAPL").hasAskLevels(0);
    }

    /// Sell 200@100, buyer takes 100. Snapshot should show 100 remaining at the ask.
    @Test
    @DisplayName("partial fill reduced quantity in snapshot")
    void partialFillReducedQuantityInSnapshot() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String sellId = UUID.randomUUID().toString().substring(0, 8);
        String buyId = UUID.randomUUID().toString().substring(0, 8);

        // ARTIOCLIENT1 posts a resting sell for 200
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("200").price("100").build(), sellId);
        artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);

        // Subscribe and confirm the ask appears with size 200
        artioMarketDataClient.subscribe("AAPL");
        artioMarketDataClient.awaitSnapshotWith("AAPL", 0, 1, TIMEOUT);

        // ARTIOCLIENT2 buys only 100 — partial fill
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build(), buyId);

        // ARTIOCLIENT2 gets a fill for the full buy quantity
        FixView buyFill = client2.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(buyFill).isFill()
                .hasCumQty(new BigDecimal("100"));

        // ARTIOCLIENT1 gets a partial fill — 100 remaining
        FixView sellPartial = artioOrderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(sellPartial).isPartialFill()
                .hasLeavesQty(new BigDecimal("100"))
                .hasCumQty(new BigDecimal("100"));

        // Snapshot should now show ask at 100 with size 100
        FixView snapshot = artioMarketDataClient.awaitSnapshotWith("AAPL", 0, 1, TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasSymbol("AAPL")
                .hasAskLevels(1)
                .hasAskAtPrice(new BigDecimal("100"), new BigDecimal("100"));
    }
}
