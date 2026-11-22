/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.matching.InstrumentProcessor;
import com.soliscode.market.matching.MatchingInstruments;
import com.soliscode.market.session.KillSwitchRegistry;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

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
///
/// T-0131 wave-4 migration — Artio-native; firm lookups now key on
/// `ARTIOCLIENT1`/`ARTIOCLIENT2` (same firm IDs 1 / 2 as the QFJ
/// `CLIENT1`/`CLIENT2`). MD-side migrated onto `artioMarketDataClient`
/// in the T-0131 MD-client wave.
class KillSwitchSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Autowired
    private KillSwitchRegistry killSwitchRegistry;

    @Autowired
    private MatchingInstruments matchingInstruments;

    @Autowired
    private SessionRegistry sessionRegistry;

    @AfterEach
    void cleanup() {
        killSwitchRegistry.clearAll();
    }

    @Test
    @DisplayName("kill switch firm blocks new orders allows cancels")
    void killSwitchFirmBlocksNewOrdersAllowsCancels() {
        /// Place a resting buy.
        String restingId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(restingId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("80").build(), restingId);
        FixView restAck = artioOrderEntryClient.awaitExecReport(restingId, TIMEOUT);
        assertThat(restAck.getChar(FixTags.EXEC_TYPE)).isEqualTo('0');

        /// Block ARTIOCLIENT1's firm at the registry.
        int firmId = firmIdFor("ARTIOCLIENT1");
        killSwitchRegistry.blockFirm(firmId);

        /// New orders are rejected at PreTradeValidator step 0.
        String blockedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(blockedId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("79").build(), blockedId);
        FixView rejected = artioOrderEntryClient.awaitExecReport(blockedId, TIMEOUT);
        assertThat(rejected.getChar(FixTags.EXEC_TYPE))
                .as("ExecType (tag 150) for NEW order while firm blocked")
                .isEqualTo('8');
        assertThat(rejected.isSetField(FixTags.TEXT) ? rejected.getString(FixTags.TEXT) : "")
                .as("Tag 58 (Text)")
                .contains("Kill switch");

        /// OrderCancelRequest is still accepted (Rule KS-9).
        String cancelId = uniqueId();
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .clOrdId(cancelId).origClOrdId(restingId).symbol("AAPL")
                .side('1').build(), cancelId);
        FixView cancelResponse = artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT);
        assertThat(cancelResponse.getChar(FixTags.EXEC_TYPE))
                .as("ExecType (tag 150) for cancel while blocked")
                .isEqualTo('4');
    }

    @Test
    @DisplayName("kill switch firm cancels all open firm orders")
    void killSwitchFirmCancelsAllOpenFirmOrders() {
        // Two clients in distinct firms — only ARTIOCLIENT1's orders should be cancelled.
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String id1a = uniqueId();
        String id1b = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id1a).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("70").build(), id1a);
        artioOrderEntryClient.awaitExecReport(id1a, TIMEOUT);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id1b).symbol("AAPL").side('1').orderType('2')
                .quantity("200").price("69").build(), id1b);
        artioOrderEntryClient.awaitExecReport(id1b, TIMEOUT);

        String id2 = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("68").build(), id2);
        client2.awaitExecReport(id2, TIMEOUT);

        artioMarketDataClient.subscribe("AAPL");
        artioMarketDataClient.awaitSnapshotWith("AAPL", 3, 0, TIMEOUT);

        /// Fire the matching-layer cancel cascade for ARTIOCLIENT1's firm.
        int firmId = firmIdFor("ARTIOCLIENT1");
        for (final InstrumentProcessor proc : instrumentProcessors()) {
            proc.onKillSwitchFirm(firmId);
        }

        /// The cancel cascade does not itself emit a BookChanged (that happens in
        /// InstrumentProcessor.processCommand after a normal command). Trigger a
        /// book update by sending one more ARTIOCLIENT2 order — this forces a fresh
        /// BookChanged that reflects the post-cancel book state, leaving only
        /// ARTIOCLIENT2's two orders.
        String id2b = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id2b).symbol("AAPL").side('1').orderType('2')
                .quantity("75").price("67").build(), id2b);
        client2.awaitExecReport(id2b, TIMEOUT);

        FixView snapshot = artioMarketDataClient.awaitSnapshotWith("AAPL", 2, 0, TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasBidLevels(2)
                .hasBidAtPrice(new BigDecimal("68"), new BigDecimal("50"))
                .hasBidAtPrice(new BigDecimal("67"), new BigDecimal("75"));
    }

    @Test
    @DisplayName("kill switch lift restores order entry")
    void killSwitchLiftRestoresOrderEntry() {
        int firmId = firmIdFor("ARTIOCLIENT1");
        killSwitchRegistry.blockFirm(firmId);

        String rejectedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(rejectedId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("75").build(), rejectedId);
        FixView rejected = artioOrderEntryClient.awaitExecReport(rejectedId, TIMEOUT);
        assertThat(rejected.getChar(FixTags.EXEC_TYPE)).isEqualTo('8');

        // Lift the block.
        killSwitchRegistry.unblockFirm(firmId);

        String acceptedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(acceptedId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("75").build(), acceptedId);
        FixView ack = artioOrderEntryClient.awaitExecReport(acceptedId, TIMEOUT);
        assertThat(ack.getChar(FixTags.EXEC_TYPE))
                .as("ExecType (tag 150) after unblock")
                .isEqualTo('0');
    }

    @Test
    @DisplayName("kill switch does not affect other firms")
    void killSwitchDoesNotAffectOtherFirms() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        /// Block ARTIOCLIENT1's firm only — ARTIOCLIENT2 has a different firm.
        int firm1 = firmIdFor("ARTIOCLIENT1");
        killSwitchRegistry.blockFirm(firm1);

        /// ARTIOCLIENT2 still accepted.
        String id2 = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                .quantity("25").price("82").build(), id2);
        FixView ack2 = client2.awaitExecReport(id2, TIMEOUT);
        assertThat(ack2.getChar(FixTags.EXEC_TYPE))
                .as("ExecType (tag 150) on ARTIOCLIENT2 with ARTIOCLIENT1 firm blocked")
                .isEqualTo('0');

        /// ARTIOCLIENT1 still rejected.
        String id1 = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("AAPL").side('1').orderType('2')
                .quantity("25").price("82").build(), id1);
        FixView reject1 = artioOrderEntryClient.awaitExecReport(id1, TIMEOUT);
        assertThat(reject1.getChar(FixTags.EXEC_TYPE)).isEqualTo('8');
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

    /// T-0202: the matching layer has one processor per instrument, held by `MatchingInstruments`.
    private List<InstrumentProcessor> instrumentProcessors() {
        return List.of(matchingInstruments.all());
    }
}
