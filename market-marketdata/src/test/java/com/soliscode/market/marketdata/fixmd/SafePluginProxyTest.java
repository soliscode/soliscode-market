/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.io.InputStream;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin;
import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.api.fixmd.spi.events.IncrementalRefreshEvent;
import com.soliscode.market.marketdata.fixmd.admin.AdminEvent;
import com.soliscode.market.marketdata.fixmd.admin.AdminEventPool;
import com.soliscode.market.marketdata.fixmd.admin.AdminEventQueue;
import com.soliscode.market.marketdata.fixmd.metrics.MdFixMetrics;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

final class SafePluginProxyTest {

    private static final PluginManifest MANIFEST = new PluginManifest(
            "fix.4.4.standard", 1, "FIX.4.4", Optional.empty(), Optional.empty(), 0);

    @Test
    void deliversBodyEncodeResultsOnSuccess() {
        final MdFixFormatPlugin delegate = mock(MdFixFormatPlugin.class);
        when(delegate.encodeIncrementalRefreshBody(any(), any(), anyInt())).thenReturn(42);

        final SafePluginProxy proxy = newProxy(delegate, 3, 1_000_000_000L);
        final IncrementalRefreshEvent ev = mock(IncrementalRefreshEvent.class);

        assertThat(proxy.encodeIncrementalRefreshBody(ev, new byte[64], 0)).isEqualTo(42);
        assertThat(proxy.ringHeadForTest()).isZero();
    }

    @Test
    void returnsZeroAndIncrementsRingOnFailure() {
        final MdFixFormatPlugin delegate = mock(MdFixFormatPlugin.class);
        when(delegate.encodeIncrementalRefreshBody(any(), any(), anyInt()))
                .thenThrow(new RuntimeException("boom"));

        final SafePluginProxy proxy = newProxy(delegate, 3, 1_000_000_000L);
        final IncrementalRefreshEvent ev = mock(IncrementalRefreshEvent.class);
        when(ev.instrumentId()).thenReturn(99);

        assertThat(proxy.encodeIncrementalRefreshBody(ev, new byte[64], 0)).isZero();
        assertThat(proxy.ringHeadForTest()).isEqualTo(1);
        assertThat(proxy.suppressedForTest()).isFalse();
    }

    @Test
    void emitsAdminEventAndSuppressesAfterThreshold() {
        final MdFixFormatPlugin delegate = mock(MdFixFormatPlugin.class);
        when(delegate.encodeIncrementalRefreshBody(any(), any(), anyInt()))
                .thenThrow(new RuntimeException("boom"));

        final AdminEventQueue queue = new AdminEventQueue(8);
        final AdminEventPool pool = new AdminEventPool(2);
        final SafePluginProxy proxy = newProxy(delegate, 3, 1_000_000_000L, queue, pool);

        final IncrementalRefreshEvent ev = mock(IncrementalRefreshEvent.class);
        when(ev.instrumentId()).thenReturn(7);

        proxy.encodeIncrementalRefreshBody(ev, new byte[64], 0);
        proxy.encodeIncrementalRefreshBody(ev, new byte[64], 0);
        proxy.encodeIncrementalRefreshBody(ev, new byte[64], 0);

        assertThat(proxy.suppressedForTest()).isTrue();
        final AdminEvent drained = queue.poll();
        assertThat(drained).isNotNull();
        assertThat(drained.formatId()).isEqualTo("fix.4.4.standard");
        assertThat(drained.lastEventType()).isEqualTo("encodeIncrementalRefreshBody");
        assertThat(drained.lastInstrumentId()).isEqualTo(7);
        assertThat(drained.errorCount()).isEqualTo(3L);

        proxy.encodeIncrementalRefreshBody(ev, new byte[64], 0);
        assertThat(queue.poll()).isNull();
    }

    @Test
    void resumesEmittingAfterRecovery() {
        final MdFixFormatPlugin delegate = mock(MdFixFormatPlugin.class);
        when(delegate.encodeIncrementalRefreshBody(any(), any(), anyInt()))
                .thenThrow(new RuntimeException("boom"))
                .thenThrow(new RuntimeException("boom"))
                .thenThrow(new RuntimeException("boom"))
                .thenReturn(10);

        final AdminEventQueue queue = new AdminEventQueue(8);
        final SafePluginProxy proxy = newProxy(delegate, 3, 1_000_000_000L, queue, new AdminEventPool(2));
        final IncrementalRefreshEvent ev = mock(IncrementalRefreshEvent.class);

        proxy.encodeIncrementalRefreshBody(ev, new byte[64], 0);
        proxy.encodeIncrementalRefreshBody(ev, new byte[64], 0);
        proxy.encodeIncrementalRefreshBody(ev, new byte[64], 0);
        assertThat(queue.poll()).isNotNull();

        assertThat(proxy.encodeIncrementalRefreshBody(ev, new byte[64], 0)).isEqualTo(10);
        assertThat(proxy.suppressedForTest()).isFalse();
    }

    @Test
    void parseDialectMdReqExtensionsReturnsNullAndCountsOnFailure() {
        final MdFixFormatPlugin delegate = mock(MdFixFormatPlugin.class);
        when(delegate.parseDialectMdReqExtensions(any(), any()))
                .thenThrow(new RuntimeException("boom"));
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final MdFixMetrics metrics = new MdFixMetrics(registry);
        final SafePluginProxy proxy = newProxy(delegate, 3, 1_000_000_000L,
                new AdminEventQueue(8), new AdminEventPool(2), metrics);

        assertThat(proxy.parseDialectMdReqExtensions(null, null)).isNull();
        assertThat(proxy.ringHeadForTest()).isEqualTo(1);
        assertThat(metrics.errorsCounter("fix.4.4.standard", 1).count()).isEqualTo(1.0d);
    }

    @Test
    void successClearsSuppressFlagAndResetsRing() {
        final MdFixFormatPlugin delegate = mock(MdFixFormatPlugin.class);
        when(delegate.encodeIncrementalRefreshBody(any(), any(), anyInt()))
                .thenThrow(new RuntimeException("boom"))
                .thenThrow(new RuntimeException("boom"))
                .thenThrow(new RuntimeException("boom"))
                .thenReturn(5)
                .thenThrow(new RuntimeException("boom"));

        final AdminEventQueue queue = new AdminEventQueue(8);
        final SafePluginProxy proxy = newProxy(delegate, 3, 1_000_000_000L, queue, new AdminEventPool(4));
        final IncrementalRefreshEvent ev = mock(IncrementalRefreshEvent.class);

        // Three failures within the window → degrade + suppress.
        proxy.encodeIncrementalRefreshBody(ev, new byte[64], 0);
        proxy.encodeIncrementalRefreshBody(ev, new byte[64], 0);
        proxy.encodeIncrementalRefreshBody(ev, new byte[64], 0);
        assertThat(proxy.suppressedForTest()).isTrue();
        assertThat(queue.poll()).isNotNull();

        // A success clears suppression so a future degrade can fire again.
        assertThat(proxy.encodeIncrementalRefreshBody(ev, new byte[64], 0)).isEqualTo(5);
        assertThat(proxy.suppressedForTest()).isFalse();
        // The queue was drained; no new degraded event was emitted by the success.
        assertThat(queue.poll()).isNull();
    }

    @Test
    void failuresSpreadBeyondWindowDoNotDegrade() {
        final MdFixFormatPlugin delegate = mock(MdFixFormatPlugin.class);
        when(delegate.encodeIncrementalRefreshBody(any(), any(), anyInt()))
                .thenThrow(new RuntimeException("boom"));

        final AdminEventQueue queue = new AdminEventQueue(8);
        // A small window relative to the clock's per-call advance: the oldest
        // failure ages out of the window before the threshold is reached.
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final MdFixMetrics metrics = new MdFixMetrics(registry);
        when(delegate.manifest()).thenReturn(MANIFEST);
        final SafePluginProxy proxy = new SafePluginProxy(delegate, MANIFEST, 3,
                /*windowNanos=*/1L, metrics, queue, new AdminEventPool(2),
                new BigStepClock());
        final IncrementalRefreshEvent ev = mock(IncrementalRefreshEvent.class);

        proxy.encodeIncrementalRefreshBody(ev, new byte[64], 0);
        proxy.encodeIncrementalRefreshBody(ev, new byte[64], 0);
        proxy.encodeIncrementalRefreshBody(ev, new byte[64], 0);

        // (now - oldest) > windowNanos → no degrade, no suppression, no event.
        assertThat(proxy.suppressedForTest()).isFalse();
        assertThat(queue.poll()).isNull();
        assertThat(metrics.degradedCounter("fix.4.4.standard", 1).count()).isZero();
    }

    private static SafePluginProxy newProxy(
            final MdFixFormatPlugin delegate, final int consecutive, final long windowNanos) {
        return newProxy(delegate, consecutive, windowNanos, new AdminEventQueue(8), new AdminEventPool(2));
    }

    private static SafePluginProxy newProxy(
            final MdFixFormatPlugin delegate, final int consecutive, final long windowNanos,
            final AdminEventQueue queue, final AdminEventPool pool) {
        return newProxy(delegate, consecutive, windowNanos, queue, pool,
                new MdFixMetrics(new SimpleMeterRegistry()));
    }

    private static SafePluginProxy newProxy(
            final MdFixFormatPlugin delegate, final int consecutive, final long windowNanos,
            final AdminEventQueue queue, final AdminEventPool pool, final MdFixMetrics metrics) {
        when(delegate.manifest()).thenReturn(MANIFEST);
        when(stubDictionarySource(delegate)).thenReturn(null);
        final TickingClock clock = new TickingClock();
        return new SafePluginProxy(delegate, MANIFEST, consecutive, windowNanos,
                metrics, queue, pool, clock);
    }

    @SuppressWarnings("unchecked")
    private static <T> T stubDictionarySource(final MdFixFormatPlugin delegate) {
        try {
            return (T) delegate.dictionarySource();
        } catch (final Exception ignored) {
            return (T) (InputStream) null;
        }
    }

    private static final class TickingClock implements SafePluginProxy.TimeSource {
        private long now;

        @Override
        public long nowNanos() {
            now += 1_000L;
            return now;
        }
    }

    /// Advances by a large step each call so the oldest failure in the ring is
    /// always older than a tiny sliding window — exercising the
    /// failures-spread-beyond-window branch.
    private static final class BigStepClock implements SafePluginProxy.TimeSource {
        private long now;

        @Override
        public long nowNanos() {
            now += 1_000_000L;
            return now;
        }
    }
}
