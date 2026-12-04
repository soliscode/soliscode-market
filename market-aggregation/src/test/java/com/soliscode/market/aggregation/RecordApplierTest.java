/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import org.agrona.BufferUtil;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.cluster.ClientBlockReader;
import com.soliscode.market.cluster.ClusterProtocol;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0539 (ADR 055, section 4): output records, as a shard writes them, applied with their entries.
@Tag("unit")
class RecordApplierTest {

    private static final long FIRST = 0x5151L;

    @TempDir
    private Path dir;

    private final SbeCodec codec = new SbeCodec();
    private final ByteBuffer scratch = BufferUtil.allocateDirectAligned(ClusterProtocol.MAX_RECORD_LENGTH, 64);
    private final UnsafeBuffer view = new UnsafeBuffer(scratch);
    private OrderRecords records = new OrderRecords(2);
    private RecordApplier applier = new RecordApplier(records);

    private static ClientBlock.Order block(final int type, final long orderId, final String clOrdId,
            final long quantity) {
        ClientBlock encoder = new ClientBlock();
        OrderContext order = new OrderContext(orderId, clOrdId, 4, 1, 0, 0, 1, 1_000L, quantity, 0L, 0L, 7, 3, 0L, 9L,
                null, 0L, (byte) 0, 0, 0L, 0);
        assertThat(encoder.encode(type, order, "ACC", "S1", null)).isTrue();
        return ClientBlock.decode(Arrays.copyOf(encoder.bytes(), encoder.length()), 0, encoder.length());
    }

    private static ClientBlockReader.Entry newOrder(final ClientBlock.@Nullable Order block) {
        return new ClientBlockReader.Entry(ClusterProtocol.COMMAND, 5, 2, 77L, CommandType.NEW_ORDER.wireValue(),
                block);
    }

    private static ClientBlockReader.Entry cancel() {
        return new ClientBlockReader.Entry(ClusterProtocol.COMMAND, 5, 2, 78L, CommandType.CANCEL.wireValue(), null);
    }

    /// Writes an output record's header into the scratch buffer.
    private Place header(final int kind, final long recordNumber, final long commandNumber, final int count,
            final long logPosition) {
        view.setMemory(0, ClusterProtocol.MAX_RECORD_LENGTH, (byte) 0);
        view.putLong(ClusterProtocol.OUT_EVENT_OFFSET, recordNumber);
        view.putLong(ClusterProtocol.OUT_COMMAND_OFFSET, commandNumber);
        view.putInt(ClusterProtocol.OUT_KIND_OFFSET, ClusterProtocol.versioned(kind));
        view.putInt(ClusterProtocol.OUT_SHARD_OFFSET, 9); // the cluster's own number, not the replica's
        view.putLong(ClusterProtocol.OUT_INCARNATION_OFFSET, FIRST);
        view.putInt(ClusterProtocol.OUT_COUNT_OFFSET, count);
        view.putLong(ClusterProtocol.OUT_POSITION_OFFSET, logPosition);
        return Place.of(FIRST, view, 0);
    }

    private void report(final int shard, final long recordNumber, final long commandNumber, final int count,
            final long logPosition, final MutableMatchingEvent event, final ClientBlockReader.Entry entry) {
        Place place = header(ClusterProtocol.OUT_EVENT, recordNumber, commandNumber, count, logPosition);
        int length = ClusterProtocol.OUT_BODY_OFFSET + codec.encodeEvent(event, scratch,
                ClusterProtocol.OUT_BODY_OFFSET);
        applier.apply(shard, place, view, 0, length, entry);
    }

    private static MutableMatchingEvent exec(final long orderId, final ExecType type, final long fill,
            final long leaves) {
        return new MutableMatchingEvent().eventType(EventType.EXEC_REPORT.wireValue()).orderId(orderId)
                .execType(type.wireValue()).fillQuantity(fill).leavesQuantity(leaves).clOrdId("");
    }

    @Test
    @DisplayName("an entry's block makes one record, at the entry's first output record, under the replica's shard")
    void aBlockMakesOneRecord() {
        ClientBlockReader.Entry entry = newOrder(block(ClientBlock.TYPE_ORDER, 40, "A", 100));

        report(1, 3, 2, 1, 512, exec(40, ExecType.NEW, 0, 100), entry);
        report(1, 4, 2, 2, 512, exec(40, ExecType.PARTIAL_FILL, 30, 70), entry);

        assertThat(records.size()).isEqualTo(1);
        OrderRecord record = records.find("S1", "A").get(0);
        assertThat(record.origin()).isEqualTo(new OrderRecord.Origin(1, 3, FIRST, 2, 1, 512, 40, 4, 5, 2));
        assertThat(record.openQuantity()).isEqualTo(70);
        assertThat(record.doneQuantity()).isEqualTo(30);
        assertThat(ClientBlock.decode(record.block(), 0, record.block().length)).isEqualTo(entry.block());
        assertThat(records.place(1).recordNumber()).isEqualTo(4);
        assertThat(records.place(1).shard()).as("the place keeps the cluster's own shard number").isEqualTo(9);
        assertThat(records.place(0)).isNull();
    }

    @Test
    @DisplayName("after a restart from a checkpoint written in the middle of an entry's records, the entry comes "
            + "again with its later records and makes no second record")
    void aRestartInTheMiddleOfAnEntry() throws IOException {
        ClientBlockReader.Entry entry = newOrder(block(ClientBlock.TYPE_ORDER, 40, "A", 100));
        report(0, 3, 2, 1, 512, exec(40, ExecType.NEW, 0, 100), entry);
        Path file = dir.resolve("mid.ckpt");
        CheckpointFile.write(records, file); // between the acknowledgement and the fill

        records = CheckpointFile.read(file, 2);
        applier = new RecordApplier(records);
        report(0, 4, 2, 2, 512, exec(40, ExecType.PARTIAL_FILL, 30, 70), entry);
        report(0, 5, 3, 1, 640, exec(40, ExecType.PARTIAL_FILL, 10, 60), cancel());

        assertThat(records.size()).as("one record, not two").isEqualTo(1);
        assertThat(records.clashes(0)).isZero();
        assertThat(records.find("S1", "A").get(0).doneQuantity()).isEqualTo(40);

        // The same records applied without the stop give the same checkpoint, byte for byte.
        OrderRecords straight = new OrderRecords(2);
        RecordApplier other = new RecordApplier(straight);
        applier = other;
        report(0, 3, 2, 1, 512, exec(40, ExecType.NEW, 0, 100), entry);
        report(0, 4, 2, 2, 512, exec(40, ExecType.PARTIAL_FILL, 30, 70), entry);
        report(0, 5, 3, 1, 640, exec(40, ExecType.PARTIAL_FILL, 10, 60), cancel());
        Path one = dir.resolve("restarted.ckpt");
        Path two = dir.resolve("straight.ckpt");
        CheckpointFile.write(records, one);
        CheckpointFile.write(straight, two);
        assertThat(Files.readAllBytes(one)).isEqualTo(Files.readAllBytes(two));
    }

    @Test
    @DisplayName("only an execution report is read as one: a phase change with an instrument's id where a report "
            + "has an order's changes nothing")
    void onlyExecutionReportsAreRead() {
        report(0, 3, 2, 1, 512, exec(40, ExecType.NEW, 0, 100), newOrder(block(ClientBlock.TYPE_ORDER, 40, "A", 100)));

        // A phase change for instrument 40: its exec type field holds a state, here one equal to CANCELLED's.
        report(0, 4, 3, 1, 640, new MutableMatchingEvent().eventType(EventType.PHASE_CHANGE.wireValue()).orderId(40)
                .execType(ExecType.CANCELLED.wireValue()).clOrdId(""), cancel());

        assertThat(records.size()).isEqualTo(1);
        assertThat(records.reportsPassedBy(0)).isZero();
        assertThat(records.place(0).recordNumber()).as("the record is still applied").isEqualTo(4);
    }

    @Test
    @DisplayName("a suspended order's record is made from its entry's block, with no report")
    void aSuspendedOrder() {
        Place place = header(ClusterProtocol.OUT_SUSPENDED, 3, 2, 1, 512);

        applier.apply(0, place, view, 0, ClusterProtocol.OUT_BODY_OFFSET, new ClientBlockReader.Entry(
                ClusterProtocol.SUSPENDED, 5, 2, 77L, 0, block(ClientBlock.TYPE_SUSPENDED, 41, "G", 25)));

        OrderRecord record = records.find("S1", "G").get(0);
        assertThat(record.suspended()).isTrue();
        assertThat(record.openQuantity()).isEqualTo(25);
    }

    @Test
    @DisplayName("a move's fence ends the instrument's records; any other migration record changes nothing")
    void aFenceEndsTheInstrumentsRecords() {
        report(0, 3, 2, 1, 512, exec(40, ExecType.NEW, 0, 100), newOrder(block(ClientBlock.TYPE_ORDER, 40, "A", 100)));

        Place copy = header(ClusterProtocol.OUT_MIGRATION, 4, 3, 1, 640);
        view.putInt(ClusterProtocol.OUT_BODY_OFFSET, ClusterProtocol.MIG_COPY);
        view.putInt(ClusterProtocol.OUT_BODY_OFFSET + 4, 4);
        applier.apply(0, copy, view, 0, ClusterProtocol.OUT_BODY_OFFSET + 16, cancel());
        assertThat(records.size()).isEqualTo(1);

        Place fence = header(ClusterProtocol.OUT_MIGRATION, 5, 4, 1, 768);
        view.putInt(ClusterProtocol.OUT_BODY_OFFSET, ClusterProtocol.MIG_FENCED);
        view.putInt(ClusterProtocol.OUT_BODY_OFFSET + 4, 4);
        applier.apply(0, fence, view, 0, ClusterProtocol.OUT_BODY_OFFSET + 16, cancel());

        assertThat(records.size()).isZero();
        assertThat(records.moved()).containsExactly(new OrderRecords.Moved(0, 4));
    }

    @Test
    @DisplayName("a record of another format version stops the replica, and is not applied")
    void anotherFormatVersionIsRefused() {
        Place place = header(ClusterProtocol.OUT_SUSPENDED, 3, 2, 1, 512);
        view.putInt(ClusterProtocol.OUT_KIND_OFFSET, ClusterProtocol.OUT_SUSPENDED); // version 0

        assertThatThrownBy(() -> applier.apply(0, place, view, 0, ClusterProtocol.OUT_BODY_OFFSET, cancel()))
                .isInstanceOfSatisfying(AggregationException.class,
                        e -> assertThat(e.reason()).isEqualTo(AggregationException.Reason.BAD_RECORD))
                .hasMessageContaining("format version 0");
        assertThat(records.place(0)).isNull();
    }

    /// A state without its places and times: the records, the used `ClOrdID`s, the sessions with
    /// their tails, and each producer's count and fence.
    private static String held(final OrderRecords state) {
        StringBuilder out = new StringBuilder();
        state.all().forEach(record -> out.append(record.origin()).append(' ').append(record.clOrdId()).append(' ')
                .append(record.openQuantity()).append(' ').append(record.doneQuantity()).append('\n'));
        state.readBack().used().forEach((key, used) -> out.append(key).append(' ').append(used.producerId())
                .append(' ').append(used.closed()).append('\n'));
        state.readBack().sessions().forEach((key, session) -> out.append(key).append(' ').append(session.loggedOn())
                .append(' ').append(session.sinceRecord()).append(' ').append(session.tail().size()).append('\n'));
        state.readBack().producers().forEach((key, producer) -> out.append(key).append(' ')
                .append(producer.highestCount()).append(' ').append(producer.fenceRecord()).append(' ')
                .append(producer.fenceEpoch()).append('\n'));
        return out.toString();
    }

    @Test
    @DisplayName("an alive record moves only its producer's last entry time, the shard's time and the place")
    void anAliveRecordMovesOnlyTheTime() {
        RecordFeed feed = new RecordFeed(new OrderRecords(2, 1_000, 100));
        feed.logon(0, 5, 2, 10, 1, "S1");
        feed.order(0, 5, 2, 11, RecordFeed.block(ClientBlock.TYPE_ORDER, 40, "S1", "A", 100));
        feed.alive(0, 6, 1, 12); // producer 6 is known, so that the next record adds no producer
        String before = held(feed.records());

        Place alive = feed.alive(0, 6, 1, 50);

        assertThat(held(feed.records())).isEqualTo(before);
        assertThat(feed.records().place(0)).isEqualTo(alive);
        assertThat(feed.readBack().producerOf(0, 6).lastEntryTime()).isEqualTo(50);
        assertThat(feed.readBack().producerOf(0, 5).lastEntryTime()).as("another producer's").isEqualTo(11);
        assertThat(feed.readBack().shardTime(0)).isEqualTo(50);
        assertThat(feed.readBack().shardTime(1)).isZero();
        assertThat(feed.records().reportsPassedBy(0)).isZero();
    }

    @Test
    @DisplayName("market data, a refresh's end, a change of incarnation and a suspended order's record change "
            + "nothing beyond the place, and what their entry's block makes")
    void recordsThatArePassedBy() {
        RecordFeed feed = new RecordFeed(new OrderRecords(2, 1_000, 100));
        feed.logon(0, 5, 2, 10, 1, "S1");
        feed.order(0, 5, 2, 11, RecordFeed.block(ClientBlock.TYPE_ORDER, 40, "S1", "A", 100));
        String before = held(feed.records());

        for (final int kind : new int[] {ClusterProtocol.OUT_MD, ClusterProtocol.OUT_REFRESHED,
            ClusterProtocol.OUT_INCARNATION, ClusterProtocol.OUT_SUSPENDED}) {
            // With a body of the order's id where a report has it: nothing of the body is read.
            Place place = feed.record(0, RecordFeed.command(5, 2, 12, 0, null), kind, 40, 0, 40, 0, 40, 0, 40, 0);
            assertThat(held(feed.records())).as("kind " + kind).isEqualTo(before);
            assertThat(feed.records().place(0)).isEqualTo(place);
        }
        assertThat(feed.records().reportsPassedBy(0)).isZero();

        // Market data as the first record of a new order's entry: the entry's block makes the record.
        ClientBlockReader.Entry entry = RecordFeed.order(5, 2, 13, RecordFeed.block(ClientBlock.TYPE_ORDER, 41, "S1",
                "B", 100));
        Place first = feed.record(0, entry, ClusterProtocol.OUT_MD, 7, 7);
        feed.record(0, entry, ClusterProtocol.OUT_MD, 7, 7);

        assertThat(feed.records().size()).isEqualTo(2);
        OrderRecord made = feed.records().find("S1", "B").get(0);
        assertThat(made.firstRecordNumber()).isEqualTo(first.recordNumber());
        assertThat(feed.readBack().used()).containsKey(new ReadBackState.UsedKey("S1", "B", 0, 41));
        assertThat(feed.readBack().producerOf(0, 5).highestCount()).isEqualTo(41);
        assertThat(feed.readBack().session(0, "S1").tail()).as("no report was added").hasSize(1);
    }
}
