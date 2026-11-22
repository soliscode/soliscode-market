/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.KillSwitchRegistry;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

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
/// T-0131 — transport migrated to Artio. The Artio sibling CompIDs
/// (`ARTIOCCLIENT1` and `ARTIOCCLIENT2`) share firm IDs with their QFJ
/// pairs (Firm Alpha and Firm Beta respectively), so the kill-switch
/// block-by-firm tests apply equally to either client.
class TopologyCKillSwitchSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private static KillSwitchRegistry killSwitchRegistry() {
        return primaryContext().getBean(KillSwitchRegistry.class);
    }

    private static SessionRegistry sessionRegistry() {
        return primaryContext().getBean(SessionRegistry.class);
    }

    @AfterEach
    void cleanup() {
        killSwitchRegistry().clearAll();
    }

    @Test
    @DisplayName("kill switch firm blocks new orders allows cancels")
    void killSwitchFirmBlocksNewOrdersAllowsCancels() {
        /// Place a resting buy.
        String restingId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(restingId).symbol("WMT").side('1').orderType('2')
                .quantity("100").price("80").build());
        FixView restAck = artioOrderEntryClient.awaitExecReport(restingId, TIMEOUT);
        assertThat(execType(restAck)).isEqualTo('0');

        /// Block CLIENT1's firm at the registry.
        int firmId = firmIdFor("ARTIOCCLIENT1");
        killSwitchRegistry().blockFirm(firmId);

        /// New orders are rejected at PreTradeValidator step 0.
        String blockedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(blockedId).symbol("WMT").side('1').orderType('2')
                .quantity("50").price("79").build());
        FixView rejected = artioOrderEntryClient.awaitExecReport(blockedId, TIMEOUT);
        assertThat(execType(rejected))
                .as("ExecType (tag 150) for NEW order while firm blocked")
                .isEqualTo('8');
        assertThat(stringField(rejected, FixTags.TEXT))
                .as("Tag 58 (Text)")
                .contains("Kill switch");

        /// OrderCancelRequest is still accepted (Rule KS-9).
        String cancelId = uniqueId();
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .clOrdId(cancelId).origClOrdId(restingId).symbol("WMT")
                .side('1').build());
        FixView cancelResponse = artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT);
        assertThat(execType(cancelResponse))
                .as("ExecType (tag 150) for cancel while blocked")
                .isEqualTo('4');
    }

    /// AC-KS-03: firm kill switch cancels all open orders from the blocked firm.
    /// Disabled in topology-C: calling `onKillSwitchFirm` from the test (main)
    /// thread races with the matching-0 thread on the Chronicle Queue StoreAppender.
    @Disabled("topology-c: direct onKillSwitchFirm call unsafe; admin pipeline required")
    @Test
    @DisplayName("kill switch firm cancels all open firm orders")
    void killSwitchFirmCancelsAllOpenFirmOrders() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String id1a = uniqueId();
        String id1b = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id1a).symbol("WMT").side('1').orderType('2')
                .quantity("100").price("70").build());
        artioOrderEntryClient.awaitExecReport(id1a, TIMEOUT);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id1b).symbol("WMT").side('1').orderType('2')
                .quantity("200").price("69").build());
        artioOrderEntryClient.awaitExecReport(id1b, TIMEOUT);

        String id2 = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("WMT").side('1').orderType('2')
                .quantity("50").price("68").build());
        client2.awaitExecReport(id2, TIMEOUT);

        artioOrderEntryClient.awaitExecReportWithType(id1a, '4', TIMEOUT);
        artioOrderEntryClient.awaitExecReportWithType(id1b, '4', TIMEOUT);

        String cancelId2 = uniqueId();
        client2.send(ArtioOrderCancelRequestBuilder.create()
                .clOrdId(cancelId2).origClOrdId(id2).symbol("WMT").side('1').build());
        client2.awaitExecReportWithType(cancelId2, '4', TIMEOUT);
    }

    @Test
    @DisplayName("kill switch lift restores order entry")
    void killSwitchLiftRestoresOrderEntry() {
        int firmId = firmIdFor("ARTIOCCLIENT1");
        killSwitchRegistry().blockFirm(firmId);

        String rejectedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(rejectedId).symbol("WMT").side('1').orderType('2')
                .quantity("10").price("75").build());
        FixView rejected = artioOrderEntryClient.awaitExecReport(rejectedId, TIMEOUT);
        assertThat(execType(rejected)).isEqualTo('8');

        // Lift the block.
        killSwitchRegistry().unblockFirm(firmId);

        String acceptedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(acceptedId).symbol("WMT").side('1').orderType('2')
                .quantity("10").price("75").build());
        FixView ack = artioOrderEntryClient.awaitExecReport(acceptedId, TIMEOUT);
        assertThat(execType(ack))
                .as("ExecType (tag 150) after unblock")
                .isEqualTo('0');
    }

    @Test
    @DisplayName("kill switch does not affect other firms")
    void killSwitchDoesNotAffectOtherFirms() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        /// Block CLIENT1's firm only — CLIENT2 has a different firm.
        int firm1 = firmIdFor("ARTIOCCLIENT1");
        killSwitchRegistry().blockFirm(firm1);

        /// CLIENT2 still accepted.
        String id2 = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("WMT").side('1').orderType('2')
                .quantity("25").price("82").build());
        FixView ack2 = client2.awaitExecReport(id2, TIMEOUT);
        assertThat(execType(ack2))
                .as("ExecType (tag 150) on CLIENT2 with CLIENT1 firm blocked")
                .isEqualTo('0');

        /// CLIENT1 still rejected.
        String id1 = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("WMT").side('1').orderType('2')
                .quantity("25").price("82").build());
        FixView reject1 = artioOrderEntryClient.awaitExecReport(id1, TIMEOUT);
        assertThat(execType(reject1)).isEqualTo('8');
    }

    /// -------------------------------------------------------------------------
    /// Helpers
    /// -------------------------------------------------------------------------

    /// Topology C uses CMARKET as the acceptor CompID and ARTIOCCLIENTn for
    /// the Artio-migrated participants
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

    private static char execType(final FixView view) {
        if (!view.isSetField(FixTags.EXEC_TYPE)) {
            throw new AssertionError("ExecType (tag 150) not set on " + view);
        }
        return view.getString(FixTags.EXEC_TYPE).charAt(0);
    }

    private static String stringField(final FixView view, final int tag) {
        return view.isSetField(tag) ? view.getString(tag) : "";
    }
}
