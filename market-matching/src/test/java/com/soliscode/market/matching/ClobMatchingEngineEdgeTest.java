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
import com.soliscode.market.api.RefusalReason;

import static org.assertj.core.api.Assertions.assertThat;

/// `ClobMatchingEngine` at its edges: the liquidity a dry run sees, a replace on the sell side or
/// with matching off or with no level left for it, the self-match check of a peg reprice, and a
/// book found crossed while matching is on (Rule 10, T-0213).
@Tag("unit")
class ClobMatchingEngineEdgeTest {

    private static final long PX = 10_000L;

    // ---- availableLiquidity ----

    @Test
    @DisplayName("a buy sees the asks up to its limit and a sell the bids down to its limit")
    void aBuySeesTheAsksUpToItsLimitAndASellTheBidsDownToItsLimit() {
        ClobMatchingEngine engine = EngineFixtures.defaultEngine();
        EngineFixtures.restLimitAsk(engine, 1L, PX, 10);
        EngineFixtures.restLimitAsk(engine, 2L, PX + 1, 20);
        EngineFixtures.restLimitBid(engine, 3L, PX - 1, 30);
        EngineFixtures.restLimitBid(engine, 4L, PX - 2, 40);

        assertThat(engine.availableLiquidity(0, PX, 1_000)).as("buy limited at the best ask").isEqualTo(10);
        assertThat(engine.availableLiquidity(0, PX + 1, 1_000)).isEqualTo(30);
        assertThat(engine.availableLiquidity(0, 0, 1_000)).as("a market buy sees every ask").isEqualTo(30);
        assertThat(engine.availableLiquidity(1, PX - 1, 1_000)).as("sell limited at the best bid").isEqualTo(30);
        assertThat(engine.availableLiquidity(1, 0, 1_000)).as("a market sell sees every bid").isEqualTo(70);
        assertThat(engine.availableLiquidity(0, PX + 5, 0)).as("nothing needed, nothing scanned").isZero();
    }

    @Test
    @DisplayName("the scan stops once it has found the quantity asked for")
    void theScanStopsOnceItHasFoundTheQuantityAskedFor() {
        ClobMatchingEngine engine = EngineFixtures.defaultEngine();
        EngineFixtures.restLimitAsk(engine, 1L, PX, 10);
        EngineFixtures.restLimitAsk(engine, 2L, PX, 10);
        EngineFixtures.restLimitAsk(engine, 3L, PX + 1, 10);

        assertThat(engine.availableLiquidity(0, 0, 5)).as("inside the first order").isEqualTo(10);
        assertThat(engine.availableLiquidity(0, 0, 15)).as("inside the first level").isEqualTo(20);
        assertThat(engine.availableLiquidity(0, 0, 20)).as("at the end of the first level").isEqualTo(20);
    }

    // ---- cancel/replace ----

    @Test
    @DisplayName("a sell replace that crosses trades against the bids and rests its residual")
    void aSellReplaceThatCrossesTradesAgainstTheBidsAndRestsItsResidual() {
        ClobMatchingEngine engine = EngineFixtures.defaultEngine();
        EngineFixtures.restLimitBid(engine, 1L, PX, 4);

        List<MatchingEvent> events = List.copyOf(engine.submit(
                MatchingCommandFixtures.cancelReplace(9L, PX, 10).side(1)));

        assertThat(events).filteredOn(e -> e.orderId() == 9L).extracting(MatchingEvent::execType)
                .containsExactly(ExecType.PARTIAL_FILL.wireValue(), ExecType.REPLACE.wireValue());
        assertThat(events).filteredOn(e -> e.execType() == ExecType.REPLACE.wireValue()).singleElement()
                .satisfies(e -> {
                    assertThat(e.leavesQuantity()).isEqualTo(6);
                    assertThat(e.cumulativeQuantity()).isEqualTo(4);
                });
        assertThat(engine.asks().bestPrice()).isEqualTo(PX);
        assertThat(engine.bids().isEmpty()).isTrue();
    }

    @Test
    @DisplayName("a replace with matching off rests even where it crosses")
    void aReplaceWithMatchingOffRestsEvenWhereItCrosses() {
        ClobMatchingEngine engine = EngineFixtures.defaultEngine();
        EngineFixtures.restLimitAsk(engine, 1L, PX, 10);
        engine.setMatchingEnabled(false);

        List<MatchingEvent> events = List.copyOf(engine.submit(MatchingCommandFixtures.cancelReplace(9L, PX + 1, 10)));

        assertThat(events).extracting(MatchingEvent::execType).containsExactly(ExecType.REPLACE.wireValue());
        assertThat(engine.bids().bestPrice()).isEqualTo(PX + 1);
        assertThat(engine.asks().orderCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("a replace the book has no level for is cancelled with the reason")
    void aReplaceTheBookHasNoLevelForIsCancelledWithTheReason() {
        ClobMatchingEngine engine = EngineFixtures.engineWithLevelLimit(1);
        EngineFixtures.restLimitBid(engine, 1L, PX, 10);

        List<MatchingEvent> events = List.copyOf(engine.submit(MatchingCommandFixtures.cancelReplace(9L, PX - 1, 10)));

        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.orderId()).isEqualTo(9L);
            assertThat(e.execType()).isEqualTo(ExecType.CANCELLED.wireValue());
            assertThat(e.refusalReason()).isEqualTo(RefusalReason.PRICE_LEVEL_LIMIT.wireValue());
        });
        assertThat(engine.bids().orderCount()).isEqualTo(1);
    }

    // ---- isSmpConflict ----

    @Test
    @DisplayName("a peg reprice conflicts with a contra order of the same account or firm only when SMP is on")
    void aPegRepriceConflictsWithAContraOrderOfTheSameAccountOrFirmOnlyWhenSmpIsOn() {
        OrderEntry contra = new OrderEntry().accountId(5).firmId(7);
        ClobMatchingEngine byAccount = EngineFixtures.engineWithSmp(
                SelfMatchPrevention.CANCEL_AGGRESSIVE, SelfMatchPreventionKey.ACCOUNT);
        ClobMatchingEngine byFirm = EngineFixtures.engineWithSmp(
                SelfMatchPrevention.CANCEL_RESTING, SelfMatchPreventionKey.FIRM);
        ClobMatchingEngine off = EngineFixtures.engineWithSmp(SelfMatchPrevention.NONE, SelfMatchPreventionKey.ACCOUNT);

        assertThat(byAccount.isSmpConflict(5, 1, contra)).isTrue();
        assertThat(byAccount.isSmpConflict(6, 7, contra)).isFalse();
        assertThat(byAccount.isSmpConflict(0, 7, new OrderEntry())).as("no account is no conflict").isFalse();
        assertThat(byFirm.isSmpConflict(1, 7, contra)).isTrue();
        assertThat(byFirm.isSmpConflict(5, 8, contra)).isFalse();
        assertThat(off.isSmpConflict(5, 7, contra)).isFalse();
    }

    // ---- a crossed book with matching on ----

    @Test
    @DisplayName("an order left resting in a crossed book is taken out and cancelled as a book invariant breach")
    void anOrderLeftRestingInACrossedBookIsTakenOutAndCancelledAsABookInvariantBreach() {
        ClobMatchingEngine engine = crossedEngine();

        // The engine's events are reused by its next submit: each is checked before the next.
        assertThat(engine.submit(MatchingCommandFixtures.limitSell(5L, PX + 50, 1))).singleElement().satisfies(e -> {
            assertThat(e.orderId()).isEqualTo(5L);
            assertThat(e.execType()).isEqualTo(ExecType.CANCELLED.wireValue());
            assertThat(e.refusalReason()).isEqualTo(RefusalReason.BOOK_INVARIANT.wireValue());
        });
        assertThat(engine.submit(MatchingCommandFixtures.limitBuy(6L, PX - 50, 1))).singleElement().satisfies(e -> {
            assertThat(e.orderId()).isEqualTo(6L);
            assertThat(e.refusalReason()).isEqualTo(RefusalReason.BOOK_INVARIANT.wireValue());
        });
        assertThat(engine.takeBookInvariantBreach()).isTrue();
        assertThat(engine.asks().orderCount()).as("the crossing orders stay; the new ones are gone").isEqualTo(1);
        assertThat(engine.bids().orderCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("a cancel in a crossed book records the breach and changes nothing more")
    void aCancelInACrossedBookRecordsTheBreachAndChangesNothingMore() {
        ClobMatchingEngine engine = crossedEngine();

        List<MatchingEvent> events = List.copyOf(engine.submit(MatchingCommandFixtures.cancel(99L)));

        assertThat(events).extracting(MatchingEvent::orderId).containsExactly(99L);
        assertThat(engine.takeBookInvariantBreach()).isTrue();
        assertThat(engine.takeBookInvariantBreach()).as("taken once").isFalse();
        assertThat(engine.isCrossed()).isTrue();
    }

    /// A bid above an ask, rested while matching was off, then matching on.
    private static ClobMatchingEngine crossedEngine() {
        ClobMatchingEngine engine = EngineFixtures.defaultEngine();
        engine.setMatchingEnabled(false);
        EngineFixtures.restLimitBid(engine, 1L, PX + 10, 10);
        EngineFixtures.restLimitAsk(engine, 2L, PX - 10, 10);
        engine.setMatchingEnabled(true);
        assertThat(engine.isCrossed()).isTrue();
        return engine;
    }
}
