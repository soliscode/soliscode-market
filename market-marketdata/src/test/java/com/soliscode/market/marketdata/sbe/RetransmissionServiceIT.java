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

/// IT for {@link RetransmissionService}. Spins up the service on an
/// ephemeral port, populates a backing {@link RingBufferRetransmissionStore},
/// dials in as a TCP client, and verifies the wire-format response for
/// the protocol's success, gap, future, and error paths.
@Tag("release")
class RetransmissionServiceIT {

    private static final String FORMAT_ID = "venue.default";
    private static final String CHANNEL = "live";

    private RingBufferRetransmissionStore store;
    private RetransmissionService service;
    private int port;

    @BeforeEach
    void setUp() throws IOException {
        store = new RingBufferRetransmissionStore(64, 8192);
        Map<RetransmissionService.RouteKey, RingBufferRetransmissionStore> routes = new HashMap<>();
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
    @DisplayName("in buffer range replies with data per seq and end")
    void inBufferRangeRepliesWithDataPerSeqAndEnd() throws IOException {
        for (long seq = 1; seq <= 5; seq++) {
            appendPayload(store, seq, "data-" + seq);
        }

        ClientReply reply = sendRequest(port, FORMAT_ID, CHANNEL, 1L, 5L);
        assertThat(reply.errors).isEmpty();
        assertThat(reply.frames).hasSize(5);
        for (int i = 0; i < 5; i++) {
            assertThat(reply.frames.get(i).seq).isEqualTo(i + 1L);
            assertThat(new String(reply.frames.get(i).payload, StandardCharsets.UTF_8))
                    .isEqualTo("data-" + (i + 1));
        }
        assertThat(reply.endReceived).isTrue();
    }

    @Test
    @DisplayName("aged out range replies with gap too old")
    void agedOutRangeRepliesWithGapTooOld() throws IOException {
        // Fill 8 events into a 4-slot ring; seqNums 1..4 are aged out.
        store = new RingBufferRetransmissionStore(4, 1024);
        service.stop();
        Map<RetransmissionService.RouteKey, RingBufferRetransmissionStore> routes = new HashMap<>();
        routes.put(new RetransmissionService.RouteKey(FORMAT_ID, CHANNEL), store);
        service = new RetransmissionService(0, routes);
        service.start();
        port = service.boundPort();
        for (long seq = 1; seq <= 8; seq++) {
            appendPayload(store, seq, "p-" + seq);
        }

        ClientReply reply = sendRequest(port, FORMAT_ID, CHANNEL, 1L, 3L);
        assertThat(reply.frames).isEmpty();
        assertThat(reply.errors).hasSize(1);
        assertThat(reply.errors.get(0).code)
                .isEqualTo(RetransmissionWireFormat.ERR_GAP_TOO_OLD);
        assertThat(reply.endReceived).isTrue();
        assertThat(service.requestsRejected()).isEqualTo(1L);
    }

    @Test
    @DisplayName("future range replies with future error")
    void futureRangeRepliesWithFutureError() throws IOException {
        appendPayload(store, 1L, "p1");
        appendPayload(store, 2L, "p2");

        ClientReply reply = sendRequest(port, FORMAT_ID, CHANNEL, 10L, 12L);
        assertThat(reply.frames).isEmpty();
        assertThat(reply.errors).hasSize(1);
        assertThat(reply.errors.get(0).code).isEqualTo(RetransmissionWireFormat.ERR_FUTURE);
    }

    @Test
    @DisplayName("unknown format replies with unknown format error")
    void unknownFormatRepliesWithUnknownFormatError() throws IOException {
        appendPayload(store, 1L, "p1");

        ClientReply reply = sendRequest(port, "acme.itch", CHANNEL, 1L, 1L);
        assertThat(reply.errors).hasSize(1);
        assertThat(reply.errors.get(0).code)
                .isEqualTo(RetransmissionWireFormat.ERR_UNKNOWN_FORMAT);
    }

    @Test
    @DisplayName("unknown channel on known format replies with unknown channel error")
    void unknownChannelOnKnownFormatRepliesWithUnknownChannelError() throws IOException {
        appendPayload(store, 1L, "p1");

        ClientReply reply = sendRequest(port, FORMAT_ID, "snapshot", 1L, 1L);
        assertThat(reply.errors).hasSize(1);
        assertThat(reply.errors.get(0).code)
                .isEqualTo(RetransmissionWireFormat.ERR_UNKNOWN_CHANNEL);
    }

    @Test
    @DisplayName("invalid range replies with invalid range error")
    void invalidRangeRepliesWithInvalidRangeError() throws IOException {
        appendPayload(store, 1L, "p1");

        // fromSeq > toSeq
        ClientReply reply = sendRequest(port, FORMAT_ID, CHANNEL, 5L, 1L);
        assertThat(reply.errors).hasSize(1);
        assertThat(reply.errors.get(0).code)
                .isEqualTo(RetransmissionWireFormat.ERR_INVALID_RANGE);
    }

    @Test
    @DisplayName("requests served counter reflects successful requests")
    void requestsServedCounterReflectsSuccessfulRequests() throws IOException {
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
    @DisplayName("stop is clean and idempotent")
    void stopIsCleanAndIdempotent() {
        service.stop();
        service.stop();
        // Re-stop on a never-started instance also OK.
        new RetransmissionService(0, new HashMap<>()).stop();
    }

    // ---- helpers --------------------------------------------------------

    private static void appendPayload(final RingBufferRetransmissionStore store,
                                       final long seqNum, final String payload) {
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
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

            byte[] fmtBytes = formatId.getBytes(StandardCharsets.UTF_8);
            byte[] chBytes = channelName.getBytes(StandardCharsets.UTF_8);
            int frameLen = 1 + fmtBytes.length + 1 + chBytes.length + 8 + 8;
            out.writeInt(frameLen);
            out.writeByte(fmtBytes.length);
            out.write(fmtBytes);
            out.writeByte(chBytes.length);
            out.write(chBytes);
            out.writeLong(fromSeq);
            out.writeLong(toSeq);
            out.flush();

            ClientReply reply = new ClientReply();
            while (true) {
                int respFrameLen = in.readInt();
                byte type = in.readByte();
                if (type == RetransmissionWireFormat.TYPE_END) {
                    reply.endReceived = true;
                    return reply;
                }
                if (type == RetransmissionWireFormat.TYPE_DATA) {
                    long seq = in.readLong();
                    int payloadLen = in.readInt();
                    byte[] payload = new byte[payloadLen];
                    in.readFully(payload);
                    reply.frames.add(new DataFrame(seq, payload));
                } else if (type == RetransmissionWireFormat.TYPE_ERROR) {
                    short code = in.readShort();
                    short msgLen = in.readShort();
                    byte[] msgBytes = new byte[msgLen];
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
        final List<DataFrame> frames = new ArrayList<>();
        final List<ErrorFrame> errors = new ArrayList<>();
        boolean endReceived;
    }

    private record DataFrame(long seq, byte[] payload) { }

    private record ErrorFrame(short code, String message) { }
}
