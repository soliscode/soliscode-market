package com.soliscode.market.orchestrator.manifest;

/// One supervised process role declared in a [DeploymentManifest].
///
/// Roles are named with a kind suffix (`-active`, `-standby`, `-cold-spare`,
/// `-primary`) where applicable. The orchestrator validates the combination
/// of declared roles against [TopologyKind] in [ManifestValidator].
public enum RoleSpec {
    // Session layer
    SESSION_ACTIVE("session-active"),
    SESSION_COLD_SPARE("session-cold-spare"),

    // Sequencer
    SEQUENCER_ACTIVE("sequencer-active"),
    SEQUENCER_STANDBY("sequencer-standby"),

    // Matching
    MATCHING_PRIMARY("matching-primary"),
    MATCHING_STANDBY("matching-standby"),

    // Market data
    MARKET_DATA_PRIMARY("market-data-primary"),
    MARKET_DATA_STANDBY("market-data-standby"),

    // RFQ
    RFQ_ACTIVE("rfq-active"),
    RFQ_STANDBY("rfq-standby"),

    // Off-critical-path
    AUDIT("audit"),
    ADMIN_ACTIVE("admin-active"),
    ADMIN_STANDBY("admin-standby"),

    // Orchestrator self-supervision
    ORCHESTRATOR_AGENT("orchestrator-agent"),
    ORCHESTRATOR_COORDINATOR_ACTIVE("orchestrator-coordinator-active"),
    ORCHESTRATOR_COORDINATOR_STANDBY("orchestrator-coordinator-standby"),

    // Infrastructure
    ETCD("etcd");

    private final String wire;

    RoleSpec(final String wireArg) {
        this.wire = wireArg;
    }

    public String wire() {
        return wire;
    }

    /// Returns the role for the given wire string, or throws if unknown.
    public static RoleSpec fromWire(final String wire) {
        for (RoleSpec r : values()) {
            if (r.wire.equals(wire)) {
                return r;
            }
        }
        throw new IllegalArgumentException("Unknown role: " + wire);
    }
}
