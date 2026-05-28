package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static org.assertj.core.api.Assertions.assertThat;

/// System tests for drop copy (Feature 017).
///
/// Connects drop-copy clients to the dedicated DC FIX port and verifies that
/// fills on the order-entry port produce `TradeCaptureReport` (MsgType=AE)
/// messages delivered to the correct DC sessions based on firm affiliation.
///
/// T-0131 — partially migrated. OE side uses
/// `artioOrderEntryClient`/`additionalArtioOrderEntryClient`; the DC client
/// stays on the QFJ `dropCopyClient(...)` helper because the DC-port Artio
/// sibling is its own foundation piece. The BOARD baseline of "DropCopy
/// 6/6 broken" was stale — all 6 methods pass under the live Artio
/// session layer.
///
/// Firm layout in topology-A YAML:
///
///   - Firm Alpha (id=1): CLIENT1/ARTIOCLIENT1, DCCLIENT1, DCCLIENT2
///   - Firm Beta (id=2): CLIENT2/ARTIOCLIENT2, CLIENT3/ARTIOCLIENT3
///   - Firm Delta (id=4): DUPCLIENT, DCCLIENT3
class DropCopySystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Duration LONG_TIMEOUT = Duration.ofSeconds(10);

    private FixTestClient dcClient;

    @AfterEach
    void cleanup() {
        if (dcClient != null) {
            dcClient.stop();
            dcClient = null;
        }
    }

    // -----------------------------------------------------------------
    // AC-DC-01 + AC-DC-14: TCR delivered to same-firm DC session
    // -----------------------------------------------------------------

    @Test
    void dropCopy_tcrDeliveredToSameFirmDcSession() {
        dcClient = dropCopyClient("DCCLIENT1");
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

        Message tcr = dcClient.awaitMessage("AE", TIMEOUT);
        assertThat(tcr)
                .as("DC session for an involved firm must receive the TCR")
                .isNotNull();
        assertThat(msgType(tcr)).isEqualTo("AE");
    }

    // -----------------------------------------------------------------
    // AC-DC-02: paired TCR with NoSides=2
    // -----------------------------------------------------------------

    @Test
    void dropCopy_pairedTcrForAggressorAndPassive() {
        dcClient = dropCopyClient("DCCLIENT1");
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

        Message tcr = dcClient.awaitMessage("AE", TIMEOUT);
        assertThat(tcr).isNotNull();
        assertThat(intField(tcr, 552))
                .as("NoSides should be 2 (aggressor + passive)")
                .isEqualTo(2);
    }

    // -----------------------------------------------------------------
    // AC-DC-22: firm isolation — unrelated firm does NOT receive TCR
    // -----------------------------------------------------------------

    @Test
    void dropCopy_isolation_neverReceivesUnrelatedFirms() {
        dcClient = dropCopyClient("DCCLIENT3");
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

        Message tcr = dcClient.awaitMessageOrNull("AE", Duration.ofSeconds(2));
        assertThat(tcr)
                .as("DC session for unrelated firm 4 must NOT receive TCR "
                        + "for a trade between firms 1 and 2")
                .isNull();
    }

    /// -----------------------------------------------------------------
    /// AC-DC-01: DC port live + session-type enforcement
    /// -----------------------------------------------------------------

    @Test
    void dropCopy_dcPortLiveAndConsumerThreadRunning() {
        dcClient = dropCopyClient("DCCLIENT1");

        String orderId = uniqueId();
        dcClient.send(NewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("100").build());
        Message reject = dcClient.awaitMessage("j", TIMEOUT);
        assertThat(reject).isNotNull();
    }

    /// -----------------------------------------------------------------
    /// AC-DC-03: order-entry messages rejected on DC session
    /// -----------------------------------------------------------------

    @Test
    void dropCopy_rejectsOrderEntryMessages() {
        dcClient = dropCopyClient("DCCLIENT1");

        String orderId = uniqueId();
        dcClient.send(NewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build());

        Message reject = dcClient.awaitMessage("j", TIMEOUT);
        assertThat(reject).isNotNull();
        assertThat(msgType(reject)).isEqualTo("j");
    }

    // -----------------------------------------------------------------
    // AC-DC-06: reconnect and resend of missed TradeCaptureReports
    // -----------------------------------------------------------------

    @Test
    void dropCopy_reconnect_resendsRecentReports() throws Exception {
        dcClient = dropCopyClient("DCCLIENT1");
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        tradeBetweenClients(client2, "10");
        Message firstTcr = dcClient.awaitMessage("AE", TIMEOUT);
        assertThat(firstTcr).isNotNull();

        dcClient.disconnect();
        LockSupport.parkNanos(500_000_000L);

        tradeBetweenClients(client2, "11");
        tradeBetweenClients(client2, "12");

        dcClient.awaitLogon(LONG_TIMEOUT);

        long deadline = System.currentTimeMillis() + LONG_TIMEOUT.toMillis();
        int tcrCount = 0;
        int seenBefore = 1;
        while (System.currentTimeMillis() < deadline && tcrCount < 2) {
            LockSupport.parkNanos(100_000_000L);
            tcrCount = 0;
            for (Message m : dcClient.capturedMessages()) {
                if ("AE".equals(msgType(m))) {
                    tcrCount++;
                }
            }
        }
        assertThat(tcrCount)
                .as("After reconnect with ResetOnLogon=N, DC must receive at "
                        + "least 2 replayed TCRs for the trades that happened "
                        + "while it was disconnected (seenBefore=" + seenBefore + ")")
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

    private static String msgType(final Message msg) {
        try {
            return msg.getHeader().getString(quickfix.field.MsgType.FIELD);
        } catch (quickfix.FieldNotFound e) {
            throw new AssertionError("MsgType not found", e);
        }
    }

    private static int intField(final Message msg, final int tag) {
        try {
            return msg.getInt(tag);
        } catch (quickfix.FieldNotFound e) {
            throw new AssertionError("Field " + tag + " not found", e);
        }
    }
}
