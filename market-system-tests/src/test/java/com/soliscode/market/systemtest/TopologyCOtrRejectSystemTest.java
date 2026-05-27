package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0015 phase 2 third batch tier 3: Topology-C port of `OtrRejectSystemTest`.
/// Activates the `topology-c-otr-reject` overlay profile which sets
/// `otr.action=REJECT` and `otr.max-ratio=1.5`. The `@BeforeEach`
/// `TestResetService.resetAll()` resets per-session OTR counters so each
/// test starts clean.
@Tag("system")
class TopologyCOtrRejectSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private FixTestClient client2;

    @Override
    protected String[] extraPrimaryProfiles() {
        return new String[]{"topology-c-otr-reject"};
    }

    /// AC-RL-20: OTR in REJECT mode blocks new orders once ratio > 1.5.
    /// Profile sets max-ratio=1.5. After 1 accepted order the session has
    /// orders=1, trades=0 → ratio=∞ > 1.5. The next order is rejected.
    @Test
    void orderToTradeRatio_rejectsAfterBreach() {
        String firstId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(firstId).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("100").build());
        Message firstAck = orderEntryClient.awaitExecReport(firstId, TIMEOUT);
        assertThat(getCharField(firstAck, 150))
                .as("first order should be acknowledged").isEqualTo('0');

        String secondId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(secondId).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("100").build());
        Message rejected = orderEntryClient.awaitExecReport(secondId, TIMEOUT);
        assertThat(getCharField(rejected, 150))
                .as("second order should be rejected by OTR REJECT action").isEqualTo('8');
        assertThat(stringField(rejected, 58))
                .as("rejection text should reference rate limit").containsIgnoringCase("rate");
    }

    /// AC-RL-20 variant: each session has its own independent OTR counter.
    /// When CCLIENT1 is in breach, CCLIENT2 can still place orders normally.
    @Test
    void orderToTradeRatio_doesNotAffectOtherSessions() {
        client2 = additionalOrderEntryClient("CCLIENT2");

        String id1 = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("90").build());
        orderEntryClient.awaitExecReport(id1, TIMEOUT);

        String id2 = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("90").build());
        Message client1Rejected = orderEntryClient.awaitExecReport(id2, TIMEOUT);
        assertThat(getCharField(client1Rejected, 150))
                .as("CCLIENT1 should be rejected by OTR").isEqualTo('8');

        String id3 = uniqueId();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(id3).symbol("AAPL").side('2').orderType('2')
                .quantity("1").price("91").build());
        Message client2Ack = client2.awaitExecReport(id3, TIMEOUT);
        assertThat(getCharField(client2Ack, 150))
                .as("CCLIENT2 should not be affected by CCLIENT1's OTR breach").isEqualTo('0');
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
