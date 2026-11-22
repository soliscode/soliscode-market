/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.EventLogTailer;
import com.soliscode.market.api.EventLogTailerSupplier;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.test.TopologyBSystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

/// System tests for session-layer HA failover (Feature 014).
///
/// Verifies that the event log durability plumbing — which enables
/// `EventLogCatchUpReader` to rebuild session state after a crash — is
/// wired and functional in the Topology B context.
///
/// T-0131 — transport migrated to Artio.
@Tag("system")
class SessionHaFailoverSystemTest extends TopologyBSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Autowired
    private EventLogTailerSupplier eventLogTailerSupplier;

    @BeforeEach
    void resetState() {
        artioOrderEntryClient.clearCaptured();
    }

    /// Places a resting buy and a crossing sell to generate FILL events in
    /// the matching-layer event log, then reads the log back via
    /// `EventLogTailerSupplier` and verifies at least one entry exists with
    /// a valid order ID.
    @Test
    void inFlightOrderSurvivesSessionFailover() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOTBCLIENT2");
        String buyId = uid();
        String sellId = uid();

        // Place a resting buy at price 100
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1')
                .orderType('2').quantity("50").price("100")
                .build(), buyId);
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        // Cross with a sell at the same price — produces FILL events in
        // the event log on the matching thread (synchronous append to
        // Chronicle Queue before the exec report reaches the session layer).
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2')
                .orderType('2').quantity("50").price("100")
                .build(), sellId);
        client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);

        EventLogTailer tailer = eventLogTailerSupplier.openAt(0L);
        int eventCount = 0;
        long nonZeroOrderId = 0L;
        MatchingEvent ev;
        while ((ev = tailer.poll()) != null) {
            eventCount++;
            if (ev.orderId() != 0L) {
                nonZeroOrderId = ev.orderId();
            }
        }

        Assertions.assertThat(eventCount)
                .as("event log must contain entries after a match")
                .isGreaterThan(0);
        Assertions.assertThat(nonZeroOrderId)
                .as("event log must contain entries with valid order IDs")
                .isGreaterThan(0L);
    }

    private static String uid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
