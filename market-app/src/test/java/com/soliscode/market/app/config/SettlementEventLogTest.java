/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.DayClose;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.matching.EventLogWriter;
import com.soliscode.market.session.MutableOrderContext;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0246, T-0247, T-0271: the matching event log's settlement records: a fill attributed by the
/// execution itself or by its order's context, a day's cut, and what is left out (an execution with
/// neither, an event that is not settled, an entry that is not an event, anything at or before the
/// position read after).
@Tag("unit")
class SettlementEventLogTest {

    private static final long KNOWN_ORDER = 101L;
    private static final long UNKNOWN_ORDER = 999L;
    private static final int MSFT = 2;

    /// What a record says, for comparing.
    private record Seen(int kind, long orderId, long fillId, int accountId, int instrumentId, int side, long price,
                        long quantity) {
    }

    private static MutableMatchingEvent fill(final long orderId, final long fillId) {
        return new MutableMatchingEvent().eventType(EventType.EXEC_REPORT.wireValue()).orderId(orderId)
                .execType(ExecType.FILL.wireValue()).fillPrice(10_000L).fillQuantity(30L).fillId(fillId)
                .clOrdId("");
    }

    private static MutableOrderContext context(final long orderId) {
        OrderContext immutable = new OrderContext(orderId, "c" + orderId, MSFT, 1, 1, 2, 0, 10_000L, 100L, 0L, 0L,
                7, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        return new MutableOrderContext(immutable, "MSFT", null, "FIRM");
    }

    private static List<Seen> read(final SettlementEventLog log, final long after) {
        List<Seen> seen = new ArrayList<>();
        try (SettlementRecordReader reader = log.openAfter(after)) {
            while (reader.next()) {
                seen.add(new Seen(reader.kind(), reader.orderId(), reader.fillId(), reader.accountId(),
                        reader.instrumentId(), reader.side(), reader.price(), reader.quantity()));
            }
        }
        return seen;
    }

    @Test
    void eachSettledEventIsReadWithItsAttribution(@TempDir final Path dir) {
        try (EventLogWriter writer = new EventLogWriter(dir.toString())) {
            writer.append(fill(KNOWN_ORDER, 5L));
            writer.append(fill(UNKNOWN_ORDER, 6L));
            writer.append(fill(UNKNOWN_ORDER, 7L).attribution(3, 0, 9));
            writer.append(new MutableMatchingEvent().eventType(EventType.EXEC_REPORT.wireValue())
                    .orderId(KNOWN_ORDER).execType(ExecType.NEW.wireValue()).clOrdId(""));
            writer.append(new MutableMatchingEvent().eventType(EventType.DAY_CLOSED.wireValue())
                    .execType(DayClose.CLOSED).fillPrice(20260105L).fillQuantity(20260105L).clOrdId(""));
        }
        OrderContextStore contexts = new OrderContextStore();
        contexts.put(context(KNOWN_ORDER));

        try (SettlementEventLog log = new SettlementEventLog(dir, contexts)) {
            List<Seen> all = read(log, 0L);

            assertThat(all).hasSize(3);
            assertThat(all.get(0)).as("by its order's context")
                    .isEqualTo(new Seen(SettlementRecordReader.FILL, KNOWN_ORDER, 5L, 7, MSFT, 1, 10_000L, 30L));
            assertThat(all.get(1)).as("by the execution, with no context")
                    .isEqualTo(new Seen(SettlementRecordReader.FILL, UNKNOWN_ORDER, 7L, 9, 3, 0, 10_000L, 30L));
            Seen cut = all.get(2);
            assertThat(cut.kind()).isEqualTo(SettlementRecordReader.CUT);
            assertThat(cut.price()).as("the business date").isEqualTo(20260105L);
            assertThat(List.of(cut.accountId(), cut.instrumentId(), cut.side())).containsOnly(0);

            // After the first record: the rest only.
            long first;
            try (SettlementRecordReader reader = log.openAfter(0L)) {
                assertThat(reader.next()).isTrue();
                first = reader.position();
            }
            assertThat(read(log, first)).hasSize(2).first().extracting(Seen::fillId).isEqualTo(7L);
        }
    }
}
