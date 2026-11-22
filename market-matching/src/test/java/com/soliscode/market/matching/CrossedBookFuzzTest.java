/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.Random;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// Property-based fuzz tests for `ClobMatchingEngine`: no crossed book after any command sequence.
/// Covers AC-CLOB-20, AC-ICE-27, NFR N-05.
@Tag("unit")
@Tag("fuzz")
class CrossedBookFuzzTest {

    private static final long SEED = 42L;

    // AC-CLOB-20: no crossed book after random limit orders
    @Test
    @DisplayName("should never cross book when random buy sell limit orders")
    void shouldNeverCrossBookWhenRandomBuySellLimitOrders() {
        ClobMatchingEngine engine = EngineFixtures.defaultEngine();
        Random rng = new Random(SEED);

        for (int i = 0; i < 1000; i++) {
            long orderId = i + 1;
            boolean buy = rng.nextBoolean();
            long price = 9000L + rng.nextInt(2000);
            long qty = 1 + rng.nextInt(200);

            MutableMatchingCommand cmd;
            if (rng.nextInt(10) < 2 && i > 10) {
                // 20% cancel
                cmd = MatchingCommandFixtures.cancel(rng.nextInt(i) + 1);
            } else if (buy) {
                cmd = MatchingCommandFixtures.limitBuy(orderId, price, qty);
            } else {
                cmd = MatchingCommandFixtures.limitSell(orderId, price, qty);
            }

            // submit should not throw IllegalStateException (crossed book)
            engine.submit(cmd);

            // Verify invariant: bestBid < bestAsk or either side empty
            assertBookNotCrossed(engine);
        }
    }

    // AC-CLOB-20: no crossed book with market and IOC orders mixed
    @Test
    @DisplayName("should never cross book when market orders interleaved")
    void shouldNeverCrossBookWhenMarketOrdersInterleaved() {
        ClobMatchingEngine engine = EngineFixtures.defaultEngine();
        Random rng = new Random(SEED + 1);

        for (int i = 0; i < 1000; i++) {
            long orderId = i + 1;
            int choice = rng.nextInt(5);
            long price = 9500L + rng.nextInt(1000);
            long qty = 1 + rng.nextInt(100);

            MutableMatchingCommand cmd = switch (choice) {
                case 0 -> MatchingCommandFixtures.limitBuy(orderId, price, qty);
                case 1 -> MatchingCommandFixtures.limitSell(orderId, price, qty);
                case 2 -> MatchingCommandFixtures.marketBuy(orderId, qty);
                case 3 -> MatchingCommandFixtures.marketSell(orderId, qty);
                default -> MatchingCommandFixtures.iocBuy(orderId, price, qty);
            };

            engine.submit(cmd);
            assertBookNotCrossed(engine);
        }
    }

    // AC-ICE-27: no crossed book with iceberg orders
    @Test
    @DisplayName("should never cross book when iceberg orders mixed")
    void shouldNeverCrossBookWhenIcebergOrdersMixed() {
        ClobMatchingEngine engine = EngineFixtures.defaultEngine();
        Random rng = new Random(SEED + 2);

        for (int i = 0; i < 500; i++) {
            long orderId = i + 1;
            boolean buy = rng.nextBoolean();
            long price = 9500L + rng.nextInt(1000);
            long qty = 10 + rng.nextInt(200);
            long displayQty = rng.nextBoolean() ? (1 + rng.nextInt((int) qty)) : 0;

            MutableMatchingCommand cmd;
            if (buy) {
                cmd = MatchingCommandFixtures.limitBuy(orderId, price, qty);
                if (displayQty > 0) {
                    cmd.displayQuantity(displayQty);
                }
            } else {
                cmd = MatchingCommandFixtures.limitSell(orderId, price, qty);
                if (displayQty > 0) {
                    cmd.displayQuantity(displayQty);
                }
            }

            engine.submit(cmd);
            assertBookNotCrossed(engine);
        }
    }

    private void assertBookNotCrossed(final ClobMatchingEngine engine) {
        if (!engine.bids().isEmpty() && !engine.asks().isEmpty()) {
            long bestBid = engine.bids().bestPrice();
            long bestAsk = engine.asks().bestPrice();
            assertThat(bestBid).as("bestBid must be < bestAsk").isLessThan(bestAsk);
        }
    }
}
