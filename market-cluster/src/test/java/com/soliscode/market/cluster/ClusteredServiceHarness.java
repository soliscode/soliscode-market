/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import org.agrona.BufferUtil;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.Transport;
import com.soliscode.market.matching.SnapshotBuffer;
import com.soliscode.market.matching.VenueSnapshots;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import io.aeron.DirectBufferVector;
import io.aeron.cluster.service.ClientSession;
import io.aeron.logbuffer.BufferClaim;
import io.aeron.logbuffer.Header;

import static org.assertj.core.api.Assertions.assertThat;

/// The harness of [MatchingClusteredServiceTest] and [VenueCommandServiceTest]: one member that is not
/// started, given each request as the cluster would, and the helpers that read what it did.
abstract class ClusteredServiceHarness {

    static final int PRODUCER = 7;
    /// T-0543: the producer of the operator's fork tool, which opens no epoch.
    static final int FORKER = 9;
    /// T-0511: the log incarnation the harness gives each member, without a proposal.
    static final long INCARNATION = 0x1234_5678_9ABC_DEF1L;
    static final int MOVING = 1;
    static final int STAYING = 2;
    static final int TARGET_OWN = 3;
    static final String MANUAL = "aeron:udp?control-mode=manual";

    final UnsafeBuffer ingress = new UnsafeBuffer(BufferUtil.allocateDirectAligned(
            ClusterProtocol.MAX_MESSAGE_LENGTH, 64));
    final ByteBuffer encodeBuffer = BufferUtil.allocateDirectAligned(ClusterProtocol.MAX_MESSAGE_LENGTH, 64);
    final UnsafeBuffer encodeView = new UnsafeBuffer(encodeBuffer);
    final SbeCodec codec = new SbeCodec();
    final Header header = new Header(0, 16).buffer(new UnsafeBuffer(new byte[64])).offset(0);
    final RecordingSession session = new RecordingSession();
    long nextOrderId = 100;

    void replay(final Member member, final long from, final long to) {
        ingress.putLong(ClusterProtocol.HEADER_LENGTH, from);
        ingress.putLong(ClusterProtocol.HEADER_LENGTH + 8, to);
        member.controlAs(0, ClusterProtocol.REPLAY, 16);
    }

    /// Writes the body of one of T-0543's entries into the ingress buffer, and returns its length.
    int body(final int kind) {
        if (kind == ClusterProtocol.SESSION_LOGON || kind == ClusterProtocol.SESSION_LOGOFF) {
            return session(5, "SENDER-1");
        }
        if (kind == ClusterProtocol.SUSPENDED_END) {
            return end("");
        }
        return 0;
    }

    /// Writes a suspended end's body into the ingress buffer, and returns its length.
    int end(final String clOrdId) {
        int at = ClusterProtocol.HEADER_LENGTH;
        ingress.putLong(at, 4_242L);
        ingress.putInt(at + Long.BYTES, ClusterProtocol.END_CANCELLED);
        ingress.putShort(at + Long.BYTES + Integer.BYTES, (short) clOrdId.length());
        ingress.putStringWithoutLengthAscii(at + Long.BYTES + Integer.BYTES + Short.BYTES, clOrdId);
        return Long.BYTES + Integer.BYTES + Short.BYTES + clOrdId.length();
    }

    /// Writes a session entry's body into the ingress buffer, and returns its length.
    int session(final int number, final String senderCompId) {
        int at = ClusterProtocol.HEADER_LENGTH;
        ingress.putInt(at, number);
        ingress.putShort(at + Integer.BYTES, (short) senderCompId.length());
        ingress.putStringWithoutLengthAscii(at + Integer.BYTES + Short.BYTES, senderCompId);
        return Integer.BYTES + Short.BYTES + senderCompId.length();
    }

    // ---- helpers ----

    /// A client block of a given length: an order whose ClOrdID fills what the fixed part leaves.
    static byte[] block(final int type, final int length) {
        ClientBlock block = new ClientBlock();
        OrderContext order = new OrderContext(4_242L, "C".repeat(length - ClientBlock.MIN_LENGTH), MOVING, 1, 0, 2, 0,
                100L, 10L, 0L, 0L, 1, 1, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        assertThat(block.encode(type, order, null, null, null)).isTrue();
        assertThat(block.length()).isEqualTo(length);
        return Arrays.copyOf(block.bytes(), block.length());
    }

    /// A command with a client block behind it; with a length of 0, the command alone.
    void commandWithBlock(final Member member, final long requestNumber,
            final MutableMatchingCommand command, final byte[] block, final int blockLength) {
        int length = codec.encode(command, encodeBuffer, 0);
        ingress.putBytes(ClusterProtocol.HEADER_LENGTH, encodeView, 0, length);
        ingress.putBytes(ClusterProtocol.HEADER_LENGTH + length, block, 0, blockLength);
        member.send(ClusterProtocol.COMMAND, requestNumber, length + blockLength);
    }

    void suspended(final Member member, final long requestNumber, final byte[] block,
            final int blockLength) {
        ingress.putBytes(ClusterProtocol.HEADER_LENGTH, block, 0, blockLength);
        member.send(ClusterProtocol.SUSPENDED, requestNumber, blockLength);
    }

    void propose(final Member member, final long incarnation) {
        ingress.putLong(ClusterProtocol.HEADER_LENGTH, incarnation);
        member.control(ClusterProtocol.INCARNATION, 8);
    }

    /// A fork, as the operator's tool sends it: not numbered, from a producer with no epoch.
    void fork(final Member member, final long incarnation, final long boundary) {
        ingress.putLong(ClusterProtocol.HEADER_LENGTH, incarnation);
        ingress.putLong(ClusterProtocol.HEADER_LENGTH + 8, boundary);
        member.controlAs(FORKER, ClusterProtocol.FORK, 16);
    }

    long canonicalDigest(final Member member) {
        member.control(MatchingClusteredService.DIGEST, 0);
        return member.service.canonicalDigest();
    }

    /// The venue's books and bust index, without the service's command number (the canonical digest
    /// holds it, so it changes with every command).
    static byte[] venueBytes(final Member member) {
        SnapshotBuffer out = SnapshotBuffer.forWriting().reset(true);
        VenueSnapshots.write(out, 0L, member.venue.instruments(), member.venue.admin());
        return out.toByteArray();
    }

    /// The matching event of the member's last output record.
    MatchingEvent lastEvent(final Member member) {
        UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        int length = member.service.outputRecord(member.service.eventNumber(), record);
        assertThat(ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET)))
                .isEqualTo(ClusterProtocol.OUT_EVENT);
        ByteBuffer body = BufferUtil.allocateDirectAligned(ClusterProtocol.MAX_RECORD_LENGTH, 64);
        new UnsafeBuffer(body).putBytes(0, record, ClusterProtocol.OUT_BODY_OFFSET,
                length - ClusterProtocol.OUT_BODY_OFFSET);
        return new SbeCodec().decode(body, 0);
    }

    void addDestination(final Member member, final String endpoint) {
        int length = ingress.putStringAscii(ClusterProtocol.HEADER_LENGTH, endpoint);
        member.control(ClusterProtocol.ADD_OUTPUT_DESTINATION, length);
    }

    void command(final Member member, final long requestNumber, final MutableMatchingCommand command) {
        commandIn(member, member.epoch, requestNumber, command);
    }

    /// A command in a given epoch, which may not be the one that the member last gave.
    void commandIn(final Member member, final int epoch, final long requestNumber,
            final MutableMatchingCommand command) {
        int length = codec.encode(command, encodeBuffer, 0);
        ingress.putBytes(ClusterProtocol.HEADER_LENGTH, encodeView, 0, length);
        member.sendIn(ClusterProtocol.COMMAND, epoch, requestNumber, length);
    }

    /// A migration request whose body is the instrument and a long.
    void request(final Member member, final int kind, final long requestNumber, final int instrumentId,
            final long value) {
        ingress.putInt(ClusterProtocol.HEADER_LENGTH, instrumentId);
        ingress.putLong(ClusterProtocol.HEADER_LENGTH + 4, value);
        member.send(kind, requestNumber, 12);
    }

    void applyTap(final Member member, final long requestNumber, final int instrumentId,
            final long sourceCommand, final MutableMatchingCommand command) {
        int length = codec.encode(command, encodeBuffer, 0);
        int at = ClusterProtocol.HEADER_LENGTH;
        ingress.putInt(at, instrumentId);
        ingress.putLong(at + 4, sourceCommand);
        ingress.putLong(at + 12, 1_000L);
        ingress.putBytes(at + 20, encodeView, 0, length);
        member.send(ClusterProtocol.MIGRATE_APPLY, requestNumber, 20 + length);
    }

    void loadChunk(final Member member, final long requestNumber, final int instrumentId,
            final long copiedAt, final int total, final int offset, final byte[] chunk) {
        int at = ClusterProtocol.HEADER_LENGTH;
        ingress.putInt(at, instrumentId);
        ingress.putLong(at + 4, copiedAt);
        ingress.putInt(at + 12, total);
        ingress.putInt(at + 16, offset);
        ingress.putBytes(at + 20, chunk);
        member.send(ClusterProtocol.MIGRATE_LOAD, requestNumber, 20 + chunk.length);
    }

    /// Loads a whole copy, as requests `after + 1` onwards.
    void loadCopy(final Member member, final long after, final int instrumentId, final long copiedAt,
            final byte[] copy) {
        long requestNumber = after;
        for (int offset = 0; offset < copy.length; offset += ClusterProtocol.MIG_CHUNK) {
            loadChunk(member, ++requestNumber, instrumentId, copiedAt, copy.length, offset, slice(copy, offset));
        }
    }

    static int chunks(final byte[] copy) {
        return (copy.length + ClusterProtocol.MIG_CHUNK - 1) / ClusterProtocol.MIG_CHUNK;
    }

    static byte[] slice(final byte[] copy, final int offset) {
        return Arrays.copyOfRange(copy, offset, Math.min(copy.length, offset + ClusterProtocol.MIG_CHUNK));
    }

    long digest(final Member member) {
        member.control(MatchingClusteredService.DIGEST, 0);
        return member.service.stateDigest();
    }

    /// The events the member sent since its `acks`-th order acknowledgement, the one that started
    /// the last command: they are all that command's.
    static int eventsOf(final Member member, final int acks) {
        int start = member.ackIndexes.get(acks);
        return member.events.size() - start;
    }

    MutableMatchingCommand order(final int instrumentId, final int side, final long price) {
        return new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(instrumentId).orderId(nextOrderId++).side(side).orderType(OrderType.LIMIT.wireValue())
                .price(price).quantity(10).accountId(1 + side).firmId(1).clOrdId("");
    }

    /// One member, not started: its service, its venue and the events the venue sent.
    final class Member {
        final MatchingClusteredService service;
        final MatchingVenue venue;
        /// Every event the processors sent, muted or not: {order, exec type, or -1 for a venue event}.
        final List<long[]> events = new ArrayList<>();
        /// Where each order acknowledgement is in [#events].
        final List<Integer> ackIndexes = new ArrayList<>();
        /// T-0543: the epoch that the member last gave the test's producer; 0 before the first.
        int epoch;
        /// The log's time of the next entries, in nanoseconds; negative for the harness's own
        /// (a millisecond for each request number, long before the epochs' origin).
        long logNanos = -1L;
        /// The client's sequence number that the next entries carry.
        long clientSequence;
        long tokens;

        Member(final int[] instruments) {
            this(instruments, "aeron:udp?endpoint=localhost:0", List.of());
        }

        Member(final int[] instruments, final String channel, final List<String> destinations) {
            this(instruments, channel, destinations, true);
        }

        Member(final int[] instruments, final String channel, final List<String> destinations,
                final boolean withIncarnation) {
            SpikeVenue factory = new SpikeVenue(instruments, 1 << 8, 0);
            this.service = new MatchingClusteredService(new MatchingVenue.Factory() {
                @Override
                public MatchingVenue create(final Transport<Object, Object> output) {
                    return factory.create(new Recording(output, this::record));
                }

                @Override
                public MatchingVenue create(final Transport<Object, Object> output,
                        final MarketDataOutput marketData) {
                    return factory.create(new Recording(output, this::record), marketData);
                }

                private void record(final MatchingEvent event) {
                    boolean report = EventType.isExecutionReport(event.eventType());
                    if (report && event.execType() == ExecType.NEW.wireValue()) {
                        ackIndexes.add(events.size());
                    }
                    events.add(new long[] {event.orderId(), report ? event.execType() : -1});
                }
            }, channel, destinations, ClusterProtocol.OUTPUT_STREAM_ID, 1 << 10);
            this.venue = service.createVenue();
            if (withIncarnation) {
                service.incarnationForTest(INCARNATION);
            }
            venue.instruments().start();
            events.clear();
            ackIndexes.clear();
            if (withIncarnation) {
                // T-0543: the test's producer opens its epoch, which takes the member's first command
                // number and writes its first record after the start: the fence record.
                open();
            }
        }

        /// T-0543: asks the member for an epoch for the test's producer, as a producer does before
        /// its first numbered request, and uses the one given from then on.
        ///
        /// @return the epoch given
        int open() {
            return open(PRODUCER);
        }

        /// Asks the member for an epoch for a producer; the member's own requests use the epoch
        /// that was given to the test's producer.
        int open(final int producer) {
            return open(producer, 0L);
        }

        /// T-0588: asks the member for an epoch for a producer under a lease token, which is granted.
        int open(final int producer, final long leaseToken) {
            long token = ++tokens;
            int grants = session.grants;
            ingress.putLong(ClusterProtocol.HEADER_LENGTH, token);
            ingress.putLong(ClusterProtocol.HEADER_LENGTH + Long.BYTES, leaseToken);
            sendKindField(ClusterProtocol.versioned(ClusterProtocol.OPEN_EPOCH), producer, 0, 0L, 2 * Long.BYTES);
            assertThat(session.grants).as("the request for an epoch was answered").isEqualTo(grants + 1);
            assertThat(session.grantToken).as("the answer repeats the request's token").isEqualTo(token);
            assertThat(session.grantProducer).isEqualTo(producer);
            if (producer == PRODUCER) {
                epoch = session.grantEpoch;
            }
            return session.grantEpoch;
        }

        /// A numbered request in the epoch that the member last gave the test's producer.
        void send(final int kind, final long requestNumber, final int bodyLength) {
            sendIn(kind, epoch, requestNumber, bodyLength);
        }

        /// A numbered request in a given epoch.
        void sendIn(final int kind, final int inEpoch, final long requestNumber, final int bodyLength) {
            sendKindField(ClusterProtocol.versioned(kind), PRODUCER, inEpoch, requestNumber, bodyLength);
        }

        /// A request that is not numbered: no epoch, no request number.
        /// A request for an epoch of the test's producer, with no lease (token 0), whatever is answered.
        void controlOpen() {
            ingress.putLong(ClusterProtocol.HEADER_LENGTH + Long.BYTES, 0L);
            control(ClusterProtocol.OPEN_EPOCH, 2 * Long.BYTES);
        }

        void control(final int kind, final int bodyLength) {
            sendKindField(ClusterProtocol.versioned(kind), PRODUCER, 0, 0L, bodyLength);
        }

        /// A request that is not numbered, of another producer than the test's.
        void controlAs(final int producer, final int kind, final int bodyLength) {
            sendKindField(ClusterProtocol.versioned(kind), producer, 0, 0L, bodyLength);
        }

        /// A numbered request of another producer than the test's.
        void sendAs(final int producer, final int kind, final int inEpoch, final long requestNumber,
                final int bodyLength) {
            sendKindField(ClusterProtocol.versioned(kind), producer, inEpoch, requestNumber, bodyLength);
        }

        /// A message as a release before T-0511 writes it: no format version in its kind.
        void sendRaw(final int kind, final long requestNumber, final int bodyLength) {
            sendKindField(kind, PRODUCER, epoch, requestNumber, bodyLength);
        }

        void sendKindField(final int kindField, final int producer, final int inEpoch,
                final long requestNumber, final int bodyLength) {
            ingress.putInt(ClusterProtocol.KIND_OFFSET, kindField);
            ingress.putInt(ClusterProtocol.PRODUCER_OFFSET, producer);
            ingress.putInt(ClusterProtocol.EPOCH_OFFSET, inEpoch);
            ingress.putLong(ClusterProtocol.REQUEST_OFFSET, requestNumber);
            ingress.putLong(ClusterProtocol.CLIENT_SEQUENCE_OFFSET, clientSequence);
            service.onSessionMessage(session, logNanos >= 0L ? logNanos : 1_000_000L * requestNumber, ingress, 0,
                    ClusterProtocol.HEADER_LENGTH + bodyLength, header);
        }

        void migrate(final int kind, final long requestNumber, final int instrumentId, final long value) {
            ingress.putInt(ClusterProtocol.HEADER_LENGTH, instrumentId);
            ingress.putLong(ClusterProtocol.HEADER_LENGTH + 4, value);
            send(kind, requestNumber, 12);
        }

        /// The kind of one of the member's output records.
        int kindOf(final long recordNumber) {
            UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
            service.outputRecord(recordNumber, record);
            return ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET));
        }

        List<Long> newAcks() {
            return ackIndexes.stream().map(i -> events.get(i)[0]).toList();
        }

        List<Long> fills() {
            return events.stream().filter(e -> e[1] == ExecType.FILL.wireValue()
                    || e[1] == ExecType.PARTIAL_FILL.wireValue()).map(e -> e[0]).toList();
        }
    }

    /// Passes every message on to the output stream, and each event to a recorder.
    record Recording(Transport<Object, Object> output, Consumer<MatchingEvent> recorder)
            implements Transport<Object, Object> {

        @Override
        public boolean send(final Object message) {
            if (message instanceof MatchingEvent event) {
                recorder.accept(event);
            }
            return output.send(message);
        }

        @Override
        public @Nullable Object poll() {
            return null;
        }

        @Override
        public int drain(final Consumer<Object> handler, final int limit) {
            return 0;
        }

        @Override
        public void close() {
        }
    }

    /// The client's session: records the last acknowledgement offered, and answers with `result`.
    static final class RecordingSession implements ClientSession {
        long result = 64L;
        int offers;
        long request;
        int outcome = -1;
        long command;
        long event;
        long replyIncarnation;
        long replyBoundary;
        int grants;
        int grantOffers;
        int grantProducer;
        int grantEpoch;
        long grantToken;
        long grantRecord;
        long grantIncarnation;
        int refusals;
        long refusedFrom;
        long refusedOldest;
        int ackEpoch;
        /// T-0616: every reply offered while [#capture] is set, copied whole.
        final List<byte[]> replies = new ArrayList<>();
        boolean capture;

        @Override
        public long offer(final DirectBuffer buffer, final int offset, final int length) {
            if (capture) {
                byte[] copy = new byte[length];
                buffer.getBytes(offset, copy);
                replies.add(copy);
            }
            int kind = ClusterProtocol.kindOf(buffer.getInt(offset + ClusterProtocol.KIND_OFFSET));
            if (kind == ClusterProtocol.INCARNATION_REPLY) {
                replyIncarnation = buffer.getLong(offset + ClusterProtocol.REPLY_INCARNATION_OFFSET);
                replyBoundary = buffer.getLong(offset + ClusterProtocol.REPLY_BOUNDARY_OFFSET);
                return result;
            }
            if (kind == ClusterProtocol.EPOCH_GRANT) {
                assertThat(length).isEqualTo(ClusterProtocol.GRANT_LENGTH);
                grantOffers++;
                if (result > 0) {
                    grants++;
                }
                grantProducer = buffer.getInt(offset + ClusterProtocol.PRODUCER_OFFSET);
                grantEpoch = buffer.getInt(offset + ClusterProtocol.EPOCH_OFFSET);
                grantToken = buffer.getLong(offset + ClusterProtocol.REQUEST_OFFSET);
                grantRecord = buffer.getLong(offset + ClusterProtocol.GRANT_RECORD_OFFSET);
                grantIncarnation = buffer.getLong(offset + ClusterProtocol.GRANT_INCARNATION_OFFSET);
                return result;
            }
            if (kind == ClusterProtocol.REPLAY_REFUSED) {
                assertThat(length).isEqualTo(ClusterProtocol.REFUSED_LENGTH);
                refusals++;
                refusedFrom = buffer.getLong(offset + ClusterProtocol.REFUSED_FROM_OFFSET);
                refusedOldest = buffer.getLong(offset + ClusterProtocol.REFUSED_OLDEST_OFFSET);
                return result;
            }
            offers++;
            ackEpoch = buffer.getInt(offset + ClusterProtocol.EPOCH_OFFSET);
            request = buffer.getLong(offset + ClusterProtocol.REQUEST_OFFSET);
            outcome = buffer.getInt(offset + ClusterProtocol.ACK_OUTCOME_OFFSET);
            command = buffer.getLong(offset + ClusterProtocol.ACK_COMMAND_OFFSET);
            event = buffer.getLong(offset + ClusterProtocol.ACK_EVENT_OFFSET);
            return result;
        }

        @Override
        public long id() {
            return 1L;
        }

        @Override
        public int responseStreamId() {
            return 0;
        }

        @Override
        public String responseChannel() {
            return "";
        }

        @Override
        public byte[] encodedPrincipal() {
            return new byte[0];
        }

        @Override
        public void close() {
        }

        @Override
        public boolean isClosing() {
            return false;
        }

        @Override
        public long offer(final DirectBufferVector[] vectors) {
            return result;
        }

        @Override
        public long tryClaim(final int length, final BufferClaim bufferClaim) {
            return result;
        }
    }
}
