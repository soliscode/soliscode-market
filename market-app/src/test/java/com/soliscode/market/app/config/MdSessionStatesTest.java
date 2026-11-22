/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0266 — a participant's recorded session reads back as it was written.
class MdSessionStatesTest {

    @Test
    @DisplayName("a state round trips requests in order")
    void aStateRoundTripsRequestsInOrder() {
        Map<String, byte[]> requests = new LinkedHashMap<>();
        requests.put("req-1", "8=FIX.4.4\u00019=10\u000135=V\u0001262=req-1\u0001".getBytes(StandardCharsets.US_ASCII));
        requests.put("req=2", new byte[] {1, 2, 3});
        MdSessionStates.State state = new MdSessionStates.State(41, 1200, requests);
        MdSessionStates.State read = MdSessionStates.decode(MdSessionStates.encode(state));
        assertThat(read.inbound()).isEqualTo(41);
        assertThat(read.outbound()).isEqualTo(1200);
        assertThat(read.requests().keySet()).containsExactly("req-1", "req=2");
        assertThat(read.requests().get("req-1")).isEqualTo(requests.get("req-1"));
        assertThat(MdSessionStates.requestsOf(read)).hasSize(2);
    }

    @Test
    @DisplayName("an empty record reads as no state")
    void anEmptyRecordReadsAsNoState() {
        MdSessionStates.State read = MdSessionStates.decode("");
        assertThat(read.inbound()).isZero();
        assertThat(read.requests()).isEmpty();
    }
}
