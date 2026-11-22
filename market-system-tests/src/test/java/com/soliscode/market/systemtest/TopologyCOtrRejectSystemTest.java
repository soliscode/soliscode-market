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

import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.session.RateLimitChecker;
import com.soliscode.market.session.RateLimitKeys;
import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// Topology-C port of `OtrRejectSystemTest`.
///
/// T-0161 (Feature 039): migrated off the boot-time `topology-c-otr-reject`
/// overlay. Runs against the shared `topology-c-primary` context (OTR enabled
/// venue-wide with an unbounded MONITOR ratio) and switches OTR to 1.5 /
/// REJECT **at runtime** on the primary's `SystemConfigService` in
/// `@BeforeEach` — which also propagates the `Double` `otr.max-ratio` to the
/// relay over `AdminBroadcastChannel` (TypeTag.DOUBLE, T-0161). The OTR check
/// itself runs in the primary's session layer. The superclass `@BeforeEach`
/// runs first (resetAll on the primary), bumping the rate-limit generation so
/// each test starts at ratio 0.
@Tag("system")
class TopologyCOtrRejectSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Principal ADMIN =
            new Principal("rest-admin", Set.of("VENUE_OPERATOR"), "test:otr-c");

    @BeforeEach
    void tightenOtr() throws Exception {
        SystemConfigService cfg = primaryContext().getBean(SystemConfigService.class);
        RateLimitKeys keys = primaryContext().getBean(RateLimitKeys.class);
        cfg.set(keys.otrMaxRatio(), 1.5, ADMIN, "TopologyCOtrRejectSystemTest")
                .get(5, TimeUnit.SECONDS);
        cfg.set(keys.otrAction(), RateLimitChecker.OtrAction.REJECT, ADMIN,
                "TopologyCOtrRejectSystemTest").get(5, TimeUnit.SECONDS);
    }

    /// AC-RL-20: OTR in REJECT mode blocks new orders once ratio > 1.5.
    @Test
    @DisplayName("order to trade ratio rejects after breach")
    void orderToTradeRatioRejectsAfterBreach() {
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
    @DisplayName("order to trade ratio does not affect other sessions")
    void orderToTradeRatioDoesNotAffectOtherSessions() {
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
