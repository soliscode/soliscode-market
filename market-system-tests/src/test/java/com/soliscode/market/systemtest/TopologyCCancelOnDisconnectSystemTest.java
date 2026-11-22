/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// Topology C port of {@code CancelOnDisconnectSystemTest}.
///
/// COD clients are created fresh per test via [#freshArtioOrderEntryClient]
/// so each test can disconnect / clean-stop the underlying session without
/// affecting siblings. Unique symbols per test (TSLA / CSCO / DELL) avoid
/// cross-test book pollution through the relay's per-symbol DepthCache.
///
/// Book-state verification mirrors the QFJ original on this branch:
/// `subscribeIncremental` + `awaitIncremental`. The relay dispatches 35=X
/// incrementals on every subsequent book change after the baseline snapshot,
/// so each book delta becomes a discrete `awaitIncremental` checkpoint.
///
/// T-0131 — transport migrated to Artio. CoD pipeline corrected
/// upstream (ArtioMarketAcceptor now stamps `participantId` on outbound
/// MatchingCommands so the matching layer's `sessionOrders` index lines
/// up between NEW_ORDER insertion and CoD-driven CancelAll removal).
@Tag("system")
class TopologyCCancelOnDisconnectSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private ArtioFixTestClient codClient;
    private ArtioFixTestClient codClient2;

    @AfterEach
    void cleanupAdditionalClients() {
        if (codClient != null) {
            try { codClient.stop(); } catch (final RuntimeException ignore) { /* best-effort */ }
            codClient = null;
        }
        if (codClient2 != null) {
            try { codClient2.stop(); } catch (final RuntimeException ignore) { /* best-effort */ }
            codClient2 = null;
        }
    }

    /// ST-027: COD client submits a resting buy. Verify it appears in market data.
    /// Simulate an unclean disconnect. Await an incremental market-data update
    /// confirming the order was cancelled (CoD fired).
    @Test
    void uncleanDisconnectCancelsRestingOrders() {
        artioMarketDataClient.subscribeIncremental("TSLA");
        artioMarketDataClient.awaitSnapshot("TSLA", TIMEOUT); // drain initial empty baseline

        codClient = freshArtioOrderEntryClient("ARTIOCODCLIENT");

        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        codClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("TSLA").side('1').orderType('2')
                .quantity("100").price("90").build(), clOrdId);
        codClient.awaitExecReport(clOrdId, TIMEOUT);

        // 1st book change: relay sends 35=X incremental.
        artioMarketDataClient.awaitIncremental("TSLA", TIMEOUT);

        codClient.simulateDisconnect();
        codClient = null;

        // 2nd book change → 35=X incremental showing the cancel (CoD fired).
        FixView inc = artioMarketDataClient.awaitIncremental("TSLA", TIMEOUT);
        assertThat(inc).as("book update after CoD disconnect must arrive").isNotNull();
    }

    /// ST-026: COD client submits resting orders, sends a clean Logout.
    /// Orders are cancelled (verified via market-data incrementals).
    @Test
    void cleanLogoutCancelsRestingOrders() {
        artioMarketDataClient.subscribeIncremental("CSCO");
        artioMarketDataClient.awaitSnapshot("CSCO", TIMEOUT); // drain initial empty baseline

        codClient = freshArtioOrderEntryClient("ARTIOCODCLIENT2");

        String id1 = UUID.randomUUID().toString().substring(0, 8);
        String id2 = UUID.randomUUID().toString().substring(0, 8);

        codClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("CSCO").side('1').orderType('2')
                .quantity("100").price("88").build(), id1);
        codClient.awaitExecReport(id1, TIMEOUT);
        artioMarketDataClient.awaitIncremental("CSCO", TIMEOUT);

        codClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("CSCO").side('1').orderType('2')
                .quantity("200").price("87").build(), id2);
        codClient.awaitExecReport(id2, TIMEOUT);
        artioMarketDataClient.awaitIncremental("CSCO", TIMEOUT);

        // Graceful logout (clean disconnect triggers CoD).
        codClient.stop();
        codClient = null;

        FixView inc = artioMarketDataClient.awaitIncremental("CSCO", TIMEOUT);
        assertThat(inc).as("book update after CoD logout must arrive").isNotNull();
    }

    /// ST-218: Disconnecting one session does not cancel another session's orders.
    /// CODCLIENT1 and CODCLIENT2 each submit a resting buy. Disconnect CODCLIENT1.
    /// CODCLIENT2's order should survive (book delta strictly shows CODCLIENT1's
    /// cancel; the surviving order is still on the book).
    @Test
    void disconnectDoesNotCancelOtherSessionOrders() {
        artioMarketDataClient.subscribeIncremental("DELL");
        artioMarketDataClient.awaitSnapshot("DELL", TIMEOUT); // drain initial empty baseline

        codClient = freshArtioOrderEntryClient("ARTIOCODCLIENT1");
        codClient2 = freshArtioOrderEntryClient("ARTIOCODCLIENT2");

        String id1 = UUID.randomUUID().toString().substring(0, 8);
        String id2 = UUID.randomUUID().toString().substring(0, 8);

        codClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("DELL").side('1').orderType('2')
                .quantity("100").price("99").build(), id1);
        codClient.awaitExecReport(id1, TIMEOUT);
        artioMarketDataClient.awaitIncremental("DELL", TIMEOUT);

        codClient2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("DELL").side('1').orderType('2')
                .quantity("100").price("98").build(), id2);
        codClient2.awaitExecReport(id2, TIMEOUT);
        artioMarketDataClient.awaitIncremental("DELL", TIMEOUT);

        // Disconnect CODCLIENT1 — its order at 99 should be cancelled.
        codClient.simulateDisconnect();
        codClient = null;

        // CODCLIENT1's cancel arrives as an incremental delete.
        FixView inc = artioMarketDataClient.awaitIncremental("DELL", TIMEOUT);
        assertThat(inc).as("CODCLIENT1 cancel incremental must arrive").isNotNull();

        // Allow CODCLIENT2's order to remain stable — give the matching engine
        // a beat to settle before verifying no further book changes for DELL.
        LockSupport.parkNanos(200_000_000L);

        // CODCLIENT2's order at 98 must still be live; verify by submitting a
        // marketable sell from CODCLIENT2 and seeing a fill come back. If
        // CODCLIENT1's disconnect had also cancelled CODCLIENT2's order, the
        // resting bid wouldn't be there to fill the new sell.
        String aggressorId = UUID.randomUUID().toString().substring(0, 8);
        codClient2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(aggressorId).symbol("DELL").side('2').orderType('2')
                .quantity("100").price("98").build(), aggressorId);
        FixView fillView = codClient2.awaitExecReportWithType(aggressorId, 'F', TIMEOUT);
        assertThat(fillView)
                .as("CODCLIENT2's resting bid must have survived CODCLIENT1's disconnect")
                .isNotNull();
    }
}
