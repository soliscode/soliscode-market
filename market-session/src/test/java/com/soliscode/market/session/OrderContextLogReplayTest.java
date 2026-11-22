/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.file.Path;
import java.util.Objects;
import java.util.function.Consumer;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptAppender;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.OrderContext;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0425: the context log's replay of records the writer's own tests do not make: a record
/// type this version does not know (skipped), a `ClOrdID` update and a request end without a
/// `ClOrdID` (ignored), and a PUT record of an order without an account, expiry date or participant.
@Tag("unit")
class OrderContextLogReplayTest {

    @TempDir Path tempDir;

    @Test
    @DisplayName("an unknown record and records without a ClOrdID are skipped, and the replay goes on")
    void unknownRecordsAreSkipped() {
        String dir = tempDir.resolve("ocl").toString();
        try (OrderContextLogWriter writer = new OrderContextLogWriter(dir)) {
            writer.appendPut(order(1L, "C-1", "ACCT", "CLIENT1"));
        }
        raw(dir, b -> {
            b.writeByte((byte) 99);
            b.writeLong(1L);
        });
        raw(dir, b -> {
            b.writeByte(OrderContextLogWriter.RECORD_UPDATE_CLORDID);
            b.writeLong(1L);
            b.writeUtf8((CharSequence) null);
        });
        raw(dir, b -> {
            b.writeByte(OrderContextLogWriter.RECORD_REQUEST_END);
            b.writeLong(1L);
            b.writeUtf8((CharSequence) null);
            b.writeBoolean(true);
        });
        try (OrderContextLogWriter writer = new OrderContextLogWriter(dir)) {
            writer.appendPut(order(2L, "C-2", null, null));
        }

        OrderContextStore store = new OrderContextStore();
        try (OrderContextLogWriter writer = new OrderContextLogWriter(dir)) {
            writer.replayInto(store);
        }

        MutableOrderContext first = Objects.requireNonNull(store.get(1L));
        assertThat(first.clOrdId()).as("the null ClOrdID update ignored").isEqualTo("C-1");
        assertThat(first.account()).isEqualTo("ACCT");
        assertThat(first.senderCompID()).isEqualTo("CLIENT1");
        MutableOrderContext second = Objects.requireNonNull(store.get(2L), "replayed past the unknown record");
        assertThat(second.account()).as("written empty, read as none").isNull();
        assertThat(second.senderCompID()).isNull();
        assertThat(second.expireDate()).isNull();
    }

    private static void raw(final String dir, final Consumer<Bytes<?>> body) {
        try (ChronicleQueue queue = ChronicleQueue.singleBuilder(dir).rollCycle(LegacyRollCycles.DAILY).build();
             ExcerptAppender appender = queue.createAppender();
             DocumentContext dc = appender.writingDocument()) {
            body.accept(dc.wire().bytes());
        }
    }

    private static MutableOrderContext order(final long orderId, final String clOrdId,
            final @Nullable String account, final @Nullable String owner) {
        return new MutableOrderContext(new OrderContext(orderId, clOrdId, 1, 1, 0, 0, 0, 10_000L, 100L, 0L, 0L,
                0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0), "AAPL", account, owner);
    }
}
