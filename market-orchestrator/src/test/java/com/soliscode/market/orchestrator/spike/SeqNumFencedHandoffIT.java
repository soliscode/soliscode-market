/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.spike;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.orchestrator.handoff.HandoffStore;
import com.soliscode.market.orchestrator.handoff.SeqNumFencedHandoff;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0081 spike IT — runs N=50 sequence-number-fenced primary↔standby
/// handoffs while a single-threaded driver submits work items
/// continuously, then asserts the four protocol properties:
///
///   1. Exactly-once acceptance — every accepted seq-num appears in
///      exactly one worker's per-worker log.
///   2. Strictly monotonic seq-num across handoff — no item with seq-num
///      ≤ F is accepted by the new primary after it has accepted F+1.
///   3. Sub-50 ms submitter-visible pause — no two consecutive ACCEPTs
///      have a wall-clock gap > 50 ms.
///   4. Atomic lease+fence transition — every handoff record observed
///      across the run has `leaseHolder == primaryId` when the state is
///      STEADY / DRAINING / PROMOTING / COMPLETE, and `null` during
///      AWAITING_REPLAY.
///
/// **Why in-memory and not real etcd.** The spike's load-bearing
/// question is "does the sequence-number-fenced handoff protocol work?"
/// — not "does jetcd's CAS work" (etcd itself has tested that
/// exhaustively). The in-memory store exposes exactly the CAS surface
/// the protocol depends on (read + conditional write against a
/// monotonic revision); it does not model lease expiry, watch streams,
/// or grpc transport. Production code paths use
/// [com.soliscode.market.orchestrator.etcd.EtcdHandoffStore] against a
/// real etcd; that binding will be validated under T-0082's bare-process
/// etcd test harness once it exists.
///
/// The stand-in workers run on separate threads in the same JVM but
/// share **no in-process protocol state** — everything flows through the
/// `HandoffStore` and `WorkerReportStore` interfaces. Disk audit log is
/// the durable record. This preserves the process-boundary discipline
/// noted in T-0081's scope.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SeqNumFencedHandoffIT {

    private static final Logger LOG = LoggerFactory.getLogger(SeqNumFencedHandoffIT.class);

    private static final int N_HANDOFFS = 50;
    private static final long SUBMIT_INTERVAL_NANOS = Duration.ofMillis(5).toNanos();
    private static final long OBSERVER_POLL_NANOS = Duration.ofMillis(1).toNanos();
    private static final Duration PHASE_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration RUN_BUDGET = Duration.ofMinutes(2);
    private static final long MAX_SUBMITTER_GAP_NS = Duration.ofMillis(50).toNanos();

    private @TempDir Path tempDir;

    @Test
    @DisplayName("fifty handoffs properties hold")
    void fiftyHandoffsPropertiesHold() throws Exception {
        InMemoryHandoffStore handoffStore = new InMemoryHandoffStore();
        InMemoryWorkerReportStore reportStore = new InMemoryWorkerReportStore();

        Path w1Log = tempDir.resolve("worker-W1.log");
        Path w2Log = tempDir.resolve("worker-W2.log");

        StandinWorker w1 = new StandinWorker("W1", w1Log, handoffStore, reportStore);
        StandinWorker w2 = new StandinWorker("W2", w2Log, handoffStore, reportStore);

        SeqNumFencedHandoff coordinator = new SeqNumFencedHandoff(handoffStore);
        boolean created = coordinator.initialize("W1", "W2");
        assertThat(created).as("initialize() should create the STEADY record")
            .isTrue();

        AtomicBoolean stopObservers = new AtomicBoolean(false);
        Thread w1Observer = new Thread(
            () -> w1.runObserverLoop(OBSERVER_POLL_NANOS, stopObservers),
            "standin-W1-observer");
        Thread w2Observer = new Thread(
            () -> w2.runObserverLoop(OBSERVER_POLL_NANOS, stopObservers),
            "standin-W2-observer");
        w1Observer.setDaemon(true);
        w2Observer.setDaemon(true);
        w1Observer.start();
        w2Observer.start();

        // Audit observer: every handoff record state we observe during
        // the run, captured at high frequency. Used to validate property
        // (4). Polls the in-memory store directly — no etcd-watch story.
        List<HandoffSnapshot> handoffAudit = Collections.synchronizedList(new ArrayList<>());
        Thread auditObserver = new Thread(() -> {
            long lastEpochSeen = -1;
            while (!stopObservers.get()) {
                handoffStore.read().ifPresent(rwr -> {
                    handoffAudit.add(new HandoffSnapshot(
                        rwr.record().epoch(),
                        rwr.record().state().name(),
                        rwr.record().primaryId(),
                        rwr.record().standbyId(),
                        rwr.record().fenceSeqNum(),
                        rwr.record().leaseHolder()));
                });
                LockSupport.parkNanos(OBSERVER_POLL_NANOS);
            }
        }, "handoff-audit-observer");
        auditObserver.setDaemon(true);
        auditObserver.start();

        // Driver: single-threaded submit loop. Reads the current primary
        // from the handoff record and submits monotonically increasing
        // seq-nums. Retries the SAME seq-num if REJECTED (with a fresh
        // primary lookup); only increments after ACCEPTED.
        AtomicBoolean stopDriver = new AtomicBoolean(false);
        AtomicReference<Throwable> driverError = new AtomicReference<>();
        List<Acceptance> acceptances = Collections.synchronizedList(new ArrayList<>());
        Thread driver = new Thread(() -> {
            try {
                long nextSeq = 1;
                long deadline = System.nanoTime() + RUN_BUDGET.toNanos();
                while (!stopDriver.get() && System.nanoTime() < deadline) {
                    StandinWorker current = currentPrimary(
                        handoffStore, w1, w2);
                    if (current == null) {
                        LockSupport.parkNanos(Duration.ofMillis(1).toNanos());
                        continue;
                    }
                    StandinWorker.SubmitResult r = current.submit(nextSeq);
                    if (r == StandinWorker.SubmitResult.ACCEPTED) {
                        acceptances.add(new Acceptance(
                            nextSeq, current.workerId(), System.nanoTime()));
                        nextSeq++;
                        LockSupport.parkNanos(SUBMIT_INTERVAL_NANOS);
                    } else {
                        LockSupport.parkNanos(Duration.ofMillis(1).toNanos());
                    }
                }
            } catch (final Throwable t) {
                driverError.set(t);
            }
        }, "submit-driver");
        driver.setDaemon(true);
        driver.start();

        for (int i = 0; i < N_HANDOFFS; i++) {
            coordinator.runOneHandoff(reportStore, PHASE_TIMEOUT);
            LockSupport.parkNanos(Duration.ofMillis(50).toNanos());
        }

        LockSupport.parkNanos(Duration.ofMillis(200).toNanos());
        stopDriver.set(true);
        driver.join(Duration.ofSeconds(5).toMillis());
        stopObservers.set(true);
        w1Observer.join(Duration.ofSeconds(2).toMillis());
        w2Observer.join(Duration.ofSeconds(2).toMillis());
        auditObserver.join(Duration.ofSeconds(2).toMillis());

        if (driverError.get() != null) {
            throw new AssertionError("driver thread failed", driverError.get());
        }

        // ---------- Property assertions ----------
        List<Long> w1AcceptedFromLog = readLog(w1Log);
        List<Long> w2AcceptedFromLog = readLog(w2Log);

        assertExactlyOnce(w1AcceptedFromLog, w2AcceptedFromLog, acceptances);
        assertMonotonicAcrossHandoff(acceptances);
        long maxGapNs = assertSubmitterPauseUnder(acceptances, MAX_SUBMITTER_GAP_NS);
        assertLeaseFenceConsistency(handoffAudit);

        LOG.info("{}", String.format(
            "[T-0081] %d handoffs, %d acceptances, max submitter gap = %.2f ms (limit %.0f ms)",
            N_HANDOFFS, acceptances.size(),
            maxGapNs / 1_000_000.0,
            MAX_SUBMITTER_GAP_NS / 1_000_000.0));
    }

    private static StandinWorker currentPrimary(final HandoffStore handoffStore,
                                                 final StandinWorker w1,
                                                 final StandinWorker w2) {
        return handoffStore.read()
            .map(rwr -> rwr.record().primaryId())
            .map(id -> id.equals(w1.workerId()) ? w1
                : id.equals(w2.workerId()) ? w2 : null)
            .orElse(null);
    }

    private static List<Long> readLog(final Path log) throws IOException {
        if (!Files.exists(log)) {
            return List.of();
        }
        List<Long> out = new ArrayList<>();
        for (final String line : Files.readAllLines(log, StandardCharsets.UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            out.add(Long.parseLong(line.trim()));
        }
        return out;
    }

    private static void assertExactlyOnce(final List<Long> w1Log,
                                            final List<Long> w2Log,
                                            final List<Acceptance> driverAcceptances) {
        Set<Long> w1Set = new HashSet<>(w1Log);
        Set<Long> w2Set = new HashSet<>(w2Log);
        Set<Long> overlap = new HashSet<>(w1Set);
        overlap.retainAll(w2Set);
        assertThat(overlap)
            .as("seq-nums appearing in BOTH workers' logs (double-accept)")
            .isEmpty();

        assertThat(w1Log)
            .as("W1 log should have no duplicates").doesNotHaveDuplicates();
        assertThat(w2Log)
            .as("W2 log should have no duplicates").doesNotHaveDuplicates();

        Set<Long> union = new HashSet<>(w1Set);
        union.addAll(w2Set);
        Set<Long> driverSet = new HashSet<>();
        for (final Acceptance a : driverAcceptances) {
            driverSet.add(a.seqNum);
        }
        assertThat(union)
            .as("driver's accepted seq-nums must match the union of both workers' logs")
            .isEqualTo(driverSet);
    }

    private static void assertMonotonicAcrossHandoff(final List<Acceptance> acceptances) {
        String currentWorker = null;
        long lastSeqFromCurrent = 0;
        for (final Acceptance a : acceptances) {
            if (currentWorker == null) {
                currentWorker = a.acceptingWorker;
                lastSeqFromCurrent = a.seqNum;
                continue;
            }
            if (a.acceptingWorker.equals(currentWorker)) {
                assertThat(a.seqNum)
                    .as("within-worker monotonicity (worker=%s)", currentWorker)
                    .isGreaterThan(lastSeqFromCurrent);
            } else {
                assertThat(a.seqNum)
                    .as("cross-handoff monotonicity (old=%s lastSeq=%d → new=%s firstSeq=%d)",
                        currentWorker, lastSeqFromCurrent, a.acceptingWorker, a.seqNum)
                    .isGreaterThan(lastSeqFromCurrent);
                currentWorker = a.acceptingWorker;
            }
            lastSeqFromCurrent = a.seqNum;
        }
    }

    private static long assertSubmitterPauseUnder(final List<Acceptance> acceptances,
                                                    final long maxGapNs) {
        long maxGap = 0;
        for (int i = 1; i < acceptances.size(); i++) {
            long gap = acceptances.get(i).acceptedAtNs
                - acceptances.get(i - 1).acceptedAtNs;
            if (gap > maxGap) {
                maxGap = gap;
            }
        }
        assertThat(maxGap)
            .as("max submitter-visible pause across the run (ns)")
            .isLessThan(maxGapNs);
        return maxGap;
    }

    private static void assertLeaseFenceConsistency(final List<HandoffSnapshot> snapshots) {
        for (final HandoffSnapshot s : snapshots) {
            switch (s.state) {
                case "STEADY", "COMPLETE", "PROMOTING", "DRAINING" -> {
                    assertThat(s.leaseHolder)
                        .as("lease must be held when state=%s epoch=%d",
                            s.state, s.epoch)
                        .isEqualTo(s.primaryId);
                }
                case "AWAITING_REPLAY" -> {
                    assertThat(s.leaseHolder)
                        .as("lease must be null during AWAITING_REPLAY epoch=%d",
                            s.epoch)
                        .isNull();
                }
                default -> throw new AssertionError("unknown state " + s.state);
            }
        }
    }

    private record Acceptance(long seqNum, String acceptingWorker, long acceptedAtNs) { }

    private record HandoffSnapshot(long epoch, String state, String primaryId,
                                     String standbyId, long fence,
                                     String leaseHolder) { }
}
