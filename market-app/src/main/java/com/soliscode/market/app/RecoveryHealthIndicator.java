/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import com.soliscode.market.matching.MatchingRecoveryCoordinator;

/// Reports matching-layer recovery status at the `/actuator/health` endpoint.
///
/// Transitions from DOWN to UP once `MatchingRecoveryCoordinator.recover()`
/// completes all five recovery phases. Useful during rolling updates to
/// verify that a newly promoted primary has fully replayed command and
/// event logs before advertising readiness.
///
/// Active only when `market.persistence.enabled=true` (Topology B/C).
@Component
@ConditionalOnProperty(name = "market.persistence.enabled", havingValue = "true")
@Profile({"topology-b", "topology-c", "topology-b-primary", "topology-c-primary",
        "restart-test", "session-restart-test"})
public class RecoveryHealthIndicator implements HealthIndicator {

    private final MatchingRecoveryCoordinator coordinator;

    /// Creates the indicator wired to the matching recovery coordinator.
    ///
    /// @param coordinatorArg the coordinator whose `isRecovered()` drives the health status
    public RecoveryHealthIndicator(final MatchingRecoveryCoordinator coordinatorArg) {
        this.coordinator = coordinatorArg;
    }

    @Override
    public Health health() {
        return coordinator.isRecovered()
            ? Health.up().withDetail("reason", "Matching-layer recovery complete").build()
            : Health.down().withDetail("reason", "Matching-layer recovery in progress").build();
    }
}
