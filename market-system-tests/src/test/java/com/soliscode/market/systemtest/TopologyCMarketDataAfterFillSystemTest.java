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

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;
import static com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot;

/// Topology C port of `MarketDataAfterFillSystemTest`.
///
/// Verifies that fill events propagate through the Aeron IPC relay and
/// update the relay's `DepthCache` correctly. Uses the incremental pattern:
///
/// 1. `subscribeIncremental()` + `awaitSnapshot()` to drain the initial
///    (possibly stale) cache baseline.
/// 2. Place order → `awaitIncremental()` to synchronize on DELTA processing —
///    this is the timing-safe confirmation that the relay cache has been
///    updated before asserting snapshot content.
/// 3. After the fill, `awaitIncremental()` again to sync on the fill-driven
///    DELTA, then re-subscribe for a fresh 35=W.
///
/// **Instrument-per-test isolation**: each test method uses a distinct symbol
/// (GOOG / NVDA) so relay cache state from one test cannot pollute the other.
/// `TestResetService.RESET` clears the matching engine's book but emits no
/// relay frames, so stale relay cache entries from a failed test persist until
/// they are overwritten by a DELTA at the same price — using separate
/// instruments avoids this entirely.
///
/// T-0131 — transport migrated to Artio.
@Tag("system")
class TopologyCMarketDataAfterFillSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /// ST-019 (TopologyC): CCLIENT1 posts a sell 100@100 on GOOG. After the
    /// relay cache is confirmed updated via 35=X, CCLIENT2 buys 100@100 to
    /// fully fill the sell. The snapshot after re-subscribe must show an empty
    /// ask side.
    @Test
    void snapshotUpdatesAfterFillRemovesLevel() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        // Subscribe first — drain the initial (empty) relay cache baseline.
        // T-0131: do NOT clearCaptured here — the Artio MD client's
        // `clearCaptured()` also drops every active subscription, which
        // would unhook the incremental stream we just opened.
        artioMarketDataClient.subscribeIncremental("GOOG");
        artioMarketDataClient.awaitSnapshot("GOOG", TIMEOUT);

        // Place the resting sell; await 35=X ADD to confirm relay cache updated.
        String sellId = uid();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("GOOG").side('2').orderType('2')
                .quantity("100").price("100").build());
        artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);
        artioMarketDataClient.awaitIncremental("GOOG", TIMEOUT); // ADD ask@100=100 in relay cache

        // CCLIENT2 fully fills the resting sell.
        String buyId = uid();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("GOOG").side('1').orderType('2')
                .quantity("100").price("100").build());
        assertThat(artioOrderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT)).isFill();
        assertThat(client2.awaitExecReportWithType(buyId, 'F', TIMEOUT)).isFill();

        // Await the fill-driven 35=X DELETE to confirm relay cache is updated.
        artioMarketDataClient.awaitIncremental("GOOG", TIMEOUT);

        // Re-subscribe — relay cache snapshot must show empty ask side.
        // T-0131: clearCaptured() also unsubscribes, which is exactly what
        // we want here before the fresh subscribe.
        artioMarketDataClient.clearCaptured();
        artioMarketDataClient.subscribeIncremental("GOOG");
        FixView updated = artioMarketDataClient.awaitSnapshot("GOOG", TIMEOUT);
        assertThatSnapshot(updated).hasSymbol("GOOG").hasAskLevels(0);
    }

    /// Sell 200@100 on NVDA, CCLIENT2 buys 100. After the partial-fill DELTA is
    /// confirmed in the relay cache via 35=X, re-subscribe — the snapshot must
    /// show ask 100@100 (100 units remaining at that price level).
    @Test
    @DisplayName("partial fill reduced quantity in snapshot")
    void partialFillReducedQuantityInSnapshot() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        // Subscribe first — drain the initial (empty) relay cache baseline.
        // T-0131: skip the post-baseline clearCaptured (it would unsubscribe).
        artioMarketDataClient.subscribeIncremental("NVDA");
        artioMarketDataClient.awaitSnapshot("NVDA", TIMEOUT);

        // Place sell 200; await 35=X ADD to confirm relay cache updated.
        String sellId = uid();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("NVDA").side('2').orderType('2')
                .quantity("200").price("100").build());
        artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);
        artioMarketDataClient.awaitIncremental("NVDA", TIMEOUT); // ADD ask@100=200 in relay cache

        // CCLIENT2 buys 100 — partial fill (100 remains on the sell).
        String buyId = uid();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("NVDA").side('1').orderType('2')
                .quantity("100").price("100").build());
        assertThat(client2.awaitExecReportWithType(buyId, 'F', TIMEOUT)).isFill();
        assertThat(artioOrderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT))
                .isPartialFill()
                .hasLeavesQty(new BigDecimal("100"));

        // Await the partial-fill 35=X MODIFY to confirm relay cache is updated.
        artioMarketDataClient.awaitIncremental("NVDA", TIMEOUT);

        // Re-subscribe — relay cache snapshot must show ask 100@100.
        artioMarketDataClient.clearCaptured();
        artioMarketDataClient.subscribeIncremental("NVDA");
        FixView snapshot = artioMarketDataClient.awaitSnapshot("NVDA", TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasSymbol("NVDA")
                .hasAskLevels(1)
                .hasAskAtPrice(new BigDecimal("100"), new BigDecimal("100"));
    }

    private static String uid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
