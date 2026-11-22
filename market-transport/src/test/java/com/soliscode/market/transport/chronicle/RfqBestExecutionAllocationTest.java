/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.chronicle;

import java.lang.management.ManagementFactory;
import java.nio.file.Path;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.transport.codec.sbe.BestExecutionFixtures;
import com.soliscode.market.transport.codec.sbe.RfqBestExecutionCodec;
import com.soliscode.market.transport.codec.sbe.RfqEventCodec;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0309 (RQ-9, constitution N-10): journaling a best-execution record from the engine's reused
/// view allocates nothing per record on the RFQ consumer: encoding it, with non-empty strings,
/// allocates nothing at all; appending it to the Chronicle journal allocates nothing of ours.
/// Measured with the thread's allocated bytes after warm-up.
@Tag("unit")
class RfqBestExecutionAllocationTest {

    private static final int WARM_UP = 20_000;
    private static final int MEASURED = 5_000;
    private static final com.sun.management.ThreadMXBean THREADS =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

    @TempDir
    Path dir;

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

    /// Chronicle allocates about 700 bytes each time the queue maps its next chunk of file (every
    /// few tens of megabytes written), whatever is appended; nothing per append. So the bound is fewer
    /// bytes than appends: any object allocated per append would take 16 bytes or more each time.
    @Test
    @DisplayName("appending a record to the chronicle journal allocates nothing per append")
    void appendingARecordToTheChronicleJournalAllocatesNothingPerAppend() {
        BestExecutionFixtures.ReusedEvent event = new BestExecutionFixtures.ReusedEvent(
                new BestExecutionFixtures.MutableView(BestExecutionFixtures.record(1L, 8, 16, "Traded")));
        try (ChronicleRfqEventJournal journal = new ChronicleRfqEventJournal(dir.resolve("events"))) {
            long sink = 0;
            for (int i = 0; i < WARM_UP; i++) {
                sink += journal.append(event);
            }

            long before = allocatedBytes();
            for (int i = 0; i < MEASURED; i++) {
                sink += journal.append(event);
            }
            long allocated = allocatedBytes() - before;

            assertThat(sink).isPositive();
            assertThat(allocated).as("bytes allocated appending %d records", MEASURED).isLessThan(MEASURED);
        }
    }

    private static long allocatedBytes() {
        return THREADS.getCurrentThreadAllocatedBytes();
    }
}
