package com.soliscode.market.audit;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Exercises the documented default methods on [TradeRecordWriterImpl] that
/// non-JDBC writers inherit unchanged: `writeBatch(List)` loops calling
/// `write()`, and `writeInTransaction(Connection, TradeRecord)` delegates to
/// `write()` ignoring the connection.
@Tag("unit")
class TradeRecordWriterImplDefaultsTest {

    private static TradeRecord record(final long orderId) {
        return new TradeRecord(orderId, 1, 0, 10000L, 100L, 100L, 0L, 0L);
    }

    @Test
    void writeBatch_default_callsWriteForEachRecord() {
        RecordingWriter writer = new RecordingWriter();
        TradeRecord r1 = record(1L);
        TradeRecord r2 = record(2L);

        writer.writeBatch(List.of(r1, r2));

        assertThat(writer.written).containsExactly(r1, r2);
    }

    @Test
    void writeBatch_default_isNoOp_forEmptyList() {
        RecordingWriter writer = new RecordingWriter();

        writer.writeBatch(List.of());

        assertThat(writer.written).isEmpty();
    }

    @Test
    void writeInTransaction_default_delegatesToWrite_ignoringConnection() throws Exception {
        RecordingWriter writer = new RecordingWriter();
        TradeRecord r = record(7L);

        // Default impl ignores the connection entirely; null is a valid argument here.
        writer.writeInTransaction((Connection) null, r);

        assertThat(writer.written).containsExactly(r);
    }

    /// Minimal writer that overrides only `write()`, inheriting the default
    /// `writeBatch` and `writeInTransaction` implementations under test.
    private static final class RecordingWriter implements TradeRecordWriterImpl {
        private final List<TradeRecord> written = new ArrayList<>();

        @Override
        public void write(final TradeRecord record) {
            written.add(record);
        }

        @Override
        public void flush() {
            // no-op
        }

        @Override
        public void close() {
            // no-op
        }
    }
}
