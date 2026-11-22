/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// Topology C port of {@code DropCopySystemTest} (Feature 017).
///
/// Firm layout in topology-c-primary YAML:
///   - Firm Alpha (id=1): CCLIENT1, ARTIOCCLIENT1, DCCLIENT1/ARTIODCCLIENT1,
///                       DCCLIENT2/ARTIODCCLIENT2
///   - Firm Beta  (id=2): CCLIENT2/ARTIOCCLIENT2, CCLIENT3/ARTIOCCLIENT3
///   - Firm Delta (id=4): DUPCLIENT, DCCLIENT3/ARTIODCCLIENT3
///
/// T-0131 — transport migrated to Artio. Drop-copy clients use the new
/// `artioDropCopyClient(...)` helper which connects on the venue's DC engine
/// (stream IDs 15/16) at `market.drop-copy.port`.
@Tag("system")
class TopologyCDropCopySystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Duration LONG_TIMEOUT = Duration.ofSeconds(10);

    private @Nullable ArtioFixTestClient dcClient;
    private @Nullable ArtioFixTestClient client2;

    @AfterEach
    void cleanup() {
        if (dcClient != null) {
            dcClient.stop();
            dcClient = null;
        }
        // Cached OE client managed by the harness — don't call stop().
        client2 = null;
    }

    @Test
    @DisplayName("drop copy tcr delivered to same firm dc session")
    void dropCopyTcrDeliveredToSameFirmDcSession() {
        dcClient = artioDropCopyClient("ARTIODCCLIENT1");
        client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String sellId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("10").price("100").build());
        artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);

        String buyId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build());
        client2.awaitExecReport(buyId, TIMEOUT);
        client2.awaitExecReport(buyId, TIMEOUT);

        FixView tcr = dcClient.awaitMessage("AE", TIMEOUT);
        assertThat(tcr)
                .as("DC session for an involved firm must receive the TCR")
                .isNotNull();
        assertThat(tcr.msgType()).isEqualTo("AE");
    }

    @Test
    @DisplayName("drop copy paired tcr for aggressor and passive")
    void dropCopyPairedTcrForAggressorAndPassive() {
        dcClient = artioDropCopyClient("ARTIODCCLIENT1");
        client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String sellId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("50").price("100").build());
        artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);

        String buyId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("100").build());
        client2.awaitExecReport(buyId, TIMEOUT);
        client2.awaitExecReport(buyId, TIMEOUT);

        FixView tcr = dcClient.awaitMessage("AE", TIMEOUT);
        assertThat(tcr).isNotNull();
        // NoSides (552) should be 2 (aggressor + passive).
        assertThat(Integer.parseInt(tcr.getString(552)))
                .as("NoSides should be 2 (aggressor + passive)")
                .isEqualTo(2);
    }

    @Test
    @DisplayName("drop copy isolation never receives unrelated firms")
    void dropCopyIsolationNeverReceivesUnrelatedFirms() {
        dcClient = artioDropCopyClient("ARTIODCCLIENT3");
        client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String sellId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("10").price("100").build());
        artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);

        String buyId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build());
        client2.awaitExecReport(buyId, TIMEOUT);
        client2.awaitExecReport(buyId, TIMEOUT);

        FixView tcr = dcClient.awaitMessageOrNull("AE", Duration.ofSeconds(2));
        assertThat(tcr)
                .as("DC session for unrelated firm 4 must NOT receive TCR "
                        + "for a trade between firms 1 and 2")
                .isNull();
    }

    @Test
    @DisplayName("drop copy dc port live and consumer thread running")
    void dropCopyDcPortLiveAndConsumerThreadRunning() {
        dcClient = artioDropCopyClient("ARTIODCCLIENT1");

        // Send a NewOrderSingle on the DC session — venue should reject
        // with BusinessMessageReject (35=j) because order-entry MsgTypes
        // are not permitted on DC sessions.
        String orderId = uniqueId();
        dcClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("100").build());
        FixView reject = dcClient.awaitMessage("j", TIMEOUT);
        assertThat(reject).isNotNull();
    }

    @Test
    @DisplayName("drop copy rejects order entry messages")
    void dropCopyRejectsOrderEntryMessages() {
        dcClient = artioDropCopyClient("ARTIODCCLIENT1");

        String orderId = uniqueId();
        dcClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build());

        FixView reject = dcClient.awaitMessage("j", TIMEOUT);
        assertThat(reject).isNotNull();
        assertThat(reject.msgType()).isEqualTo("j");
    }

    @Test
    @DisplayName("drop copy reconnect resends recent reports")
    void dropCopyReconnectResendsRecentReports() throws Exception {
        dcClient = artioDropCopyClient("ARTIODCCLIENT1");
        client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        tradeBetweenCCLIENT1AndCCLIENT2("10");
        FixView firstTcr = dcClient.awaitMessage("AE", TIMEOUT);
        assertThat(firstTcr).isNotNull();

        dcClient.disconnect();

        java.util.concurrent.locks.LockSupport.parkNanos(500_000_000L);

        tradeBetweenCCLIENT1AndCCLIENT2("11");
        tradeBetweenCCLIENT1AndCCLIENT2("12");

        // Artio does not auto-reconnect; re-establish the session so the
        // venue replays the missed TCRs via standard FIX recovery.
        dcClient.start();
        dcClient.awaitLogon(LONG_TIMEOUT);

        long deadline = System.currentTimeMillis() + LONG_TIMEOUT.toMillis();
        int tcrCount = 0;
        while (System.currentTimeMillis() < deadline && tcrCount < 2) {
            java.util.concurrent.locks.LockSupport.parkNanos(100_000_000L);
            tcrCount = 0;
            for (final FixView m : dcClient.capturedMessages()) {
                if ("AE".equals(m.msgType())) {
                    tcrCount++;
                }
            }
        }
        assertThat(tcrCount)
                .as("After reconnect with ResetOnLogon=N, DC must receive at "
                        + "least 2 replayed TCRs for the trades that happened "
                        + "while it was disconnected")
                .isGreaterThanOrEqualTo(2);
    }

    private void tradeBetweenCCLIENT1AndCCLIENT2(final String priceStr) {
        String sellId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("10").price(priceStr).build());
        artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);

        String buyId = uniqueId();
        ArtioFixTestClient c2 = client2;
        if (c2 == null) {
            throw new IllegalStateException("client2 not initialised");
        }
        c2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price(priceStr).build());
        c2.awaitExecReport(buyId, TIMEOUT);
        c2.awaitExecReport(buyId, TIMEOUT);
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
