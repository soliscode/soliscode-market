/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.nio.ByteBuffer;
import java.util.Arrays;

import org.agrona.BufferUtil;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.cluster.ClientBlockReader;
import com.soliscode.market.cluster.ClusterProtocol;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0543 — makes output records as a shard writes them, each with its entry, and applies them to a
/// state through a [RecordApplier]. Every call applies one record. A record whose entry is not the
/// one of the shard's last record (by identity) starts a new entry: the next command number and the
/// next log position. The numbers are each shard's own, so two feeds that are given the same calls
/// of each shard make the same records, however the shards are interleaved.
final class RecordFeed {

    /// The incarnation of every record, unless a test sets another for a shard.
    static final long FIRST = 0x5151L;
    /// A cancel's command type on the wire.
    static final int CANCEL = CommandType.CANCEL.wireValue();
    /// A replace's command type on the wire.
    static final int REPLACE = CommandType.CANCEL_REPLACE.wireValue();

    private final SbeCodec codec = new SbeCodec();
    private final ByteBuffer scratch = BufferUtil.allocateDirectAligned(ClusterProtocol.MAX_RECORD_LENGTH, 64);
    private final UnsafeBuffer view = new UnsafeBuffer(scratch);
    private final long[] recordNumber;
    private final long[] commandNumber;
    private final long[] position;
    private final int[] count;
    private final long[] incarnation;
    private final ClientBlockReader.@Nullable Entry[] last;
    private OrderRecords records;
    private RecordApplier applier;
    private byte[] lastRecord = new byte[0];

    RecordFeed(final OrderRecords recordsArg) {
        int shards = recordsArg.shardCount();
        this.recordNumber = new long[shards];
        this.commandNumber = new long[shards];
        this.position = new long[shards];
        this.count = new int[shards];
        this.incarnation = new long[shards];
        Arrays.fill(incarnation, FIRST);
        this.last = new ClientBlockReader.Entry[shards];
        this.records = recordsArg;
        this.applier = new RecordApplier(recordsArg);
    }

    /// The state that the records are applied to.
    OrderRecords records() {
        return records;
    }

    /// The state's read-back part.
    ReadBackState readBack() {
        return records.readBack();
    }

    /// Goes on with another state (one read from a checkpoint), where the shards' records left off.
    void on(final OrderRecords other) {
        this.records = other;
        this.applier = new RecordApplier(other);
    }

    /// The records of a shard are of another incarnation from now on.
    void incarnation(final int shard, final long value) {
        incarnation[shard] = value;
    }

    /// The bytes of the record that was applied last, header included.
    byte[] lastRecord() {
        return lastRecord.clone();
    }

    private Place header(final int shard, final ClientBlockReader.Entry entry, final int kind) {
        if (entry != last[shard]) {
            last[shard] = entry;
            commandNumber[shard]++;
            position[shard] += 128;
            count[shard] = 0;
        }
        count[shard]++;
        recordNumber[shard]++;
        view.setMemory(0, ClusterProtocol.MAX_RECORD_LENGTH, (byte) 0);
        view.putLong(ClusterProtocol.OUT_EVENT_OFFSET, recordNumber[shard]);
        view.putLong(ClusterProtocol.OUT_COMMAND_OFFSET, commandNumber[shard]);
        view.putInt(ClusterProtocol.OUT_KIND_OFFSET, ClusterProtocol.versioned(kind));
        view.putInt(ClusterProtocol.OUT_SHARD_OFFSET, 9); // the cluster's own number, not the replica's
        view.putLong(ClusterProtocol.OUT_INCARNATION_OFFSET, incarnation[shard]);
        view.putInt(ClusterProtocol.OUT_COUNT_OFFSET, count[shard]);
        view.putLong(ClusterProtocol.OUT_POSITION_OFFSET, position[shard]);
        return Place.of(FIRST, view, 0);
    }

    private Place apply(final int shard, final Place place, final int length, final ClientBlockReader.Entry entry) {
        lastRecord = new byte[length];
        view.getBytes(0, lastRecord);
        applier.apply(shard, place, view, 0, length, entry);
        return place;
    }

    /// Applies an event's record ([ClusterProtocol#OUT_EVENT]).
    Place event(final int shard, final ClientBlockReader.Entry entry, final MutableMatchingEvent event) {
        Place place = header(shard, entry, ClusterProtocol.OUT_EVENT);
        int length = ClusterProtocol.OUT_BODY_OFFSET + codec.encodeEvent(event, scratch,
                ClusterProtocol.OUT_BODY_OFFSET);
        return apply(shard, place, length, entry);
    }

    /// Applies a record of a kind with a body of ints (none for a header alone).
    Place record(final int shard, final ClientBlockReader.Entry entry, final int kind, final int... body) {
        Place place = header(shard, entry, kind);
        for (int i = 0; i < body.length; i++) {
            view.putInt(ClusterProtocol.OUT_BODY_OFFSET + i * Integer.BYTES, body[i]);
        }
        return apply(shard, place, ClusterProtocol.OUT_BODY_OFFSET + body.length * Integer.BYTES, entry);
    }

    /// Applies a fence record: the shard gave a producer an epoch at a time.
    Place fence(final int shard, final int producer, final int epoch, final long time) {
        return record(shard, new ClientBlockReader.Entry(ClusterProtocol.OPEN_EPOCH, producer, 0, time, 0, null),
                ClusterProtocol.OUT_FENCE, producer, epoch);
    }

    /// A new order of a producer with its acknowledgement: the entry and one record.
    Place order(final int shard, final int producer, final int epoch, final long time, final ClientBlock.Order block) {
        return event(shard, order(producer, epoch, time, block), exec(block.order().orderId(), ExecType.NEW, 0, 0,
                block.order().quantity(), block.order().clOrdId()));
    }

    /// A session's logon entry with its record.
    Place logon(final int shard, final int producer, final int epoch, final long time, final int number,
            final String sender) {
        return record(shard, session(true, producer, epoch, time, number, sender), ClusterProtocol.OUT_SESSION);
    }

    /// A session's logoff entry with its record.
    Place logoff(final int shard, final int producer, final int epoch, final long time, final int number,
            final String sender) {
        return record(shard, session(false, producer, epoch, time, number, sender), ClusterProtocol.OUT_SESSION);
    }

    /// An alive entry of a producer with its record.
    Place alive(final int shard, final int producer, final int epoch, final long time) {
        return record(shard, new ClientBlockReader.Entry(ClusterProtocol.ALIVE, producer, epoch, time, 0, null),
                ClusterProtocol.OUT_ALIVE);
    }

    // --- Blocks, entries and events ---

    /// A decoded client block of an order of session 1 on instrument 4, at the price 1,000.
    static ClientBlock.Order block(final int type, final long orderId, final String sender, final String clOrdId,
            final long quantity) {
        ClientBlock encoder = new ClientBlock();
        OrderContext order = new OrderContext(orderId, clOrdId, 4, 1, 0, 0, 1, 1_000L, quantity, 0L, 0L, 7, 3, 0L, 9L,
                null, 0L, (byte) 0, 0, 0L, 0);
        assertThat(encoder.encode(type, order, "ACC", sender, null)).isTrue();
        encoder.counted(quantity * 1_000L);
        return ClientBlock.decode(Arrays.copyOf(encoder.bytes(), encoder.length()), 0, encoder.length());
    }

    /// T-0584: a decoded client block of an order of session 1 and firm 3 on instrument 4, at the
    /// price 1,000, of an account, on a side, with what the gateway counted for its firm and the
    /// notional basis it applies.
    static ClientBlock.Order counted(final int type, final long orderId, final String sender, final String clOrdId,
            final long quantity, final int side, final int account, final long firmCounted,
            final boolean restingCounted, final NotionalBasis basis) {
        ClientBlock encoder = new ClientBlock();
        OrderContext order = new OrderContext(orderId, clOrdId, 4, 1, side, 0, 1, 1_000L, quantity, 0L, 0L, account,
                3, 0L, 9L, null, 0L, (byte) 0, 0, 0L, 0);
        assertThat(encoder.encode(type, order, "ACC", sender, null)).isTrue();
        encoder.counted(quantity * 1_000L);
        encoder.firmCounts(firmCounted, restingCounted, basis);
        return ClientBlock.decode(Arrays.copyOf(encoder.bytes(), encoder.length()), 0, encoder.length());
    }

    /// A block's bytes, as the log holds them.
    static byte[] bytes(final ClientBlock.Order block) {
        ClientBlock encoder = new ClientBlock();
        assertThat(encoder.encode(block.type(), block.order(), block.account(), block.senderCompId(),
                block.execInstText())).isTrue();
        encoder.counted(block.counted());
        encoder.firmCounts(block.firmCounted(), block.restingCounted(), block.basis());
        return Arrays.copyOf(encoder.bytes(), encoder.length());
    }

    /// T-0584: the bytes of a valid block of an order that counts nothing in the totals, for a test
    /// that makes records by hand: a record decodes its block for the totals.
    static byte[] anyBlock(final long orderId, final String clOrdId) {
        return bytes(block(ClientBlock.TYPE_ORDER, orderId, "S1", clOrdId, 100));
    }

    /// T-0584: as [#anyBlock], about a given length: its account text fills it out.
    static byte[] paddedBlock(final long orderId, final String clOrdId, final int length) {
        ClientBlock encoder = new ClientBlock();
        OrderContext order = new OrderContext(orderId, clOrdId, 4, 1, 0, 0, 1, 1_000L, 100, 0L, 0L, 7, 3, 0L, 9L,
                null, 0L, (byte) 0, 0, 0L, 0);
        int fill = Math.max(1, length - ClientBlock.MIN_LENGTH - clOrdId.length() - 2);
        assertThat(encoder.encode(ClientBlock.TYPE_ORDER, order, "A".repeat(fill), "S1", null)).isTrue();
        return Arrays.copyOf(encoder.bytes(), encoder.length());
    }

    /// A new order's entry.
    static ClientBlockReader.Entry order(final int producer, final int epoch, final long time,
            final ClientBlock.Order block) {
        return new ClientBlockReader.Entry(ClusterProtocol.COMMAND, producer, epoch, time,
                CommandType.NEW_ORDER.wireValue(), block);
    }

    /// A suspended order's entry.
    static ClientBlockReader.Entry suspended(final int producer, final int epoch, final long time,
            final ClientBlock.Order block) {
        return new ClientBlockReader.Entry(ClusterProtocol.SUSPENDED, producer, epoch, time, 0, block);
    }

    /// A command's entry: a cancel's, an admin's, or a replace's with its block or without one.
    static ClientBlockReader.Entry command(final int producer, final int epoch, final long time, final int type,
            final ClientBlock.@Nullable Order block) {
        return new ClientBlockReader.Entry(ClusterProtocol.COMMAND, producer, epoch, time, type, block);
    }

    /// A session's logon or logoff entry.
    static ClientBlockReader.Entry session(final boolean logon, final int producer, final int epoch, final long time,
            final int number, final String sender) {
        return new ClientBlockReader.Entry(logon ? ClusterProtocol.SESSION_LOGON : ClusterProtocol.SESSION_LOGOFF,
                producer, epoch, time, 0, null, 0L, new ClientBlockReader.Session(number, sender), null);
    }

    /// The entry of a suspended order's end by its expiry: it carries no `ClOrdID`.
    static ClientBlockReader.Entry end(final int producer, final int epoch, final long time, final long orderId) {
        return new ClientBlockReader.Entry(ClusterProtocol.SUSPENDED_END, producer, epoch, time, 0, null, 0L, null,
                new ClientBlockReader.SuspendedEnd(orderId, ClusterProtocol.END_EXPIRED, ""));
    }

    /// The entry of a suspended order's end by its client's cancel, with the cancel's `ClOrdID`.
    static ClientBlockReader.Entry cancelled(final int producer, final int epoch, final long time, final long orderId,
            final String clOrdId) {
        return new ClientBlockReader.Entry(ClusterProtocol.SUSPENDED_END, producer, epoch, time, 0, null, 0L, null,
                new ClientBlockReader.SuspendedEnd(orderId, ClusterProtocol.END_CANCELLED, clOrdId));
    }

    /// An execution report.
    static MutableMatchingEvent exec(final long orderId, final ExecType type, final long fill, final long price,
            final long leaves, final String clOrdId) {
        return new MutableMatchingEvent().eventType(EventType.EXEC_REPORT.wireValue()).orderId(orderId)
                .execType(type.wireValue()).fillQuantity(fill).fillPrice(price).leavesQuantity(leaves)
                .clOrdId(clOrdId);
    }

    /// The engine's refusal of a cancel or a replace.
    static MutableMatchingEvent refusal(final long orderId, final int commandType, final String clOrdId) {
        return exec(orderId, ExecType.REJECTED, 0, 0, 0, clOrdId).refusal(commandType, 1);
    }

    /// T-0523: a shard's `DAY_CLOSED` record of an outcome ([com.soliscode.market.api.DayClose]), with no
    /// venue command id.
    static MutableMatchingEvent dayEnd(final int outcome) {
        return dayClosed(outcome, 0L, 0L, 0L, 0L);
    }

    /// T-0523: a shard's `DAY_CLOSED` record: the command's date, the closed date before and after,
    /// the outcome and the venue command id.
    static MutableMatchingEvent dayClosed(final int outcome, final long date, final long before, final long after,
            final long id) {
        return new MutableMatchingEvent().eventType(EventType.DAY_CLOSED.wireValue()).execType(outcome)
                .fillPrice(date).cumulativeQuantity(before).fillQuantity(after).fillId(id).clOrdId("");
    }

    /// Gives a state a report directly, without an applier: the report of an entry with no block, of
    /// producer 9, as the record of the given number.
    static void report(final OrderRecords records, final int shard, final long recordNumber,
            final MutableMatchingEvent event) {
        records.report(shard, new Place(FIRST, FIRST, shard, recordNumber, 1, recordNumber, recordNumber * 64),
                event, command(9, 2, 0L, CANCEL, null), new byte[] {(byte) recordNumber}, null, "");
    }
}
