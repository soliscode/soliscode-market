package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static org.assertj.core.api.Assertions.assertThat;

/// Topology C port of {@code DropCopySystemTest} (Feature 017).
///
/// Firm layout in topology-c-primary YAML:
///   - Firm Alpha (id=1): CCLIENT1, DCCLIENT1, DCCLIENT2
///   - Firm Beta  (id=2): CCLIENT2, CCLIENT3
///   - Firm Delta (id=4): DUPCLIENT, DCCLIENT3
@Tag("system")
class TopologyCDropCopySystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Duration LONG_TIMEOUT = Duration.ofSeconds(10);

    private FixTestClient dcClient;
    private FixTestClient dcClient2;
    private FixTestClient client2;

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
            // Cached client managed by the harness — don't call stop().
            client2 = null;
        }
    }

    @Test
    void dropCopy_tcrDeliveredToSameFirmDcSession() {
        dcClient = dropCopyClient("DCCLIENT1");
        client2 = additionalOrderEntryClient("CCLIENT2");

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

    @Test
    void dropCopy_pairedTcrForAggressorAndPassive() {
        dcClient = dropCopyClient("DCCLIENT1");
        client2 = additionalOrderEntryClient("CCLIENT2");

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

    @Test
    void dropCopy_isolation_neverReceivesUnrelatedFirms() {
        dcClient = dropCopyClient("DCCLIENT3");
        client2 = additionalOrderEntryClient("CCLIENT2");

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

        Message tcr = dcClient.awaitMessageOrNull("AE", Duration.ofSeconds(2));
        assertThat(tcr)
                .as("DC session for unrelated firm 4 must NOT receive TCR "
                        + "for a trade between firms 1 and 2")
                .isNull();
    }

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

    @Test
    void dropCopy_reconnect_resendsRecentReports() throws Exception {
        dcClient = dropCopyClient("DCCLIENT1");
        client2 = additionalOrderEntryClient("CCLIENT2");

        tradeBetweenCCLIENT1AndCCLIENT2("10");
        Message firstTcr = dcClient.awaitMessage("AE", TIMEOUT);
        assertThat(firstTcr).isNotNull();

        dcClient.disconnect();

        java.util.concurrent.locks.LockSupport.parkNanos(500_000_000L);

        tradeBetweenCCLIENT1AndCCLIENT2("11");
        tradeBetweenCCLIENT1AndCCLIENT2("12");

        dcClient.awaitLogon(LONG_TIMEOUT);

        long deadline = System.currentTimeMillis() + LONG_TIMEOUT.toMillis();
        int tcrCount = 0;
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
                        + "while it was disconnected")
                .isGreaterThanOrEqualTo(2);
    }

    private void tradeBetweenCCLIENT1AndCCLIENT2(final String priceStr) {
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
