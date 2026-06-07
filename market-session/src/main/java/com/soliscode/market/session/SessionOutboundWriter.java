package com.soliscode.market.session;

import org.agrona.DirectBuffer;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.Session;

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
/// All production sends go through this class, which serializes per
/// session on the `Session` object's monitor — the same monitor the
/// T-0135 fix used, so behaviour is preserved while the invariant moves
/// from convention (remember to synchronize) to construction (no other
/// `trySend` call sites exist; `SessionOutboundWriterGuardTest` fails the
/// build if one appears).
///
/// **Why a lock and not a single writer thread:** Artio assigns FIX
/// sequence numbers inside the `Session` during `trySend(Encoder)`; the
/// pre-framed `trySend(DirectBuffer, …, seqNum, …)` overload requires the
/// caller to manage sequence numbers, so handing pre-encoded bytes to a
/// dedicated writer thread would mean reimplementing session sequencing
/// (and encoders themselves are single-threaded and cannot cross
/// threads). Encode-at-call-site + monitor-serialized send is the
/// Artio-idiomatic equivalent: per-session sends are atomic and FIFO in
/// monitor-acquisition order.
///
/// ## Ordering guarantees (documented per T-0152 acceptance)
///
///   - **Per session**: sends are serialized; messages from one producer
///     thread keep that producer's order. Cross-producer order (e.g. an
///     inline reject from the library poller vs an ER from the outbound
///     poller) is monitor-acquisition order — there is no cross-thread
///     ordering contract between independent message streams, matching
///     FIX semantics (rejects and ERs for *different* requests are
///     unordered relative to each other).
///   - **Backpressure**: the Aeron position (negative on failure) is
///     returned unmodified to the caller — every caller decides its own
///     policy (T-0150 reject/rollback for dispatch paths, WARN for
///     fire-and-forget streams).
public final class SessionOutboundWriter {

    private SessionOutboundWriter() {
        // static utility
    }

    /// Serialized `Session.trySend(Encoder)`.
    ///
    /// @param session the Artio session
    /// @param encoder the populated encoder (owned by the calling thread)
    /// @return the Aeron position; negative on backpressure/failure
    public static long send(final Session session, final Encoder encoder) {
        synchronized (session) {
            return session.trySend(encoder);
        }
    }

    /// Serialized pre-framed send (caller manages the sequence number) —
    /// used by the MD request adapter's hand-framed reject path.
    ///
    /// @param session the Artio session
    /// @param buffer framed FIX message
    /// @param offset frame offset
    /// @param length frame length
    /// @param seqNum the sequence number already encoded in the frame
    /// @param messageType Artio packed message type
    /// @return the Aeron position; negative on backpressure/failure
    public static long send(final Session session, final DirectBuffer buffer,
            final int offset, final int length, final int seqNum, final long messageType) {
        synchronized (session) {
            return session.trySend(buffer, offset, length, seqNum, messageType);
        }
    }
}
