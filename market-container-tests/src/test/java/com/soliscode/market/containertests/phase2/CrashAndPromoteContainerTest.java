/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.containertests.phase2;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import com.soliscode.market.containertests.HaContainerTestBase;
import com.soliscode.market.session.artiogen.builder.NewOrderSingleEncoder;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// Phase 2 HA container test: crash-and-promote scenario.
///
/// Submits a resting order, waits for standby replication, SIGKILLs the primary,
/// awaits standby promotion and FIX reconnect, then verifies the resting order
/// survived by crossing it with an opposing aggressor. Covers AC-CT-08 through
/// AC-CT-11 and AC-CT-17.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CrashAndPromoteContainerTest extends HaContainerTestBase {

    private static final String SYMBOL = "TSLA";
    private static final Duration PROMOTION_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration SYNC_TIMEOUT = Duration.ofSeconds(30);

    @BeforeAll
    static void startContainers() throws Exception {
        startPhase2Containers();
    }

    @BeforeEach
    void resetCaptured() {
        orderEntryClient.clearCaptured();
    }

    @Test
    void sigkillPrimaryStandbyPromotesAndOrderBookSurvives() {
        // 1. Submit resting buy order to primary
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        NewOrderSingleEncoder buy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol(SYMBOL)
                .side('1')
                .orderType('2')
                .quantity("75")
                .price("500")
                .build();
        orderEntryClient.send(buy);
        orderEntryClient.awaitExecReportWithType(buyId, '0', TEST_TIMEOUT);

        // 2. Wait for standby to replicate the resting order (lag drops to 0)
        awaitStandbyLagBelow(0L, SYNC_TIMEOUT);

        // 3. SIGKILL the primary
        triggerPrimaryKill();

        // 4. Standby promotes to primary role
        awaitPromotion(PROMOTION_TIMEOUT);

        // 5. FIX initiator reconnects to the promoted standby's OE acceptor.
        // The primary it was connected to is dead; the standby serves OE on a
        // distinct host-mapped port (no virtual-IP — Path-B / T-0137), so the
        // client must re-point and re-establish the session.
        reconnectOrderEntryClientToStandby();

        // 6. Submit opposing sell — if the resting buy survived promotion, it crosses
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        NewOrderSingleEncoder sell = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol(SYMBOL)
                .side('2')
                .orderType('2')
                .quantity("75")
                .price("500")
                .build();
        orderEntryClient.send(sell);

        // 7. Fill on the sell side proves the resting buy survived
        FixView sellFill = orderEntryClient.awaitExecReportWithType(sellId, 'F', TEST_TIMEOUT);
        assertThat(sellFill).isFill()
                .hasCumQty(new BigDecimal("75"))
                .hasLeavesQty(new BigDecimal("0"))
                .hasFillPrice(new BigDecimal("500"))
                .hasFillQty(new BigDecimal("75"));
    }
}
