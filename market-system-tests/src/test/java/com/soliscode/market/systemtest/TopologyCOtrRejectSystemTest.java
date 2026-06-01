package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0015 phase 2 third batch tier 3: Topology-C port of `OtrRejectSystemTest`.
/// Activates the `topology-c-otr-reject` overlay profile which sets
/// `otr.action=REJECT` and `otr.max-ratio=1.5`.
///
/// T-0131 / T-0135 — transport migrated to Artio. Reject ER path was
/// previously blocked by the concurrent-`trySend` IOOB (T-0135).
@Tag("system")
class TopologyCOtrRejectSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Override
    protected String[] extraPrimaryProfiles() {
        return new String[]{"topology-c-otr-reject"};
    }

    /// AC-RL-20: OTR in REJECT mode blocks new orders once ratio > 1.5.
    @Test
    void orderToTradeRatio_rejectsAfterBreach() {
        String firstId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(firstId).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("100").build(), firstId);
        FixView firstAck = artioOrderEntryClient.awaitExecReport(firstId, TIMEOUT);
        assertThat(firstAck.getChar(FixTags.EXEC_TYPE))
                .as("first order should be acknowledged").isEqualTo('0');

        String secondId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(secondId).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("100").build(), secondId);
        FixView rejected = artioOrderEntryClient.awaitExecReport(secondId, TIMEOUT);
        assertThat(rejected.getChar(FixTags.EXEC_TYPE))
                .as("second order should be rejected by OTR REJECT action").isEqualTo('8');
        assertThat(rejected.getString(FixTags.TEXT))
                .as("rejection text should reference rate limit").containsIgnoringCase("rate");
    }

    /// AC-RL-20 variant: each session has its own independent OTR counter.
    @Test
    void orderToTradeRatio_doesNotAffectOtherSessions() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String id1 = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("90").build(), id1);
        artioOrderEntryClient.awaitExecReport(id1, TIMEOUT);

        String id2 = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("90").build(), id2);
        FixView client1Rejected = artioOrderEntryClient.awaitExecReport(id2, TIMEOUT);
        assertThat(client1Rejected.getChar(FixTags.EXEC_TYPE))
                .as("ARTIOCCLIENT1 should be rejected by OTR").isEqualTo('8');

        String id3 = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id3).symbol("AAPL").side('2').orderType('2')
                .quantity("1").price("91").build(), id3);
        FixView client2Ack = client2.awaitExecReport(id3, TIMEOUT);
        assertThat(client2Ack.getChar(FixTags.EXEC_TYPE))
                .as("ARTIOCCLIENT2 should not be affected by ARTIOCCLIENT1's OTR breach").isEqualTo('0');
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
