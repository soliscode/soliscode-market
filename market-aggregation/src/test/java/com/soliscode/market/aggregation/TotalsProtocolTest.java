/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.ByteArrayOutputStream;
import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.Side;
import com.soliscode.market.cluster.OutputRecordingScan.Place;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0584 (ADR 058, section 3): a subscription request, and a publication's body and messages.
@Tag("unit")
class TotalsProtocolTest {

    private static final long FIRST = 0x3131L;

    /// A state of two shards with rows of producers 1 and 2 in every table, at places on both shards.
    private static OrderRecords state() {
        OrderRecords records = new OrderRecords(2);
        Totals totals = records.totals();
        totals.open(new Totals.Counted(3, 1, 5_000L, 1L));
        totals.open(new Totals.Counted(3, 2, 700L, 2L));
        totals.open(new Totals.Counted(4, 2, 100L, 0L));
        totals.fill(new Totals.Filler(7, 4, 1, Side.BUY.wireValue(), NotionalBasis.DEFAULT), 0, 10, 1_000L);
        totals.fill(new Totals.Filler(7, 4, 2, Side.SELL.wireValue(), NotionalBasis.DEFAULT), 1, 3, 2_000L);
        records.applied(0, new Place(FIRST, FIRST + 1, 9, 40, 1, 40, 4_000));
        records.applied(1, new Place(FIRST, FIRST + 2, 9, 17, 1, 17, 1_700));
        return records;
    }

    @Test
    @DisplayName("a body reads back as written: the places and each table's rows, in key order")
    void bodyRoundTrip() {
        OrderRecords state = state();
        TotalsProtocol.Body body = TotalsProtocol.readBody(TotalsProtocol.whole(state).bodyFor(99));

        assertThat(body.records()).containsExactly(40L, 17L);
        assertThat(body.incarnations()).containsExactly(FIRST + 1, FIRST + 2);
        assertThat(body.firms()).containsExactly(
                new TotalsProtocol.FirmRow(new Totals.FirmKey(3, 1), new Totals.Values(5_000L, 1L)),
                new TotalsProtocol.FirmRow(new Totals.FirmKey(3, 2), new Totals.Values(700L, 2L)),
                new TotalsProtocol.FirmRow(new Totals.FirmKey(4, 2), new Totals.Values(100L, 0L)));
        assertThat(body.positions()).containsExactly(
                new TotalsProtocol.PositionRow(new Totals.PositionKey(7, 4, 1), new Totals.Values(10L, 0L)),
                new TotalsProtocol.PositionRow(new Totals.PositionKey(7, 4, 2), new Totals.Values(0L, 3L)));
        assertThat(body.volumes()).extracting(TotalsProtocol.VolumeRow::key).containsExactly(
                new Totals.VolumeKey(7, 4, 1, 0), new Totals.VolumeKey(7, 4, 2, 1));
        assertThat(body.volumes().get(1).values())
                .isEqualTo(new Totals.Values(3L, NotionalBasis.DEFAULT.notional(3, 2_000L)));
    }

    @Test
    @DisplayName("a subscriber's body leaves out its own producer's rows, and only those")
    void bodyForLeavesOutTheSubscriber() {
        TotalsProtocol.Snapshot whole = TotalsProtocol.whole(state());

        TotalsProtocol.Body forTwo = TotalsProtocol.readBody(whole.bodyFor(2));

        assertThat(forTwo.firms()).extracting(TotalsProtocol.FirmRow::key).containsExactly(new Totals.FirmKey(3, 1));
        assertThat(forTwo.positions()).extracting(TotalsProtocol.PositionRow::key)
                .containsExactly(new Totals.PositionKey(7, 4, 1));
        assertThat(forTwo.volumes()).extracting(TotalsProtocol.VolumeRow::key)
                .containsExactly(new Totals.VolumeKey(7, 4, 1, 0));
        assertThat(forTwo.records()).as("the places are every subscriber's").containsExactly(40L, 17L);
    }

    @Test
    @DisplayName("the changes hold the changed rows only, a removed one with its values at 0, and an empty "
            + "state has a body of places alone")
    void changesIncludeRemovedRows() {
        OrderRecords state = state();
        state.totals().clearChanges();
        state.totals().close(new Totals.Counted(3, 1, 5_000L, 1L));
        state.totals().open(new Totals.Counted(4, 2, 50L, 0L));

        TotalsProtocol.Snapshot changes = TotalsProtocol.changes(state);

        assertThat(changes.whole()).isFalse();
        assertThat(changes.firms()).containsExactly(
                new TotalsProtocol.FirmRow(new Totals.FirmKey(3, 1), Totals.Values.ZERO),
                new TotalsProtocol.FirmRow(new Totals.FirmKey(4, 2), new Totals.Values(150L, 0L)));
        assertThat(changes.positions()).isEmpty();
        assertThat(changes.volumes()).isEmpty();
        assertThat(TotalsProtocol.readBody(changes.bodyFor(9)).firms()).isEqualTo(changes.firms());

        TotalsProtocol.Body empty = TotalsProtocol.readBody(TotalsProtocol.whole(new OrderRecords(3)).bodyFor(1));
        assertThat(empty.records()).containsExactly(0L, 0L, 0L);
        assertThat(empty.firms()).isEmpty();
    }

    @Test
    @DisplayName("a large body is cut into messages of at most 32 KiB of body each, at the right offsets, that "
            + "share the start id, the sequence and the kind; a small one is one message")
    void messagesChunkABody() {
        byte[] body = new byte[TotalsProtocol.CHUNK_LENGTH * 2 + 1_000];
        for (int i = 0; i < body.length; i++) {
            body[i] = (byte) (i * 31);
        }

        List<byte[]> messages = TotalsProtocol.messages(0xABCDL, 77L, TotalsProtocol.WHOLE, body);

        assertThat(messages).hasSize(3);
        ByteArrayOutputStream joined = new ByteArrayOutputStream();
        int expectedAt = 0;
        for (final byte[] message : messages) {
            UnsafeBuffer view = new UnsafeBuffer(message);
            assertThat(view.getInt(TotalsProtocol.TYPE_OFFSET)).isEqualTo(TotalsProtocol.PUBLICATION);
            assertThat(view.getInt(TotalsProtocol.VERSION_OFFSET)).isEqualTo(ReadBackProtocol.VERSION);
            assertThat(view.getLong(TotalsProtocol.START_ID_OFFSET)).isEqualTo(0xABCDL);
            assertThat(view.getLong(TotalsProtocol.SEQUENCE_OFFSET)).isEqualTo(77L);
            assertThat(view.getInt(TotalsProtocol.KIND_OFFSET)).isEqualTo(TotalsProtocol.WHOLE);
            assertThat(view.getInt(TotalsProtocol.TOTAL_OFFSET)).isEqualTo(body.length);
            assertThat(view.getInt(TotalsProtocol.CHUNK_OFFSET_OFFSET)).isEqualTo(expectedAt);
            int length = view.getInt(TotalsProtocol.CHUNK_LENGTH_OFFSET);
            assertThat(length).isLessThanOrEqualTo(TotalsProtocol.CHUNK_LENGTH);
            assertThat(message).hasSize(TotalsProtocol.HEADER_LENGTH + length);
            joined.write(message, TotalsProtocol.HEADER_LENGTH, length);
            expectedAt += length;
        }
        assertThat(joined.toByteArray()).isEqualTo(body);

        byte[] small = TotalsProtocol.whole(state()).bodyFor(1);
        List<byte[]> one = TotalsProtocol.messages(1L, 2L, TotalsProtocol.CHANGES, small);
        assertThat(one).hasSize(1);
        assertThat(new UnsafeBuffer(one.get(0)).getInt(TotalsProtocol.KIND_OFFSET)).isEqualTo(TotalsProtocol.CHANGES);
        assertThat(TotalsProtocol.messages(1L, 2L, TotalsProtocol.CHANGES, new byte[TotalsProtocol.CHUNK_LENGTH]))
                .as("exactly one chunk's worth").hasSize(1);
    }

    @Test
    @DisplayName("a subscription request reads back as written; another type, another version or a short one is "
            + "not read")
    void subscriptionRequest() {
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[256]);
        int length = TotalsProtocol.subscribe(buffer, 6, true, TotalsProtocol.PUBLICATION_STREAM_ID,
                "aeron:udp?endpoint=localhost:4000");

        assertThat(TotalsProtocol.readRequest(buffer, 0, length)).isEqualTo(new TotalsProtocol.Request(6, true,
                TotalsProtocol.PUBLICATION_STREAM_ID, "aeron:udp?endpoint=localhost:4000"));
        int noWhole = TotalsProtocol.subscribe(buffer, 7, false, 99, "x");
        assertThat(TotalsProtocol.readRequest(buffer, 0, noWhole)).isEqualTo(new TotalsProtocol.Request(7, false, 99,
                "x"));

        length = TotalsProtocol.subscribe(buffer, 6, true, 99, "aeron:udp?endpoint=localhost:4000");
        assertThat(TotalsProtocol.readRequest(buffer, 0, length - 1)).as("the channel cut short").isNull();
        assertThat(TotalsProtocol.readRequest(buffer, 0, TotalsProtocol.CHANNEL_OFFSET)).as("no channel length")
                .isNull();
        buffer.putInt(TotalsProtocol.VERSION_OFFSET, ReadBackProtocol.VERSION - 1);
        assertThat(TotalsProtocol.readRequest(buffer, 0, length)).as("another version").isNull();
        buffer.putInt(TotalsProtocol.VERSION_OFFSET, ReadBackProtocol.VERSION);
        buffer.putInt(TotalsProtocol.TYPE_OFFSET, TotalsProtocol.PUBLICATION);
        assertThat(TotalsProtocol.readRequest(buffer, 0, length)).as("another type").isNull();
        buffer.putInt(TotalsProtocol.TYPE_OFFSET, TotalsProtocol.SUBSCRIBE);
        buffer.putInt(TotalsProtocol.CHANNEL_OFFSET, -1);
        assertThat(TotalsProtocol.readRequest(buffer, 0, length)).as("a negative channel length").isNull();
    }
}
