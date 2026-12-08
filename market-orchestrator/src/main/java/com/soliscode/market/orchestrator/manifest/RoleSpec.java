/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.manifest;

/// One supervised process role declared in a [DeploymentManifest].
///
/// Roles are named with a kind suffix (`-active`, `-standby`, `-cold-spare`,
/// `-primary`) where applicable. The orchestrator validates the combination
/// of declared roles against [TopologyKind] in [ManifestValidator].
public enum RoleSpec {
    // Session layer
    /// The active session-layer process.
    SESSION_ACTIVE("session-active"),
    /// The cold-spare session-layer process.
    SESSION_COLD_SPARE("session-cold-spare"),

    // Sequencer
    /// The active sequencer process.
    SEQUENCER_ACTIVE("sequencer-active"),
    /// The standby sequencer process.
    SEQUENCER_STANDBY("sequencer-standby"),

    // Matching
    /// The primary matching-engine process.
    MATCHING_PRIMARY("matching-primary"),
    /// The standby matching-engine process.
    MATCHING_STANDBY("matching-standby"),

    // Market data
    /// The primary market-data process.
    MARKET_DATA_PRIMARY("market-data-primary"),
    /// The standby market-data process.
    MARKET_DATA_STANDBY("market-data-standby"),

    // RFQ
    /// The active RFQ process. T-0614: refused by the validator (it never ran on its own); RFQ runs as
    /// [#RFQ_MEMBER]s. Kept so that the roles after it keep their Aeron port blocks.
    RFQ_ACTIVE("rfq-active"),
    /// The standby RFQ process. T-0614: refused, as [#RFQ_ACTIVE].
    RFQ_STANDBY("rfq-standby"),

    // Off-critical-path
    /// The audit process.
    AUDIT("audit"),
    /// The active admin process.
    ADMIN_ACTIVE("admin-active"),
    /// The standby admin process.
    ADMIN_STANDBY("admin-standby"),
    /// The market event feed's Kafka output (ADR-037, T-0197); launched from its own artefact
    /// ([EventFeedSpec]), not the venue jar.
    EVENT_FEED("event-feed"),

    // Orchestrator self-supervision
    /// The per-host orchestrator agent.
    ORCHESTRATOR_AGENT("orchestrator-agent"),
    /// The active orchestrator coordinator.
    ORCHESTRATOR_COORDINATOR_ACTIVE("orchestrator-coordinator-active"),
    /// The standby orchestrator coordinator.
    ORCHESTRATOR_COORDINATOR_STANDBY("orchestrator-coordinator-standby"),

    // Infrastructure
    /// The etcd process.
    ETCD("etcd"),

    // Matching, as a cluster (ADR 041); last, so that the other roles keep their Aeron port blocks
    /// A member of the matching cluster (one per host, three per shard): replaces the matching
    /// primary and standby, and the sequencer, in the topologies that run the cluster.
    MATCHING_MEMBER("matching-member"),

    // T-0266: last, for the same reason
    /// A host of the scaled-out market-data layer ([MarketDataSpec]): its processes, numbered
    /// across the deployment, are supervised as `market-data-<n>`.
    MARKET_DATA("market-data"),

    // T-0539: last, for the same reason
    /// A replica of the aggregation cluster (ADR 054, ADR 055): it reads every matching shard's
    /// output from a follower and keeps each client order's record. Only with a matching cluster.
    AGGREGATION_REPLICA("aggregation-replica"),

    // T-0606: last, for the same reason
    /// An instance of a partition of drop copy (ADR 064): it serves the drop-copy sessions of its partition's
    /// firms ([HostSpec#dropCopy]) from every matching shard's output. Only with a matching cluster.
    DROP_COPY("drop-copy"),

    // T-0614: last, for the same reason
    /// A member of RFQ's cluster (ADR 066): one or three, one per host. Every gateway sends its RFQ commands
    /// to it and copies its output.
    RFQ_MEMBER("rfq-member");

    private final String wire;

    RoleSpec(final String wireArg) {
        this.wire = wireArg;
    }

    /// Returns the wire-format name for this role.
    ///
    /// @return the role's wire-format name
    public String wire() {
        return wire;
    }

    /// Returns the role for the given wire string, or throws if unknown.
    ///
    /// @param wire the wire-format role name
    /// @return the matching role
    public static RoleSpec fromWire(final String wire) {
        for (final RoleSpec r : values()) {
            if (r.wire.equals(wire)) {
                return r;
            }
        }
        throw new IllegalArgumentException("Unknown role: " + wire);
    }

    /// T-0266: the role of a supervised process: its wire name, or `market-data-<n>` for a process
    /// of the market-data layer.
    ///
    /// @param supervisedRole the process's role as the agent supervises it
    /// @return the role
    public static RoleSpec ofProcess(final String supervisedRole) {
        return MarketDataSpec.processOf(supervisedRole) >= 0 ? MARKET_DATA : fromWire(supervisedRole);
    }
}
