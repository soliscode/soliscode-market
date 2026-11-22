/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.IncrementalTopologyASystemTest;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0228 — the venue drops a market-data session itself (`MdArtioSessions.disconnectSession`),
/// as it can an order-entry session. The client is disconnected, its subscriptions go with the
/// session, and it can log on and subscribe again.
class MarketDataVenueDisconnectSystemTest extends IncrementalTopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final String CLIENT = "ARTIOMDT0228";

    @Test
    @DisplayName("the venue drops a subscribed client which logs on again and subscribes afresh")
    void theVenueDropsASubscribedClientWhichLogsOnAgainAndSubscribesAfresh() {
        ArtioMarketDataTestClient client = additionalArtioMarketDataClient(CLIENT);
        client.subscribe("AAPL");
        client.awaitSnapshot("AAPL", TIMEOUT);

        assertThat(dropMarketDataSessionFromVenue(CLIENT)).as("the venue had a session to drop").isTrue();

        assertThat(client.awaitDisconnected(TIMEOUT)).as("the client was disconnected").isTrue();
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        boolean stillHeld = true;
        while (stillHeld && System.nanoTime() < deadline) {
            stillHeld = dropMarketDataSessionFromVenue(CLIENT);
            if (stillHeld) {
                LockSupport.parkNanos(5_000_000L);
            }
        }
        assertThat(stillHeld).as("the venue no longer has the session").isFalse();
        client.stop();

        // The same CompID logs on again. Its earlier subscription went with the old session:
        // a book change brings it nothing until it subscribes.
        ArtioMarketDataTestClient again = additionalArtioMarketDataClient(CLIENT);
        String id = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id).symbol("AAPL").side('1').orderType('2')
                .quantity("40").price("94").build(), id);
        artioOrderEntryClient.awaitExecReport(id, TIMEOUT);
        again.assertNoSnapshotWithin("AAPL", Duration.ofMillis(500));

        again.subscribe("AAPL");
        assertThat(again.awaitSnapshot("AAPL", TIMEOUT)).isNotNull();
    }

    @Test
    @DisplayName("dropping a client that is not logged on reports that there was nothing to drop")
    void droppingAClientThatIsNotLoggedOnReportsThatThereWasNothingToDrop() {
        assertThat(dropMarketDataSessionFromVenue("ARTIOMDNOBODY")).isFalse();
    }
}
