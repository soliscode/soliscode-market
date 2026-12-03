/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.cluster.ClientBlockException.Reason;
import com.soliscode.market.cluster.OutputRecordingScan.Place;

import io.aeron.cluster.client.AeronCluster;
import io.aeron.cluster.codecs.MessageHeaderEncoder;
import io.aeron.cluster.codecs.SessionMessageHeaderEncoder;
import io.aeron.cluster.codecs.TimerEventEncoder;
import io.aeron.logbuffer.Header;
import io.aeron.protocol.DataHeaderFlyweight;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0520 (ADR 041, "Reading the block") — how the entries of a replay of the log are matched with
/// the places of output records, and what the reader refuses, naming the entry.
@Tag("unit")
class ClientBlockReaderTest {

    private static final long INCARNATION = 0xABCDEFL;
    private static final int SHARD = 3;
    private static final int PRODUCER = 9;
    private static final int EPOCH = 4;

    private final UnsafeBuffer message = new UnsafeBuffer(new byte[AeronCluster.SESSION_HEADER_LENGTH
            + ClusterProtocol.MAX_MESSAGE_LENGTH + 8]);
    private final List<ClientBlockReader.Entry> entries = new ArrayList<>();

    @Test
    @DisplayName("an order's entry gives its block, to every record of the entry; the entries between are passed")
    void anEntryGivesItsBlockToEachOfItsRecords() {
        List<Place> places = List.of(place(1, 320L, 1), place(2, 320L, 2), place(3, 640L, 1));
        ClientBlockReader.Walk walk = new ClientBlockReader.Walk(places, entries);
        byte[] block = block(ClientBlock.TYPE_ORDER, 77L, "CL-77");

        assertThat(feed(walk, 96L, ClusterProtocol.FENCE, new byte[0], 0)).as("before the first place").isTrue();
        assertThat(feed(walk, 320L, ClusterProtocol.COMMAND, block, ClusterProtocol.COMMAND_LENGTH)).isTrue();
        assertThat(entries).as("both records of the entry").hasSize(2);
        assertThat(feed(walk, 480L, ClusterProtocol.COMMAND, block, ClusterProtocol.COMMAND_LENGTH))
                .as("an entry that no place asks for").isTrue();
        assertThat(feed(walk, 640L, ClusterProtocol.SUSPENDED, block(ClientBlock.TYPE_SUSPENDED, 78L, "CL-78"), 0))
                .as("the last place: the replay stops").isFalse();
        walk.finish();

        assertThat(entries).hasSize(3);
        ClientBlockReader.Entry order = entries.get(0);
        assertThat(entries.get(1)).isSameAs(order);
        assertThat(order.kind()).isEqualTo(ClusterProtocol.COMMAND);
        assertThat(order.producerId()).isEqualTo(PRODUCER);
        assertThat(order.producerEpoch()).isEqualTo(EPOCH);
        assertThat(order.timestamp()).isEqualTo(320L * 1_000L);
        ClientBlock.Order read = order.block();
        assertThat(read).isNotNull();
        assertThat(read.type()).isEqualTo(ClientBlock.TYPE_ORDER);
        assertThat(read.order().orderId()).isEqualTo(77L);
        assertThat(read.order().clOrdId()).isEqualTo("CL-77");
        ClientBlock.Order suspended = entries.get(2).block();
        assertThat(entries.get(2).kind()).isEqualTo(ClusterProtocol.SUSPENDED);
        assertThat(suspended).isNotNull();
        assertThat(suspended.type()).isEqualTo(ClientBlock.TYPE_SUSPENDED);
    }

    @Test
    @DisplayName("an entry that has no block by design is not a refusal: a command alone, a fence, a move's entry")
    void anEntryWithNoBlockByDesign() {
        List<Place> places = List.of(place(1, 64L, 1), place(2, 128L, 1), place(3, 192L, 1));
        ClientBlockReader.Walk walk = new ClientBlockReader.Walk(places, entries);

        feed(walk, 64L, ClusterProtocol.COMMAND, new byte[0], ClusterProtocol.COMMAND_LENGTH);
        feed(walk, 128L, ClusterProtocol.FENCE, new byte[0], 0);
        feed(walk, 192L, ClusterProtocol.MIGRATE_APPLY, new byte[0], 20 + ClusterProtocol.COMMAND_LENGTH);
        walk.finish();

        assertThat(entries).hasSize(3).allSatisfy(entry -> assertThat(entry.block()).isNull());
        assertThat(entries.get(0).kind()).isEqualTo(ClusterProtocol.COMMAND);
        assertThat(entries.get(2).kind()).isEqualTo(ClusterProtocol.MIGRATE_APPLY);
    }

    @Test
    @DisplayName("a block of a version or a type that the reader does not know is refused, and the entry is named")
    void anUnknownVersionOrTypeIsRefusedAndNamed() {
        byte[] newer = block(ClientBlock.TYPE_ORDER, 5L, "C");
        newer[0] = 2;
        assertRefused(Reason.UNKNOWN_VERSION, newer, ClusterProtocol.COMMAND, ClusterProtocol.COMMAND_LENGTH,
                "version 2");

        byte[] cancel = block(ClientBlock.TYPE_SUSPENDED, 5L, "C");
        cancel[2] = ClientBlock.TYPE_SUSPENDED_CANCEL;
        assertRefused(Reason.UNKNOWN_TYPE, cancel, ClusterProtocol.SUSPENDED, 0, "type 3");

        byte[] lying = block(ClientBlock.TYPE_ORDER, 5L, "C");
        lying[4]++;
        assertRefused(Reason.BAD_LENGTH, lying, ClusterProtocol.COMMAND, ClusterProtocol.COMMAND_LENGTH, "says");
        assertRefused(Reason.BAD_LENGTH, new byte[5], ClusterProtocol.SUSPENDED, 0, "shortest");
    }

    private void assertRefused(final Reason reason, final byte[] block, final int kind, final int before,
            final String found) {
        entries.clear();
        ClientBlockReader.Walk walk = new ClientBlockReader.Walk(List.of(place(41, 4_096L, 2)), entries);
        assertThatThrownBy(() -> feed(walk, 4_096L, kind, block, before))
                .isInstanceOfSatisfying(ClientBlockException.class, e -> assertThat(e.reason()).isEqualTo(reason))
                .hasMessageContaining("shard " + SHARD)
                .hasMessageContaining("log position 4096")
                .hasMessageContaining("record 41")
                .hasMessageContaining("incarnation " + Long.toHexString(INCARNATION))
                .hasMessageContaining("command 1041")
                .hasMessageContaining("count 2")
                .hasMessageContaining(found);
        assertThat(entries).isEmpty();
    }

    @Test
    @DisplayName("an entry of another format version, or shorter than a header, is refused")
    void anEntryOfAnotherFormatIsRefused() {
        ClientBlockReader.Walk walk = new ClientBlockReader.Walk(List.of(place(1, 64L, 1)), entries);
        int at = sessionHeader(64L);
        message.putInt(at + ClusterProtocol.KIND_OFFSET, 1 << 24 | ClusterProtocol.COMMAND); // version 1, T-0533's
        assertThatThrownBy(() -> walk.onMessage(message, 0, at + ClusterProtocol.HEADER_LENGTH
                + ClusterProtocol.COMMAND_LENGTH, header(64L)))
                .isInstanceOfSatisfying(ClientBlockException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.OTHER_FORMAT))
                .hasMessageContaining("format version 1").hasMessageContaining("log position 64");

        ClientBlockReader.Walk shortWalk = new ClientBlockReader.Walk(List.of(place(1, 64L, 1)), entries);
        assertThatThrownBy(() -> shortWalk.onMessage(message, 0, at + ClusterProtocol.HEADER_LENGTH - 1, header(64L)))
                .isInstanceOfSatisfying(ClientBlockException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.BAD_LENGTH));
    }

    @Test
    @DisplayName("a place whose position ends no client's request is refused: passed, not a request, or never reached")
    void aPlaceThatEndsNoEntryIsRefused() {
        ClientBlockReader.Walk passed = new ClientBlockReader.Walk(List.of(place(1, 100L, 1)), entries);
        assertThatThrownBy(() -> feed(passed, 128L, ClusterProtocol.FENCE, new byte[0], 0))
                .isInstanceOfSatisfying(ClientBlockException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.NOT_AN_ENTRY))
                .hasMessageContaining("log position 100");

        ClientBlockReader.Walk timer = new ClientBlockReader.Walk(List.of(place(1, 64L, 1)), entries);
        new TimerEventEncoder().wrapAndApplyHeader(message, 0, new MessageHeaderEncoder()).correlationId(1L)
                .timestamp(2L);
        assertThatThrownBy(() -> timer.onMessage(message, 0, 32, header(64L)))
                .isInstanceOfSatisfying(ClientBlockException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.NOT_AN_ENTRY));

        ClientBlockReader.Walk unreached = new ClientBlockReader.Walk(List.of(place(1, 64L, 1), place(2, 96L, 1)),
                entries);
        feed(unreached, 64L, ClusterProtocol.FENCE, new byte[0], 0);
        assertThatThrownBy(unreached::finish)
                .isInstanceOfSatisfying(ClientBlockException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.NOT_AN_ENTRY))
                .hasMessageContaining("log position 96");
    }

    /// Gives the walk one client request that ends at a position: `before` bytes of body, then the block.
    private boolean feed(final ClientBlockReader.Walk walk, final long end, final int kind, final byte[] block,
            final int before) {
        int at = sessionHeader(end);
        message.putInt(at + ClusterProtocol.KIND_OFFSET, ClusterProtocol.versioned(kind));
        message.putInt(at + ClusterProtocol.PRODUCER_OFFSET, PRODUCER);
        message.putInt(at + ClusterProtocol.EPOCH_OFFSET, EPOCH);
        message.putLong(at + ClusterProtocol.REQUEST_OFFSET, 1L);
        message.setMemory(at + ClusterProtocol.HEADER_LENGTH, before, (byte) 0);
        message.putBytes(at + ClusterProtocol.HEADER_LENGTH + before, block);
        return walk.onMessage(message, 0, at + ClusterProtocol.HEADER_LENGTH + before + block.length, header(end));
    }

    /// Writes the cluster's header of a client's request; its time is its position times 1,000.
    private int sessionHeader(final long end) {
        new SessionMessageHeaderEncoder().wrapAndApplyHeader(message, 0, new MessageHeaderEncoder())
                .leadershipTermId(1L).clusterSessionId(2L).timestamp(end * 1_000L);
        return AeronCluster.SESSION_HEADER_LENGTH;
    }

    /// The header of a frame that ends at a position.
    private static Header header(final long end) {
        UnsafeBuffer frame = new UnsafeBuffer(new byte[64]);
        long start = (end - 1) & ~31L;
        frame.putInt(DataHeaderFlyweight.FRAME_LENGTH_FIELD_OFFSET, (int) (end - start));
        frame.putInt(DataHeaderFlyweight.TERM_OFFSET_FIELD_OFFSET, (int) start);
        Header header = new Header(0, 16);
        header.buffer(frame);
        header.offset(0);
        assertThat(header.position()).isEqualTo((end + 31) & ~31L);
        return header;
    }

    private static Place place(final long record, final long position, final int count) {
        return new Place(INCARNATION, INCARNATION, SHARD, 1_000L + record, count, record, position);
    }

    private static byte[] block(final int type, final long orderId, final String clOrdId) {
        ClientBlock block = new ClientBlock();
        OrderContext order = new OrderContext(orderId, clOrdId, 1, 1, 0, 2, 0, 100L, 10L, 0L, 0L, 1, 1, 0L, 0L, null,
                0L, (byte) 0, 0, 0L, 0);
        assertThat(block.encode(type, order, "ACC", "SENDER", "6")).isTrue();
        return Arrays.copyOf(block.bytes(), block.length());
    }
}
