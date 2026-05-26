package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.matching.InstrumentProcessor;
import com.soliscode.market.session.KillSwitchRegistry;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.OrderCancelRequestBuilder;

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot;
import static org.assertj.core.api.Assertions.assertThat;

/// System tests for the kill switch (Feature 020, Phase 2.2 of the system test
/// coverage plan).
///
/// Exercises both halves of the kill switch end-to-end:
/// (a) the session-layer block (`KillSwitchRegistry` → PreTradeValidator
/// step 0) which rejects new orders from a blocked target; and
/// (b) the matching-layer cancel cascade
/// (`OrderManager.cancelAllForSession/Firm/Account`) which is invoked
/// via `InstrumentProcessor.onKillSwitchSession(int)` et al.
///
/// The test invokes the matching-layer cancel cascade by calling the
/// `onKillSwitch*` methods on the `InstrumentProcessor` bean(s)
/// directly. In the topology-a single-shard setup these methods are normally
/// invoked from the matching thread via `AdminCommandProcessor`; calling
/// them from the test thread is safe here because the test serializes its FIX
/// order traffic with the kill-switch invocation, so there is no concurrent
/// matching activity to race against.
class KillSwitchSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Autowired
    private KillSwitchRegistry killSwitchRegistry;

    @Autowired
    private List<InstrumentProcessor> instrumentProcessors;

    @Autowired
    private SessionRegistry sessionRegistry;

    private FixTestClient client2;

    @AfterEach
    void cleanup() {
        killSwitchRegistry.clearAll();
        if (client2 != null) {
            client2.stop();
            client2 = null;
        }
    }

    @Test
    void killSwitchFirm_blocksNewOrders_allowsCancels() {
        /// Place a resting buy.
        String restingId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(restingId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("80").build());
        Message restAck = orderEntryClient.awaitExecReport(restingId, TIMEOUT);
        assertThat(getCharField(restAck, 150)).isEqualTo('0');

        /// Block CLIENT1's firm at the registry.
        int firmId = firmIdFor("CLIENT1");
        killSwitchRegistry.blockFirm(firmId);

        /// New orders are rejected at PreTradeValidator step 0.
        String blockedId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(blockedId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("79").build());
        Message rejected = orderEntryClient.awaitExecReport(blockedId, TIMEOUT);
        assertThat(getCharField(rejected, 150))
                .as("ExecType (tag 150) for NEW order while firm blocked")
                .isEqualTo('8');
        assertThat(stringField(rejected, 58))
                .as("Tag 58 (Text)")
                .contains("Kill switch");

        /// OrderCancelRequest is still accepted (Rule KS-9).
        String cancelId = uniqueId();
        orderEntryClient.send(OrderCancelRequestBuilder.create()
                .clOrdId(cancelId).origClOrdId(restingId).symbol("AAPL")
                .side('1').build());
        Message cancelResponse = orderEntryClient.awaitExecReport(cancelId, TIMEOUT);
        assertThat(getCharField(cancelResponse, 150))
                .as("ExecType (tag 150) for cancel while blocked")
                .isEqualTo('4');
    }

    @Test
    void killSwitchFirm_cancelsAllOpenFirmOrders() {
        // Two clients in distinct firms — only CLIENT1's orders should be cancelled.
        client2 = additionalOrderEntryClient("CLIENT2");

        String id1a = uniqueId();
        String id1b = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id1a).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("70").build());
        orderEntryClient.awaitExecReport(id1a, TIMEOUT);
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id1b).symbol("AAPL").side('1').orderType('2')
                .quantity("200").price("69").build());
        orderEntryClient.awaitExecReport(id1b, TIMEOUT);

        String id2 = uniqueId();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("68").build());
        client2.awaitExecReport(id2, TIMEOUT);

        marketDataClient.subscribe("AAPL");
        marketDataClient.awaitSnapshotWith("AAPL", 3, 0, TIMEOUT);

        /// Fire the matching-layer cancel cascade for CLIENT1's firm.
        int firmId = firmIdFor("CLIENT1");
        for (InstrumentProcessor proc : instrumentProcessors) {
            proc.onKillSwitchFirm(firmId);
        }

        /// The cancel cascade does not itself emit a BookChanged (that happens in
        /// InstrumentProcessor.processCommand after a normal command). Trigger a
        /// book update by sending one more CLIENT2 order — this forces a fresh
        /// BookChanged that reflects the post-cancel book state, leaving only
        /// CLIENT2's two orders.
        String id2b = uniqueId();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(id2b).symbol("AAPL").side('1').orderType('2')
                .quantity("75").price("67").build());
        client2.awaitExecReport(id2b, TIMEOUT);

        Message snapshot = marketDataClient.awaitSnapshotWith("AAPL", 2, 0, TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasBidLevels(2)
                .hasBidAtPrice(new BigDecimal("68"), new BigDecimal("50"))
                .hasBidAtPrice(new BigDecimal("67"), new BigDecimal("75"));
    }

    @Test
    void killSwitchLift_restoresOrderEntry() {
        int firmId = firmIdFor("CLIENT1");
        killSwitchRegistry.blockFirm(firmId);

        String rejectedId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(rejectedId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("75").build());
        Message rejected = orderEntryClient.awaitExecReport(rejectedId, TIMEOUT);
        assertThat(getCharField(rejected, 150)).isEqualTo('8');

        // Lift the block.
        killSwitchRegistry.unblockFirm(firmId);

        String acceptedId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(acceptedId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("75").build());
        Message ack = orderEntryClient.awaitExecReport(acceptedId, TIMEOUT);
        assertThat(getCharField(ack, 150))
                .as("ExecType (tag 150) after unblock")
                .isEqualTo('0');
    }

    @Test
    void killSwitch_doesNotAffectOtherFirms() {
        client2 = additionalOrderEntryClient("CLIENT2");

        /// Block CLIENT1's firm only — CLIENT2 has a different firm.
        int firm1 = firmIdFor("CLIENT1");
        killSwitchRegistry.blockFirm(firm1);

        /// CLIENT2 still accepted.
        String id2 = uniqueId();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                .quantity("25").price("82").build());
        Message ack2 = client2.awaitExecReport(id2, TIMEOUT);
        assertThat(getCharField(ack2, 150))
                .as("ExecType (tag 150) on CLIENT2 with CLIENT1 firm blocked")
                .isEqualTo('0');

        /// CLIENT1 still rejected.
        String id1 = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("AAPL").side('1').orderType('2')
                .quantity("25").price("82").build());
        Message reject1 = orderEntryClient.awaitExecReport(id1, TIMEOUT);
        assertThat(getCharField(reject1, 150)).isEqualTo('8');
    }

    /// -------------------------------------------------------------------------
    /// Helpers
    /// -------------------------------------------------------------------------

    private int firmIdFor(final String targetCompId) {
        int firmId = sessionRegistry.firmId("MARKET", targetCompId);
        if (firmId == 0) {
            throw new IllegalStateException("No participant for target=" + targetCompId);
        }
        return firmId;
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static char getCharField(final Message msg, final int tag) {
        try {
            return msg.getChar(tag);
        } catch (quickfix.FieldNotFound e) {
            throw new AssertionError("Field " + tag + " not found in " + msg, e);
        }
    }

    private static String stringField(final Message msg, final int tag) {
        try {
            return msg.getString(tag);
        } catch (quickfix.FieldNotFound e) {
            return "";
        }
    }
}
