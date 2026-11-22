/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Creates and manages the fixed-size pool of matching threads.
///
/// Each thread runs the event loop of one `MatchingShard`, which dispatches commands to the
/// per-instrument processors it owns (T-0202). Only one shard is supported until multi-shard
/// inbound routing exists (T-0203).
///
/// Thread safety: startup/shutdown methods are not thread-safe; call from a
/// single orchestration thread (Spring lifecycle or main thread).
public final class MatchingThreadPool {

    private static final Logger LOG = LoggerFactory.getLogger(MatchingThreadPool.class);

    private final Thread[] threads;
    private final MatchingShard[] shards;
    private final int poolSize;

    /// Creates a matching thread pool.
    ///
    /// @param poolSizeArg number of matching threads to create
    /// @param shardsArg shard loops, one per thread (length must equal `poolSize`)
    public MatchingThreadPool(final int poolSizeArg, final MatchingShard[] shardsArg) {
        if (poolSizeArg <= 0) {
            throw new IllegalArgumentException("poolSize must be positive");
        }
        if (shardsArg.length != poolSizeArg) {
            throw new IllegalArgumentException(
                "shards.length (" + shardsArg.length + ") must equal poolSize (" + poolSizeArg + ")");
        }
        this.poolSize   = poolSizeArg;
        this.shards     = shardsArg;
        this.threads    = new Thread[poolSizeArg];
    }

    /// Starts all matching threads. Each thread runs its `InstrumentProcessor` event loop.
    public void start() {
        for (int i = 0; i < poolSize; i++) {
            final int idx = i;
            threads[i] = new Thread(shards[i], "matching-" + i);
            threads[i].setDaemon(false);
            threads[i].start();
            LOG.info("Started matching thread {} (shard {})", threads[i].getName(), idx);
        }
    }

    /// No-arg stop for Spring `destroyMethod` wiring. Delegates to
    /// `shutdown(5_000)` with a five-second per-thread timeout.
    public void stop() {
        shutdown(5_000);
    }

    /// Signals all threads to stop and waits for them to exit.
    ///
    /// @param timeoutMs maximum wait time per thread in milliseconds
    public void shutdown(final long timeoutMs) {
        for (final MatchingShard shard : shards) {
            if (shard != null) {
                shard.stop();
            }
        }
        for (int i = 0; i < poolSize; i++) {
            if (threads[i] != null) {
                try {
                    threads[i].join(timeoutMs);
                    if (threads[i].isAlive()) {
                        LOG.warn("Matching thread {} did not stop within {}ms", threads[i].getName(), timeoutMs);
                        threads[i].interrupt();
                    }
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    LOG.warn("Interrupted while waiting for matching thread {} to stop",
                            threads[i].getName());
                }
            }
        }
    }
}
