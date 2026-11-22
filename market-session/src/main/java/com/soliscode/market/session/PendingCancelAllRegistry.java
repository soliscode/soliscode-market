/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/// Tracks sessionIds with in-flight `CancelAll` commands.
///
/// Prevents Logon reconnection until all pending cancels are
/// resolved. SessionId allocator skips active entries to prevent
/// reuse of in-flight sessionIds.
///
/// Thread safety: thread-safe (`ConcurrentHashMap`).
public final class PendingCancelAllRegistry {

    /// Key: "senderCompId:targetCompId" to pending shard count.
    private final ConcurrentHashMap<String, AtomicInteger> pendingByCompId =
            new ConcurrentHashMap<>();

    /// Secondary index: integer sessionId to compound key.
    private final ConcurrentHashMap<Integer, String> keyBySessionId =
            new ConcurrentHashMap<>();

    /// Creates an empty pending cancel-all registry.
    public PendingCancelAllRegistry() {}

    /// Registers a new pending CancelAll with the given initial
    /// pending count.
    ///
    /// @param sessionId the integer sessionId being cancelled
    /// @param senderCompId the FIX SenderCompID of the
    ///        disconnecting session
    /// @param targetCompId the FIX TargetCompID of the
    ///        disconnecting session
    /// @param pendingCount number of shard responses expected
    ///        before unblocking
    public void register(final int sessionId, final String senderCompId,
            final String targetCompId, final int pendingCount) {
        String key = compIdKey(senderCompId, targetCompId);
        pendingByCompId.put(key, new AtomicInteger(pendingCount));
        keyBySessionId.put(sessionId, key);
    }

    /// Decrements the pending count for this session. Removes the
    /// entry when count reaches zero, unblocking reconnection.
    ///
    /// @param senderCompId the FIX SenderCompID
    /// @param targetCompId the FIX TargetCompID
    public void decrementAndClearIfZero(
            final String senderCompId, final String targetCompId) {
        String key = compIdKey(senderCompId, targetCompId);
        AtomicInteger count = pendingByCompId.get(key);
        if (count == null) {
            return;
        }
        if (count.decrementAndGet()
                <= 0) {
            pendingByCompId.remove(key);
            keyBySessionId.entrySet()
                    .removeIf(e -> e.getValue().equals(key));
        }
    }

    /// Returns `true` if this FIX session identity has a pending
    /// CancelAll, blocking Logon reconnection.
    ///
    /// @param senderCompId the FIX SenderCompID
    /// @param targetCompId the FIX TargetCompID
    /// @return `true` if a CancelAll is pending
    public boolean contains(
            final String senderCompId, final String targetCompId) {
        return pendingByCompId.containsKey(
                compIdKey(senderCompId, targetCompId));
    }

    /// Decrements by sessionId -- resolves the CompID key from the
    /// secondary index.
    ///
    /// @param sessionId the integer session identifier
    public void decrementBySessionId(final int sessionId) {
        String key = keyBySessionId.get(sessionId);
        if (key == null) {
            return;
        }
        AtomicInteger count = pendingByCompId.get(key);
        if (count == null) {
            return;
        }
        if (count.decrementAndGet() <= 0) {
            pendingByCompId.remove(key);
            keyBySessionId.entrySet()
                    .removeIf(e -> e.getValue().equals(key));
        }
    }

    /// T-0148 / ADR-020 — decrements the pending entry whose key targets
    /// the given participant CompID, regardless of the integer sessionId
    /// it was registered under. After a session-layer restart, CANCELLED
    /// events for recovered orders carry the PRE-restart sessionId
    /// encoded in their orderId, so [#decrementBySessionId] cannot find
    /// the entry registered under the live id; the participant CompID is
    /// stable across restarts.
    ///
    /// @param participantCompId the participant's FIX CompID (the
    ///        registration's targetCompId)
    public void decrementByParticipant(final String participantCompId) {
        String suffix = ":" + participantCompId;
        for (final String key : pendingByCompId.keySet()) {
            if (key.endsWith(suffix)) {
                AtomicInteger count = pendingByCompId.get(key);
                if (count != null && count.decrementAndGet() <= 0) {
                    pendingByCompId.remove(key);
                    keyBySessionId.entrySet().removeIf(e -> e.getValue().equals(key));
                }
                return;
            }
        }
    }

    /// Returns `true` if the given sessionId has a pending CancelAll.
    ///
    /// @param sessionId the integer session identifier
    /// @return `true` if pending
    public boolean containsSessionId(final int sessionId) {
        return keyBySessionId.containsKey(sessionId);
    }

    // --- legacy convenience methods ---

    /// Simple presence check by integer sessionId.
    ///
    /// @param sessionId the integer session identifier
    /// @return `true` if a CancelAll is pending
    public boolean hasPending(final int sessionId) {
        return containsSessionId(sessionId);
    }

    /// Returns `true` if no CancelAll commands are pending.
    /// @return `true` if empty
    public boolean isEmpty() {
        return pendingByCompId.isEmpty();
    }

    /// Returns the number of pending CancelAll entries.
    /// @return the count
    public int size() {
        return pendingByCompId.size();
    }

    // --- private helpers ---

    /// Clears all pending entries. Test-only.
    public void reset() {
        pendingByCompId.clear();
        keyBySessionId.clear();
    }

    private static String compIdKey(
            final String senderCompId, final String targetCompId) {
        return senderCompId + ":" + targetCompId;
    }
}
