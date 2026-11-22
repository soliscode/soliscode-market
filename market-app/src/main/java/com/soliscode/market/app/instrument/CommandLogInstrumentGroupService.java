/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.instrument;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.ChangeSource;
import com.soliscode.market.api.GroupUpdate;
import com.soliscode.market.api.InstrumentGroup;
import com.soliscode.market.api.InstrumentGroupCatalog;
import com.soliscode.market.api.InstrumentGroupService;
import com.soliscode.market.api.NewGroupRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueClockAware;
import com.soliscode.market.refdata.InMemoryInstrumentGroupService;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/// Topology B/C primary-side `InstrumentGroupService`. Wraps an
/// `InMemoryInstrumentGroupService` for reads + apply + listeners, and layers
/// on Jackson-based entity serialization plus `AdminBroadcastChannel` publish.
///
/// Mirrors `CommandLogInstrumentService` shape: each write method validates
/// at ingress, serializes the post-state entity (or pre-state for delete) to
/// JSON, publishes an `AdminBroadcastFrame` with a single `ENTITY_JSON` entry,
/// and then calls the inner's bypass-validation `applyGroup*` hook to apply
/// locally and fire listeners. Relay processes run an
/// `InstrumentGroupBroadcastTailer` that decodes the same record and calls the
/// same apply hooks on their own local `InMemoryInstrumentGroupService`.
///
/// Thread safety: mutations serialize on the inner's write lock so the
/// broadcast order matches the apply order. Reads delegate directly and
/// are lock-free.
public final class CommandLogInstrumentGroupService implements VenueClockAware, InstrumentGroupService {

    private static final Logger LOG =
            LoggerFactory.getLogger(CommandLogInstrumentGroupService.class);

    private final InMemoryInstrumentGroupService inner;
    private final AdminBroadcastChannel broadcast;
    private final ObjectMapper mapper;
    private final AtomicLong correlationIdCounter = new AtomicLong();

    /// T-0218: the venue clock; see [#setVenueClock].
    private volatile VenueClock venueClock = VenueClock.SYSTEM;

    /// Creates a primary-side service.
    ///
    /// @param innerArg     the local in-memory implementation
    /// @param broadcastArg the channel that propagates mutations to other processes
    /// @param mapperArg    Jackson mapper for entity serialization
    public CommandLogInstrumentGroupService(final InMemoryInstrumentGroupService innerArg,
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

    @Override public Optional<InstrumentGroup>   findGroup(final String groupId)  { return inner.findGroup(groupId); }
    @Override public Collection<InstrumentGroup> allGroups()                 { return inner.allGroups(); }
    @Override public Set<Integer>                instrumentsInGroup(final String g) {
        return inner.instrumentsInGroup(g);
    }
    @Override public InstrumentGroupCatalog      catalog()                   { return inner.catalog(); }

    // ------------------------------------------------------------------
    // Writes
    // ------------------------------------------------------------------

    @Override
    public CompletableFuture<InstrumentGroup> createGroup(final NewGroupRequest request,
                                                           final Principal who, final String reason) {
        Throwable ingress = inner.validateCreateGroup(request, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (inner.writeLock()) {
            if (inner.findGroup(request.groupId()).isPresent()) {
                return CompletableFuture.failedFuture(new IllegalArgumentException(
                        "DUPLICATE_GROUP_ID: " + request.groupId()));
            }
            InstrumentGroup group = InMemoryInstrumentGroupService.buildGroup(request, now());
            publishEntity(AdminCommandType.CREATE_INSTRUMENT_GROUP, group, who, reason);
            inner.applyGroupCreated(group, who, ChangeSource.REST);
            return CompletableFuture.completedFuture(group);
        }
    }

    @Override
    public CompletableFuture<InstrumentGroup> updateGroup(final String groupId, final GroupUpdate update,
                                                           final Principal who, final String reason) {
        Throwable ingress = inner.validateUpdateGroup(groupId, update, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (inner.writeLock()) {
            InstrumentGroup existing = inner.findGroup(groupId).orElse(null);
            if (existing == null) {
                return CompletableFuture.failedFuture(new IllegalArgumentException(
                        "UNKNOWN_GROUP_ID: " + groupId));
            }
            if (InstrumentGroup.DEFAULT_GROUP_ID.equals(groupId)) {
                return CompletableFuture.failedFuture(new IllegalArgumentException(
                        "IMMUTABLE_GROUP: cannot mutate DEFAULT group"));
            }
            InstrumentGroup post = InMemoryInstrumentGroupService.applyUpdateFields(
                    existing, update, now());
            publishEntity(AdminCommandType.UPDATE_INSTRUMENT_GROUP, post, who, reason);
            inner.applyGroupUpdated(existing, post, who, ChangeSource.REST);
            return CompletableFuture.completedFuture(post);
        }
    }

    @Override
    public CompletableFuture<Void> deleteGroup(final String groupId, final Principal who, final String reason) {
        Throwable ingress = inner.validateDeleteGroup(groupId, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (inner.writeLock()) {
            InstrumentGroup existing = inner.findGroup(groupId).orElse(null);
            if (existing == null) {
                return CompletableFuture.failedFuture(new IllegalArgumentException(
                        "UNKNOWN_GROUP_ID: " + groupId));
            }
            if (InstrumentGroup.DEFAULT_GROUP_ID.equals(groupId)) {
                return CompletableFuture.failedFuture(new IllegalArgumentException(
                        "IMMUTABLE_GROUP: cannot delete DEFAULT group"));
            }
            Set<Integer> assigned = inner.instrumentsInGroup(groupId);
            if (!assigned.isEmpty()) {
                return CompletableFuture.failedFuture(new IllegalArgumentException(
                        "GROUP_NOT_EMPTY: " + groupId + " has " + assigned.size()
                                + " assigned instrument(s)"));
            }
            publishEntity(AdminCommandType.DELETE_INSTRUMENT_GROUP, existing, who, reason);
            inner.applyGroupDeleted(existing, who, ChangeSource.REST);
            return CompletableFuture.completedFuture(null);
        }
    }

    // ------------------------------------------------------------------
    // Listeners — pass through
    // ------------------------------------------------------------------

    @Override public void onGroupCreated(final GroupCreatedListener l) { inner.onGroupCreated(l); }
    @Override public void onGroupUpdated(final GroupUpdatedListener l) { inner.onGroupUpdated(l); }
    @Override public void onGroupDeleted(final GroupDeletedListener l) { inner.onGroupDeleted(l); }

    // ------------------------------------------------------------------
    // Internals
    // ------------------------------------------------------------------

    private void publishEntity(final AdminCommandType commandType, final InstrumentGroup entity,
                                final Principal principal, final String reason) {
        String json;
        try {
            json = mapper.writeValueAsString(entity);
        } catch (final JacksonException ex) {
            throw new IllegalStateException("failed to serialize group for broadcast", ex);
        }
        AdminBroadcastFrame.Entry entry = new AdminBroadcastFrame.Entry(
                entity.groupId(),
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
            LOG.debug("instrument-group.broadcast.publish commandType={} corr={} groupId={}",
                    commandType, correlationId, entity.groupId());
        }
    }

    private long now() {
        return venueClock.nanos();
    }
}
