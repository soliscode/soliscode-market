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

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// System tests for drop copy (Feature 017).
///
/// Connects drop-copy clients to the dedicated DC FIX port and verifies that
/// fills on the order-entry port produce `TradeCaptureReport` (MsgType=AE)
/// messages delivered to the correct DC sessions based on firm affiliation.
///
/// T-0131 — fully migrated. OE side uses
/// `artioOrderEntryClient`/`additionalArtioOrderEntryClient`; the DC side
/// uses the new `additionalArtioDropCopyClient(...)` helper that spawns an
/// [ArtioFixTestClient] pinned to the DC engine's stream IDs (15/16).
///
/// Firm layout in topology-A YAML:
///
///   - Firm Alpha (id=1): CLIENT1/ARTIOCLIENT1, DCCLIENT1/ARTIODCCLIENT1,
///     DCCLIENT2/ARTIODCCLIENT2
///   - Firm Beta (id=2): CLIENT2/ARTIOCLIENT2, CLIENT3/ARTIOCLIENT3
///   - Firm Delta (id=4): DUPCLIENT, DCCLIENT3/ARTIODCCLIENT3
class DropCopySystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Duration LONG_TIMEOUT = Duration.ofSeconds(10);

    // -----------------------------------------------------------------
    // AC-DC-01 + AC-DC-14: TCR delivered to same-firm DC session
    // -----------------------------------------------------------------

    @Test
    @DisplayName("drop copy tcr delivered to same firm dc session")
    void dropCopyTcrDeliveredToSameFirmDcSession() {
        ArtioFixTestClient dcClient = additionalArtioDropCopyClient("ARTIODCCLIENT1");
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String sellId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("10").price("100").build(), sellId);
        artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);

        String buyId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build(), buyId);
        client2.awaitExecReport(buyId, TIMEOUT);
        client2.awaitExecReport(buyId, TIMEOUT);

        FixView tcr = dcClient.awaitMessage("AE", TIMEOUT);
        assertThat(tcr)
                .as("DC session for an involved firm must receive the TCR")
                .isNotNull();
        assertThat(tcr.msgType()).isEqualTo("AE");
    }

    // -----------------------------------------------------------------
    // AC-DC-02: paired TCR with NoSides=2
    // -----------------------------------------------------------------

    @Test
    @DisplayName("drop copy paired tcr for aggressor and passive")
    void dropCopyPairedTcrForAggressorAndPassive() {
        ArtioFixTestClient dcClient = additionalArtioDropCopyClient("ARTIODCCLIENT1");
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String sellId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("50").price("100").build(), sellId);
        artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);

        String buyId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("100").build(), buyId);
        client2.awaitExecReport(buyId, TIMEOUT);
        client2.awaitExecReport(buyId, TIMEOUT);

        FixView tcr = dcClient.awaitMessage("AE", TIMEOUT);
        assertThat(tcr).isNotNull();
        assertThat(tcr.getInt(552))
                .as("NoSides should be 2 (aggressor + passive)")
                .isEqualTo(2);
    }

    // -----------------------------------------------------------------
    // AC-DC-22: firm isolation — unrelated firm does NOT receive TCR
    // -----------------------------------------------------------------

    @Test
    @DisplayName("drop copy isolation never receives unrelated firms")
    void dropCopyIsolationNeverReceivesUnrelatedFirms() {
        ArtioFixTestClient dcClient = additionalArtioDropCopyClient("ARTIODCCLIENT3");
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String sellId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("10").price("100").build(), sellId);
        artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);

        String buyId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build(), buyId);
        client2.awaitExecReport(buyId, TIMEOUT);
        client2.awaitExecReport(buyId, TIMEOUT);

        FixView tcr = dcClient.awaitMessageOrNull("AE", Duration.ofSeconds(2));
        assertThat(tcr)
                .as("DC session for unrelated firm 4 must NOT receive TCR "
                        + "for a trade between firms 1 and 2")
                .isNull();
    }

    /// -----------------------------------------------------------------
    /// AC-DC-01: DC port live + session-type enforcement
    /// -----------------------------------------------------------------

    @Test
    @DisplayName("drop copy dc port live and consumer thread running")
    void dropCopyDcPortLiveAndConsumerThreadRunning() {
        ArtioFixTestClient dcClient = additionalArtioDropCopyClient("ARTIODCCLIENT1");

        String orderId = uniqueId();
        dcClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("100").build(), orderId);
        FixView reject = dcClient.awaitMessage("j", TIMEOUT);
        assertThat(reject).isNotNull();
    }

    /// -----------------------------------------------------------------
    /// AC-DC-03: order-entry messages rejected on DC session
    /// -----------------------------------------------------------------

    @Test
    @DisplayName("drop copy rejects order entry messages")
    void dropCopyRejectsOrderEntryMessages() {
        ArtioFixTestClient dcClient = additionalArtioDropCopyClient("ARTIODCCLIENT1");

        String orderId = uniqueId();
        dcClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build(), orderId);

        FixView reject = dcClient.awaitMessage("j", TIMEOUT);
        assertThat(reject).isNotNull();
        assertThat(reject.msgType()).isEqualTo("j");
    }

    // -----------------------------------------------------------------
    // AC-DC-06: reconnect and resend of missed TradeCaptureReports
    // -----------------------------------------------------------------

    @Test
    @DisplayName("drop copy reconnect resends recent reports")
    void dropCopyReconnectResendsRecentReports() throws Exception {
        ArtioFixTestClient dcClient = additionalArtioDropCopyClient("ARTIODCCLIENT1");
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        tradeBetweenClients(client2, "10");
        FixView firstTcr = dcClient.awaitMessage("AE", TIMEOUT);
        assertThat(firstTcr).isNotNull();

        dcClient.disconnect();
        LockSupport.parkNanos(500_000_000L);

        tradeBetweenClients(client2, "11");
        tradeBetweenClients(client2, "12");

        // Artio does not auto-reconnect; explicitly re-establish the session
        // so the venue replays the missed TCRs via standard FIX recovery.
        dcClient.start();
        dcClient.awaitLogon(LONG_TIMEOUT);

        long deadline = System.currentTimeMillis() + LONG_TIMEOUT.toMillis();
        int tcrCount = 0;
        int seenBefore = 1;
        while (System.currentTimeMillis() < deadline && tcrCount < 2) {
            LockSupport.parkNanos(100_000_000L);
            tcrCount = 0;
            for (final FixView m : dcClient.capturedMessages()) {
                if ("AE".equals(m.msgType())) {
                    tcrCount++;
                }
            }
        }
        assertThat(tcrCount)
                .as("After reconnect, DC must receive at least 2 replayed TCRs "
                        + "for the trades that happened while it was disconnected "
                        + "(seenBefore=" + seenBefore + ")")
                .isGreaterThanOrEqualTo(2);
    }

    private void tradeBetweenClients(final ArtioFixTestClient client2, final String priceStr) {
        String sellId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("10").price(priceStr).build(), sellId);
        artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);

        String buyId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price(priceStr).build(), buyId);
        client2.awaitExecReport(buyId, TIMEOUT);
        client2.awaitExecReport(buyId, TIMEOUT);
    }

    /// -------------------------------------------------------------------------
    /// Helpers
    /// -------------------------------------------------------------------------

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
