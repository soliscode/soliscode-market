/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf.multijvm;

import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// Boot smoke for the T-0096 multi-JVM Topology B harness. Verifies that
/// matching-primary + admin-active + session-active spawn, the FIX client
/// logs on, and a `NewOrderSingle` round-trips through the Chronicle Queue
/// matching channel to a `35=8` ack. The dedicated multi-JVM perf ITs do
/// the measurement; this IT exists only so a failure of the harness itself
/// surfaces in seconds without the cost of a measurement loop.
@Tag("perf")
class MultiJvmSmokeIT extends TopologyBMultiJvmPerfBase {

    private static final Duration EXEC_TIMEOUT = Duration.ofSeconds(10);

    @Test
    @DisplayName("round trip through cross process chronicle matching channel")
    void roundTripThroughCrossProcessChronicleMatchingChannel() throws Exception {
        String clOrdId = "smoke-" + System.nanoTime();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
            .clOrdId(clOrdId)
            .symbol("AAPL")
            .side('1')
            .orderType('2')
            .quantity("100")
            .price("100")
            .build());
        FixView exec = orderEntryClient.awaitExecReport(clOrdId, EXEC_TIMEOUT);
        assertThat(exec).isNotNull();
    }
}
