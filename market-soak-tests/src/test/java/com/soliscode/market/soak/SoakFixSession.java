/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.soak;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// T-0271 — a FIX 4.4 order-entry session for a soak: it keeps nothing per order, so that a
/// run of hours costs the test process nothing that grows. It sends what it is given, answers
/// test requests, and counts the execution reports by `ExecType`, the cancel rejects and the
/// session rejects it receives.
///
/// Thread safety: [#send] from any thread (serialised); the reader on its own.
final class SoakFixSession implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(SoakFixSession.class);
    private static final byte SOH = 0x01;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS");

    private final String senderCompId;
    private final String targetCompId;
    private final Object writeLock = new Object();
    private final AtomicLong[] reportsByExecType = new AtomicLong[128];
    private final AtomicLong cancelRejects = new AtomicLong();
    private final AtomicLong sessionRejects = new AtomicLong();
    private final AtomicLong businessRejects = new AtomicLong();
    private final CountDownLatch logon = new CountDownLatch(1);
    private volatile @Nullable Socket socket;
    private volatile boolean connected;
    private int outbound = 1;

    SoakFixSession(final String senderCompIdArg, final String targetCompIdArg) {
        this.senderCompId = senderCompIdArg;
        this.targetCompId = targetCompIdArg;
        for (int i = 0; i < reportsByExecType.length; i++) {
            reportsByExecType[i] = new AtomicLong();
        }
    }

    /// Connects and logs on, resetting the sequence numbers.
    ///
    /// @param host the venue's host
    /// @param port its order-entry port
    /// @return whether the venue answered the Logon within 30 s
    boolean connect(final String host, final int port) throws IOException, InterruptedException {
        Socket s = new Socket();
        s.setTcpNoDelay(true);
        s.connect(new InetSocketAddress(host, port), 5_000);
        socket = s;
        connected = true;
        Thread reader = new Thread(() -> read(s), "soak-reader-" + senderCompId);
        reader.setDaemon(true);
        reader.start();
        send("A", "98=0\u0001108=30\u0001141=Y\u0001");
        return logon.await(30, TimeUnit.SECONDS);
    }

    /// Sends an application message.
    ///
    /// @param msgType the `MsgType`
    /// @param body the body's fields, each ending in SOH (`\u0001`)
    void send(final String msgType, final String body) {
        synchronized (writeLock) {
            Socket s = socket;
            if (s == null || !connected) {
                return;
            }
            String header = "35=" + msgType + "\u000149=" + senderCompId + "\u000156=" + targetCompId + "\u000134="
                    + outbound++ + "\u000152=" + TIME.format(LocalDateTime.now(ZoneOffset.UTC)) + "\u0001";
            String content = header + body;
            String prefix = "8=FIX.4.4\u00019=" + content.getBytes(StandardCharsets.US_ASCII).length + "\u0001";
            byte[] message = (prefix + content).getBytes(StandardCharsets.US_ASCII);
            int sum = 0;
            for (final byte b : message) {
                sum += b & 0xFF;
            }
            String trailer = String.format("10=%03d\u0001", sum % 256);
            try {
                OutputStream out = s.getOutputStream();
                out.write(message);
                out.write(trailer.getBytes(StandardCharsets.US_ASCII));
            } catch (final IOException e) {
                connected = false;
                LOG.warn("Soak session {}: send failed ({})", senderCompId, e.toString());
            }
        }
    }

    /// Reports received with an `ExecType`.
    ///
    /// @param execType the `ExecType`
    /// @return the count
    long reports(final char execType) {
        return reportsByExecType[execType & 0x7F].get();
    }

    /// Cancel rejects received.
    ///
    /// @return the count
    long cancelRejects() {
        return cancelRejects.get();
    }

    /// Session-level and business rejects received.
    ///
    /// @return the count
    long rejects() {
        return sessionRejects.get() + businessRejects.get();
    }

    /// Whether the session is up.
    ///
    /// @return whether connected
    boolean connected() {
        return connected;
    }

    @Override
    public String toString() {
        return senderCompId;
    }

    @Override
    public void close() {
        connected = false;
        Socket s = socket;
        if (s != null) {
            try {
                s.close();
            } catch (final IOException e) {
                // closing
            }
        }
    }

    private void read(final Socket s) {
        try {
            InputStream in = s.getInputStream();
            byte[] buffer = new byte[1 << 20];
            int filled = 0;
            while (true) {
                int read = in.read(buffer, filled, buffer.length - filled);
                if (read < 0) {
                    break;
                }
                filled += read;
                int consumed = 0;
                int end;
                while ((end = messageEnd(buffer, consumed, filled)) >= 0) {
                    onMessage(buffer, consumed, end);
                    consumed = end;
                }
                System.arraycopy(buffer, consumed, buffer, 0, filled - consumed);
                filled -= consumed;
            }
        } catch (final IOException e) {
            if (connected) {
                LOG.warn("Soak session {}: connection lost ({})", senderCompId, e.toString());
            }
        } finally {
            connected = false;
        }
    }

    private void onMessage(final byte[] buffer, final int from, final int to) {
        Inbound in = Inbound.parse(buffer, from, to);
        String testReqId = in.testReqId();
        switch (in.msgType()) {
            case 'A' -> logon.countDown();
            case '8' -> reportsByExecType[in.execType() & 0x7F].incrementAndGet();
            case '9' -> cancelRejects.incrementAndGet();
            case '3' -> sessionRejects.incrementAndGet();
            case 'j' -> businessRejects.incrementAndGet();
            case '1' -> send("0", testReqId != null ? "112=" + testReqId + "\u0001" : "");
            case '5' -> connected = false;
            default -> {
                // heartbeats
            }
        }
    }

    /// The fields of an inbound message the session acts on.
    ///
    /// @param msgType MsgType (35), when one character, or 0
    /// @param execType ExecType (150), when one character, or 0
    /// @param testReqId TestReqID (112), if present
    private record Inbound(char msgType, char execType, @Nullable String testReqId) {

        static Inbound parse(final byte[] buffer, final int from, final int to) {
            char msgType = 0;
            char execType = 0;
            String testReqId = null;
            int i = from;
            while (i < to) {
                int eq = indexOf(buffer, i, to, (byte) '=');
                int soh = indexOf(buffer, eq, to, SOH);
                int tag = tagNumber(buffer, i, eq);
                boolean oneChar = soh - eq == 2;
                if (tag == 35 && oneChar) {
                    msgType = (char) buffer[eq + 1];
                } else if (tag == 150 && oneChar) {
                    execType = (char) buffer[eq + 1];
                } else if (tag == 112) {
                    testReqId = new String(buffer, eq + 1, soh - eq - 1, StandardCharsets.US_ASCII);
                }
                i = soh + 1;
            }
            return new Inbound(msgType, execType, testReqId);
        }

        private static int indexOf(final byte[] buffer, final int from, final int to, final byte b) {
            int i = from;
            while (i < to && buffer[i] != b) {
                i++;
            }
            return i;
        }

        private static int tagNumber(final byte[] buffer, final int from, final int to) {
            int tag = 0;
            for (int k = from; k < to; k++) {
                tag = tag * 10 + (buffer[k] - '0');
            }
            return tag;
        }
    }

    private static int messageEnd(final byte[] buffer, final int from, final int to) {
        for (int i = from; i + 4 < to; i++) {
            if (buffer[i] == SOH && buffer[i + 1] == '1' && buffer[i + 2] == '0' && buffer[i + 3] == '=') {
                for (int j = i + 4; j < to; j++) {
                    if (buffer[j] == SOH) {
                        return j + 1;
                    }
                }
                return -1;
            }
        }
        return -1;
    }
}
