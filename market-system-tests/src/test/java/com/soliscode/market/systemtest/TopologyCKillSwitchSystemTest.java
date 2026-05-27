package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.KillSwitchRegistry;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.OrderCancelRequestBuilder;

import quickfix.Message;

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
class TopologyCKillSwitchSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private FixTestClient client2;

    private static KillSwitchRegistry killSwitchRegistry() {
        return primaryContext().getBean(KillSwitchRegistry.class);
    }

    private static SessionRegistry sessionRegistry() {
        return primaryContext().getBean(SessionRegistry.class);
    }

    @AfterEach
    void cleanup() {
        killSwitchRegistry().clearAll();
        // Cached client managed by the harness — don't call stop() here.
        client2 = null;
    }

    @Test
    void killSwitchFirm_blocksNewOrders_allowsCancels() {
        /// Place a resting buy.
        String restingId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(restingId).symbol("WMT").side('1').orderType('2')
                .quantity("100").price("80").build());
        Message restAck = orderEntryClient.awaitExecReport(restingId, TIMEOUT);
        assertThat(getCharField(restAck, 150)).isEqualTo('0');

        /// Block CLIENT1's firm at the registry.
        int firmId = firmIdFor("CCLIENT1");
        killSwitchRegistry().blockFirm(firmId);

        /// New orders are rejected at PreTradeValidator step 0.
        String blockedId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(blockedId).symbol("WMT").side('1').orderType('2')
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
                .clOrdId(cancelId).origClOrdId(restingId).symbol("WMT")
                .side('1').build());
        Message cancelResponse = orderEntryClient.awaitExecReport(cancelId, TIMEOUT);
        assertThat(getCharField(cancelResponse, 150))
                .as("ExecType (tag 150) for cancel while blocked")
                .isEqualTo('4');
    }

    /// AC-KS-03: firm kill switch cancels all open orders from the blocked firm.
    /// Two clients in distinct firms — only CCLIENT1 (Firm Alpha) orders should
    /// be cancelled. Verified via FIX exec reports (ExecType='4') rather than
    /// market data, avoiding the 35=W vs 35=X limitation.
    ///
    /// Disabled in topology-C: calling `onKillSwitchFirm` from the test (main)
    /// thread races with the matching-0 thread on the Chronicle Queue StoreAppender.
    /// In topology-A this is safe because matching is synchronous (InProcessTransport,
    /// no dedicated thread). Unblocking this test requires routing the cancel cascade
    /// through the admin command pipeline (admin.enabled=true + REST call or sequencer
    /// injection) — tracked as a tier-4 admin-gated port.
    @Disabled("topology-c: direct onKillSwitchFirm call unsafe; admin pipeline required")
    @Test
    void killSwitchFirm_cancelsAllOpenFirmOrders() {
        client2 = additionalOrderEntryClient("CCLIENT2");

        String id1a = uniqueId();
        String id1b = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id1a).symbol("WMT").side('1').orderType('2')
                .quantity("100").price("70").build());
        orderEntryClient.awaitExecReport(id1a, TIMEOUT);
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id1b).symbol("WMT").side('1').orderType('2')
                .quantity("200").price("69").build());
        orderEntryClient.awaitExecReport(id1b, TIMEOUT);

        String id2 = uniqueId();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("WMT").side('1').orderType('2')
                .quantity("50").price("68").build());
        client2.awaitExecReport(id2, TIMEOUT);

        // In production the cancel cascade arrives via the admin command pipeline.
        // This test is @Disabled until the admin module is enabled in the topology-C
        // test config (tier-4 admin-gated port).

        // CCLIENT1's orders must receive cancel exec reports (awaitExecReportWithType
        // throws AssertionError if no ExecType='4' arrives within the timeout).
        orderEntryClient.awaitExecReportWithType(id1a, '4', TIMEOUT);
        orderEntryClient.awaitExecReportWithType(id1b, '4', TIMEOUT);

        // CCLIENT2 is in a different firm — its order must NOT be cancelled.
        // Send a cancel from CCLIENT2 to verify the order is still live.
        String cancelId2 = uniqueId();
        client2.send(OrderCancelRequestBuilder.create()
                .clOrdId(cancelId2).origClOrdId(id2).symbol("WMT").side('1').build());
        client2.awaitExecReportWithType(cancelId2, '4', TIMEOUT);
    }

    @Test
    void killSwitchLift_restoresOrderEntry() {
        int firmId = firmIdFor("CCLIENT1");
        killSwitchRegistry().blockFirm(firmId);

        String rejectedId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(rejectedId).symbol("WMT").side('1').orderType('2')
                .quantity("10").price("75").build());
        Message rejected = orderEntryClient.awaitExecReport(rejectedId, TIMEOUT);
        assertThat(getCharField(rejected, 150)).isEqualTo('8');

        // Lift the block.
        killSwitchRegistry().unblockFirm(firmId);

        String acceptedId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(acceptedId).symbol("WMT").side('1').orderType('2')
                .quantity("10").price("75").build());
        Message ack = orderEntryClient.awaitExecReport(acceptedId, TIMEOUT);
        assertThat(getCharField(ack, 150))
                .as("ExecType (tag 150) after unblock")
                .isEqualTo('0');
    }

    @Test
    void killSwitch_doesNotAffectOtherFirms() {
        client2 = additionalOrderEntryClient("CCLIENT2");

        /// Block CLIENT1's firm only — CLIENT2 has a different firm.
        int firm1 = firmIdFor("CCLIENT1");
        killSwitchRegistry().blockFirm(firm1);

        /// CLIENT2 still accepted.
        String id2 = uniqueId();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("WMT").side('1').orderType('2')
                .quantity("25").price("82").build());
        Message ack2 = client2.awaitExecReport(id2, TIMEOUT);
        assertThat(getCharField(ack2, 150))
                .as("ExecType (tag 150) on CLIENT2 with CLIENT1 firm blocked")
                .isEqualTo('0');

        /// CLIENT1 still rejected.
        String id1 = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("WMT").side('1').orderType('2')
                .quantity("25").price("82").build());
        Message reject1 = orderEntryClient.awaitExecReport(id1, TIMEOUT);
        assertThat(getCharField(reject1, 150)).isEqualTo('8');
    }

    /// -------------------------------------------------------------------------
    /// Helpers
    /// -------------------------------------------------------------------------

    /// Topology C uses CMARKET as the acceptor CompID and CCLIENTn for participants
    /// (see `application-topology-c-primary.yml`).
    private static int firmIdFor(final String targetCompId) {
        int firmId = sessionRegistry().firmId("CMARKET", targetCompId);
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
