/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.PollIdle;
import com.soliscode.market.marketdata.spi.MdSbeSnapshotProvider;

/// `MdSbeSnapshotProvider` implementation backed by `DepthCacheStore` (T-0104).
///
/// Adapts the per-instrument `DepthCacheEntry` mutated by the
/// MD event pump thread into a `BookChanged` flyweight readable by
/// off-thread callers — `FixControlPlane.deliverSnapshot()` on a QFJ session
/// thread, and the periodic-refresh thread (T-0099 N5).
///
/// **Concurrency: seq-lock retry.** Each `DepthCacheEntry` carries a
/// `volatile int generation` bracketed odd → even by its writer methods. This
/// reader retries until two volatile reads of `generation` return the same
/// even value, guaranteeing the payload reads between them observe a
/// consistent snapshot. With a single writer the retry rate is bounded by
/// the writer's update rate; in practice retries are vanishingly rare.
///
/// **Flyweight reuse.** A per-instance `ReusableBookChanged` is overwritten
/// in place each call. The contract on `MdSbeSnapshotProvider.bookChangedFor` is
/// that the returned reference is valid only until the next call from the
/// same thread, so this class is **not thread-safe by itself**; each caller
/// thread must hold its own instance, or external synchronisation must
/// serialise calls. Production wiring satisfies this — the FIX control plane
/// invokes deliverSnapshot serially on the QFJ session thread, and the
/// periodic-refresh service uses its own dedicated thread (each gets its
/// own adapter bean if both paths are wired separately).
public final class DepthCacheSnapshotProvider implements MdSbeSnapshotProvider {

    /// Default seq-lock retry cap. Each retry is a handful of volatile reads
    /// + an O(depth) array copy (a few µs). Under normal contention the
    /// retry count is 0 or 1; the cap is a defensive bound against a
    /// pathological/stuck writer (e.g., a writer thread halted mid-update
    /// leaves the generation in an odd state forever). 1024 is generous
    /// enough that real contention never trips it, while bounding the
    /// wasted CPU at ~10 ms even at depth=50.
    public static final int DEFAULT_MAX_RETRIES = 1024;

    private static final Logger LOG = LoggerFactory.getLogger(DepthCacheSnapshotProvider.class);

    private final DepthCacheStore store;
    private final ReusableBookChanged flyweight;
    private final int maxRetries;

    /// Creates an adapter over the given store with the default retry cap.
    ///
    /// @param storeArg per-instrument depth state (read-only access here)
    /// @param maxDepthArg the maximum `depth()` across all instruments in
    ///                    the store; flyweight arrays are sized to this
    public DepthCacheSnapshotProvider(final DepthCacheStore storeArg, final int maxDepthArg) {
        this(storeArg, maxDepthArg, DEFAULT_MAX_RETRIES);
    }

    /// Creates an adapter with an explicit retry cap. Intended for tests
    /// that need to exercise the cap-exceeded path; production wiring uses
    /// the two-arg constructor.
    ///
    /// @param storeArg per-instrument depth state
    /// @param maxDepthArg flyweight array size
    /// @param maxRetriesArg seq-lock retry cap; non-positive values are
    ///                      treated as `DEFAULT_MAX_RETRIES`
    public DepthCacheSnapshotProvider(final DepthCacheStore storeArg,
                                       final int maxDepthArg,
                                       final int maxRetriesArg) {
        this.store = storeArg;
        this.flyweight = new ReusableBookChanged(maxDepthArg);
        this.maxRetries = maxRetriesArg > 0 ? maxRetriesArg : DEFAULT_MAX_RETRIES;
    }

    @Override
    public @Nullable BookChanged bookChangedFor(final int instrumentId) {
        DepthCacheEntry entry = store.get(instrumentId);
        if (entry == null) {
            return null;
        }
        if (!flyweight.readFrom(instrumentId, entry, maxRetries)) {
            LOG.warn("DepthCacheSnapshotProvider: seq-lock retry cap ({}) exceeded for "
                    + "instrumentId={} (entry.generation={}). Returning null snapshot. "
                    + "Likely cause: writer thread stalled mid-update or extreme contention.",
                    maxRetries, instrumentId, entry.generation());
            return null;
        }
        return flyweight;
    }

    /// In-place flyweight populated from a `DepthCacheEntry` using a
    /// seq-lock retry loop. Holds pre-allocated price/quantity arrays
    /// sized to the largest instrument depth in the store.
    private static final class ReusableBookChanged implements BookChanged {

        private int instrumentId;
        private long sequenceNumber;
        private int bidLevelCount;
        private int askLevelCount;
        private final long[] bidPrices;
        private final long[] bidQtys;
        private final long[] askPrices;
        private final long[] askQtys;

        ReusableBookChanged(final int maxDepth) {
            this.bidPrices = new long[maxDepth];
            this.bidQtys = new long[maxDepth];
            this.askPrices = new long[maxDepth];
            this.askQtys = new long[maxDepth];
        }

        /// Reads the entry into this flyweight using a bounded seq-lock
        /// retry loop. Returns `true` on success; `false` if the retry cap
        /// was exhausted without observing two agreeing even-`generation`
        /// reads (a "stuck writer" signal — the caller should treat this
        /// as transient unavailability).
        boolean readFrom(final int instrumentIdArg, final DepthCacheEntry entry,
                         final int maxRetries) {
            this.instrumentId = instrumentIdArg;
            for (int attempt = 0; attempt < maxRetries; attempt++) {
                int g1 = entry.generation();
                if ((g1 & 1) != 0) {
                    PollIdle.idle();
                    continue;
                }
                this.sequenceNumber = entry.lastSequenceNumber();
                this.bidLevelCount = entry.bidCount();
                this.askLevelCount = entry.askCount();
                for (int i = 0; i < bidLevelCount; i++) {
                    bidPrices[i] = entry.bidPrice(i);
                    bidQtys[i] = entry.bidQty(i);
                }
                for (int i = 0; i < askLevelCount; i++) {
                    askPrices[i] = entry.askPrice(i);
                    askQtys[i] = entry.askQty(i);
                }
                int g2 = entry.generation();
                if (g1 == g2) {
                    return true;
                }
                PollIdle.idle();
            }
            return false;
        }

        @Override public long sequenceNumber() { return sequenceNumber; }
        @Override public int instrumentId() { return instrumentId; }
        @Override public int bidLevelCount() { return bidLevelCount; }
        @Override public int askLevelCount() { return askLevelCount; }
        @Override public long bidPrice(final int level) { return bidPrices[level]; }
        @Override public long bidQuantity(final int level) { return bidQtys[level]; }
        @Override public long askPrice(final int level) { return askPrices[level]; }
        @Override public long askQuantity(final int level) { return askQtys[level]; }
    }
}
