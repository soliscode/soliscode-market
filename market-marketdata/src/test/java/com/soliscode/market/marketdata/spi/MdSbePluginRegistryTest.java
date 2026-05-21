package com.soliscode.market.marketdata.spi;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/// Unit tests for {@link MdSbePluginRegistry} — Rule PLG-3 uniqueness,
/// lifecycle ordering, failure isolation (Rule PLG-6).
class MdSbePluginRegistryTest {

    @Test
    void emptyRegistry_startsAndStopsCleanly() {
        MdSbePluginRegistry r = new MdSbePluginRegistry();
        r.start();
        r.stop();
        assertThat(r.formatPlugins()).isEmpty();
    }

    @Test
    void explicitPlugin_isRegisteredAndStartedAndStopped() {
        StubPlugin p = new StubPlugin("test.fmt", 1);
        MdSbePluginRegistry r = new MdSbePluginRegistry(List.of(p), List.of());
        r.start();
        assertThat(p.started.get()).isTrue();
        assertThat(r.lookup("test.fmt", 1)).isSameAs(p);
        assertThat(r.formatPlugins()).hasSize(1);
        r.stop();
        assertThat(p.stopped.get()).isTrue();
    }

    @Test
    void duplicateFormatKey_failsBoot_perRulePLG3() {
        StubPlugin a = new StubPlugin("dup.fmt", 1);
        StubPlugin b = new StubPlugin("dup.fmt", 1);
        assertThatExceptionOfType(MdSbePluginException.class)
                .isThrownBy(() -> new MdSbePluginRegistry(List.of(a, b), List.of()))
                .withMessageContaining("dup.fmt:v1")
                .withMessageContaining("Rule PLG-3");
    }

    @Test
    void distinctSchemaVersions_coexist() {
        StubPlugin v1 = new StubPlugin("evo.fmt", 1);
        StubPlugin v2 = new StubPlugin("evo.fmt", 2);
        MdSbePluginRegistry r = new MdSbePluginRegistry(List.of(v1, v2), List.of());
        assertThat(r.lookup("evo.fmt", 1)).isSameAs(v1);
        assertThat(r.lookup("evo.fmt", 2)).isSameAs(v2);
        assertThat(r.formatPlugins()).containsExactlyInAnyOrder(v1, v2);
    }

    @Test
    void pluginThatFailsToStart_isDroppedFromActiveSet_perRulePLG6() {
        StubPlugin good = new StubPlugin("good.fmt", 1);
        ThrowingStartPlugin bad = new ThrowingStartPlugin("bad.fmt", 1);
        MdSbePluginRegistry r = new MdSbePluginRegistry(List.of(good, bad), List.of());
        r.start();
        assertThat(good.started.get()).isTrue();
        assertThat(r.lookup("good.fmt", 1)).isSameAs(good);
        assertThat(r.lookup("bad.fmt", 1)).isNull();
    }

    @Test
    void lookup_missingKey_returnsNull() {
        MdSbePluginRegistry r = new MdSbePluginRegistry();
        assertThat(r.lookup("not.there", 1)).isNull();
    }

    @Test
    void doubleStart_isIdempotent() {
        StubPlugin p = new StubPlugin("idem.fmt", 1);
        MdSbePluginRegistry r = new MdSbePluginRegistry(List.of(p), List.of());
        r.start();
        r.start();   // second start is a no-op
        assertThat(p.startCount.get()).isEqualTo(1);
    }

    @Test
    void doubleStop_isIdempotent() {
        StubPlugin p = new StubPlugin("idem2.fmt", 1);
        MdSbePluginRegistry r = new MdSbePluginRegistry(List.of(p), List.of());
        r.start();
        r.stop();
        r.stop();   // second stop is a no-op
        assertThat(p.stopCount.get()).isEqualTo(1);
    }

    // --- test stubs ----------------------------------------------------

    private static class StubPlugin implements MdSbeFormatPlugin {
        final String formatId;
        final int version;
        final AtomicBoolean started = new AtomicBoolean(false);
        final AtomicBoolean stopped = new AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicInteger startCount =
                new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger stopCount =
                new java.util.concurrent.atomic.AtomicInteger();

        StubPlugin(final String fmtId, final int ver) {
            this.formatId = fmtId;
            this.version = ver;
        }

        @Override public String formatId() { return formatId; }
        @Override public int schemaVersion() { return version; }
        @Override public List<MdSbeChannelBinding> channels() { return List.of(); }
        @Override public MdSbeInstrumentRouter router() {
            return id -> null;
        }
        @Override public void start() {
            started.set(true);
            startCount.incrementAndGet();
        }
        @Override public void stop() {
            stopped.set(true);
            stopCount.incrementAndGet();
        }
        @Override public void onBookChanged(final BookChanged event) { /* no-op */ }
        @Override public void onBookDelta(final BookDelta event) { /* no-op */ }
        @Override public void onTrade(final MdSbeTrade trade) { /* no-op */ }
        @Override public void onSecurityState(final MdSbeSecurityStateEvent event) { /* no-op */ }
        @Override public void onSystemEvent(final MdSbeSystemEvent event) { /* no-op */ }
    }

    private static final class ThrowingStartPlugin extends StubPlugin {
        ThrowingStartPlugin(final String fmtId, final int ver) {
            super(fmtId, ver);
        }
        @Override public void start() {
            throw new RuntimeException("simulated start failure");
        }
    }
}
