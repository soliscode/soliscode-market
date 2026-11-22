/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf.alloc;

import java.util.List;
import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.Side;
import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.matching.ArrayDequePool;
import com.soliscode.market.matching.CancelReplacePriority;
import com.soliscode.market.matching.ClobMatchingEngine;
import com.soliscode.market.matching.CollarReference;
import com.soliscode.market.matching.IcebergDisplayChangePriority;
import com.soliscode.market.matching.IcebergHiddenChangePriority;
import com.soliscode.market.matching.IcebergPriorityMode;
import com.soliscode.market.matching.MarketOrderNoLiquidity;
import com.soliscode.market.matching.MarketOrderPriceProtection;
import com.soliscode.market.matching.OrderEntry;
import com.soliscode.market.matching.OrderEntryPool;
import com.soliscode.market.matching.OrderManager;
import com.soliscode.market.matching.OrderStatePool;
import com.soliscode.market.matching.SelfMatchPrevention;
import com.soliscode.market.matching.SelfMatchPreventionKey;
import com.soliscode.market.matching.StopEntry;
import com.soliscode.market.matching.StopEntryPool;
import com.soliscode.market.matching.StopList;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

/// T-0142 — steady-state order-lifecycle allocation benchmark for the
/// matching hot path (inbound command → `OrderManager.process` →
/// `ClobMatchingEngine`).
///
/// Each invocation runs one complete NEW → FILL → NEW → REPLACE → CANCEL
/// cycle through pre-built command objects with **fixed orderIds**, so the
/// book and the order-state maps return to their starting shape every
/// time: the per-key index buckets, the pre-sized event pools (engine
/// result pool + `OrderManager` event pool, both T-0142), and every other
/// pooled structure reach their high-water marks during warmup and the
/// measured iterations perform no allocation. `HotPathAllocationProfilingIT`
/// drives this class under the JMH `gc` profiler and asserts
/// `gc.alloc.rate.norm < 1 B/op` (the operational zero-allocation gate,
/// TC-1 / anti-pattern #1).
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 3, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(value = 1)
public class OrderLifecycleAllocationBenchmark {

    private static final long PRICE = 100_0000L;

    private OrderManager orderManager = newOrderManager();
    private ClobMatchingEngine engine = newEngine();

    private final MutableMatchingCommand newRestingBuy = new MutableMatchingCommand();
    private final MutableMatchingCommand newAggressiveSell = new MutableMatchingCommand();
    private final MutableMatchingCommand newWorkingBuy = new MutableMatchingCommand();
    private final MutableMatchingCommand replaceWorkingBuy = new MutableMatchingCommand();
    private final MutableMatchingCommand cancelWorkingBuy = new MutableMatchingCommand();

    /// Creates an empty benchmark instance; JMH invokes `@Setup` after
    /// construction.
    public OrderLifecycleAllocationBenchmark() {
        // intentionally empty
    }

    /// Builds the matching stack and the five reusable lifecycle commands.
    @Setup(Level.Trial)
    public void setUp() {
        orderManager = newOrderManager();
        engine = newEngine();

        populate(newRestingBuy, CommandType.NEW_ORDER, 1L,
                Side.BUY, PRICE, 100L);
        populate(newAggressiveSell, CommandType.NEW_ORDER, 2L,
                Side.SELL, PRICE, 100L);
        populate(newWorkingBuy, CommandType.NEW_ORDER, 3L,
                Side.BUY, PRICE - 1_0000L, 100L);
        populate(replaceWorkingBuy, CommandType.CANCEL_REPLACE, 3L,
                Side.BUY, PRICE - 1_0000L, 50L);
        populate(cancelWorkingBuy, CommandType.CANCEL, 3L,
                Side.BUY, PRICE - 1_0000L, 0L);
    }

    /// One full lifecycle: a resting buy is fully filled by an aggressive
    /// sell; a second buy rests, is quantity-reduced in place (priority-
    /// preserving replace), then cancelled. The book and all order-state
    /// maps are empty again on return. Returns the event count so JMH
    /// cannot dead-code the calls.
    ///
    /// @return total events emitted across the cycle
    @Benchmark
    public int orderLifecycle() {
        int events = 0;
        events += orderManager.process(newRestingBuy, engine).size();
        events += orderManager.process(newAggressiveSell, engine).size();
        events += orderManager.process(newWorkingBuy, engine).size();
        events += orderManager.process(replaceWorkingBuy, engine).size();
        List<MatchingEvent> last = orderManager.process(cancelWorkingBuy, engine);
        events += last.size();
        return events;
    }

    private static void populate(final MutableMatchingCommand cmd, final CommandType type,
                                 final long orderId, final Side side, final long price,
                                 final long quantity) {
        cmd.commandType(type.wireValue())
                .sessionId(1)
                .instrumentId(1)
                .orderId(orderId)
                .side(side.wireValue())
                .orderType(OrderType.LIMIT.wireValue())
                .price(price)
                .quantity(quantity)
                .timeInForce(TimeInForce.DAY.wireValue())
                .clOrdId("");
    }

    private static OrderManager newOrderManager() {
        OrderStatePool statePool = new OrderStatePool(64);
        StopEntryPool stopEntryPool = new StopEntryPool(16);
        @SuppressWarnings("unchecked")
        ArrayDequePool<StopEntry> stopDequePool = new ArrayDequePool<>(16, 4);
        StopList stopList = new StopList(8, 16, stopEntryPool, stopDequePool, 4);
        return new OrderManager(64, statePool, stopList);
    }

    private static ClobMatchingEngine newEngine() {
        OrderEntryPool orderEntryPool = new OrderEntryPool(64);
        @SuppressWarnings("unchecked")
        ArrayDequePool<OrderEntry> orderDequePool = new ArrayDequePool<>(16, 4);
        ClobMatchingEngine e = new ClobMatchingEngine(
                16, 16,
                CancelReplacePriority.PRESERVE_ON_DECREASE,
                IcebergPriorityMode.SAME_PRIORITY,
                IcebergDisplayChangePriority.RESET,
                IcebergHiddenChangePriority.PRESERVE,
                SelfMatchPrevention.NONE, SelfMatchPreventionKey.ACCOUNT,
                MarketOrderNoLiquidity.CANCEL, MarketOrderPriceProtection.NONE,
                0, CollarReference.LAST_TRADE,
                orderEntryPool, orderDequePool);
        // T-0142: pre-size as production wiring does, so measured
        // iterations never grow the result pool.
        e.preSizeResultPool(64);
        return e;
    }
}
