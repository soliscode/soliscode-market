/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.VenueIds;

import static org.assertj.core.api.Assertions.assertThat;

/// The `ExecID` and the `TradeID` an event gives its report ([ArtioExecutionReportBuilder]): its
/// own when the event has a stream identity, its record's when the log has an incarnation (T-0511),
/// and the counter's otherwise.
@Tag("unit")
final class DerivedExecIdTest {

    @Test
    void anEventOfTheClusterGivesItsReportItsOwnExecId() {
        ExecIdGenerator counter = new ExecIdGenerator(1_000L);
        MatchingEvent fromCluster = event(1L, "", 2, 2L << 48 | 77L);
        MatchingEvent elsewhere = event(1L, "", 2, 0L);

        String first = ArtioExecutionReportBuilder.derivedExecId(fromCluster, counter);
        String again = ArtioExecutionReportBuilder.derivedExecId(fromCluster, counter);

        assertThat(first).isEqualTo(again).isEqualTo(Long.toString(1L << 62 | 2L << 48 | 77L));
        assertThat(ArtioExecutionReportBuilder.derivedExecId(elsewhere, counter)).isEqualTo("1001");
    }

    @Test
    @DisplayName("T-0511: an event of a log with an incarnation has its record's identity as its ids")
    void anEventOfALogWithAnIncarnationGivesItsRecordsIdentity() {
        ExecIdGenerator counter = new ExecIdGenerator(1_000L);
        long incarnation = 0x5A5A_0000_1111_2222L;
        MatchingEvent first = clusterEvent(2L << 48 | 77L, incarnation, 555L);
        MatchingEvent sameRecordOfANewLog = clusterEvent(2L << 48 | 77L, incarnation + 1, 555L);
        MatchingEvent withoutIncarnation = clusterEvent(2L << 48 | 77L, 0L, 555L);

        String execId = ArtioExecutionReportBuilder.derivedExecId(first, counter);
        assertThat(execId).as("shard 1 (the stream id holds shard + 1), record 77")
                .isEqualTo(VenueIds.execId(incarnation, 1, 77L)).hasSize(20);
        assertThat(ArtioExecutionReportBuilder.derivedExecId(first, counter)).as("the same on a resend")
                .isEqualTo(execId);
        assertThat(ArtioExecutionReportBuilder.derivedExecId(sameRecordOfANewLog, counter))
                .as("the same record number of another log").isNotEqualTo(execId);
        assertThat(ArtioExecutionReportBuilder.derivedExecId(withoutIncarnation, counter))
                .as("Topologies B and C: as before").isEqualTo(Long.toString(1L << 62 | 2L << 48 | 77L));
        assertThat(counter.current()).as("the counter issued none of them").isEqualTo(1_000L);

        assertThat(ArtioExecutionReportBuilder.tradeIdText(first)).isEqualTo(VenueIds.tradeId(incarnation, 555L))
                .hasSize(22);
        assertThat(ArtioExecutionReportBuilder.tradeIdText(sameRecordOfANewLog))
                .as("the same fill id of another log").isNotEqualTo(ArtioExecutionReportBuilder.tradeIdText(first));
        assertThat(ArtioExecutionReportBuilder.tradeIdText(withoutIncarnation)).isEqualTo("555");
    }

    private static MatchingEvent clusterEvent(final long streamEventId, final long logIncarnation,
            final long fillId) {
        MatchingEvent base = event(1L, "", 2, streamEventId);
        return new MatchingEvent() {
            @Override public int eventType() { return base.eventType(); }
            @Override public long orderId() { return base.orderId(); }
            @Override public int execType() { return base.execType(); }
            @Override public long fillPrice() { return 0; }
            @Override public long fillQuantity() { return 0; }
            @Override public long leavesQuantity() { return 0; }
            @Override public long cumulativeQuantity() { return 0; }
            @Override public long eventSeqNo() { return 0; }
            @Override public long receiptTimestampNs() { return 0; }
            @Override public long executionTimestampNs() { return 0; }
            @Override public String clOrdId() { return ""; }
            @Override public long fillId() { return fillId; }
            @Override public long streamEventId() { return streamEventId; }
            @Override public long logIncarnation() { return logIncarnation; }
        };
    }

    private static MatchingEvent event(final long orderId, final String clOrdId, final int execType,
            final long streamEventId) {
        return new MatchingEvent() {
            @Override public int eventType() { return 1; }
            @Override public long orderId() { return orderId; }
            @Override public int execType() { return execType; }
            @Override public long fillPrice() { return 0; }
            @Override public long fillQuantity() { return 0; }
            @Override public long leavesQuantity() { return 0; }
            @Override public long cumulativeQuantity() { return 0; }
            @Override public long eventSeqNo() { return 0; }
            @Override public long receiptTimestampNs() { return 0; }
            @Override public long executionTimestampNs() { return 0; }
            @Override public String clOrdId() { return clOrdId; }
            @Override public long streamEventId() { return streamEventId; }
        };
    }
}
