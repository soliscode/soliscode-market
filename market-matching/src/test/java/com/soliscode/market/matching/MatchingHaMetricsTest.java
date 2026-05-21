package com.soliscode.market.matching;

import java.nio.ByteBuffer;

import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `MatchingHaMetrics`: counter name constants and claim helpers.
/// Covers AC-MHA-7 (metrics published for HA state).
@Tag("unit")
class MatchingHaMetricsTest {

    private static final int VALUES_LENGTH = 4096 * 64;
    private static final int METADATA_LENGTH = VALUES_LENGTH * 4;

    private CountersManager countersManager;

    @BeforeEach
    void setUp() {
        countersManager = new CountersManager(
                new UnsafeBuffer(ByteBuffer.allocateDirect(METADATA_LENGTH)),
                new UnsafeBuffer(ByteBuffer.allocateDirect(VALUES_LENGTH)));
    }

    @Test
    void should_haveCorrectCounterNameConstants() {
        assertThat(MatchingHaMetrics.LAST_APPLIED_SEQ_NO).isEqualTo("matching.lastAppliedSeqNo");
        assertThat(MatchingHaMetrics.STANDBY_LAG_SEQUENCES).isEqualTo("matching.ha.standby.lag.sequences");
        assertThat(MatchingHaMetrics.STANDBY_LAG_ALERT_TOTAL).isEqualTo("matching.ha.standby.lag.alert.total");
        assertThat(MatchingHaMetrics.HEARTBEAT_MISS_TOTAL).isEqualTo("matching.ha.heartbeat.miss.total");
        assertThat(MatchingHaMetrics.REPLAY_FAILURE_TOTAL).isEqualTo("matching.ha.replay.failure.total");
        assertThat(MatchingHaMetrics.TRIGGERED_PENDING_SUBMITTED_TOTAL)
                .isEqualTo("matching.ha.triggered.pending.submitted.total");
        assertThat(MatchingHaMetrics.EVENT_ROUTING_ACTIVE).isEqualTo("matching.ha.event.routing.active");
    }

    @Test
    void should_claimLastAppliedSeqNo_withProcessorIndex() {
        int slot = MatchingHaMetrics.claimLastAppliedSeqNo(countersManager, 0);
        assertThat(slot).isGreaterThanOrEqualTo(0);

        int slot2 = MatchingHaMetrics.claimLastAppliedSeqNo(countersManager, 1);
        assertThat(slot2).isNotEqualTo(slot);
    }

    @Test
    void should_claimStandbyLagSequences() {
        int slot = MatchingHaMetrics.claimStandbyLagSequences(countersManager);
        assertThat(slot).isGreaterThanOrEqualTo(0);
    }

    @Test
    void should_claimStandbyLagAlertTotal() {
        int slot = MatchingHaMetrics.claimStandbyLagAlertTotal(countersManager);
        assertThat(slot).isGreaterThanOrEqualTo(0);
    }

    @Test
    void should_claimHeartbeatMissTotal() {
        int slot = MatchingHaMetrics.claimHeartbeatMissTotal(countersManager);
        assertThat(slot).isGreaterThanOrEqualTo(0);
    }

    @Test
    void should_claimReplayFailureTotal() {
        int slot = MatchingHaMetrics.claimReplayFailureTotal(countersManager);
        assertThat(slot).isGreaterThanOrEqualTo(0);
    }

    @Test
    void should_claimTriggeredPendingSubmittedTotal() {
        int slot = MatchingHaMetrics.claimTriggeredPendingSubmittedTotal(countersManager);
        assertThat(slot).isGreaterThanOrEqualTo(0);
    }

    @Test
    void should_claimEventRoutingActive() {
        int slot = MatchingHaMetrics.claimEventRoutingActive(countersManager);
        assertThat(slot).isGreaterThanOrEqualTo(0);
    }

    @Test
    void should_claimDistinctSlots_forAllMetrics() {
        int lagSeq = MatchingHaMetrics.claimStandbyLagSequences(countersManager);
        int lagAlert = MatchingHaMetrics.claimStandbyLagAlertTotal(countersManager);
        int hbMiss = MatchingHaMetrics.claimHeartbeatMissTotal(countersManager);
        int replayFail = MatchingHaMetrics.claimReplayFailureTotal(countersManager);
        int trigPend = MatchingHaMetrics.claimTriggeredPendingSubmittedTotal(countersManager);
        int evtRouting = MatchingHaMetrics.claimEventRoutingActive(countersManager);

        assertThat(lagSeq).isNotEqualTo(lagAlert);
        assertThat(lagAlert).isNotEqualTo(hbMiss);
        assertThat(hbMiss).isNotEqualTo(replayFail);
        assertThat(replayFail).isNotEqualTo(trigPend);
        assertThat(trigPend).isNotEqualTo(evtRouting);
    }

    @Test
    void should_allowReadAndWriteOnClaimedSlot() {
        int slot = MatchingHaMetrics.claimStandbyLagSequences(countersManager);

        countersManager.setCounterValue(slot, 42L);
        assertThat(countersManager.getCounterValue(slot)).isEqualTo(42L);

        countersManager.setCounterValue(slot, 100L);
        assertThat(countersManager.getCounterValue(slot)).isEqualTo(100L);
    }
}
