/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.util.List;
import java.util.SplittableRandom;

import org.agrona.collections.LongArrayList;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

/// The spike's order flow.
///
/// [#scripted] exercises every part of the engine whose state the members must agree on: resting
/// and crossing limit orders, icebergs, stops and stop-limits that trigger, an all-or-none order,
/// pegs, cancels and replaces, an intraday auction that collects and uncrosses, and a firm kill
/// switch. [RandomFlow] is a steady, seeded flow of limit orders, cancels, replaces and market
/// orders over every instrument, without allocating per command.
final class SpikeWorkload {

    static final int I1 = 1;
    static final int I2 = 2;

    private SpikeWorkload() {
    }

    /// The scripted part, for instruments 1 and 2. Order ids are below 10 000.
    ///
    /// @return the commands, in order
    static List<MatchingCommand> scripted() {
        return List.of(
                order(101, I1, 0, 100, 10, 1, 1, OrderType.LIMIT),
                order(102, I1, 0, 100, 5, 2, 1, OrderType.LIMIT),
                order(103, I1, 0, 99, 7, 1, 1, OrderType.LIMIT),
                order(105, I1, 0, 98, 4, 4, 2, OrderType.LIMIT),
                order(201, I1, 1, 105, 10, 3, 1, OrderType.LIMIT),
                order(202, I1, 1, 104, 30, 3, 1, OrderType.LIMIT).displayQuantity(5),
                order(203, I1, 1, 104, 4, 5, 1, OrderType.LIMIT),
                order(301, I1, 0, 106, 3, 1, 1, OrderType.STOP).stopPrice(106),
                order(302, I1, 1, 94, 2, 3, 1, OrderType.STOP_LIMIT).stopPrice(95),
                order(401, I1, 0, 103, 50, 2, 1, OrderType.LIMIT).execInstFlags(ExecInstFlags.AON),
                order(501, I1, 0, 1, 5, 1, 1, OrderType.LIMIT).pegType(PegType.BID_PEG.wireValue()),
                order(502, I1, 1, 1, 6, 3, 1, OrderType.LIMIT).pegType(PegType.ASK_PEG.wireValue()),
                order(104, I1, 0, 104, 8, 6, 1, OrderType.LIMIT),
                cancel(103, I1),
                replace(102, I1, 0, 100, 3, 2, 1),
                replace(101, I1, 0, 101, 10, 1, 1),
                order(204, I1, 1, 100, 2, 5, 1, OrderType.LIMIT),
                order(206, I1, 1, 105, 6, 5, 1, OrderType.LIMIT),
                order(107, I1, 0, 106, 9, 6, 1, OrderType.LIMIT),
                order(601, I2, 0, 50, 10, 1, 1, OrderType.LIMIT),
                order(605, I2, 1, 1, 2, 3, 1, OrderType.LIMIT).pegType(PegType.ASK_PEG.wireValue()),
                order(603, I2, 0, 1, 4, 1, 1, OrderType.LIMIT).pegType(PegType.BID_PEG.wireValue()),
                transition(I2, TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING),
                order(602, I2, 1, 49, 6, 3, 1, OrderType.LIMIT),
                order(604, I2, 0, 48, 3, 4, 2, OrderType.LIMIT),
                order(606, I2, 0, 51, 4, 6, 1, OrderType.LIMIT),
                transition(I2, TradingState.CONTINUOUS, AuctionSubPhase.NONE),
                order(607, I2, 1, 50, 3, 5, 1, OrderType.LIMIT),
                new MutableMatchingCommand().commandType(CommandType.KILL_SWITCH_FIRM.wireValue())
                        .instrumentId(-1).firmId(2),
                order(106, I1, 0, 98, 1, 1, 1, OrderType.LIMIT));
    }

    static MutableMatchingCommand order(final long orderId, final int instrumentId, final int side,
            final long price, final long qty, final int accountId, final int firmId, final OrderType type) {
        return new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(instrumentId).orderId(orderId).side(side).orderType(type.wireValue())
                .price(price).quantity(qty).accountId(accountId).firmId(firmId).clOrdId("c" + orderId);
    }

    static MutableMatchingCommand cancel(final long orderId, final int instrumentId) {
        return new MutableMatchingCommand().commandType(CommandType.CANCEL.wireValue()).sessionId(1)
                .instrumentId(instrumentId).orderId(orderId);
    }

    static MutableMatchingCommand replace(final long orderId, final int instrumentId, final int side,
            final long price, final long qty, final int accountId, final int firmId) {
        return order(orderId, instrumentId, side, price, qty, accountId, firmId, OrderType.LIMIT)
                .commandType(CommandType.CANCEL_REPLACE.wireValue());
    }

    static MutableMatchingCommand transition(final int instrumentId, final TradingState state,
            final AuctionSubPhase subPhase) {
        return new MutableMatchingCommand().commandType(CommandType.STATE_TRANSITION.wireValue())
                .instrumentId(instrumentId).quantity(state.wireValue()).displayQuantity(subPhase.wireValue() + 1L);
    }

    /// A seeded flow over instruments 1..n, from order id 10 000 up. One instance writes each
    /// command into the same [MutableMatchingCommand].
    static final class RandomFlow {
        private final SplittableRandom random;
        private final int instruments;
        private final MutableMatchingCommand command = new MutableMatchingCommand();
        private final LongArrayList live = new LongArrayList(1 << 16, -1L);
        private long nextOrderId = 10_000L;

        /// A flow.
        ///
        /// @param seed the seed: the same seed gives the same flow
        /// @param instrumentsArg how many instruments
        RandomFlow(final long seed, final int instrumentsArg) {
            this.random = new SplittableRandom(seed);
            this.instruments = instrumentsArg;
        }

        /// The next command. Valid until the next call.
        ///
        /// @return the command
        MutableMatchingCommand next() {
            int dice = random.nextInt(100);
            if (dice < 15 && !live.isEmpty()) {
                return cancelOrReplace(CommandType.CANCEL);
            }
            if (dice < 25 && !live.isEmpty()) {
                return cancelOrReplace(CommandType.CANCEL_REPLACE);
            }
            long orderId = nextOrderId++;
            int instrument = 1 + (int) (orderId % instruments);
            int side = random.nextInt(2);
            boolean market = dice >= 97;
            long price = side == 0 ? 1_000 - random.nextInt(20) + 8 : 1_000 + random.nextInt(20) - 8;
            command.reset();
            command.commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1).instrumentId(instrument)
                    .orderId(orderId).side(side)
                    .orderType(market ? OrderType.MARKET.wireValue() : OrderType.LIMIT.wireValue())
                    .price(market ? 0L : price).quantity(1 + random.nextInt(10)).accountId(1 + random.nextInt(8))
                    .firmId(1 + random.nextInt(3)).clOrdId("");
            if (!market) {
                if (live.size() >= (1 << 15)) {
                    live.removeAt(0);
                }
                live.addLong(orderId);
            }
            return command;
        }

        private MutableMatchingCommand cancelOrReplace(final CommandType type) {
            int index = random.nextInt(live.size());
            long orderId = live.getLong(index);
            int instrument = 1 + (int) (orderId % instruments);
            command.reset();
            command.commandType(type.wireValue()).sessionId(1).instrumentId(instrument).orderId(orderId).clOrdId("");
            if (type == CommandType.CANCEL) {
                live.fastUnorderedRemove(index);
            } else {
                int side = random.nextInt(2);
                command.side(side).orderType(OrderType.LIMIT.wireValue())
                        .price(side == 0 ? 990 + random.nextInt(10) : 1_001 + random.nextInt(10))
                        .quantity(1 + random.nextInt(10)).accountId(1).firmId(1);
            }
            return command;
        }
    }
}
