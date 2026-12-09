/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.chronicle;

import java.lang.management.ManagementFactory;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.transport.codec.sbe.BestExecutionFixtures;
import com.soliscode.market.transport.codec.sbe.RfqBestExecutionCodec;
import com.soliscode.market.transport.codec.sbe.RfqEventCodec;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0309 (RQ-9, constitution N-10): journaling a best-execution record from the engine's reused
/// view allocates nothing per record on the RFQ consumer: encoding it, with non-empty strings,
/// allocates nothing at all (T-0617: RFQ's Chronicle journal is gone; the record goes to RFQ's output).
/// Measured with the thread's allocated bytes after warm-up.
@Tag("unit")
class RfqBestExecutionAllocationTest {

    private static final int WARM_UP = 20_000;
    private static final int MEASURED = 5_000;
    private static final com.sun.management.ThreadMXBean THREADS =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

    @Test
    @DisplayName("encoding a record allocates nothing")
    void encodingARecordAllocatesNothing() {
        RfqEventCodec codec = new RfqEventCodec();
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[RfqEventCodec.MAX_LENGTH]);
        BestExecutionFixtures.ReusedEvent event = new BestExecutionFixtures.ReusedEvent(
                new BestExecutionFixtures.MutableView(BestExecutionFixtures.record(1L, 64,
                        RfqBestExecutionCodec.MAX_QUOTES, "Quote expired: no tradeable quote")));
        long sink = 0;
        for (int i = 0; i < WARM_UP; i++) {
            sink += codec.encode(event, buffer, 0);
        }

        long before = allocatedBytes();
        for (int i = 0; i < MEASURED; i++) {
            sink += codec.encode(event, buffer, 0);
        }
        long allocated = allocatedBytes() - before;

        assertThat(sink).isPositive();
        assertThat(allocated).as("bytes allocated encoding %d records", MEASURED).isZero();
    }

    private static long allocatedBytes() {
        return THREADS.getCurrentThreadAllocatedBytes();
    }
}
