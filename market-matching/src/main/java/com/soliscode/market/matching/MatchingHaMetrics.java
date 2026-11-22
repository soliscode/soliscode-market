/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.agrona.concurrent.status.CountersManager;

/// Static constants and claim helpers for Agrona counter slots related to matching HA metrics.
/// Feature 012.
///
/// Follows the same pattern as `SequencerMetrics`: static constants for counter names,
/// static factory methods to claim counter slots from the shared `CountersManager`.
public final class MatchingHaMetrics {

    /// Counter name for last applied sequence number.
    public static final String LAST_APPLIED_SEQ_NO =
            "matching.lastAppliedSeqNo";
    /// Counter name for standby lag in sequences.
    public static final String STANDBY_LAG_SEQUENCES =
            "matching.ha.standby.lag.sequences";
    /// Counter name for standby lag alert total.
    public static final String STANDBY_LAG_ALERT_TOTAL =
            "matching.ha.standby.lag.alert.total";
    /// Counter name for heartbeat miss total.
    public static final String HEARTBEAT_MISS_TOTAL =
            "matching.ha.heartbeat.miss.total";
    /// Counter name for replay failure total.
    public static final String REPLAY_FAILURE_TOTAL =
            "matching.ha.replay.failure.total";
    /// Counter name for triggered-pending submitted total.
    public static final String TRIGGERED_PENDING_SUBMITTED_TOTAL =
            "matching.ha.triggered.pending.submitted.total";
    /// Counter name for event routing active gauge.
    public static final String EVENT_ROUTING_ACTIVE =
            "matching.ha.event.routing.active";

    private MatchingHaMetrics() {}

    /// Claims the lastAppliedSeqNo counter slot.
    ///
    /// @param countersManager the Agrona counters manager
    /// @param processorIndex the processor index
    /// @return the allocated counter slot
    public static int claimLastAppliedSeqNo(final CountersManager countersManager, final int processorIndex) {
        return countersManager.allocate(LAST_APPLIED_SEQ_NO + "." + processorIndex);
    }

    /// Claims the standby lag sequences gauge counter slot.
    ///
    /// @param countersManager the Agrona counters manager
    /// @return the allocated counter slot
    public static int claimStandbyLagSequences(final CountersManager countersManager) {
        return countersManager.allocate(STANDBY_LAG_SEQUENCES);
    }

    /// Claims the standby lag alert total counter slot.
    ///
    /// @param countersManager the Agrona counters manager
    /// @return the allocated counter slot
    public static int claimStandbyLagAlertTotal(final CountersManager countersManager) {
        return countersManager.allocate(STANDBY_LAG_ALERT_TOTAL);
    }

    /// Claims the heartbeat miss total counter slot.
    ///
    /// @param countersManager the Agrona counters manager
    /// @return the allocated counter slot
    public static int claimHeartbeatMissTotal(final CountersManager countersManager) {
        return countersManager.allocate(HEARTBEAT_MISS_TOTAL);
    }

    /// Claims the replay failure total counter slot.
    ///
    /// @param countersManager the Agrona counters manager
    /// @return the allocated counter slot
    public static int claimReplayFailureTotal(final CountersManager countersManager) {
        return countersManager.allocate(REPLAY_FAILURE_TOTAL);
    }

    /// Claims the triggered-pending submitted total counter slot.
    ///
    /// @param countersManager the Agrona counters manager
    /// @return the allocated counter slot
    public static int claimTriggeredPendingSubmittedTotal(final CountersManager countersManager) {
        return countersManager.allocate(TRIGGERED_PENDING_SUBMITTED_TOTAL);
    }

    /// Claims the event routing active gauge counter slot.
    ///
    /// @param countersManager the Agrona counters manager
    /// @return the allocated counter slot
    public static int claimEventRoutingActive(final CountersManager countersManager) {
        return countersManager.allocate(EVENT_ROUTING_ACTIVE);
    }
}
