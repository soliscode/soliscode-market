/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0227 — every cancellation the matching engine reports has a leaves quantity of 0: a
/// cancelled order has nothing left open. Several unsolicited-cancel paths used to report the
/// cancelled quantity there, which reached the participant as `LeavesQty (151)` on an
/// `OrdStatus=Canceled` report.
@Tag("unit")
class ClobMatchingEngineCancelLeavesTest {

    private static final int ACCOUNT = 11;
    private static final int FIRM = 100;

    @Test
    @DisplayName("self match cancel both resting order and aggressor both report zero leaves")
    void selfMatchCancelBothRestingOrderAndAggressorBothReportZeroLeaves() {
        ClobMatchingEngine engine = EngineFixtures.engineWithSmp(
                SelfMatchPrevention.CANCEL_BOTH, SelfMatchPreventionKey.ACCOUNT);
        engine.submit(MatchingCommandFixtures.limitBuyWithAccount(1L, 10_000L, 100L, ACCOUNT, FIRM));

        List<MatchingEvent> events = engine.submit(
                MatchingCommandFixtures.limitSellWithAccount(2L, 10_000L, 100L, ACCOUNT, FIRM));

        assertThat(cancelOf(events, 1L).leavesQuantity()).as("resting order, nothing filled").isZero();
        assertThat(cancelOf(events, 2L).leavesQuantity()).as("aggressor").isZero();
    }

    @Test
    @DisplayName("self match cancel resting reports zero leaves for the resting order")
    void selfMatchCancelRestingReportsZeroLeavesForTheRestingOrder() {
        ClobMatchingEngine engine = EngineFixtures.engineWithSmp(
                SelfMatchPrevention.CANCEL_RESTING, SelfMatchPreventionKey.ACCOUNT);
        engine.submit(MatchingCommandFixtures.limitBuyWithAccount(1L, 10_000L, 100L, ACCOUNT, FIRM));

        List<MatchingEvent> events = engine.submit(
                MatchingCommandFixtures.limitSellWithAccount(2L, 10_000L, 100L, ACCOUNT, FIRM));

        assertThat(cancelOf(events, 1L).leavesQuantity()).isZero();
    }

    @Test
    @DisplayName("self match cancel aggressive reports zero leaves for the aggressor")
    void selfMatchCancelAggressiveReportsZeroLeavesForTheAggressor() {
        ClobMatchingEngine engine = EngineFixtures.engineWithSmp(
                SelfMatchPrevention.CANCEL_AGGRESSIVE, SelfMatchPreventionKey.ACCOUNT);
        engine.submit(MatchingCommandFixtures.limitBuyWithAccount(1L, 10_000L, 100L, ACCOUNT, FIRM));

        List<MatchingEvent> events = engine.submit(
                MatchingCommandFixtures.limitSellWithAccount(2L, 10_000L, 100L, ACCOUNT, FIRM));

        assertThat(cancelOf(events, 2L).leavesQuantity()).isZero();
    }

    @Test
    @DisplayName("market order residual after the book is exhausted is cancelled with zero leaves")
    void marketOrderResidualAfterTheBookIsExhaustedIsCancelledWithZeroLeaves() {
        ClobMatchingEngine engine = EngineFixtures.defaultEngine();
        EngineFixtures.restLimitAsk(engine, 1L, 10_000L, 40L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.marketBuy(2L, 100L));

        assertThat(events).anyMatch(e -> e.orderId() == 2L && e.fillQuantity() == 40L);
        assertThat(cancelOf(events, 2L).leavesQuantity()).as("60 unfilled and cancelled").isZero();
    }

    @Test
    @DisplayName("market and ioc orders while matching is off are cancelled with zero leaves")
    void marketAndIocOrdersWhileMatchingIsOffAreCancelledWithZeroLeaves() {
        ClobMatchingEngine engine = EngineFixtures.defaultEngine();
        engine.setMatchingEnabled(false);

        assertThat(cancelOf(engine.submit(MatchingCommandFixtures.marketBuy(1L, 100L)), 1L).leavesQuantity())
                .isZero();
        assertThat(cancelOf(engine.submit(MatchingCommandFixtures.iocBuy(2L, 10_000L, 100L)), 2L).leavesQuantity())
                .isZero();
        assertThat(cancelOf(engine.submit(MatchingCommandFixtures.fokBuy(3L, 10_000L, 100L)), 3L).leavesQuantity())
                .isZero();
    }

    @Test
    @DisplayName("requested cancel reports zero leaves as before")
    void requestedCancelReportsZeroLeavesAsBefore() {
        ClobMatchingEngine engine = EngineFixtures.defaultEngine();
        EngineFixtures.restLimitBid(engine, 1L, 10_000L, 100L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.cancel(1L));

        assertThat(cancelOf(events, 1L).leavesQuantity()).isZero();
    }

    private static MatchingEvent cancelOf(final List<MatchingEvent> events, final long orderId) {
        return events.stream()
                .filter(e -> e.orderId() == orderId && e.execType() == ExecType.CANCELLED.wireValue())
                .findFirst()
                .orElseThrow(() -> new AssertionError("no cancellation for order " + orderId + " in "
                        + events.stream().map(e -> e.orderId() + ":" + e.execType()).toList()));
    }
}
