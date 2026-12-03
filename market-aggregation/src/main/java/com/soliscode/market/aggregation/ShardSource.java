/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.util.List;

import com.soliscode.market.cluster.MatchingClusterMember;

/// T-0539 (ADR 055) — where a shard's members are: the host of each member, by member id, and the
/// cluster's base port. A member's archive and ingress are found from them by the member's port
/// layout, as a matching member finds its peers.
///
/// @param hosts the host of each member, by member id
/// @param basePort the shard's base port
public record ShardSource(List<String> hosts, int basePort) {

    /// The offset of a member's archive control port from the member's own base.
    private static final int ARCHIVE_PORT = 5;
    /// The ports that each member takes.
    private static final int PORTS_PER_MEMBER = 10;

    /// Copies the hosts.
    public ShardSource {
        hosts = List.copyOf(hosts);
    }

    /// How many members the shard has.
    ///
    /// @return the count
    public int members() {
        return hosts.size();
    }

    /// The control channel of a member's archive.
    ///
    /// @param member the member's id
    /// @return the channel
    public String archiveControlChannel(final int member) {
        return "aeron:udp?endpoint=" + hosts.get(member) + ":" + (basePort + PORTS_PER_MEMBER * member + ARCHIVE_PORT);
    }

    /// The shard's ingress endpoints, as a client of the cluster takes them.
    ///
    /// @return `id=host:port,...`
    public String ingressEndpoints() {
        return MatchingClusterMember.Spec.ingressEndpoints(hosts, basePort);
    }
}
