/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fixp;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.test.fixp.FixpFrameDecoder.Decoded;
import com.soliscode.market.test.fixp.FixpReceived.Kind;
import com.soliscode.market.test.fixp.sbe.oe.generated.NewOrderSingleEncoder;
import com.soliscode.market.test.fixp.sbe.oe.generated.OrderCancelReplaceRequestEncoder;
import com.soliscode.market.test.fixp.sbe.oe.generated.OrderCancelRequestEncoder;
import com.soliscode.market.test.fixp.sbe.oe.generated.OrderMassCancelRequestEncoder;
import com.soliscode.market.test.fixp.sbe.session.generated.EstablishEncoder;
import com.soliscode.market.test.fixp.sbe.session.generated.FinishedReceivingEncoder;
import com.soliscode.market.test.fixp.sbe.session.generated.FinishedSendingEncoder;
import com.soliscode.market.test.fixp.sbe.session.generated.FlowType;
import com.soliscode.market.test.fixp.sbe.session.generated.MessageHeaderEncoder;
import com.soliscode.market.test.fixp.sbe.session.generated.NegotiateEncoder;
import com.soliscode.market.test.fixp.sbe.session.generated.RetransmitRequestEncoder;
import com.soliscode.market.test.fixp.sbe.session.generated.SequenceEncoder;
import com.soliscode.market.test.fixp.sbe.session.generated.TerminateEncoder;
import com.soliscode.market.test.fixp.sbe.session.generated.TerminationCode;

/// The standard FIXP/SBE client of Feature 042's system tests (TST-1, design §10; T-0434): a FIXP 1.1
/// initiator over a plain TCP socket, its Idempotent flow to the venue and the venue's Recoverable
/// flow back, with codecs generated from its own copies of the published FIXP session schema and the
/// venue's published application schema (`src/main/sbe`), not from the venue's classes.
///
/// It sends what a test asks, numbering its application messages implicitly (from the Establish's
/// NextSeqNo, or a Sequence), and keeps the connection alive with a Sequence each keepalive interval.
/// It records every message the venue sends as a [FixpReceived], numbering the venue's application
/// messages as a FIXP client must, from the EstablishmentAck, a Retransmission or a Sequence, one per
/// application message; [#errors] lists each one whose venue header says another number, or whose
/// `possRetrans` flag disagrees with whether it came inside a retransmission. It answers nothing on
/// its own: a test sends FinishedReceiving, RetransmitRequest and the rest itself. A frame whose
/// framing is wrong (a length no frame has, another encoding type than SBE 1.0 little-endian) or
/// whose message overruns it ends the connection and is listed in [#errors]. It does not close the
/// connection on the venue's Terminate: the venue closes it, and [#awaitDisconnected] shows that it
/// did.
///
/// One connection at a time: [#connect] after [#disconnect], or once the venue has closed the
/// connection (after its Terminate), opens a new one, the session id and the outbound number kept,
/// for a re-Establish.
public final class FixpTestClient implements AutoCloseable {

    /// The keepalive interval asked for by default, in milliseconds.
    public static final long DEFAULT_KEEPALIVE_MILLIS = 10_000L;

    private static final Logger LOG = LoggerFactory.getLogger(FixpTestClient.class);
    private static final int BUFFER_BYTES = 1 << 16;
    private static final long KEEPALIVE_POLL_MILLIS = 20L;

    private final String host;
    private final int port;
    private final String credentials;
    private final String name;

    private final Object sendLock = new Object();
    private final UnsafeBuffer out = new UnsafeBuffer(new byte[BUFFER_BYTES]);
    private final MessageHeaderEncoder sessionHeader = new MessageHeaderEncoder();
    private final com.soliscode.market.test.fixp.sbe.oe.generated.MessageHeaderEncoder applicationHeader =
            new com.soliscode.market.test.fixp.sbe.oe.generated.MessageHeaderEncoder();
    private final NegotiateEncoder negotiate = new NegotiateEncoder();
    private final EstablishEncoder establish = new EstablishEncoder();
    private final SequenceEncoder sequence = new SequenceEncoder();
    private final RetransmitRequestEncoder retransmitRequest = new RetransmitRequestEncoder();
    private final TerminateEncoder terminate = new TerminateEncoder();
    private final FinishedSendingEncoder finishedSending = new FinishedSendingEncoder();
    private final FinishedReceivingEncoder finishedReceiving = new FinishedReceivingEncoder();
    private final NewOrderSingleEncoder newOrder = new NewOrderSingleEncoder();
    private final OrderCancelRequestEncoder cancel = new OrderCancelRequestEncoder();
    private final OrderCancelReplaceRequestEncoder replace = new OrderCancelReplaceRequestEncoder();
    private final OrderMassCancelRequestEncoder massCancel = new OrderMassCancelRequestEncoder();

    private final List<FixpReceived> received = new ArrayList<>();
    private final List<String> errors = new ArrayList<>();

    private volatile LongSupplier clock = () -> TimeUnit.MILLISECONDS.toNanos(System.currentTimeMillis());
    private volatile @Nullable SocketChannel channel;
    private volatile @Nullable UUID sessionId;
    private volatile long keepaliveMillis;
    private volatile long lastSentNanos;
    // guarded by sendLock
    private long nextOutSeqNo = 1L;
    // the connection's number, from 1: guarded by both sendLock and received (set under both)
    private long generation;
    // the reader thread's own
    private long nextInSeqNo;
    private long retransmitting;

    /// A client of the venue's binary order-entry port.
    ///
    /// @param hostArg the venue's host
    /// @param portArg its binary order-entry port
    /// @param credentialsArg the credentials of Negotiate and Establish: the configured session's client
    ///        CompID, then `:` and its password if it has one
    public FixpTestClient(final String hostArg, final int portArg, final String credentialsArg) {
        this.host = hostArg;
        this.port = portArg;
        this.credentials = credentialsArg;
        int colon = credentialsArg.indexOf(':');
        this.name = colon < 0 ? credentialsArg : credentialsArg.substring(0, colon);
    }

    /// Sets the source of the timestamps of Negotiate, Establish and RetransmitRequest, nanoseconds
    /// since the epoch; the system clock by default.
    ///
    /// @param source the source, the venue's clock for a venue on a test clock
    /// @return this
    public FixpTestClient clock(final LongSupplier source) {
        this.clock = source;
        return this;
    }

    // ---------------------------------------------------------------- connection

    /// Opens a connection and starts reading from it.
    ///
    /// @return this
    /// @throws UncheckedIOException if the venue does not take the connection
    public FixpTestClient connect() {
        if (isConnected()) {
            throw new IllegalStateException(name + ": already connected");
        }
        SocketChannel ch;
        try {
            ch = SocketChannel.open(new InetSocketAddress(host, port));
            ch.setOption(StandardSocketOptions.TCP_NODELAY, true);
        } catch (final IOException e) {
            throw new UncheckedIOException(name + ": cannot connect to " + host + ":" + port, e);
        }
        long connection;
        // under both locks: an old connection's reader and keepalive threads see the new generation
        // before the new connection is used, and record or send nothing more
        synchronized (sendLock) {
            synchronized (received) {
                connection = ++generation;
                nextInSeqNo = 0L;
                retransmitting = 0L;
            }
            keepaliveMillis = 0L;
            channel = ch;
        }
        Thread reader = new Thread(() -> read(ch, connection), "fixp-client-" + name);
        reader.setDaemon(true);
        reader.start();
        Thread keepalive = new Thread(() -> keepAlive(ch, connection), "fixp-keepalive-" + name);
        keepalive.setDaemon(true);
        keepalive.start();
        return this;
    }

    /// Whether a connection is open: neither side has closed it.
    ///
    /// @return `true` while connected
    public boolean isConnected() {
        SocketChannel ch = channel;
        return ch != null && ch.isOpen();
    }

    /// Waits for the connection to be closed, by the venue or by this client.
    ///
    /// @param timeout how long to wait
    /// @return `true` if it closed in time
    public boolean awaitDisconnected(final Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (isConnected() && System.nanoTime() < deadline) {
            pause();
        }
        return !isConnected();
    }

    /// Closes the connection without a Terminate, as a lost connection.
    public void disconnect() {
        SocketChannel ch = channel;
        if (ch != null) {
            try {
                ch.close();
            } catch (final IOException e) {
                LOG.debug("{}: close failed", name, e);
            }
        }
    }

    /// Closes the connection.
    @Override
    public void close() {
        disconnect();
    }

    // ---------------------------------------------------------------- session messages

    /// Sends Negotiate for a new FIXP session, Idempotent, and waits for the answer.
    ///
    /// @param id the session id
    /// @param timeout how long to wait
    /// @return the NegotiationResponse or NegotiationReject
    public FixpReceived negotiate(final UUID id, final Duration timeout) {
        int mark = mark();
        synchronized (sendLock) {
            negotiate.wrapAndApplyHeader(out, FixpFrameDecoder.SOFH_LENGTH, sessionHeader);
            putSessionId(negotiate.offset() + NegotiateEncoder.sessionIdEncodingOffset(), id);
            byte[] bytes = credentials.getBytes(StandardCharsets.UTF_8);
            negotiate.timestamp(clock.getAsLong()).clientFlow(FlowType.Idempotent)
                    .putCredentials(bytes, 0, bytes.length);
            send(negotiate.encodedLength());
        }
        FixpReceived answer = awaitFrom(mark,
                m -> m.kind() == Kind.NEGOTIATION_RESPONSE || m.kind() == Kind.NEGOTIATION_REJECT, timeout);
        if (answer.kind() == Kind.NEGOTIATION_RESPONSE) {
            // the client's session is the Negotiate's only once the venue takes it
            sessionId = id;
        }
        return answer;
    }

    /// Sends Establish for the session negotiated last, the client's next number its NextSeqNo, and
    /// waits for the answer. From the EstablishmentAck on, the client sends a Sequence whenever it has
    /// sent nothing for the keepalive interval.
    ///
    /// @param keepalive the keepalive interval, in milliseconds
    /// @param nextSeqNo the number of the client's next application message
    /// @param timeout how long to wait
    /// @return the EstablishmentAck or EstablishmentReject
    public FixpReceived establish(final long keepalive, final long nextSeqNo, final Duration timeout) {
        return establishAs(currentSessionId(), keepalive, nextSeqNo, timeout);
    }

    /// Sends Establish for `id` and waits for the answer; the client's session id and numbering
    /// become the Establish's only on an EstablishmentAck, so that a refused one leaves an
    /// established connection's as they were (FXS-8).
    private FixpReceived establishAs(final UUID id, final long keepalive, final long nextSeqNo,
            final Duration timeout) {
        int mark = mark();
        synchronized (sendLock) {
            establish.wrapAndApplyHeader(out, FixpFrameDecoder.SOFH_LENGTH, sessionHeader);
            putSessionId(establish.offset() + EstablishEncoder.sessionIdEncodingOffset(), id);
            byte[] bytes = credentials.getBytes(StandardCharsets.UTF_8);
            establish.timestamp(clock.getAsLong()).keepaliveInterval(keepalive).nextSeqNo(nextSeqNo)
                    .putCredentials(bytes, 0, bytes.length);
            send(establish.encodedLength());
        }
        FixpReceived answer = awaitFrom(mark,
                m -> m.kind() == Kind.ESTABLISHMENT_ACK || m.kind() == Kind.ESTABLISHMENT_REJECT, timeout);
        if (answer.kind() == Kind.ESTABLISHMENT_ACK) {
            synchronized (sendLock) {
                sessionId = id;
                nextOutSeqNo = nextSeqNo;
            }
            keepaliveMillis = keepalive;
        }
        return answer;
    }

    /// Sends Establish for a session negotiated before, perhaps by another client object (a member's
    /// process that restarted keeps its session id and numbers), and waits for the answer.
    ///
    /// @param id the session id
    /// @param keepalive the keepalive interval, in milliseconds
    /// @param nextSeqNo the number of the client's next application message
    /// @param timeout how long to wait
    /// @return the EstablishmentAck or EstablishmentReject
    public FixpReceived establish(final UUID id, final long keepalive, final long nextSeqNo, final Duration timeout) {
        return establishAs(id, keepalive, nextSeqNo, timeout);
    }

    /// Re-establishes the session on this connection, continuing the client's own numbering.
    ///
    /// @param timeout how long to wait
    /// @return the EstablishmentAck or EstablishmentReject
    public FixpReceived reestablish(final Duration timeout) {
        return establish(DEFAULT_KEEPALIVE_MILLIS, nextOutSeqNo(), timeout);
    }

    /// Negotiates a new session with a random id and establishes it, numbering from 1.
    ///
    /// @param timeout how long to wait for each answer
    /// @return the EstablishmentAck
    /// @throws IllegalStateException if either is refused
    public FixpReceived negotiateAndEstablish(final Duration timeout) {
        FixpReceived negotiated = negotiate(UUID.randomUUID(), timeout);
        if (negotiated.kind() != Kind.NEGOTIATION_RESPONSE) {
            throw new IllegalStateException(name + ": Negotiate refused: " + negotiated);
        }
        FixpReceived established = establish(DEFAULT_KEEPALIVE_MILLIS, 1L, timeout);
        if (established.kind() != Kind.ESTABLISHMENT_ACK) {
            throw new IllegalStateException(name + ": Establish refused: " + established);
        }
        return established;
    }

    /// Sends a Sequence that sets the client's next number, a gap if it skips any.
    ///
    /// @param nextSeqNo the number of the client's next application message
    public void sequence(final long nextSeqNo) {
        synchronized (sendLock) {
            nextOutSeqNo = nextSeqNo;
            sendSequence();
        }
    }

    /// Sends RetransmitRequest for venue messages `from .. from + count - 1`.
    ///
    /// @param from the first number
    /// @param count how many
    public void retransmitRequest(final long from, final long count) {
        synchronized (sendLock) {
            retransmitRequest.wrapAndApplyHeader(out, FixpFrameDecoder.SOFH_LENGTH, sessionHeader);
            putSessionId(retransmitRequest.offset() + RetransmitRequestEncoder.sessionIdEncodingOffset());
            retransmitRequest.timestamp(clock.getAsLong()).fromSeqNo(from).count(count);
            send(retransmitRequest.encodedLength());
        }
    }

    /// Sends FinishedSending, its LastSeqNo the client's last application message.
    public void finishedSending() {
        synchronized (sendLock) {
            finishedSending.wrapAndApplyHeader(out, FixpFrameDecoder.SOFH_LENGTH, sessionHeader);
            putSessionId(finishedSending.offset() + FinishedSendingEncoder.sessionIdEncodingOffset());
            finishedSending.lastSeqNo(nextOutSeqNo - 1L);
            send(finishedSending.encodedLength());
        }
    }

    /// Sends FinishedReceiving.
    public void finishedReceiving() {
        synchronized (sendLock) {
            finishedReceiving.wrapAndApplyHeader(out, FixpFrameDecoder.SOFH_LENGTH, sessionHeader);
            putSessionId(finishedReceiving.offset() + FinishedReceivingEncoder.sessionIdEncodingOffset());
            send(finishedReceiving.encodedLength());
        }
    }

    /// Sends Terminate.
    ///
    /// @param code its code
    /// @param reason its reason
    public void terminate(final TerminationCode code, final String reason) {
        synchronized (sendLock) {
            terminate.wrapAndApplyHeader(out, FixpFrameDecoder.SOFH_LENGTH, sessionHeader);
            putSessionId(terminate.offset() + TerminateEncoder.sessionIdEncodingOffset());
            terminate.code(code).reason(reason);
            send(terminate.encodedLength());
        }
    }

    // ---------------------------------------------------------------- application messages

    /// Sends a NewOrderSingle.
    ///
    /// @param order its fields
    /// @return its number in the client's flow
    public long newOrder(final FixpOrder order) {
        synchronized (sendLock) {
            newOrder.wrapAndApplyHeader(out, FixpFrameDecoder.SOFH_LENGTH, applicationHeader);
            out.setMemory(newOrder.offset(), NewOrderSingleEncoder.BLOCK_LENGTH, (byte) 0);
            order.encode(newOrder);
            return sendApplication(newOrder.encodedLength());
        }
    }

    /// Sends an OrderCancelReplaceRequest.
    ///
    /// @param order its fields, the OrigClOrdID among them
    /// @return its number in the client's flow
    public long replace(final FixpOrder order) {
        synchronized (sendLock) {
            replace.wrapAndApplyHeader(out, FixpFrameDecoder.SOFH_LENGTH, applicationHeader);
            out.setMemory(replace.offset(), OrderCancelReplaceRequestEncoder.BLOCK_LENGTH, (byte) 0);
            order.encode(replace);
            return sendApplication(replace.encodedLength());
        }
    }

    /// Sends an OrderCancelRequest.
    ///
    /// @param clOrdId its ClOrdID (11)
    /// @param origClOrdId the order's ClOrdID (41)
    /// @param symbol the Symbol (55)
    /// @param side the Side (54)
    /// @return its number in the client's flow
    public long cancel(final String clOrdId, final String origClOrdId, final String symbol, final char side) {
        synchronized (sendLock) {
            cancel.wrapAndApplyHeader(out, FixpFrameDecoder.SOFH_LENGTH, applicationHeader);
            out.setMemory(cancel.offset(), OrderCancelRequestEncoder.BLOCK_LENGTH, (byte) 0);
            cancel.clOrdId(clOrdId).origClOrdId(origClOrdId).orderId(OrderCancelRequestEncoder.orderIdNullValue())
                    .symbol(symbol).securityId("").side((byte) side);
            return sendApplication(cancel.encodedLength());
        }
    }

    /// Sends an OrderMassCancelRequest.
    ///
    /// @param clOrdId its ClOrdID (11)
    /// @param requestType the MassCancelRequestType (530): `1` by security, `7` all orders
    /// @param symbol the Symbol (55), empty for none
    /// @return its number in the client's flow
    public long massCancel(final String clOrdId, final char requestType, final String symbol) {
        synchronized (sendLock) {
            massCancel.wrapAndApplyHeader(out, FixpFrameDecoder.SOFH_LENGTH, applicationHeader);
            out.setMemory(massCancel.offset(), OrderMassCancelRequestEncoder.BLOCK_LENGTH, (byte) 0);
            massCancel.clOrdId(clOrdId).massCancelRequestType((byte) requestType).symbol(symbol).securityId("");
            return sendApplication(massCancel.encodedLength());
        }
    }

    /// The number the client's next application message takes.
    ///
    /// @return it
    public long nextOutSeqNo() {
        synchronized (sendLock) {
            return nextOutSeqNo;
        }
    }

    /// The id of the session negotiated last.
    ///
    /// @return it, or `null` before any Negotiate
    public @Nullable UUID sessionId() {
        return sessionId;
    }

    // ---------------------------------------------------------------- received

    /// Every message received so far, in order.
    ///
    /// @return a copy
    public List<FixpReceived> received() {
        synchronized (received) {
            return List.copyOf(received);
        }
    }

    /// How many messages have been received so far: a mark for [#awaitFrom].
    ///
    /// @return the count
    public int mark() {
        synchronized (received) {
            return received.size();
        }
    }

    /// Forgets the messages received so far and the errors found in them.
    ///
    /// @return what was forgotten: taken under the same lock as the clear, so that a caller misses no
    ///         message received and no error found between an earlier read and the clear
    public Cleared clearReceived() {
        synchronized (received) {
            Cleared cleared = new Cleared(List.copyOf(received), List.copyOf(errors));
            received.clear();
            errors.clear();
            return cleared;
        }
    }

    /// What [#clearReceived] forgot.
    ///
    /// @param received the messages, in the order received
    /// @param errors the errors found in them
    public record Cleared(List<FixpReceived> received, List<String> errors) {
    }

    /// The numbering errors found: a venue application message whose header says another number than
    /// the client counts, or whose `possRetrans` flag disagrees with whether it came inside a
    /// retransmission.
    ///
    /// @return a copy
    public List<String> errors() {
        synchronized (received) {
            return List.copyOf(errors);
        }
    }

    /// The first message received, at any time, that matches.
    ///
    /// @param match what to wait for
    /// @param timeout how long to wait
    /// @return the message
    /// @throws AssertionError if none arrives in time
    public FixpReceived await(final Predicate<FixpReceived> match, final Duration timeout) {
        return awaitFrom(0, match, timeout);
    }

    /// The first message received at or after a [#mark] that matches.
    ///
    /// @param from the mark
    /// @param match what to wait for
    /// @param timeout how long to wait
    /// @return the message
    /// @throws AssertionError if none arrives in time
    public FixpReceived awaitFrom(final int from, final Predicate<FixpReceived> match, final Duration timeout) {
        FixpReceived found = poll(from, match, timeout);
        if (found == null) {
            throw new AssertionError(name + ": nothing matching within " + timeout + "; received " + received());
        }
        return found;
    }

    /// The first ExecutionReport for a ClOrdID of an ExecType.
    ///
    /// @param clOrdId the ClOrdID
    /// @param execType the ExecType (150)
    /// @param timeout how long to wait
    /// @return the report
    /// @throws AssertionError if none arrives in time
    public FixpReceived awaitExecutionReport(final String clOrdId, final char execType, final Duration timeout) {
        return await(m -> m.kind() == Kind.EXECUTION_REPORT && m.isFor(clOrdId)
                && Character.toString(execType).equals(m.get("execType")), timeout);
    }

    /// Whether nothing that matches arrives at or after a mark within a time.
    ///
    /// @param from the mark
    /// @param match what must not arrive
    /// @param within how long to watch
    /// @return `true` if nothing matched
    public boolean noneFrom(final int from, final Predicate<FixpReceived> match, final Duration within) {
        return poll(from, match, within) == null;
    }

    /// The messages received at or after a mark that match.
    ///
    /// @param from the mark
    /// @param match which
    /// @return them, in order
    public List<FixpReceived> matching(final int from, final Predicate<FixpReceived> match) {
        synchronized (received) {
            return received.subList(Math.min(from, received.size()), received.size()).stream().filter(match)
                    .toList();
        }
    }

    private @Nullable FixpReceived poll(final int from, final Predicate<FixpReceived> match, final Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        synchronized (received) {
            int next = from;
            while (true) {
                for (; next < received.size(); next++) {
                    if (match.test(received.get(next))) {
                        return received.get(next);
                    }
                }
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    return null;
                }
                try {
                    TimeUnit.NANOSECONDS.timedWait(received, left);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
    }

    // ---------------------------------------------------------------- internals

    private long sendApplication(final int bodyLength) {
        long seqNo = nextOutSeqNo;
        send(bodyLength);
        nextOutSeqNo = seqNo + 1L;
        return seqNo;
    }

    private void sendSequence() {
        sequence.wrapAndApplyHeader(out, FixpFrameDecoder.SOFH_LENGTH, sessionHeader).nextSeqNo(nextOutSeqNo);
        send(sequence.encodedLength());
    }

    private void putSessionId(final int at) {
        putSessionId(at, currentSessionId());
    }

    private void putSessionId(final int at, final UUID id) {
        out.putLong(at, id.getMostSignificantBits(), ByteOrder.BIG_ENDIAN);
        out.putLong(at + Long.BYTES, id.getLeastSignificantBits(), ByteOrder.BIG_ENDIAN);
    }

    private UUID currentSessionId() {
        UUID id = sessionId;
        if (id == null) {
            throw new IllegalStateException(name + ": no session negotiated");
        }
        return id;
    }

    /// Frames the message whose body is `bodyLength` bytes after its SBE header, and writes it.
    private void send(final int bodyLength) {
        int length = FixpFrameDecoder.SOFH_LENGTH + FixpFrameDecoder.HEADER_LENGTH + bodyLength;
        out.putInt(0, length, ByteOrder.BIG_ENDIAN);
        out.putShort(4, (short) FixpFrameDecoder.SBE_LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN);
        SocketChannel ch = channel;
        if (ch == null) {
            throw new IllegalStateException(name + ": not connected");
        }
        ByteBuffer bytes = ByteBuffer.wrap(out.byteArray(), 0, length);
        try {
            while (bytes.hasRemaining()) {
                ch.write(bytes);
            }
        } catch (final IOException e) {
            throw new UncheckedIOException(name + ": send failed", e);
        }
        lastSentNanos = System.nanoTime();
    }

    private void keepAlive(final SocketChannel ch, final long connection) {
        while (ch.isOpen()) {
            long interval = keepaliveMillis;
            if (interval > 0L && System.nanoTime() - lastSentNanos >= TimeUnit.MILLISECONDS.toNanos(interval)) {
                synchronized (sendLock) {
                    // never on a newer connection than its own
                    if (ch.isOpen() && generation == connection) {
                        sendQuietly();
                    }
                }
            }
            sleep(KEEPALIVE_POLL_MILLIS);
        }
    }

    private void sendQuietly() {
        try {
            sendSequence();
        } catch (final UncheckedIOException e) {
            LOG.debug("{}: keepalive not sent", name, e);
        }
    }

    private void read(final SocketChannel ch, final long connection) {
        UnsafeBuffer frame = new UnsafeBuffer(new byte[0]);
        ByteBuffer in = ByteBuffer.allocate(BUFFER_BYTES);
        UnsafeBuffer view = new UnsafeBuffer(in.array());
        FixpFrameDecoder decoder = new FixpFrameDecoder();
        try {
            while (ch.read(in) >= 0) {
                int end = in.position();
                int at = frames(decoder, view, frame, end, connection);
                in.limit(end).position(at);
                in.compact();
            }
        } catch (final IOException e) {
            LOG.debug("{}: connection ended", name, e);
        } catch (final RuntimeException e) {
            // a frame of a length no frame has, or one the client cannot decode (a value its schema
            // does not have), ends the connection: listed, so that a test shows why
            LOG.warn("{}: frame not read, connection ended", name, e);
            synchronized (received) {
                errors.add("frame not read: " + e);
            }
        } finally {
            disconnectQuietly(ch);
            synchronized (received) {
                received.notifyAll();
            }
        }
    }

    /// Decodes and records every whole frame in `view[0, end)`.
    ///
    /// @return where the first incomplete frame starts
    private int frames(final FixpFrameDecoder decoder, final UnsafeBuffer view, final UnsafeBuffer frame,
            final int end, final long connection) {
        int at = 0;
        while (end - at >= FixpFrameDecoder.SOFH_LENGTH) {
            int length = view.getInt(at, ByteOrder.BIG_ENDIAN);
            if (length < FixpFrameDecoder.SOFH_LENGTH + FixpFrameDecoder.HEADER_LENGTH || length > BUFFER_BYTES) {
                throw new IllegalStateException(name + ": bad frame length " + length);
            }
            int encoding = view.getShort(at + Integer.BYTES, ByteOrder.BIG_ENDIAN) & 0xFFFF;
            if (encoding != FixpFrameDecoder.SBE_LITTLE_ENDIAN) {
                throw new IllegalStateException(name + ": encoding type 0x" + Integer.toHexString(encoding)
                        + ", not SBE 1.0 little-endian (0xeb50)");
            }
            if (end - at < length) {
                break;
            }
            // the frame alone: a message whose fields overrun its frame is a decoding error, never
            // read from the next frame's bytes
            frame.wrap(view, at, length);
            // read before it is decoded, as FixTestClient stamps a FIX message, so that the two
            // clients' timings compare (T-0450)
            long readNanos = System.nanoTime();
            record(decoder.decode(frame, 0), connection, readNanos);
            at += length;
        }
        return at;
    }

    private void record(final Decoded decoded, final long connection, final long readNanos) {
        Kind kind = decoded.kind();
        synchronized (received) {
            if (generation != connection) {
                // read from a connection the test has already left for a new one
                return;
            }
            renumber(kind, decoded);
            long seqNo = 0L;
            boolean possRetrans = false;
            if (kind.isApplication()) {
                seqNo = nextInSeqNo++;
                possRetrans = retransmitting > 0L;
                retransmitting = Math.max(0L, retransmitting - 1L);
                check(decoded, seqNo, possRetrans);
            }
            received.add(new FixpReceived(kind, seqNo, possRetrans, decoded.fields(), readNanos));
            received.notifyAll();
        }
        // a Terminate is not closed here: the venue closes, and the reader then sees the end, so
        // that a test learns which side ended the connection
    }

    /// Sets the next venue number from a message that names it.
    private void renumber(final Kind kind, final Decoded decoded) {
        String next = decoded.fields().get("nextSeqNo");
        if (next == null) {
            return;
        }
        if (kind == Kind.ESTABLISHMENT_ACK || kind == Kind.SEQUENCE) {
            nextInSeqNo = Long.parseLong(next);
            retransmitting = 0L;
        } else if (kind == Kind.RETRANSMISSION) {
            nextInSeqNo = Long.parseLong(next);
            retransmitting = Long.parseLong(decoded.fields().getOrDefault("count", "0"));
        }
    }

    private void check(final Decoded decoded, final long seqNo, final boolean insideRetransmission) {
        if (!decoded.hasHeader()) {
            // NotApplied: the session schema's, without the venue's header
            return;
        }
        if (decoded.headerSeqNum() != seqNo) {
            errors.add(decoded.kind() + " numbered " + decoded.headerSeqNum() + ", counted " + seqNo);
        }
        if (decoded.possRetrans() != insideRetransmission) {
            errors.add(decoded.kind() + " " + seqNo + " possRetrans " + decoded.possRetrans()
                    + (insideRetransmission ? " inside" : " outside") + " a retransmission");
        }
    }

    private void disconnectQuietly(final SocketChannel ch) {
        try {
            ch.close();
        } catch (final IOException e) {
            LOG.debug("{}: close failed", name, e);
        }
    }

    private static void pause() {
        sleep(KEEPALIVE_POLL_MILLIS);
    }

    private static void sleep(final long millis) {
        try {
            Thread.sleep(millis);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public String toString() {
        return "FixpTestClient[" + name + "@" + host + ":" + port + "]";
    }
}
