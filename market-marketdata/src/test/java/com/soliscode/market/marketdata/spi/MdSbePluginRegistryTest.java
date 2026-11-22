/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.spi;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/// Unit tests for {@link MdSbePluginRegistry} — Rule PLG-3 uniqueness,
/// lifecycle ordering, failure isolation (Rule PLG-6).
class MdSbePluginRegistryTest {

    @Test
    @DisplayName("empty registry starts and stops cleanly")
    void emptyRegistryStartsAndStopsCleanly() {
        MdSbePluginRegistry r = new MdSbePluginRegistry();
        r.start();
        r.stop();
        assertThat(r.formatPlugins()).isEmpty();
    }

    @Test
    @DisplayName("explicit plugin is registered and started and stopped")
    void explicitPluginIsRegisteredAndStartedAndStopped() {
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
    @DisplayName("duplicate format key fails boot per rule PLG3")
    void duplicateFormatKeyFailsBootPerRulePLG3() {
        StubPlugin a = new StubPlugin("dup.fmt", 1);
        StubPlugin b = new StubPlugin("dup.fmt", 1);
        assertThatExceptionOfType(MdSbePluginException.class)
                .isThrownBy(() -> new MdSbePluginRegistry(List.of(a, b), List.of()))
                .withMessageContaining("dup.fmt:v1")
                .withMessageContaining("Rule PLG-3");
    }

    @Test
    @DisplayName("distinct schema versions coexist")
    void distinctSchemaVersionsCoexist() {
        StubPlugin v1 = new StubPlugin("evo.fmt", 1);
        StubPlugin v2 = new StubPlugin("evo.fmt", 2);
        MdSbePluginRegistry r = new MdSbePluginRegistry(List.of(v1, v2), List.of());
        assertThat(r.lookup("evo.fmt", 1)).isSameAs(v1);
        assertThat(r.lookup("evo.fmt", 2)).isSameAs(v2);
        assertThat(r.formatPlugins()).containsExactlyInAnyOrder(v1, v2);
    }

    @Test
    @DisplayName("plugin that fails to start is dropped from active set per rule PLG6")
    void pluginThatFailsToStartIsDroppedFromActiveSetPerRulePLG6() {
        StubPlugin good = new StubPlugin("good.fmt", 1);
        ThrowingStartPlugin bad = new ThrowingStartPlugin("bad.fmt", 1);
        MdSbePluginRegistry r = new MdSbePluginRegistry(List.of(good, bad), List.of());
        r.start();
        assertThat(good.started.get()).isTrue();
        assertThat(r.lookup("good.fmt", 1)).isSameAs(good);
        assertThat(r.lookup("bad.fmt", 1)).isNull();
    }

    @Test
    @DisplayName("lookup missing key returns null")
    void lookupMissingKeyReturnsNull() {
        MdSbePluginRegistry r = new MdSbePluginRegistry();
        assertThat(r.lookup("not.there", 1)).isNull();
    }

    @Test
    @DisplayName("double start is idempotent")
    void doubleStartIsIdempotent() {
        StubPlugin p = new StubPlugin("idem.fmt", 1);
        MdSbePluginRegistry r = new MdSbePluginRegistry(List.of(p), List.of());
        r.start();
        r.start();   // second start is a no-op
        assertThat(p.startCount.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("double stop is idempotent")
    void doubleStopIsIdempotent() {
        StubPlugin p = new StubPlugin("idem2.fmt", 1);
        MdSbePluginRegistry r = new MdSbePluginRegistry(List.of(p), List.of());
        r.start();
        r.stop();
        r.stop();   // second stop is a no-op
        assertThat(p.stopCount.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("explicit control planes are registered in order and started and stopped")
    void explicitControlPlanesAreRegisteredInOrderAndStartedAndStopped() {
        StubControlPlane first = new StubControlPlane("cp.first");
        StubControlPlane second = new StubControlPlane("cp.second");
        MdSbePluginRegistry r = new MdSbePluginRegistry(List.of(), List.of(first, second));

        assertThat(r.controlPlanes()).containsExactly(first, second);
        r.start();
        assertThat(first.started.get()).isTrue();
        assertThat(second.started.get()).isTrue();
        r.stop();
        assertThat(first.stopped.get()).isTrue();
        assertThat(second.stopped.get()).isTrue();
    }

    // --- test stubs ----------------------------------------------------

    private static final class StubControlPlane implements MdSbeControlPlane {
        final AtomicBoolean started = new AtomicBoolean(false);
        final AtomicBoolean stopped = new AtomicBoolean(false);
        private final String name;

        StubControlPlane(final String nameArg) {
            this.name = nameArg;
        }

        @Override public String name() { return name; }
        @Override public void start() { started.set(true); }
        @Override public void stop() { stopped.set(true); }
        @Override public List<MdSbeChannelAccess> channelsFor(final String sessionId) { return List.of(); }
        @Override public void deliverSnapshot(final String sessionId, final int instrumentId) { /* no-op */ }
    }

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
