/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.PostCloseMode;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `PostCloseManager`: TRADE_AT_LAST accept/reject, NO_ENTRY reject.
/// Covers AC-MP-27, AC-MP-28.
@Tag("unit")
class PostCloseManagerTest {

    // AC-MP-28: reject in TRADE_AT_LAST when price does not match closing price
    @Test
    @DisplayName("should reject order when trade at last and price does not match closing")
    void shouldRejectOrderWhenTradeAtLastAndPriceDoesNotMatchClosing() {
        ClosingPriceStore store = new ClosingPriceStore(10);
        store.set(1, 10000L);
        PostCloseManager manager = new PostCloseManager(PostCloseMode.TRADE_AT_LAST, store);

        MutableMatchingCommand order = new MutableMatchingCommand()
                .commandType(1).instrumentId(1).price(9900L).quantity(100L);

        assertThat(manager.validateOrder(order, 1)).isFalse();
    }

    // AC-MP-27: accept in TRADE_AT_LAST when price matches closing price
    @Test
    @DisplayName("should accept order when trade at last and price matches closing")
    void shouldAcceptOrderWhenTradeAtLastAndPriceMatchesClosing() {
        ClosingPriceStore store = new ClosingPriceStore(10);
        store.set(1, 10000L);
        PostCloseManager manager = new PostCloseManager(PostCloseMode.TRADE_AT_LAST, store);

        MutableMatchingCommand order = new MutableMatchingCommand()
                .commandType(1).instrumentId(1).price(10000L).quantity(100L);

        assertThat(manager.validateOrder(order, 1)).isTrue();
    }

    @Test
    @DisplayName("should reject all when no entry mode")
    void shouldRejectAllWhenNoEntryMode() {
        ClosingPriceStore store = new ClosingPriceStore(10);
        PostCloseManager manager = new PostCloseManager(PostCloseMode.NO_ENTRY, store);

        MutableMatchingCommand order = new MutableMatchingCommand()
                .commandType(1).instrumentId(1).price(10000L).quantity(100L);

        assertThat(manager.validateOrder(order, 1)).isFalse();
    }

    @Test
    @DisplayName("should reject order when no closing price recorded")
    void shouldRejectOrderWhenNoClosingPriceRecorded() {
        ClosingPriceStore store = new ClosingPriceStore(10);
        // No closing price set for instrument 1
        PostCloseManager manager = new PostCloseManager(PostCloseMode.TRADE_AT_LAST, store);

        MutableMatchingCommand order = new MutableMatchingCommand()
                .commandType(1).instrumentId(1).price(10000L).quantity(100L);

        assertThat(manager.validateOrder(order, 1)).isFalse();
    }

    @Test
    @DisplayName("should report mode")
    void shouldReportMode() {
        ClosingPriceStore store = new ClosingPriceStore(10);
        PostCloseManager manager = new PostCloseManager(PostCloseMode.TRADE_AT_LAST, store);
        assertThat(manager.mode()).isEqualTo(PostCloseMode.TRADE_AT_LAST);
    }

    @Test
    @DisplayName("should reject order when no entry mode regardless of price")
    void shouldRejectOrderWhenNoEntryModeRegardlessOfPrice() {
        ClosingPriceStore store = new ClosingPriceStore(10);
        store.set(1, 10000L);
        PostCloseManager manager = new PostCloseManager(PostCloseMode.NO_ENTRY, store);

        MutableMatchingCommand order = new MutableMatchingCommand()
                .commandType(1).instrumentId(1).price(10000L).quantity(100L);

        assertThat(manager.validateOrder(order, 1)).isFalse();
    }
}
