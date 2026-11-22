/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.membership;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.AccountUpdate;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.FirmUpdate;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.NewAccountRequest;
import com.soliscode.market.api.NewFirmRequest;
import com.soliscode.market.api.NewSessionRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionUpdate;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueClockAware;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/// Topology B/C primary-side `MembershipService`. Wraps an
/// `InMemoryMembershipService` for reads + apply + listeners, and layers on
/// Jackson-based entity serialization plus `AdminBroadcastChannel` publish.
///
/// Mirrors the Phase 2 `CommandLogSystemConfigService` shape: each write
/// method validates at ingress, serializes the post-state entity to JSON,
/// publishes an `AdminBroadcastFrame` with a single `ENTITY_JSON` entry,
/// and then calls the inner's bypass-validation `apply*` hook to apply
/// locally and fire listeners. Relay processes run a
/// `MembershipBroadcastTailer` that decodes the same record and calls the
/// same apply hooks on their own local `InMemoryMembershipService`.
///
/// Thread safety: mutations serialize on the inner's write lock so the
/// broadcast order matches the apply order. Reads delegate directly and
/// are lock-free.
public final class CommandLogMembershipService implements VenueClockAware, MembershipService {

    private static final Logger LOG = LoggerFactory.getLogger(CommandLogMembershipService.class);

    private final InMemoryMembershipService inner;
    private final AdminBroadcastChannel broadcast;
    private final ObjectMapper mapper;
    private final AtomicLong correlationIdCounter = new AtomicLong();

    /// T-0218: the venue clock; see [#setVenueClock].
    private volatile VenueClock venueClock = VenueClock.SYSTEM;

    /// Creates a primary-side service backed by the given inner overlay and
    /// broadcast channel.
    ///
    /// @param innerArg     the local `InMemoryMembershipService`
    /// @param broadcastArg the channel that propagates mutations to other
    ///                  processes
    /// @param mapperArg    Jackson mapper for entity serialization
    public CommandLogMembershipService(final InMemoryMembershipService innerArg,
                                       final AdminBroadcastChannel broadcastArg,
                                       final ObjectMapper mapperArg) {
        if (innerArg == null) {
            throw new IllegalArgumentException("inner is required");
        }
        if (broadcastArg == null) {
            throw new IllegalArgumentException("broadcast channel is required");
        }
        if (mapperArg == null) {
            throw new IllegalArgumentException("mapper is required");
        }
        this.inner = innerArg;
        this.broadcast = broadcastArg;
        this.mapper = mapperArg;
    }

    /// T-0218: sets the venue clock this component reads the time of day from (the system clock
    /// until set). Called once by the wiring, before the component is used.
    ///
    /// @param venueClockArg the venue clock
    @Override
    public void setVenueClock(final VenueClock venueClockArg) {
        this.venueClock = venueClockArg;
    }

    // ------------------------------------------------------------------
    // Reads — pass through
    // ------------------------------------------------------------------

    @Override public Optional<Firm>       findFirm(final int firmId)             { return inner.findFirm(firmId); }
    @Override public Collection<Firm>     allFirms()                       { return inner.allFirms(); }
    @Override public Optional<Account>    findAccount(final int accountId) {
        return inner.findAccount(accountId);
    }
    @Override public Collection<Account>  allAccounts()                    { return inner.allAccounts(); }
    @Override public int                  resolveAccountId(final String tag)     { return inner.resolveAccountId(tag); }
    @Override
    public Optional<Session> findSession(final String senderCompId, final String targetCompId) {
        return inner.findSession(senderCompId, targetCompId);
    }
    @Override public Collection<Session>  allSessions()                    { return inner.allSessions(); }

    // ------------------------------------------------------------------
    // Firm writes
    // ------------------------------------------------------------------

    @Override
    public CompletableFuture<Firm> createFirm(final NewFirmRequest request,
                                              final Principal who, final String reason) {
        Throwable ingress = inner.validateCreateFirm(request, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (inner.writeLock()) {
            Firm firm = InMemoryMembershipService.buildFirm(request, now());
            publishEntity(AdminCommandType.CREATE_FIRM, firm.id(), firm, who, reason);
            inner.applyFirmCreated(firm, who);
            return CompletableFuture.completedFuture(firm);
        }
    }

    @Override
    public CompletableFuture<Firm> updateFirm(final int firmId, final FirmUpdate update,
                                              final Principal who, final String reason) {
        Throwable ingress = inner.validateUpdateFirm(firmId, update, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (inner.writeLock()) {
            Firm existing = inner.findFirm(firmId).orElseThrow(
                    () -> new IllegalStateException("firm vanished: " + firmId));
            Firm post = InMemoryMembershipService.applyUpdate(existing, update, now());
            publishEntity(AdminCommandType.UPDATE_FIRM, post.id(), post, who, reason);
            inner.applyFirmUpdated(existing, post, who);
            return CompletableFuture.completedFuture(post);
        }
    }

    @Override
    public CompletableFuture<Void> suspendFirm(final int firmId, final Principal who, final String reason) {
        Throwable ingress = inner.validateSuspendFirm(firmId, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (inner.writeLock()) {
            Firm existing = inner.findFirm(firmId).orElseThrow(
                    () -> new IllegalStateException("firm vanished: " + firmId));
            if (existing.suspended()) {
                return CompletableFuture.completedFuture(null);
            }
            Firm post = existing.withSuspended(now());
            publishEntity(AdminCommandType.SUSPEND_FIRM, post.id(), post, who, reason);
            inner.applyFirmSuspended(post, who, reason);
            return CompletableFuture.completedFuture(null);
        }
    }

    @Override
    public CompletableFuture<Void> resumeFirm(final int firmId, final Principal who, final String reason) {
        Throwable ingress = inner.validateResumeFirm(firmId, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (inner.writeLock()) {
            Firm existing = inner.findFirm(firmId).orElseThrow(
                    () -> new IllegalStateException("firm vanished: " + firmId));
            if (!existing.suspended()) {
                return CompletableFuture.completedFuture(null);
            }
            Firm post = existing.withResumed(now());
            publishEntity(AdminCommandType.RESUME_FIRM, post.id(), post, who, reason);
            inner.applyFirmResumed(post, who, reason);
            return CompletableFuture.completedFuture(null);
        }
    }

    // ------------------------------------------------------------------
    // Account writes
    // ------------------------------------------------------------------

    @Override
    public CompletableFuture<Account> createAccount(final NewAccountRequest request,
                                                    final Principal who, final String reason) {
        Throwable ingress = inner.validateCreateAccount(request, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (inner.writeLock()) {
            Account account = InMemoryMembershipService.buildAccount(request, now());
            publishEntity(AdminCommandType.CREATE_ACCOUNT, account.id(), account, who, reason);
            inner.applyAccountCreated(account, who);
            return CompletableFuture.completedFuture(account);
        }
    }

    @Override
    public CompletableFuture<Account> updateAccount(final int accountId, final AccountUpdate update,
                                                    final Principal who, final String reason) {
        Throwable ingress = inner.validateUpdateAccount(accountId, update, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (inner.writeLock()) {
            Account existing = inner.findAccount(accountId).orElseThrow(
                    () -> new IllegalStateException("account vanished: " + accountId));
            Account post = InMemoryMembershipService.applyUpdate(existing, update, now());
            publishEntity(AdminCommandType.UPDATE_ACCOUNT, post.id(), post, who, reason);
            inner.applyAccountUpdated(existing, post, who);
            return CompletableFuture.completedFuture(post);
        }
    }

    @Override
    public CompletableFuture<Void> closeAccount(final int accountId, final Principal who, final String reason) {
        Throwable ingress = inner.validateCloseAccount(accountId, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (inner.writeLock()) {
            Account existing = inner.findAccount(accountId).orElseThrow(
                    () -> new IllegalStateException("account vanished: " + accountId));
            if (existing.closed()) {
                return CompletableFuture.completedFuture(null);
            }
            Account post = existing.withClosed(now());
            publishEntity(AdminCommandType.CLOSE_ACCOUNT, post.id(), post, who, reason);
            inner.applyAccountClosed(post, who, reason);
            return CompletableFuture.completedFuture(null);
        }
    }

    // ------------------------------------------------------------------
    // Session writes
    // ------------------------------------------------------------------

    @Override
    public CompletableFuture<Session> addSession(final NewSessionRequest request,
                                                 final Principal who, final String reason) {
        Throwable ingress = inner.validateAddSession(request, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (inner.writeLock()) {
            Session session = InMemoryMembershipService.buildSession(request, now());
            publishEntity(AdminCommandType.ADD_SESSION,
                    session.targetCompId(), session, who, reason);
            inner.applySessionAdded(session, who);
            return CompletableFuture.completedFuture(session);
        }
    }

    @Override
    public CompletableFuture<Session> updateSession(final String senderCompId, final String targetCompId,
                                                    final SessionUpdate update,
                                                    final Principal who, final String reason) {
        Throwable ingress = inner.validateUpdateSession(senderCompId, targetCompId, update, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (inner.writeLock()) {
            String key = InMemoryMembershipService.sessionKey(senderCompId, targetCompId);
            Session existing = inner.findSession(senderCompId, targetCompId).orElseThrow(
                    () -> new IllegalStateException("session vanished: " + key));
            Session post = InMemoryMembershipService.applyUpdate(existing, update, now());
            publishEntity(AdminCommandType.UPDATE_SESSION, key, post, who, reason);
            inner.applySessionUpdated(existing, post, who);
            return CompletableFuture.completedFuture(post);
        }
    }

    @Override
    public CompletableFuture<Void> removeSession(final String senderCompId, final String targetCompId,
                                                 final Principal who, final String reason) {
        Throwable ingress = inner.validateRemoveSession(senderCompId, targetCompId, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (inner.writeLock()) {
            String key = InMemoryMembershipService.sessionKey(senderCompId, targetCompId);
            Session existing = inner.findSession(senderCompId, targetCompId).orElseThrow(
                    () -> new IllegalStateException("session vanished: " + key));
            if (existing.removed()) {
                return CompletableFuture.completedFuture(null);
            }
            Session post = existing.withRemoved(now());
            publishEntity(AdminCommandType.REMOVE_SESSION, key, post, who, reason);
            inner.applySessionRemoved(post, who, reason);
            return CompletableFuture.completedFuture(null);
        }
    }

    // ------------------------------------------------------------------
    // Listeners — pass through
    // ------------------------------------------------------------------

    @Override public void onFirmCreated(final FirmCreatedListener l)       { inner.onFirmCreated(l); }
    @Override public void onFirmUpdated(final FirmUpdatedListener l)       { inner.onFirmUpdated(l); }
    @Override public void onFirmSuspended(final FirmSuspendedListener l)   { inner.onFirmSuspended(l); }
    @Override public void onFirmResumed(final FirmResumedListener l)       { inner.onFirmResumed(l); }
    @Override public void onAccountCreated(final AccountCreatedListener l) { inner.onAccountCreated(l); }
    @Override public void onAccountUpdated(final AccountUpdatedListener l) { inner.onAccountUpdated(l); }
    @Override public void onAccountClosed(final AccountClosedListener l)   { inner.onAccountClosed(l); }
    @Override public void onSessionAdded(final SessionAddedListener l)     { inner.onSessionAdded(l); }
    @Override public void onSessionUpdated(final SessionUpdatedListener l) { inner.onSessionUpdated(l); }
    @Override public void onSessionRemoved(final SessionRemovedListener l) { inner.onSessionRemoved(l); }

    // ------------------------------------------------------------------
    // internals
    // ------------------------------------------------------------------

    private void publishEntity(final AdminCommandType commandType, final int entityId,
                               final Object entity, final Principal principal, final String reason) {
        publishEntity(commandType, Integer.toString(entityId), entity, principal, reason);
    }

    private void publishEntity(final AdminCommandType commandType, final String entityKey,
                               final Object entity, final Principal principal, final String reason) {
        String json;
        try {
            json = mapper.writeValueAsString(entity);
        } catch (final JacksonException ex) {
            throw new IllegalStateException(
                    "failed to serialize entity for broadcast", ex);
        }
        AdminBroadcastFrame.Entry entry = new AdminBroadcastFrame.Entry(
                entityKey,
                AdminBroadcastFrame.TypeTag.ENTITY_JSON,
                AdminBroadcastFrame.encodeEntityJson(json));
        long correlationId = correlationIdCounter.incrementAndGet();
        long wallClockNanos = venueClock.nanos();
        byte[] scratch = new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];
        int len = AdminBroadcastFrame.encode(
                scratch,
                (byte) commandType.wireValue(),
                correlationId,
                wallClockNanos,
                principal.name(),
                new ArrayList<>(principal.roles()),
                reason,
                List.of(entry));
        broadcast.publish(scratch, 0, len);
        if (LOG.isDebugEnabled()) {
            LOG.debug("membership.broadcast.publish commandType={} corr={} key={}",
                    commandType, correlationId, entityKey);
        }
    }

    private long now() {
        return venueClock.nanos();
    }
}
