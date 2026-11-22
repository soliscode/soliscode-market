/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Collection;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/// Runtime-mutable registry of venue-wide instrument groups.
///
/// A group is a named set of configuration overrides shared by zero or
/// more instruments. Each instrument is assigned to exactly one group;
/// the assignment lives on `Instrument.groupId` and is mutated through
/// the existing `InstrumentService.updateInstrument(...)` command path.
/// Group create / update / delete go through this service.
///
/// All mutations are validated at ingress, propagated to relay processes
/// via the `AdminBroadcastChannel` (Topology B/C) or applied in-memory
/// (Topology A), and applied synchronously on the command-drain thread.
/// Reads are lock-free and safe from any thread.
///
/// **Threading contract.** Listener callbacks fire synchronously on the
/// command-drain thread. Listeners must be fast and non-blocking; do not
/// call back into the service from within a listener.
///
/// **DEFAULT group.** The reserved group ID
/// [`InstrumentGroup.DEFAULT_GROUP_ID`][InstrumentGroup#DEFAULT_GROUP_ID]
/// is auto-materialized by the service so unassigned instruments always
/// resolve to a valid group. The DEFAULT group cannot be deleted; updates
/// are accepted but the in-memory view always reflects the venue defaults.
///
/// See [ADR 016](../../../../../../../../docs/system-design/system/decisions/016-instrument-groups.md)
/// for cross-cutting decisions and the full propagation model.
public interface InstrumentGroupService {

    // --- Reads ---

    /// Returns the group with the given identifier, or empty if unknown.
    ///
    /// @param groupId the group identifier
    /// @return the group, or empty
    Optional<InstrumentGroup> findGroup(String groupId);

    /// Returns an immutable snapshot of all registered groups.
    ///
    /// @return snapshot of the current group map
    Collection<InstrumentGroup> allGroups();

    /// Returns the set of instrument IDs currently assigned to the given group.
    ///
    /// @param groupId the group identifier
    /// @return instrument IDs in the group, empty if unknown
    Set<Integer> instrumentsInGroup(String groupId);

    /// Returns a read-only catalog facade for the resolver.
    ///
    /// @return the catalog
    InstrumentGroupCatalog catalog();

    // --- Writes ---

    /// Creates a new group. Validated at ingress (groupId unique, non-blank,
    /// reason mandatory); on success the `CREATE_INSTRUMENT_GROUP` command
    /// is published to the broadcast log. The returned future completes
    /// once the record has been applied locally.
    ///
    /// @param request the group specification
    /// @param who     the authenticated principal
    /// @param reason  mandatory non-blank reason for audit
    /// @return the created group (populated with server-assigned timestamps)
    CompletableFuture<InstrumentGroup> createGroup(NewGroupRequest request,
                                                    Principal who, String reason);

    /// Applies a partial update to an existing group. Each field of `update`
    /// uses three-state semantics (`null` = unchanged; `Optional.empty()`
    /// = clear override; `Optional.of(value)` = set override).
    ///
    /// @param groupId the group to update
    /// @param update  the partial-update DTO
    /// @param who     the authenticated principal
    /// @param reason  mandatory non-blank reason for audit
    /// @return the updated group
    CompletableFuture<InstrumentGroup> updateGroup(String groupId, GroupUpdate update,
                                                    Principal who, String reason);

    /// Deletes a group. Rejected with `GROUP_NOT_EMPTY` if any instrument
    /// is currently assigned; rejected with `IMMUTABLE_GROUP` for the
    /// reserved DEFAULT group.
    ///
    /// @param groupId the group to delete
    /// @param who     the authenticated principal
    /// @param reason  mandatory non-blank reason for audit
    /// @return future completing once the deletion has been applied
    CompletableFuture<Void> deleteGroup(String groupId, Principal who, String reason);

    // --- Listener registration ---

    /// Register a listener for group-created events.
    ///
    /// @param listener callback invoked after a new group is applied locally
    void onGroupCreated(GroupCreatedListener listener);

    /// Register a listener for group-updated events.
    ///
    /// @param listener callback invoked after an update is applied locally
    void onGroupUpdated(GroupUpdatedListener listener);

    /// Register a listener for group-deleted events.
    ///
    /// @param listener callback invoked after a deletion is applied locally
    void onGroupDeleted(GroupDeletedListener listener);

    // --- Listener functional interfaces ---

    /// Notified after a new group has been registered.
    @FunctionalInterface
    interface GroupCreatedListener {
        /// Invoked after a new group has been registered locally.
        ///
        /// @param group  the newly registered group
        /// @param by     the principal that initiated the change
        /// @param source the origin of the change (local API, replication, …)
        void onGroupCreated(InstrumentGroup group, Principal by, ChangeSource source);
    }

    /// Notified after a group's configuration has been updated. `previous`
    /// holds the pre-update snapshot; `current` the post-update.
    @FunctionalInterface
    interface GroupUpdatedListener {
        /// Invoked after a group's configuration has been updated locally.
        ///
        /// @param previous the pre-update snapshot
        /// @param current  the post-update snapshot
        /// @param by       the principal that initiated the change
        /// @param source   the origin of the change (local API, replication, …)
        void onGroupUpdated(InstrumentGroup previous, InstrumentGroup current,
                            Principal by, ChangeSource source);
    }

    /// Notified after a group has been deleted.
    @FunctionalInterface
    interface GroupDeletedListener {
        /// Invoked after a group has been deleted locally.
        ///
        /// @param group  the deleted group
        /// @param by     the principal that initiated the change
        /// @param source the origin of the change (local API, replication, …)
        void onGroupDeleted(InstrumentGroup group, Principal by, ChangeSource source);
    }
}
