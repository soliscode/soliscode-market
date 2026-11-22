/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import io.etcd.jetcd.ByteSequence;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0092 — the cold-spare session reads only the `activeHostId` of the orchestrator's binding.
@Tag("unit")
class EtcdSessionBindingSourceTest {

    @Test
    @DisplayName("the active host is read from the orchestrators binding record")
    void theActiveHostIsReadFromTheOrchestratorsBindingRecord() {
        String record = "{\"region\":\"us-east-test\",\"activeHostId\":\"host-2\",\"boundAtEpochMillis\":1,"
                + "\"boundByOperator\":\"ops\"}";

        assertThat(EtcdSessionBindingSource.activeHost(ByteSequence.from(record, StandardCharsets.UTF_8)))
                .isEqualTo("host-2");
    }

    @Test
    @DisplayName("a record without an active host names none")
    void aRecordWithoutAnActiveHostNamesNone() {
        assertThat(EtcdSessionBindingSource.activeHost(ByteSequence.from("{}", StandardCharsets.UTF_8))).isNull();
    }
}
