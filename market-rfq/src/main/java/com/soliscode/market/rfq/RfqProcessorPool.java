/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;

/// Fixed-size pool of pre-allocated `RfqProcessor` instances.
///
/// Bounded by `market.rfq.max-concurrent-rfqs` (default: 1024).
/// If the pool is exhausted, `claim()` returns null and the
/// QuoteRequest is rejected.
///
/// Thread safety: single-threaded access from the RFQ consumer thread.
public class RfqProcessorPool {

    private RfqProcessor[] pool;
    /// T-0309: every processor of the pool, claimed or not.
    private RfqProcessor[] all;
    private int top;
    private final QuoteTypeEnforcer quoteTypeEnforcer;

    /// Creates a pool of pre-allocated processors.
    ///
    /// @param maxConcurrentRfqs pool capacity
    /// @param maxDealers maximum dealers per processor
    /// @param enforcer QuoteType validation policy
    public RfqProcessorPool(final int maxConcurrentRfqs, final int maxDealers,
                            final QuoteTypeEnforcer enforcer) {
        this.pool = new RfqProcessor[maxConcurrentRfqs];
        for (int i = 0; i < maxConcurrentRfqs; i++) {
            pool[i] = new RfqProcessor(maxDealers, enforcer);
        }
        this.all = pool.clone();
        this.top = maxConcurrentRfqs;
        this.quoteTypeEnforcer = enforcer;
    }

    /// ADR 065 (T-0310, section 3): at a start (a run's start command, or one replayed), the pool holds at
    /// least `maxConcurrentRfqs` processors with at least `maxDealers` dealer slots: it grows, and a free
    /// processor with fewer slots is replaced. Never called while trading, so the live path allocates nothing.
    ///
    /// @param maxConcurrentRfqs the run's `market.rfq.max-concurrent-rfqs`
    /// @param maxDealers the run's `market.rfq.max-dealers`
    public void ensureCapacity(final int maxConcurrentRfqs, final int maxDealers) {
        List<RfqProcessor> every = Arrays.asList(all);
        for (int i = 0; i < top; i++) {
            if (maxDealers > 0 && pool[i].dealerCapacity() < maxDealers) {
                RfqProcessor bigger = new RfqProcessor(maxDealers, quoteTypeEnforcer);
                all[every.indexOf(pool[i])] = bigger;
                pool[i] = bigger;
            }
        }
        int grow = maxConcurrentRfqs - all.length;
        if (grow <= 0) {
            return;
        }
        int slots = Math.max(maxDealers, all.length > 0 ? all[0].dealerCapacity() : 1);
        RfqProcessor[] grownAll = Arrays.copyOf(all, maxConcurrentRfqs);
        RfqProcessor[] grownPool = Arrays.copyOf(pool, maxConcurrentRfqs);
        for (int i = all.length; i < maxConcurrentRfqs; i++) {
            RfqProcessor added = new RfqProcessor(slots, quoteTypeEnforcer);
            grownAll[i] = added;
            grownPool[top++] = added;
        }
        this.all = grownAll;
        this.pool = grownPool;
    }

    /// Claims a pre-allocated processor from the pool.
    ///
    /// @return an available processor, or `null` if the pool is exhausted
    public @Nullable RfqProcessor claim() {
        if (top == 0) {
            return null;
        }
        return pool[--top];
    }

    /// Returns the processor to the pool after `reset()` has been called.
    ///
    /// @param processor the processor to return
    public void release(final RfqProcessor processor) {
        pool[top++] = processor;
    }

    /// T-0309: runs `action` on every processor of the pool, claimed or not; for configuration at
    /// start-up.
    ///
    /// @param action what to run
    public void forEach(final Consumer<RfqProcessor> action) {
        for (final RfqProcessor processor : all) {
            action.accept(processor);
        }
    }

    /// ADR 065: the number of processors claimed.
    ///
    /// @return claimed processor count
    public int claimed() {
        return all.length - top;
    }

    /// ADR 066 (T-0614): the processors of the pool, claimed or not.
    ///
    /// @return the pool's size
    public int size() {
        return all.length;
    }

    /// ADR 066: the most dealer slots of a processor of the pool.
    ///
    /// @return the slots
    public int maxDealerCapacity() {
        int slots = 0;
        for (final RfqProcessor processor : all) {
            slots = Math.max(slots, processor.dealerCapacity());
        }
        return slots;
    }

    /// Returns the number of available processors in the pool.
    ///
    /// @return available processor count
    public int available() { return top; }
}
