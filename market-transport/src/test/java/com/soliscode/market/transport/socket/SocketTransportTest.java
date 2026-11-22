/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.socket;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Codec;

import static org.assertj.core.api.Assertions.assertThat;

/// The TCP transport's length-prefixed frames, over real loopback sockets.
@Tag("unit")
class SocketTransportTest {

    /// Encodes a `Long` as 8 bytes at the offset given, for commands and events alike.
    private static final Codec<Long, Long> LONG_CODEC = new Codec<>() {
        @Override
        public int encode(final Long command, final ByteBuffer buffer, final int offset) {
            buffer.putLong(offset, command);
            return Long.BYTES;
        }

        @Override
        public Long decode(final ByteBuffer buffer, final int offset) {
            return buffer.getLong(offset);
        }

        @Override
        public int encodeEvent(final Long event, final ByteBuffer buffer, final int offset) {
            buffer.putLong(offset, event);
            return Long.BYTES;
        }

        @Override
        public Long decodeCommand(final ByteBuffer buffer, final int offset) {
            return buffer.getLong(offset);
        }
    };

    @Test
    @DisplayName("a client's frames reach the transport the server hands its connection handler")
    void aClientsFramesReachTheServersTransport() throws Exception {
        SocketTransportServer<Long, Long> server = new SocketTransportServer<>("localhost", 0, LONG_CODEC, 64);
        assertThat(server.localPort()).as("before start").isEqualTo(-1);
        server.start();
        try {
            BlockingQueue<SocketTransport<Long, Long>> accepted = new ArrayBlockingQueue<>(4);
            server.onConnection(accepted::add);
            try (SocketTransport<Long, Long> client =
                         SocketTransportClient.connect("localhost", server.localPort(), LONG_CODEC, 64)) {
                SocketTransport<Long, Long> serverSide = accepted.poll(10, TimeUnit.SECONDS);
                assertThat(serverSide).isNotNull();
                assertThat(client.send(41L)).isTrue();
                assertThat(client.send(42L)).isTrue();
                // The channel blocks: drain exactly the frames sent.
                List<Long> received = new ArrayList<>();
                assertThat(serverSide.drain(received::add, 2)).isEqualTo(2);
                assertThat(received).containsExactly(41L, 42L);
                assertThat(accepted).as("one connection, one transport").isEmpty();
                serverSide.close();
            }
        } finally {
            server.close();
        }
    }

    @Test
    @DisplayName("poll reads a frame, nothing for a short read or an empty frame, and closes on a failed read")
    void pollReadsAFrameAndNothingForAShortReadOrAnEmptyFrame() throws IOException {
        try (ServerSocketChannel listener = ServerSocketChannel.open()) {
            listener.bind(new InetSocketAddress("localhost", 0));
            SocketChannel channel = SocketChannel.open(listener.getLocalAddress());
            try (SocketChannel peer = listener.accept()) {
                SocketTransport<Long, Long> transport = new SocketTransport<>(channel, LONG_CODEC, 64);

                write(peer, ByteBuffer.allocate(4).putInt(0).flip());
                assertThat(transport.poll()).as("an empty frame").isNull();

                write(peer, ByteBuffer.allocate(12).putInt(8).putLong(7L).flip());
                assertThat(transport.poll()).isEqualTo(7L);

                write(peer, ByteBuffer.allocate(2).put((byte) 0).put((byte) 0).flip());
                assertThat(transport.poll()).as("a short read").isNull();
                assertThat(transport.isClosed()).isFalse();

                channel.close();
                assertThat(transport.poll()).as("a read on a closed channel").isNull();
                assertThat(transport.isClosed()).isTrue();
                assertThat(transport.poll()).isNull();
                assertThat(transport.send(1L)).as("nothing is sent once closed").isFalse();
                assertThat(transport.drain(v -> { }, 5)).isZero();
            }
        }
    }

    private static void write(final SocketChannel ch, final ByteBuffer buf) throws IOException {
        while (buf.hasRemaining()) {
            ch.write(buf);
        }
    }
}
