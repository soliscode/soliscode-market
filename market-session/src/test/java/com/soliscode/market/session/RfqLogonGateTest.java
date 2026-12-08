/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0303 (Feature 011 Rule DC-3), ADR 065 (by its CompID): a dealer waits while its quotes are withdrawn,
/// and never longer than the gate's limit, so that a lost report cannot lock it out.
@Tag("unit")
class RfqLogonGateTest {

    @Test
    @DisplayName("a dealer waits until the engine reports its quotes withdrawn")
    void aDealerWaitsUntilTheEngineReportsItsQuotesWithdrawn() {
        RfqLogonGate gate = new RfqLogonGate();
        assertThat(gate.isPending("DLR7")).isFalse();

        gate.withdrawing("DLR7");
        assertThat(gate.isPending("DLR7")).isTrue();
        assertThat(gate.isPending("DLR8")).as("another dealer").isFalse();

        gate.withdrawn("DLR7");
        assertThat(gate.isPending("DLR7")).isFalse();
    }

    @Test
    @DisplayName("the gate opens by itself when the report is lost")
    void theGateOpensByItselfWhenTheReportIsLost() {
        RfqLogonGate gate = new RfqLogonGate(20_000_000L);
        gate.withdrawing("DLR7");

        long until = System.nanoTime() + 40_000_000L;
        while (System.nanoTime() < until) {
            LockSupport.parkNanos(5_000_000L);
        }

        assertThat(gate.isPending("DLR7")).isFalse();
    }
}
