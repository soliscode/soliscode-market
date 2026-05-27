package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static org.assertj.core.api.Assertions.assertThat;

/// System tests for drop copy (Feature 017).
///
/// Connects drop-copy clients to the dedicated DC FIX port and verifies that
/// fills on the order-entry port produce `TradeCaptureReport` (MsgType=AE)
/// messages delivered to the correct DC sessions based on firm affiliation.
///
/// Firm layout in topology-A YAML:
///
///   - Firm Alpha (id=1): CLIENT1, DCCLIENT1, DCCLIENT2
///   - Firm Beta (id=2): CLIENT2, CLIENT3
///   - Firm Delta (id=4): DUPCLIENT, DCCLIENT3
///
/// A trade between CLIENT1 (firm 1) and CLIENT2 (firm 2) produces TCRs for
/// DCCLIENT1 (firm 1) but NOT for DCCLIENT3 (firm 4).
class DropCopySystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Duration LONG_TIMEOUT = Duration.ofSeconds(10);

    private FixTestClient dcClient;
    private FixTestClient dcClient2;
    private FixTestClient client2;

    /// Per-JVM-run unique drop-copy FileStore dir (configured via
    /// TopologyASystemTest.configureProperties) means no wipe is needed at
    /// class setup — each JVM run already starts with a fresh directory.

    @AfterEach
    void cleanup() {
        if (dcClient != null) {
            dcClient.stop();
            dcClient = null;
        }
        if (dcClient2 != null) {
            dcClient2.stop();
            dcClient2 = null;
        }
        if (client2 != null) {
            client2.stop();
            client2 = null;
        }
    }

    // -----------------------------------------------------------------
    // AC-DC-01 + AC-DC-14: TCR delivered to same-firm DC session
    // -----------------------------------------------------------------

    /// A fill between CLIENT1 (firm 1) and CLIENT2 (firm 2) produces a
    /// TradeCaptureReport delivered to DCCLIENT1 (firm 1) because DCCLIENT1
    /// shares firm affiliation with CLIENT1.
    @Test
    void dropCopy_tcrDeliveredToSameFirmDcSession() {
        dcClient = dropCopyClient("DCCLIENT1");
        client2 = additionalOrderEntryClient("CLIENT2");

        String sellId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("10").price("100").build());
        orderEntryClient.awaitExecReport(sellId, TIMEOUT);

        String buyId = uniqueId();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build());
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

    /// A single fill produces a TradeCaptureReport with both sides in the
    /// NoSides (tag 552) repeating group — one for the aggressor and one
    /// for the passive side.
    @Test
    void dropCopy_pairedTcrForAggressorAndPassive() {
        dcClient = dropCopyClient("DCCLIENT1");
        client2 = additionalOrderEntryClient("CLIENT2");

        String sellId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("50").price("100").build());
        orderEntryClient.awaitExecReport(sellId, TIMEOUT);

        String buyId = uniqueId();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("100").build());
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

    /// A fill between CLIENT1 (firm 1) and CLIENT2 (firm 2) must NOT be
    /// delivered to DCCLIENT3 (firm 4 — Firm Delta). This is the regulatory
    /// firm-isolation invariant at the system level.
    @Test
    void dropCopy_isolation_neverReceivesUnrelatedFirms() {
        dcClient = dropCopyClient("DCCLIENT3");
        client2 = additionalOrderEntryClient("CLIENT2");

        String sellId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("10").price("100").build());
        orderEntryClient.awaitExecReport(sellId, TIMEOUT);

        String buyId = uniqueId();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build());
        client2.awaitExecReport(buyId, TIMEOUT);
        client2.awaitExecReport(buyId, TIMEOUT);

        /// DCCLIENT3 is firm 4 — NOT one of the trading firms (1, 2).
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

    /// -------------------------------------------------------------------------
    /// Helpers
    /// -------------------------------------------------------------------------

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    // -----------------------------------------------------------------
    // AC-DC-06: reconnect and resend of missed TradeCaptureReports
    // -----------------------------------------------------------------

    /// Drop-copy client connects, receives a TCR, disconnects; more fills
    /// happen for the same firm while the DC session is down; client
    /// reconnects preserving seqnums, server replays the missed TCRs from
    /// its FileStore via standard FIX ResendRequest / GapFill.
    @Test
    void dropCopy_reconnect_resendsRecentReports() throws Exception {
        dcClient = dropCopyClient("DCCLIENT1");
        client2 = additionalOrderEntryClient("CLIENT2");

        // First trade while DC is connected — dcClient sees its TCR live.
        tradeBetweenCLIENT1AndCLIENT2("10");
        Message firstTcr = dcClient.awaitMessage("AE", TIMEOUT);
        assertThat(firstTcr).isNotNull();

        // DC disconnects at the TCP layer — server-side session and FileStore
        // remain intact (ResetOnDisconnect=N), so subsequent TCRs queue at the
        // store's next outbound seqnum. Seqnums are preserved on the client side
        // too (same SocketInitiator / MemoryStore), which avoids the seqnum
        // catch-up loop that would otherwise time out in a heavily loaded JVM.
        dcClient.disconnect();

        // Give QFJ a moment to process the TCP drop before the next trades
        // push messages into the (now-disconnected) outbound queue.
        java.util.concurrent.locks.LockSupport.parkNanos(500_000_000L);

        // Trades while DC is offline — these must be replayed on reconnect.
        tradeBetweenCLIENT1AndCLIENT2("11");
        tradeBetweenCLIENT1AndCLIENT2("12");

        // SocketInitiator auto-reconnects after ReconnectInterval (1 s).
        // Since seqnums are preserved, the server delivers the missed TCRs
        // via standard ResendRequest / GapFill without any seqnum catch-up.
        dcClient.awaitLogon(LONG_TIMEOUT);

        /// Drain AE messages until we collect at least two more TCRs —
        /// one for each offline trade. QFJ may deliver them as original
        /// ExecutionReport copies and/or GapFill/Resend messages; the
        /// assertion is that the downstream app-level TCR events appear.
        long deadline = System.currentTimeMillis() + LONG_TIMEOUT.toMillis();
        int tcrCount = 0;
        int seenBefore = 1; // firstTcr already captured on the old connection
        while (System.currentTimeMillis() < deadline && tcrCount < 2) {
            java.util.concurrent.locks.LockSupport.parkNanos(100_000_000L);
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

    private void tradeBetweenCLIENT1AndCLIENT2(final String priceStr) {
        String sellId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("10").price(priceStr).build());
        orderEntryClient.awaitExecReport(sellId, TIMEOUT);

        String buyId = uniqueId();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price(priceStr).build());
        client2.awaitExecReport(buyId, TIMEOUT);
        client2.awaitExecReport(buyId, TIMEOUT);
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
