/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.config.TestResetService;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0202 — every instrument has its own order book and trading state in the matching layer.
///
/// Before T-0202 the matching layer held one book and one trading state per **shard** (all
/// instruments at the default thread count), so an MSFT sell filled against an AAPL buy, and an
/// auction on one instrument stopped matching on every instrument.
class CrossInstrumentIsolationSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    /// Long enough for a fill to follow its acknowledgement: both come from the same command.
    private static final Duration NO_FILL_WINDOW = Duration.ofSeconds(1);
    private static final int MSFT = 2;

    @Autowired
    private TradingScheduler scheduler;

    @Autowired(required = false)
    private TestResetService testResetService;

    @AfterEach
    void restore() {
        if (testResetService != null) {
            testResetService.resetAll();
        }
        scheduler.transition(MSFT, TradingState.CONTINUOUS, AuctionSubPhase.NONE);
    }

    @Test
    @DisplayName("an msft sell does not fill against an aapl buy")
    void anMsftSellDoesNotFillAgainstAnAaplBuy() {
        ArtioFixTestClient seller = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String buyId = id();
        artioOrderEntryClient.send(limit(buyId, "AAPL", '1', "555"), buyId);
        assertThat(artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');

        String sellId = id();
        seller.send(limit(sellId, "MSFT", '2', "555"), sellId);
        assertThat(seller.awaitExecReport(sellId, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');

        assertThatThrownBy(() -> seller.awaitExecReport(sellId, NO_FILL_WINDOW))
                .as("the MSFT sell must rest, not fill against the AAPL buy")
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> artioOrderEntryClient.awaitExecReport(buyId, NO_FILL_WINDOW))
                .as("the AAPL buy must rest")
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    @DisplayName("an auction on msft leaves aapl matching")
    void anAuctionOnMsftLeavesAaplMatching() {
        ArtioFixTestClient seller = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        scheduler.transition(MSFT, TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING);

        // AAPL is still in continuous trading: crossing orders fill.
        String aaplBuy = id();
        artioOrderEntryClient.send(limit(aaplBuy, "AAPL", '1', "556"), aaplBuy);
        assertThat(artioOrderEntryClient.awaitExecReport(aaplBuy, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        String aaplSell = id();
        seller.send(limit(aaplSell, "AAPL", '2', "556"), aaplSell);
        assertThat(seller.awaitExecReportWithType(aaplSell, 'F', TIMEOUT)).isNotNull();

        // MSFT is collecting for its auction: crossing orders rest.
        String msftBuy = id();
        artioOrderEntryClient.send(limit(msftBuy, "MSFT", '1', "557"), msftBuy);
        assertThat(artioOrderEntryClient.awaitExecReport(msftBuy, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        String msftSell = id();
        seller.send(limit(msftSell, "MSFT", '2', "557"), msftSell);
        assertThat(seller.awaitExecReport(msftSell, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        assertThatThrownBy(() -> seller.awaitExecReport(msftSell, NO_FILL_WINDOW))
                .as("MSFT does not match while its auction is collecting")
                .isInstanceOf(RuntimeException.class);
    }

    private static uk.co.real_logic.artio.builder.Encoder limit(
            final String clOrdId, final String symbol, final char side, final String price) {
        return ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol(symbol).side(side).orderType('2')
                .quantity("10").price(price).build();
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
