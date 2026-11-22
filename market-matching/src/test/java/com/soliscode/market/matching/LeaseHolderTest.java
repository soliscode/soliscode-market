/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.LeaseManager;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0092: `LeaseHolder`'s heartbeat thread acquires the lease when it can, heartbeats it while
/// held, tries again when it is lost, and releases it on close.
@Tag("unit")
class LeaseHolderTest {

    @Test
    @DisplayName("the lease is acquired once free heartbeated while held and acquired again after it is lost")
    void theLeaseIsAcquiredOnceFreeHeartbeatedWhileHeldAndAcquiredAgainAfterItIsLost() {
        ScriptedLease lease = new ScriptedLease();
        AtomicInteger acquisitions = new AtomicInteger();
        LeaseHolder holder = new LeaseHolder(lease, 1L, acquisitions::incrementAndGet);
        try {
            holder.start();

            await(() -> acquisitions.get() == 1);
            assertThat(lease.attempts.get()).as("refused until the third attempt").isGreaterThanOrEqualTo(3);
            assertThat(holder.currentFencingToken()).isEqualTo(7L);
            await(() -> lease.heartbeats.size() >= 2);
            assertThat(lease.heartbeats).as("heartbeats carry the token").containsOnly(7L);

            lease.held = false; // taken over: the next heartbeat finds it lost
            await(() -> acquisitions.get() == 2);
            assertThat(holder.isHeld()).isTrue();
            assertThat(holder.currentFencingToken()).isEqualTo(8L);
        } finally {
            holder.close();
        }
        assertThat(holder.isHeld()).isFalse();
        assertThat(lease.released).containsExactly(8L);
    }

    @Test
    @DisplayName("closing a holder that never acquired the lease releases nothing")
    void closingAHolderThatNeverAcquiredTheLeaseReleasesNothing() {
        ScriptedLease lease = new ScriptedLease();
        lease.refuseAll = true;
        LeaseHolder holder = new LeaseHolder(lease, 1L);
        holder.start();
        await(() -> lease.attempts.get() >= 2);

        holder.close();

        assertThat(holder.isHeld()).isFalse();
        assertThat(lease.released).isEmpty();
    }

    private static void await(final BooleanSupplier condition) {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition not met in 10 s").isLessThan(deadline);
            Thread.onSpinWait();
        }
    }

    /// Refuses the first two attempts, then grants tokens 7, 8, ...; reports itself held until told
    /// otherwise.
    private static final class ScriptedLease implements LeaseManager {
        final AtomicInteger attempts = new AtomicInteger();
        final List<Long> heartbeats = Collections.synchronizedList(new ArrayList<>());
        final List<Long> released = Collections.synchronizedList(new ArrayList<>());
        volatile boolean held;
        volatile boolean refuseAll;
        private long nextToken = 7L;

        @Override
        public long tryAcquire() {
            if (attempts.incrementAndGet() < 3 || refuseAll) {
                return -1L;
            }
            held = true;
            return nextToken++;
        }

        @Override
        public void heartbeat(final long fencingToken) {
            heartbeats.add(fencingToken);
        }

        @Override
        public void release(final long fencingToken) {
            released.add(fencingToken);
        }

        @Override
        public boolean isHeld() {
            return held;
        }

        @Override
        public long currentFencingToken() {
            return nextToken - 1;
        }
    }
}
