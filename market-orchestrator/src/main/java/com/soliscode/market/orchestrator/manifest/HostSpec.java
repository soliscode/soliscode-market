/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.manifest;

import java.util.List;
import java.util.Set;

import org.jspecify.annotations.Nullable;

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
/// @param gateway T-0522 (ADR 057, section 5): for a host with a session role, the gateway its session
///   process is (1 to 4093, and its producer id); null = 1. Named on the host so that a gateway's number
///   does not change when hosts are reordered or added.
/// @param orderEntryPort T-0522: for a host with a session role, the FIX order-entry port of its session
///   process, in place of the overlay's `market.order-entry.port`; null = the overlay's. Each gateway's
///   clients reach it at its own host's port, so this is needed only where gateways share an address.
/// @param dropCopy T-0606 (ADR 064, section 2): for a host with the drop-copy role, its partition, the firms the
///   partition serves and its FIX port; null otherwise
public record HostSpec(
    String id,
    String address,
    List<RoleSpec> roles,
    @Nullable Integer gateway,
    @Nullable Integer orderEntryPort,
    @Nullable DropCopy dropCopy
) {
    /// T-0606: a drop-copy instance's partition.
    ///
    /// @param partition the partition's number; its instances (two, on two hosts) share it
    /// @param firms the firms the partition serves (not 0)
    /// @param port the drop-copy FIX port of the instance, or null for the overlay's `market.drop-copy.port`
    public record DropCopy(int partition, List<Integer> firms, @Nullable Integer port) {

        /// Copies the firms.
        public DropCopy {
            firms = firms == null ? List.of() : List.copyOf(firms);
        }
    }

    /// A host as of T-0522, with no drop-copy instance.
    ///
    /// @param idArg stable host identifier
    /// @param addressArg routable address
    /// @param rolesArg the roles the agent on this host supervises
    /// @param gatewayArg the gateway of its session process, or null for 1
    /// @param orderEntryPortArg its session process's order-entry port, or null
    public HostSpec(final String idArg, final String addressArg, final List<RoleSpec> rolesArg,
            final @Nullable Integer gatewayArg, final @Nullable Integer orderEntryPortArg) {
        this(idArg, addressArg, rolesArg, gatewayArg, orderEntryPortArg, null);
    }

    /// A host as before T-0522: a session process on it is gateway 1.
    ///
    /// @param idArg stable host identifier
    /// @param addressArg routable address
    /// @param rolesArg the roles the agent on this host supervises
    public HostSpec(final String idArg, final String addressArg, final List<RoleSpec> rolesArg) {
        this(idArg, addressArg, rolesArg, null, null);
    }

    /// A host whose session process is gateway `gatewayArg`, on the overlay's order-entry port (T-0522).
    ///
    /// @param idArg stable host identifier
    /// @param addressArg routable address
    /// @param rolesArg the roles the agent on this host supervises
    /// @param gatewayArg the gateway of its session process, or null for 1
    public HostSpec(final String idArg, final String addressArg, final List<RoleSpec> rolesArg,
            final @Nullable Integer gatewayArg) {
        this(idArg, addressArg, rolesArg, gatewayArg, null);
    }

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

    /// The gateway of this host's session process, 1 when not named (T-0522).
    ///
    /// @return the gateway
    public int gatewayOrDefault() {
        return gateway != null ? gateway : 1;
    }
}
