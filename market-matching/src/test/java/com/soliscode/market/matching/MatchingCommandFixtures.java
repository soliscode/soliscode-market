/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

/// Shared fixture builder for `MutableMatchingCommand` instances used in matching tests.
public final class MatchingCommandFixtures {

    private MatchingCommandFixtures() {}

    public static MutableMatchingCommand limitBuy(final long orderId, final long price, final long qty) {
        return new MutableMatchingCommand()
                .commandType(1)   // NEW_ORDER
                .sessionId(1)
                .instrumentId(1)
                .orderId(orderId)
                .side(0)          // BUY
                .orderType(0)     // LIMIT
                .price(price)
                .quantity(qty)
                .accountId(1)
                .firmId(1)
                .clOrdId("BUY-" + orderId);
    }

    public static MutableMatchingCommand limitSell(final long orderId, final long price, final long qty) {
        return new MutableMatchingCommand()
                .commandType(1)
                .sessionId(1)
                .instrumentId(1)
                .orderId(orderId)
                .side(1)          // SELL
                .orderType(0)     // LIMIT
                .price(price)
                .quantity(qty)
                .accountId(2)
                .firmId(1)
                .clOrdId("SELL-" + orderId);
    }

    public static MutableMatchingCommand marketBuy(final long orderId, final long qty) {
        return new MutableMatchingCommand()
                .commandType(1)
                .sessionId(1)
                .instrumentId(1)
                .orderId(orderId)
                .side(0)
                .orderType(1)     // MARKET
                .price(0L)
                .quantity(qty)
                .accountId(1)
                .firmId(1);
    }

    public static MutableMatchingCommand marketSell(final long orderId, final long qty) {
        return new MutableMatchingCommand()
                .commandType(1)
                .sessionId(1)
                .instrumentId(1)
                .orderId(orderId)
                .side(1)
                .orderType(1)     // MARKET
                .price(0L)
                .quantity(qty)
                .accountId(2)
                .firmId(1);
    }

    public static MutableMatchingCommand iocBuy(final long orderId, final long price, final long qty) {
        return new MutableMatchingCommand()
                .commandType(1)
                .sessionId(1)
                .instrumentId(1)
                .orderId(orderId)
                .side(0)
                .orderType(2)     // IOC
                .price(price)
                .quantity(qty)
                .accountId(1)
                .firmId(1);
    }

    public static MutableMatchingCommand fokBuy(final long orderId, final long price, final long qty) {
        return new MutableMatchingCommand()
                .commandType(1)
                .sessionId(1)
                .instrumentId(1)
                .orderId(orderId)
                .side(0)
                .orderType(3)     // FOK
                .price(price)
                .quantity(qty)
                .accountId(1)
                .firmId(1);
    }

    public static MutableMatchingCommand cancel(final long orderId) {
        return new MutableMatchingCommand()
                .commandType(2)   // CANCEL
                .sessionId(1)
                .instrumentId(1)
                .orderId(orderId);
    }

    public static MutableMatchingCommand cancelReplace(final long orderId, final long newPrice, final long newQty) {
        return new MutableMatchingCommand()
                .commandType(3)   // CANCEL_REPLACE
                .sessionId(1)
                .instrumentId(1)
                .orderId(orderId)
                .price(newPrice)
                .quantity(newQty);
    }

    public static MutableMatchingCommand iocSell(final long orderId, final long price, final long qty) {
        return new MutableMatchingCommand()
                .commandType(1)
                .sessionId(1)
                .instrumentId(1)
                .orderId(orderId)
                .side(1)
                .orderType(2)     // IOC
                .price(price)
                .quantity(qty)
                .accountId(2)
                .firmId(1);
    }

    public static MutableMatchingCommand fokSell(final long orderId, final long price, final long qty) {
        return new MutableMatchingCommand()
                .commandType(1)
                .sessionId(1)
                .instrumentId(1)
                .orderId(orderId)
                .side(1)
                .orderType(3)     // FOK
                .price(price)
                .quantity(qty)
                .accountId(2)
                .firmId(1);
    }

    public static MutableMatchingCommand stopBuy(final long orderId, final long stopPrice, final long qty) {
        return new MutableMatchingCommand()
                .commandType(1)
                .sessionId(1)
                .instrumentId(1)
                .orderId(orderId)
                .side(0)
                .orderType(4)     // STOP
                .stopPrice(stopPrice)
                .price(0L)
                .quantity(qty)
                .accountId(1)
                .firmId(1);
    }

    public static MutableMatchingCommand stopLimitBuy(final long orderId, final long stopPrice, final long limitPrice,
                                                      final long qty) {
        return new MutableMatchingCommand()
                .commandType(1)
                .sessionId(1)
                .instrumentId(1)
                .orderId(orderId)
                .side(0)
                .orderType(5)     // STOP_LIMIT
                .stopPrice(stopPrice)
                .price(limitPrice)
                .quantity(qty)
                .accountId(1)
                .firmId(1);
    }

    public static MutableMatchingCommand icebergLimitBuy(final long orderId, final long price, final long qty,
                                                         final long displayQty) {
        return new MutableMatchingCommand()
                .commandType(1)
                .sessionId(1)
                .instrumentId(1)
                .orderId(orderId)
                .side(0)
                .orderType(0)     // LIMIT
                .price(price)
                .quantity(qty)
                .displayQuantity(displayQty)
                .accountId(1)
                .firmId(1);
    }

    public static MutableMatchingCommand minQtyLimitBuy(final long orderId, final long price, final long qty,
                                                        final long minQty) {
        return new MutableMatchingCommand()
                .commandType(1)
                .sessionId(1)
                .instrumentId(1)
                .orderId(orderId)
                .side(0)
                .orderType(0)     // LIMIT
                .price(price)
                .quantity(qty)
                .minQuantity(minQty)
                .accountId(1)
                .firmId(1);
    }

    public static MutableMatchingCommand cancelAll(final int sessionId) {
        return new MutableMatchingCommand()
                .commandType(4)   // CANCEL_ALL
                .sessionId(sessionId)
                .instrumentId(1);
    }

    public static MutableMatchingCommand limitBuyWithAccount(
            final long orderId, final long price, final long qty, final int accountId, final int firmId) {
        return new MutableMatchingCommand()
                .commandType(1)
                .sessionId(1)
                .instrumentId(1)
                .orderId(orderId)
                .side(0)
                .orderType(0)
                .price(price)
                .quantity(qty)
                .accountId(accountId)
                .firmId(firmId);
    }

    public static MutableMatchingCommand limitSellWithAccount(
            final long orderId, final long price, final long qty, final int accountId, final int firmId) {
        return new MutableMatchingCommand()
                .commandType(1)
                .sessionId(1)
                .instrumentId(1)
                .orderId(orderId)
                .side(1)
                .orderType(0)
                .price(price)
                .quantity(qty)
                .accountId(accountId)
                .firmId(firmId);
    }
}
