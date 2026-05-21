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

    private static SafePluginProxy newProxy(
            final MdFixFormatPlugin delegate, final int consecutive, final long windowNanos) {
        return newProxy(delegate, consecutive, windowNanos, new AdminEventQueue(8), new AdminEventPool(2));
    }

    private static SafePluginProxy newProxy(
            final MdFixFormatPlugin delegate, final int consecutive, final long windowNanos,
            final AdminEventQueue queue, final AdminEventPool pool) {
        when(delegate.manifest()).thenReturn(MANIFEST);
        when(stubDictionarySource(delegate)).thenReturn(null);
        final MdFixMetrics metrics = new MdFixMetrics(new SimpleMeterRegistry());
        final TickingClock clock = new TickingClock();
        return new SafePluginProxy(delegate, MANIFEST, consecutive, windowNanos,
                metrics, queue, pool, clock);
    }

    @SuppressWarnings("unchecked")
    private static <T> T stubDictionarySource(final MdFixFormatPlugin delegate) {
        try {
            return (T) delegate.dictionarySource();
        } catch (Exception ignored) {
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
}
