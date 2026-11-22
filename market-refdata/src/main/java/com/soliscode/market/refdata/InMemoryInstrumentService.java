/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.refdata;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentConfigOverrides;
import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.InstrumentUpdate;
import com.soliscode.market.api.NewInstrumentRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SecurityIdSource;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueClockAware;

/// In-memory `InstrumentService` implementation.
///
/// Primary implementation for Topology A (single-process, no broadcast) and
/// the shared core used by `CommandLogInstrumentService` on Topology B/C
/// primaries and `InstrumentBroadcastTailer` on relay processes. The
/// broadcast-aware wrappers live in `market-app` where Jackson is on the
/// classpath; this class stays in `market-api` so session-module tests
/// can use it without pulling in Spring / Jackson dependencies.
///
/// **Hot-path contract.** `findInstrument` / `findInstrumentBySymbol` /
/// `resolveInstrumentId` are lock-free concurrent-map lookups safe from any
/// thread. Per-order halt/suspend checks hit `findInstrument` only.
///
/// **Write path.** Full CRUD methods validate ingress, build the post-state
/// entity, apply it to the local maps, and fire listeners — all synchronously
/// on the caller thread. Listeners must be fast and non-blocking.
///
/// **Replay path.** The public `apply*` hooks bypass ingress validation and
/// are used by (a) primary-side `CommandLogInstrumentService` after publishing
/// to the broadcast channel, (b) the relay-side `InstrumentBroadcastTailer`,
/// and (c) YAML startup seeding.
public class InMemoryInstrumentService implements VenueClockAware, InstrumentService {

    private final ConcurrentHashMap<Integer, Instrument> byId     = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Instrument>  bySymbol = new ConcurrentHashMap<>();
    /// Feature 041: by SecurityIDSource and SecurityID ([#securityKey]).
    private final ConcurrentHashMap<String, Instrument>  bySecurityId = new ConcurrentHashMap<>();

    private final List<InstrumentCreatedListener>    createdListeners    = new CopyOnWriteArrayList<>();
    private final List<InstrumentUpdatedListener>    updatedListeners    = new CopyOnWriteArrayList<>();
    private final List<InstrumentHaltedListener>     haltedListeners     = new CopyOnWriteArrayList<>();
    private final List<InstrumentResumedListener>    resumedListeners    = new CopyOnWriteArrayList<>();
    private final List<InstrumentSuspendedListener>  suspendedListeners  = new CopyOnWriteArrayList<>();
    private final List<InstrumentUnsuspendedListener> unsuspendedListeners = new CopyOnWriteArrayList<>();

    private final Object writeLock = new Object();

    /// T-0218: the venue clock; see [#setVenueClock].
    private volatile VenueClock venueClock = VenueClock.SYSTEM;

    /// T-0311: the RFQ dealers-per-request check; see [#setRfqDealerBoundsCheck].
    private volatile @Nullable RfqDealerBoundsCheck dealerBoundsCheck;

    /// Creates an empty service.
    public InMemoryInstrumentService() {}

    /// T-0218: sets the venue clock this component reads the time of day from (the system clock
    /// until set). Called once by the wiring, before the component is used.
    ///
    /// @param venueClockArg the venue clock
    @Override
    public void setVenueClock(final VenueClock venueClockArg) {
        this.venueClock = venueClockArg;
    }

    /// T-0311: sets the check every instrument create and update must pass on the RFQ
    /// dealers-per-request bounds the instrument would resolve to (none until set). Called once by
    /// the wiring, before the service takes changes.
    ///
    /// @param check the check
    public void setRfqDealerBoundsCheck(final RfqDealerBoundsCheck check) {
        this.dealerBoundsCheck = check;
    }

    // ------------------------------------------------------------------
    // Reads
    // ------------------------------------------------------------------

    @Override
    public Optional<Instrument> findInstrument(final int instrumentId) {
        return Optional.ofNullable(byId.get(instrumentId));
    }

    @Override
    public Optional<Instrument> findInstrumentBySymbol(final String symbol) {
        return Optional.ofNullable(bySymbol.get(symbol));
    }

    @Override
    public Optional<Instrument> findInstrumentBySecurityId(final SecurityIdSource source, final String securityId) {
        return Optional.ofNullable(bySecurityId.get(securityKey(source, securityId)));
    }

    @Override
    public Collection<Instrument> allInstruments() {
        return Collections.unmodifiableCollection(new ArrayList<>(byId.values()));
    }

    @Override
    public int resolveInstrumentId(final String symbol) {
        Instrument inst = bySymbol.get(symbol);
        return inst != null ? inst.id() : -1;
    }

    // ------------------------------------------------------------------
    // Writes (Topology A / standalone path)
    // ------------------------------------------------------------------

    @Override
    public CompletableFuture<Instrument> createInstrument(final NewInstrumentRequest request,
                                                          final Principal who, final String reason) {
        Throwable ingress = validateCreateInstrument(request, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (writeLock) {
            Instrument instrument = buildInstrument(request, now());
            applyInstrumentCreated(instrument, who);
            return CompletableFuture.completedFuture(instrument);
        }
    }

    @Override
    public CompletableFuture<Instrument> updateInstrument(final int instrumentId, final InstrumentUpdate update,
                                                          final Principal who, final String reason) {
        Throwable ingress = validateUpdateInstrument(instrumentId, update, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (writeLock) {
            Instrument existing = byId.get(instrumentId);
            if (existing == null) {
                return CompletableFuture.failedFuture(
                        new IllegalArgumentException("unknown instrument: " + instrumentId));
            }
            Instrument post = applyUpdate(existing, update, now());
            applyInstrumentUpdated(existing, post, who);
            return CompletableFuture.completedFuture(post);
        }
    }

    @Override
    public CompletableFuture<Void> haltInstrument(final int instrumentId,
                                                   final Principal who, final String reason) {
        Throwable ingress = validateHaltInstrument(instrumentId, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (writeLock) {
            Instrument existing = byId.get(instrumentId);
            if (existing == null) {
                return CompletableFuture.failedFuture(
                        new IllegalArgumentException("unknown instrument: " + instrumentId));
            }
            if (existing.halted()) {
                return CompletableFuture.completedFuture(null);
            }
            Instrument post = existing.withHalted(now());
            applyInstrumentHalted(post, who, reason);
            return CompletableFuture.completedFuture(null);
        }
    }

    @Override
    public CompletableFuture<Void> resumeInstrument(final int instrumentId,
                                                     final Principal who, final String reason) {
        Throwable ingress = validateResumeInstrument(instrumentId, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (writeLock) {
            Instrument existing = byId.get(instrumentId);
            if (existing == null) {
                return CompletableFuture.failedFuture(
                        new IllegalArgumentException("unknown instrument: " + instrumentId));
            }
            if (!existing.halted()) {
                return CompletableFuture.completedFuture(null);
            }
            Instrument post = existing.withResumed(now());
            applyInstrumentResumed(post, who, reason);
            return CompletableFuture.completedFuture(null);
        }
    }

    @Override
    public CompletableFuture<Void> suspendInstrument(final int instrumentId,
                                                      final Principal who, final String reason) {
        Throwable ingress = validateSuspendInstrument(instrumentId, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (writeLock) {
            Instrument existing = byId.get(instrumentId);
            if (existing == null) {
                return CompletableFuture.failedFuture(
                        new IllegalArgumentException("unknown instrument: " + instrumentId));
            }
            if (existing.suspended()) {
                return CompletableFuture.completedFuture(null);
            }
            Instrument post = existing.withSuspended(now());
            applyInstrumentSuspended(post, who, reason);
            return CompletableFuture.completedFuture(null);
        }
    }

    @Override
    public CompletableFuture<Void> unsuspendInstrument(final int instrumentId,
                                                        final Principal who, final String reason) {
        Throwable ingress = validateUnsuspendInstrument(instrumentId, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (writeLock) {
            Instrument existing = byId.get(instrumentId);
            if (existing == null) {
                return CompletableFuture.failedFuture(
                        new IllegalArgumentException("unknown instrument: " + instrumentId));
            }
            if (!existing.suspended()) {
                return CompletableFuture.completedFuture(null);
            }
            Instrument post = existing.withUnsuspended(now());
            applyInstrumentUnsuspended(post, who, reason);
            return CompletableFuture.completedFuture(null);
        }
    }

    // ------------------------------------------------------------------
    // Listeners
    // ------------------------------------------------------------------

    @Override public void onInstrumentCreated(final InstrumentCreatedListener l)       { createdListeners.add(l); }
    @Override public void onInstrumentUpdated(final InstrumentUpdatedListener l)       { updatedListeners.add(l); }
    @Override public void onInstrumentHalted(final InstrumentHaltedListener l)         { haltedListeners.add(l); }
    @Override public void onInstrumentResumed(final InstrumentResumedListener l)       { resumedListeners.add(l); }
    @Override public void onInstrumentSuspended(final InstrumentSuspendedListener l)   { suspendedListeners.add(l); }
    @Override public void onInstrumentUnsuspended(final InstrumentUnsuspendedListener l) {
        unsuspendedListeners.add(l);
    }

    // ------------------------------------------------------------------
    // Bypass-validation apply hooks (used by CommandLogInstrumentService
    // on the primary side and InstrumentBroadcastTailer on the relay side)
    // ------------------------------------------------------------------

    /// Applies a new instrument creation without ingress validation. Puts the
    /// instrument into both indexes and fires `InstrumentCreatedListener`s.
    ///
    /// @param instrument the new instrument entity
    /// @param by         the principal performing the operation
    public void applyInstrumentCreated(final Instrument instrument, final Principal by) {
        index(instrument);
        for (final InstrumentCreatedListener l : createdListeners) {
            l.onInstrumentCreated(instrument, by);
        }
    }

    /// Applies a config update without ingress validation. Replaces the
    /// existing entry in both indexes and fires `InstrumentUpdatedListener`s.
    ///
    /// @param previous pre-update snapshot
    /// @param current  post-update entity
    /// @param by       the principal performing the operation
    public void applyInstrumentUpdated(final Instrument previous, final Instrument current, final Principal by) {
        index(current);
        for (final InstrumentUpdatedListener l : updatedListeners) {
            l.onInstrumentUpdated(previous, current, by);
        }
    }

    /// Applies a halt without ingress validation. Replaces the existing entry
    /// and fires `InstrumentHaltedListener`s.
    ///
    /// @param instrument the post-halt entity (halted=true)
    /// @param by         the principal performing the operation
    /// @param reason     the halt reason for audit
    public void applyInstrumentHalted(final Instrument instrument, final Principal by, final String reason) {
        index(instrument);
        for (final InstrumentHaltedListener l : haltedListeners) {
            l.onInstrumentHalted(instrument, by, reason);
        }
    }

    /// Applies a resume without ingress validation. Replaces the existing entry
    /// and fires `InstrumentResumedListener`s.
    ///
    /// @param instrument the post-resume entity (halted=false)
    /// @param by         the principal performing the operation
    /// @param reason     the resume reason for audit
    public void applyInstrumentResumed(final Instrument instrument, final Principal by, final String reason) {
        index(instrument);
        for (final InstrumentResumedListener l : resumedListeners) {
            l.onInstrumentResumed(instrument, by, reason);
        }
    }

    /// Applies a suspension without ingress validation. Replaces the existing
    /// entry and fires `InstrumentSuspendedListener`s.
    ///
    /// @param instrument the post-suspension entity (suspended=true)
    /// @param by         the principal performing the operation
    /// @param reason     the suspension reason for audit
    public void applyInstrumentSuspended(final Instrument instrument, final Principal by, final String reason) {
        index(instrument);
        for (final InstrumentSuspendedListener l : suspendedListeners) {
            l.onInstrumentSuspended(instrument, by, reason);
        }
    }

    /// Applies an unsuspend without ingress validation. Replaces the existing
    /// entry and fires `InstrumentUnsuspendedListener`s.
    ///
    /// @param instrument the post-unsuspend entity (suspended=false)
    /// @param by         the principal performing the operation
    /// @param reason     the unsuspend reason for audit
    public void applyInstrumentUnsuspended(final Instrument instrument, final Principal by, final String reason) {
        index(instrument);
        for (final InstrumentUnsuspendedListener l : unsuspendedListeners) {
            l.onInstrumentUnsuspended(instrument, by, reason);
        }
    }

    // ------------------------------------------------------------------
    // Validation hooks (called by CommandLogInstrumentService before
    // entering the write lock)
    // ------------------------------------------------------------------

    /// Validates the inputs and returns `null` if valid, otherwise a throwable describing the violation.
    ///
    /// @param request the create-instrument request to validate
    /// @param who     the principal attempting the change
    /// @param reason  the mandatory audit reason for the change
    /// @return `null` if valid, otherwise a throwable describing the violation
    public @Nullable Throwable validateCreateInstrument(final NewInstrumentRequest request,
                                              final Principal who, final String reason) {
        if (request == null) {
            return new IllegalArgumentException("request must not be null");
        }
        Throwable fields = requestFieldProblem(request);
        if (fields != null) {
            return fields;
        }
        if (reason == null || reason.isBlank()) {
            return new IllegalArgumentException("reason must not be blank");
        }
        if (byId.containsKey(request.id())) {
            return new IllegalArgumentException("instrument id already exists: " + request.id());
        }
        if (bySymbol.containsKey(request.symbol())) {
            return new IllegalArgumentException(
                    "instrument symbol already exists: " + request.symbol());
        }
        Throwable overrides = requestOverridesProblem(request);
        if (overrides != null) {
            return overrides;
        }
        return dealerBoundsProblem(buildInstrument(request, 0L));
    }

    /// Validates the inputs and returns `null` if valid, otherwise a throwable describing the violation.
    ///
    /// @param instrumentId the id of the instrument being updated
    /// @param update       the field changes to validate
    /// @param who          the principal attempting the change
    /// @param reason       the mandatory audit reason for the change
    /// @return `null` if valid, otherwise a throwable describing the violation
    public @Nullable Throwable validateUpdateInstrument(final int instrumentId, final InstrumentUpdate update,
                                              final Principal who, final String reason) {
        if (update == null) {
            return new IllegalArgumentException("update must not be null");
        }
        if (update.isEmpty()) {
            return new IllegalArgumentException("update must not be empty");
        }
        if (reason == null || reason.isBlank()) {
            return new IllegalArgumentException("reason must not be blank");
        }
        if (!byId.containsKey(instrumentId)) {
            return new IllegalArgumentException("unknown instrument: " + instrumentId);
        }
        Throwable fields = updateFieldProblem(update);
        if (fields != null) {
            return fields;
        }
        InstrumentReference reference = update.reference().value();
        if (update.reference().isSet() && reference != null) {
            Throwable problem = referenceProblem(instrumentId, reference);
            if (problem != null) {
                return problem;
            }
        }
        // T-0311: the bounds the instrument would resolve to, whatever the update changes (its
        // overrides, its group, its trading mode).
        Instrument existing = byId.get(instrumentId);
        return existing != null ? dealerBoundsProblem(applyUpdate(existing, update, 0L)) : null;
    }

    /// The first problem with a create request's own fields, before the reason and the duplicates are checked.
    private static @Nullable Throwable requestFieldProblem(final NewInstrumentRequest request) {
        if (request.id() <= 0) {
            return new IllegalArgumentException("instrument id must be positive: " + request.id());
        }
        if (request.symbol() == null || request.symbol().isBlank()) {
            return new IllegalArgumentException("instrument symbol must not be blank");
        }
        if (request.tickSize() <= 0) {
            return new IllegalArgumentException("tickSize must be positive: " + request.tickSize());
        }
        if (request.lotSize() <= 0) {
            return new IllegalArgumentException("lotSize must be positive: " + request.lotSize());
        }
        if (request.tradingMode() == null) {
            return new IllegalArgumentException("tradingMode must not be null");
        }
        return null;
    }

    /// The first problem with a create request's configuration overrides and reference data.
    private @Nullable Throwable requestOverridesProblem(final NewInstrumentRequest request) {
        InstrumentConfigOverrides overrides = request.configOverridesOrNone();
        // T-0358: an RFQ minimum quote size is 0 or more.
        if (overrides.rfqMinQuoteSize() != null && overrides.rfqMinQuoteSize() < 0) {
            return new IllegalArgumentException("rfqMinQuoteSize must be 0 or more: " + overrides.rfqMinQuoteSize());
        }
        Throwable bounds = perRequestProblem(overrides.rfqDealersPerRequestMin(),
                overrides.rfqDealersPerRequestMax(), overrides.rfqAnonymousMinDealers());
        if (bounds != null) {
            return bounds;
        }
        return referenceProblem(request.id(), request.referenceOrNone());
    }

    /// The first problem with the values an update sets.
    private static @Nullable Throwable updateFieldProblem(final InstrumentUpdate update) {
        if (update.tickSize() != null && update.tickSize() <= 0) {
            return new IllegalArgumentException("tickSize must be positive: " + update.tickSize());
        }
        if (update.lotSize() != null && update.lotSize() <= 0) {
            return new IllegalArgumentException("lotSize must be positive: " + update.lotSize());
        }
        Integer minDealers = setValue(update.rfqMinDealers());
        if (minDealers != null && minDealers <= 0) {
            return new IllegalArgumentException("rfqMinDealers must be positive: " + minDealers);
        }
        // T-0289: a contract multiplier is 1 or more.
        Long multiplier = setValue(update.contractMultiplier());
        if (multiplier != null && multiplier < 1) {
            return new IllegalArgumentException("contractMultiplier must be 1 or more: " + multiplier);
        }
        Long minQuoteSize = setValue(update.rfqMinQuoteSize());
        if (minQuoteSize != null && minQuoteSize < 0) {
            return new IllegalArgumentException("rfqMinQuoteSize must be 0 or more: " + minQuoteSize);
        }
        return perRequestProblem(setValue(update.rfqDealersPerRequestMin()),
                setValue(update.rfqDealersPerRequestMax()), setValue(update.rfqAnonymousMinDealers()));
    }

    /// The value an update sets the field to, or null when it keeps or clears it.
    private static <T> @Nullable T setValue(final FieldOverride<T> override) {
        return override.isSet() ? override.value() : null;
    }

    /// T-0311: a dealers-per-request override below 1; T-0313: an anonymous-minimum override below 1.
    private static @Nullable Throwable perRequestProblem(final @Nullable Integer min, final @Nullable Integer max,
                                                         final @Nullable Integer anonymousMin) {
        if (min != null && min < 1) {
            return new IllegalArgumentException("rfqDealersPerRequestMin must be 1 or more: " + min);
        }
        if (max != null && max < 1) {
            return new IllegalArgumentException("rfqDealersPerRequestMax must be 1 or more: " + max);
        }
        if (anonymousMin != null && anonymousMin < 1) {
            return new IllegalArgumentException("rfqAnonymizationMinDealers must be 1 or more: " + anonymousMin);
        }
        return null;
    }

    /// T-0311: the problem the instrument would have with its RFQ dealers-per-request bounds.
    private @Nullable Throwable dealerBoundsProblem(final Instrument post) {
        RfqDealerBoundsCheck check = dealerBoundsCheck;
        String problem = check != null ? check.checkInstrument(post) : null;
        return problem != null ? new IllegalArgumentException(problem) : null;
    }

    /// Validates the inputs and returns `null` if valid, otherwise a throwable describing the violation.
    ///
    /// @param instrumentId the id of the instrument to halt
    /// @param who          the principal attempting the change
    /// @param reason       the mandatory audit reason for the change
    /// @return `null` if valid, otherwise a throwable describing the violation
    public @Nullable Throwable validateHaltInstrument(final int instrumentId, final Principal who,
                                                      final String reason) {
        return validateStateChange(instrumentId, reason);
    }

    /// Validates the inputs and returns `null` if valid, otherwise a throwable describing the violation.
    ///
    /// @param instrumentId the id of the instrument to resume
    /// @param who          the principal attempting the change
    /// @param reason       the mandatory audit reason for the change
    /// @return `null` if valid, otherwise a throwable describing the violation
    public @Nullable Throwable validateResumeInstrument(final int instrumentId, final Principal who,
                                                        final String reason) {
        return validateStateChange(instrumentId, reason);
    }

    /// Validates the inputs and returns `null` if valid, otherwise a throwable describing the violation.
    ///
    /// @param instrumentId the id of the instrument to suspend
    /// @param who          the principal attempting the change
    /// @param reason       the mandatory audit reason for the change
    /// @return `null` if valid, otherwise a throwable describing the violation
    public @Nullable Throwable validateSuspendInstrument(final int instrumentId, final Principal who,
                                                         final String reason) {
        return validateStateChange(instrumentId, reason);
    }

    /// Validates the inputs and returns `null` if valid, otherwise a throwable describing the violation.
    ///
    /// @param instrumentId the id of the instrument to unsuspend
    /// @param who          the principal attempting the change
    /// @param reason       the mandatory audit reason for the change
    /// @return `null` if valid, otherwise a throwable describing the violation
    public @Nullable Throwable validateUnsuspendInstrument(final int instrumentId, final Principal who,
                                                           final String reason) {
        return validateStateChange(instrumentId, reason);
    }

    /// Returns the write-lock object used to serialize mutations. Exposed so
    /// `CommandLogInstrumentService` can hold the lock across
    /// publish + apply steps.
    ///
    /// @return the monitor object guarding mutations
    public Object writeLock() {
        return writeLock;
    }

    // ------------------------------------------------------------------
    // Static helpers used by CommandLogInstrumentService
    // ------------------------------------------------------------------

    /// Builds an Instrument from the given request with the given creation
    /// timestamp. halted=false, suspended=false, updatedAtNanos=createdAtNanos.
    ///
    /// @param request   the instrument specification
    /// @param nowNanos  wall-clock nanos for createdAtNanos and updatedAtNanos
    /// @return the new Instrument entity
    public static Instrument buildInstrument(final NewInstrumentRequest request, final long nowNanos) {
        return new Instrument(
                request.id(),
                request.symbol(),
                request.tickSize(),
                request.minPrice(),
                request.maxPrice(),
                request.lotSize(),
                request.maxOrderSize(),
                request.tradingMode(),
                request.minQty(),
                request.maxQty(),
                request.priceBandEnabled(),
                request.priceBandReference(),
                request.priceBandWidthBps(),
                request.minDisplayQty(),
                false,
                false,
                request.groupIdOrDefault(),
                nowNanos,
                nowNanos,
                request.configOverridesOrNone(),
                request.referenceOrNone());
    }

    /// Applies the non-null fields of `update` to `existing` and returns the
    /// resulting post-update entity.
    ///
    /// @param existing  pre-update entity
    /// @param update    partial-update DTO
    /// @param nowNanos  timestamp for updatedAtNanos
    /// @return the post-update entity
    public static Instrument applyUpdate(final Instrument existing, final InstrumentUpdate update,
                                         final long nowNanos) {
        long tickSize = Objects.requireNonNullElse(update.tickSize(), existing.tickSize());
        long minPrice = Objects.requireNonNullElse(update.minPrice(), existing.minPrice());
        long maxPrice = Objects.requireNonNullElse(update.maxPrice(), existing.maxPrice());
        long lotSize = Objects.requireNonNullElse(update.lotSize(), existing.lotSize());
        long maxOrderSize = Objects.requireNonNullElse(update.maxOrderSize(), existing.maxOrderSize());
        TradingMode mode = Objects.requireNonNullElse(update.tradingMode(), existing.tradingMode());
        long minQty = Objects.requireNonNullElse(update.minQty(), existing.minQty());
        long maxQty = Objects.requireNonNullElse(update.maxQty(), existing.maxQty());
        boolean bandEnabled = Objects.requireNonNullElse(update.priceBandEnabled(), existing.priceBandEnabled());
        String bandRef = update.priceBandReference() != null
                ? update.priceBandReference() : existing.priceBandReference();
        int bandWidthBps = Objects.requireNonNullElse(update.priceBandWidthBps(), existing.priceBandWidthBps());
        long minDisplayQty = Objects.requireNonNullElse(update.minDisplayQty(), existing.minDisplayQty());
        String groupId = Objects.requireNonNullElse(update.groupId(), existing.groupId());

        InstrumentConfigOverrides ex = existing.configOverrides();
        InstrumentConfigOverrides overrides = new InstrumentConfigOverrides(
                pick(update.tradingScheduleJson(), ex.tradingScheduleJson()),
                pick(update.rfqQuoteWindow(), ex.rfqQuoteWindow()),
                pick(update.rfqDealers(), ex.rfqDealers()),
                pick(update.priceBandJson(), ex.priceBandJson()),
                pick(update.riskLimits(), ex.riskLimits()),
                pick(update.sessionTypeEligibility(), ex.sessionTypeEligibility()),
                pick(update.rfqQuoteWindowType(), ex.rfqQuoteWindowType()),
                pick(update.rfqMinDealers(), ex.rfqMinDealers()),
                pick(update.priceBasis(), ex.priceBasis()),
                pick(update.contractMultiplier(), ex.contractMultiplier()),
                pick(update.rfqQuotePresentation(), ex.rfqQuotePresentation()),
                pick(update.rfqDealersPerRequestMin(), ex.rfqDealersPerRequestMin()),
                pick(update.rfqDealersPerRequestMax(), ex.rfqDealersPerRequestMax()),
                pick(update.rfqDisclosure(), ex.rfqDisclosure()),
                pick(update.rfqAnonymousMinDealers(), ex.rfqAnonymousMinDealers()),
                pick(update.rfqDealerFeedback(), ex.rfqDealerFeedback()),
                pick(update.rfqShowSizeToDealers(), ex.rfqShowSizeToDealers()),
                pick(update.rfqMinQuoteSize(), ex.rfqMinQuoteSize()),
                pick(update.rfqQuoteLife(), ex.rfqQuoteLife()));

        return new Instrument(
                existing.id(), existing.symbol(),
                tickSize, minPrice, maxPrice, lotSize, maxOrderSize, mode,
                minQty, maxQty, bandEnabled, bandRef, bandWidthBps, minDisplayQty,
                existing.halted(), existing.suspended(), groupId,
                existing.createdAtNanos(), nowNanos, overrides,
                Objects.requireNonNullElse(pick(update.reference(), existing.reference()), InstrumentReference.NONE));
    }

    /// Resolves one three-state [FieldOverride] against the existing value:
    /// `KEEP` keeps `existing`, `CLEAR` drops to `null`, `SET` takes the new
    /// value. Mirrors the per-group `InMemoryInstrumentGroupService.pick`.
    private static <T> @Nullable T pick(final FieldOverride<T> upd, final @Nullable T existing) {
        return switch (upd.state()) {
            case KEEP  -> existing;
            case CLEAR -> null;
            case SET   -> upd.value();
        };
    }

    // ------------------------------------------------------------------
    // Internals
    // ------------------------------------------------------------------

    /// Puts the instrument in every index, dropping its previous SecurityID entry if the id
    /// changed.
    private void index(final Instrument instrument) {
        Instrument previous = byId.put(instrument.id(), instrument);
        bySymbol.put(instrument.symbol(), instrument);
        if (previous != null) {
            String old = securityKey(previous.reference());
            if (old != null && !old.equals(securityKey(instrument.reference()))) {
                bySecurityId.remove(old, previous);
            }
        }
        String key = securityKey(instrument.reference());
        if (key != null) {
            bySecurityId.put(key, instrument);
        }
    }

    private static @Nullable String securityKey(final InstrumentReference reference) {
        return reference.securityId() != null && reference.securityIdSource() != null
                ? securityKey(reference.securityIdSource(), reference.securityId()) : null;
    }

    private static String securityKey(final SecurityIdSource source, final String securityId) {
        return source.fixValue() + ':' + securityId;
    }

    /// Feature 041 RD-2: the reference block's problems, and a SecurityID that identifies another
    /// instrument.
    private @Nullable Throwable referenceProblem(final int instrumentId, final InstrumentReference reference) {
        List<String> problems = reference.problems();
        if (!problems.isEmpty()) {
            return new IllegalArgumentException("reference: " + String.join("; ", problems));
        }
        String key = securityKey(reference);
        Instrument other = key != null ? bySecurityId.get(key) : null;
        if (other != null && other.id() != instrumentId) {
            return new IllegalArgumentException("reference: security-id " + reference.securityId()
                    + " already identifies instrument " + other.symbol());
        }
        return null;
    }

    private @Nullable Throwable validateStateChange(final int instrumentId, final String reason) {
        if (reason == null || reason.isBlank()) {
            return new IllegalArgumentException("reason must not be blank");
        }
        if (!byId.containsKey(instrumentId)) {
            return new IllegalArgumentException("unknown instrument: " + instrumentId);
        }
        return null;
    }

    private long now() {
        return venueClock.nanos();
    }
}
