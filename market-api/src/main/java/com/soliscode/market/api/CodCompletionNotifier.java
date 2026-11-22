/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Callback invoked by `AuditEventConsumer` when all terminal events
/// for a CoD-cancelled session have been stored in the QFJ MessageStore.
///
/// The implementation is wired by `market-app`. In production it
/// decrements the pending count in `PendingCancelAllRegistry` and
/// removes the entry when the count reaches zero, releasing the Logon gate
/// for the reconnecting participant.
///
/// Thread safety: called from the audit consumer thread. Implementations
/// must be thread-safe because the session layer reads the registry from the
/// QFJ acceptor thread.
public interface CodCompletionNotifier {

    /// Called when the audit consumer has confirmed that all terminal events
    /// for the given FIX session identity have been persisted.
    ///
    /// @param senderCompId the FIX SenderCompID of the disconnected session
    /// @param targetCompId the FIX TargetCompID of the disconnected session
    void onCodComplete(String senderCompId, String targetCompId);
}
