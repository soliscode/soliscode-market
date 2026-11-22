/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.handoff;

import java.time.Duration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.orchestrator.spike.InMemoryHandoffStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for [SeqNumFencedHandoff#runOneHandoff] with scripted worker reports: the fenced
/// handoff completes, and each phase whose worker does not report in time fails it, naming why.
@Tag("unit")
class SeqNumFencedHandoffTest {

    private static final Duration SHORT = Duration.ofMillis(20);

    private final InMemoryHandoffStore store = new InMemoryHandoffStore();
    private final SeqNumFencedHandoff handoff = new SeqNumFencedHandoff(store);
    private final ScriptedPoller poller = new ScriptedPoller();

    @BeforeEach
    void setUp() {
        assertThat(handoff.initialize("W1", "W2")).isTrue();
        assertThat(handoff.initialize("W1", "W2")).as("only once").isFalse();
    }

    @Test
    @DisplayName("a handoff whose workers report in time swaps primary and standby, fenced at the old primary's last")
    void aHandoffCompletes() {
        poller.stopped = true;
        poller.lastAccepted = 500L;
        poller.replayed = 500L;
        poller.firstAfterPromotion = 501L;
        assertThat(handoff.runOneHandoff(poller, Duration.ofSeconds(5))).isEqualTo("W2");
        HandoffRecord steady = store.read().orElseThrow().record();
        assertThat(steady.state()).isEqualTo(HandoffState.STEADY);
        assertThat(steady.primaryId()).isEqualTo("W2");
        assertThat(steady.standbyId()).isEqualTo("W1");
        assertThat(steady.fenceSeqNum()).isEqualTo(500L);
    }

    @Test
    @DisplayName("a handoff starts only from STEADY")
    void aHandoffStartsOnlyFromSteady() {
        HandoffStore.RecordWithRevision current = store.read().orElseThrow();
        store.compareAndWrite(new HandoffRecord(current.record().epoch() + 1, HandoffState.DRAINING, "W1", "W2",
            0L, "W1"), current.modRevision());
        assertThatThrownBy(() -> handoff.runOneHandoff(poller, SHORT))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Cannot start handoff from state DRAINING — coordinator may be mid-cycle from a prior run");
    }

    @Test
    @DisplayName("an old primary that does not stop fails the handoff")
    void anOldPrimaryThatDoesNotStopFails() {
        assertThatThrownBy(() -> handoff.runOneHandoff(poller, SHORT))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Old primary W1 did not report stopped within PT0.02S");
        assertThat(store.read().orElseThrow().record().state()).isEqualTo(HandoffState.DRAINING);
    }

    @Test
    @DisplayName("a standby that does not replay to the fence fails the handoff")
    void aStandbyThatDoesNotReplayFails() {
        poller.stopped = true;
        poller.lastAccepted = 500L;
        poller.replayed = 499L;
        assertThatThrownBy(() -> handoff.runOneHandoff(poller, SHORT))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Standby W2 did not replay to fence 500 within PT0.02S (got 499)");
        assertThat(store.read().orElseThrow().record().state()).isEqualTo(HandoffState.AWAITING_REPLAY);
    }

    @Test
    @DisplayName("a new primary that accepts nothing after the fence fails the handoff")
    void aNewPrimaryThatAcceptsNothingFails() {
        poller.stopped = true;
        poller.lastAccepted = 500L;
        poller.replayed = 500L;
        poller.firstAfterPromotion = 500L;
        assertThatThrownBy(() -> handoff.runOneHandoff(poller, SHORT))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("New primary W2 did not accept seq-num ≥ 501 within PT0.02S (got 500)");
        assertThat(store.read().orElseThrow().record().state()).isEqualTo(HandoffState.PROMOTING);
    }

    /// Worker reports a test sets: the old primary's (W1) stop and last accepted number, the
    /// standby's (W2) replay and first number accepted once promoted.
    private static final class ScriptedPoller implements SeqNumFencedHandoff.WorkerReportPoller {
        private volatile boolean stopped;
        private volatile long lastAccepted;
        private volatile long replayed;
        private volatile long firstAfterPromotion;

        @Override
        public long lastAcceptedSeqNum(final String workerId) {
            return "W1".equals(workerId) ? lastAccepted : 0L;
        }

        @Override
        public boolean isStopped(final String workerId) {
            return "W1".equals(workerId) && stopped;
        }

        @Override
        public long replayedSeqNum(final String workerId) {
            return "W2".equals(workerId) ? replayed : 0L;
        }

        @Override
        public long firstAcceptedAfterPromotion(final String workerId) {
            return "W2".equals(workerId) ? firstAfterPromotion : 0L;
        }
    }
}
