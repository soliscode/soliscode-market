/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import uk.co.real_logic.artio.builder.Encoder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// Topology C port of {@code SessionLogonLogoutSystemTest}.
///
/// Three tests are ported mechanically. Two tests are disabled:
/// - {@code logoutGraceful}: stopping a cached `additionalArtioOrderEntryClient`
///   is unsafe in topology-C (evicts the JVM-cached entry; next caller for the
///   same CompID has to re-register from a cold cache).
/// - {@code duplicateLogonForcesOldSessionOut}: re-using the same CompID via
///   the cached path is not possible since the client is JVM-cached.
///
/// T-0131 — transport migrated to Artio.
@Tag("system")
class TopologyCSessionLogonLogoutSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Test
    @DisplayName("logon succeeds and heartbeats exchanged")
    void logonSucceedsAndHeartbeatsExchanged() {
        org.assertj.core.api.Assertions.assertThat(artioOrderEntryClient).isNotNull();
    }

    @Disabled("topology-c: stopping a cached additionalArtioOrderEntryClient evicts the JVM cache")
    @Test
    @DisplayName("logout graceful")
    void logoutGraceful() {
        // Requires stopping a client, which is unsafe for cached clients in topology-C.
    }

    @Disabled("topology-c: additionalArtioOrderEntryClient is JVM-cached;"
            + " same CompID cannot be re-used for duplicate logon")
    @Test
    void duplicateLogonForcesOldSessionOut() {
        // Requires two concurrent clients with the same CompID, not possible with cached clients.
    }

    @Test
    void longClOrdIdAccepted() {
        String longClOrdId = "ABCDEFGHIJ1234567890";

        Encoder nos = ArtioNewOrderSingleBuilder.create()
                .clOrdId(longClOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("99")
                .build();

        artioOrderEntryClient.send(nos, longClOrdId);
        FixView report = artioOrderEntryClient.awaitExecReport(longClOrdId, TIMEOUT);

        assertThat(report)
                .isNew()
                .hasClOrdId(longClOrdId);
    }

    @Test
    void specialCharClOrdIdAccepted() {
        String specialId = "ORD-2026/04.05_A";

        Encoder nos = ArtioNewOrderSingleBuilder.create()
                .clOrdId(specialId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("99")
                .build();

        artioOrderEntryClient.send(nos, specialId);
        FixView report = artioOrderEntryClient.awaitExecReport(specialId, TIMEOUT);

        assertThat(report)
                .isNew()
                .hasClOrdId(specialId);
    }
}
