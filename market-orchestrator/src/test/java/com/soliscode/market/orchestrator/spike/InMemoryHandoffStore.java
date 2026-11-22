/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.spike;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import com.soliscode.market.orchestrator.handoff.HandoffRecord;
import com.soliscode.market.orchestrator.handoff.HandoffStore;

/// Spike-scope substitute for [com.soliscode.market.orchestrator.etcd.EtcdHandoffStore].
///
/// Holds the single [HandoffRecord] in an in-process slot guarded by a
/// monitor; the modRevision is a strictly-monotonic counter that
/// increments on every successful write. Mirrors etcd's CAS semantics
/// for the operations the protocol actually uses (read + conditional
/// write); does **not** model etcd lease expiry, watch streams, or any
/// of the operational concerns that the real binding has to handle.
///
/// Used only by the T-0081 spike's `SeqNumFencedHandoffIT`. Production
/// code paths and any test that needs to exercise real etcd semantics
/// must use [com.soliscode.market.orchestrator.etcd.EtcdHandoffStore]
/// against a real etcd brought up via the T-0082 test harness (deferred).
public final class InMemoryHandoffStore implements HandoffStore {

    private final Object lock = new Object();
    private final AtomicLong revisionCounter = new AtomicLong(0);

    private HandoffRecord current;
    private long currentRevision;

    public InMemoryHandoffStore() {
        this.current = null;
        this.currentRevision = 0;
    }

    @Override
    public Optional<RecordWithRevision> read() {
        synchronized (lock) {
            if (current == null) {
                return Optional.empty();
            }
            return Optional.of(new RecordWithRevision(current, currentRevision));
        }
    }

    @Override
    public Optional<Long> compareAndWrite(final HandoffRecord next,
                                            final long expectedModRevision) {
        synchronized (lock) {
            if (current == null && expectedModRevision != 0) {
                return Optional.empty();
            }
            if (current != null && currentRevision != expectedModRevision) {
                return Optional.empty();
            }
            current = next;
            currentRevision = revisionCounter.incrementAndGet();
            return Optional.of(currentRevision);
        }
    }

    @Override
    public void deleteForTest() {
        synchronized (lock) {
            current = null;
            currentRevision = 0;
        }
    }
}
