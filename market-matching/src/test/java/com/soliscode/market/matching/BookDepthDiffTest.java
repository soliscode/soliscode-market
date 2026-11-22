/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.UpdateAction;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 026: the per-level diff of a side's published depth against its current depth, on the
/// bid side (descending prices) and the ask side (ascending prices).
@Tag("unit")
class BookDepthDiffTest {

    private static final int BID = 0;
    private static final int ASK = 1;

    @Test
    @DisplayName("a bid side diff modifies a changed quantity deletes a gone level and adds a new one in price order")
    void aBidSideDiffModifiesAChangedQuantityDeletesAGoneLevelAndAddsANewOneInPriceOrder() {
        long[] prevPrices = {105, 103, 101};
        long[] prevQtys = {10, 20, 30};
        long[] currPrices = {106, 103, 101};
        long[] currQtys = {5, 25, 30};

        assertThat(BookDepthDiff.countChangedLevels(prevPrices, prevQtys, 3, currPrices, currQtys, 3, BID))
                .isEqualTo(3);
        assertThat(entries(BID, prevPrices, prevQtys, 3, currPrices, currQtys, 3)).containsExactly(
                "ADD 106 5", "DELETE 105 0", "MODIFY 103 25");
    }

    @Test
    @DisplayName("an ask side diff walks prices upwards")
    void anAskSideDiffWalksPricesUpwards() {
        long[] prevPrices = {101, 104};
        long[] prevQtys = {10, 10};
        long[] currPrices = {102, 104};
        long[] currQtys = {7, 10};

        assertThat(BookDepthDiff.countChangedLevels(prevPrices, prevQtys, 2, currPrices, currQtys, 2, ASK))
                .isEqualTo(2);
        assertThat(entries(ASK, prevPrices, prevQtys, 2, currPrices, currQtys, 2)).containsExactly(
                "DELETE 101 0", "ADD 102 7");
    }

    @Test
    @DisplayName("levels past the end of the shorter side are all deletes or all adds")
    void levelsPastTheEndOfTheShorterSideAreAllDeletesOrAllAdds() {
        long[] three = {101, 102, 103};
        long[] qtys = {1, 2, 3};
        long[] one = {101};

        assertThat(BookDepthDiff.countChangedLevels(three, qtys, 3, one, qtys, 1, ASK)).isEqualTo(2);
        assertThat(entries(ASK, three, qtys, 3, one, qtys, 1)).containsExactly("DELETE 102 0", "DELETE 103 0");
        assertThat(BookDepthDiff.countChangedLevels(one, qtys, 1, three, qtys, 3, ASK)).isEqualTo(2);
        assertThat(entries(ASK, one, qtys, 1, three, qtys, 3)).containsExactly("ADD 102 2", "ADD 103 3");
        assertThat(BookDepthDiff.countChangedLevels(three, qtys, 3, three, qtys, 3, ASK)).isZero();
    }

    @Test
    @DisplayName("a price sorts first on the bid side when higher and on the ask side when lower")
    void aPriceSortsFirstOnTheBidSideWhenHigherAndOnTheAskSideWhenLower() {
        assertThat(BookDepthDiff.priceIsBefore(101, 100, BID)).isTrue();
        assertThat(BookDepthDiff.priceIsBefore(100, 101, BID)).isFalse();
        assertThat(BookDepthDiff.priceIsBefore(100, 101, ASK)).isTrue();
        assertThat(BookDepthDiff.priceIsBefore(101, 100, ASK)).isFalse();
    }

    @Test
    @DisplayName("the depth hash changes with any price or quantity and with the count")
    void theDepthHashChangesWithAnyPriceOrQuantityAndWithTheCount() {
        long base = BookDepthDiff.depthHash(new long[] {101, 100}, new long[] {5, 6}, 2);

        assertThat(BookDepthDiff.depthHash(new long[] {101, 100}, new long[] {5, 6}, 2)).isEqualTo(base);
        assertThat(BookDepthDiff.depthHash(new long[] {101, 99}, new long[] {5, 6}, 2)).isNotEqualTo(base);
        assertThat(BookDepthDiff.depthHash(new long[] {101, 100}, new long[] {5, 7}, 2)).isNotEqualTo(base);
        assertThat(BookDepthDiff.depthHash(new long[] {101, 100}, new long[] {5, 6}, 1)).isNotEqualTo(base);
    }

    private static List<String> entries(final int side, final long[] prevPrices, final long[] prevQtys,
            final int prevCount, final long[] currPrices, final long[] currQtys, final int currCount) {
        MutableBookDelta delta = new MutableBookDelta(16, false);
        BookDepthDiff.appendDeltaEntries(delta, side, prevPrices, prevQtys, prevCount, currPrices, currQtys, currCount);
        List<String> out = new ArrayList<>();
        for (int i = 0; i < delta.entryCount(); i++) {
            assertThat(delta.side(i)).isEqualTo(side);
            out.add(action(delta.updateAction(i)) + " " + delta.price(i) + " " + delta.quantity(i));
        }
        return out;
    }

    private static String action(final int wire) {
        for (final UpdateAction action : UpdateAction.values()) {
            if (action.fixWireValue() == wire) {
                return action.name();
            }
        }
        return "?" + wire;
    }
}
