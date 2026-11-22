/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static com.soliscode.market.marketdata.sbe.RetransmissionWireFormat.ERR_FUTURE;
import static com.soliscode.market.marketdata.sbe.RetransmissionWireFormat.ERR_GAP_TOO_OLD;
import static com.soliscode.market.marketdata.sbe.RetransmissionWireFormat.ERR_INVALID_RANGE;
import static com.soliscode.market.marketdata.sbe.RetransmissionWireFormat.ERR_UNKNOWN_CHANNEL;
import static com.soliscode.market.marketdata.sbe.RetransmissionWireFormat.ERR_UNKNOWN_FORMAT;
import static com.soliscode.market.marketdata.sbe.RetransmissionWireFormat.TYPE_DATA;
import static com.soliscode.market.marketdata.sbe.RetransmissionWireFormat.TYPE_END;
import static com.soliscode.market.marketdata.sbe.RetransmissionWireFormat.TYPE_ERROR;

/// F-037 Phase 2 TCP retransmission service. A subscriber dials in
/// when it detects a gap on its multicast feed, sends a one-shot
/// `(formatId, channelName, fromSeq, toSeq)` request, receives the
/// requested bytes from the corresponding
/// {@link RingBufferRetransmissionStore}, and disconnects.
///
/// Per Rule REC-3 the service runs on dedicated threads — its
/// behavior does not affect the matching dispatch path. Per
/// Rule REC-2 out-of-buffer requests receive a `GAP_TOO_OLD` reply;
/// the subscriber's recovery fallback is the periodic snapshot
/// channel (N5).
///
/// **Threading model — thread-per-connection.** A single acceptor
/// thread blocks on `ServerSocket.accept`; each accepted connection
/// spawns a worker thread that handles the request-reply-close cycle
/// and exits. Phase 2 MVP scope; under realistic gap-fill load (rare
/// + short-lived requests) this is adequate. NIO upgrade is a Phase 3
/// option if needed.
///
/// **Bulk-fail semantics for partial gaps.** If any seqNum in the
/// requested range is `AgedOut`, the service replies with one
/// `ERR_GAP_TOO_OLD` frame instead of partial data. Subscribers
/// recover via the snapshot channel; mixing partial DATA with gaps
/// would force every client to also implement a snapshot-fallback
/// path for the missing seqNums anyway, so the simpler protocol
/// wins. Documented in `requirements.md AC-13` and the design doc.
public final class RetransmissionService {

    /// Max requested seqNum range per request — defensive against
    /// pathological clients asking for the whole history. 100 000
    /// matches the default ring buffer slot count.
    public static final int MAX_REQUEST_RANGE = 100_000;

    /// Max payload bytes per DATA frame — defensive cap matching the
    /// SBE encoder's default buffer size.
    public static final int MAX_PAYLOAD_BYTES = 8 * 1024;

    private static final Logger LOG = LoggerFactory.getLogger(RetransmissionService.class);

    private final int listenPort;
    private final Map<RouteKey, RingBufferRetransmissionStore> routes;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong requestsServed = new AtomicLong(0);
    private final AtomicLong requestsRejected = new AtomicLong(0);

    private volatile @Nullable ServerSocket serverSocket;
    private volatile @Nullable Thread acceptorThread;
    private final List<Thread> workers = new ArrayList<>();

    /// Constructs a service that listens on `listenPortArg` and serves
    /// retransmission requests from the supplied route map. A `RouteKey`
    /// is `(formatId, channelName)` — the service looks up the store
    /// for each inbound request and replies from it.
    ///
    /// @param listenPortArg TCP port to bind on; 0 = ephemeral (test use)
    /// @param routesArg map of `(formatId, channelName)` → store
    public RetransmissionService(final int listenPortArg,
                                  final Map<RouteKey, RingBufferRetransmissionStore> routesArg) {
        this.listenPort = listenPortArg;
        this.routes = new HashMap<>(routesArg);
    }

    /// Binds the server socket + starts the acceptor thread. Idempotent
    /// — repeated calls after start are no-ops.
    ///
    /// @throws IOException if the server socket cannot be bound
    public void start() throws IOException {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        ServerSocket ss = new ServerSocket(listenPort);
        ss.setReuseAddress(true);
        this.serverSocket = ss;
        Thread t = new Thread(() -> acceptLoop(ss), "md-sbe-retransmission-acceptor");
        t.setDaemon(true);
        this.acceptorThread = t;
        t.start();
        LOG.info("F-037 RetransmissionService listening on port {} (routes={})",
                ss.getLocalPort(), routes.keySet());
    }

    /// Returns the bound port. Useful when `listenPort=0` (ephemeral
    /// binding for tests).
    ///
    /// @return bound port, or -1 if not started
    public int boundPort() {
        ServerSocket ss = serverSocket;
        return ss == null ? -1 : ss.getLocalPort();
    }

    /// Closes the listener + joins acceptor + worker threads.
    /// Idempotent.
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        ServerSocket ss = serverSocket;
        if (ss != null) {
            try {
                ss.close();
            } catch (final IOException e) {
                LOG.debug("ServerSocket.close failed", e);
            }
        }
        Thread t = acceptorThread;
        if (t != null) {
            t.interrupt();
            try {
                t.join(2_000);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (workers) {
            for (final Thread w : workers) {
                w.interrupt();
            }
            for (final Thread w : workers) {
                try {
                    w.join(2_000);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            workers.clear();
        }
        LOG.info("F-037 RetransmissionService stopped (served={} rejected={})",
                requestsServed.get(), requestsRejected.get());
    }

    /// Counts of served + rejected requests since start. Test +
    /// metrics visibility.
    ///
    /// @return the number of retransmission requests served since start
    public long requestsServed() {
        return requestsServed.get();
    }

    /// Count of rejected retransmission requests since start.
    ///
    /// @return the number of retransmission requests rejected since start
    public long requestsRejected() {
        return requestsRejected.get();
    }

    // ---- internals -----------------------------------------------------

    private void acceptLoop(final ServerSocket ss) {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try {
                Socket conn = ss.accept();
                Thread w = new Thread(() -> handleConnection(conn),
                        "md-sbe-retransmission-worker-" + conn.getPort());
                w.setDaemon(true);
                synchronized (workers) {
                    workers.add(w);
                }
                w.start();
            } catch (final SocketException e) {
                // ServerSocket closed during stop(); exit cleanly.
                if (running.get()) {
                    LOG.warn("Acceptor exiting due to socket exception", e);
                }
                return;
            } catch (final IOException e) {
                LOG.warn("Acceptor IO error; continuing", e);
            }
        }
    }

    private void handleConnection(final Socket conn) {
        try (conn;
             DataInputStream in = new DataInputStream(conn.getInputStream());
             DataOutputStream out = new DataOutputStream(conn.getOutputStream())) {
            Request req = readRequest(in);
            try {
                serveRequest(req, out);
                requestsServed.incrementAndGet();
            } catch (final RequestRejected r) {
                writeError(out, r.code, r.message);
                writeEnd(out);
                requestsRejected.incrementAndGet();
            }
        } catch (final EOFException e) {
            LOG.debug("Retransmission client disconnected mid-request");
        } catch (final IOException e) {
            LOG.warn("Retransmission connection IO error", e);
        }
    }

    private static Request readRequest(final DataInputStream in) throws IOException {
        int frameLen = in.readInt();
        if (frameLen <= 0 || frameLen > 1024) {
            throw new RequestRejected(ERR_INVALID_RANGE,
                    "request frame length out of range: " + frameLen);
        }
        int formatIdLen = in.readUnsignedByte();
        byte[] formatIdBytes = new byte[formatIdLen];
        in.readFully(formatIdBytes);
        String formatId = new String(formatIdBytes, StandardCharsets.UTF_8);
        int channelLen = in.readUnsignedByte();
        byte[] channelBytes = new byte[channelLen];
        in.readFully(channelBytes);
        String channelName = new String(channelBytes, StandardCharsets.UTF_8);
        long fromSeq = in.readLong();
        long toSeq = in.readLong();
        return new Request(formatId, channelName, fromSeq, toSeq);
    }

    private void serveRequest(final Request req, final DataOutputStream out)
            throws IOException {
        RingBufferRetransmissionStore store = routeFor(req);
        validateRange(req, store);
        // Pre-flight pass: detect any AgedOut before sending any DATA.
        // Bulk-fail semantics — subscribers recover the entire range
        // via snapshot rather than mixing DATA with gaps.
        UnsafeBuffer scratch = new UnsafeBuffer(new byte[MAX_PAYLOAD_BYTES]);
        preflight(req, store, scratch);
        // All-or-nothing pre-flight succeeded — emit DATA per seq.
        for (long seq = req.fromSeq; seq <= req.toSeq; seq++) {
            RingBufferRetransmissionStore.ReadResult r = store.read(seq, scratch);
            if (!(r instanceof RingBufferRetransmissionStore.Ok ok)) {
                // Race: a seq that was Ok in the pre-flight pass aged
                // out before we got here. Abort cleanly.
                throw new RequestRejected(ERR_GAP_TOO_OLD,
                        "seqNum " + seq + " aged out during reply");
            }
            writeData(out, seq, scratch, ok.length());
        }
        writeEnd(out);
    }

    /// The store serving the request's `(formatId, channel)`, or a rejection naming which of the
    /// two is unknown.
    private RingBufferRetransmissionStore routeFor(final Request req) {
        RingBufferRetransmissionStore store = routes.get(
                new RouteKey(req.formatId, req.channelName));
        if (store == null) {
            throw new RequestRejected(unknownRouteCode(req.formatId),
                    "no route for formatId=" + req.formatId
                    + " channel=" + req.channelName);
        }
        return store;
    }

    private short unknownRouteCode(final String formatId) {
        if (formatId == null || formatId.isEmpty()) {
            return ERR_UNKNOWN_FORMAT;
        }
        for (final RouteKey k : routes.keySet()) {
            if (k.formatId().equals(formatId)) {
                return ERR_UNKNOWN_CHANNEL;
            }
        }
        return ERR_UNKNOWN_FORMAT;
    }

    private static void validateRange(final Request req, final RingBufferRetransmissionStore store) {
        if (req.fromSeq < 1 || req.toSeq < req.fromSeq) {
            throw new RequestRejected(ERR_INVALID_RANGE,
                    "invalid range [" + req.fromSeq + ", " + req.toSeq + "]");
        }
        long range = req.toSeq - req.fromSeq + 1;
        if (range > MAX_REQUEST_RANGE) {
            throw new RequestRejected(ERR_INVALID_RANGE,
                    "range " + range + " exceeds MAX_REQUEST_RANGE=" + MAX_REQUEST_RANGE);
        }
        if (req.fromSeq > store.writeHead()) {
            throw new RequestRejected(ERR_FUTURE,
                    "fromSeq " + req.fromSeq + " > writeHead " + store.writeHead());
        }
    }

    private static void preflight(final Request req, final RingBufferRetransmissionStore store,
                                  final UnsafeBuffer scratch) {
        for (long seq = req.fromSeq; seq <= req.toSeq; seq++) {
            RingBufferRetransmissionStore.ReadResult r = store.read(seq, scratch);
            if (r instanceof RingBufferRetransmissionStore.AgedOut) {
                throw new RequestRejected(ERR_GAP_TOO_OLD,
                        "seqNum " + seq + " has aged out of the ring");
            }
            if (r instanceof RingBufferRetransmissionStore.Future) {
                throw new RequestRejected(ERR_FUTURE,
                        "seqNum " + seq + " not yet emitted (writeHead="
                        + store.writeHead() + ")");
            }
        }
    }

    private static void writeData(final DataOutputStream out, final long seq,
                                   final UnsafeBuffer scratch, final int length)
            throws IOException {
        int frameLen = 1 + 8 + 4 + length;
        out.writeInt(frameLen);
        out.writeByte(TYPE_DATA);
        out.writeLong(seq);
        out.writeInt(length);
        byte[] payload = new byte[length];
        scratch.getBytes(0, payload);
        out.write(payload);
    }

    private static void writeError(final DataOutputStream out, final short code,
                                    final String msg) throws IOException {
        byte[] msgBytes = msg.getBytes(StandardCharsets.UTF_8);
        int frameLen = 1 + 2 + 2 + msgBytes.length;
        out.writeInt(frameLen);
        out.writeByte(TYPE_ERROR);
        out.writeShort(code);
        out.writeShort(msgBytes.length);
        out.write(msgBytes);
    }

    private static void writeEnd(final DataOutputStream out) throws IOException {
        out.writeInt(1);
        out.writeByte(TYPE_END);
    }

    /// `(formatId, channelName)` route key.
    ///
    /// @param formatId the MD format-plugin identifier
    /// @param channelName the channel name within the plugin
    public record RouteKey(String formatId, String channelName) { }

    private record Request(String formatId, String channelName,
                            long fromSeq, long toSeq) { }

    private static final class RequestRejected extends RuntimeException {
        final short code;
        final String message;
        RequestRejected(final short codeArg, final String messageArg) {
            super(messageArg);
            this.code = codeArg;
            this.message = messageArg;
        }
    }
}
