/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.Session;
import com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin;
import com.soliscode.market.api.fixmd.spi.MdRejectReason;
import com.soliscode.market.api.fixmd.spi.MdRequestView;
import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.api.fixmd.spi.StartupContext;
import com.soliscode.market.api.fixmd.spi.events.IncrementalRefreshEvent;
import com.soliscode.market.api.fixmd.spi.events.SecurityStatusEvent;
import com.soliscode.market.api.fixmd.spi.events.SnapshotEvent;
import com.soliscode.market.api.fixmd.spi.events.TradePrintEvent;
import com.soliscode.market.api.fixmd.spi.events.TradingSessionStatusEvent;
import com.soliscode.market.marketdata.fixmd.admin.AdminEvent;
import com.soliscode.market.marketdata.fixmd.admin.AdminEventPool;
import com.soliscode.market.marketdata.fixmd.admin.AdminEventQueue;
import com.soliscode.market.marketdata.fixmd.metrics.MdFixMetrics;

import io.micrometer.core.instrument.Counter;

/// Hand-rolled isolation decorator implementing [MdFixFormatPlugin]. Wraps every SPI
/// call in try/catch, counts consecutive failures in a sliding window, and emits
/// `MD-PLUGIN-DEGRADED` admin events through the off-thread admin pipeline when the
/// threshold is reached.
///
/// **Thread safety.** The failure ring is single-writer-per-call-thread; `ringHead`
/// is `volatile`. The `suppressDegradedUntilSuccess` flag is `volatile`. No CAS, no
/// locks — the OBS-2 contract requires only eventual threshold detection, not perfect
/// synchronisation across threads.
///
/// **Allocation.** The body-encode wrappers are allocation-free on the success path;
/// on the catch path the proxy polls one pre-allocated [AdminEvent] from the
/// per-proxy pool, populates with primitive writes, and offers to the shared
/// [AdminEventQueue]. Pool exhaustion drops the admin event — the metric counters
/// still tick.
public final class SafePluginProxy implements MdFixFormatPlugin {

    private static final int LAST_INSTRUMENT_UNKNOWN = -1;

    private final Logger log = LoggerFactory.getLogger(SafePluginProxy.class);

    private final MdFixFormatPlugin delegate;
    private final PluginManifest manifest;
    private final long[] failureTimestamps;
    private final int consecutiveFailures;
    private final long windowNanos;
    private final Counter errorsCounter;
    private final Counter degradedCounter;
    private final AdminEventQueue adminQueue;
    private final AdminEventPool adminPool;
    private final TimeSource clock;
    private final byte[] exceptionMessageScratch;
    private final AtomicInteger ringHead = new AtomicInteger();

    private volatile boolean suppressDegradedUntilSuccess;

    /// Wraps a plugin with failure-ring degradation tracking and admin-event
    /// emission.
    ///
    /// @param delegateArg            the wrapped plugin
    /// @param manifestArg            the plugin manifest
    /// @param consecutiveFailuresArg the failure-ring threshold before degrading
    /// @param windowNanosArg         the sliding-window length in nanoseconds
    /// @param metrics                the metrics holder
    /// @param adminQueueArg          the admin-event queue
    /// @param adminPoolArg           the admin-event object pool
    /// @param clockArg               the time source used for the sliding window
    public SafePluginProxy(
            final MdFixFormatPlugin delegateArg,
            final PluginManifest manifestArg,
            final int consecutiveFailuresArg,
            final long windowNanosArg,
            final MdFixMetrics metrics,
            final AdminEventQueue adminQueueArg,
            final AdminEventPool adminPoolArg,
            final TimeSource clockArg) {
        this.delegate = Objects.requireNonNull(delegateArg, "delegate");
        this.manifest = Objects.requireNonNull(manifestArg, "manifest");
        if (consecutiveFailuresArg <= 0) {
            throw new IllegalArgumentException("consecutiveFailures must be positive: " + consecutiveFailuresArg);
        }
        if (windowNanosArg <= 0L) {
            throw new IllegalArgumentException("windowNanos must be positive: " + windowNanosArg);
        }
        this.consecutiveFailures = consecutiveFailuresArg;
        this.windowNanos = windowNanosArg;
        this.failureTimestamps = new long[consecutiveFailuresArg];
        this.errorsCounter = metrics.errorsCounter(manifestArg.formatId(), manifestArg.schemaVersion());
        this.degradedCounter = metrics.degradedCounter(manifestArg.formatId(), manifestArg.schemaVersion());
        this.adminQueue = Objects.requireNonNull(adminQueueArg, "adminQueue");
        this.adminPool = Objects.requireNonNull(adminPoolArg, "adminPool");
        this.clock = Objects.requireNonNull(clockArg, "clock");
        this.exceptionMessageScratch = new byte[AdminEvent.MAX_MESSAGE_BYTES];
    }

    @Override
    public PluginManifest manifest() {
        return manifest;
    }

    @Override
    public String pluginApiVersion() {
        return delegate.pluginApiVersion();
    }

    @Override
    public InputStream dictionarySource() throws IOException {
        return delegate.dictionarySource();
    }

    @Override
    public void start(final StartupContext ctx) throws Exception {
        delegate.start(ctx);
    }

    @Override
    public void stop() throws Exception {
        try {
            delegate.stop();
        } catch (final Exception ex) {
            log.error("Plugin '{}' threw on stop()", manifest.formatId(), ex);
        }
    }

    @Override
    public int encodeIncrementalRefreshBody(final IncrementalRefreshEvent event,
                                            final byte[] buf, final int offset) {
        try {
            final int n = delegate.encodeIncrementalRefreshBody(event, buf, offset);
            onSuccess();
            return n;
        } catch (final Throwable t) {
            onFailure(t, "encodeIncrementalRefreshBody", event.instrumentId());
            return 0;
        }
    }

    /// Delegates the per-call splice-offset accessor to the underlying
    /// plugin. T-0112 fix: the default SPI implementation returns `-1`
    /// (no-splice), which silently dropped the MDReqID off every 35=W /
    /// 35=X message when the registry wrapped the real plugin in this
    /// proxy. Overriding here forwards the splice point set by the
    /// delegate's most-recent `encodeBody*` call.
    @Override
    public int lastMdReqIdSpliceOffset() {
        return delegate.lastMdReqIdSpliceOffset();
    }

    @Override
    public int encodeSnapshotFullRefreshBody(final SnapshotEvent event,
                                             final byte[] buf, final int offset) {
        try {
            final int n = delegate.encodeSnapshotFullRefreshBody(event, buf, offset);
            onSuccess();
            return n;
        } catch (final Throwable t) {
            onFailure(t, "encodeSnapshotFullRefreshBody", event.instrumentId());
            return 0;
        }
    }

    @Override
    public int encodeTradePrintBody(final TradePrintEvent event,
                                    final byte[] buf, final int offset) {
        try {
            final int n = delegate.encodeTradePrintBody(event, buf, offset);
            onSuccess();
            return n;
        } catch (final Throwable t) {
            onFailure(t, "encodeTradePrintBody", event.instrumentId());
            return 0;
        }
    }

    @Override
    public int encodeSecurityStatusBody(final SecurityStatusEvent event,
                                        final byte[] buf, final int offset) {
        try {
            final int n = delegate.encodeSecurityStatusBody(event, buf, offset);
            onSuccess();
            return n;
        } catch (final Throwable t) {
            onFailure(t, "encodeSecurityStatusBody", event.instrumentId());
            return 0;
        }
    }

    @Override
    public int encodeTradingSessionStatusBody(final TradingSessionStatusEvent event,
                                     final byte[] buf, final int offset) {
        try {
            final int n = delegate.encodeTradingSessionStatusBody(event, buf, offset);
            onSuccess();
            return n;
        } catch (final Throwable t) {
            onFailure(t, "encodeTradingSessionStatusBody", LAST_INSTRUMENT_UNKNOWN);
            return 0;
        }
    }

    @Override
    public @Nullable Object parseDialectMdReqExtensions(final Session session,
                                                        final MdRequestView request) {
        try {
            final Object result = delegate.parseDialectMdReqExtensions(session, request);
            onSuccess();
            return result;
        } catch (final Throwable t) {
            onFailure(t, "parseDialectMdReqExtensions", LAST_INSTRUMENT_UNKNOWN);
            return null;
        }
    }

    @Override
    public int encodeMdRequestReject(final Session session, final MdRejectReason reason,
                                     final CharSequence mdReqId,
                                     final byte[] outBuf, final int outOffset) {
        try {
            final int n = delegate.encodeMdRequestReject(session, reason, mdReqId, outBuf, outOffset);
            onSuccess();
            return n;
        } catch (final Throwable t) {
            onFailure(t, "encodeMdRequestReject", LAST_INSTRUMENT_UNKNOWN);
            return 0;
        }
    }

    private void onSuccess() {
        if (suppressDegradedUntilSuccess) {
            suppressDegradedUntilSuccess = false;
        }
    }

    private void onFailure(final Throwable t, final String eventType, final int instrumentId) {
        errorsCounter.increment();
        final long now = clock.nowNanos();
        final int post = ringHead.incrementAndGet();
        final int idx = Math.floorMod(post - 1, consecutiveFailures);
        failureTimestamps[idx] = now;

        if (suppressDegradedUntilSuccess) {
            return;
        }
        if (post < consecutiveFailures) {
            return;
        }
        final int oldestIdx = Math.floorMod(post, consecutiveFailures);
        final long oldest = failureTimestamps[oldestIdx];
        if (oldest != 0L && (now - oldest) <= windowNanos) {
            suppressDegradedUntilSuccess = true;
            degradedCounter.increment();
            emitDegradedEvent(t, eventType, instrumentId, post, now);
        }
    }

    private void emitDegradedEvent(final Throwable t, final String eventType,
                                   final int instrumentId, final int errorCount,
                                   final long nowNanos) {
        final AdminEvent ev = adminPool.acquire();
        if (ev == null) {
            return;
        }
        final String typeName = t.getClass().getName();
        final String message = t.getMessage() == null ? "" : t.getMessage();
        final byte[] msgBytes = message.getBytes(StandardCharsets.UTF_8);
        final int msgLen = Math.min(msgBytes.length, exceptionMessageScratch.length);
        System.arraycopy(msgBytes, 0, exceptionMessageScratch, 0, msgLen);
        ev.populate(
                manifest.formatId(),
                manifest.schemaVersion(),
                errorCount,
                typeName,
                exceptionMessageScratch,
                msgLen,
                eventType,
                instrumentId,
                nowNanos);
        if (!adminQueue.offer(ev)) {
            adminPool.release(ev);
        }
    }

    /// Returns the current consecutive-failure ring head. Test-only accessor.
    ///
    /// @return monotonic count of failures recorded since proxy construction
    public int ringHeadForTest() {
        return ringHead.get();
    }

    /// Returns the current suppression state. Test-only accessor.
    ///
    /// @return `true` while the degraded-emit signal is being suppressed
    public boolean suppressedForTest() {
        return suppressDegradedUntilSuccess;
    }

    /// Time source abstraction so tests can drive [SafePluginProxy]'s sliding-window
    /// clock independently of `System.nanoTime`.
    @FunctionalInterface
    public interface TimeSource {

        /// Returns a monotonically non-decreasing nanosecond timestamp.
        ///
        /// @return the current nanosecond timestamp
        long nowNanos();
    }
}
