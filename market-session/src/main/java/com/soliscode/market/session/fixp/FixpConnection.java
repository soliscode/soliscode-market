/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ByteChannel;
import java.nio.channels.SelectionKey;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.fixp.FixpSessionState.Status;
import com.soliscode.market.session.fixp.sbe.session.generated.EstablishDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.EstablishmentRejectCode;
import com.soliscode.market.session.fixp.sbe.session.generated.FinishedReceivingDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.FinishedSendingDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.MessageHeaderDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.NegotiateDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.NegotiationRejectCode;
import com.soliscode.market.session.fixp.sbe.session.generated.RetransmitRejectCode;
import com.soliscode.market.session.fixp.sbe.session.generated.RetransmitRequestDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.SequenceDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.TerminateDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.TerminationCode;
import com.soliscode.market.session.fixp.sbe.session.generated.UnsequencedHeartbeatDecoder;

/// One transport attachment of a FIXP client (Feature 042 design §3): the session state machine,
/// the frames read and the bytes written, polled on the acceptor's thread.
///
/// **States (design §3.1).** [Phase#CONNECTED] until a Negotiate or Establish; [Phase#NEGOTIATED]
/// after a NegotiationResponse, until an Establish; [Phase#ESTABLISHED]; [Phase#CLOSING] once a
/// Terminate or a refusal is written, until it is flushed or [#CLOSE_LINGER_NANOS] passes;
/// [Phase#CLOSED]. Negotiate and Establish are [FixpEstablishment]'s.
///
/// **Inbound (design §3.3, Idempotent).** Each application message takes the session's
/// `nextExpected` and advances it; one at or below `highestAccepted` (queued ones included,
/// [FixpSession#highestAccepted]) is dropped, the others go to the [FixpApplicationHandler] and
/// raise `highestAccepted` once it returns, unless the throttle queued them. A Sequence, an Establish or a
/// FinishedSending numbered above the next unaccepted number is a gap, answered with NotApplied,
/// which takes the next outbound number.
///
/// **Outbound (design §3.4, Recoverable).** The store is the only source of application bytes. The
/// live cursor starts at the store's next number at the Establish and writes every number once, in
/// order, as far as the socket takes. A RetransmitRequest pauses it: Retransmission, the messages
/// (the venue's application messages marked `possRetrans`), then a Sequence with the live cursor's
/// number. Session messages go between whole application messages. On a client's FinishedSending
/// the cursor writes what is stored, then FinishedReceiving and the venue's FinishedSending. A
/// backlog (stored, not written) over the slow-consumer bytes for the slow-consumer time ends the
/// connection.
///
/// **Timers (design §3.5).** A connection without a Negotiate or Establish in the negotiate timeout,
/// or negotiated without an Establish in the establish timeout, is closed; an established one sends
/// a Sequence after one keepalive interval with nothing sent and is ended after two with nothing
/// heard.
///
/// Thread safety: none; the acceptor's thread makes every call. Reading, writing and the state
/// machine allocate nothing per message once established.
final class FixpConnection {

    /// How long a closing connection waits for its last bytes to be written.
    static final long CLOSE_LINGER_NANOS = 1_000_000_000L;

    static final String NOT_NEGOTIATED = "Not negotiated";
    static final String NOT_ESTABLISHED = "Not established";
    static final String KEEPALIVE_LAPSED = "Keepalive lapsed";
    static final String SLOW_CONSUMER = "Slow consumer";
    static final String STORE_WRITE_FAILED = "Store write failed";
    static final String UNKNOWN_SCHEMA = "Decoding error: unknown schema id";
    static final String UNKNOWN_TEMPLATE = "Decoding error: unexpected template";
    static final String BAD_BLOCK_LENGTH = "Decoding error: bad block length";
    static final String TRUNCATED = "Decoding error: truncated message";
    static final String BAD_SEQ_NO = "Decoding error: bad sequence number";
    static final String NOT_RETAINED = "Not retained";
    static final String UNKNOWN_SESSION = "Unknown session id";
    static final String FINISHED = "Finished";

    private static final Logger LOG = LoggerFactory.getLogger(FixpConnection.class);
    private static final long NONE = -1L;
    private static final long NANOS_PER_MILLI = 1_000_000L;
    /// The most numbers one NotApplied can name: its `Count` is a `uint32`.
    private static final long MAX_NOT_APPLIED = 0xFFFF_FFFFL;
    private static final int RESERVE = 2 * FixpSessionMessages.MAX_LENGTH;
    private static final long ORDINAL_NULL = SequenceDecoder.nextSeqNoNullValue();
    private static final int NOT_APPLIED_LENGTH = Sofh.MIN_FRAME_LENGTH
            + com.soliscode.market.session.fixp.sbe.session.generated.NotAppliedDecoder.BLOCK_LENGTH;

    private final ByteChannel channel;
    private final FixpContext context;
    private final FixpSettings settings;
    private final ByteBuffer receive;
    private final UnsafeBuffer receiveView;
    private final ByteBuffer send;
    private final UnsafeBuffer sendView;
    private final FixpSessionMessages messages = new FixpSessionMessages();
    private final MessageHeaderDecoder header = new MessageHeaderDecoder();
    private final SequenceDecoder sequence = new SequenceDecoder();
    private final RetransmitRequestDecoder retransmitRequest = new RetransmitRequestDecoder();
    private final FinishedSendingDecoder finishedSending = new FinishedSendingDecoder();
    private final TerminateDecoder terminate = new TerminateDecoder();
    private final UnsafeBuffer notApplied = new UnsafeBuffer(new byte[FixpSessionMessages.MAX_LENGTH]);
    private int receiveStart;
    private int receiveEnd;
    private int sendStart;
    private int sendEnd;
    private Phase phase = Phase.CONNECTED;
    /// Whether the selector found the channel readable since the last poll.
    private boolean readable;
    /// Whether every poll reads: once established, or for a channel with no selector (T-0433).
    private boolean direct;
    /// The channel's key on the acceptor's selector until the connection is established.
    private @Nullable SelectionKey key;
    private @Nullable FixpSession session;
    private long sessionIdHigh;
    private long sessionIdLow;
    private boolean wasEstablished;
    private long nowNanos;
    private long phaseSinceNanos;
    private long lastReceivedNanos;
    private long lastSentNanos;
    private long keepaliveNanos;
    private long liveCursor;
    private final long[] frameEnds;
    private final long[] frameSeqNos;
    private final int frameMask;
    private int frameHead;
    private int frameTail;
    private long writtenBytes;
    private long ackedNextSeqNo;
    private long liveSent;
    private long baselineBytes;
    private long liveBytes;
    private long backlogBytes;
    private long slowSinceNanos = NONE;
    private long heldSinceNanos = NONE;
    private long retransmissionEndBytes;
    private @Nullable TerminationCode pendingTerminateCode;
    private String pendingTerminateReason = "";
    private boolean retransmitting;
    private long retransmitCursor;
    private long retransmitEnd;
    private boolean receivedFinished;
    private long finishTarget = NONE;
    private long finishedSendingEndBytes;
    private boolean sentFinished;
    private long closeDeadlineNanos;
    private RetransmitRejectCode refusalCode = RetransmitRejectCode.OutOfRange;

    /// Creates a connection.
    ///
    /// @param channelArg the transport, non-blocking
    /// @param contextArg what the acceptor's connections share
    /// @param nowNanosArg the monotonic time it connected
    /// @param directArg whether every poll reads from the start (a channel with no selector, in tests)
    FixpConnection(final ByteChannel channelArg, final FixpContext contextArg, final long nowNanosArg,
            final boolean directArg) {
        this.direct = directArg;
        this.channel = channelArg;
        this.context = contextArg;
        this.settings = contextArg.settings();
        this.receive = ByteBuffer.allocateDirect(2 * settings.maxFrameBytes());
        this.receiveView = new UnsafeBuffer(receive);
        this.send = ByteBuffer.allocateDirect(Math.max(2 * settings.maxFrameBytes(), FixpSettings.MAX_FRAME_BYTES)
                + RESERVE);
        this.sendView = new UnsafeBuffer(send);
        int frames = Integer.highestOneBit(send.capacity() / NOT_APPLIED_LENGTH) << 1;
        this.frameEnds = new long[frames];
        this.frameSeqNos = new long[frames];
        this.frameMask = frames - 1;
        this.nowNanos = nowNanosArg;
        this.phaseSinceNanos = nowNanosArg;
    }

    // --- the duty cycle ---

    /// Reads, handles, writes and checks the timers, as far as each goes without blocking.
    ///
    /// @param now the monotonic time
    /// @return the work done, 0 when there was none
    int poll(final long now) {
        if (phase == Phase.CLOSED) {
            return 0;
        }
        nowNanos = now;
        boolean canRead = readable || direct;
        readable = false;
        int work = 0;
        if (isOpen()) {
            work += readFrames(canRead);
        }
        if (phase == Phase.ESTABLISHED) {
            leaveSelector();
            work += fill();
            checkEstablished();
        }
        work += flush();
        checkTimers();
        return work;
    }

    /// Records the channel's key on the acceptor's selector, which reports it readable until the
    /// connection is established.
    ///
    /// @param keyArg the key
    void selectedBy(final SelectionKey keyArg) {
        this.key = keyArg;
    }

    /// Records that the selector found the channel readable.
    void markReadable() {
        readable = true;
    }

    /// Once established, the channel leaves the selector and is read on every poll: the JDK's selectors
    /// box each ready key's file descriptor, an allocation per message (PERF-1), while the established
    /// connections are bounded by the configured sessions (the user's decision of 2026-11-18, T-0433).
    private void leaveSelector() {
        if (direct) {
            return;
        }
        direct = true;
        SelectionKey k = key;
        key = null;
        if (k != null) {
            k.cancel();
        }
    }

    Phase phase() {
        return phase;
    }

    boolean isClosed() {
        return phase == Phase.CLOSED;
    }

    @Nullable FixpSession session() {
        return session;
    }

    long liveCursor() {
        return liveCursor;
    }

    boolean retransmitting() {
        return retransmitting;
    }

    private boolean isOpen() {
        return phase == Phase.CONNECTED || phase == Phase.NEGOTIATED || phase == Phase.ESTABLISHED;
    }

    private String label() {
        FixpSession current = session;
        return current == null ? "(unidentified)" : current.compId();
    }

    // --- reading ---

    private int readFrames(final boolean canRead) {
        int frames = 0;
        boolean read = false;
        boolean held = false;
        while (frames < settings.readsPerPoll() && isOpen()) {
            if (!room(RESERVE)) {
                held = true;
                break;
            }
            int length = Sofh.frameLength(receiveView, receiveStart, receiveEnd - receiveStart,
                    settings.maxFrameBytes());
            if (length == Sofh.INVALID) {
                LOG.warn("FIXP {}: invalid frame header; closing the connection", label());
                close();
                break;
            }
            if (length == Sofh.INCOMPLETE) {
                if (read || !canRead || !receive()) {
                    break;
                }
                read = true;
                continue;
            }
            lastReceivedNanos = nowNanos;
            onFrame(receiveStart, length);
            receiveStart += length;
            frames++;
        }
        if (!held) {
            heldSinceNanos = NONE;
        } else if (heldSinceNanos == NONE) {
            heldSinceNanos = nowNanos;
        }
        return frames;
    }

    private boolean receive() {
        if (receiveStart > 0) {
            receiveView.putBytes(0, receiveView, receiveStart, receiveEnd - receiveStart);
            receiveEnd -= receiveStart;
            receiveStart = 0;
        }
        receive.limit(receive.capacity()).position(receiveEnd);
        int read;
        try {
            read = channel.read(receive);
        } catch (final IOException e) {
            LOG.info("FIXP {}: connection lost: {}", label(), e.toString());
            close();
            return false;
        }
        if (read < 0) {
            LOG.info("FIXP {}: connection closed by the client", label());
            close();
            return false;
        }
        receiveEnd += read;
        return read > 0;
    }

    private void onFrame(final int offset, final int length) {
        header.wrap(receiveView, offset + Sofh.HEADER_LENGTH);
        int schemaId = header.schemaId();
        int templateId = header.templateId();
        if (schemaId == MessageHeaderDecoder.SCHEMA_ID) {
            onSessionMessage(templateId, header.blockLength(), header.version(), offset + Sofh.MIN_FRAME_LENGTH,
                    offset + length);
        } else if (schemaId == FixpOutboundHeader.APPLICATION_SCHEMA_ID) {
            if (offset + Sofh.MIN_FRAME_LENGTH + header.blockLength() > offset + length) {
                decodingError(TRUNCATED);
                return;
            }
            onApplicationMessage(templateId, offset, length);
        } else {
            decodingError(UNKNOWN_SCHEMA);
        }
    }

    private void onSessionMessage(final int templateId, final int blockLength, final int version, final int body,
            final int end) {
        int minBlockLength = minBlockLength(templateId);
        if (minBlockLength < 0) {
            decodingError(UNKNOWN_TEMPLATE);
            return;
        }
        if (!decodable(minBlockLength, blockLength, body, end)) {
            return;
        }
        FixpEstablishment establishment = context.establishment();
        switch (templateId) {
            case NegotiateDecoder.TEMPLATE_ID -> establishment.negotiate(this, receiveView, body, blockLength,
                    version, end);
            case EstablishDecoder.TEMPLATE_ID -> establishment.establish(this, receiveView, body, blockLength,
                    version, end);
            case SequenceDecoder.TEMPLATE_ID ->
                    onSequence(sequence.wrap(receiveView, body, blockLength, version).nextSeqNo());
            case RetransmitRequestDecoder.TEMPLATE_ID -> onRetransmitRequest(body, blockLength, version);
            case FinishedSendingDecoder.TEMPLATE_ID -> onFinishedSending(
                    body + FinishedSendingDecoder.sessionIdEncodingOffset(),
                    finishedSending.wrap(receiveView, body, blockLength, version).lastSeqNo());
            case FinishedReceivingDecoder.TEMPLATE_ID ->
                    onFinishedReceiving(body + FinishedReceivingDecoder.sessionIdEncodingOffset());
            case TerminateDecoder.TEMPLATE_ID -> onTerminate(body, blockLength, version, end);
            default -> {
                // UnsequencedHeartbeat: once established, heard, and the receipt time is all it carries.
                if (phase != Phase.ESTABLISHED) {
                    notReady();
                }
            }
        }
    }

    /// Returns the block length a client's session message has at least, or -1 for a template the
    /// venue does not take from a client.
    private static int minBlockLength(final int templateId) {
        return switch (templateId) {
            case NegotiateDecoder.TEMPLATE_ID -> NegotiateDecoder.BLOCK_LENGTH;
            case EstablishDecoder.TEMPLATE_ID -> EstablishDecoder.BLOCK_LENGTH;
            case SequenceDecoder.TEMPLATE_ID -> SequenceDecoder.BLOCK_LENGTH;
            case RetransmitRequestDecoder.TEMPLATE_ID -> RetransmitRequestDecoder.BLOCK_LENGTH;
            case FinishedSendingDecoder.TEMPLATE_ID -> FinishedSendingDecoder.BLOCK_LENGTH;
            case FinishedReceivingDecoder.TEMPLATE_ID -> FinishedReceivingDecoder.BLOCK_LENGTH;
            case TerminateDecoder.TEMPLATE_ID -> TerminateDecoder.BLOCK_LENGTH;
            case UnsequencedHeartbeatDecoder.TEMPLATE_ID -> UnsequencedHeartbeatDecoder.BLOCK_LENGTH;
            default -> -1;
        };
    }

    private boolean decodable(final int minBlockLength, final int blockLength, final int body, final int end) {
        if (blockLength < minBlockLength) {
            decodingError(BAD_BLOCK_LENGTH);
            return false;
        }
        if (body + blockLength > end) {
            decodingError(TRUNCATED);
            return false;
        }
        return true;
    }

    private void onApplicationMessage(final int templateId, final int offset, final int length) {
        FixpSession current = session;
        if (phase != Phase.ESTABLISHED || current == null || receivedFinished) {
            notReady();
            return;
        }
        FixpSessionState state = current.state();
        long seqNo = state.nextExpected();
        state.nextExpected(seqNo + 1);
        if (seqNo <= current.highestAccepted()) {
            return;
        }
        context.handler().onMessage(current, seqNo, templateId, receiveView, offset, length);
        current.accepted(seqNo);
    }

    private void onSequence(final long nextSeqNo) {
        if (phase != Phase.ESTABLISHED) {
            notReady();
            return;
        }
        if (nextSeqNo < 1 || nextSeqNo == ORDINAL_NULL) {
            decodingError(BAD_SEQ_NO);
            return;
        }
        moveTo(nextSeqNo);
    }

    /// The client's next number is `nextSeqNo` (a Sequence, an Establish, a FinishedSending): above
    /// the next unaccepted number it is a gap, answered with NotApplied (SEQ-2); at or below it the
    /// client rewinds, and what it resends up to `highestAccepted` is dropped (SEQ-3). NotApplied is
    /// an application message of the session schema that consumes a number (the published schema;
    /// the user's decision of 2026-11-18), so it is stored and written in order with the reports.
    private void moveTo(final long nextSeqNo) {
        FixpSession current = establishedSession();
        FixpSessionState state = current.state();
        long from = Math.max(state.nextExpected(), current.highestAccepted() + 1);
        if (nextSeqNo - from > MAX_NOT_APPLIED) {
            decodingError(BAD_SEQ_NO);
            return;
        }
        if (nextSeqNo > from) {
            int length = messages.notApplied(notApplied, 0, from, nextSeqNo - from);
            current.appendSessionMessage(notApplied, 0, length);
        }
        state.nextExpected(nextSeqNo);
    }

    private void onRetransmitRequest(final int body, final int blockLength, final int version) {
        if (phase != Phase.ESTABLISHED) {
            notReady();
            return;
        }
        RetransmitRequestDecoder request = retransmitRequest.wrap(receiveView, body, blockLength, version);
        int idAt = body + RetransmitRequestDecoder.sessionIdEncodingOffset();
        long high = FixpSessionMessages.sessionIdHigh(receiveView, idAt);
        long low = FixpSessionMessages.sessionIdLow(receiveView, idAt);
        long from = request.fromSeqNo();
        long count = request.count();
        String refusal = retransmitRefusal(high, low, from, count);
        if (refusal != null) {
            LOG.info("FIXP {}: RetransmitRequest from {} count {} refused: {}", label(), from, count, refusal);
            sendEnd += messages.retransmitReject(sendView, sendEnd, high, low, request.timestamp(), refusalCode,
                    refusal);
            sent();
            return;
        }
        sendEnd += messages.retransmission(sendView, sendEnd, high, low, request.timestamp(), from, count);
        sent();
        retransmitting = true;
        retransmitCursor = from;
        retransmitEnd = from + count;
    }

    /// Returns why a RetransmitRequest is refused (RTX-3), or `null`; the code goes to [#refusalCode].
    private @Nullable String retransmitRefusal(final long high, final long low, final long from, final long count) {
        if (high != sessionIdHigh || low != sessionIdLow) {
            refusalCode = RetransmitRejectCode.InvalidSession;
            return "Unknown session id";
        }
        refusalCode = RetransmitRejectCode.RequestLimitExceeded;
        if (retransmitting || writtenBytes < retransmissionEndBytes) {
            return "Request in progress";
        }
        if (count > settings.retransmitMaxCount()) {
            return "Count over the limit";
        }
        refusalCode = RetransmitRejectCode.OutOfRange;
        if (count < 1 || from < 1 || from > lastSent() - count + 1) {
            return "Beyond the last number sent";
        }
        FixpSession current = establishedSession();
        current.lock().lock();
        try {
            return from < requireStore(current).firstRetained() ? NOT_RETAINED : null;
        } finally {
            current.lock().unlock();
        }
    }

    /// The last number the client can know of: the one before EstablishmentAck's, or the highest
    /// live message whose last byte has gone to the socket (RTX-3).
    private long lastSent() {
        return Math.max(ackedNextSeqNo - 1, liveSent);
    }

    /// Returns whether the session id at `idAt` is the connection's; ends the connection if not.
    private boolean ownSession(final int idAt) {
        if (FixpSessionMessages.sessionIdHigh(receiveView, idAt) == sessionIdHigh
                && FixpSessionMessages.sessionIdLow(receiveView, idAt) == sessionIdLow) {
            return true;
        }
        end(TerminationCode.UnspecifiedError, UNKNOWN_SESSION);
        return false;
    }

    private void onFinishedSending(final int idAt, final long lastSeqNo) {
        if (phase != Phase.ESTABLISHED) {
            notReady();
            return;
        }
        if (!ownSession(idAt) || receivedFinished) {
            return;
        }
        if (lastSeqNo != ORDINAL_NULL && lastSeqNo >= 0) {
            moveTo(lastSeqNo + 1);
        }
        receivedFinished = true;
        LOG.info("FIXP {}: client finished sending; writing what is stored", label());
    }

    private void onFinishedReceiving(final int idAt) {
        if (phase != Phase.ESTABLISHED) {
            notReady();
            return;
        }
        if (!ownSession(idAt) || !sentFinished || writtenBytes < finishedSendingEndBytes) {
            return;
        }
        establishedSession().state().status(Status.FINALIZED);
        LOG.info("FIXP {}: finished; the FIXP session is finalized", label());
        end(TerminationCode.Finished, FINISHED);
    }

    private void onTerminate(final int body, final int blockLength, final int version, final int end) {
        TerminateDecoder request = terminate.wrap(receiveView, body, blockLength, version);
        int reasonAt = request.limit() + TerminateDecoder.reasonHeaderLength();
        if (reasonAt > end || reasonAt + request.reasonLength() > end) {
            decodingError(TRUNCATED);
            return;
        }
        LOG.info("FIXP {}: client terminated (code {})", label(), request.codeRaw());
        end(TerminationCode.Finished, FINISHED);
    }

    private void notReady() {
        end(TerminationCode.UnspecifiedError, phase == Phase.CONNECTED ? NOT_NEGOTIATED : NOT_ESTABLISHED);
    }

    /// Ends the connection with Terminate (UnspecifiedError) and the case's text.
    ///
    /// @param reason the text, one of this class's constants
    void decodingError(final String reason) {
        end(TerminationCode.UnspecifiedError, reason);
    }

    // --- establishment, called by FixpEstablishment ---

    void negotiationRejected(final long high, final long low, final long requestTimestamp,
            final NegotiationRejectCode code, final String reason, final boolean closing) {
        sendEnd += messages.negotiationReject(sendView, sendEnd, high, low, requestTimestamp, code, reason);
        sent();
        if (closing) {
            beginClosing();
        }
    }

    void negotiated(final FixpSession sessionArg, final long high, final long low, final long requestTimestamp) {
        attach(sessionArg, high, low);
        sendEnd += messages.negotiationResponse(sendView, sendEnd, high, low, requestTimestamp);
        sent();
        phase = Phase.NEGOTIATED;
        phaseSinceNanos = nowNanos;
    }

    void establishmentRejected(final long high, final long low, final long requestTimestamp,
            final EstablishmentRejectCode code, final String reason, final boolean closing) {
        sendEnd += messages.establishmentReject(sendView, sendEnd, high, low, requestTimestamp, code, reason);
        sent();
        if (closing) {
            beginClosing();
        }
    }

    /// Establishes the connection (design §3.2): `nextExpected` from `highestAccepted`, the live cursor
    /// at the store's next number, EstablishmentAck, then NotApplied for a gap before the client's
    /// next number.
    void established(final FixpSession sessionArg, final long high, final long low, final long requestTimestamp,
            final long keepaliveMillis, final long clientNextSeqNo) {
        FixpSessionState state = sessionArg.state();
        if (clientNextSeqNo != ORDINAL_NULL
                && clientNextSeqNo - (sessionArg.highestAccepted() + 1) > MAX_NOT_APPLIED) {
            decodingError(BAD_SEQ_NO);
            return;
        }
        attach(sessionArg, high, low);
        state.keepaliveMillis(keepaliveMillis);
        state.nextExpected(sessionArg.highestAccepted() + 1);
        keepaliveNanos = keepaliveMillis * NANOS_PER_MILLI;
        sessionArg.lock().lock();
        try {
            liveCursor = requireStore(sessionArg).nextSeqNo();
            ackedNextSeqNo = liveCursor;
            baselineBytes = sessionArg.appendedBytes();
        } finally {
            sessionArg.lock().unlock();
        }
        phase = Phase.ESTABLISHED;
        wasEstablished = true;
        phaseSinceNanos = nowNanos;
        lastReceivedNanos = nowNanos;
        sendEnd += messages.establishmentAck(sendView, sendEnd, high, low, requestTimestamp, keepaliveMillis,
                liveCursor);
        sent();
        if (clientNextSeqNo >= 1 && clientNextSeqNo != ORDINAL_NULL) {
            moveTo(clientNextSeqNo);
        }
        LOG.info("FIXP {}: established, keepalive {} ms, next outbound {}", label(), keepaliveMillis, liveCursor);
        try {
            context.listener().onEstablished(sessionArg);
        } catch (final RuntimeException e) {
            LOG.error("FIXP {}: the established listener failed", label(), e);
        }
    }

    private void attach(final FixpSession sessionArg, final long high, final long low) {
        this.session = sessionArg;
        this.sessionIdHigh = high;
        this.sessionIdLow = low;
        sessionArg.attach(this);
    }

    private FixpSession establishedSession() {
        FixpSession current = session;
        if (current == null) {
            throw new IllegalStateException("FIXP: no session on an established connection");
        }
        return current;
    }

    private static FixpMessageStore requireStore(final FixpSession current) {
        FixpMessageStore store = current.store();
        if (store == null) {
            throw new IllegalStateException("FIXP " + current.compId() + ": no store on a negotiated session");
        }
        return store;
    }

    // --- writing ---

    /// Copies from the store to the send buffer: the retransmission in progress, else the live cursor
    /// up to the store's end (or the finish's), then the venue's FinishedSending once there.
    private int fill() {
        FixpSession current = establishedSession();
        current.lock().lock();
        try {
            FixpMessageStore store = requireStore(current);
            int copied = retransmitting ? copyRetransmission(store) : 0;
            if (!retransmitting && phase == Phase.ESTABLISHED) {
                copied += copyLive(store);
            }
            backlogBytes = current.appendedBytes() - baselineBytes - liveBytes;
            return copied;
        } finally {
            current.lock().unlock();
        }
    }

    private int copyRetransmission(final FixpMessageStore store) {
        int copied = 0;
        while (retransmitCursor < retransmitEnd) {
            int length = store.length(retransmitCursor);
            if (length == FixpMessageStore.NOT_RETAINED) {
                LOG.warn("FIXP {}: {} evicted during its retransmission", label(), retransmitCursor);
                end(TerminationCode.ReRequestOutOfBounds, NOT_RETAINED);
                return copied;
            }
            if (!room(length)) {
                return copied;
            }
            store.read(retransmitCursor, sendView, sendEnd);
            if (FixpOutboundHeader.isApplication(sendView, sendEnd)) {
                sendView.putByte(sendEnd + FixpOutboundHeader.POSS_RETRANS_OFFSET, (byte) 1);
            }
            sendEnd += length;
            track(-retransmitCursor);
            retransmitCursor++;
            copied++;
        }
        if (room(FixpSessionMessages.MAX_LENGTH)) {
            sendEnd += messages.sequence(sendView, sendEnd, liveCursor);
            retransmitting = false;
            retransmissionEndBytes = writtenBytes + sendEnd - sendStart;
            copied++;
        }
        if (copied > 0) {
            sent();
        }
        return copied;
    }

    private int copyLive(final FixpMessageStore store) {
        long until = sentFinished ? finishTarget : store.nextSeqNo();
        int copied = 0;
        while (liveCursor < until) {
            int length = store.length(liveCursor);
            if (length == FixpMessageStore.NOT_RETAINED) {
                LOG.warn("FIXP {}: {} evicted before it was written", label(), liveCursor);
                end(TerminationCode.UnspecifiedError, SLOW_CONSUMER);
                return copied;
            }
            if (!room(length)) {
                break;
            }
            store.read(liveCursor, sendView, sendEnd);
            sendEnd += length;
            liveBytes += length;
            track(liveCursor);
            liveCursor++;
            copied++;
        }
        if (receivedFinished && !sentFinished && liveCursor == store.nextSeqNo() && !throttleHolds()
                && room(RESERVE)) {
            finishTarget = liveCursor;
            sendEnd += messages.finishedReceiving(sendView, sendEnd, sessionIdHigh, sessionIdLow);
            sendEnd += messages.finishedSending(sendView, sendEnd, sessionIdHigh, sessionIdLow, finishTarget - 1);
            finishedSendingEndBytes = writtenBytes + sendEnd - sendStart;
            sentFinished = true;
            copied++;
            LOG.info("FIXP {}: finished sending at {}", label(), finishTarget - 1);
        }
        if (copied > 0) {
            sent();
        }
        return copied;
    }

    /// Whether the throttle still holds the session's messages queued: the finish waits for them to
    /// be applied or rejected (FXS-9), at most the queue's wait before they expire.
    private boolean throttleHolds() {
        FixpSession current = session;
        return current != null && current.hasQueued();
    }

    private int flush() {
        if (sendEnd == sendStart || phase == Phase.CLOSED) {
            return 0;
        }
        send.limit(sendEnd).position(sendStart);
        int written;
        try {
            written = channel.write(send);
        } catch (final IOException e) {
            LOG.info("FIXP {}: connection lost: {}", label(), e.toString());
            close();
            return 0;
        }
        sendStart += written;
        writtenBytes += written;
        if (sendStart == sendEnd) {
            sendStart = 0;
            sendEnd = 0;
        }
        markWritten();
        return written > 0 ? 1 : 0;
    }

    /// Records a stored message copied to the send buffer: its number (negated for a retransmitted
    /// one), and where it ends counted in bytes ever written, so that it is marked written once its
    /// last byte is.
    private void track(final long seqNo) {
        frameEnds[frameTail & frameMask] = writtenBytes + sendEnd - sendStart;
        frameSeqNos[frameTail & frameMask] = seqNo;
        frameTail++;
    }

    /// Marks each message whose bytes have all gone written, live or retransmitted, one by one, so
    /// that a gap stays unwritten (design §3.1: a written message is not carried over, an unwritten
    /// one is).
    private void markWritten() {
        FixpSession current = session;
        if (current == null || frameHead == frameTail || frameEnds[frameHead & frameMask] > writtenBytes) {
            return;
        }
        current.lock().lock();
        try {
            FixpMessageStore store = requireStore(current);
            while (frameHead != frameTail && frameEnds[frameHead & frameMask] <= writtenBytes) {
                long seqNo = frameSeqNos[frameHead & frameMask];
                if (seqNo > 0) {
                    liveSent = seqNo;
                }
                store.markMessageWritten(Math.abs(seqNo));
                frameHead++;
            }
        } finally {
            current.lock().unlock();
        }
    }

    /// Makes room for `length` bytes at the send buffer's end, moving what is unwritten to its start.
    private boolean room(final int length) {
        if (send.capacity() - sendEnd >= length) {
            return true;
        }
        if (sendStart > 0) {
            sendView.putBytes(0, sendView, sendStart, sendEnd - sendStart);
            sendEnd -= sendStart;
            sendStart = 0;
        }
        return send.capacity() - sendEnd >= length;
    }

    private void sent() {
        lastSentNanos = nowNanos;
    }

    // --- timers and ending ---

    private void checkEstablished() {
        if (phase != Phase.ESTABLISHED) {
            return;
        }
        if (establishedSession().storeFailed()) {
            end(TerminationCode.UnspecifiedError, STORE_WRITE_FAILED);
        } else if (heldSinceNanos == NONE && nowNanos - lastReceivedNanos >= 2 * keepaliveNanos) {
            LOG.warn("FIXP {}: nothing heard for two keepalive intervals", label());
            end(TerminationCode.UnspecifiedError, KEEPALIVE_LAPSED);
        } else if (heldSinceNanos != NONE
                && nowNanos - heldSinceNanos >= settings.slowConsumerTimeout().toNanos()) {
            LOG.warn("FIXP {}: its frames unread for {} ms, the venue's writes not taken", label(),
                    settings.slowConsumerTimeout().toMillis());
            end(TerminationCode.UnspecifiedError, SLOW_CONSUMER);
        } else if (slowConsumer()) {
            LOG.warn("FIXP {}: slow consumer, {} bytes behind for {} ms", label(),
                    backlogBytes + sendEnd - sendStart, settings.slowConsumerTimeout().toMillis());
            end(TerminationCode.UnspecifiedError, SLOW_CONSUMER);
        } else if (!retransmitting && !sentFinished && nowNanos - lastSentNanos >= keepaliveNanos
                && room(FixpSessionMessages.MAX_LENGTH)) {
            sendEnd += messages.sequence(sendView, sendEnd, liveCursor);
            sent();
        }
    }

    private boolean slowConsumer() {
        long backlog = backlogBytes + sendEnd - sendStart;
        if (sentFinished || backlog <= settings.slowConsumerMaxBytes()) {
            slowSinceNanos = NONE;
            return false;
        }
        if (slowSinceNanos == NONE) {
            slowSinceNanos = nowNanos;
            return false;
        }
        return nowNanos - slowSinceNanos >= settings.slowConsumerTimeout().toNanos();
    }

    private void checkTimers() {
        long since = nowNanos - phaseSinceNanos;
        if (phase == Phase.CONNECTED && since >= settings.negotiateTimeout().toNanos()) {
            LOG.info("FIXP: no Negotiate or Establish in {} ms; closing the connection",
                    settings.negotiateTimeout().toMillis());
            close();
        } else if (phase == Phase.NEGOTIATED && since >= settings.establishTimeout().toNanos()) {
            LOG.info("FIXP {}: no Establish in {} ms; closing the connection", label(),
                    settings.establishTimeout().toMillis());
            close();
        } else if (phase == Phase.CLOSING) {
            writePendingTerminate();
            if ((sendStart == sendEnd && pendingTerminateCode == null) || nowNanos - closeDeadlineNanos >= 0) {
                close();
            }
        }
    }

    /// Ends the connection from outside its own handling (the throttle's disconnect, Rule THR-2):
    /// Terminate (UnspecifiedError) with the reason, then closed once it is flushed.
    ///
    /// @param reason the Terminate's text
    void terminate(final String reason) {
        end(TerminationCode.UnspecifiedError, reason);
    }

    /// Writes Terminate and closes once it is flushed.
    private void end(final TerminationCode code, final String reason) {
        if (!isOpen()) {
            return;
        }
        LOG.info("FIXP {}: terminating ({}): {}", label(), code, reason);
        pendingTerminateCode = code;
        pendingTerminateReason = reason;
        writePendingTerminate();
        beginClosing();
    }

    /// Writes the Terminate once the send buffer has room for it: a buffer full of messages when the
    /// connection is ended keeps it until they drain, within the close linger.
    private void writePendingTerminate() {
        TerminationCode code = pendingTerminateCode;
        if (code != null && room(FixpSessionMessages.MAX_LENGTH)) {
            sendEnd += messages.terminate(sendView, sendEnd, sessionIdHigh, sessionIdLow, code,
                    pendingTerminateReason);
            pendingTerminateCode = null;
            sent();
        }
    }

    private void beginClosing() {
        phase = Phase.CLOSING;
        closeDeadlineNanos = nowNanos + CLOSE_LINGER_NANOS;
    }

    /// Closes the channel at once; an established connection's end is told to the listener.
    void close() {
        if (phase == Phase.CLOSED) {
            return;
        }
        phase = Phase.CLOSED;
        try {
            channel.close();
        } catch (final IOException e) {
            LOG.debug("FIXP {}: closing the channel failed", label(), e);
        }
        FixpSession current = session;
        if (current != null) {
            current.detach(this);
            if (wasEstablished) {
                try {
                    context.listener().onDisconnected(current);
                } catch (final RuntimeException e) {
                    LOG.error("FIXP {}: the disconnected listener failed", label(), e);
                }
            }
        }
    }

    /// A connection's state (design §3.1).
    enum Phase {
        /// Connected, waiting for a Negotiate or an Establish.
        CONNECTED,
        /// Negotiated on this connection, waiting for an Establish.
        NEGOTIATED,
        /// Established.
        ESTABLISHED,
        /// A Terminate or a refusal written; closing once it is flushed.
        CLOSING,
        /// Closed.
        CLOSED
    }
}
