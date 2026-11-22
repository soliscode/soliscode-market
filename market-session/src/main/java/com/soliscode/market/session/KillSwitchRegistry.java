/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/// Thread-safe sets of blocked sessions, firms, and accounts.
///
/// Checked at `PreTradeValidator` step 0. Written by `AdminCommandHandler`.
/// Initialized empty on every process start with a WARN (per design: kill-switch state is
/// not persisted across restarts and must be explicitly re-applied by the operator).
///
/// Thread safety: all operations are thread-safe (`ConcurrentHashMap`-backed sets).
public final class KillSwitchRegistry {

    private final Set<Integer> blockedSessions  = ConcurrentHashMap.newKeySet();
    private final Set<Integer> blockedFirms     = ConcurrentHashMap.newKeySet();
    private final Set<Integer> blockedAccounts  = ConcurrentHashMap.newKeySet();

    /// Creates an empty kill-switch registry.
    public KillSwitchRegistry() {}

    // -------------------------------------------------------------------------
    // Session kill switch
    // -------------------------------------------------------------------------

    /// Blocks the given session from order entry.
    ///
    /// @param sessionId the session to block
    public void blockSession(final int sessionId)   { blockedSessions.add(sessionId); }

    /// Unblocks the given session.
    ///
    /// @param sessionId the session to unblock
    public void unblockSession(final int sessionId) { blockedSessions.remove(sessionId); }

    /// Returns `true` if the given session is blocked.
    ///
    /// @param sessionId the session to check
    /// @return `true` if blocked
    public boolean isSessionBlocked(final int sessionId) { return blockedSessions.contains(sessionId); }

    // -------------------------------------------------------------------------
    // Firm kill switch
    // -------------------------------------------------------------------------

    /// Blocks the given firm from order entry.
    ///
    /// @param firmId the firm to block
    public void blockFirm(final int firmId)   { blockedFirms.add(firmId); }

    /// Unblocks the given firm.
    ///
    /// @param firmId the firm to unblock
    public void unblockFirm(final int firmId) { blockedFirms.remove(firmId); }

    /// Returns `true` if the given firm is blocked.
    ///
    /// @param firmId the firm to check
    /// @return `true` if blocked
    public boolean isFirmBlocked(final int firmId) { return blockedFirms.contains(firmId); }

    // -------------------------------------------------------------------------
    // Account kill switch
    // -------------------------------------------------------------------------

    /// Blocks the given account from order entry.
    ///
    /// @param accountId the account to block
    public void blockAccount(final int accountId)   { blockedAccounts.add(accountId); }

    /// Unblocks the given account.
    ///
    /// @param accountId the account to unblock
    public void unblockAccount(final int accountId) { blockedAccounts.remove(accountId); }

    /// Returns `true` if the given account is blocked.
    ///
    /// @param accountId the account to check
    /// @return `true` if blocked
    public boolean isAccountBlocked(final int accountId) { return blockedAccounts.contains(accountId); }

    // -------------------------------------------------------------------------
    // Compound check
    // -------------------------------------------------------------------------

    /// Returns `true` if the given session, firm, or account is blocked.
    ///
    /// @param sessionId the session identifier
    /// @param firmId the firm identifier
    /// @param accountId the account identifier
    /// @return `true` if any of the three is blocked
    public boolean isBlocked(final int sessionId, final int firmId, final int accountId) {
        return blockedSessions.contains(sessionId)
            || (firmId != 0 && blockedFirms.contains(firmId))
            || (accountId != 0 && blockedAccounts.contains(accountId));
    }

    /// T-0190: the blocked session ids, ascending (a copy).
    ///
    /// @return the blocked session ids
    public List<Integer> blockedSessions() { return sorted(blockedSessions); }

    /// T-0190: the blocked firm ids, ascending (a copy).
    ///
    /// @return the blocked firm ids
    public List<Integer> blockedFirms() { return sorted(blockedFirms); }

    /// T-0190: the blocked account ids, ascending (a copy).
    ///
    /// @return the blocked account ids
    public List<Integer> blockedAccounts() { return sorted(blockedAccounts); }

    private static List<Integer> sorted(final Set<Integer> ids) {
        List<Integer> copy = new ArrayList<>(ids);
        Collections.sort(copy);
        return copy;
    }

    /// Clears all kill-switch state. Used in tests and for operator override.
    public void clearAll() {
        blockedSessions.clear();
        blockedFirms.clear();
        blockedAccounts.clear();
    }
}
