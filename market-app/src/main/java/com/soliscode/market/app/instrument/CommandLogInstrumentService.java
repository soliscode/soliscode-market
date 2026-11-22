/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.instrument;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.InstrumentUpdate;
import com.soliscode.market.api.NewInstrumentRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SecurityIdSource;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueClockAware;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/// Topology B/C primary-side `InstrumentService`. Wraps an
/// `InMemoryInstrumentService` for reads + apply + listeners, and layers on
/// Jackson-based entity serialization plus `AdminBroadcastChannel` publish.
///
/// Mirrors the `CommandLogMembershipService` shape: each write method
/// validates at ingress, serializes the post-state entity to JSON, publishes
/// an `AdminBroadcastFrame` with a single `ENTITY_JSON` entry, and then calls
/// the inner's bypass-validation `apply*` hook to apply locally and fire
/// listeners. Relay processes run an `InstrumentBroadcastTailer` that decodes
/// the same record and calls the same apply hooks on their own local
/// `InMemoryInstrumentService`.
///
/// Thread safety: mutations serialize on the inner's write lock so the
/// broadcast order matches the apply order. Reads delegate directly and
/// are lock-free.
public final class CommandLogInstrumentService implements VenueClockAware, InstrumentService {

    private static final Logger LOG = LoggerFactory.getLogger(CommandLogInstrumentService.class);

    private final InMemoryInstrumentService inner;
    private final AdminBroadcastChannel broadcast;
    private final ObjectMapper mapper;
    private final AtomicLong correlationIdCounter = new AtomicLong();

    /// T-0218: the venue clock; see [#setVenueClock].
    private volatile VenueClock venueClock = VenueClock.SYSTEM;

    /// Creates a primary-side service backed by the given inner overlay and
    /// broadcast channel.
    ///
    /// @param innerArg     the local `InMemoryInstrumentService`
    /// @param broadcastArg the channel that propagates mutations to other processes
    /// @param mapperArg    Jackson mapper for entity serialization
    public CommandLogInstrumentService(final InMemoryInstrumentService innerArg,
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

    @Override public Optional<Instrument>   findInstrument(final int id)           { return inner.findInstrument(id); }
    @Override public Optional<Instrument>   findInstrumentBySymbol(final String s) {
        return inner.findInstrumentBySymbol(s);
    }
    @Override public Collection<Instrument> allInstruments()                 { return inner.allInstruments(); }
    @Override public Optional<Instrument>   findInstrumentBySecurityId(final SecurityIdSource source,
                                                                      final String id) {
        return inner.findInstrumentBySecurityId(source, id);
    }
    @Override public int                    resolveInstrumentId(final String s) {
        return inner.resolveInstrumentId(s);
    }

    // ------------------------------------------------------------------
    // Writes
    // ------------------------------------------------------------------

    @Override
    public CompletableFuture<Instrument> createInstrument(final NewInstrumentRequest request,
                                                          final Principal who, final String reason) {
        Throwable ingress = inner.validateCreateInstrument(request, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (inner.writeLock()) {
            Instrument instrument = InMemoryInstrumentService.buildInstrument(request, now());
            publishEntity(AdminCommandType.CREATE_INSTRUMENT, instrument.id(), instrument, who, reason);
            inner.applyInstrumentCreated(instrument, who);
            return CompletableFuture.completedFuture(instrument);
        }
    }

    @Override
    public CompletableFuture<Instrument> updateInstrument(final int instrumentId, final InstrumentUpdate update,
                                                          final Principal who, final String reason) {
        Throwable ingress = inner.validateUpdateInstrument(instrumentId, update, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (inner.writeLock()) {
            Instrument existing = inner.findInstrument(instrumentId).orElseThrow(
                    () -> new IllegalStateException("instrument vanished: " + instrumentId));
            Instrument post = InMemoryInstrumentService.applyUpdate(existing, update, now());
            publishEntity(AdminCommandType.UPDATE_INSTRUMENT, post.id(), post, who, reason);
            inner.applyInstrumentUpdated(existing, post, who);
            return CompletableFuture.completedFuture(post);
        }
    }

    @Override
    public CompletableFuture<Void> haltInstrument(final int instrumentId,
                                                   final Principal who, final String reason) {
        Throwable ingress = inner.validateHaltInstrument(instrumentId, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (inner.writeLock()) {
            Instrument existing = inner.findInstrument(instrumentId).orElseThrow(
                    () -> new IllegalStateException("instrument vanished: " + instrumentId));
            if (existing.halted()) {
                return CompletableFuture.completedFuture(null);
            }
            Instrument post = existing.withHalted(now());
            publishEntity(AdminCommandType.HALT_INSTRUMENT_SERVICE, post.id(), post, who, reason);
            inner.applyInstrumentHalted(post, who, reason);
            return CompletableFuture.completedFuture(null);
        }
    }

    @Override
    public CompletableFuture<Void> resumeInstrument(final int instrumentId,
                                                     final Principal who, final String reason) {
        Throwable ingress = inner.validateResumeInstrument(instrumentId, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (inner.writeLock()) {
            Instrument existing = inner.findInstrument(instrumentId).orElseThrow(
                    () -> new IllegalStateException("instrument vanished: " + instrumentId));
            if (!existing.halted()) {
                return CompletableFuture.completedFuture(null);
            }
            Instrument post = existing.withResumed(now());
            publishEntity(AdminCommandType.RESUME_INSTRUMENT_SERVICE, post.id(), post, who, reason);
            inner.applyInstrumentResumed(post, who, reason);
            return CompletableFuture.completedFuture(null);
        }
    }

    @Override
    public CompletableFuture<Void> suspendInstrument(final int instrumentId,
                                                      final Principal who, final String reason) {
        Throwable ingress = inner.validateSuspendInstrument(instrumentId, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (inner.writeLock()) {
            Instrument existing = inner.findInstrument(instrumentId).orElseThrow(
                    () -> new IllegalStateException("instrument vanished: " + instrumentId));
            if (existing.suspended()) {
                return CompletableFuture.completedFuture(null);
            }
            Instrument post = existing.withSuspended(now());
            publishEntity(AdminCommandType.SUSPEND_INSTRUMENT_SERVICE, post.id(), post, who, reason);
            inner.applyInstrumentSuspended(post, who, reason);
            return CompletableFuture.completedFuture(null);
        }
    }

    @Override
    public CompletableFuture<Void> unsuspendInstrument(final int instrumentId,
                                                        final Principal who, final String reason) {
        Throwable ingress = inner.validateUnsuspendInstrument(instrumentId, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (inner.writeLock()) {
            Instrument existing = inner.findInstrument(instrumentId).orElseThrow(
                    () -> new IllegalStateException("instrument vanished: " + instrumentId));
            if (!existing.suspended()) {
                return CompletableFuture.completedFuture(null);
            }
            Instrument post = existing.withUnsuspended(now());
            publishEntity(AdminCommandType.UNSUSPEND_INSTRUMENT_SERVICE, post.id(), post, who, reason);
            inner.applyInstrumentUnsuspended(post, who, reason);
            return CompletableFuture.completedFuture(null);
        }
    }

    // ------------------------------------------------------------------
    // Listeners — pass through
    // ------------------------------------------------------------------

    @Override public void onInstrumentCreated(final InstrumentCreatedListener l)       { inner.onInstrumentCreated(l); }
    @Override public void onInstrumentUpdated(final InstrumentUpdatedListener l)       { inner.onInstrumentUpdated(l); }
    @Override public void onInstrumentHalted(final InstrumentHaltedListener l)         { inner.onInstrumentHalted(l); }
    @Override public void onInstrumentResumed(final InstrumentResumedListener l)       { inner.onInstrumentResumed(l); }
    @Override public void onInstrumentSuspended(final InstrumentSuspendedListener l) {
        inner.onInstrumentSuspended(l);
    }
    @Override public void onInstrumentUnsuspended(final InstrumentUnsuspendedListener l) {
        inner.onInstrumentUnsuspended(l);
    }

    // ------------------------------------------------------------------
    // Internals
    // ------------------------------------------------------------------

    private void publishEntity(final AdminCommandType commandType, final int entityId,
                               final Object entity, final Principal principal, final String reason) {
        String json;
        try {
            json = mapper.writeValueAsString(entity);
        } catch (final JacksonException ex) {
            throw new IllegalStateException("failed to serialize entity for broadcast", ex);
        }
        AdminBroadcastFrame.Entry entry = new AdminBroadcastFrame.Entry(
                Integer.toString(entityId),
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
            LOG.debug("instrument.broadcast.publish commandType={} corr={} id={}",
                    commandType, correlationId, entityId);
        }
    }

    private long now() {
        return venueClock.nanos();
    }
}
