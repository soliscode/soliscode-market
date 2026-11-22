/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.migration;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for [MigrationRecord]'s validation.
@Tag("unit")
class MigrationRecordTest {

    private static final MigrationRecord.MigrationReason REASON = MigrationRecord.MigrationReason.FAILOVER;
    private static final MigrationRecord.Phase PHASE = MigrationRecord.Phase.SUBSCRIBE;

    @Test
    @DisplayName("a migration record requires a positive instrument, a reason, a phase and who started it")
    void requiredFields() {
        rejects(() -> new MigrationRecord(0, 0, 1, REASON, PHASE, 0L, "op", 0L, 0L, null),
            "instrumentId must be positive");
        rejects(() -> new MigrationRecord(1, 0, 1, null, PHASE, 0L, "op", 0L, 0L, null), "reason required");
        rejects(() -> new MigrationRecord(1, 0, 1, REASON, null, 0L, "op", 0L, 0L, null), "phase required");
        rejects(() -> new MigrationRecord(1, 0, 1, REASON, PHASE, 0L, null, 0L, 0L, null),
            "operatorOrPolicy required");
        rejects(() -> new MigrationRecord(1, 0, 1, REASON, PHASE, 0L, " ", 0L, 0L, null),
            "operatorOrPolicy required");
        assertThat(new MigrationRecord(1, 0, 1, REASON, PHASE, 0L, "op", 0L, 0L, null).instrumentId()).isEqualTo(1);
    }

    private static void rejects(final ThrowingCallable construct, final String message) {
        assertThatThrownBy(construct).isInstanceOf(IllegalArgumentException.class).hasMessage(message);
    }
}
