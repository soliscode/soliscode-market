/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.cluster.OutputRecordingScan.Place;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0539 (ADR 055, sections 4 to 6): the rules by which reports change and end an order's record.
@Tag("unit")
class OrderRecordsTest {

    private static final long FIRST = 0x1111L;
    /// A valid block that counts nothing in the totals (T-0584: a record decodes its block).
    private static final byte[] BLOCK = RecordFeed.anyBlock(1, "X");

    private final OrderRecords records = new OrderRecords(2);
    private long reports;

    private OrderRecord open(final int shard, final long recordNumber, final long orderId, final int instrument,
            final String sender, final String clOrdId, final long quantity) {
        return records.open(new OrderRecord.Origin(shard, recordNumber, FIRST, recordNumber, 1, recordNumber * 100,
                orderId, instrument, 7, 1), sender, clOrdId, BLOCK, false, quantity);
    }

    private void report(final int shard, final long orderId, final ExecType type, final long fill,
            final long leaves) {
        report(shard, orderId, type, 0, fill, leaves, "");
    }

    private void report(final int shard, final long orderId, final ExecType type, final int refused,
            final long fill, final long leaves, final String clOrdId) {
        RecordFeed.report(records, shard, 1_000 + ++reports, RecordFeed.exec(orderId, type, fill, 1_000, leaves,
                clOrdId).refusal(refused, refused == 0 ? 0 : 1));
    }

    @Test
    @DisplayName("a new order's acknowledgement sets the open quantity")
    void newSetsOpen() {
        OrderRecord record = open(0, 1, 10, 1, "S1", "A", 100);
        report(0, 10, ExecType.NEW, 0, 100);

        assertThat(record.openQuantity()).isEqualTo(100);
        assertThat(record.doneQuantity()).isZero();
        assertThat(records.find("S1", "A")).containsExactly(record);
    }

    @Test
    @DisplayName("partial fills add their fill quantities; the report's cumulative quantity is never used")
    void partialFillsAddUp() {
        OrderRecord record = open(0, 1, 10, 1, "S1", "A", 100);
        report(0, 10, ExecType.PARTIAL_FILL, 10, 90);
        report(0, 10, ExecType.PARTIAL_FILL, 10, 80);
        report(0, 10, ExecType.PARTIAL_FILL, 10, 70);

        assertThat(record.doneQuantity()).isEqualTo(30);
        assertThat(record.openQuantity()).isEqualTo(70);
        assertThat(records.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("a fill, a cancel, an expiry and the engine's rejection each end the record, whatever their leaves")
    void terminalReportsEnd() {
        open(0, 1, 10, 1, "S1", "A", 100);
        open(0, 2, 11, 1, "S1", "B", 100);
        open(0, 3, 12, 1, "S1", "C", 100);
        open(0, 4, 13, 1, "S1", "D", 100);

        report(0, 10, ExecType.FILL, 100, 0);
        report(0, 11, ExecType.CANCELLED, 0, 0);
        report(0, 12, ExecType.EXPIRED, 0, 100); // an expiry carries the order's quantity as leaves
        report(0, 13, ExecType.REJECTED, 0, 100); // and so does a rejection

        assertThat(records.size()).isZero();
        assertThat(records.find("S1", "A")).isEmpty();
        assertThat(records.find("S1", "D")).isEmpty();
    }

    @Test
    @DisplayName("a refused cancel or replace and a bust's correction change nothing")
    void refusalsAndCorrectionsChangeNothing() {
        OrderRecord record = open(0, 1, 10, 1, "S1", "A", 100);
        report(0, 10, ExecType.NEW, 0, 100);

        report(0, 10, ExecType.REJECTED, 2, 0, 0, ""); // a refused cancel: leaves 0
        report(0, 10, ExecType.REJECTED, 3, 0, 0, ""); // a refused replace
        report(0, 10, ExecType.BUST_CORRECT, 5, 0);

        assertThat(records.all()).containsExactly(record);
        assertThat(record.openQuantity()).isEqualTo(100);
        assertThat(record.doneQuantity()).isZero();
    }

    @Test
    @DisplayName("a replace moves the record to the replace's ClOrdID, sets its open quantity and marks it")
    void replaceRekeys() {
        OrderRecord record = open(0, 1, 10, 1, "S1", "A", 100);
        report(0, 10, ExecType.PARTIAL_FILL, 20, 80);

        report(0, 10, ExecType.REPLACE, 0, 0, 50, "A2");

        assertThat(records.find("S1", "A")).isEmpty();
        assertThat(records.find("S1", "A2")).containsExactly(record);
        assertThat(record.clOrdId()).isEqualTo("A2");
        assertThat(record.openQuantity()).isEqualTo(50);
        assertThat(record.doneQuantity()).isEqualTo(20);
        assertThat(record.replaced()).isTrue();
    }

    @Test
    @DisplayName("a replace to the ClOrdID of another open order of the session keeps both, and counts the clash")
    void aReplaceToAnOpenKeyIsAClash() {
        OrderRecord first = open(0, 1, 10, 1, "S1", "A", 100);
        OrderRecord second = open(0, 2, 11, 1, "S1", "B", 100);
        assertThat(records.clashes(0)).isZero();

        report(0, 11, ExecType.REPLACE, 0, 0, 80, "A");

        assertThat(records.find("S1", "A")).containsExactly(first, second);
        assertThat(records.find("S1", "B")).isEmpty();
        assertThat(records.clashes(0)).isEqualTo(1);
        report(0, 10, ExecType.CANCELLED, 0, 0);
        assertThat(records.find("S1", "A")).containsExactly(second);
    }

    @Test
    @DisplayName("a replace reported with nothing open keeps the record (T-0541)")
    void replaceWithNothingOpenKeepsTheRecord() {
        OrderRecord record = open(0, 1, 10, 1, "S1", "A", 100);

        report(0, 10, ExecType.REPLACE, 0, 0, 0, "A2");

        assertThat(records.all()).containsExactly(record);
        assertThat(record.openQuantity()).isZero();
    }

    @Test
    @DisplayName("a report for an order without a record is counted for its shard and passed by")
    void unknownOrderIsPassedBy() {
        open(0, 1, 10, 1, "S1", "A", 100);

        report(0, 99, ExecType.PARTIAL_FILL, 10, 90);
        report(1, 10, ExecType.FILL, 100, 0); // the same order id in another shard is another order

        assertThat(records.reportsPassedBy(0)).isEqualTo(1);
        assertThat(records.reportsPassedBy(1)).isEqualTo(1);
        assertThat(records.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("two sessions may use one ClOrdID, and one session's clash keeps both records")
    void keysAreEachSessions() {
        OrderRecord first = open(0, 1, 10, 1, "S1", "A", 100);
        OrderRecord other = open(0, 2, 11, 1, "S2", "A", 100);
        assertThat(records.find("S1", "A")).containsExactly(first);
        assertThat(records.find("S2", "A")).containsExactly(other);
        assertThat(records.clashes(0)).isZero();

        OrderRecord clash = open(1, 1, 12, 2, "S1", "A", 100);

        assertThat(records.find("S1", "A")).containsExactly(first, clash);
        assertThat(records.clashes(1)).isEqualTo(1);
        report(0, 10, ExecType.CANCELLED, 0, 0);
        assertThat(records.find("S1", "A")).containsExactly(clash);
    }

    @Test
    @DisplayName("an order id open twice in one shard keeps both records, and a report for it stops the replica")
    void orderIdClashStops() {
        open(0, 1, 10, 1, "S1", "A", 100);
        open(0, 2, 10, 1, "S1", "B", 100);
        assertThat(records.size()).isEqualTo(2);
        assertThat(records.clashes(0)).isEqualTo(1);

        assertThatThrownBy(() -> report(0, 10, ExecType.PARTIAL_FILL, 10, 90))
                .isInstanceOfSatisfying(AggregationException.class,
                        e -> assertThat(e.reason()).isEqualTo(AggregationException.Reason.AMBIGUOUS_ORDER))
                .hasMessageContaining("order id 10").hasMessageContaining("first output records 1 and 2");
    }

    @Test
    @DisplayName("a move's fence ends the instrument's records in that shard only, and marks it as moved")
    void fenceEndsTheInstrumentsRecords() {
        open(0, 1, 10, 1, "S1", "A", 100);
        OrderRecord otherInstrument = open(0, 2, 11, 2, "S1", "B", 100);
        OrderRecord otherShard = open(1, 1, 12, 1, "S1", "C", 100);

        assertThat(records.fence(0, 1)).isEqualTo(1);

        assertThat(records.all()).containsExactly(otherInstrument, otherShard);
        assertThat(records.moved()).containsExactly(new OrderRecords.Moved(0, 1));
        report(0, 10, ExecType.FILL, 100, 0);
        assertThat(records.reportsPassedBy(0)).isEqualTo(1);
    }

    @Test
    @DisplayName("an entry is met once: a record at the last applied log position is not its first")
    void entryIsMetOnce() {
        Place acknowledgement = new Place(FIRST, FIRST, 0, 5, 1, 9, 4096);
        Place fill = new Place(FIRST, FIRST, 0, 5, 2, 10, 4096);
        Place next = new Place(FIRST, FIRST, 0, 6, 1, 11, 4352);

        assertThat(records.firstOfEntry(0, acknowledgement)).isTrue();
        records.applied(0, acknowledgement);
        assertThat(records.firstOfEntry(0, fill)).isFalse();
        records.applied(0, fill);
        assertThat(records.firstOfEntry(0, next)).isTrue();
        assertThat(records.place(0)).isEqualTo(fill);
        assertThat(records.place(1)).isNull();
    }

    @Test
    @DisplayName("the first mark of a shard as incomplete stays")
    void incompleteStays() {
        records.incompleteFrom(1, 500);
        records.incompleteFrom(1, 900);

        assertThat(records.incomplete()).containsExactly(java.util.Map.entry(1, 500L));
    }

    @Test
    @DisplayName("records are held in the order of their shard and first output record")
    void orderOfRecords() {
        OrderRecord late = open(1, 1, 12, 1, "S1", "C", 100);
        OrderRecord second = open(0, 7, 11, 1, "S1", "B", 100);
        OrderRecord first = open(0, 3, 10, 1, "S1", "A", 100);

        assertThat(records.all()).containsExactly(first, second, late);
        assertThat(first.origin().logPosition()).isEqualTo(300);
        assertThat(first.block()).isEqualTo(BLOCK).isNotSameAs(BLOCK);
    }
}
