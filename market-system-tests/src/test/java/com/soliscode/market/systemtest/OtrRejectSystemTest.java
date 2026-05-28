package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.soliscode.market.test.OtrRejectTopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// System tests for OTR (Order-to-Trade Ratio) REJECT action (Feature 027, AC-RL-20).
///
/// T-0131 variant per-test migration — Artio-native.
class OtrRejectSystemTest extends OtrRejectTopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /// AC-RL-20: OTR monitor in REJECT mode blocks new orders once
    /// ratio > 1.5.
    @Test
    void orderToTradeRatio_rejectsAfterBreach() {
        // First order passes: ratio=0.0.
        String firstId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(firstId).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("100").build(), firstId);
        FixView firstAck = artioOrderEntryClient.awaitExecReport(firstId, TIMEOUT);
        assertThat(firstAck.getChar(FixTags.EXEC_TYPE))
                .as("first order should be acknowledged")
                .isEqualTo('0');

        // Second order: orders=1, trades=0 → ratio=∞ > 1.5 → REJECT.
        String secondId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(secondId).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("100").build(), secondId);
        FixView rejected = artioOrderEntryClient.awaitExecReport(secondId, TIMEOUT);
        assertThat(rejected.getChar(FixTags.EXEC_TYPE))
                .as("second order should be rejected by OTR REJECT action")
                .isEqualTo('8');
        assertThat(rejected.isSetField(FixTags.TEXT) ? rejected.getString(FixTags.TEXT) : "")
                .as("rejection text should reference rate limit")
                .containsIgnoringCase("rate");
    }

    /// AC-RL-20 variant: once OTR is breached for ARTIOOTRCLIENT1, a different
    /// session (ARTIOOTRCLIENT2) can still place orders normally.
    @Test
    void orderToTradeRatio_doesNotAffectOtherSessions() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOOTRCLIENT2");

        String id1 = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("90").build(), id1);
        artioOrderEntryClient.awaitExecReport(id1, TIMEOUT); // passes

        String id2 = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("90").build(), id2);
        FixView client1Rejected = artioOrderEntryClient.awaitExecReport(id2, TIMEOUT);
        assertThat(client1Rejected.getChar(FixTags.EXEC_TYPE))
                .as("ARTIOOTRCLIENT1 should be rejected by OTR")
                .isEqualTo('8');

        // ARTIOOTRCLIENT2 has its own OTR counter starting at 0.
        String id3 = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id3).symbol("AAPL").side('2').orderType('2')
                .quantity("1").price("91").build(), id3);
        FixView client2Ack = client2.awaitExecReport(id3, TIMEOUT);
        assertThat(client2Ack.getChar(FixTags.EXEC_TYPE))
                .as("ARTIOOTRCLIENT2 should not be affected by ARTIOOTRCLIENT1's OTR breach")
                .isEqualTo('0');
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
