/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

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

    private final RfqProcessor[] pool;
    /// T-0309: every processor of the pool, claimed or not.
    private final RfqProcessor[] all;
    private int top;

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

    /// Returns the number of available processors in the pool.
    ///
    /// @return available processor count
    public int available() { return top; }
}
