/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

import com.soliscode.market.api.KillSwitchScope;

/// Thread-safe sets of blocked sessions, firms, and accounts.
///
/// Checked at `PreTradeValidator` step 0. Written by `AdminCommandHandler`.
/// Initialized empty on every process start with a WARN (per design: kill-switch state is
/// not persisted across restarts and must be explicitly re-applied by the operator).
///
/// T-0587 (ADR 059, section 5): a target is also blocked while any matching shard's last record of
/// it says so ([LogBlocks], which the outbound poller and a read-back write). On a matching cluster a
/// shard's release record of a target also ends its local block here ([#followReleases]): the record
/// wins, so a release sent through another gateway ends it everywhere.
///
/// Thread safety: all operations are thread-safe (`ConcurrentHashMap`-backed sets; the log's blocks
/// are read lock-free).
public final class KillSwitchRegistry {

    private final Set<Integer> blockedSessions  = ConcurrentHashMap.newKeySet();
    private final Set<Integer> blockedFirms     = ConcurrentHashMap.newKeySet();
    private final Set<Integer> blockedAccounts  = ConcurrentHashMap.newKeySet();
    /// T-0587: the blocks of the shards' records, and the firms' breach levels.
    private final LogBlocks logBlocks = new LogBlocks();

    /// Creates an empty kill-switch registry.
    public KillSwitchRegistry() {}

    /// T-0587: the blocks and breach levels of the shards' records, which this registry's checks
    /// include.
    ///
    /// @return the store
    public LogBlocks logBlocks() {
        return logBlocks;
    }

    /// T-0587 (ADR 059, section 5): on a matching cluster, a shard's release record of a target ends
    /// its local block too. Called once by the wiring. Not outside a cluster, where the local release
    /// comes before its record, and a record of an earlier release would end a later local block.
    public void followReleases() {
        logBlocks.onRelease((scope, target) -> {
            switch (scope) {
                case SESSION -> unblockSession(target);
                case FIRM -> unblockFirm(target);
                case ACCOUNT -> unblockAccount(target);
            }
        });
    }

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
    public boolean isSessionBlocked(final int sessionId) {
        return blockedSessions.contains(sessionId) || logBlocks.view().isBlocked(sessionId, 0, 0);
    }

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
    public boolean isFirmBlocked(final int firmId) {
        return blockedFirms.contains(firmId) || (firmId != 0 && logBlocks.view().isBlocked(0, firmId, 0));
    }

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
    public boolean isAccountBlocked(final int accountId) {
        return blockedAccounts.contains(accountId)
                || (accountId != 0 && logBlocks.view().isBlocked(0, 0, accountId));
    }

    // -------------------------------------------------------------------------
    // Compound check
    // -------------------------------------------------------------------------

    /// Returns `true` if the given session, firm, or account is blocked, locally or by a shard's
    /// record (T-0587). No allocation.
    ///
    /// @param sessionId the session identifier
    /// @param firmId the firm identifier
    /// @param accountId the account identifier
    /// @return `true` if any of the three is blocked
    public boolean isBlocked(final int sessionId, final int firmId, final int accountId) {
        return blockedSessions.contains(sessionId)
            || (firmId != 0 && blockedFirms.contains(firmId))
            || (accountId != 0 && blockedAccounts.contains(accountId))
            || logBlocks.view().isBlocked(sessionId, firmId, accountId);
    }

    /// T-0190: the blocked session ids, ascending (a copy); T-0587: local blocks and the shards'.
    ///
    /// @return the blocked session ids
    public List<Integer> blockedSessions() { return sorted(blockedSessions, KillSwitchScope.SESSION); }

    /// T-0190: the blocked firm ids, ascending (a copy); T-0587: local blocks and the shards'.
    ///
    /// @return the blocked firm ids
    public List<Integer> blockedFirms() { return sorted(blockedFirms, KillSwitchScope.FIRM); }

    /// T-0190: the blocked account ids, ascending (a copy); T-0587: local blocks and the shards'.
    ///
    /// @return the blocked account ids
    public List<Integer> blockedAccounts() { return sorted(blockedAccounts, KillSwitchScope.ACCOUNT); }

    private List<Integer> sorted(final Set<Integer> ids, final KillSwitchScope scope) {
        Set<Integer> union = new TreeSet<>(ids);
        union.addAll(logBlocks.blockedTargets(scope));
        return new ArrayList<>(union);
    }

    /// Clears all kill-switch state, the shards' records' included. Used in tests and for operator
    /// override.
    public void clearAll() {
        blockedSessions.clear();
        blockedFirms.clear();
        blockedAccounts.clear();
        logBlocks.clear();
    }
}
