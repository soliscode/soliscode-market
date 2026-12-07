/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import org.agrona.BufferUtil;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.DayClose;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.cluster.ClusterProtocol;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.eod.BusinessCalendar;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0599 (ADR 062, section 2) — one shard's settlement records, kept from its output records: the fills with the
/// engine's attribution at their record numbers, the closes in the day ends, what is let go of, and a reader that
/// stopped.
@Tag("unit")
class ShardSettlementRecordsTest {

    private static final LocalDate MON = LocalDate.of(2026, 1, 5);
    private static final LocalDate TUE = LocalDate.of(2026, 1, 6);
    private static final long MON_N = 20260105L;
    private static final long TUE_N = 20260106L;

    private final SbeCodec codec = new SbeCodec();
    private final ByteBuffer scratch = BufferUtil.allocateDirectAligned(ClusterProtocol.MAX_RECORD_LENGTH, 64);
    private final UnsafeBuffer view = new UnsafeBuffer(scratch);
    private final ShardSettlementRecords records = new ShardSettlementRecords(1, new BusinessCalendar());

    @Test
    @DisplayName("fills are kept with their attribution at their record numbers, closes go to the day ends")
    void fillsAreKeptAtTheirRecordNumbersAndClosesGoToTheDayEnds() {
        fill(3L, 11L, 7, 0, 10L);
        event(4L, new MutableMatchingEvent().eventType(EventType.EXEC_REPORT.wireValue()).orderId(12L)
                .execType(ExecType.NEW.wireValue()).clOrdId("")); // an acknowledgement: not a settlement record
        other(5L, ClusterProtocol.OUT_ALIVE); // not an event
        close(6L, MON_N, 0L);
        fill(7L, 13L, 8, 1, 20L);
        event(8L, new MutableMatchingEvent().eventType(EventType.DAY_CLOSED.wireValue()).execType(DayClose.ALREADY)
                .fillPrice(MON_N).fillQuantity(MON_N).clOrdId("")); // an already ends nothing

        assertThat(records.shard()).isEqualTo(1);
        assertThat(records.lastPosition()).isEqualTo(8L);
        assertThat(records.held()).isEqualTo(2);
        assertThat(read(0L)).containsExactly("3:11:7:2:0:10", "7:13:8:2:1:20");
        assertThat(read(3L)).containsExactly("7:13:8:2:1:20");
        assertThat(records.dayEnds().end(MON)).isEqualTo(6L);
        assertThat(records.dayEnds().start(TUE, MON, null)).isEqualTo(6L);
        assertThat(records.dayEnds().firstDates()).containsEntry(MON, 6L);
        assertThat(records.dayEnds().firstPosition()).isZero();
        assertThat(records.isDurable()).isFalse();
    }

    @Test
    @DisplayName("at each close the records the processor's rule allows are let go of; a release frees the rest")
    void atEachCloseTheRecordsTheRuleAllowsAreLetGoOf() {
        List<LocalDate> asked = new ArrayList<>();
        records.letGoWith(date -> {
            asked.add(date);
            return date.equals(TUE) ? 6L : 0L;
        });
        fill(3L, 11L, 7, 0, 10L);
        close(6L, MON_N, 0L);
        assertThat(records.held()).as("nothing allowed at Monday's close").isEqualTo(1);
        fill(7L, 13L, 8, 1, 20L);
        close(9L, TUE_N, MON_N);
        assertThat(asked).containsExactly(MON, TUE);
        assertThat(read(0L)).as("Monday's fill let go of at Tuesday's close").containsExactly("7:13:8:2:1:20");
        assertThat(records.dayEnds().heldFrom()).as("what was let go of, for isSettled").isEqualTo(6L);
        close(9L, TUE_N, MON_N); // read again: nothing new
        assertThat(asked).hasSize(2);

        records.release(5L); // below what is let go of: nothing
        assertThat(records.held()).isEqualTo(1);
        records.release(7L);
        assertThat(records.held()).isZero();
        for (long n = 10L; n < 2_100L; n++) {
            fill(n, n, 7, 0, 1L);
        }
        records.release(2_090L);
        assertThat(records.held()).as("the store shrinks after a large release").isEqualTo(9);
        records.reset();
        assertThat(records.held()).isZero();
        assertThat(records.dayEnds().heldFrom()).isZero();
        assertThat(records.dayEnds().end(MON)).as("the test reset forgets the day ends").isEqualTo(-1L);
    }

    @Test
    @DisplayName("a recording that starts late holds nothing before its first record")
    void aRecordingThatStartsLateHoldsNothingBeforeItsFirstRecord() {
        records.startedAt(100L);
        fill(100L, 1L, 7, 0, 1L);

        assertThat(records.dayEnds().firstPosition()).isEqualTo(99L);
        assertThat(records.dayEnds().heldFrom()).as("not let go of: the recording starts there").isZero();
        assertThat(read(0L)).hasSize(1);
        records.startedAt(0L);
        assertThat(records.dayEnds().firstPosition()).as("a recording that held no record").isZero();
    }

    @Test
    @DisplayName("waiting for a close ends when it comes, at the time-out, or when the reader stopped")
    void waitingForACloseEndsWhenItComesAtTheTimeOutOrWhenTheReaderStopped() {
        assertThat(records.dayEnds().awaitEnd(MON, Duration.ofMillis(30))).isEqualTo(-1L);
        close(6L, MON_N, 0L);
        assertThat(records.dayEnds().awaitEnd(MON, Duration.ofMillis(30))).isEqualTo(6L);

        records.failed("another log");
        assertThatThrownBy(() -> records.dayEnds().awaitEnd(TUE, Duration.ofSeconds(5)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("shard 1").hasMessageContaining(
                        "another log");
    }

    @Test
    @DisplayName("a record of another format version is refused")
    void aRecordOfAnotherFormatVersionIsRefused() {
        int length = ClusterProtocol.OUT_BODY_OFFSET + codec.encodeEvent(new MutableMatchingEvent()
                .eventType(EventType.EXEC_REPORT.wireValue()).clOrdId(""), scratch, ClusterProtocol.OUT_BODY_OFFSET);
        view.putInt(ClusterProtocol.OUT_KIND_OFFSET, ClusterProtocol.OUT_EVENT); // version 0
        Place place = new Place(1L, 1L, 1, 1L, 1, 3L, 0L);

        assertThatThrownBy(() -> records.onRecord(place, view, 0, length))
                .isInstanceOf(OutputRecordUnreadableException.class).hasMessageContaining("format version")
                .as("not a plain IllegalStateException, which the reader takes for a member gone")
                .matches(e -> e.getClass() != IllegalStateException.class);
    }

    private List<String> read(final long after) {
        List<String> seen = new ArrayList<>();
        try (SettlementRecordReader reader = records.openAfter(after)) {
            while (reader.next()) {
                seen.add(reader.position() + ":" + reader.fillId() + ":" + reader.accountId() + ":"
                        + reader.instrumentId() + ":" + reader.side() + ":" + reader.quantity());
                assertThat(reader.kind()).isEqualTo(SettlementRecordReader.FILL);
                assertThat(reader.orderId()).isPositive();
                assertThat(reader.price()).isEqualTo(10_000L);
            }
        }
        return seen;
    }

    private void fill(final long recordNumber, final long fillId, final int account, final int side,
            final long quantity) {
        event(recordNumber, new MutableMatchingEvent().eventType(EventType.EXEC_REPORT.wireValue())
                .orderId(100L + fillId).execType(ExecType.FILL.wireValue()).fillPrice(10_000L)
                .fillQuantity(quantity).fillId(fillId).clOrdId("").attribution(2, side, account));
    }

    private void close(final long recordNumber, final long date, final long before) {
        event(recordNumber, new MutableMatchingEvent().eventType(EventType.DAY_CLOSED.wireValue())
                .execType(DayClose.CLOSED).fillPrice(date).fillQuantity(date).cumulativeQuantity(before).clOrdId(""));
    }

    private void event(final long recordNumber, final MutableMatchingEvent event) {
        int length = ClusterProtocol.OUT_BODY_OFFSET + codec.encodeEvent(event, scratch,
                ClusterProtocol.OUT_BODY_OFFSET);
        view.putInt(ClusterProtocol.OUT_KIND_OFFSET, ClusterProtocol.versioned(ClusterProtocol.OUT_EVENT));
        records.onRecord(new Place(1L, 1L, 1, recordNumber, 1, recordNumber, 0L), view, 0, length);
    }

    private void other(final long recordNumber, final int kind) {
        view.putInt(ClusterProtocol.OUT_KIND_OFFSET, ClusterProtocol.versioned(kind));
        records.onRecord(new Place(1L, 1L, 1, recordNumber, 1, recordNumber, 0L), view, 0,
                ClusterProtocol.OUT_BODY_OFFSET);
    }
}
