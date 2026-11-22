/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.concurrent.ConcurrentHashMap;

import org.jspecify.annotations.Nullable;

/// T-0037 — Per-stage latency instrumentation for `SustainedThroughputIT`.
///
/// Opt-in (gated by the `market.perf.latency-taps` system property). When
/// disabled, every `record(...)` call is a single volatile-boolean read +
/// short-circuit return; HotSpot inlines the no-op once warm. **Off in
/// production.** Intended only for perf-tests and ad-hoc local profiling.
///
/// **Stages.** The six taps decompose round-trip latency into:
///
///   t0  FixTestClient.send                            (captured in test)
///   ↓                                                   network → QFJ acceptor
///   t1  MarketAcceptor.fromApp entry
///   ↓                                                   FIXTranslator + dispatch
///   t2  SessionDispatcher.dispatch (just before enqueue)
///   ↓                                                   inbound SPSC queue
///   t3  InstrumentProcessor.processCommand entry
///   ↓                                                   orderManager.process
///   t4  InstrumentProcessor.processCommand post-process
///   ↓                                                   outbound SPSC queue
///   t5  SessionHandler just before Session.sendToTarget
///   ↓                                                   network → client
///   t6  FixTestClient.fromApp arrival                  (captured in test)
///
/// Correlated by `ClOrdID`. The per-stage histograms reveal which segment
/// dominates the p95/p99 tail.
///
/// Thread-safety: all stage maps are `ConcurrentHashMap`. Writes are
/// `putIfAbsent` so a path that fires more than once for the same
/// `clOrdId` keeps the first sample (the timing of the *first* event in
/// each stage is what matters for round-trip).
public final class LatencyTaps {

    /// Stage 1: inbound timestamp captured as the order arrives from the application.
    public static final int T1_FROM_APP        = 1;
    /// Stage 2: timestamp captured when the command is dispatched to the matching thread.
    public static final int T2_DISPATCH        = 2;
    /// Stage 3: timestamp captured on entry to matching-command processing.
    public static final int T3_PROCESS_ENTRY   = 3;
    /// Stage 4: timestamp captured after matching-command processing completes.
    public static final int T4_PROCESS_POST    = 4;
    /// Stage 5: timestamp captured as the outbound event is sent to its target.
    public static final int T5_SEND_TO_TARGET  = 5;

    /// `true` when `-Dmarket.perf.latency-taps=true`. Read once at class
    /// init; constant after that, so HotSpot can dead-code-eliminate the
    /// recording branches once warm in non-perf builds.
    private static final boolean ENABLED =
            Boolean.getBoolean("market.perf.latency-taps");

    /// Per-stage maps. Indexed by stage number (1..5); slot 0 unused.
    @SuppressWarnings("unchecked")
    private static final ConcurrentHashMap<String, Long>[] STAGES =
            (ConcurrentHashMap<String, Long>[]) new ConcurrentHashMap[6];
    static {
        for (int i = 1; i < STAGES.length; i++) {
            STAGES[i] = new ConcurrentHashMap<>(1024, 0.6f);
        }
    }

    /// T-0097 — Per-`BookChanged`-event emission timestamps, keyed by the
    /// matching-side `bookSeqNo`. Lets a market-data latency IT correlate
    /// the matching-layer emit moment with the FIX `35=X` arrival on the
    /// subscriber side (the `35=X` carries `RptSeq` = `bookSeqNo`).
    /// Separate map from `STAGES` because the key is a `Long` seq number,
    /// not a `ClOrdID` string.
    private static final ConcurrentHashMap<Long, Long> BOOK_CHANGED =
            new ConcurrentHashMap<>(1024, 0.6f);

    private LatencyTaps() {}

    /// Returns `true` when latency-tap instrumentation is enabled. Cheap
    /// — single static-final boolean read.
    ///
    /// @return `true` when latency-tap recording is active
    public static boolean enabled() {
        return ENABLED;
    }

    /// Records `System.nanoTime()` for the given stage + clOrdId pair.
    /// First write wins (subsequent writes for the same key are ignored).
    /// No-op when disabled.
    ///
    /// @param stage one of `T1_FROM_APP`..`T5_SEND_TO_TARGET`
    /// @param clOrdId the order's client identifier
    public static void record(final int stage, final String clOrdId) {
        if (!ENABLED) {
            return;
        }
        recordFirst(STAGES[stage], clOrdId);
    }

    /// Records `System.nanoTime()` for `clOrdId` in one stage's samples unless it already has
    /// one; an order without a ClOrdID is not sampled.
    ///
    /// @param samples the stage's samples
    /// @param clOrdId the order's client identifier
    static void recordFirst(final ConcurrentHashMap<String, Long> samples, final @Nullable String clOrdId) {
        if (clOrdId == null || clOrdId.isEmpty()) {
            return;
        }
        samples.putIfAbsent(clOrdId, System.nanoTime());
    }

    /// Returns the nanosecond timestamp recorded for `(stage, clOrdId)`,
    /// or `null` if no sample was captured. Test-only.
    ///
    /// @param stage one of `T1_FROM_APP`..`T5_SEND_TO_TARGET`
    /// @param clOrdId the order's client identifier
    /// @return the recorded `System.nanoTime()` sample, or `null` if none
    public static @Nullable Long nanos(final int stage, final String clOrdId) {
        if (!ENABLED) {
            return null;
        }
        return STAGES[stage].get(clOrdId);
    }

    /// Records the matching-side `BookChanged` emit timestamp for the
    /// given `(instrumentId, seqNo)` pair. First write wins. No-op when
    /// disabled. T-0097 hook: called from
    /// `InstrumentProcessor.emitBookChangedFallback` and the analogous
    /// `BookDelta` emit site, immediately after the sequence number is
    /// assigned.
    ///
    /// T-0073 — extended from a single-key `seqNo` to a composite key
    /// `(instrumentId, seqNo)`. The matching side's `bookSeqNo` is
    /// per-`InstrumentProcessor`-instance, so two instruments emitting
    /// their respective seqNo=1 would otherwise collide. The composite
    /// key packs `instrumentId` into the high 32 bits and `seqNo` into
    /// the low 32 bits of a `long`.
    ///
    /// @param instrumentId the instrument ID emitting the event
    /// @param bookSeqNo the per-instrument sequence number assigned to the event
    public static void recordBookChanged(final int instrumentId, final long bookSeqNo) {
        if (!ENABLED) {
            return;
        }
        BOOK_CHANGED.putIfAbsent(packKey(instrumentId, bookSeqNo), System.nanoTime());
    }

    /// Returns the nanosecond timestamp recorded for the given
    /// `(instrumentId, seqNo)` pair, or `null` if no sample was
    /// captured. Test-only.
    ///
    /// @param instrumentId the instrument ID
    /// @param bookSeqNo the per-instrument sequence number
    /// @return the recorded nanosecond timestamp, or `null` if absent
    public static @Nullable Long bookChangedNanos(final int instrumentId, final long bookSeqNo) {
        if (!ENABLED) {
            return null;
        }
        return BOOK_CHANGED.get(packKey(instrumentId, bookSeqNo));
    }

    private static long packKey(final int instrumentId, final long bookSeqNo) {
        return ((long) instrumentId << 32) | (bookSeqNo & 0xFFFFFFFFL);
    }

    /// Clears all stage maps. Test-only — call between runs.
    public static void clear() {
        if (!ENABLED) {
            return;
        }
        for (int i = 1; i < STAGES.length; i++) {
            STAGES[i].clear();
        }
        BOOK_CHANGED.clear();
    }
}
