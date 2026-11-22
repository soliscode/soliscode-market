/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app;

import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

import static org.assertj.core.api.Assertions.assertThat;

/// The relay's readiness: up only once the archive replay is complete and the depth-cache dump has
/// ended, and while down, naming what it awaits (the replay first).
@Tag("unit")
class RelayReadinessIndicatorTest {

    private final AtomicBoolean relayReady = new AtomicBoolean();
    private final AtomicBoolean archiveDone = new AtomicBoolean();
    private final RelayReadinessIndicator indicator = new RelayReadinessIndicator(relayReady, archiveDone);

    @Test
    @DisplayName("down awaiting the archive replay while neither has happened")
    void downAwaitingTheReplayFirst() {
        Health health = indicator.health();
        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails()).containsEntry("reason", "Awaiting archive replay completion");
    }

    @Test
    @DisplayName("down awaiting the archive replay when only the dump has ended")
    void downAwaitingTheReplayWhenTheDumpHasEnded() {
        relayReady.set(true);
        Health health = indicator.health();
        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails()).containsEntry("reason", "Awaiting archive replay completion");
    }

    @Test
    @DisplayName("down awaiting DUMP_END once the replay is complete")
    void downAwaitingTheDumpEnd() {
        archiveDone.set(true);
        Health health = indicator.health();
        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails()).containsEntry("reason", "Awaiting DUMP_END from matching-primary");
    }

    @Test
    @DisplayName("up once both have happened")
    void upOnceBoth() {
        archiveDone.set(true);
        relayReady.set(true);
        Health health = indicator.health();
        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails()).containsEntry("reason", "archive replay complete, DUMP_END received");
    }
}
