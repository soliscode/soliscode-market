/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Collection;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/// Runtime-mutable registry of firms, sessions, and accounts ("membership"
/// in the exchange). See
/// [ADR 015](../../../../../../../../docs/system-design/system/decisions/015-config-service.md)
/// §MembershipService.
///
/// Phase 3b scope: firm section + account section. Session section stubs
/// throw `UnsupportedOperationException` — session mutations ship in Phase 4.
///
/// All mutations are typed per operation (`CREATE_FIRM`, `UPDATE_FIRM`,
/// `SUSPEND_FIRM`, etc. on the admin broadcast log), validated at ingress,
/// propagated to relay processes via the `AdminBroadcastChannel`, and
/// applied synchronously on the command-drain thread. Reads are lock-free
/// and safe from any thread.
///
/// **Threading contract.** Listener callbacks fire synchronously on the
/// command-drain thread. Listeners must be fast and non-blocking; do not
/// call back into the service from within a listener.
///
/// **Lookup semantics.** `findFirm` / `findAccount` return `Optional.empty()`
/// for unknown ids. `resolveAccountId(tag)` returns `0` for unknown tags —
/// matches the legacy `AccountRegistry` contract for FIX tag translation.
public interface MembershipService {

    // --- Firm section ---

    /// Returns the firm with the given id, or empty if unknown.
    ///
    /// @param firmId the firm identifier
    /// @return the firm, or empty
    Optional<Firm> findFirm(int firmId);

    /// Returns an immutable snapshot of all firms (active and suspended).
    ///
    /// @return snapshot of the current firm map
    Collection<Firm> allFirms();

    /// Creates a new firm. The request is validated at ingress (id unique,
    /// name non-blank); on success the `CREATE_FIRM` command is published
    /// to the broadcast log. The returned future completes once the record
    /// has been applied locally.
    ///
    /// @param request the firm specification
    /// @param who     the authenticated principal performing the operation
    /// @param reason  mandatory non-blank reason for audit
    /// @return the created firm (populated with server-assigned timestamps)
    CompletableFuture<Firm> createFirm(NewFirmRequest request, Principal who, String reason);

    /// Applies a partial update. Only fields present in `update` are modified.
    ///
    /// @param firmId the firm to update
    /// @param update partial-update DTO (nullable fields = unchanged)
    /// @param who    the authenticated principal
    /// @param reason mandatory non-blank reason for audit
    /// @return the updated firm
    CompletableFuture<Firm> updateFirm(int firmId, FirmUpdate update, Principal who, String reason);

    /// Marks the firm as suspended. `PreTradeValidator` rejects inbound
    /// orders for every session mapped to this firmId until `resumeFirm`.
    ///
    /// @param firmId the firm to suspend
    /// @param who    the authenticated principal
    /// @param reason mandatory non-blank reason for audit
    /// @return future completing once the suspension has been applied
    CompletableFuture<Void> suspendFirm(int firmId, Principal who, String reason);

    /// Clears the suspended flag on the firm.
    ///
    /// @param firmId the firm to resume
    /// @param who    the authenticated principal
    /// @param reason mandatory non-blank reason for audit
    /// @return future completing once the resume has been applied
    CompletableFuture<Void> resumeFirm(int firmId, Principal who, String reason);

    // --- Account section ---

    /// Returns the account with the given id, or empty if unknown.
    ///
    /// @param accountId the account identifier
    /// @return the account, or empty
    Optional<Account> findAccount(int accountId);

    /// Returns an immutable snapshot of all accounts (active and closed).
    ///
    /// @return snapshot of the current account map
    Collection<Account> allAccounts();

    /// Resolves a FIX Account tag (tag 1) string to an internal `accountId`.
    /// Returns 0 for unknown tags — matches the legacy `AccountRegistry`
    /// contract so `FIXTranslator` can substitute this call for
    /// `accountRegistry.resolve(tag)` without any semantic change.
    ///
    /// @param accountTag FIX Account tag value (may be null)
    /// @return the account identifier, or 0 if unknown
    int resolveAccountId(String accountTag);

    /// Creates a new account. The request is validated at ingress (id unique,
    /// firmId exists, name non-blank and unique across accounts).
    ///
    /// @param request the account specification
    /// @param who     the authenticated principal
    /// @param reason  mandatory non-blank reason for audit
    /// @return the created account
    CompletableFuture<Account> createAccount(NewAccountRequest request, Principal who, String reason);

    /// Applies a partial update. If any risk-override field is present,
    /// `RISK_ADMIN` (or `VENUE_OPERATOR`) authorization is required.
    ///
    /// @param accountId the account to update
    /// @param update    partial-update DTO
    /// @param who       the authenticated principal
    /// @param reason    mandatory non-blank reason for audit
    /// @return the updated account
    CompletableFuture<Account> updateAccount(int accountId, AccountUpdate update, Principal who, String reason);

    /// Marks the account as closed. Closed accounts stay in the registry
    /// for audit but reject new-order posting.
    ///
    /// @param accountId the account to close
    /// @param who       the authenticated principal
    /// @param reason    mandatory non-blank reason for audit
    /// @return future completing once the close has been applied
    CompletableFuture<Void> closeAccount(int accountId, Principal who, String reason);

    // --- Session section ---

    /// Returns the session registered under the given `(senderCompId, targetCompId)`
    /// pair, or empty if unknown. Soft-removed sessions are still returned here
    /// (their `removed` field is true); callers that should ignore removed
    /// sessions must filter.
    ///
    /// **Why the pair and not just target?** Multi-acceptor deployments can
    /// legitimately use the same client `targetCompId` against different
    /// acceptors — e.g. the same firm connecting a client CompID to both
    /// the order-entry acceptor and the drop-copy acceptor. The
    /// `(sender, target)` pair matches QFJ's own session-identity model and
    /// our `SessionRegistry` internal key shape.
    ///
    /// @param senderCompId the acceptor (server) CompID
    /// @param targetCompId the client CompID
    /// @return the session, or empty
    Optional<Session> findSession(String senderCompId, String targetCompId);

    /// Returns an immutable snapshot of all sessions (active + removed).
    ///
    /// @return snapshot of the current session map
    Collection<Session> allSessions();

    /// Adds a new session to the given firm. The request is validated at
    /// ingress (firmId exists, `(senderCompId, targetCompId)` pair unique,
    /// sender + target non-blank).
    ///
    /// **Phase 4.2 operational note:** the session is recorded in the
    /// membership overlay + `SessionRegistry` immediately, and QFJ's
    /// `MembershipAcceptorSessionProvider` accepts logons for the new
    /// `(sender, target)` pair without restart.
    ///
    /// @param request the session specification
    /// @param who     the authenticated principal
    /// @param reason  mandatory non-blank reason for audit
    /// @return the created session (populated with timestamps)
    CompletableFuture<Session> addSession(NewSessionRequest request,
                                          Principal who, String reason);

    /// Applies a partial update to an existing session. Cannot change
    /// `senderCompId`, `firmId`, or `sessionType` — use remove + add
    /// for those.
    ///
    /// @param senderCompId the acceptor (server) CompID
    /// @param targetCompId the client CompID
    /// @param update       partial-update DTO
    /// @param who          the authenticated principal
    /// @param reason       mandatory non-blank reason for audit
    /// @return the updated session
    CompletableFuture<Session> updateSession(String senderCompId, String targetCompId,
                                             SessionUpdate update,
                                             Principal who, String reason);

    /// Soft-deletes the session. The entry stays in the registry with
    /// `removed=true` for audit; new logons are rejected. Active FIX
    /// connections are NOT forcibly disconnected in Phase 4.2 — that's
    /// Phase 4.3 behavior.
    ///
    /// @param senderCompId the acceptor (server) CompID
    /// @param targetCompId the client CompID
    /// @param who          the authenticated principal
    /// @param reason       mandatory non-blank reason for audit
    /// @return future completing once the soft-delete has been applied
    CompletableFuture<Void> removeSession(String senderCompId, String targetCompId,
                                          Principal who, String reason);

    // --- Lifecycle listener registration ---

    /// Register a listener for firm-created events.
    ///
    /// @param listener callback invoked after `CREATE_FIRM` applies locally
    void onFirmCreated(FirmCreatedListener listener);

    /// Register a listener for firm-updated events.
    ///
    /// @param listener callback invoked after `UPDATE_FIRM` applies locally
    void onFirmUpdated(FirmUpdatedListener listener);

    /// Register a listener for firm-suspended events. Drop-copy and risk
    /// subsystems subscribe here.
    ///
    /// @param listener callback invoked after `SUSPEND_FIRM` applies locally
    void onFirmSuspended(FirmSuspendedListener listener);

    /// Register a listener for firm-resumed events.
    ///
    /// @param listener callback invoked after `RESUME_FIRM` applies locally
    void onFirmResumed(FirmResumedListener listener);

    /// Register a listener for account-created events.
    ///
    /// @param listener callback invoked after `CREATE_ACCOUNT` applies locally
    void onAccountCreated(AccountCreatedListener listener);

    /// Register a listener for account-updated events.
    ///
    /// @param listener callback invoked after `UPDATE_ACCOUNT` applies locally
    void onAccountUpdated(AccountUpdatedListener listener);

    /// Register a listener for account-closed events.
    ///
    /// @param listener callback invoked after `CLOSE_ACCOUNT` applies locally
    void onAccountClosed(AccountClosedListener listener);

    /// Register a listener for session-added events. `SessionRegistry`
    /// is the primary consumer — it registers inbound sessions in its
    /// by-CompID map so `MarketAcceptor` sees them at logon time.
    ///
    /// @param listener callback invoked after `ADD_SESSION` applies locally
    void onSessionAdded(SessionAddedListener listener);

    /// Register a listener for session-updated events.
    ///
    /// @param listener callback invoked after `UPDATE_SESSION` applies locally
    void onSessionUpdated(SessionUpdatedListener listener);

    /// Register a listener for session-removed events.
    ///
    /// @param listener callback invoked after `REMOVE_SESSION` applies locally
    void onSessionRemoved(SessionRemovedListener listener);

    // --- Listener functional interfaces ---

    /// Notified after a new firm has been created.
    @FunctionalInterface
    interface FirmCreatedListener {
        /// Invoked after a new firm has been created locally.
        ///
        /// @param firm the newly created firm
        /// @param by   the principal that initiated the change
        void onFirmCreated(Firm firm, Principal by);
    }

    /// Notified after a firm update has been applied. `previous` holds the
    /// pre-update snapshot; `current` holds the post-update snapshot.
    @FunctionalInterface
    interface FirmUpdatedListener {
        /// Invoked after a firm update has been applied locally.
        ///
        /// @param previous the pre-update snapshot
        /// @param current  the post-update snapshot
        /// @param by       the principal that initiated the change
        void onFirmUpdated(Firm previous, Firm current, Principal by);
    }

    /// Notified after a firm has been suspended.
    @FunctionalInterface
    interface FirmSuspendedListener {
        /// Invoked after a firm has been suspended locally.
        ///
        /// @param firm   the suspended firm
        /// @param by     the principal that initiated the change
        /// @param reason the operator-supplied suspend reason
        void onFirmSuspended(Firm firm, Principal by, String reason);
    }

    /// Notified after a firm has been resumed.
    @FunctionalInterface
    interface FirmResumedListener {
        /// Invoked after a firm has been resumed locally.
        ///
        /// @param firm   the resumed firm
        /// @param by     the principal that initiated the change
        /// @param reason the operator-supplied resume reason
        void onFirmResumed(Firm firm, Principal by, String reason);
    }

    /// Notified after a new account has been created.
    @FunctionalInterface
    interface AccountCreatedListener {
        /// Invoked after a new account has been created locally.
        ///
        /// @param account the newly created account
        /// @param by      the principal that initiated the change
        void onAccountCreated(Account account, Principal by);
    }

    /// Notified after an account update has been applied.
    @FunctionalInterface
    interface AccountUpdatedListener {
        /// Invoked after an account update has been applied locally.
        ///
        /// @param previous the pre-update snapshot
        /// @param current  the post-update snapshot
        /// @param by       the principal that initiated the change
        void onAccountUpdated(Account previous, Account current, Principal by);
    }

    /// Notified after an account has been closed.
    @FunctionalInterface
    interface AccountClosedListener {
        /// Invoked after an account has been closed locally.
        ///
        /// @param account the closed account
        /// @param by      the principal that initiated the change
        /// @param reason  the operator-supplied close reason
        void onAccountClosed(Account account, Principal by, String reason);
    }

    /// Notified after a new session has been added. `SessionRegistry`
    /// subscribes so its CompID-indexed maps stay current.
    @FunctionalInterface
    interface SessionAddedListener {
        /// Invoked after a new session has been added locally.
        ///
        /// @param session the newly added session
        /// @param by      the principal that initiated the change
        void onSessionAdded(Session session, Principal by);
    }

    /// Notified after a session update has been applied. `previous`
    /// carries the pre-update snapshot; `current` the post-update.
    @FunctionalInterface
    interface SessionUpdatedListener {
        /// Invoked after a session update has been applied locally.
        ///
        /// @param previous the pre-update snapshot
        /// @param current  the post-update snapshot
        /// @param by       the principal that initiated the change
        void onSessionUpdated(Session previous, Session current, Principal by);
    }

    /// Notified after a session has been soft-removed.
    @FunctionalInterface
    interface SessionRemovedListener {
        /// Invoked after a session has been soft-removed locally.
        ///
        /// @param session the removed session
        /// @param by      the principal that initiated the change
        /// @param reason  the operator-supplied removal reason
        void onSessionRemoved(Session session, Principal by, String reason);
    }
}
