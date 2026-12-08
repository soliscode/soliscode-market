/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.util.List;

import com.soliscode.market.cluster.RecordShape;
import com.soliscode.market.cluster.ShardMember;

/// T-0539 (ADR 055) — where a shard's members are: the host of each member, by member id, and the
/// cluster's base port. A member's archive and ingress are found from them by the member's port
/// layout, as a matching member finds its peers.
///
/// @param hosts the host of each member, by member id
/// @param basePort the shard's base port
/// @param shape T-0614 (ADR 066, section 3): the lengths of the service's records (matching's, or RFQ's)
public record ShardSource(List<String> hosts, int basePort, RecordShape shape) {

    /// The offset of a member's archive control port from the member's own base.
    private static final int ARCHIVE_PORT = 5;
    /// The ports that each member takes.
    private static final int PORTS_PER_MEMBER = 10;

    /// Copies the hosts.
    public ShardSource {
        hosts = List.copyOf(hosts);
    }

    /// A matching shard's cluster.
    ///
    /// @param hostsArg the members' hosts, by member id
    /// @param basePortArg the cluster's base port
    public ShardSource(final List<String> hostsArg, final int basePortArg) {
        this(hostsArg, basePortArg, RecordShape.MATCHING);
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

    /// T-0599 (ADR 062, "Settings"): a shard's members from its ingress endpoints (`id=host:port,...`, as
    /// [#ingressEndpoints] writes them): each member's host, and the base port from the fixed port layout
    /// (a member's ingress is its base plus one, and members are ten ports apart).
    ///
    /// @param endpoints the ingress endpoints
    /// @return the shard's members
    /// @throws IllegalArgumentException if the endpoints are not of that form, or their ports not of one layout
    public static ShardSource ofIngressEndpoints(final String endpoints) {
        String[] parts = endpoints.split(",");
        String[] hosts = new String[parts.length];
        int base = -1;
        for (final String part : parts) {
            String[] idAndAddress = part.strip().split("=", 2);
            int colon = idAndAddress.length == 2 ? idAndAddress[1].lastIndexOf(':') : -1;
            if (colon < 0) {
                throw new IllegalArgumentException("not an ingress endpoint (id=host:port): " + part);
            }
            int id = Integer.parseInt(idAndAddress[0].strip());
            int port = Integer.parseInt(idAndAddress[1].substring(colon + 1));
            int memberBase = port - PORTS_PER_MEMBER * id - 1;
            if (id < 0 || id >= parts.length || hosts[id] != null || (base >= 0 && memberBase != base)) {
                throw new IllegalArgumentException("the ingress endpoints " + endpoints
                        + " are not one shard's members in the cluster's port layout");
            }
            base = memberBase;
            hosts[id] = idAndAddress[1].substring(0, colon);
        }
        return new ShardSource(List.of(hosts), base);
    }

    /// The shard's ingress endpoints, as a client of the cluster takes them.
    ///
    /// @return `id=host:port,...`
    public String ingressEndpoints() {
        return ShardMember.Spec.ingressEndpoints(hosts, basePort);
    }
}
