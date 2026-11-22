/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/// T-0037 latency taps: the first sample of an order's stage is kept, an order without a ClOrdID
/// is not sampled, and nothing is recorded while the taps are off (the unit tests run with them
/// off).
@Tag("unit")
class LatencyTapsTest {

    @Test
    @DisplayName("the first sample for an order is kept and later ones are ignored")
    void theFirstSampleForAnOrderIsKeptAndLaterOnesAreIgnored() {
        ConcurrentHashMap<String, Long> samples = new ConcurrentHashMap<>();

        LatencyTaps.recordFirst(samples, "ORD-1");
        long first = samples.get("ORD-1");
        LatencyTaps.recordFirst(samples, "ORD-1");

        assertThat(samples).containsOnlyKeys("ORD-1");
        assertThat(samples.get("ORD-1")).isEqualTo(first);
    }

    @Test
    @DisplayName("an order without a client order id is not sampled")
    void anOrderWithoutAClientOrderIdIsNotSampled() {
        ConcurrentHashMap<String, Long> samples = new ConcurrentHashMap<>();

        LatencyTaps.recordFirst(samples, null);
        LatencyTaps.recordFirst(samples, "");

        assertThat(samples).isEmpty();
    }

    @Test
    @DisplayName("nothing is recorded while the taps are off")
    void nothingIsRecordedWhileTheTapsAreOff() {
        assumeFalse(LatencyTaps.enabled(), "the taps are on in this JVM");

        LatencyTaps.record(LatencyTaps.T3_PROCESS_ENTRY, "ORD-2");

        assertThat(LatencyTaps.nanos(LatencyTaps.T3_PROCESS_ENTRY, "ORD-2")).isNull();
    }
}
