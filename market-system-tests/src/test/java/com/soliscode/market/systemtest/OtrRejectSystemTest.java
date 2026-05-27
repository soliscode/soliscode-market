package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.OtrRejectTopologyASystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static org.assertj.core.api.Assertions.assertThat;

/// System tests for OTR (Order-to-Trade Ratio) REJECT action (Feature 027, AC-RL-20).
///
/// Uses the `topology-a-otr-reject` profile which sets `otr.action=REJECT`
/// and `otr.max-ratio=1.5` so the second order from a session with no fills
/// trips the ratio threshold and is rejected at the pre-trade layer.
///
/// The token-bucket capacity in this profile is set to 1,000,000 so
/// bucket exhaustion never interferes with the OTR rejection path.
class OtrRejectSystemTest extends OtrRejectTopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private FixTestClient client2;

    @AfterEach
    void stopExtraClients() {
        if (client2 != null) {
            client2.stop();
            client2 = null;
        }
    }

    /// AC-RL-20: OTR monitor in REJECT mode blocks new orders once
    /// ratio > 1.5 (orders-with-no-fills exceeds the threshold).
    ///
    /// Profile sets `max-ratio=1.5`. After 1 accepted order the session
    /// has orders=1, trades=0 → ratio=∞ > 1.5. The next order must be
    /// rejected with a rate-limit reason.
    @Test
    void orderToTradeRatio_rejectsAfterBreach() {
        // First order passes: ratio=0.0 (both counters start at zero).
        String firstId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(firstId).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("100").build());
        Message firstAck = orderEntryClient.awaitExecReport(firstId, TIMEOUT);
        assertThat(getCharField(firstAck, 150))
                .as("first order should be acknowledged")
                .isEqualTo('0');

        // Second order: orders=1, trades=0 → ratio=∞ > 1.5 → REJECT.
        String secondId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(secondId).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("100").build());
        Message rejected = orderEntryClient.awaitExecReport(secondId, TIMEOUT);
        assertThat(getCharField(rejected, 150))
                .as("second order should be rejected by OTR REJECT action")
                .isEqualTo('8');
        assertThat(stringField(rejected, 58))
                .as("rejection text should reference rate limit")
                .containsIgnoringCase("rate");
    }

    /// AC-RL-20 variant: once OTR is breached for OTRCLIENT1, a different
    /// session (OTRCLIENT2) can still place orders normally because each
    /// session has its own independent OTR counter.
    @Test
    void orderToTradeRatio_doesNotAffectOtherSessions() {
        client2 = additionalOrderEntryClient("OTRCLIENT2");

        // Drive OTRCLIENT1 past OTR limit.
        String id1 = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("90").build());
        orderEntryClient.awaitExecReport(id1, TIMEOUT); // passes

        String id2 = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("90").build());
        Message client1Rejected = orderEntryClient.awaitExecReport(id2, TIMEOUT);
        assertThat(getCharField(client1Rejected, 150))
                .as("OTRCLIENT1 should be rejected by OTR")
                .isEqualTo('8');

        // OTRCLIENT2 has its own OTR counter starting at 0 — first order passes.
        String id3 = uniqueId();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(id3).symbol("AAPL").side('2').orderType('2')
                .quantity("1").price("91").build());
        Message client2Ack = client2.awaitExecReport(id3, TIMEOUT);
        assertThat(getCharField(client2Ack, 150))
                .as("OTRCLIENT2 should not be affected by OTRCLIENT1's OTR breach")
                .isEqualTo('0');
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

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
