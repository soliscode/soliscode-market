/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.fixp.sbe.session.generated.FlowType;

import static com.soliscode.market.session.fixp.FixpFixture.CLIENT;
import static com.soliscode.market.session.fixp.FixpFixture.HIGH;
import static com.soliscode.market.session.fixp.FixpFixture.KEEPALIVE_MILLIS;
import static com.soliscode.market.session.fixp.FixpFixture.LOW;
import static com.soliscode.market.session.fixp.FixpFixture.TIMESTAMP;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Feature 042 tech design decision 2: the acceptor over real sockets, a non-blocking server socket
/// and its connections on one selector, polled.
@Tag("integration")
class FixpAcceptorTest {

    private static final long WAIT_NANOS = Duration.ofSeconds(5).toNanos();

    private final FixpFixture fixture = new FixpFixture();

    @AfterEach
    void close() {
        fixture.close();
    }

    @Test
    @DisplayName("a client over TCP negotiates, establishes and gets a report; closing the socket ends the session")
    void overTcp() throws IOException {
        fixture.acceptor.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        try (SocketChannel socket = SocketChannel.open(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), fixture.acceptor.localPort()))) {
            TestClient encoder = new TestClient(new FakeChannel());
            encoder.negotiate(HIGH, LOW, TIMESTAMP, FlowType.Idempotent, CLIENT);
            encoder.establish(HIGH, LOW, TIMESTAMP, KEEPALIVE_MILLIS, 1, CLIENT);
            socket.write(ByteBuffer.wrap(encoder.channel().takeDelivered()));

            FakeChannel received = new FakeChannel();
            TestClient reader = new TestClient(received);
            receive(socket, received, 2);
            reader.negotiationResponse();
            assertThat(reader.establishmentAck().nextSeqNo()).isEqualTo(1);
            assertThat(fixture.acceptor.connectionCount()).isEqualTo(1);

            fixture.report(CLIENT, 42);
            receive(socket, received, 1);
            assertThat(FixpFixture.marker(reader.application())).isEqualTo(42);
        }
        long deadline = System.nanoTime() + WAIT_NANOS;
        while (fixture.acceptor.connectionCount() > 0 && System.nanoTime() < deadline) {
            fixture.poll();
        }
        assertThat(fixture.acceptor.connectionCount()).isZero();
        assertThat(fixture.events).containsExactly("established " + CLIENT, "disconnected " + CLIENT);
    }

    /// Polls the acceptor and reads the socket until `frames` more whole frames have arrived.
    private void receive(final SocketChannel socket, final FakeChannel received, final int frames)
            throws IOException {
        socket.configureBlocking(false);
        ByteBuffer buffer = ByteBuffer.allocate(4096);
        TestClient counter = new TestClient(received);
        int before = counter.drain().size();
        long deadline = System.nanoTime() + WAIT_NANOS;
        int seen = 0;
        while (seen < frames && System.nanoTime() < deadline) {
            fixture.poll();
            buffer.clear();
            int n = socket.read(buffer);
            if (n > 0) {
                received.write(buffer.flip());
                seen = new TestClient(received).drain().size() - before;
            }
        }
        assertThat(seen).isGreaterThanOrEqualTo(frames);
    }

    @Test
    @DisplayName("binding a port in use fails; an unbound acceptor has no port and polls its attached channels")
    void binding() throws IOException {
        assertThatThrownBy(fixture.acceptor::localPort).isInstanceOf(IllegalStateException.class);
        assertThat(fixture.acceptor.poll()).isZero();
        try (java.nio.channels.ServerSocketChannel taken = java.nio.channels.ServerSocketChannel.open()) {
            taken.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            InetSocketAddress address = (InetSocketAddress) taken.getLocalAddress();
            assertThatThrownBy(() -> fixture.acceptor.bind(address)).isInstanceOf(UncheckedIOException.class);
        }
        assertThat(fixture.acceptor.session("NOBODY")).isNull();
    }

    @Test
    @DisplayName("at most 16 connections are accepted a poll; the rest on the next")
    void acceptsBounded() throws IOException {
        fixture.acceptor.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        java.util.List<SocketChannel> sockets = new java.util.ArrayList<>();
        try {
            for (int i = 0; i < FixpAcceptor.MAX_ACCEPTS_PER_POLL + 4; i++) {
                sockets.add(SocketChannel.open(
                        new InetSocketAddress(InetAddress.getLoopbackAddress(), fixture.acceptor.localPort())));
            }
            long deadline = System.nanoTime() + WAIT_NANOS;
            while (fixture.acceptor.connectionCount() == 0 && System.nanoTime() < deadline) {
                fixture.poll();
            }
            assertThat(fixture.acceptor.connectionCount()).isEqualTo(FixpAcceptor.MAX_ACCEPTS_PER_POLL);
            while (fixture.acceptor.connectionCount() < sockets.size() && System.nanoTime() < deadline) {
                fixture.poll();
            }
            assertThat(fixture.acceptor.connectionCount()).isEqualTo(sockets.size());
        } finally {
            for (final SocketChannel socket : sockets) {
                socket.close();
            }
        }
    }

    @Test
    @DisplayName("a connection that throws is closed; the others are still served")
    void failingConnection() {
        try (FixpFixture throwing = new FixpFixture(FixpFixture.SETTINGS,
                FixpStores.inMemory(FixpFixture.GEOMETRY, FixpEvictionListener.warning()),
                (session, seqNo, templateId, buffer, offset, length) -> {
                    throw new IllegalStateException("handler bug");
                })) {
            TestClient other = throwing.connect();
            TestClient client = throwing.established();
            client.application(1);
            throwing.poll();
            assertThat(client.channel().isOpen()).isFalse();
            other.negotiate(HIGH, LOW + 1, TIMESTAMP, FlowType.Idempotent, FixpFixture.SECURE + ":"
                    + FixpFixture.PASSWORD);
            throwing.poll();
            other.negotiationResponse();
        }
    }

    @Test
    @DisplayName("a listener that throws is logged; the poll goes on")
    void failingListener() {
        FixpSettings settings = FixpFixture.SETTINGS;
        FixpStores stores = FixpStores.inMemory(FixpFixture.GEOMETRY, FixpEvictionListener.warning());
        FixpSession session = FixpSession.open(FixpFixture.info(CLIENT), stores, fixture.clock);
        com.soliscode.market.session.PasswordAuthenticator passwords =
                new com.soliscode.market.session.PasswordAuthenticator();
        try (FixpAcceptor acceptor = new FixpAcceptor(settings, java.util.List.of(session),
                new FixpAuthenticator(passwords, fixture.throttler), fixture.gates, fixture.clock, fixture.nanos::get,
                new UnsupportedMessageReject(), new FixpSessionListener() {
                    @Override
                    public void onEstablished(final FixpSession s) {
                        throw new IllegalStateException("listener bug");
                    }

                    @Override
                    public void onDisconnected(final FixpSession s) {
                        throw new IllegalStateException("listener bug");
                    }
                })) {
            FakeChannel channel = new FakeChannel();
            acceptor.attach(channel);
            TestClient client = new TestClient(channel);
            client.negotiate(HIGH, LOW, TIMESTAMP, FlowType.Idempotent, CLIENT);
            client.establish(HIGH, LOW, TIMESTAMP, KEEPALIVE_MILLIS, 1, CLIENT);
            acceptor.poll();
            client.negotiationResponse();
            client.establishmentAck();
            client.terminate(HIGH, LOW);
            acceptor.poll();
            assertThat(channel.isOpen()).isFalse();
        }
    }

    @Test
    @DisplayName("closing the acceptor closes its connections")
    void closeConnections() {
        TestClient client = fixture.established();
        fixture.acceptor.close();
        assertThat(client.channel().isOpen()).isFalse();
        assertThat(fixture.acceptor.connectionCount()).isZero();
    }
}
