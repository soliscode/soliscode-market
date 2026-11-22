/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.audit;

import java.util.HashMap;
import java.util.Map;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for [AuditRecord]'s validation and its copy of the precondition snapshot.
@Tag("unit")
class AuditRecordTest {

    private static final AuditRecord.EventType TYPE = AuditRecord.EventType.DEPLOY_STARTED;
    private static final AuditRecord.Outcome OK = AuditRecord.Outcome.OK;

    @Test
    @DisplayName("each required field is refused when null or blank")
    void requiredFieldsAreRefused() {
        rejects(() -> new AuditRecord(null, TYPE, "op", Map.of(), "act", OK, null, 1L), "recordId required");
        rejects(() -> new AuditRecord(" ", TYPE, "op", Map.of(), "act", OK, null, 1L), "recordId required");
        rejects(() -> new AuditRecord("id", null, "op", Map.of(), "act", OK, null, 1L), "eventType required");
        rejects(() -> new AuditRecord("id", TYPE, null, Map.of(), "act", OK, null, 1L),
            "operatorOrPolicy required");
        rejects(() -> new AuditRecord("id", TYPE, "", Map.of(), "act", OK, null, 1L), "operatorOrPolicy required");
        rejects(() -> new AuditRecord("id", TYPE, "op", Map.of(), null, OK, null, 1L),
            "actionDescription required");
        rejects(() -> new AuditRecord("id", TYPE, "op", Map.of(), " ", OK, null, 1L),
            "actionDescription required");
        rejects(() -> new AuditRecord("id", TYPE, "op", Map.of(), "act", null, null, 1L), "outcome required");
    }

    @Test
    @DisplayName("the precondition snapshot is copied, and absent means empty")
    void snapshotIsCopied() {
        assertThat(new AuditRecord("id", TYPE, "op", null, "act", OK, null, 1L).preconditionSnapshot()).isEmpty();
        Map<String, String> snapshot = new HashMap<>(Map.of("k", "v"));
        AuditRecord record = new AuditRecord("id", TYPE, "op", snapshot, "act", OK, null, 1L);
        snapshot.put("k2", "v2");
        assertThat(record.preconditionSnapshot()).containsExactly(Map.entry("k", "v"));
    }

    private static void rejects(final ThrowingCallable construct, final String message) {
        assertThatThrownBy(construct).isInstanceOf(IllegalArgumentException.class).hasMessage(message);
    }
}
