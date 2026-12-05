/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.refdata;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.AccountUpdate;
import com.soliscode.market.api.ConfigRole;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.FirmUpdate;
import com.soliscode.market.api.MembershipStore;
import com.soliscode.market.api.NewAccountRequest;
import com.soliscode.market.api.NewFirmRequest;
import com.soliscode.market.api.NewSessionRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionProtocol;
import com.soliscode.market.api.SessionUpdate;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueClockAware;

/// In-memory `MembershipService` implementation.
///
/// Primary implementation for Topology A (single-process, no broadcast) and
/// the shared core used by `CommandLogMembershipService` on Topology B/C
/// primaries and `MembershipBroadcastTailer` on relay processes. The
/// broadcast-aware wrappers live in `market-app` where Jackson is on the
/// classpath; this class stays in `market-api` so the session module tests
/// can use it without pulling in Spring / Jackson dependencies.
///
/// **Hot-path contract.** `findFirm` / `findAccount` / `resolveAccountId` are
/// lock-free concurrent-map lookups safe from any thread. Per-order
/// suspension checks hit `findFirm` only.
///
/// **Write path.** Full CRUD methods (`createFirm`, `suspendFirm`, etc.)
/// validate ingress, build the post-state entity, apply it to the local
/// maps, and fire listeners — all synchronously on the caller thread.
/// Listeners must be fast and non-blocking.
///
/// **Replay path.** The public `apply*` hooks bypass ingress validation
/// and are used by (a) primary-side `CommandLogMembershipService` after
/// publishing to the broadcast channel, (b) the relay-side
/// `MembershipBroadcastTailer`, and (c) YAML startup seeding.
public class InMemoryMembershipService implements VenueClockAware, MembershipStore {

    private static final Logger LOG = LoggerFactory.getLogger(InMemoryMembershipService.class);

    /// T-0522: the gateways of client CompIDs whose sessions were removed before this process started.
    private final ConcurrentHashMap<String, Integer> removedGateways =
            new ConcurrentHashMap<>();
    /// T-0522: the number of gateways (`market.session.gateways`).
    private volatile int gatewayCount = 1;
    private volatile Predicate<String> reservedClientCompIds = compId -> false;
    private final ConcurrentHashMap<Integer, Firm> firms = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, Account> accounts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Integer> accountIdByName = new ConcurrentHashMap<>();
    /// Sessions keyed by `senderCompId + "/" + targetCompId` so the same
    /// client `targetCompId` can connect to different acceptors. Matches
    /// `SessionRegistry`'s internal keying. Removed sessions stay in the
    /// map with `removed=true` so audit queries still resolve.
    private final ConcurrentHashMap<String, Session> sessions = new ConcurrentHashMap<>();

    private final List<FirmCreatedListener>     firmCreatedListeners     = new CopyOnWriteArrayList<>();
    private final List<FirmUpdatedListener>     firmUpdatedListeners     = new CopyOnWriteArrayList<>();
    private final List<FirmSuspendedListener>   firmSuspendedListeners   = new CopyOnWriteArrayList<>();
    private final List<FirmResumedListener>     firmResumedListeners     = new CopyOnWriteArrayList<>();
    private final List<AccountCreatedListener>  accountCreatedListeners  = new CopyOnWriteArrayList<>();
    private final List<AccountUpdatedListener>  accountUpdatedListeners  = new CopyOnWriteArrayList<>();
    private final List<AccountClosedListener>   accountClosedListeners   = new CopyOnWriteArrayList<>();
    private final List<SessionAddedListener>    sessionAddedListeners    = new CopyOnWriteArrayList<>();
    private final List<SessionUpdatedListener>  sessionUpdatedListeners  = new CopyOnWriteArrayList<>();
    private final List<SessionRemovedListener>  sessionRemovedListeners  = new CopyOnWriteArrayList<>();

    /// Used for timestamp assignment on the primary write path. Package-private
    /// so wrapper implementations can monotonically advance it across
    /// `buildXxx` + `applyXxx` splits.
    private final Object writeLock = new Object();

    /// T-0218: the venue clock; see [#setVenueClock].
    private volatile VenueClock venueClock = VenueClock.SYSTEM;

    /// Creates an empty service.
    public InMemoryMembershipService() {}

    /// T-0218: sets the venue clock this component reads the time of day from (the system clock
    /// until set). Called once by the wiring, before the component is used.
    ///
    /// @param venueClockArg the venue clock
    @Override
    public void setVenueClock(final VenueClock venueClockArg) {
        this.venueClock = venueClockArg;
    }

    // ------------------------------------------------------------------
    // Firm reads
    // ------------------------------------------------------------------

    @Override
    public Optional<Firm> findFirm(final int firmId) {
        return Optional.ofNullable(firms.get(firmId));
    }

    @Override
    public Collection<Firm> allFirms() {
        return Collections.unmodifiableCollection(new ArrayList<>(firms.values()));
    }

    // ------------------------------------------------------------------
    // Firm writes (Topology A / standalone path)
    // ------------------------------------------------------------------

    @Override
    public CompletableFuture<Firm> createFirm(final NewFirmRequest request,
                                              final Principal who, final String reason) {
        Throwable ingress = validateCreateFirm(request, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (writeLock) {
            Firm firm = buildFirm(request, now());
            applyFirmCreated(firm, who);
            return CompletableFuture.completedFuture(firm);
        }
    }

    @Override
    public CompletableFuture<Firm> updateFirm(final int firmId, final FirmUpdate update,
                                              final Principal who, final String reason) {
        Throwable ingress = validateUpdateFirm(firmId, update, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (writeLock) {
            Firm existing = firms.get(firmId);
            if (existing == null) {
                return CompletableFuture.failedFuture(
                        new IllegalArgumentException("unknown firm: " + firmId));
            }
            Firm post = applyUpdate(existing, update, now());
            applyFirmUpdated(existing, post, who);
            return CompletableFuture.completedFuture(post);
        }
    }

    @Override
    public CompletableFuture<Void> suspendFirm(final int firmId, final Principal who, final String reason) {
        Throwable ingress = validateSuspendFirm(firmId, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (writeLock) {
            Firm existing = firms.get(firmId);
            if (existing == null) {
                return CompletableFuture.failedFuture(
                        new IllegalArgumentException("unknown firm: " + firmId));
            }
            if (existing.suspended()) {
                return CompletableFuture.completedFuture(null);
            }
            Firm post = existing.withSuspended(now());
            applyFirmSuspended(post, who, reason);
            return CompletableFuture.completedFuture(null);
        }
    }

    @Override
    public CompletableFuture<Void> resumeFirm(final int firmId, final Principal who, final String reason) {
        Throwable ingress = validateResumeFirm(firmId, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (writeLock) {
            Firm existing = firms.get(firmId);
            if (existing == null) {
                return CompletableFuture.failedFuture(
                        new IllegalArgumentException("unknown firm: " + firmId));
            }
            if (!existing.suspended()) {
                return CompletableFuture.completedFuture(null);
            }
            Firm post = existing.withResumed(now());
            applyFirmResumed(post, who, reason);
            return CompletableFuture.completedFuture(null);
        }
    }

    // ------------------------------------------------------------------
    // Account reads
    // ------------------------------------------------------------------

    @Override
    public Optional<Account> findAccount(final int accountId) {
        return Optional.ofNullable(accounts.get(accountId));
    }

    @Override
    public Collection<Account> allAccounts() {
        return Collections.unmodifiableCollection(new ArrayList<>(accounts.values()));
    }

    @Override
    public int resolveAccountId(final String accountTag) {
        if (accountTag == null) {
            return 0;
        }
        Integer id = accountIdByName.get(accountTag);
        return id != null ? id : 0;
    }

    // ------------------------------------------------------------------
    // Account writes
    // ------------------------------------------------------------------

    @Override
    public CompletableFuture<Account> createAccount(final NewAccountRequest request,
                                                    final Principal who, final String reason) {
        Throwable ingress = validateCreateAccount(request, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (writeLock) {
            Account account = buildAccount(request, now());
            applyAccountCreated(account, who);
            return CompletableFuture.completedFuture(account);
        }
    }

    @Override
    public CompletableFuture<Account> updateAccount(final int accountId, final AccountUpdate update,
                                                    final Principal who, final String reason) {
        Throwable ingress = validateUpdateAccount(accountId, update, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (writeLock) {
            Account existing = accounts.get(accountId);
            if (existing == null) {
                return CompletableFuture.failedFuture(
                        new IllegalArgumentException("unknown account: " + accountId));
            }
            Account post = applyUpdate(existing, update, now());
            applyAccountUpdated(existing, post, who);
            return CompletableFuture.completedFuture(post);
        }
    }

    // ------------------------------------------------------------------
    // Session reads
    // ------------------------------------------------------------------

    @Override
    public Optional<Session> findSession(final String senderCompId, final String targetCompId) {
        if (senderCompId == null || targetCompId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(sessions.get(sessionKey(senderCompId, targetCompId)));
    }

    @Override
    public Collection<Session> allSessions() {
        return Collections.unmodifiableCollection(new ArrayList<>(sessions.values()));
    }

    /// Composite map key for the session map. Public so wrappers +
    /// tailers can reference the exact same format the overlay uses.
    ///
    /// @param senderCompId acceptor CompID
    /// @param targetCompId client CompID
    /// @return composite key
    public static String sessionKey(final String senderCompId, final String targetCompId) {
        return senderCompId + "/" + targetCompId;
    }

    // ------------------------------------------------------------------
    // Session writes (Topology A / standalone path)
    // ------------------------------------------------------------------

    @Override
    public CompletableFuture<Session> addSession(final NewSessionRequest request,
                                                 final Principal who, final String reason) {
        Throwable ingress = validateAddSession(request, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (writeLock) {
            Session session = buildSession(request, now());
            applySessionAdded(session, who);
            return CompletableFuture.completedFuture(session);
        }
    }

    @Override
    public CompletableFuture<Session> updateSession(final String senderCompId, final String targetCompId,
                                                    final SessionUpdate update,
                                                    final Principal who, final String reason) {
        Throwable ingress = validateUpdateSession(senderCompId, targetCompId, update, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (writeLock) {
            Session existing = sessions.get(sessionKey(senderCompId, targetCompId));
            if (existing == null) {
                return CompletableFuture.failedFuture(new IllegalArgumentException(
                        "unknown session: " + sessionKey(senderCompId, targetCompId)));
            }
            Session post = applyUpdate(existing, update, now());
            applySessionUpdated(existing, post, who);
            return CompletableFuture.completedFuture(post);
        }
    }

    @Override
    public CompletableFuture<Void> removeSession(final String senderCompId, final String targetCompId,
                                                 final Principal who, final String reason) {
        Throwable ingress = validateRemoveSession(senderCompId, targetCompId, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (writeLock) {
            Session existing = sessions.get(sessionKey(senderCompId, targetCompId));
            if (existing == null) {
                return CompletableFuture.failedFuture(new IllegalArgumentException(
                        "unknown session: " + sessionKey(senderCompId, targetCompId)));
            }
            if (existing.removed()) {
                return CompletableFuture.completedFuture(null);
            }
            Session post = existing.withRemoved(now());
            applySessionRemoved(post, who, reason);
            return CompletableFuture.completedFuture(null);
        }
    }

    @Override
    public CompletableFuture<Void> closeAccount(final int accountId, final Principal who, final String reason) {
        Throwable ingress = validateCloseAccount(accountId, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (writeLock) {
            Account existing = accounts.get(accountId);
            if (existing == null) {
                return CompletableFuture.failedFuture(
                        new IllegalArgumentException("unknown account: " + accountId));
            }
            if (existing.closed()) {
                return CompletableFuture.completedFuture(null);
            }
            Account post = existing.withClosed(now());
            applyAccountClosed(post, who, reason);
            return CompletableFuture.completedFuture(null);
        }
    }

    // ------------------------------------------------------------------
    // Listener registration
    // ------------------------------------------------------------------

    @Override
    public void onFirmCreated(final FirmCreatedListener listener) {
        firmCreatedListeners.add(listener);
    }

    @Override
    public void onFirmUpdated(final FirmUpdatedListener listener) {
        firmUpdatedListeners.add(listener);
    }

    @Override
    public void onFirmSuspended(final FirmSuspendedListener listener) {
        firmSuspendedListeners.add(listener);
    }

    @Override
    public void onFirmResumed(final FirmResumedListener listener) {
        firmResumedListeners.add(listener);
    }

    @Override
    public void onAccountCreated(final AccountCreatedListener listener) {
        accountCreatedListeners.add(listener);
    }

    @Override
    public void onAccountUpdated(final AccountUpdatedListener listener) {
        accountUpdatedListeners.add(listener);
    }

    @Override
    public void onAccountClosed(final AccountClosedListener listener) {
        accountClosedListeners.add(listener);
    }

    @Override
    public void onSessionAdded(final SessionAddedListener listener) {
        sessionAddedListeners.add(listener);
    }

    @Override
    public void onSessionUpdated(final SessionUpdatedListener listener) {
        sessionUpdatedListeners.add(listener);
    }

    @Override
    public void onSessionRemoved(final SessionRemovedListener listener) {
        sessionRemovedListeners.add(listener);
    }

    // ------------------------------------------------------------------
    // Bypass-validation apply hooks. Called by:
    //   - `CommandLogMembershipService` (primary-side, after broadcasting)
    //   - `MembershipBroadcastTailer` (relay-side, on inbound records)
    //   - YAML startup seeding (`MembershipBootstrap`)
    // ------------------------------------------------------------------

    /// Apply a `CREATE_FIRM` record; fires `onFirmCreated` listeners.
    ///
    /// @param firm the firm to add
    /// @param by   the principal that originated the change
    @Override
    public void applyFirmCreated(final Firm firm, final Principal by) {
        firms.put(firm.id(), firm);
        for (final FirmCreatedListener l : firmCreatedListeners) {
            safeNotify(() -> l.onFirmCreated(firm, by));
        }
    }

    /// Apply an `UPDATE_FIRM` record; fires `onFirmUpdated` listeners with
    /// both pre- and post-state.
    ///
    /// @param previous pre-update firm
    /// @param current  post-update firm
    /// @param by       the principal
    @Override
    public void applyFirmUpdated(final Firm previous, final Firm current, final Principal by) {
        firms.put(current.id(), current);
        for (final FirmUpdatedListener l : firmUpdatedListeners) {
            safeNotify(() -> l.onFirmUpdated(previous, current, by));
        }
    }

    /// Apply a `SUSPEND_FIRM` record; fires `onFirmSuspended` listeners.
    ///
    /// @param firm   post-suspension firm
    /// @param by     the principal
    /// @param reason audit reason
    @Override
    public void applyFirmSuspended(final Firm firm, final Principal by, final String reason) {
        firms.put(firm.id(), firm);
        for (final FirmSuspendedListener l : firmSuspendedListeners) {
            safeNotify(() -> l.onFirmSuspended(firm, by, reason));
        }
    }

    /// Apply a `RESUME_FIRM` record; fires `onFirmResumed` listeners.
    ///
    /// @param firm   post-resume firm
    /// @param by     the principal
    /// @param reason audit reason
    @Override
    public void applyFirmResumed(final Firm firm, final Principal by, final String reason) {
        firms.put(firm.id(), firm);
        for (final FirmResumedListener l : firmResumedListeners) {
            safeNotify(() -> l.onFirmResumed(firm, by, reason));
        }
    }

    /// Apply a `CREATE_ACCOUNT` record; updates both id and name indexes;
    /// fires `onAccountCreated` listeners.
    ///
    /// @param account the account to add
    /// @param by      the principal
    @Override
    public void applyAccountCreated(final Account account, final Principal by) {
        accounts.put(account.id(), account);
        accountIdByName.put(account.name(), account.id());
        for (final AccountCreatedListener l : accountCreatedListeners) {
            safeNotify(() -> l.onAccountCreated(account, by));
        }
    }

    /// Apply an `UPDATE_ACCOUNT` record; rewrites the name index if the name
    /// changed; fires `onAccountUpdated` listeners.
    ///
    /// @param previous pre-update account
    /// @param current  post-update account
    /// @param by       the principal
    @Override
    public void applyAccountUpdated(final Account previous, final Account current, final Principal by) {
        accounts.put(current.id(), current);
        if (!previous.name().equals(current.name())) {
            accountIdByName.remove(previous.name());
            accountIdByName.put(current.name(), current.id());
        }
        for (final AccountUpdatedListener l : accountUpdatedListeners) {
            safeNotify(() -> l.onAccountUpdated(previous, current, by));
        }
    }

    /// Apply an `ADD_SESSION` record. Fires `onSessionAdded` listeners —
    /// `SessionRegistry` is the primary consumer.
    ///
    /// @param session the session to add
    /// @param by      the principal that originated the change
    @Override
    public void applySessionAdded(final Session session, final Principal by) {
        sessions.put(sessionKey(session.senderCompId(), session.targetCompId()), session);
        for (final SessionAddedListener l : sessionAddedListeners) {
            safeNotify(() -> l.onSessionAdded(session, by));
        }
    }

    /// Apply an `UPDATE_SESSION` record; fires `onSessionUpdated` listeners
    /// with both pre- and post-state.
    ///
    /// @param previous pre-update session
    /// @param current  post-update session
    /// @param by       the principal
    @Override
    public void applySessionUpdated(final Session previous, final Session current, final Principal by) {
        sessions.put(sessionKey(current.senderCompId(), current.targetCompId()), current);
        for (final SessionUpdatedListener l : sessionUpdatedListeners) {
            safeNotify(() -> l.onSessionUpdated(previous, current, by));
        }
    }

    /// Apply a `REMOVE_SESSION` record; fires `onSessionRemoved` listeners.
    /// The entry stays in the session map with `removed=true` so audit
    /// queries resolve.
    ///
    /// @param session post-removal session (with `removed=true`)
    /// @param by      the principal
    /// @param reason  audit reason
    @Override
    public void applySessionRemoved(final Session session, final Principal by, final String reason) {
        sessions.put(sessionKey(session.senderCompId(), session.targetCompId()), session);
        for (final SessionRemovedListener l : sessionRemovedListeners) {
            safeNotify(() -> l.onSessionRemoved(session, by, reason));
        }
    }

    /// Apply a `CLOSE_ACCOUNT` record; the name index stays so historical
    /// tag lookups still resolve; fires `onAccountClosed` listeners.
    ///
    /// @param account post-close account
    /// @param by      the principal
    /// @param reason  audit reason
    @Override
    public void applyAccountClosed(final Account account, final Principal by, final String reason) {
        accounts.put(account.id(), account);
        for (final AccountClosedListener l : accountClosedListeners) {
            safeNotify(() -> l.onAccountClosed(account, by, reason));
        }
    }

    // ------------------------------------------------------------------
    // Validation helpers — public so `CommandLogMembershipService` can
    // call them without duplicating the rules.
    // ------------------------------------------------------------------

    /// Validate a `createFirm` request at ingress. Returns null on success;
    /// returns the `Throwable` to fail the future with on rejection.
    ///
    /// @param request the create request
    /// @param who     the principal
    /// @param reason  audit reason
    /// @return null if valid, else the rejection cause
    public @Nullable Throwable validateCreateFirm(final NewFirmRequest request,
                                                  final Principal who, final String reason) {
        Throwable base = checkIngress(who, reason);
        if (base != null) {
            return base;
        }
        if (!ConfigRole.FIRM_ADMIN.isSatisfiedBy(who, request.id())
                && !ConfigRole.VENUE_OPERATOR.isSatisfiedBy(who)) {
            return forbidden("create firm " + request.id());
        }
        if (firms.containsKey(request.id())) {
            return new IllegalStateException("firm already exists: " + request.id());
        }
        return null;
    }

    /// Validate an `updateFirm` request at ingress.
    ///
    /// @param firmId the firm to update
    /// @param update partial-update DTO
    /// @param who    the principal
    /// @param reason audit reason
    /// @return null if valid, else the rejection cause
    public @Nullable Throwable validateUpdateFirm(final int firmId, final FirmUpdate update,
                                                  final Principal who, final String reason) {
        Throwable base = checkIngress(who, reason);
        if (base != null) {
            return base;
        }
        if (update == null || update.isEmpty()) {
            return new IllegalArgumentException("update has no fields set");
        }
        if (!ConfigRole.FIRM_ADMIN.isSatisfiedBy(who, firmId)
                && !ConfigRole.VENUE_OPERATOR.isSatisfiedBy(who)) {
            return forbidden("update firm " + firmId);
        }
        return firms.containsKey(firmId) ? null
                : new IllegalArgumentException("unknown firm: " + firmId);
    }

    /// Validate a `suspendFirm` request at ingress.
    ///
    /// @param firmId target firm
    /// @param who    principal
    /// @param reason audit reason
    /// @return null if valid
    public @Nullable Throwable validateSuspendFirm(final int firmId,
                                                   final Principal who, final String reason) {
        Throwable base = checkIngress(who, reason);
        if (base != null) {
            return base;
        }
        if (!ConfigRole.RISK_ADMIN.isSatisfiedBy(who)) {
            return forbidden("suspend firm " + firmId);
        }
        return firms.containsKey(firmId) ? null
                : new IllegalArgumentException("unknown firm: " + firmId);
    }

    /// Validate a `resumeFirm` request at ingress.
    ///
    /// @param firmId target firm
    /// @param who    principal
    /// @param reason audit reason
    /// @return null if valid
    public @Nullable Throwable validateResumeFirm(final int firmId,
                                                  final Principal who, final String reason) {
        Throwable base = checkIngress(who, reason);
        if (base != null) {
            return base;
        }
        if (!ConfigRole.RISK_ADMIN.isSatisfiedBy(who)) {
            return forbidden("resume firm " + firmId);
        }
        return firms.containsKey(firmId) ? null
                : new IllegalArgumentException("unknown firm: " + firmId);
    }

    /// Validate a `createAccount` request at ingress.
    ///
    /// @param request the create request
    /// @param who     principal
    /// @param reason  audit reason
    /// @return null if valid
    public @Nullable Throwable validateCreateAccount(final NewAccountRequest request,
                                                     final Principal who, final String reason) {
        Throwable base = checkIngress(who, reason);
        if (base != null) {
            return base;
        }
        if (!ConfigRole.FIRM_ADMIN.isSatisfiedBy(who, request.firmId())
                && !ConfigRole.VENUE_OPERATOR.isSatisfiedBy(who)) {
            return forbidden("create account " + request.id()
                    + " for firm " + request.firmId());
        }
        if (accounts.containsKey(request.id())) {
            return new IllegalStateException("account already exists: " + request.id());
        }
        if (!firms.containsKey(request.firmId())) {
            return new IllegalArgumentException("unknown firm: " + request.firmId());
        }
        Integer existingTagOwner = accountIdByName.get(request.name());
        if (existingTagOwner != null) {
            return new IllegalStateException(
                    "account name already in use: " + request.name()
                            + " (accountId=" + existingTagOwner + ")");
        }
        return null;
    }

    /// Validate an `updateAccount` request at ingress.
    ///
    /// @param accountId target account
    /// @param update    partial update
    /// @param who       principal
    /// @param reason    audit reason
    /// @return null if valid
    public @Nullable Throwable validateUpdateAccount(final int accountId, final AccountUpdate update,
                                                     final Principal who, final String reason) {
        Throwable base = checkIngress(who, reason);
        if (base != null) {
            return base;
        }
        if (update == null || update.isEmpty()) {
            return new IllegalArgumentException("update has no fields set");
        }
        Account existing = accounts.get(accountId);
        if (existing == null) {
            return new IllegalArgumentException("unknown account: " + accountId);
        }
        if (existing.closed()) {
            return new IllegalStateException("account is closed: " + accountId);
        }
        if (!ConfigRole.FIRM_ADMIN.isSatisfiedBy(who, existing.firmId())
                && !ConfigRole.VENUE_OPERATOR.isSatisfiedBy(who)) {
            return forbidden("update account " + accountId);
        }
        if (update.touchesRiskFields() && !ConfigRole.RISK_ADMIN.isSatisfiedBy(who)) {
            return forbidden("update risk fields on account " + accountId
                    + " (requires RISK_ADMIN)");
        }
        return accountNameProblem(accountId, update, existing);
    }

    /// The problem with an account update's new name: another account already has it.
    private @Nullable Throwable accountNameProblem(final int accountId, final AccountUpdate update,
                                                   final Account existing) {
        String name = update.name();
        if (name == null || name.equals(existing.name())) {
            return null;
        }
        Integer collidingOwner = accountIdByName.get(name);
        if (collidingOwner != null && collidingOwner != accountId) {
            return new IllegalStateException("account name already in use: " + name);
        }
        return null;
    }

    /// Validate a `closeAccount` request at ingress.
    ///
    /// @param accountId target account
    /// @param who       principal
    /// @param reason    audit reason
    /// @return null if valid
    public @Nullable Throwable validateCloseAccount(final int accountId,
                                                    final Principal who, final String reason) {
        Throwable base = checkIngress(who, reason);
        if (base != null) {
            return base;
        }
        Account existing = accounts.get(accountId);
        if (existing == null) {
            return new IllegalArgumentException("unknown account: " + accountId);
        }
        if (!ConfigRole.FIRM_ADMIN.isSatisfiedBy(who, existing.firmId())
                && !ConfigRole.VENUE_OPERATOR.isSatisfiedBy(who)) {
            return forbidden("close account " + accountId);
        }
        return null;
    }

    /// Validate an `addSession` request at ingress.
    ///
    /// @param request the create request
    /// @param who     principal
    /// @param reason  audit reason
    /// @return null if valid
    public @Nullable Throwable validateAddSession(final NewSessionRequest request,
                                                  final Principal who, final String reason) {
        Throwable base = checkIngress(who, reason);
        if (base != null) {
            return base;
        }
        if (!ConfigRole.FIRM_ADMIN.isSatisfiedBy(who, request.firmId())
                && !ConfigRole.VENUE_OPERATOR.isSatisfiedBy(who)) {
            return forbidden("add session " + request.targetCompId()
                    + " for firm " + request.firmId());
        }
        if (!firms.containsKey(request.firmId())) {
            return new IllegalArgumentException("unknown firm: " + request.firmId());
        }
        String key = sessionKey(request.senderCompId(), request.targetCompId());
        Session existing = sessions.get(key);
        if (existing != null && !existing.removed()) {
            return new IllegalStateException("session already exists: " + key);
        }
        if (reservedClientCompIds.test(request.targetCompId())) {
            return new IllegalStateException("client CompID " + request.targetCompId() + " is a FIXP session's; "
                    + "a session added at runtime is FIX and may not share it (Feature 042 SET-1)");
        }
        return gatewayProblem(request);
    }

    /// T-0522 (ADR 057, section 5): a session's gateway must be one of the venue's, and a client
    /// CompID's gateway never changes, its removed sessions included: a client moves to another
    /// gateway only with a new CompID.
    private @Nullable Throwable gatewayProblem(final NewSessionRequest request) {
        if (request.gateway() > gatewayCount) {
            return new IllegalArgumentException("session " + request.targetCompId() + " names gateway "
                    + request.gateway() + "; the venue has " + gatewayCount + " (market.session.gateways)");
        }
        for (final Session other : sessions.values()) {
            if (other.targetCompId().equals(request.targetCompId()) && other.gateway() != request.gateway()) {
                return movedGateway(request, other.gateway(), other.removed());
            }
        }
        Integer removed = removedGateways.get(request.targetCompId());
        if (removed != null && removed != request.gateway()) {
            return movedGateway(request, removed, true);
        }
        return null;
    }

    private static Throwable movedGateway(final NewSessionRequest request, final int gateway, final boolean removed) {
        return new IllegalStateException("client CompID " + request.targetCompId() + " is gateway " + gateway
                + "'s" + (removed ? " (a removed session)" : "")
                + ", and a CompID's gateway never changes: use a new CompID to move it (ADR 057)");
    }

    @Override
    public void noteRemovedGateway(final String clientCompId, final int gateway) {
        removedGateways.put(clientCompId, Math.max(1, gateway));
    }

    /// T-0522 (ADR 057, section 5): sets the number of gateways, the highest gateway a session
    /// added at runtime may name (1 until set).
    ///
    /// @param count the number of gateways, at least 1
    public void setGatewayCount(final int count) {
        this.gatewayCount = Math.max(1, count);
    }

    @Override
    public int gatewayCount() {
        return gatewayCount;
    }

    /// T-0439 (Feature 042 Rule SET-1): sets the client CompIDs a session added at runtime may not
    /// take: the configured FIXP sessions', removed or not, whose sinks stay routable by CompID.
    ///
    /// @param reserved whether a client CompID is reserved
    public void setReservedClientCompIds(final Predicate<String> reserved) {
        this.reservedClientCompIds = reserved;
    }

    /// Validate an `updateSession` request at ingress.
    ///
    /// @param senderCompId acceptor CompID
    /// @param targetCompId client CompID
    /// @param update       partial update
    /// @param who          principal
    /// @param reason       audit reason
    /// @return null if valid
    public @Nullable Throwable validateUpdateSession(final String senderCompId, final String targetCompId,
                                                     final SessionUpdate update,
                                                     final Principal who, final String reason) {
        Throwable base = checkIngress(who, reason);
        if (base != null) {
            return base;
        }
        Throwable ids = compIdProblem(senderCompId, targetCompId);
        if (ids != null) {
            return ids;
        }
        if (update == null || update.isEmpty()) {
            return new IllegalArgumentException("update has no fields set");
        }
        String key = sessionKey(senderCompId, targetCompId);
        Session existing = sessions.get(key);
        if (existing == null) {
            return new IllegalArgumentException("unknown session: " + key);
        }
        if (existing.removed()) {
            return new IllegalStateException("session is removed: " + key);
        }
        if (!ConfigRole.FIRM_ADMIN.isSatisfiedBy(who, existing.firmId())
                && !ConfigRole.VENUE_OPERATOR.isSatisfiedBy(who)) {
            return forbidden("update session " + key);
        }
        return null;
    }

    /// Validate a `removeSession` request at ingress.
    ///
    /// @param senderCompId acceptor CompID
    /// @param targetCompId client CompID
    /// @param who          principal
    /// @param reason       audit reason
    /// @return null if valid
    public @Nullable Throwable validateRemoveSession(final String senderCompId, final String targetCompId,
                                                     final Principal who, final String reason) {
        Throwable base = checkIngress(who, reason);
        if (base != null) {
            return base;
        }
        Throwable ids = compIdProblem(senderCompId, targetCompId);
        if (ids != null) {
            return ids;
        }
        String key = sessionKey(senderCompId, targetCompId);
        Session existing = sessions.get(key);
        if (existing == null) {
            return new IllegalArgumentException("unknown session: " + key);
        }
        if (!ConfigRole.FIRM_ADMIN.isSatisfiedBy(who, existing.firmId())
                && !ConfigRole.VENUE_OPERATOR.isSatisfiedBy(who)) {
            return forbidden("remove session " + key);
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Entity builders — pure functions that turn a request + timestamp
    // into an entity. Public so `CommandLogMembershipService` can build
    // once, broadcast, then apply via `applyXxx*` without duplicating
    // the state-transition rules.
    // ------------------------------------------------------------------

    /// Build a `Firm` record from a creation request using the given
    /// timestamp for both `createdAtNanos` and `updatedAtNanos`.
    ///
    /// @param request the create request
    /// @param nowNanos creation timestamp
    /// @return the `Firm` to apply
    public static Firm buildFirm(final NewFirmRequest request, final long nowNanos) {
        return new Firm(request.id(), request.name(),
                request.smpEnabled(), false, nowNanos, nowNanos);
    }

    /// Apply a `FirmUpdate` to an existing firm, returning the post-state.
    ///
    /// @param existing   pre-update firm
    /// @param update     partial-update DTO
    /// @param nowNanos   mutation timestamp
    /// @return post-update firm
    public static Firm applyUpdate(final Firm existing, final FirmUpdate update, final long nowNanos) {
        String newName = update.name() != null ? update.name() : existing.name();
        boolean newSmp = update.smpEnabled() != null
                ? update.smpEnabled() : existing.smpEnabled();
        return new Firm(existing.id(), newName, newSmp,
                existing.suspended(), existing.createdAtNanos(), nowNanos);
    }

    /// Build an `Account` record from a creation request.
    ///
    /// @param request the create request
    /// @param nowNanos creation timestamp
    /// @return the `Account` to apply
    public static Account buildAccount(final NewAccountRequest request, final long nowNanos) {
        return new Account(request.id(), request.firmId(), request.name(), false,
                request.maxOrderNotional(), request.maxOpenExposure(),
                request.maxNetLongPosition(), request.maxNetShortPosition(),
                request.maxGrossPosition(),
                request.maxDailyQty(), request.maxDailyNotional(),
                nowNanos, nowNanos);
    }

    /// Apply an `AccountUpdate` to an existing account, returning the
    /// post-state.
    ///
    /// @param existing  pre-update account
    /// @param update    partial-update DTO
    /// @param nowNanos  mutation timestamp
    /// @return post-update account
    public static Account applyUpdate(final Account existing, final AccountUpdate update, final long nowNanos) {
        return new Account(
                existing.id(), existing.firmId(),
                update.name() != null ? update.name() : existing.name(),
                existing.closed(),
                update.maxOrderNotional()    != null ? update.maxOrderNotional()    : existing.maxOrderNotional(),
                update.maxOpenExposure()     != null ? update.maxOpenExposure()     : existing.maxOpenExposure(),
                update.maxNetLongPosition()  != null ? update.maxNetLongPosition()  : existing.maxNetLongPosition(),
                update.maxNetShortPosition() != null ? update.maxNetShortPosition() : existing.maxNetShortPosition(),
                update.maxGrossPosition()    != null ? update.maxGrossPosition()    : existing.maxGrossPosition(),
                update.maxDailyQty()         != null ? update.maxDailyQty()         : existing.maxDailyQty(),
                update.maxDailyNotional()    != null ? update.maxDailyNotional()    : existing.maxDailyNotional(),
                existing.createdAtNanos(), nowNanos);
    }

    /// Build a `Session` record from a creation request. T-0439: a session added at run time is a FIX
    /// session; the FIXP acceptor's sessions are those configured at start-up (Feature 042 Rule SET-1).
    ///
    /// @param request the create request
    /// @param nowNanos creation timestamp
    /// @return the `Session` to apply
    public static Session buildSession(final NewSessionRequest request, final long nowNanos) {
        return new Session(
                request.targetCompId(), request.senderCompId(),
                request.firmId(), request.sessionType(),
                request.allowedInstrumentIds(), request.cancelOnDisconnect(),
                false, nowNanos, nowNanos, request.rfqRole(), request.rfqCancelOnDisconnect(),
                SessionProtocol.FIX, request.gateway());
    }

    /// Apply a `SessionUpdate` to an existing session, returning the
    /// post-state.
    ///
    /// @param existing   pre-update session
    /// @param update     partial-update DTO
    /// @param nowNanos   mutation timestamp
    /// @return post-update session
    public static Session applyUpdate(final Session existing, final SessionUpdate update, final long nowNanos) {
        return new Session(
                existing.targetCompId(), existing.senderCompId(),
                existing.firmId(), existing.sessionType(),
                update.allowedInstrumentIds() != null
                        ? update.allowedInstrumentIds() : existing.allowedInstrumentIds(),
                update.cancelOnDisconnect() != null
                        ? update.cancelOnDisconnect() : existing.cancelOnDisconnect(),
                existing.removed(),
                existing.createdAtNanos(), nowNanos,
                update.rfqRole() != null ? update.rfqRole() : existing.rfqRole(),
                update.rfqCancelOnDisconnect() != null
                        ? update.rfqCancelOnDisconnect() : existing.rfqCancelOnDisconnect(),
                // T-0439: a session's protocol is configuration, never changed at run time.
                existing.protocol(),
                // T-0522 (ADR 057, section 5): nor its gateway.
                existing.gateway());
    }

    // ------------------------------------------------------------------
    // internals
    // ------------------------------------------------------------------

    /// Returns the write-lock monitor. Wrappers may synchronize on this to
    /// serialize broadcast ordering with local application.
    ///
    /// @return the monitor object guarding mutations
    public Object writeLock() {
        return writeLock;
    }

    private static @Nullable Throwable checkIngress(final Principal who, final String reason) {
        if (who == null) {
            return new IllegalArgumentException("principal is required");
        }
        if (reason == null || reason.isBlank()) {
            return new IllegalArgumentException(
                    "reason is mandatory for membership mutations");
        }
        return null;
    }

    private static @Nullable Throwable compIdProblem(final String senderCompId, final String targetCompId) {
        if (senderCompId == null || senderCompId.isBlank()) {
            return new IllegalArgumentException("senderCompId is required");
        }
        if (targetCompId == null || targetCompId.isBlank()) {
            return new IllegalArgumentException("targetCompId is required");
        }
        return null;
    }

    private static IllegalStateException forbidden(final String operation) {
        return new IllegalStateException(
                "principal lacks required role to " + operation);
    }

    private long now() {
        return venueClock.nanos();
    }

    private static void safeNotify(final Runnable notify) {
        try {
            notify.run();
        } catch (final Throwable t) {
            LOG.warn("membership.listener.error", t);
        }
    }
}
