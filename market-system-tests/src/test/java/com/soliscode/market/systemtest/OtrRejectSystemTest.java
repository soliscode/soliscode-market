/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.session.RateLimitChecker;
import com.soliscode.market.session.RateLimitKeys;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// System tests for OTR (Order-to-Trade Ratio) REJECT action (Feature 027, AC-RL-20).
///
/// T-0161 (Feature 039): migrated off the boot-time `topology-a-otr-reject`
/// profile. Runs against the shared `topology-a` context (OTR enabled
/// venue-wide with an effectively-unbounded MONITOR ratio) and switches the
/// OTR threshold to 1.5 + action to REJECT **at runtime** via the admin
/// typed-config path in `@BeforeEach`. `TestResetService.resetAll()` (run by
/// the superclass `@BeforeEach`, which executes first) bumps the rate-limit
/// generation, clearing every session's OTR window so each test method
/// starts at ratio 0.
@Tag("system")
class OtrRejectSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Principal ADMIN =
            new Principal("rest-admin", Set.of("VENUE_OPERATOR"), "test:otr");

    /// Runs AFTER the superclass `ensureClients` (resetAll). Tightens OTR to
    /// REJECT once the ratio exceeds 1.5.
    @BeforeEach
    void tightenOtr(final @Autowired SystemConfigService systemConfigService,
                    final @Autowired RateLimitKeys rateLimitKeys) throws Exception {
        systemConfigService.set(rateLimitKeys.otrMaxRatio(), 1.5, ADMIN, "OtrRejectSystemTest")
                .get(5, TimeUnit.SECONDS);
        systemConfigService.set(rateLimitKeys.otrAction(),
                RateLimitChecker.OtrAction.REJECT, ADMIN, "OtrRejectSystemTest")
                .get(5, TimeUnit.SECONDS);
    }

    /// AC-RL-20: OTR monitor in REJECT mode blocks new orders once
    /// ratio > 1.5.
    @Test
    @DisplayName("order to trade ratio rejects after breach")
    void orderToTradeRatioRejectsAfterBreach() {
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

    /// AC-RL-20 variant: once OTR is breached for the primary session, a
    /// different session (ARTIOCLIENT2) can still place orders normally — OTR
    /// monitors are per-session.
    @Test
    @DisplayName("order to trade ratio does not affect other sessions")
    void orderToTradeRatioDoesNotAffectOtherSessions() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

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
                .as("primary session should be rejected by OTR")
                .isEqualTo('8');

        // ARTIOCLIENT2 has its own OTR counter starting at 0.
        String id3 = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id3).symbol("AAPL").side('2').orderType('2')
                .quantity("1").price("91").build(), id3);
        FixView client2Ack = client2.awaitExecReport(id3, TIMEOUT);
        assertThat(client2Ack.getChar(FixTags.EXEC_TYPE))
                .as("ARTIOCLIENT2 should not be affected by the primary session's OTR breach")
                .isEqualTo('0');
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
