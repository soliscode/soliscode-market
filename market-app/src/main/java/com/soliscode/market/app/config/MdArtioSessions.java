package com.soliscode.market.app.config;

import java.util.concurrent.ConcurrentHashMap;

import uk.co.real_logic.artio.session.Session;

/// T-0208: the market-data sessions the venue's MD `FixLibrary` has acquired.
///
/// A market-data client's Logon is answered by the Artio engine before the MD library acquires the
/// session; anything the client sends in between is dropped (the library acquires with
/// `NO_MESSAGE_REPLAY`, there being no inbound archive — T-0123). Tests use [#isAcquired] to wait for
/// the acquisition before their first `35=V`, as `ArtioVenueSessions.awaitAcquired` does for order
/// entry.
///
/// Thread safety: written on the MD library poll thread, read from any thread.
public final class MdArtioSessions {

    private final ConcurrentHashMap<String, Session> byCompIds = new ConcurrentHashMap<>();

    /// Creates an empty registry.
    public MdArtioSessions() {
    }

    /// Records an acquired session, replacing any earlier session between the same CompIDs.
    ///
    /// @param session the acquired session
    void onAcquired(final Session session) {
        byCompIds.put(key(session.compositeKey().localCompId(), session.compositeKey().remoteCompId()), session);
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

    private static String key(final String localCompId, final String remoteCompId) {
        return localCompId + "->" + remoteCompId;
    }
}
