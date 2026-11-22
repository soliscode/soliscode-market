/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.session.SessionRegistry.SessionInfo;

/// What an order-entry session of another protocol than FIX shares with the FIX acceptor's
/// sessions (Feature 042 design §6, Rule SET-2): its venue-internal session id, from the acceptor's
/// allocator, so that the session id an order id carries names one session whatever its protocol;
/// its participant id; its rate-limit state and the message-rate throttle (Rules THR-1, THR-2); and
/// cancel on disconnect (Rule SET-3). [ArtioMarketAcceptor#orderEntrySessions] gives the acceptor's.
///
/// A session is registered when its connection is established and told [#disconnected] when it
/// ends, as a FIX session is at its logon and its disconnect.
///
/// Thread safety: every call on the order-entry library poller's thread, which runs the throttle.
public interface OrderEntrySessions {

    /// Registers a session whose connection is established: a session id allocated and bound in the
    /// session registry, its participant id, its rate-limit state registered with the throttle. If
    /// any step fails, what the earlier ones did is undone before the exception is thrown.
    ///
    /// @param info the configured session
    /// @param sessionKey its key, for the logs and the rate-limit metrics
    /// @param host the session's protocol side, which the throttle calls
    /// @return the registration
    Registration register(SessionInfo info, String sessionKey, ThrottleHost host);

    /// The session's connection has ended: the messages its throttle queue holds are discarded
    /// without reply (Rule RL-17), the session id is released, and cancel on disconnect runs for it
    /// as for a FIX session. A second call for the same registration does nothing.
    ///
    /// @param registration the session's registration
    void disconnected(Registration registration);

    /// Returns why a message type is refused before the throttle counts it: the venue's feature
    /// catalog does not enable it (Feature 034), as FIX's gate refuses it with a BusinessMessageReject.
    ///
    /// @param messageType the message's packed FIX `MsgType`, or 0 for one with no FIX counterpart
    /// @return the catalog's text, or `null` when the type is taken
    @Nullable String catalogRefusal(long messageType);

    /// What [Registration#arrive] decided about an arriving message.
    enum Gate {
        /// The message goes on to be processed now; [Registration#afterMessage] follows.
        PASS,
        /// The throttle queued it: it is accepted and processed later, in order, or discarded if the
        /// connection ends first.
        QUEUED,
        /// The throttle rejected or dropped it: it goes no further, and counts as accepted.
        TAKEN,
        /// The throttle is ending the session: the message is neither applied nor answered, and does
        /// not count as accepted, so that its resend on the next connection is taken.
        REFUSED
    }

    /// One registered session.
    interface Registration {

        /// Returns the venue-internal session id, the one order ids carry.
        ///
        /// @return the id, from 1 to 65,535
        int sessionId();

        /// Returns the participant's venue-wide id.
        ///
        /// @return the id, or 0 when no participant-id allocator is wired (Topology A)
        int participantId();

        /// Returns the session's rate-limit state.
        ///
        /// @return the state, or `null` when no throttle is wired
        @Nullable SessionRateLimitContext rateLimitContext();

        /// Before an arriving application message is processed: what the session's queue releases
        /// goes first (Rule RL-15), then the throttle's gate, for a message type it counts.
        ///
        /// @param request the message; a `messageType` of 0 for one with no FIX counterpart the
        ///     throttle counts
        /// @return what the gate decided; [Gate#PASS] for a type the throttle does not count
        Gate arrive(QueuedRequest request);

        /// Returns the FIXP number of the oldest message the session's throttle queue holds above a
        /// number: no number of the session's at or above the oldest queued may count as accepted
        /// once the queue is discarded (Feature 042 design §3.3).
        ///
        /// @param seqNum the number; 0 for the oldest queued
        /// @return the queued number, or [QueuedRequest#NO_SEQ_NUM] when none is above it
        long lowestQueuedSeqNumAbove(long seqNum);

        /// After a message [#arrive] passed has been processed: the throttle acts on an outcome the
        /// processing reached (Rule RL-12, step 11) and sends a warning that fell due.
        ///
        /// @param request the message, as it was given to [#arrive]
        /// @return whether the throttle queued the message
        boolean afterMessage(QueuedRequest request);
    }
}
