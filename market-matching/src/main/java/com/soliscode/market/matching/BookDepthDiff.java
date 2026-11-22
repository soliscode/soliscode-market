/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import com.soliscode.market.api.UpdateAction;

/// The per-level comparison of an instrument's published depth with its current depth, behind
/// `InstrumentProcessor`'s `BookDelta` and `BookChanged` emission. Each side's depth is a pair of
/// sorted arrays (prices and quantities) and a count; `side` 0 is the bid side (descending
/// price), 1 the ask side (ascending price). Allocation-free.
final class BookDepthDiff {

    private BookDepthDiff() {}

    /// Counts per-level changes between two sorted depth arrays. `side` 0 = bid
    /// (descending price), 1 = ask (ascending price).
    static int countChangedLevels(final long[] prevPrices, final long[] prevQtys, final int prevCount,
                                  final long[] currPrices, final long[] currQtys, final int currCount,
                                  final int side) {
        int i = 0;
        int j = 0;
        int changes = 0;
        while (i < prevCount && j < currCount) {
            long pp = prevPrices[i];
            long cp = currPrices[j];
            if (pp == cp) {
                if (prevQtys[i] != currQtys[j]) {
                    changes++;
                }
                i++;
                j++;
            } else if (priceIsBefore(pp, cp, side)) {
                // prev level not present in curr → DELETE
                changes++;
                i++;
            } else {
                // curr level not present in prev → ADD
                changes++;
                j++;
            }
        }
        changes += (prevCount - i) + (currCount - j);
        return changes;
    }

    /// Appends per-level delta entries for one side to `delta`.
    static void appendDeltaEntries(final MutableBookDelta delta, final int side,
                                   final long[] prevPrices, final long[] prevQtys, final int prevCount,
                                   final long[] currPrices, final long[] currQtys, final int currCount) {
        int i = 0;
        int j = 0;
        while (i < prevCount && j < currCount) {
            long pp = prevPrices[i];
            long cp = currPrices[j];
            if (pp == cp) {
                if (prevQtys[i] != currQtys[j]) {
                    delta.appendEntry(side, UpdateAction.MODIFY, cp, currQtys[j], 0);
                }
                i++;
                j++;
            } else if (priceIsBefore(pp, cp, side)) {
                delta.appendEntry(side, UpdateAction.DELETE, pp, 0L, 0);
                i++;
            } else {
                delta.appendEntry(side, UpdateAction.ADD, cp, currQtys[j], 0);
                j++;
            }
        }
        while (i < prevCount) {
            delta.appendEntry(side, UpdateAction.DELETE, prevPrices[i], 0L, 0);
            i++;
        }
        while (j < currCount) {
            delta.appendEntry(side, UpdateAction.ADD, currPrices[j], currQtys[j], 0);
            j++;
        }
    }

    /// Returns true when `a` sorts earlier than `b` given a side's ordering
    /// (bid descending, ask ascending).
    static boolean priceIsBefore(final long a, final long b, final int side) {
        return side == 0 ? a > b : a < b;
    }

    /// A hash of one side's depth (its prices and quantities, in order), to tell cheaply whether
    /// it changed.
    static long depthHash(final long[] prices, final long[] qtys, final int count) {
        long h = 1L;
        for (int i = 0; i < count; i++) {
            h = h * 31 + prices[i];
            h = h * 31 + qtys[i];
        }
        return h;
    }
}
