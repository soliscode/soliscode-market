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
    @DisplayName("T-0522: gateway 1's binding is the region's key from before; the others' have the gateway in it")
    void eachGatewayHasItsKey() {
        assertThat(EtcdSessionBindingSource.key("/p/", "r", 1)).isEqualTo("/p/r/active-binding");
        assertThat(EtcdSessionBindingSource.key("/p/", "r", 3)).isEqualTo("/p/r/gateway-3/active-binding");
    }

    @Test
    @DisplayName("a record without an active host names none")
    void aRecordWithoutAnActiveHostNamesNone() {
        assertThat(EtcdSessionBindingSource.activeHost(ByteSequence.from("{}", StandardCharsets.UTF_8))).isNull();
    }
}
