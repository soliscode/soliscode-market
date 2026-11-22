/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.refdata;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.ChangeSource;
import com.soliscode.market.api.ConfigRole;
import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.GroupUpdate;
import com.soliscode.market.api.InstrumentGroup;
import com.soliscode.market.api.InstrumentGroupCatalog;
import com.soliscode.market.api.InstrumentGroupService;
import com.soliscode.market.api.NewGroupRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RiskLimitsConfig;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueClockAware;

/// In-memory `InstrumentGroupService` implementation.
///
/// Primary implementation for Topology A (single-process, no broadcast)
/// and the shared core used by the broadcast-aware wrapper on Topology
/// B/C. Mirrors the layering of `InMemoryInstrumentService` /
/// `InMemoryMembershipService`: this class lives in `market-api` so
/// session-module tests can use it without pulling in Spring / Jackson;
/// the broadcast-aware wrappers live in `market-app`.
///
/// **Hot-path contract.** `findGroup` / `allGroups` / `instrumentsInGroup`
/// are lock-free concurrent-map lookups safe from any thread.
///
/// **Write path.** Full CRUD methods validate ingress, build the post-state
/// entity, apply it to the local maps, and fire listeners — all
/// synchronously on the caller thread. Listeners must be fast and
/// non-blocking.
///
/// **Replay path.** The public `apply*` hooks bypass ingress validation
/// and are used by the broadcast tailer on relay processes and by YAML
/// startup seeding.
///
/// **DEFAULT group.** A group with id `"DEFAULT"` is auto-materialized
/// at construction with all-null overrides. It is immutable from the
/// service API's perspective: `deleteGroup("DEFAULT")` is rejected;
/// `updateGroup("DEFAULT", ...)` is rejected. The in-memory DEFAULT
/// view exists so resolver lookups always succeed.
///
/// **Group membership index.** This class does not own
/// `Instrument`-to-group assignments. Callers (typically a wiring class
/// in `market-app`) wire the index by listening to
/// `InstrumentService.onInstrumentCreated` / `onInstrumentUpdated` and
/// calling `applyAssignment(...)` on this service.
public class InMemoryInstrumentGroupService implements VenueClockAware, InstrumentGroupService {

    private final ConcurrentHashMap<String, InstrumentGroup> byId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<Integer>> instrumentsByGroup =
            new ConcurrentHashMap<>();

    private final List<GroupCreatedListener> createdListeners = new CopyOnWriteArrayList<>();
    private final List<GroupUpdatedListener> updatedListeners = new CopyOnWriteArrayList<>();
    private final List<GroupDeletedListener> deletedListeners = new CopyOnWriteArrayList<>();

    private final Object writeLock = new Object();

    /// T-0218: the venue clock; see [#setVenueClock].
    private volatile VenueClock venueClock = VenueClock.SYSTEM;

    /// T-0311: the RFQ dealers-per-request check; see [#setRfqDealerBoundsCheck].
    private volatile @Nullable RfqDealerBoundsCheck dealerBoundsCheck;

    /// Creates an empty service with the implicit DEFAULT group materialized.
    public InMemoryInstrumentGroupService() {
        InstrumentGroup defaultGroup = new InstrumentGroup(
                InstrumentGroup.DEFAULT_GROUP_ID,
                "Default Group",
                null, null, null, null, null, null,
                0L, 0L);
        byId.put(defaultGroup.groupId(), defaultGroup);
        instrumentsByGroup.put(defaultGroup.groupId(), ConcurrentHashMap.newKeySet());
    }

    /// T-0218: sets the venue clock this component reads the time of day from (the system clock
    /// until set). Called once by the wiring, before the component is used.
    ///
    /// @param venueClockArg the venue clock
    @Override
    public void setVenueClock(final VenueClock venueClockArg) {
        this.venueClock = venueClockArg;
    }

    /// T-0311: sets the check every group create, update and delete must pass: no instrument of the
    /// group may be left with RFQ dealers-per-request bounds it refuses (none until set). Called once
    /// by the wiring, before the service takes changes.
    ///
    /// @param check the check
    public void setRfqDealerBoundsCheck(final RfqDealerBoundsCheck check) {
        this.dealerBoundsCheck = check;
    }

    // ------------------------------------------------------------------
    // Reads
    // ------------------------------------------------------------------

    @Override
    public Optional<InstrumentGroup> findGroup(final String groupId) {
        return Optional.ofNullable(byId.get(groupId));
    }

    @Override
    public Collection<InstrumentGroup> allGroups() {
        return Collections.unmodifiableCollection(new ArrayList<>(byId.values()));
    }

    @Override
    public Set<Integer> instrumentsInGroup(final String groupId) {
        Set<Integer> ids = instrumentsByGroup.get(groupId);
        return ids != null ? Collections.unmodifiableSet(new HashSet<>(ids)) : Set.of();
    }

    @Override
    public InstrumentGroupCatalog catalog() {
        return new InstrumentGroupCatalog() {
            @Override public Optional<InstrumentGroup> find(final String groupId) {
                return findGroup(groupId);
            }
            @Override public Collection<InstrumentGroup> all() {
                return allGroups();
            }
            @Override public Set<Integer> instrumentsInGroup(final String groupId) {
                return InMemoryInstrumentGroupService.this.instrumentsInGroup(groupId);
            }
        };
    }

    // ------------------------------------------------------------------
    // Writes (Topology A / standalone path)
    // ------------------------------------------------------------------

    @Override
    public CompletableFuture<InstrumentGroup> createGroup(final NewGroupRequest request,
                                                           final Principal who, final String reason) {
        Throwable ingress = validateCreateGroup(request, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (writeLock) {
            if (byId.containsKey(request.groupId())) {
                return CompletableFuture.failedFuture(new IllegalArgumentException(
                        "DUPLICATE_GROUP_ID: " + request.groupId()));
            }
            InstrumentGroup g = buildGroup(request, now());
            applyGroupCreated(g, who, ChangeSource.REST);
            return CompletableFuture.completedFuture(g);
        }
    }

    @Override
    public CompletableFuture<InstrumentGroup> updateGroup(final String groupId, final GroupUpdate update,
                                                           final Principal who, final String reason) {
        Throwable ingress = validateUpdateGroup(groupId, update, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (writeLock) {
            InstrumentGroup existing = byId.get(groupId);
            if (existing == null) {
                return CompletableFuture.failedFuture(new IllegalArgumentException(
                        "UNKNOWN_GROUP_ID: " + groupId));
            }
            if (InstrumentGroup.DEFAULT_GROUP_ID.equals(groupId)) {
                return CompletableFuture.failedFuture(new IllegalArgumentException(
                        "IMMUTABLE_GROUP: cannot mutate DEFAULT group"));
            }
            InstrumentGroup post = applyUpdateFields(existing, update, now());
            applyGroupUpdated(existing, post, who, ChangeSource.REST);
            return CompletableFuture.completedFuture(post);
        }
    }

    @Override
    public CompletableFuture<Void> deleteGroup(final String groupId, final Principal who, final String reason) {
        Throwable ingress = validateDeleteGroup(groupId, who, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (writeLock) {
            InstrumentGroup existing = byId.get(groupId);
            if (existing == null) {
                return CompletableFuture.failedFuture(new IllegalArgumentException(
                        "UNKNOWN_GROUP_ID: " + groupId));
            }
            if (InstrumentGroup.DEFAULT_GROUP_ID.equals(groupId)) {
                return CompletableFuture.failedFuture(new IllegalArgumentException(
                        "IMMUTABLE_GROUP: cannot delete DEFAULT group"));
            }
            Set<Integer> assigned = instrumentsByGroup.get(groupId);
            if (assigned != null && !assigned.isEmpty()) {
                return CompletableFuture.failedFuture(new IllegalArgumentException(
                        "GROUP_NOT_EMPTY: " + groupId + " has " + assigned.size()
                                + " assigned instrument(s)"));
            }
            applyGroupDeleted(existing, who, ChangeSource.REST);
            return CompletableFuture.completedFuture(null);
        }
    }

    // ------------------------------------------------------------------
    // Listeners
    // ------------------------------------------------------------------

    @Override public void onGroupCreated(final GroupCreatedListener l) { createdListeners.add(l); }
    @Override public void onGroupUpdated(final GroupUpdatedListener l) { updatedListeners.add(l); }
    @Override public void onGroupDeleted(final GroupDeletedListener l) { deletedListeners.add(l); }

    // ------------------------------------------------------------------
    // Bypass-validation apply hooks (broadcast tailer + YAML startup seed)
    // ------------------------------------------------------------------

    /// Applies a new group registration without ingress validation. Puts the
    /// group into the index and fires `GroupCreatedListener`s.
    ///
    /// @param group  the group to register
    /// @param by     the principal credited with the change
    /// @param source the origin of the change (operator command, broadcast, seed)
    public void applyGroupCreated(final InstrumentGroup group, final Principal by, final ChangeSource source) {
        byId.put(group.groupId(), group);
        instrumentsByGroup.putIfAbsent(group.groupId(), ConcurrentHashMap.newKeySet());
        for (final GroupCreatedListener l : createdListeners) {
            try {
                l.onGroupCreated(group, by, source);
            } catch (final Exception ignored) {
                // Listener exceptions are swallowed per ADR 015 contract;
                // other listeners still fire and the mutation is considered
                // applied. Logging is delegated to the caller; this class
                // has no slf4j dependency to keep market-api dep-free.
            }
        }
    }

    /// Applies a config update without ingress validation. Replaces the
    /// existing entry and fires `GroupUpdatedListener`s.
    ///
    /// @param previous the entry being replaced
    /// @param current  the new entry
    /// @param by       the principal credited with the change
    /// @param source   the origin of the change (operator command, broadcast, seed)
    public void applyGroupUpdated(final InstrumentGroup previous, final InstrumentGroup current,
                                   final Principal by, final ChangeSource source) {
        byId.put(current.groupId(), current);
        for (final GroupUpdatedListener l : updatedListeners) {
            try {
                l.onGroupUpdated(previous, current, by, source);
            } catch (final Exception ignored) { /* see applyGroupCreated */ }
        }
    }

    /// Applies a deletion without ingress validation. Removes from the index
    /// and fires `GroupDeletedListener`s.
    ///
    /// @param group  the group to remove
    /// @param by     the principal credited with the change
    /// @param source the origin of the change (operator command, broadcast, seed)
    public void applyGroupDeleted(final InstrumentGroup group, final Principal by, final ChangeSource source) {
        byId.remove(group.groupId());
        instrumentsByGroup.remove(group.groupId());
        for (final GroupDeletedListener l : deletedListeners) {
            try {
                l.onGroupDeleted(group, by, source);
            } catch (final Exception ignored) { /* see applyGroupCreated */ }
        }
    }

    /// Records that the given instrument is assigned to the given group.
    /// Idempotent; does not fire group-listener callbacks (the resolver
    /// rebuild for the affected instrument is wired separately by the
    /// caller).
    ///
    /// If `oldGroupId` is non-null and differs from `newGroupId`, the
    /// instrument is removed from the old group's index first.
    ///
    /// @param instrumentId the instrument being assigned
    /// @param oldGroupId   the instrument's prior group, or null if newly assigned
    /// @param newGroupId   the group the instrument is now assigned to
    public void applyAssignment(final int instrumentId,
                                final @Nullable String oldGroupId, final String newGroupId) {
        if (oldGroupId != null && !oldGroupId.equals(newGroupId)) {
            Set<Integer> old = instrumentsByGroup.get(oldGroupId);
            if (old != null) {
                old.remove(instrumentId);
            }
        }
        instrumentsByGroup
                .computeIfAbsent(newGroupId, k -> ConcurrentHashMap.newKeySet())
                .add(instrumentId);
    }

    /// Removes the given instrument from any group's membership index. Used
    /// when an instrument is delisted.
    ///
    /// @param instrumentId the instrument being removed
    /// @param groupId      the group to remove the instrument from
    public void applyUnassignment(final int instrumentId, final String groupId) {
        Set<Integer> ids = instrumentsByGroup.get(groupId);
        if (ids != null) {
            ids.remove(instrumentId);
        }
    }

    // ------------------------------------------------------------------
    // Validation hooks
    // ------------------------------------------------------------------

    /// Validates the inputs and returns `null` if valid, otherwise a throwable describing the violation.
    ///
    /// @param request the create-group request to validate
    /// @param who     the principal attempting the change
    /// @param reason  the mandatory audit reason for the change
    /// @return `null` if valid, otherwise a throwable describing the violation
    public @Nullable Throwable validateCreateGroup(final NewGroupRequest request,
                                                    final Principal who, final String reason) {
        if (request == null) {
            return new IllegalArgumentException("request must not be null");
        }
        if (reason == null || reason.isBlank()) {
            return new IllegalArgumentException("MISSING_REASON: reason must not be blank");
        }
        if (who == null || !hasVenueOperatorRole(who)) {
            return new IllegalArgumentException(
                    "FORBIDDEN: principal lacks VENUE_OPERATOR role");
        }
        Throwable fields = requestFieldProblem(request);
        if (fields != null) {
            return fields;
        }
        // T-0311: instruments may already name the group before it is created.
        InstrumentGroup post;
        try {
            post = buildGroup(request, 0L);
        } catch (final IllegalArgumentException ex) {
            return ex;
        }
        return dealerBoundsProblem(request.groupId(), post);
    }

    /// Validates the inputs and returns `null` if valid, otherwise a throwable describing the violation.
    ///
    /// @param groupId the id of the group being updated
    /// @param update  the field changes to validate
    /// @param who     the principal attempting the change
    /// @param reason  the mandatory audit reason for the change
    /// @return `null` if valid, otherwise a throwable describing the violation
    public @Nullable Throwable validateUpdateGroup(final String groupId, final GroupUpdate update,
                                                    final Principal who, final String reason) {
        if (update == null) {
            return new IllegalArgumentException("update must not be null");
        }
        if (update.isEmpty()) {
            return new IllegalArgumentException("INVALID_REQUEST: update must not be empty");
        }
        if (reason == null || reason.isBlank()) {
            return new IllegalArgumentException("MISSING_REASON: reason must not be blank");
        }
        if (who == null || !hasUpdateRole(who, update)) {
            return new IllegalArgumentException(
                    "FORBIDDEN: principal lacks required role for these fields");
        }
        Throwable values = updateValueProblem(update);
        if (values != null) {
            return values;
        }
        return postUpdateProblem(groupId, update);
    }

    /// T-0311: the problem the group would have once updated: an invalid group, or an instrument
    /// of the group outside its RFQ dealers-per-request bounds. None for an unknown group.
    private @Nullable Throwable postUpdateProblem(final String groupId, final GroupUpdate update) {
        InstrumentGroup existing = groupId != null ? byId.get(groupId) : null;
        if (existing == null) {
            return null;
        }
        InstrumentGroup post;
        try {
            post = applyUpdateFields(existing, update, 0L);
        } catch (final IllegalArgumentException ex) {
            return ex;
        }
        return dealerBoundsProblem(groupId, post);
    }

    /// Validates the inputs and returns `null` if valid, otherwise a throwable describing the violation.
    ///
    /// @param groupId the id of the group being deleted
    /// @param who     the principal attempting the change
    /// @param reason  the mandatory audit reason for the change
    /// @return `null` if valid, otherwise a throwable describing the violation
    public @Nullable Throwable validateDeleteGroup(final String groupId, final Principal who, final String reason) {
        if (groupId == null || groupId.isBlank()) {
            return new IllegalArgumentException("INVALID_REQUEST: groupId must not be blank");
        }
        if (reason == null || reason.isBlank()) {
            return new IllegalArgumentException("MISSING_REASON: reason must not be blank");
        }
        if (who == null || !hasVenueOperatorRole(who)) {
            return new IllegalArgumentException(
                    "FORBIDDEN: principal lacks VENUE_OPERATOR role");
        }
        // T-0311: the group's instruments would fall through to the venue tier.
        return dealerBoundsProblem(groupId, null);
    }

    /// The first problem with a create request's fields.
    private static @Nullable Throwable requestFieldProblem(final NewGroupRequest request) {
        // Group-record validation runs in the compact constructor on build;
        // we still pre-check the obvious cases for friendlier error codes.
        if (request.groupId() == null || request.groupId().isBlank()) {
            return new IllegalArgumentException("INVALID_REQUEST: groupId must not be blank");
        }
        if (request.name() == null || request.name().isBlank()) {
            return new IllegalArgumentException("INVALID_REQUEST: name must not be blank");
        }
        if (request.contractMultiplier() != null && request.contractMultiplier() < 1) {
            return new IllegalArgumentException("INVALID_REQUEST: contract multiplier must be 1 or more; got "
                    + request.contractMultiplier());
        }
        // T-0358: an RFQ minimum quote size is 0 or more.
        if (request.rfqMinQuoteSize() != null && request.rfqMinQuoteSize() < 0) {
            return new IllegalArgumentException("INVALID_REQUEST: RFQ minimum quote size must be 0 or more; got "
                    + request.rfqMinQuoteSize());
        }
        return perRequestProblem(request.rfqDealersPerRequestMin(), request.rfqDealersPerRequestMax(),
                request.rfqAnonymousMinDealers());
    }

    /// The first problem with the values an update sets.
    private static @Nullable Throwable updateValueProblem(final GroupUpdate update) {
        Long multiplier = setValue(update.contractMultiplier());
        if (multiplier != null && multiplier < 1) {
            return new IllegalArgumentException("INVALID_REQUEST: contract multiplier must be 1 or more; got "
                    + multiplier);
        }
        Long minQuoteSize = setValue(update.rfqMinQuoteSize());
        if (minQuoteSize != null && minQuoteSize < 0) {
            return new IllegalArgumentException("INVALID_REQUEST: RFQ minimum quote size must be 0 or more; got "
                    + minQuoteSize);
        }
        return perRequestProblem(setValue(update.rfqDealersPerRequestMin()),
                setValue(update.rfqDealersPerRequestMax()), setValue(update.rfqAnonymousMinDealers()));
    }

    /// The value an update sets the field to, or null when it keeps or clears it.
    private static <T> @Nullable T setValue(final FieldOverride<T> override) {
        return override.isSet() ? override.value() : null;
    }

    /// T-0311: a dealers-per-request override below 1.
    private static @Nullable Throwable perRequestProblem(final @Nullable Integer min, final @Nullable Integer max,
                                                         final @Nullable Integer anonymousMin) {
        if (min != null && min < 1) {
            return new IllegalArgumentException("INVALID_REQUEST: rfq dealers-per-request min must be 1 or more; got "
                    + min);
        }
        if (max != null && max < 1) {
            return new IllegalArgumentException("INVALID_REQUEST: rfq dealers-per-request max must be 1 or more; got "
                    + max);
        }
        if (anonymousMin != null && anonymousMin < 1) {
            return new IllegalArgumentException("INVALID_REQUEST: rfq anonymization min-dealers must be 1 or more; got "
                    + anonymousMin);
        }
        return null;
    }

    /// T-0311: the first problem an instrument of the group would have with its RFQ
    /// dealers-per-request bounds if the group were as given (null when deleted).
    private @Nullable Throwable dealerBoundsProblem(final String groupId, final @Nullable InstrumentGroup post) {
        RfqDealerBoundsCheck check = dealerBoundsCheck;
        String problem = check != null ? check.checkGroup(groupId, post) : null;
        return problem != null ? new IllegalArgumentException(problem) : null;
    }

    /// Returns the write-lock object used to serialize mutations. Exposed
    /// so a broadcast-aware wrapper can hold the lock across publish + apply.
    ///
    /// @return the monitor object guarding mutations
    public Object writeLock() {
        return writeLock;
    }

    // ------------------------------------------------------------------
    // Static helpers
    // ------------------------------------------------------------------

    /// Builds an `InstrumentGroup` from the given request with the given
    /// creation timestamp. `updatedAtNanos` equals `createdAtNanos`.
    ///
    /// @param request  the create-group request supplying the field values
    /// @param nowNanos the creation timestamp in epoch nanoseconds
    /// @return the newly built group
    public static InstrumentGroup buildGroup(final NewGroupRequest request, final long nowNanos) {
        return new InstrumentGroup(
                request.groupId(),
                request.name(),
                request.tradingScheduleJson(),
                request.rfqQuoteWindow(),
                request.rfqDealers(),
                request.priceBandJson(),
                request.riskLimits(),
                request.sessionTypeEligibility(),
                request.rfqQuoteWindowType(),
                request.rfqMinDealers(),
                request.priceBasis(),
                request.contractMultiplier(),
                request.rfqQuotePresentation(),
                request.rfqDealersPerRequestMin(),
                request.rfqDealersPerRequestMax(),
                request.rfqDisclosure(),
                request.rfqAnonymousMinDealers(),
                request.rfqDealerFeedback(),
                request.rfqShowSizeToDealers(),
                request.rfqMinQuoteSize(),
                request.rfqQuoteLife(),
                nowNanos,
                nowNanos);
    }

    /// Applies the non-null fields of `update` to `existing` per the
    /// three-state semantics described on `GroupUpdate`. Returns the
    /// resulting post-update entity.
    ///
    /// @param existing the current group entity
    /// @param update   the field changes to merge in
    /// @param nowNanos the update timestamp in epoch nanoseconds
    /// @return the resulting post-update group
    public static InstrumentGroup applyUpdateFields(final InstrumentGroup existing,
                                                     final GroupUpdate update, final long nowNanos) {
        String name = update.name() != null ? update.name() : existing.name();
        String schedule = pick(update.tradingScheduleJson(), existing.tradingScheduleJson());
        var window = pick(update.rfqQuoteWindow(), existing.rfqQuoteWindow());
        var dealers = pick(update.rfqDealers(), existing.rfqDealers());
        String band = pick(update.priceBandJson(), existing.priceBandJson());
        RiskLimitsConfig risk = pick(update.riskLimits(), existing.riskLimits());
        var eligibility = pick(update.sessionTypeEligibility(), existing.sessionTypeEligibility());
        var windowType = pick(update.rfqQuoteWindowType(), existing.rfqQuoteWindowType());
        var minDealers = pick(update.rfqMinDealers(), existing.rfqMinDealers());
        var priceBasis = pick(update.priceBasis(), existing.priceBasis());
        var multiplier = pick(update.contractMultiplier(), existing.contractMultiplier());
        var presentation = pick(update.rfqQuotePresentation(), existing.rfqQuotePresentation());
        var perRequestMin = pick(update.rfqDealersPerRequestMin(), existing.rfqDealersPerRequestMin());
        var perRequestMax = pick(update.rfqDealersPerRequestMax(), existing.rfqDealersPerRequestMax());
        var disclosure = pick(update.rfqDisclosure(), existing.rfqDisclosure());
        var anonymousMin = pick(update.rfqAnonymousMinDealers(), existing.rfqAnonymousMinDealers());
        var feedback = pick(update.rfqDealerFeedback(), existing.rfqDealerFeedback());
        var showSize = pick(update.rfqShowSizeToDealers(), existing.rfqShowSizeToDealers());
        var minQuoteSize = pick(update.rfqMinQuoteSize(), existing.rfqMinQuoteSize());
        var quoteLife = pick(update.rfqQuoteLife(), existing.rfqQuoteLife());
        return new InstrumentGroup(
                existing.groupId(), name,
                schedule, window, dealers, band, risk, eligibility,
                windowType, minDealers, priceBasis, multiplier, presentation,
                perRequestMin, perRequestMax, disclosure, anonymousMin, feedback, showSize, minQuoteSize,
                quoteLife,
                existing.createdAtNanos(), nowNanos);
    }

    /// Three-state field merge: `KEEP` → existing value; `CLEAR` → null;
    /// `SET` → new value.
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

    private static boolean hasVenueOperatorRole(final Principal who) {
        return who.hasRole(ConfigRole.VENUE_OPERATOR.name()) || who.hasRole("*");
    }

    private static boolean hasUpdateRole(final Principal who, final GroupUpdate update) {
        if (hasVenueOperatorRole(who)) {
            return true;
        }
        // RISK_ADMIN may update only risk-limit fields.
        return changesOnlyRiskLimits(update) && who.hasRole(ConfigRole.RISK_ADMIN.name());
    }

    /// Whether the update sets or clears the risk limits and leaves every other field as it is.
    private static boolean changesOnlyRiskLimits(final GroupUpdate update) {
        if (update.name() != null || update.riskLimits().isKeep()) {
            return false;
        }
        List<FieldOverride<?>> others = List.of(
                update.tradingScheduleJson(), update.rfqQuoteWindow(), update.rfqDealers(),
                update.priceBandJson(), update.sessionTypeEligibility(), update.rfqQuoteWindowType(),
                update.rfqMinDealers(), update.priceBasis(), update.contractMultiplier(),
                update.rfqQuotePresentation(), update.rfqDealersPerRequestMin(), update.rfqDealersPerRequestMax(),
                update.rfqDisclosure(), update.rfqAnonymousMinDealers(), update.rfqDealerFeedback(),
                update.rfqShowSizeToDealers(), update.rfqMinQuoteSize(), update.rfqQuoteLife());
        for (final FieldOverride<?> other : others) {
            if (!other.isKeep()) {
                return false;
            }
        }
        return true;
    }

    private long now() {
        return venueClock.nanos();
    }
}
