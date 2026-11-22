/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.host;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for [HostStateReport]'s and its [HostStateReport.ProcessReport]'s validation and copies.
@Tag("unit")
class HostStateReportTest {

    @Test
    @DisplayName("a report requires a host id, an agent version and a process map")
    void reportRequiresItsFields() {
        rejects(() -> new HostStateReport(null, "1", 0L, Map.of(), 0L), "hostId required");
        rejects(() -> new HostStateReport(" ", "1", 0L, Map.of(), 0L), "hostId required");
        rejects(() -> new HostStateReport("h", null, 0L, Map.of(), 0L), "agentVersion required");
        rejects(() -> new HostStateReport("h", "1", 0L, null, 0L), "supervisedProcesses required (may be empty)");
    }

    @Test
    @DisplayName("a report copies its process map, and a process report its restarts")
    void reportsAreCopied() {
        List<Long> restarts = new ArrayList<>(List.of(5L));
        HostStateReport.ProcessReport process =
            new HostStateReport.ProcessReport("audit", 7L, HostStateReport.HealthState.UP, 9L, restarts);
        restarts.add(6L);
        assertThat(process.recentRestarts()).containsExactly(5L);
        assertThat(new HostStateReport.ProcessReport("audit", 7L, HostStateReport.HealthState.UP, 9L, null)
            .recentRestarts()).isEmpty();

        Map<String, HostStateReport.ProcessReport> processes = new HashMap<>(Map.of("audit", process));
        HostStateReport report = new HostStateReport("h", "1", 0L, processes, 0L);
        processes.clear();
        assertThat(report.supervisedProcesses()).containsOnlyKeys("audit");
    }

    @Test
    @DisplayName("a process report requires a role and a health state")
    void processReportRequiresRoleAndHealth() {
        rejects(() -> new HostStateReport.ProcessReport(null, 1L, HostStateReport.HealthState.UP, 0L, null),
            "role required");
        rejects(() -> new HostStateReport.ProcessReport("r", 1L, null, 0L, null), "healthState required");
    }

    private static void rejects(final ThrowingCallable construct, final String message) {
        assertThatThrownBy(construct).isInstanceOf(IllegalArgumentException.class).hasMessage(message);
    }
}
