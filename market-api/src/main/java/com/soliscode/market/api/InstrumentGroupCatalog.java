/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Collection;
import java.util.Optional;
import java.util.Set;

/// Read-only catalog of registered instrument groups.
///
/// Mirrors `ConfigKeyCatalog`'s shape — a stable read-only facade that
/// the resolver and admin tooling consult without needing to access
/// the full `InstrumentGroupService`.
public interface InstrumentGroupCatalog {

    /// Looks up a group by its identifier.
    ///
    /// @param groupId the group identifier
    /// @return the group, or empty if unknown
    Optional<InstrumentGroup> find(String groupId);

    /// Returns a snapshot of all registered groups.
    ///
    /// @return all groups, never null
    Collection<InstrumentGroup> all();

    /// Returns the set of instrument IDs currently assigned to the given group.
    ///
    /// Returns an empty set if the group is unknown.
    ///
    /// @param groupId the group identifier
    /// @return instrument IDs in the group
    Set<Integer> instrumentsInGroup(String groupId);
}
