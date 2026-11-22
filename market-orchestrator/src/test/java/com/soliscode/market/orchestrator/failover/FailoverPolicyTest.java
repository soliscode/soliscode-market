/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.failover;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.orchestrator.audit.AuditMirror;
import com.soliscode.market.orchestrator.audit.AuditRecord;
import com.soliscode.market.orchestrator.handoff.SeqNumFencedHandoff;
import com.soliscode.market.orchestrator.handoff.WorkerReport;
import com.soliscode.market.orchestrator.spike.InMemoryHandoffStore;
import com.soliscode.market.orchestrator.spike.InMemoryWorkerReportStore;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [FailoverPolicy] + [ShardFailoverHandler].
///
/// Uses:
///
///   - [FakeLeaseObserver] — fires synthetic lease-loss events on
///     demand without etcd
///   - [InMemoryHandoffStore] (from T-0081 spike) — in-memory CAS store
///     so the handoff protocol runs without etcd
///   - [InMemoryWorkerReportStore] — in-memory worker report visibility
///   - [InMemoryAuditMirror] — captures emitted audit records for
///     assertion
///
/// A scripted "worker" thread plays the role of primary + standby
/// reporting drain / replay / promotion, mirroring the
/// `SeqNumFencedHandoffIT` pattern from T-0081 but simplified for one
/// failover cycle.
class FailoverPolicyTest {

    private FakeLeaseObserver observer;
    private InMemoryHandoffStore handoffStore;
    private InMemoryWorkerReportStore reportStore;
    private InMemoryAuditMirror audit;
    private FailoverRegistry registry;
    private SeqNumFencedHandoff handoff;
    private ShardFailoverHandler handler;
    private FailoverPolicy policy;
    private AtomicBoolean workerStop;

    @BeforeEach
    void setUp() {
        observer = new FakeLeaseObserver();
        handoffStore = new InMemoryHandoffStore();
        reportStore = new InMemoryWorkerReportStore();
        audit = new InMemoryAuditMirror();
        registry = new FailoverRegistry(List.of(
            new ShardFailoverConfig(0,
                "/test/lease/0",
                "/test/handoff/0",
                "W1",
                "W2")));
        handoff = new SeqNumFencedHandoff(handoffStore);
        handler = new ShardFailoverHandler(registry,
            shardId -> handoff,
            reportStore,
            audit,
            Duration.ofSeconds(5));
        policy = new FailoverPolicy(registry, observer, handler);
        workerStop = new AtomicBoolean(false);
    }

    @AfterEach
    void tearDown() {
        workerStop.set(true);
        policy.close();
    }

    @Test
    @DisplayName("lease loss triggers handoff and emits audit")
    void leaseLossTriggersHandoffAndEmitsAudit() throws Exception {
        // Seed worker reports so the handoff protocol can complete.
        // Primary starts having accepted up to seq-num 100; standby is
        // pre-paired and replays as the protocol dictates.
        reportStore.publish("W1", WorkerReport.empty("W1").withLastAccepted(100));
        reportStore.publish("W2", WorkerReport.empty("W2"));

        startWorkerSimulationThreads();

        policy.start();

        // Trigger a lease-loss event
        observer.fireLeaseLost(0);

        // Wait for the failover to land (the policy's executor runs it asynchronously)
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline
                && policy.failoverSuccesses() + policy.failoverFailures() == 0) {
            LockSupport.parkNanos(Duration.ofMillis(20).toNanos());
        }

        assertThat(policy.failoverInvocations()).isEqualTo(1);
        assertThat(policy.failoverSuccesses()).isEqualTo(1);
        assertThat(policy.failoverFailures()).isZero();

        // Audit records: one INITIATED, one COMPLETED
        List<AuditRecord> records = audit.readAll();
        assertThat(records).hasSize(2);
        assertThat(records).extracting(AuditRecord::eventType)
            .containsExactlyInAnyOrder(
                AuditRecord.EventType.FAILOVER_INITIATED,
                AuditRecord.EventType.FAILOVER_COMPLETED);
        AuditRecord completed = records.stream()
            .filter(r -> r.eventType() == AuditRecord.EventType.FAILOVER_COMPLETED)
            .findFirst().orElseThrow();
        assertThat(completed.outcome()).isEqualTo(AuditRecord.Outcome.OK);
        assertThat(completed.preconditionSnapshot()).containsEntry("newPrimary", "W2");

        // Registry should reflect the swap
        ShardFailoverConfig post = registry.get(0).orElseThrow();
        assertThat(post.primaryId()).isEqualTo("W2");
        assertThat(post.standbyId()).isEqualTo("W1");
    }

    /// Background "worker" threads that play the role of primary +
    /// standby in the T-0081 protocol: observing handoff state changes
    /// and reporting drain/replay/promotion as appropriate.
    private void startWorkerSimulationThreads() {
        Thread primary = new Thread(() -> driveWorker("W1", true), "test-primary-W1");
        Thread standby = new Thread(() -> driveWorker("W2", false), "test-standby-W2");
        primary.setDaemon(true);
        standby.setDaemon(true);
        primary.start();
        standby.start();
    }

    private void driveWorker(final String workerId, final boolean isInitialPrimary) {
        // Each worker polls the handoff record; reports drain/replay/
        // first-accept based on whether it is currently the primary or
        // standby per the record.
        while (!workerStop.get()) {
            handoffStore.read().ifPresent(rwr -> {
                var rec = rwr.record();
                WorkerReport mine = reportStore.read(workerId);
                switch (rec.state()) {
                    case DRAINING -> {
                        if (workerId.equals(rec.primaryId()) && !mine.stopped()) {
                            reportStore.publish(workerId, mine.withStopped(true));
                        }
                    }
                    case AWAITING_REPLAY -> {
                        if (workerId.equals(rec.standbyId())
                                && mine.replayedSeqNum() < rec.fenceSeqNum()) {
                            reportStore.publish(workerId,
                                mine.withReplayed(rec.fenceSeqNum()));
                        }
                    }
                    case PROMOTING, COMPLETE -> {
                        if (workerId.equals(rec.primaryId())
                                && mine.firstAcceptedAfterPromotion() < rec.fenceSeqNum() + 1) {
                            reportStore.publish(workerId,
                                mine.withFirstAcceptedAfterPromotion(rec.fenceSeqNum() + 1));
                        }
                    }
                    default -> {
                        // STEADY / no action
                    }
                }
            });
            LockSupport.parkNanos(Duration.ofMillis(2).toNanos());
        }
    }

    /// Fake lease observer that records `subscribe` calls and exposes
    /// [#fireLeaseLost] for tests to inject events synthetically.
    private static final class FakeLeaseObserver implements LeaseObserver {
        private final Map<Integer, Consumer<Integer>> callbacks =
            Collections.synchronizedMap(new HashMap<>());

        @Override
        public void subscribe(final int shardId, final Consumer<Integer> onLeaseLost) {
            callbacks.put(shardId, onLeaseLost);
        }

        void fireLeaseLost(final int shardId) {
            Consumer<Integer> cb = callbacks.get(shardId);
            if (cb != null) {
                cb.accept(shardId);
            }
        }

        @Override
        public void close() {
            callbacks.clear();
        }
    }

    /// Test substitute for [AuditMirror] that just captures records.
    private static final class InMemoryAuditMirror implements AuditMirror {
        private final List<AuditRecord> records =
            Collections.synchronizedList(new ArrayList<>());

        @Override
        public void append(final AuditRecord record) {
            records.add(record);
        }

        @Override
        public List<AuditRecord> readAll() {
            synchronized (records) {
                return List.copyOf(records);
            }
        }
    }
}
