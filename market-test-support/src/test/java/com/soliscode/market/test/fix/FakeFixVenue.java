/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.jspecify.annotations.Nullable;

/// A venue for the FIX-over-socket test clients' unit tests: a loopback server socket that takes
/// one connection at a time, keeps what the client sends, answers its Logon and Logout (unless told
/// not to), and sends what a test gives it, framed as FIX 4.4 with its own sequence numbers.
public final class FakeFixVenue implements AutoCloseable {

    private final ServerSocket server;
    private final BlockingQueue<FixView> inbound = new LinkedBlockingQueue<>();
    private final AtomicInteger outboundSeq = new AtomicInteger(1);
    private final Thread acceptor;
    private volatile @Nullable Socket connection;
    private volatile boolean answerLogon = true;
    private volatile boolean answerLogout = true;
    private volatile int connections;

    /// Opens the server socket and waits for connections in the background.
    public FakeFixVenue() {
        try {
            server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        acceptor = new Thread(this::acceptLoop, "fake-fix-venue");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    /// The port to connect to.
    ///
    /// @return the port
    public int port() {
        return server.getLocalPort();
    }

    /// The host to connect to.
    ///
    /// @return the loopback address
    public String host() {
        return server.getInetAddress().getHostAddress();
    }

    /// Whether to answer a Logon with one.
    ///
    /// @param answer whether to
    public void answerLogon(final boolean answer) {
        this.answerLogon = answer;
    }

    /// Whether to answer a Logout with one.
    ///
    /// @param answer whether to
    public void answerLogout(final boolean answer) {
        this.answerLogout = answer;
    }

    /// Sets the sequence number of the next message sent.
    ///
    /// @param next the number
    public void nextSeqNum(final int next) {
        outboundSeq.set(next);
    }

    /// How many connections were accepted.
    ///
    /// @return the count
    public int connections() {
        return connections;
    }

    /// Sends a message: `fields` (`|` for SOH, without 8, 9, 34 and 10) after a header with the
    /// next sequence number.
    ///
    /// @param fields the message's fields, starting with `35=`
    public void send(final String fields) {
        int afterType = fields.indexOf('|') + 1;
        sendRaw(fields.substring(0, afterType) + "34=" + outboundSeq.getAndIncrement() + "|"
                + fields.substring(afterType));
    }

    /// Sends a message with its fields as given, `34` included.
    ///
    /// @param fields the message's fields, starting with `35=`
    public void sendRaw(final String fields) {
        writeBytes(frame(fields));
    }

    /// Writes bytes to the connection as they are (part of a message, say).
    ///
    /// @param bytes the bytes
    public void writeBytes(final byte[] bytes) {
        Socket s = connection;
        if (s == null) {
            throw new IllegalStateException("No connection");
        }
        try {
            OutputStream out = s.getOutputStream();
            out.write(bytes);
            out.flush();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// Frames fields as a FIX 4.4 message, with BodyLength and CheckSum.
    ///
    /// @param fields the fields, `|` for SOH
    /// @return the message's bytes
    public static byte[] frame(final String fields) {
        String body = fields.replace('|', '\u0001');
        if (!body.endsWith("\u0001")) {
            body = body + '\u0001';
        }
        String head = "8=FIX.4.4\u00019=" + body.length() + '\u0001';
        byte[] withoutSum = (head + body).getBytes(StandardCharsets.US_ASCII);
        int sum = 0;
        for (final byte b : withoutSum) {
            sum += b;
        }
        String trailer = String.format("10=%03d\u0001", sum % 256);
        return (head + body + trailer).getBytes(StandardCharsets.US_ASCII);
    }

    /// The next message the client sent of a type, skipping others.
    ///
    /// @param msgType the type
    /// @param timeout how long to wait
    /// @return the message
    /// @throws AssertionError if none arrives in time
    public FixView awaitInbound(final String msgType, final Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            long left = deadline - System.nanoTime();
            FixView view;
            try {
                view = left > 0 ? inbound.poll(left, TimeUnit.NANOSECONDS) : null;
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted", e);
            }
            if (view == null) {
                throw new AssertionError("No 35=" + msgType + " from the client within " + timeout);
            }
            if (msgType.equals(view.msgType())) {
                return view;
            }
        }
    }

    /// Drops the client's connection.
    public void dropConnection() {
        Socket s = connection;
        connection = null;
        if (s != null) {
            try {
                s.close();
            } catch (final IOException e) {
                // closing
            }
        }
    }

    @Override
    public void close() {
        dropConnection();
        try {
            server.close();
        } catch (final IOException e) {
            // closing
        }
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            try {
                Socket s = server.accept();
                dropConnection();
                connection = s;
                connections++;
                Thread reader = new Thread(() -> read(s), "fake-fix-venue-reader");
                reader.setDaemon(true);
                reader.start();
            } catch (final IOException e) {
                return;
            }
        }
    }

    private void read(final Socket s) {
        try {
            FixFraming.read(s.getInputStream(), 64 * 1024, () -> true, (bytes, offset, length) -> {
                FixView view = new ArtioFixView(bytes, offset, length);
                inbound.offer(view);
                answer(view);
            });
        } catch (final IOException e) {
            // connection closed
        }
    }

    private void answer(final FixView view) {
        if ("A".equals(view.msgType()) && answerLogon) {
            send("35=A|49=VENUE|56=CLIENT|98=0|108=30|");
        } else if ("5".equals(view.msgType()) && answerLogout) {
            send("35=5|49=VENUE|56=CLIENT|");
        }
    }
}
