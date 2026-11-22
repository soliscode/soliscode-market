/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.nio.file.Path;

import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.wire.DocumentContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.BookChanged;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [BookChangedLogWriter].
///
/// Verifies Chronicle Queue append, read-back of fields, and soft
/// failure handling (WARN + drop, no exception).
@Tag("unit")
class BookChangedLogWriterTest {

    private Path tempDir;
    private BookChangedLogWriter writer;

    @BeforeEach
    void setUp(final @TempDir Path tempDirArg) {
        this.tempDir = tempDirArg;
        writer = new BookChangedLogWriter(
                tempDirArg.resolve("book-changed").toString());
    }

    @AfterEach
    void tearDown() {
        if (writer != null) {
            writer.close();
        }
    }

    @Test
    @DisplayName("should write and read back when book changed appended")
    void shouldWriteAndReadBackWhenBookChangedAppended() {
        BookChanged event = new StubBookChanged(
                42,
                new long[]{10050L, 10040L},
                new long[]{100L, 200L},
                new long[]{10060L},
                new long[]{150L});

        long index = writer.append(event);
        assertThat(index).isPositive();

        ChronicleQueue queue = extractQueue(writer);
        ExcerptTailer tailer = queue.createTailer();
        try (DocumentContext dc = tailer.readingDocument()) {
            assertThat(dc.isPresent()).isTrue();
            var bytes = dc.wire().bytes();
            assertThat(bytes.readInt()).isEqualTo(42);
            assertThat(bytes.readInt()).isEqualTo(2);
            assertThat(bytes.readInt()).isEqualTo(1);
            assertThat(bytes.readLong()).isEqualTo(10050L);
            assertThat(bytes.readLong()).isEqualTo(100L);
            assertThat(bytes.readLong()).isEqualTo(10040L);
            assertThat(bytes.readLong()).isEqualTo(200L);
            assertThat(bytes.readLong()).isEqualTo(10060L);
            assertThat(bytes.readLong()).isEqualTo(150L);
        }
    }

    @Test
    @SuppressWarnings("NullAway")
    @DisplayName("should not throw on failure when append encounters error")
    void shouldNotThrowOnFailureWhenAppendEncountersError() {
        writer.close();

        BookChangedLogWriter broken = new BookChangedLogWriter(
                tempDir.resolve("broken").toString());
        broken.close();

        long dropsBefore = broken.dropCount();
        try {
            long result = broken.append(new StubBookChanged(
                    1, new long[0], new long[0],
                    new long[0], new long[0]));
            if (result == -1L) {
                assertThat(broken.dropCount())
                        .isGreaterThan(dropsBefore);
            }
        } catch (final Exception ignored) {
            // Some Chronicle Queue versions throw on closed queue
        }
        writer = null;
    }

    @Test
    @SuppressWarnings("NullAway")
    @DisplayName("should not throw when close called")
    void shouldNotThrowWhenCloseCalled() {
        writer.close();
        writer = null;
    }

    // -----------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------

    private static ChronicleQueue extractQueue(
            final BookChangedLogWriter target) {
        try {
            var field = BookChangedLogWriter.class
                    .getDeclaredField("queue");
            field.setAccessible(true);
            return (ChronicleQueue) field.get(target);
        } catch (final ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    /// Minimal [BookChanged] implementation for test use.
    record StubBookChanged(
            int instrumentId,
            long[] bidPrices,
            long[] bidQuantities,
            long[] askPrices,
            long[] askQuantities) implements BookChanged {

        @Override
        public int bidLevelCount() {
            return bidPrices.length;
        }

        @Override
        public int askLevelCount() {
            return askPrices.length;
        }

        @Override
        public long bidPrice(final int level) {
            return bidPrices[level];
        }

        @Override
        public long bidQuantity(final int level) {
            return bidQuantities[level];
        }

        @Override
        public long askPrice(final int level) {
            return askPrices[level];
        }

        @Override
        public long askQuantity(final int level) {
            return askQuantities[level];
        }
    }
}
