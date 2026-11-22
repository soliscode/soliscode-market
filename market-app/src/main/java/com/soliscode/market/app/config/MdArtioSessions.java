/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.SessionOutboundWriter;

import uk.co.real_logic.artio.session.Session;

/// T-0208: the market-data sessions the venue's MD `FixLibrary` has acquired.
///
/// A market-data client's Logon is answered by the Artio engine before the MD library acquires the
/// session; anything the client sends in between is dropped (the library acquires with
/// `NO_MESSAGE_REPLAY`, there being no inbound archive — T-0123). Tests use [#isAcquired] to wait for
/// the acquisition before their first `35=V`, as `ArtioVenueSessions.awaitAcquired` does for order
/// entry.
///
/// T-0228: [#disconnectSession] has the venue drop a market-data session, as
/// `ArtioMarketAcceptor.disconnectSession` does for order entry.
///
/// Thread safety: written on the MD library poll thread, read from any thread. A disconnect may
/// be requested from any thread; it is carried out by [#drainDisconnects] on the poll thread,
/// which owns the sessions.
public final class MdArtioSessions {

    private static final Logger LOG = LoggerFactory.getLogger(MdArtioSessions.class);

    private final ConcurrentHashMap<String, Session> byCompIds = new ConcurrentHashMap<>();
    /// T-0228: sessions whose disconnect has been requested and not yet carried out.
    private final ConcurrentLinkedQueue<Session> pendingDisconnects = new ConcurrentLinkedQueue<>();

    /// Creates an empty registry.
    public MdArtioSessions() {
    }

    /// Records an acquired session, replacing any earlier session between the same CompIDs.
    ///
    /// @param session the acquired session
    void onAcquired(final Session session) {
        byCompIds.put(key(session.compositeKey().localCompId(), session.compositeKey().remoteCompId()), session);
    }

    /// T-0266: the active sessions' sequence numbers, for the session state checkpoint. Read off
    /// the poll thread: a value may be a message behind, which the checkpoint's margin covers.
    ///
    /// @return each active session's client CompID and sequence numbers
    List<MdSessionStates.Live> live() {
        List<MdSessionStates.Live> live = new ArrayList<>();
        for (final Session session : byCompIds.values()) {
            if (session.isActive()) {
                live.add(new MdSessionStates.Live(session.compositeKey().remoteCompId(),
                        session.lastReceivedMsgSeqNum(), session.lastSentMsgSeqNum()));
            }
        }
        return live;
    }

    /// Whether the MD library holds an active session between the given CompIDs.
    ///
    /// @param localCompId the venue's acceptor CompID
    /// @param remoteCompId the client's CompID
    /// @return `true` if the latest acquired session between them is active
    public boolean isAcquired(final String localCompId, final String remoteCompId) {
        Session session = byCompIds.get(key(localCompId, remoteCompId));
        return session != null && session.isActive();
    }

    /// T-0228: has the venue log out and disconnect the active market-data session between the
    /// given CompIDs, as a venue dropping a client would. The disconnect happens shortly after,
    /// on the MD library poll thread; the session's subscriptions go with it.
    ///
    /// @param localCompId the venue's acceptor CompID
    /// @param remoteCompId the client's CompID
    /// @param reason human-readable reason, for the log
    /// @return `true` if there was an active session and its disconnect was requested
    public boolean disconnectSession(final String localCompId, final String remoteCompId, final String reason) {
        Session session = byCompIds.get(key(localCompId, remoteCompId));
        if (session == null || !session.isActive()) {
            return false;
        }
        LOG.info("Disconnecting market-data session {}->{} reason='{}'", localCompId, remoteCompId, reason);
        pendingDisconnects.offer(session);
        return true;
    }

    /// T-0228: carries out the requested disconnects. Call on the MD library poll thread only.
    ///
    /// @return the number of sessions disconnected
    int drainDisconnects() {
        int n = 0;
        Session session;
        while ((session = pendingDisconnects.poll()) != null) {
            if (session.isConnected()) {
                SessionOutboundWriter.logoutAndDisconnect(session);
                n++;
            }
        }
        return n;
    }

    /// T-0259 — the number of active market-data sessions other than the client's own, for the
    /// venue's limit on sessions: a client logging on again does not count against itself.
    ///
    /// @param remoteCompId the client's CompID
    /// @return the count
    public int activeSessionsOtherThan(final String remoteCompId) {
        int n = 0;
        for (final Session session : byCompIds.values()) {
            if (session.isActive() && !remoteCompId.equals(session.compositeKey().remoteCompId())) {
                n++;
            }
        }
        return n;
    }

    private static String key(final String localCompId, final String remoteCompId) {
        return localCompId + "->" + remoteCompId;
    }
}
