/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app;

import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/// Reports relay-process readiness for the `/actuator/health` endpoint.
///
/// Reports UP when both conditions hold:
/// - `archiveReplayComplete`: Aeron Archive replay (if configured) has merged
///   to the live stream; always `true` when archive is not configured.
/// - `relayReady`: `DUMP_END` frame received from the matching-primary,
///   confirming the initial depth-cache dump is complete.
///
/// Mirrors the `RecoveryHealthIndicator` pattern used by the matching layer.
@Component
@Profile({"topology-b-relay", "topology-c-relay"})
public class RelayReadinessIndicator implements HealthIndicator {

    private final AtomicBoolean relayReady;
    private final AtomicBoolean archiveReplayComplete;

    /// Creates the readiness indicator.
    ///
    /// @param relayReadyArg             flag set once the relay is ready
    /// @param archiveReplayCompleteArg  flag set once archive replay completes
    public RelayReadinessIndicator(
            final @Qualifier("relayReady") AtomicBoolean relayReadyArg,
            final @Qualifier("archiveReplayComplete") AtomicBoolean archiveReplayCompleteArg) {
        this.relayReady = relayReadyArg;
        this.archiveReplayComplete = archiveReplayCompleteArg;
    }

    @Override
    public Health health() {
        boolean archiveDone = archiveReplayComplete.get();
        boolean dumpDone    = relayReady.get();
        if (archiveDone && dumpDone) {
            return Health.up()
                    .withDetail("reason", "archive replay complete, DUMP_END received").build();
        }
        if (!archiveDone) {
            return Health.down()
                    .withDetail("reason", "Awaiting archive replay completion").build();
        }
        return Health.down()
                .withDetail("reason", "Awaiting DUMP_END from matching-primary").build();
    }
}
