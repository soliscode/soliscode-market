/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.marketdata.MarketDataLeaseHolder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/// T-0121 — lifecycle tests for [MarketDataArtioAcceptor].
///
/// Verifies start/stop is idempotent, the bridge's wake-on-pending
/// callback gets wired so the snapshot-delivery thread reacts to
/// `onSubscribeArtio` enqueues, and the writer pool lifecycle is
/// driven by the acceptor.
final class MarketDataArtioAcceptorTest {

    @Test
    void startStartsWriterPoolAndWiresWakeup() {
        final MdArtioFixWriterPool writerPool = mock(MdArtioFixWriterPool.class);
        final MdFixAcceptorBridge bridge = mock(MdFixAcceptorBridge.class);
        final MarketDataLeaseHolder leaseHolder = newLeaseHolder(true);

        final MarketDataArtioAcceptor acceptor =
                new MarketDataArtioAcceptor(writerPool, bridge, leaseHolder);
        try {
            acceptor.start();

            verify(writerPool).start();
            final ArgumentCaptor<Runnable> wakeupCap = ArgumentCaptor.forClass(Runnable.class);
            verify(bridge).setPendingSnapshotWakeup(wakeupCap.capture());
            assertThat(wakeupCap.getValue()).isNotNull();
        } finally {
            acceptor.stop();
        }
        verify(writerPool).stop();
    }

    @Test
    void startIsIdempotent() {
        final MdArtioFixWriterPool writerPool = mock(MdArtioFixWriterPool.class);
        final MdFixAcceptorBridge bridge = mock(MdFixAcceptorBridge.class);

        final MarketDataArtioAcceptor acceptor = new MarketDataArtioAcceptor(
                writerPool, bridge, newLeaseHolder(true));
        try {
            acceptor.start();
            acceptor.start();
            verify(writerPool, org.mockito.Mockito.times(1)).start();
        } finally {
            acceptor.stop();
        }
    }

    @Test
    void drainPendingDelegatesToBridge() {
        final MdArtioFixWriterPool writerPool = mock(MdArtioFixWriterPool.class);
        final MdFixAcceptorBridge bridge = mock(MdFixAcceptorBridge.class);

        final MarketDataArtioAcceptor acceptor = new MarketDataArtioAcceptor(
                writerPool, bridge, newLeaseHolder(true));
        acceptor.drainPendingEvents();
        acceptor.drainPendingInitialSnapshots();

        verify(bridge, org.mockito.Mockito.times(2)).drainPendingInitialSnapshots();
    }

    private static MarketDataLeaseHolder newLeaseHolder(final boolean held) {
        return new MarketDataLeaseHolder(new StubLeaseManager(held));
    }

    /// Test-only [LeaseManager] that returns a fixed `isHeld()` value.
    private static final class StubLeaseManager implements LeaseManager {
        private final boolean held;

        StubLeaseManager(final boolean heldArg) {
            this.held = heldArg;
        }

        @Override public long tryAcquire() { return held ? 1L : -1L; }
        @Override public void heartbeat(final long fencingToken) { }
        @Override public void release(final long fencingToken) { }
        @Override public boolean isHeld() { return held; }
        @Override public long currentFencingToken() { return 1L; }
    }
}
