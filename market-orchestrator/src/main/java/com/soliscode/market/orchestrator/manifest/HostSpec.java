/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.manifest;

import java.util.List;
import java.util.Set;

/// One host in a [DeploymentManifest]: its id, network address, and the
/// set of [RoleSpec] processes the orchestrator will supervise on it.
///
/// `roles` is held as a `List<RoleSpec>` for JSON/YAML deserialization but
/// the validator works with the `Set<RoleSpec>` view via [#roleSet()] to
/// detect duplicate-role declarations (which would represent a bad
/// manifest, not a useful configuration).
///
/// @param id stable host identifier (e.g. `host-1`)
/// @param address routable address — IP or DNS name reachable by the
///   coordinator and other agents
/// @param roles the roles the agent on this host supervises
public record HostSpec(
    String id,
    String address,
    List<RoleSpec> roles
) {
    /// Validates the host id and address and defensively copies the roles.
    public HostSpec {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Host id is required");
        }
        if (address == null || address.isBlank()) {
            throw new IllegalArgumentException("Host address is required");
        }
        if (roles == null) {
            throw new IllegalArgumentException("Host roles is required (may be empty)");
        }
        roles = List.copyOf(roles);
    }

    /// Returns the host's roles as a set, collapsing any duplicates.
    ///
    /// @return the host's roles as a set
    public Set<RoleSpec> roleSet() {
        return Set.copyOf(roles);
    }

    /// Returns whether the host declares the given role.
    ///
    /// @param role the role to test for
    /// @return `true` if the host declares the role
    public boolean hasRole(final RoleSpec role) {
        return roles.contains(role);
    }
}
