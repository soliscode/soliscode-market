/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntSupplier;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.aeron.Publication;
import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.builder.SessionHeaderEncoder;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.library.SessionConfiguration;
import uk.co.real_logic.artio.protocol.GatewayPublication;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.session.SessionWriter;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/// T-0152 — the single legal gateway for outbound `Session.trySend`.
///
/// ## Why this exists
///
/// Artio's `Session.trySend(Encoder)` mutates a SHARED `FixMessageEncoder`
/// on the session's `GatewayPublication`, and the underlying
/// `ExclusivePublication` is single-thread-only. This venue sends to one
/// session from several threads (the FixLibrary poller's inline rejects
/// and mass-status/mass-cancel replies, the outbound event poller's
/// ACK/fill ERs, the RFQ response poller, the drop-copy consumer, the MD
/// request adapter). Unserialized concurrent sends corrupt the encoder's
/// `limit` mid-write (`IndexOutOfBoundsException` from
/// `FixMessageEncoder.putBody` — T-0135). Before T-0152 only six of the
/// twelve production call sites carried the `synchronized (session)`
/// guard; the rest were latent corruption.
///
/// ## The model
///
/// All production sends go through this class, which serializes them on a
/// fair lock per **outbound publication**. T-0204: Artio's
/// `LibraryPoller` owns ONE `GatewayPublication` — one `FixMessageEncoder` over
/// one single-thread-only `ExclusivePublication` — shared by EVERY session of
/// the library. T-0152 locked per `Session`, which left two races: sends to
/// *different* sessions of one library from different threads, and Artio's own
/// sends (heartbeats, test requests, logon/logout, resends) made inside
/// `library.poll()` on the poller thread. Both corrupt the shared encoder
/// (`IndexOutOfBoundsException` in `FixMessageEncoder.putBody`) and wedge the
/// session. So the lock is the publication, and every library poll loop runs
/// `library.poll()` through [#poll], under the same lock. The poll invokes our
/// inbound handlers, which may send inline replies: the lock is reentrant.
///
/// The publication is private Artio state, reached through `VarHandle`s
/// (`Session.outboundPublication`, `FixLibrary.poller`,
/// `LibraryPoller.outboundPublication`); `SessionOutboundWriterTest` fails the
/// build if an Artio upgrade moves them. No other `trySend` or `library.poll()`
/// call sites exist; `SessionOutboundWriterGuardTest` fails the build if one
/// appears.
///
/// T-0255: the same holds for everything else that writes through the publication:
/// `FixLibrary.initiate`, `Session.logoutAndDisconnect` and `Session.requestDisconnect` go
/// through [#initiate], [#logoutAndDisconnect] and [#requestDisconnect], and work done on a poll
/// thread between polls through [#locked]. `SessionOutboundWriterGuardTest` polices these too.
///
/// **Why a lock and not a single writer thread:** Artio assigns FIX
/// sequence numbers inside the `Session` during `trySend(Encoder)`; the
/// pre-framed `trySend(DirectBuffer, …, seqNum, …)` overload requires the
/// caller to manage sequence numbers, so handing pre-encoded bytes to a
/// dedicated writer thread would mean reimplementing session sequencing
/// (and encoders themselves are single-threaded and cannot cross
/// threads). Encode-at-call-site + lock-serialized send is the
/// Artio-idiomatic equivalent: per-session sends are atomic and FIFO in
/// lock-acquisition (FIFO) order.
///
/// ## Ordering guarantees (documented per T-0152 acceptance)
///
///   - **Per session**: sends are serialized; messages from one producer
///     thread keep that producer's order. Cross-producer order (e.g. an
///     inline reject from the library poller vs an ER from the outbound
///     poller) is lock-acquisition (FIFO) order — there is no cross-thread
///     ordering contract between independent message streams, matching
///     FIX semantics (rejects and ERs for *different* requests are
///     unordered relative to each other).
///   - **Backpressure**: the Aeron position (negative on failure) is
///     returned unmodified to the caller — every caller decides its own
///     policy (T-0150 reject/rollback for dispatch paths, WARN for
///     fire-and-forget streams).
///
/// ## Gated sends (T-0469)
///
/// A library's sessions may be gated ([#gate]): [#send(Session, Encoder)] and [#sendNextInSequence]
/// first wait for the library's [SendGate], outside the send lock, and send on the session it gives
/// back. The order-entry library's gate holds the venue's messages while its engine may hold the
/// sessions ([LibraryTakeoverGate]): what the library sends then, the engine drops. A send from the
/// thread polling the library never waits (the gate opens only through its polls).
public final class SessionOutboundWriter {

    /// T-0469: what a send on a gated library's session waits for before it is made.
    @FunctionalInterface
    public interface SendGate {

        /// Whether a message may be sent on `session` now, without waiting: checked again under the
        /// send lock, just before the message is written, after [#await].
        ///
        /// @param session the session the caller sends on
        /// @return whether it may
        default boolean open(final Session session) {
            return true;
        }

        /// How long a send waits at most: one whose wait has lasted this long is made, whatever
        /// [#open] says.
        ///
        /// @return the bound, in nanoseconds
        default long waitBoundNanos() {
            return Long.MAX_VALUE;
        }

        /// Waits until a message may be sent on `session`.
        ///
        /// @param session the session the caller sends on
        /// @return the session to send on: `session`, or the object the library holds for it now
        ///     (Artio may hand a session back to the library as a new object)
        Session await(Session session);
    }

    /// T-0343: the result of a send refused because the message does not fit the session's
    /// encoding buffer. Negative, like Aeron's refusals, and not retried.
    static final long MESSAGE_TOO_LARGE = -100L;

    /// T-0469: the result of an attempt the gate refused when checked again under the send lock (it
    /// closed after the wait): nothing was sent, and the send waits again.
    private static final long GATED = -101L;
    /// T-0469: an attempt not checked against the gate again under the lock.
    private static final long NO_RECHECK = Long.MIN_VALUE;

    private static final VarHandle SESSION_PUBLICATION;
    private static final VarHandle LIBRARY_POLLER;
    private static final VarHandle POLLER_PUBLICATION;

    /// One FAIR lock per outbound publication. A plain monitor starved senders:
    /// a busy-spinning poller releases and re-acquires it back-to-back, so a
    /// waiting ER sender could lose the race repeatedly (measured: cancel-replace
    /// p99 7.5 ms -> 17-330 ms). The fair lock hands off FIFO, so a sender waits
    /// for at most the poll in progress. Keyed by identity, weakly (T-0378): a closed
    /// library's publication is not kept; lookups of an existing entry do not allocate.
    private static final PublicationLocks LOCKS = new PublicationLocks();

    /// ADR 045: how long a send the library's publication refuses (back-pressure, shared by every
    /// session) is retried before it is given up and the caller told so. The engine being behind
    /// clears in microseconds; this bound is for an engine that has stopped.
    private static final long RETRY_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final Logger LOG = LoggerFactory.getLogger(SessionOutboundWriter.class);
    private static final long RETRY_PARK_NANOS = TimeUnit.MICROSECONDS.toNanos(20);
    /// ADR 045: sends retried because the publication was back-pressured.
    private static final AtomicLong RETRIED = new AtomicLong();

    /// T-0269 (ADR 043): what records the sent messages for the process's spare.
    private static volatile SessionJournal journal = SessionJournal.NONE;
    /// The sending thread's copy of a message sent with an encoder, for the journal.
    private static final ThreadLocal<MutableAsciiBuffer> JOURNAL_SCRATCH =
            ThreadLocal.withInitial(() -> new MutableAsciiBuffer(new byte[64 * 1024]));

    static {
        try {
            MethodHandles.Lookup self = MethodHandles.lookup();
            SESSION_PUBLICATION = MethodHandles.privateLookupIn(Session.class, self)
                    .findVarHandle(Session.class, "outboundPublication", GatewayPublication.class);
            Class<?> pollerClass = Class.forName("uk.co.real_logic.artio.library.LibraryPoller");
            LIBRARY_POLLER = MethodHandles.privateLookupIn(FixLibrary.class, self)
                    .findVarHandle(FixLibrary.class, "poller", pollerClass);
            POLLER_PUBLICATION = MethodHandles.privateLookupIn(pollerClass, self)
                    .findVarHandle(pollerClass, "outboundPublication", GatewayPublication.class);
        } catch (final ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private SessionOutboundWriter() {
        // static utility
    }

    /// T-0269 (ADR 043): sets what records the messages sent on the process's order-entry sessions
    /// for its spare.
    ///
    /// @param journalArg the record; [SessionJournal#NONE] for none
    public static void journal(final SessionJournal journalArg) {
        journal = journalArg;
    }

    /// Returns the object identifying `session`'s outbound
    /// publication — shared by all sessions of its library.
    ///
    /// @param session the Artio session
    /// @return the publication (the key of its send lock)
    public static Object publicationLock(final Session session) {
        Object publication = SESSION_PUBLICATION.get(session);
        return publication != null ? publication : session;
    }

    /// Returns the object identifying `library`'s current
    /// outbound publication — the same object as [#publicationLock(Session)]
    /// for the library's sessions.
    ///
    /// @param library the Artio library
    /// @return the publication (the key of its send lock)
    public static Object publicationLock(final FixLibrary library) {
        Object poller = LIBRARY_POLLER.get(library);
        Object publication = poller != null ? POLLER_PUBLICATION.get(poller) : null;
        return publication != null ? publication : library;
    }

    /// Serialized `FixLibrary.poll`: Artio's own outbound sends inside the poll
    /// (heartbeats, test requests, logon/logout, resends) take the same lock as
    /// every [#send]. The only legal way to poll a library.
    ///
    /// @param library the Artio library
    /// @param fragmentLimit the poll fragment limit
    /// @return the work count from `FixLibrary.poll`
    public static int poll(final FixLibrary library, final int fragmentLimit) {
        PublicationLocks.PublicationLock lock = lockFor(publicationLock(library));
        lock.poller(Thread.currentThread());
        lock.lock();
        try {
            return library.poll(fragmentLimit);
        } finally {
            lock.unlock();
        }
    }

    /// T-0255: serialized `FixLibrary.initiate`. The connect request is written through the
    /// library's one publication, like every send: an `initiate` from a thread other than the
    /// one inside [#poll] corrupted the shared encoder (`IndexOutOfBoundsException` in
    /// `InitiateConnectionEncoder`), or left a request whose reply never came.
    ///
    /// @param library the Artio library
    /// @param configuration the session to initiate
    /// @return Artio's reply
    public static Reply<Session> initiate(final FixLibrary library, final SessionConfiguration configuration) {
        ReentrantLock lock = lockFor(publicationLock(library));
        lock.lock();
        try {
            return library.initiate(configuration);
        } finally {
            lock.unlock();
        }
    }

    /// T-0255: serialized `Session.logoutAndDisconnect` (it sends a Logout).
    ///
    /// @param session the Artio session
    /// @return the Aeron position; negative on backpressure/failure
    public static long logoutAndDisconnect(final Session session) {
        ReentrantLock lock = lockFor(publicationLock(session));
        lock.lock();
        try {
            return session.logoutAndDisconnect();
        } finally {
            lock.unlock();
        }
    }

    /// T-0375: serialized `Session.logoutAndDisconnect` with the Logout's `Text (58)`.
    ///
    /// @param session the Artio session
    /// @param text the Logout's text
    /// @return the Aeron position; negative on backpressure/failure
    public static long logoutAndDisconnect(final Session session, final String text) {
        ReentrantLock lock = lockFor(publicationLock(session));
        lock.lock();
        try {
            return session.logoutAndDisconnect(text.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        } finally {
            lock.unlock();
        }
    }

    /// T-0255: serialized `Session.requestDisconnect` (it writes a disconnect request to the
    /// engine through the same publication).
    ///
    /// @param session the Artio session
    /// @return the Aeron position; negative on backpressure/failure
    public static long requestDisconnect(final Session session) {
        ReentrantLock lock = lockFor(publicationLock(session));
        lock.lock();
        try {
            return session.requestDisconnect();
        } finally {
            lock.unlock();
        }
    }

    /// T-0237: serialized `Session.tryResetSequenceNumbers`. On a logged-on session it sends a
    /// Logon with `ResetSeqNumFlag=Y`; on an offline one it writes the reset to the engine. Both go
    /// through the library's publication.
    ///
    /// @param session the Artio session
    /// @return the Aeron position; negative on backpressure/failure
    public static long resetSequenceNumbers(final Session session) {
        ReentrantLock lock = lockFor(publicationLock(session));
        lock.lock();
        try {
            return session.tryResetSequenceNumbers();
        } finally {
            lock.unlock();
        }
    }

    /// T-0182: runs work under `session`'s send lock, which [#resetSequenceNumbers] and its library's poll
    /// take too: the poll does not change the session's state meanwhile.
    ///
    /// @param session the Artio session
    /// @param work the work; its result is returned
    /// @return the work's result
    public static int locked(final Session session, final IntSupplier work) {
        ReentrantLock lock = lockFor(publicationLock(session));
        lock.lock();
        try {
            return work.getAsInt();
        } finally {
            lock.unlock();
        }
    }

    /// T-0255: runs work that writes to `library`'s sessions (disconnects carried out after a
    /// poll, for instance) under the library's send lock.
    ///
    /// @param library the Artio library
    /// @param work the work; its result is returned
    /// @return the work's result
    public static int locked(final FixLibrary library, final IntSupplier work) {
        ReentrantLock lock = lockFor(publicationLock(library));
        lock.lock();
        try {
            return work.getAsInt();
        } finally {
            lock.unlock();
        }
    }

    /// T-0269: serialized `FixLibrary.followerSession`: the request is written through the
    /// library's publication. The spare of an order-entry session process fills its engine's archive
    /// through the writer it returns, with the messages the active process sent (ADR 043).
    ///
    /// @param library the Artio library
    /// @param header the header that names the session (its SenderCompID and TargetCompID)
    /// @param timeoutMs how long Artio waits for the engine
    /// @return Artio's reply, eventually holding the writer
    public static Reply<SessionWriter> followerSession(final FixLibrary library, final SessionHeaderEncoder header,
            final long timeoutMs) {
        ReentrantLock lock = lockFor(publicationLock(library));
        lock.lock();
        try {
            return library.followerSession(header, timeoutMs);
        } finally {
            lock.unlock();
        }
    }

    /// T-0269: serialized `SessionWriter.send`: a message another engine sent, written to this
    /// engine's archive under its own sequence number, not sent (ADR 043). The writer writes through
    /// the library's publication, as every send does.
    ///
    /// @param library the Artio library the writer belongs to
    /// @param writer the follower session's writer
    /// @param buffer the message, framed
    /// @param offset where it starts
    /// @param length its length
    /// @param seqNum its sequence number
    /// @param messageType Artio packed message type
    /// @return the Aeron position; negative on backpressure/failure
    public static long followerSend(final FixLibrary library, final SessionWriter writer, final DirectBuffer buffer,
            final int offset, final int length, final int seqNum, final long messageType) {
        ReentrantLock lock = lockFor(publicationLock(library));
        lock.lock();
        try {
            return writer.send(buffer, offset, length, seqNum, messageType);
        } finally {
            lock.unlock();
        }
    }

    private static PublicationLocks.PublicationLock lockFor(final Object publication) {
        return LOCKS.lockFor(publication);
    }

    /// T-0469: gates the sends on `library`'s sessions: each waits for `gate` first ([SendGate]).
    ///
    /// @param library the Artio library
    /// @param gate what its sessions' sends wait for; `null` for nothing. Held weakly: the caller
    ///     keeps it for as long as the library's sessions are gated
    public static void gate(final FixLibrary library, final @Nullable SendGate gate) {
        gatePublication(publicationLock(library), gate);
    }

    /// Gates the sends on the sessions of a publication (or the object standing for it).
    static void gatePublication(final Object publication, final @Nullable SendGate gate) {
        lockFor(publication).gate(gate);
    }

    /// Marks the calling thread as the one polling a publication's library, as [#poll] does.
    static void polledBy(final Object publication) {
        lockFor(publication).poller(Thread.currentThread());
    }

    /// T-0469: whether two sessions belong to the same library: they share its publication, and so
    /// its send lock.
    ///
    /// @param one a session
    /// @param other another
    /// @return whether they do
    public static boolean sameLibrary(final Session one, final Session other) {
        return lockFor(publicationLock(one)) == lockFor(publicationLock(other));
    }

    /// T-0469: whether the gate of a library is open now, for a send under its lock that began to
    /// wait at `waitStart`: also when the wait has lasted its bound (the send is made then).
    private static boolean open(final PublicationLocks.PublicationLock lock, final Session session,
            final long waitStart) {
        SendGate gate = lock.gate();
        // An interrupted sender does not wait (nor would its wait: the loop would spin).
        return gate == null || lock.polledBy(Thread.currentThread()) || gate.open(session)
                || System.nanoTime() - waitStart >= gate.waitBoundNanos() || Thread.currentThread().isInterrupted();
    }

    /// T-0469: waits for the gate of `session`'s library, unless the caller polls that library.
    private static Session gated(final Session session) {
        PublicationLocks.PublicationLock lock = lockFor(publicationLock(session));
        SendGate gate = lock.gate();
        if (gate == null || lock.polledBy(Thread.currentThread())) {
            return session;
        }
        return gate.await(session);
    }

    /// Serialized `Session.trySend(Encoder)` (on the library's publication).
    ///
    /// @param session the Artio session
    /// @param encoder the populated encoder (owned by the calling thread)
    /// ADR 045: a send the library's publication refuses for a reason that clears is retried,
    /// for up to 10 s, so that a report is not lost to back-pressure.
    ///
    /// T-0469: on a gated library's session it first waits for the gate ([#gate]).
    ///
    /// T-0343: a message too large for the session's encoding buffer is refused and logged, not
    /// thrown: Artio throws `IndexOutOfBoundsException` from the encode, before the message takes a
    /// sequence number, and thrown on a library's poll thread it would stop every session of the
    /// library.
    ///
    /// @return the Aeron position; negative on failure (back-pressure that lasted the retry bound,
    ///     the session cannot send, or [#MESSAGE_TOO_LARGE])
    public static long send(final Session session, final Encoder encoder) {
        long waitStart = System.nanoTime();
        Session target = gated(session);
        long position = trySend(target, encoder, waitStart);
        long deadline = 0L;
        while (position == GATED || retryable(position)) {
            if (position == GATED) {
                // T-0469: the gate closed between the wait and the lock (a pause there): wait again,
                // and check again, until it opens or the wait's bound has passed.
                target = gated(target);
                position = trySend(target, encoder, waitStart);
                continue;
            }
            if (deadline == 0L) {
                deadline = System.nanoTime() + RETRY_NANOS;
                RETRIED.incrementAndGet();
            } else if (System.nanoTime() - deadline >= 0) {
                break;
            }
            LockSupport.parkNanos(RETRY_PARK_NANOS);
            // T-0469: the library may have stalled meanwhile: each attempt checks the gate again.
            target = gated(target);
            position = trySend(target, encoder, waitStart);
        }
        return position;
    }

    /// T-0456: serialized `Session.trySend(Encoder)`, tried once: for a caller on a library's poll
    /// thread that must not block it (a back-pressured [#send] retries for up to 10 s, the engine's
    /// library reply timeout), and tries again at its next poll.
    ///
    /// @param session the Artio session
    /// @param encoder the populated encoder (owned by the calling thread)
    /// @return the Aeron position; negative on failure
    public static long sendOnce(final Session session, final Encoder encoder) {
        return trySend(session, encoder, NO_RECHECK);
    }

    /// ADR 045: whether a send was refused for a reason that clears (the publication is
    /// back-pressured, or an administrative action is in progress), so it is sent again.
    ///
    /// @param position the send's result
    /// @return whether to send again
    static boolean retryable(final long position) {
        return position == Publication.BACK_PRESSURED || position == Publication.ADMIN_ACTION;
    }

    /// ADR 045: sends retried so far because the library's publication was back-pressured.
    ///
    /// @return the count
    public static long retried() {
        return RETRIED.get();
    }

    private static long trySend(final Session session, final Encoder encoder, final long waitStart) {
        PublicationLocks.PublicationLock lock = lockFor(publicationLock(session));
        lock.lock();
        try {
            if (waitStart != NO_RECHECK && !open(lock, session, waitStart)) {
                return GATED;
            }
            long position;
            try {
                position = session.trySend(encoder);
            } catch (final IndexOutOfBoundsException e) {
                LOG.error("Message not sent, too large for the session buffer: session={} message={}",
                        session.id(), encoder.getClass().getSimpleName(), e);
                return MESSAGE_TOO_LARGE;
            }
            SessionJournal j = journal;
            if (position > 0 && j.covers(session)) {
                // The encoder holds the header the session gave it: encoded again, it is the message sent.
                MutableAsciiBuffer copy = JOURNAL_SCRATCH.get();
                long result = encoder.encode(copy, 0);
                j.onSent(session, copy, Encoder.offset(result), Encoder.length(result), session.lastSentMsgSeqNum(),
                        encoder.messageType());
            }
            return position;
        } finally {
            lock.unlock();
        }
    }

    /// A message that is framed once its sequence number is known (see [#sendNextInSequence]).
    public interface SequencedFrame {

        /// Frames the message with the given sequence number.
        ///
        /// @param seqNum the sequence number to encode in the frame
        void frame(int seqNum);

        /// Returns the buffer holding the framed message.
        ///
        /// @return the buffer holding the framed message (valid after [#frame])
        DirectBuffer buffer();

        /// Returns the frame's offset in [#buffer()].
        ///
        /// @return the frame's offset in [#buffer()]
        int offset();

        /// Returns the frame's length in bytes.
        ///
        /// @return the frame's length in bytes
        int length();
    }

    /// Serialized send of a message framed outside Artio's generated encoders (F-040: a dialect
    /// plugin's body in the platform's frame). Reading the next sequence number, framing and
    /// sending happen under the publication's send lock, so no other send on the session can
    /// take the same number in between.
    ///
    /// @param session the Artio session
    /// @param frame the message, framed by this call with the next sequence number
    /// @param messageType Artio packed message type
    /// ADR 045: retried as [#send(Session, Encoder)] is; each attempt frames the message again, with
    /// the session's next number. T-0469: it waits for a gated library's gate first, as that does.
    ///
    /// @return the Aeron position; negative on failure (the number is then unused)
    public static long sendNextInSequence(final Session session, final SequencedFrame frame,
            final long messageType) {
        long waitStart = System.nanoTime();
        Session target = gated(session);
        long position = trySendNextInSequence(target, frame, messageType, waitStart);
        long deadline = 0L;
        while (position == GATED || retryable(position)) {
            if (position == GATED) {
                target = gated(target);
                position = trySendNextInSequence(target, frame, messageType, waitStart);
                continue;
            }
            if (deadline == 0L) {
                deadline = System.nanoTime() + RETRY_NANOS;
                RETRIED.incrementAndGet();
            } else if (System.nanoTime() - deadline >= 0) {
                break;
            }
            LockSupport.parkNanos(RETRY_PARK_NANOS);
            target = gated(target);
            position = trySendNextInSequence(target, frame, messageType, waitStart);
        }
        return position;
    }

    private static long trySendNextInSequence(final Session session, final SequencedFrame frame,
            final long messageType, final long waitStart) {
        PublicationLocks.PublicationLock lock = lockFor(publicationLock(session));
        lock.lock();
        try {
            if (waitStart != NO_RECHECK && !open(lock, session, waitStart)) {
                return GATED;
            }
            final int seqNum = session.lastSentMsgSeqNum() + 1;
            frame.frame(seqNum);
            long position = session.trySend(frame.buffer(), frame.offset(), frame.length(), seqNum, messageType);
            SessionJournal j = journal;
            if (position > 0 && j.covers(session)) {
                j.onSent(session, frame.buffer(), frame.offset(), frame.length(), seqNum, messageType);
            }
            return position;
        } finally {
            lock.unlock();
        }
    }
}
