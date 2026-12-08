/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.nio.charset.StandardCharsets;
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
    /// T-0543: the client's sequence number of the next entries fed.
    private long clientSequence;

    @Test
    @DisplayName("an order's entry gives its block, to every record of the entry; the entries between are passed")
    void anEntryGivesItsBlockToEachOfItsRecords() {
        List<Place> places = List.of(place(1, 320L, 1), place(2, 320L, 2), place(3, 640L, 1));
        ClientBlockReader.Walk walk = new ClientBlockReader.Walk(places, entries);
        byte[] block = block(ClientBlock.TYPE_ORDER, 77L, "CL-77");

        assertThat(feed(walk, 96L, ClusterProtocol.ALIVE, new byte[0], 0)).as("before the first place").isTrue();
        assertThat(feed(walk, 320L, ClusterProtocol.COMMAND, block, MatchingProtocol.COMMAND_LENGTH)).isTrue();
        assertThat(entries).as("both records of the entry").hasSize(2);
        assertThat(feed(walk, 480L, ClusterProtocol.COMMAND, block, MatchingProtocol.COMMAND_LENGTH))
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
        assertThat(order.clientSequence()).as("an entry that the producer made itself").isZero();
        assertThat(order.session()).isNull();
        assertThat(order.end()).isNull();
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
    @DisplayName("an entry with no block by design is not a refusal: a command alone, an alive entry, a move's entry")
    void anEntryWithNoBlockByDesign() {
        List<Place> places = List.of(place(1, 64L, 1), place(2, 128L, 1), place(3, 192L, 1));
        ClientBlockReader.Walk walk = new ClientBlockReader.Walk(places, entries);

        feed(walk, 64L, ClusterProtocol.COMMAND, new byte[0], MatchingProtocol.COMMAND_LENGTH);
        feed(walk, 128L, ClusterProtocol.ALIVE, new byte[0], 0);
        feed(walk, 192L, ClusterProtocol.MIGRATE_APPLY, new byte[0], 20 + MatchingProtocol.COMMAND_LENGTH);
        walk.finish();

        assertThat(entries).hasSize(3).allSatisfy(entry -> assertThat(entry.block()).isNull());
        assertThat(entries.get(0).kind()).isEqualTo(ClusterProtocol.COMMAND);
        assertThat(entries.get(2).kind()).isEqualTo(ClusterProtocol.MIGRATE_APPLY);
    }

    @Test
    @DisplayName("a block of a version or a type that the reader does not know is refused, and the entry is named")
    void anUnknownVersionOrTypeIsRefusedAndNamed() {
        byte[] newer = block(ClientBlock.TYPE_ORDER, 5L, "C");
        assertThat(newer[0]).as("T-0584: this release writes version 3").isEqualTo((byte) 3);
        newer[0] = 4;
        assertRefused(Reason.UNKNOWN_VERSION, newer, ClusterProtocol.COMMAND, MatchingProtocol.COMMAND_LENGTH,
                "version 4");
        byte[] older = block(ClientBlock.TYPE_ORDER, 5L, "C");
        older[0] = 1; // T-0520's block, which has no counted value: its texts are 8 bytes earlier
        assertRefused(Reason.UNKNOWN_VERSION, older, ClusterProtocol.COMMAND, MatchingProtocol.COMMAND_LENGTH,
                "version 1");

        byte[] cancel = block(ClientBlock.TYPE_SUSPENDED, 5L, "C");
        cancel[2] = ClientBlock.TYPE_SUSPENDED_CANCEL;
        assertRefused(Reason.UNKNOWN_TYPE, cancel, ClusterProtocol.SUSPENDED, 0, "type 3");

        byte[] lying = block(ClientBlock.TYPE_ORDER, 5L, "C");
        lying[4]++;
        assertRefused(Reason.BAD_LENGTH, lying, ClusterProtocol.COMMAND, MatchingProtocol.COMMAND_LENGTH, "says");
        assertRefused(Reason.BAD_LENGTH, new byte[5], ClusterProtocol.SUSPENDED, 0, "shortest");

        byte[] badBasis = block(ClientBlock.TYPE_ORDER, 5L, "C");
        badBasis[144] = 9; // T-0584: the notional basis's price basis, which no gateway writes
        assertRefused(Reason.BAD_VALUE, badBasis, ClusterProtocol.COMMAND, MatchingProtocol.COMMAND_LENGTH,
                "notional basis 9");
    }

    @Test
    @DisplayName("T-0543: an entry gives the client's sequence number, and a session's or an end's entry what it says")
    void anEntryGivesTheClientsSequenceNumberTheSessionAndTheEnd() {
        List<Place> places = List.of(place(1, 64L, 1), place(2, 128L, 1), place(3, 192L, 1), place(4, 256L, 1),
                place(5, 320L, 1), place(6, 384L, 1));
        ClientBlockReader.Walk walk = new ClientBlockReader.Walk(places, entries);

        clientSequence = 41L;
        feed(walk, 64L, ClusterProtocol.COMMAND, block(ClientBlock.TYPE_REPLACE, 77L, "CL-78"),
                MatchingProtocol.COMMAND_LENGTH);
        clientSequence = 42L;
        feed(walk, 128L, ClusterProtocol.SESSION_LOGON, session(5, "SENDER-é"), 0);
        clientSequence = 43L;
        feed(walk, 192L, ClusterProtocol.SESSION_LOGOFF, session(5, ""), 0);
        clientSequence = 44L;
        feed(walk, 256L, ClusterProtocol.SUSPENDED_END, end(4_242L, ClusterProtocol.END_CANCELLED, "CXL-é"), 0);
        clientSequence = 0L;
        feed(walk, 320L, ClusterProtocol.ALIVE, new byte[0], 0);
        clientSequence = Long.MAX_VALUE;
        feed(walk, 384L, ClusterProtocol.COMMAND, new byte[0], MatchingProtocol.COMMAND_LENGTH);
        walk.finish();

        assertThat(entries).hasSize(6);
        ClientBlockReader.Entry replace = entries.get(0);
        assertThat(replace.clientSequence()).isEqualTo(41L);
        ClientBlock.Order replaced = replace.block();
        assertThat(replaced).as("a replace's entry has its block").isNotNull();
        assertThat(replaced.type()).isEqualTo(ClientBlock.TYPE_REPLACE);
        assertThat(replaced.order().clOrdId()).isEqualTo("CL-78");
        ClientBlockReader.Entry logon = entries.get(1);
        assertThat(logon.kind()).isEqualTo(ClusterProtocol.SESSION_LOGON);
        assertThat(logon.clientSequence()).isEqualTo(42L);
        assertThat(logon.session()).isEqualTo(new ClientBlockReader.Session(5, "SENDER-é"));
        assertThat(logon.block()).isNull();
        assertThat(logon.end()).isNull();
        ClientBlockReader.Entry logoff = entries.get(2);
        assertThat(logoff.kind()).isEqualTo(ClusterProtocol.SESSION_LOGOFF);
        assertThat(logoff.clientSequence()).isEqualTo(43L);
        assertThat(logoff.session()).isEqualTo(new ClientBlockReader.Session(5, ""));
        ClientBlockReader.Entry ended = entries.get(3);
        assertThat(ended.kind()).isEqualTo(ClusterProtocol.SUSPENDED_END);
        assertThat(ended.clientSequence()).isEqualTo(44L);
        assertThat(ended.end())
                .as("the order, the reason, and the cancel's ClOrdID with its byte above 0x7F")
                .isEqualTo(new ClientBlockReader.SuspendedEnd(4_242L, ClusterProtocol.END_CANCELLED, "CXL-é"));
        assertThat(ended.session()).isNull();
        ClientBlockReader.Entry alive = entries.get(4);
        assertThat(alive.kind()).isEqualTo(ClusterProtocol.ALIVE);
        assertThat(alive.clientSequence()).isZero();
        assertThat(alive.session()).isNull();
        assertThat(alive.end()).isNull();
        assertThat(entries.get(5).clientSequence()).as("a cancel's").isEqualTo(Long.MAX_VALUE);
    }

    @Test
    @DisplayName("T-0543: a session entry or an end whose body is not of its length is refused, and named")
    void aSessionOrAnEndOfAWrongLengthIsRefused() {
        byte[] lying = session(5, "SENDER");
        lying[4]++; // says seven bytes, has six
        assertRefused(Reason.BAD_LENGTH, lying, ClusterProtocol.SESSION_LOGON, 0, "SenderCompID says 7 bytes");
        assertRefused(Reason.BAD_LENGTH, new byte[5], ClusterProtocol.SESSION_LOGOFF, 0, "a session entry");
        assertRefused(Reason.BAD_LENGTH, new byte[11], ClusterProtocol.SUSPENDED_END, 0, "a body of 11 bytes");
        assertRefused(Reason.BAD_LENGTH, new byte[13], ClusterProtocol.SUSPENDED_END, 0, "a body of 13 bytes");
        byte[] more = end(7L, ClusterProtocol.END_CANCELLED, "CXL-1");
        more[12]++; // says six bytes, has five
        assertRefused(Reason.BAD_LENGTH, more, ClusterProtocol.SUSPENDED_END, 0, "a body of 19 bytes");
        byte[] fewer = end(7L, ClusterProtocol.END_CANCELLED, "CXL-1");
        fewer[12]--;
        assertRefused(Reason.BAD_LENGTH, fewer, ClusterProtocol.SUSPENDED_END, 0, "a body of 19 bytes");
        // A ClOrdID longer than the limit, though its length agrees with the body.
        byte[] tooLong = end(7L, ClusterProtocol.END_CANCELLED, "C".repeat(ClusterProtocol.MAX_CLORDID_LENGTH + 1));
        assertRefused(Reason.BAD_LENGTH, tooLong, ClusterProtocol.SUSPENDED_END, 0, "a body of 79 bytes");
    }

    @Test
    @DisplayName("T-0543: an expiry's end has no ClOrdID, and a cancel's has the cancel's, of up to 64 bytes")
    void anEndGivesTheCancelsClOrdId() {
        String longest = "C".repeat(ClusterProtocol.MAX_CLORDID_LENGTH);
        ClientBlockReader.Walk walk = new ClientBlockReader.Walk(List.of(place(1, 64L, 1), place(2, 128L, 1)),
                entries);
        feed(walk, 64L, ClusterProtocol.SUSPENDED_END, end(5L, ClusterProtocol.END_EXPIRED, ""), 0);
        feed(walk, 128L, ClusterProtocol.SUSPENDED_END, end(6L, ClusterProtocol.END_CANCELLED, longest), 0);
        walk.finish();

        assertThat(entries.get(0).end()).isEqualTo(new ClientBlockReader.SuspendedEnd(5L,
                ClusterProtocol.END_EXPIRED, ""));
        assertThat(entries.get(1).end()).isEqualTo(new ClientBlockReader.SuspendedEnd(6L,
                ClusterProtocol.END_CANCELLED, longest));
    }

    /// A suspended end's body: the order, the reason, and the cancel's ClOrdID.
    private static byte[] end(final long orderId, final int reason, final String clOrdId) {
        byte[] text = clOrdId.getBytes(StandardCharsets.ISO_8859_1);
        byte[] body = new byte[Long.BYTES + Integer.BYTES + Short.BYTES + text.length];
        UnsafeBuffer view = new UnsafeBuffer(body);
        view.putLong(0, orderId);
        view.putInt(Long.BYTES, reason);
        view.putShort(Long.BYTES + Integer.BYTES, (short) text.length);
        view.putBytes(Long.BYTES + Integer.BYTES + Short.BYTES, text);
        return body;
    }

    @Test
    @DisplayName("the six-argument entry has no client sequence number, session or end")
    void theShortEntryHasNoneOfTheNewParts() {
        ClientBlockReader.Entry entry = new ClientBlockReader.Entry(ClusterProtocol.COMMAND, 1, 2, 3L, 4, null);
        assertThat(entry).isEqualTo(new ClientBlockReader.Entry(ClusterProtocol.COMMAND, 1, 2, 3L, 4, null, 0L, null,
                null));
    }

    /// A session entry's body: the session's number and its SenderCompID.
    private static byte[] session(final int number, final String senderCompId) {
        byte[] sender = senderCompId.getBytes(StandardCharsets.ISO_8859_1);
        byte[] body = new byte[Integer.BYTES + Short.BYTES + sender.length];
        UnsafeBuffer view = new UnsafeBuffer(body);
        view.putInt(0, number);
        view.putShort(Integer.BYTES, (short) sender.length);
        view.putBytes(Integer.BYTES + Short.BYTES, sender);
        return body;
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
        message.putInt(at + ClusterProtocol.KIND_OFFSET, 2 << 24 | ClusterProtocol.COMMAND); // version 2, T-0520's
        assertThatThrownBy(() -> walk.onMessage(message, 0, at + ClusterProtocol.HEADER_LENGTH
                + MatchingProtocol.COMMAND_LENGTH, header(64L)))
                .isInstanceOfSatisfying(ClientBlockException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.OTHER_FORMAT))
                .hasMessageContaining("format version 2").hasMessageContaining("log position 64");

        ClientBlockReader.Walk shortWalk = new ClientBlockReader.Walk(List.of(place(1, 64L, 1)), entries);
        assertThatThrownBy(() -> shortWalk.onMessage(message, 0, at + ClusterProtocol.HEADER_LENGTH - 1, header(64L)))
                .isInstanceOfSatisfying(ClientBlockException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.BAD_LENGTH));
    }

    @Test
    @DisplayName("a place whose position ends no client's request is refused: passed, not a request, or never reached")
    void aPlaceThatEndsNoEntryIsRefused() {
        ClientBlockReader.Walk passed = new ClientBlockReader.Walk(List.of(place(1, 100L, 1)), entries);
        assertThatThrownBy(() -> feed(passed, 128L, ClusterProtocol.ALIVE, new byte[0], 0))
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
        feed(unreached, 64L, ClusterProtocol.ALIVE, new byte[0], 0);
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
        message.putLong(at + ClusterProtocol.CLIENT_SEQUENCE_OFFSET, clientSequence);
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
