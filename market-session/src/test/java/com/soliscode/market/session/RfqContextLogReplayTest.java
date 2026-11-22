/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.file.Path;
import java.util.Objects;

import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptAppender;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0425: [RfqContextLog#replayInto] skips a record of a type it does not know, and goes on to the
/// records after it.
@Tag("unit")
class RfqContextLogReplayTest {

    @TempDir
    Path dir;

    @Test
    @DisplayName("a record of an unknown type is skipped and the next is replayed")
    void aRecordOfAnUnknownTypeIsSkipped() {
        Path context = dir.resolve("context");
        try (ChronicleQueue queue = ChronicleQueue.singleBuilder(context).rollCycle(LegacyRollCycles.DAILY).build()) {
            ExcerptAppender appender = queue.acquireAppender();
            try (DocumentContext dc = appender.writingDocument()) {
                dc.wire().bytes().writeByte((byte) 99);
            }
        }
        RfqIds written = new RfqIds(4);
        long rfqId;
        try (RfqContextLog log = new RfqContextLog(context)) {
            written.setContextLog(log);
            rfqId = written.openRfq(1, "QR-1", 7);
        }

        Path plain = dir.resolve("plain");
        try (RfqContextLog log = new RfqContextLog(plain)) {
            RfqIds same = new RfqIds(4);
            same.setContextLog(log);
            same.openRfq(1, "QR-1", 7);
        }
        long rfqRecords;
        try (RfqContextLog log = new RfqContextLog(plain)) {
            rfqRecords = log.replayInto(new RfqIds(4));
        }

        RfqIds restored = new RfqIds(4);
        try (RfqContextLog log = new RfqContextLog(context)) {
            assertThat(log.replayInto(restored)).as("the unknown record as well")
                    .isEqualTo(rfqRecords + 1);
        }
        assertThat(Objects.requireNonNull(restored.rfq(rfqId)).instrumentId()).isEqualTo(7);
    }
}
