/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Surefire-visible unit test for {@link RetransmissionService}. The service
/// is plain TCP loopback (listenPort=0 binds an ephemeral port, no Aeron /
/// MediaDriver needed), so it runs in the unit tier. Mirrors the protocol
/// paths of the failsafe-only `RetransmissionServiceIT` and adds the
/// range-validation and unknown-format edge cases.
@Tag("unit")
class RetransmissionServiceTest {

    private static final String FORMAT_ID = "venue.default";
    private static final String CHANNEL = "live";

    private RingBufferRetransmissionStore store;
    private RetransmissionService service;
    private int port;

    @BeforeEach
    void setUp() throws IOException {
        store = new RingBufferRetransmissionStore(64, 8192);
        final Map<RetransmissionService.RouteKey, RingBufferRetransmissionStore> routes = new HashMap<>();
        routes.put(new RetransmissionService.RouteKey(FORMAT_ID, CHANNEL), store);
        service = new RetransmissionService(0, routes);
        service.start();
        port = service.boundPort();
        assertThat(port).isGreaterThan(0);
    }

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.stop();
        }
    }

    @Test
    @DisplayName("valid range streams data frames then end")
    void validRangeStreamsDataFramesThenEnd() throws IOException {
        for (long seq = 1; seq <= 5; seq++) {
            appendPayload(store, seq, "data-" + seq);
        }

        final ClientReply reply = sendRequest(port, FORMAT_ID, CHANNEL, 1L, 5L);
        assertThat(reply.errors).isEmpty();
        assertThat(reply.frames).hasSize(5);
        for (int i = 0; i < 5; i++) {
            assertThat(reply.frames.get(i).seq).isEqualTo(i + 1L);
            assertThat(new String(reply.frames.get(i).payload, StandardCharsets.UTF_8))
                    .isEqualTo("data-" + (i + 1));
        }
        assertThat(reply.endReceived).isTrue();
        assertThat(service.requestsServed()).isEqualTo(1L);
    }

    @Test
    @DisplayName("from seq beyond write head replies with future error")
    void fromSeqBeyondWriteHeadRepliesWithFutureError() throws IOException {
        appendPayload(store, 1L, "p1");
        appendPayload(store, 2L, "p2");

        final ClientReply reply = sendRequest(port, FORMAT_ID, CHANNEL, 10L, 12L);
        assertThat(reply.frames).isEmpty();
        assertThat(reply.errors).hasSize(1);
        assertThat(reply.errors.get(0).code).isEqualTo(RetransmissionWireFormat.ERR_FUTURE);
        assertThat(reply.endReceived).isTrue();
        assertThat(service.requestsRejected()).isEqualTo(1L);
    }

    @Test
    @DisplayName("aged out seq replies with single gap too old no partial data")
    void agedOutSeqRepliesWithSingleGapTooOldNoPartialData() throws IOException {
        // Fill 8 events into a 4-slot ring; seqNums 1..4 are aged out.
        store = new RingBufferRetransmissionStore(4, 1024);
        service.stop();
        final Map<RetransmissionService.RouteKey, RingBufferRetransmissionStore> routes = new HashMap<>();
        routes.put(new RetransmissionService.RouteKey(FORMAT_ID, CHANNEL), store);
        service = new RetransmissionService(0, routes);
        service.start();
        port = service.boundPort();
        for (long seq = 1; seq <= 8; seq++) {
            appendPayload(store, seq, "p-" + seq);
        }

        // Request 3..6: seq 3,4 aged out → bulk-fail with one GAP_TOO_OLD,
        // no partial DATA for the still-resident 5,6.
        final ClientReply reply = sendRequest(port, FORMAT_ID, CHANNEL, 3L, 6L);
        assertThat(reply.frames).isEmpty();
        assertThat(reply.errors).hasSize(1);
        assertThat(reply.errors.get(0).code)
                .isEqualTo(RetransmissionWireFormat.ERR_GAP_TOO_OLD);
        assertThat(reply.endReceived).isTrue();
        assertThat(service.requestsRejected()).isEqualTo(1L);
    }

    @Test
    @DisplayName("range exceeding max replies with invalid range")
    void rangeExceedingMaxRepliesWithInvalidRange() throws IOException {
        appendPayload(store, 1L, "p1");

        final long toSeq = 1L + RetransmissionService.MAX_REQUEST_RANGE; // range = MAX+1
        final ClientReply reply = sendRequest(port, FORMAT_ID, CHANNEL, 1L, toSeq);
        assertThat(reply.frames).isEmpty();
        assertThat(reply.errors).hasSize(1);
        assertThat(reply.errors.get(0).code)
                .isEqualTo(RetransmissionWireFormat.ERR_INVALID_RANGE);
        assertThat(service.requestsRejected()).isEqualTo(1L);
    }

    @Test
    @DisplayName("from seq below one replies with invalid range")
    void fromSeqBelowOneRepliesWithInvalidRange() throws IOException {
        appendPayload(store, 1L, "p1");

        final ClientReply reply = sendRequest(port, FORMAT_ID, CHANNEL, 0L, 1L);
        assertThat(reply.frames).isEmpty();
        assertThat(reply.errors).hasSize(1);
        assertThat(reply.errors.get(0).code)
                .isEqualTo(RetransmissionWireFormat.ERR_INVALID_RANGE);
    }

    @Test
    @DisplayName("to seq less than from seq replies with invalid range")
    void toSeqLessThanFromSeqRepliesWithInvalidRange() throws IOException {
        appendPayload(store, 1L, "p1");

        final ClientReply reply = sendRequest(port, FORMAT_ID, CHANNEL, 5L, 1L);
        assertThat(reply.frames).isEmpty();
        assertThat(reply.errors).hasSize(1);
        assertThat(reply.errors.get(0).code)
                .isEqualTo(RetransmissionWireFormat.ERR_INVALID_RANGE);
    }

    @Test
    @DisplayName("unknown format replies with unknown format error")
    void unknownFormatRepliesWithUnknownFormatError() throws IOException {
        appendPayload(store, 1L, "p1");

        final ClientReply reply = sendRequest(port, "acme.itch", CHANNEL, 1L, 1L);
        assertThat(reply.errors).hasSize(1);
        assertThat(reply.errors.get(0).code)
                .isEqualTo(RetransmissionWireFormat.ERR_UNKNOWN_FORMAT);
    }

    @Test
    @DisplayName("known format unknown channel replies with unknown channel error")
    void knownFormatUnknownChannelRepliesWithUnknownChannelError() throws IOException {
        appendPayload(store, 1L, "p1");

        final ClientReply reply = sendRequest(port, FORMAT_ID, "snapshot", 1L, 1L);
        assertThat(reply.errors).hasSize(1);
        assertThat(reply.errors.get(0).code)
                .isEqualTo(RetransmissionWireFormat.ERR_UNKNOWN_CHANNEL);
    }

    @Test
    void countersReflectServedAndRejected() throws IOException {
        for (long seq = 1; seq <= 3; seq++) {
            appendPayload(store, seq, "p-" + seq);
        }
        sendRequest(port, FORMAT_ID, CHANNEL, 1L, 3L);
        sendRequest(port, FORMAT_ID, CHANNEL, 2L, 2L);
        sendRequest(port, FORMAT_ID, CHANNEL, 99L, 100L); // future → rejected
        assertThat(service.requestsServed()).isEqualTo(2L);
        assertThat(service.requestsRejected()).isEqualTo(1L);
    }

    @Test
    void boundPortIsMinusOneBeforeStart() {
        final RetransmissionService unstarted =
                new RetransmissionService(0, new HashMap<>());
        assertThat(unstarted.boundPort()).isEqualTo(-1);
    }

    @Test
    void startIsIdempotentAndStopIsCleanAndIdempotent() throws IOException {
        service.start(); // second start is a no-op (already running)
        assertThat(service.boundPort()).isEqualTo(port);
        service.stop();
        service.stop();
        // Re-stop on a never-started instance also OK.
        new RetransmissionService(0, new HashMap<>()).stop();
    }

    // ---- helpers --------------------------------------------------------

    private static void appendPayload(final RingBufferRetransmissionStore store,
                                       final long seqNum, final String payload) {
        final byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        store.append(seqNum, new UnsafeBuffer(bytes), 0, bytes.length);
    }

    private static ClientReply sendRequest(final int port,
                                            final String formatId,
                                            final String channelName,
                                            final long fromSeq,
                                            final long toSeq) throws IOException {
        try (Socket sock = new Socket("localhost", port);
             DataOutputStream out = new DataOutputStream(sock.getOutputStream());
             DataInputStream in = new DataInputStream(sock.getInputStream())) {

            final byte[] fmtBytes = formatId.getBytes(StandardCharsets.UTF_8);
            final byte[] chBytes = channelName.getBytes(StandardCharsets.UTF_8);
            final int frameLen = 1 + fmtBytes.length + 1 + chBytes.length + 8 + 8;
            out.writeInt(frameLen);
            out.writeByte(fmtBytes.length);
            out.write(fmtBytes);
            out.writeByte(chBytes.length);
            out.write(chBytes);
            out.writeLong(fromSeq);
            out.writeLong(toSeq);
            out.flush();

            final ClientReply reply = new ClientReply();
            while (true) {
                in.readInt(); // frame length prefix (unused by the reader)
                final byte type = in.readByte();
                if (type == RetransmissionWireFormat.TYPE_END) {
                    reply.endReceived = true;
                    return reply;
                }
                if (type == RetransmissionWireFormat.TYPE_DATA) {
                    final long seq = in.readLong();
                    final int payloadLen = in.readInt();
                    final byte[] payload = new byte[payloadLen];
                    in.readFully(payload);
                    reply.frames.add(new DataFrame(seq, payload));
                } else if (type == RetransmissionWireFormat.TYPE_ERROR) {
                    final short code = in.readShort();
                    final short msgLen = in.readShort();
                    final byte[] msgBytes = new byte[msgLen];
                    in.readFully(msgBytes);
                    reply.errors.add(new ErrorFrame(code,
                            new String(msgBytes, StandardCharsets.UTF_8)));
                } else {
                    throw new IOException("unknown frame type: " + type);
                }
            }
        }
    }

    private static final class ClientReply {
        private final List<DataFrame> frames = new ArrayList<>();
        private final List<ErrorFrame> errors = new ArrayList<>();
        private boolean endReceived;
    }

    private record DataFrame(long seq, byte[] payload) { }

    private record ErrorFrame(short code, String message) { }
}
