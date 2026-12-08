/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.manifest;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/// Validates [DeploymentManifest]s against ADR-027's per-topology rules
/// (Rule TOP-1 in `requirements.md`).
///
/// Returns a [ValidationResult] enumerating all errors found, not the
/// first one — so operators see the whole picture instead of iterating.
///
/// **What is validated**:
///
///   - Minimum host count per topology
///   - Required roles per topology (e.g. Topology D requires
///     `session-cold-spare` and `orchestrator-coordinator-standby`)
///   - Forbidden role co-locations (e.g. ADR-025 — exactly one
///     `session-active` per region)
///   - Etcd quorum size (single node in B; 3 in C/D/E)
///   - ADR 041: in Topologies C, D and E the matching layer is an Aeron Cluster, three
///     `matching-member`s on three hosts, with no matching primary/standby and no sequencer; Topology
///     C is three full hosts
///   - Host id uniqueness
///   - At most one `event-feed`, and an `eventFeed` section when one is declared (T-0197)
///
/// **What is NOT validated**:
///
///   - Whether hosts are reachable (network concern, validated at deploy time)
///   - Whether artefacts exist on disk (deploy-time concern)
///   - Whether secrets are readable (deploy-time concern)
public final class ManifestValidator {

    /// T-0522: the highest gateway; 4095 is the admin process's producer id, and (T-0588) 4094 the
    /// deciding replica's.
    private static final int MAX_GATEWAYS = 4093;

    /// ADR 041: the shards a fill id can tell apart.
    private static final int MAX_MATCHING_SHARDS = 16;

    /// Creates a stateless manifest validator.
    public ManifestValidator() {
    }

    /// Validates a deployment manifest against the structural rules.
    ///
    /// @param m the manifest to validate
    /// @return an ok result, or one carrying the validation errors found
    public ValidationResult validate(final DeploymentManifest m) {
        List<String> errors = new ArrayList<>();

        validateHostIdUniqueness(m, errors);
        validateTopologyShape(m, errors);
        validateRoleCardinality(m, errors); // also the etcd quorum's node count
        validateNoForbiddenCoLocations(m, errors);
        validateEventFeed(m, errors);
        validateMarketDataLayer(m, errors);
        validateDropCopy(m, errors);
        validateRfq(m, errors);

        return errors.isEmpty() ? ValidationResult.ok()
            : ValidationResult.errors(errors);
    }

    private static void validateHostIdUniqueness(final DeploymentManifest m,
                                                  final List<String> errors) {
        Set<String> seen = new HashSet<>();
        for (final HostSpec h : m.hosts()) {
            if (!seen.add(h.id())) {
                errors.add("Duplicate host id: " + h.id());
            }
        }
    }

    private static void validateTopologyShape(final DeploymentManifest m, final List<String> errors) {
        int hostCount = m.hosts().size();
        switch (m.topology()) {
            case A -> {
                if (hostCount != 1) {
                    errors.add("Topology A requires exactly 1 host (got " + hostCount + ")");
                }
                // Topology A doesn't run the orchestrator at all; no role assertions.
            }
            case B -> {
                if (hostCount != 1) {
                    errors.add("Topology B requires exactly 1 host (got " + hostCount + ")");
                }
            }
            case C -> {
                // ADR 041: three full hosts, one matching cluster member each.
                if (hostCount != 3) {
                    errors.add("Topology C requires exactly 3 hosts (got " + hostCount + ")");
                }
            }
            case D -> {
                if (hostCount != 3) {
                    errors.add("Topology D requires exactly 3 hosts (got " + hostCount + ")");
                }
            }
            case E -> {
                if (hostCount < 6) {
                    errors.add("Topology E requires at least 6 hosts (got " + hostCount + ")");
                }
            }
        }
    }

    private static void validateRoleCardinality(final DeploymentManifest m, final List<String> errors) {
        if (m.topology() == TopologyKind.A) {
            return; // Topology A doesn't run the orchestrator
        }
        // T-0266: a scaled-out market-data layer takes the primary's and standby's places.
        boolean layer = m.marketData() != null;
        validateCoreRoles(m, errors, layer);
        // Per-topology standby/spare requirements (ADR-027 §Topology X tables)
        switch (m.topology()) {
            case B -> validateTopologyBStandbys(m, errors, layer);
            case C -> validateTopologyCStandbys(m, errors, layer);
            case D -> validateTopologyDStandbys(m, errors, layer);
            default -> {
                // A handled above. E is multi-region; per-region rules apply once we add a region
                // dimension. For now, accept any configuration meeting the host-count floor.
            }
        }
        validateEtcdQuorum(m, errors);
    }

    /// The roles every orchestrated topology has: one active session, the matching layer (a
    /// cluster, or B's sequencer and matching primary), a market-data primary unless a layer
    /// replaces it, and one active coordinator.
    private static void validateCoreRoles(final DeploymentManifest m, final List<String> errors,
            final boolean layer) {
        int sessionActive = countRole(m, RoleSpec.SESSION_ACTIVE);
        int sequencerActive = countRole(m, RoleSpec.SEQUENCER_ACTIVE);
        int matchingPrimary = countRole(m, RoleSpec.MATCHING_PRIMARY);
        int marketDataPrimary = countRole(m, RoleSpec.MARKET_DATA_PRIMARY);
        int coordinatorActive = countRole(m, RoleSpec.ORCHESTRATOR_COORDINATOR_ACTIVE);

        // ADR-025, T-0522 (ADR 057, section 5): exactly one active session for each gateway, 1 to N
        if (sessionActive < 1) {
            errors.add(m.topology() + " requires exactly 1 session-active (got "
                + sessionActive + ")");
        } else {
            validateGateways(m, errors);
        }
        boolean cluster = m.topology() != TopologyKind.B;
        if (cluster) {
            validateMatchingCluster(m, errors,
                sequencerActive + countRole(m, RoleSpec.SEQUENCER_STANDBY),
                matchingPrimary + countRole(m, RoleSpec.MATCHING_STANDBY));
        } else {
            if (sequencerActive != 1) {
                errors.add(m.topology() + " requires exactly 1 sequencer-active (got "
                    + sequencerActive + ")");
            }
            if (matchingPrimary < 1) {
                errors.add(m.topology() + " requires at least 1 matching-primary (got "
                    + matchingPrimary + ")");
            }
        }
        validateNeedsCluster(m, errors);
        if (marketDataPrimary < 1 && !layer) {
            errors.add(m.topology() + " requires at least 1 market-data-primary (got "
                + marketDataPrimary + ")");
        }
        if (coordinatorActive != 1) {
            errors.add(m.topology() + " requires exactly 1 orchestrator-coordinator-active (got "
                + coordinatorActive + ")");
        }
    }

    /// Topology B has same-host standbys; it requires at least one of each, and has no
    /// coordinator standby or session cold spare.
    private static void validateTopologyBStandbys(final DeploymentManifest m, final List<String> errors,
            final boolean layer) {
        if (countRole(m, RoleSpec.SEQUENCER_STANDBY) < 1) {
            errors.add("Topology B requires 1 sequencer-standby");
        }
        if (countRole(m, RoleSpec.MATCHING_STANDBY) < 1) {
            errors.add("Topology B requires 1 matching-standby");
        }
        if (countRole(m, RoleSpec.MARKET_DATA_STANDBY) < 1 && !layer) {
            errors.add("Topology B requires 1 market-data-standby");
        }
        if (countRole(m, RoleSpec.ORCHESTRATOR_COORDINATOR_STANDBY) != 0) {
            errors.add("Topology B has no orchestrator-coordinator-standby "
                + "(use Topology D for hot-standby coordinator)");
        }
        if (countRole(m, RoleSpec.SESSION_COLD_SPARE) != 0) {
            errors.add("Topology B has no session-cold-spare "
                + "(use Topology D for cold-spare session)");
        }
    }

    private static void validateTopologyCStandbys(final DeploymentManifest m, final List<String> errors,
            final boolean layer) {
        if (countRole(m, RoleSpec.MARKET_DATA_STANDBY) < 1 && !layer) {
            errors.add("Topology C requires 1 market-data-standby");
        }
        if (countRole(m, RoleSpec.ORCHESTRATOR_COORDINATOR_STANDBY) != 0) {
            errors.add("Topology C has no orchestrator-coordinator-standby");
        }
        if (countRole(m, RoleSpec.SESSION_COLD_SPARE) != 0) {
            errors.add("Topology C has no session-cold-spare");
        }
    }

    private static void validateTopologyDStandbys(final DeploymentManifest m, final List<String> errors,
            final boolean layer) {
        if (countRole(m, RoleSpec.MARKET_DATA_STANDBY) < 1 && !layer) {
            errors.add("Topology D requires 1 market-data-standby");
        }
        int coordinatorStandby = countRole(m, RoleSpec.ORCHESTRATOR_COORDINATOR_STANDBY);
        if (coordinatorStandby != 1) {
            errors.add("Topology D requires exactly 1 orchestrator-coordinator-standby "
                + "(got " + coordinatorStandby + ")");
        }
        int sessionColdSpare = countRole(m, RoleSpec.SESSION_COLD_SPARE);
        if (sessionColdSpare != m.gateways()) {
            errors.add("Topology D requires exactly 1 session-cold-spare for each gateway "
                + "(got " + sessionColdSpare + " for " + m.gateways() + ")");
        }
    }

    /// T-0522 (ADR 057, section 5): the gateways named on the session hosts are 1 to N, none missing,
    /// N at most 4093, with exactly one `session-active` each and, in Topology D, one
    /// `session-cold-spare` each. With more than one, the matching layer is a cluster, and RFQ is
    /// refused until it has its own cluster (T-0310).
    private static void validateGateways(final DeploymentManifest m, final List<String> errors) {
        int gateways = m.gateways();
        if (gateways > MAX_GATEWAYS) {
            errors.add("gateways go up to " + MAX_GATEWAYS
                + " (4094 is the deciding replica's producer id, 4095 the admin process's); got " + gateways);
            return;
        }
        for (final HostSpec host : m.hosts()) {
            boolean session = host.hasRole(RoleSpec.SESSION_ACTIVE) || host.hasRole(RoleSpec.SESSION_COLD_SPARE);
            if (host.gateway() != null && (!session || host.gateway() < 1)) {
                errors.add("Host " + host.id() + " names gateway " + host.gateway()
                    + (session ? "; gateways start at 1" : " but has no session role"));
            }
        }
        for (int gateway = 1; gateway <= gateways; gateway++) {
            int actives = countGateway(m, RoleSpec.SESSION_ACTIVE, gateway);
            if (actives != 1) {
                errors.add("gateway " + gateway + " needs exactly 1 session-active host (got " + actives + ")");
            }
            int spares = countGateway(m, RoleSpec.SESSION_COLD_SPARE, gateway);
            if (m.topology() == TopologyKind.D && spares != 1) {
                errors.add("Topology D: gateway " + gateway + " needs exactly 1 session-cold-spare host (got "
                    + spares + ")");
            }
        }
        if (gateways > 1) {
            if (m.topology() == TopologyKind.B) {
                errors.add("several gateways need a matching cluster; Topology B has none");
            }
        }
    }

    private static int countGateway(final DeploymentManifest m, final RoleSpec role, final int gateway) {
        int count = 0;
        for (final HostSpec host : m.hosts()) {
            if (host.hasRole(role) && host.gatewayOrDefault() == gateway) {
                count++;
            }
        }
        return count;
    }

    /// Etcd minimum: one node in B, a three-node quorum in C, D and E.
    private static void validateEtcdQuorum(final DeploymentManifest m, final List<String> errors) {
        int etcd = countRole(m, RoleSpec.ETCD);
        if (m.topology() == TopologyKind.B) {
            if (etcd != 1) {
                errors.add("Topology B requires exactly 1 etcd node (got " + etcd + ")");
            }
        } else if (etcd < 3) {
            // ADR 041: C's third host takes the etcd arbiter's place.
            errors.add(m.topology() + " requires 3-node etcd quorum (got "
                + etcd + ")");
        }
    }

    /// What only a matching cluster can serve: several shards (ADR 041), and an aggregation replica,
    /// which reads the members' recordings (ADR 055, T-0539). And what a matching cluster needs
    /// (T-0513, ADR 056 section 4): a gateway on one reads its state back from an aggregation
    /// replica at every start, so a cluster with a session process has at least one replica.
    private static void validateNeedsCluster(final DeploymentManifest m, final List<String> errors) {
        if (countRole(m, RoleSpec.MATCHING_MEMBER) != 0) {
            if (countRole(m, RoleSpec.SESSION_ACTIVE) + countRole(m, RoleSpec.SESSION_COLD_SPARE) > 0
                    && countRole(m, RoleSpec.AGGREGATION_REPLICA) == 0) {
                errors.add("a session process on a matching cluster reads its state back from an aggregation "
                    + "replica at every start (ADR 056): the manifest needs at least one aggregation-replica "
                    + "role, and two for a venue that must not stop for one");
            }
            return;
        }
        if (countRole(m, RoleSpec.AGGREGATION_REPLICA) > 0) {
            errors.add("aggregation-replica reads a matching cluster's recordings (ADR 055): it requires "
                + "matching-member roles");
        }
        if (m.matchingShards() > 1) {
            errors.add(m.matchingShards() + " matching shards need a matching cluster (ADR 041): "
                + "matching-member roles");
        }
    }

    /// T-0606 (ADR 064, section 6): the drop-copy role reads every shard's output, so it needs a matching cluster,
    /// and no RFQ role beside it there until RFQ has an output of its own (T-0310). Each instance names its
    /// partition and the firms it serves; a firm is in one partition, every instance of a partition serves the
    /// same firms, and firm 0 (sessions with no firm) is in none.
    private static void validateDropCopy(final DeploymentManifest m, final List<String> errors) {
        int instances = countRole(m, RoleSpec.DROP_COPY);
        if (instances == 0) {
            return;
        }
        if (countRole(m, RoleSpec.MATCHING_MEMBER) == 0) {
            errors.add("drop-copy reads every matching shard's output (ADR 064): it requires matching-member roles");
            return;
        }
        if (countRole(m, RoleSpec.RFQ_MEMBER) > 0) {
            errors.add("drop-copy cannot run with RFQ yet: the drop-copy role reads the matching shards' output, "
                + "and RFQ's trades are in RFQ's output, which it reads from T-0617");
        }
        Map<Integer, List<Integer>> firmsByPartition = new HashMap<>();
        Map<Integer, Integer> partitionByFirm = new HashMap<>();
        for (final HostSpec host : m.hosts()) {
            if (host.hasRole(RoleSpec.DROP_COPY)) {
                validateDropCopyHost(host, firmsByPartition, partitionByFirm, errors);
            }
        }
    }

    /// T-0606: one drop-copy instance's partition: named, without firm 0, the same firms as the partition's other
    /// instances, and no firm in another partition.
    private static void validateDropCopyHost(final HostSpec host, final Map<Integer, List<Integer>> firmsByPartition,
            final Map<Integer, Integer> partitionByFirm, final List<String> errors) {
        HostSpec.DropCopy spec = host.dropCopy();
        if (spec == null || spec.firms().isEmpty()) {
            errors.add("host " + host.id() + ": a drop-copy role names its partition and the firms it serves "
                + "(dropCopy.partition, dropCopy.firms)");
            return;
        }
        if (spec.firms().contains(0)) {
            errors.add("host " + host.id() + ": firm 0 (sessions with no firm) is in no drop-copy partition: its "
                + "reports would mix unrelated clients");
        }
        List<Integer> sorted = spec.firms().stream().sorted().distinct().toList();
        List<Integer> other = firmsByPartition.putIfAbsent(spec.partition(), sorted);
        if (other != null && !other.equals(sorted)) {
            errors.add("drop-copy partition " + spec.partition() + ": its instances serve different firms ("
                + other + " and " + sorted + ")");
        }
        for (final int firm : sorted) {
            Integer partition = partitionByFirm.putIfAbsent(firm, spec.partition());
            if (partition != null && partition != spec.partition()) {
                errors.add("firm " + firm + " is in drop-copy partitions " + partition + " and "
                    + spec.partition() + "; a firm is in one partition");
            }
        }
    }

    /// ADR 041: a matching cluster of three members, one per host (a majority survives the loss
    /// of any one host), and none of the roles the cluster replaces.
    private static void validateMatchingCluster(final DeploymentManifest m, final List<String> errors,
            final int sequencers, final int matchingPairs) {
        int members = countRole(m, RoleSpec.MATCHING_MEMBER);
        if (m.matchingShards() > MAX_MATCHING_SHARDS) {
            errors.add("at most " + MAX_MATCHING_SHARDS + " matching shards (got " + m.matchingShards()
                + "; ADR 041: a fill id carries the shard in four bits)");
        }
        if (members != 3) {
            errors.add(m.topology() + " requires exactly 3 matching-member (got " + members
                + "; ADR 041: one per host, so that a majority survives the loss of a host)");
        }
        if (matchingPairs != 0) {
            errors.add(m.topology() + " runs the matching layer as a cluster (ADR 041): no matching-primary "
                + "or matching-standby (got " + matchingPairs + ")");
        }
        if (sequencers != 0) {
            errors.add(m.topology() + " runs the matching layer as a cluster (ADR 041), whose log is the "
                + "sequencer: no sequencer-active or sequencer-standby (got " + sequencers + ")");
        }
    }

    private static void validateNoForbiddenCoLocations(final DeploymentManifest m,
                                                         final List<String> errors) {
        // ADR-025 — at most one session-active on any single host
        for (final HostSpec h : m.hosts()) {
            int sessionsOnHost = (int) h.roles().stream()
                .filter(r -> r == RoleSpec.SESSION_ACTIVE)
                .count();
            if (sessionsOnHost > 1) {
                errors.add("Host " + h.id() + " has " + sessionsOnHost
                    + " session-active roles; only 1 permitted (ADR-025)");
            }
        }
    }

    /// T-0197: an `event-feed` role needs the manifest's `eventFeed` section, and a venue runs at
    /// most one feed (its checkpoint and topics are per venue).
    private static void validateEventFeed(final DeploymentManifest m, final List<String> errors) {
        int feeds = countRole(m, RoleSpec.EVENT_FEED);
        if (feeds > 1) {
            errors.add("At most 1 event-feed per venue (got " + feeds + ")");
        }
        if (feeds > 0 && m.eventFeed() == null) {
            errors.add("event-feed role declared but the manifest has no eventFeed section");
        }
    }

    /// T-0266: a scaled-out market-data layer reads the matching cluster's output streams, so it
    /// needs a cluster; it has at least one slot, runs on the `market-data` hosts, and replaces the
    /// market-data primary and standby.
    private static void validateMarketDataLayer(final DeploymentManifest m, final List<String> errors) {
        MarketDataSpec layer = m.marketData();
        int hosts = countRole(m, RoleSpec.MARKET_DATA);
        if (layer == null) {
            if (hosts > 0) {
                errors.add("market-data role declared but the manifest has no marketData section");
            }
            return;
        }
        if (layer.actives() < 1) {
            errors.add("marketData.actives must be at least 1 (got " + layer.actives() + ")");
        }
        if (layer.spares() < 0) {
            errors.add("marketData.spares must not be negative (got " + layer.spares() + ")");
        }
        if (layer.processes() > MarketDataSpec.MAX_PROCESSES) {
            errors.add("at most " + MarketDataSpec.MAX_PROCESSES + " market-data processes (got "
                + layer.processes() + ")");
        }
        if (hosts == 0) {
            errors.add("marketData needs at least 1 host with the market-data role");
        }
        if (countRole(m, RoleSpec.MATCHING_MEMBER) == 0) {
            errors.add("marketData needs a matching cluster (ADR 041): its processes read the cluster's output");
        }
        int pairs = countRole(m, RoleSpec.MARKET_DATA_PRIMARY) + countRole(m, RoleSpec.MARKET_DATA_STANDBY);
        if (pairs != 0) {
            errors.add("marketData replaces market-data-primary and market-data-standby (got " + pairs + ")");
        }
    }

    /// T-0614 (ADR 066, section 7): RFQ runs only as `rfq-member` processes, one or three (a majority survives the
    /// loss of one of three), at most one on a host; the roles `rfq-active` and `rfq-standby` never ran on their own.
    private static void validateRfq(final DeploymentManifest m, final List<String> errors) {
        if (countRole(m, RoleSpec.RFQ_ACTIVE) + countRole(m, RoleSpec.RFQ_STANDBY) > 0) {
            errors.add("rfq-active and rfq-standby are removed: RFQ runs as rfq-member processes, one or three "
                + "(ADR 066)");
        }
        int members = countRole(m, RoleSpec.RFQ_MEMBER);
        if (members > 0 && countRole(m, RoleSpec.SESSION_COLD_SPARE) > 0) {
            // A spare would open RFQ's epoch at its start, under its active's producer id, and fence it: it must open
            // it only when it takes over (T-0626).
            errors.add("rfq-member cannot run beside a session-cold-spare yet: a spare's RFQ gateway opens its epoch "
                + "at its start and fences its active gateway's (T-0626)");
        }
        boolean crossesHosts = m.topology() == TopologyKind.C || m.topology() == TopologyKind.D
            || m.topology() == TopologyKind.E;
        if (members > 0 && countRole(m, RoleSpec.AUDIT) > 0 && !crossesHosts
                && countRole(m, RoleSpec.MATCHING_MEMBER) == 0) {
            // The audit role records matching's queue there, and the session process records nothing: no process
            // would read RFQ's output for audit until audit reads it itself (T-0617).
            errors.add("rfq-member cannot run beside an audit role on one host yet: the audit role records "
                + "matching's queue and no process would audit RFQ's trades (T-0617)");
        }
        if (members != 0 && members != 1 && members != 3) {
            errors.add("RFQ's cluster has one or three rfq-member (got " + members + "; ADR 066: three, so that a "
                + "majority survives the loss of one)");
        }
    }

    private static int countRole(final DeploymentManifest m, final RoleSpec role) {
        int n = 0;
        for (final HostSpec h : m.hosts()) {
            for (final RoleSpec r : h.roles()) {
                if (r == role) {
                    n++;
                }
            }
        }
        return n;
    }

    /// Result of a manifest validation. Either ok (no errors) or carries
    /// a non-empty list of error descriptions.
    ///
    /// @param valid `true` if the manifest passed validation with no errors
    /// @param errors the validation error descriptions, empty when valid
    public record ValidationResult(boolean valid, List<String> errors) {
        /// Defensively copies the error list.
        public ValidationResult {
            errors = List.copyOf(errors);
        }

        /// Returns a successful validation result with no errors.
        ///
        /// @return a valid result carrying an empty error list
        public static ValidationResult ok() {
            return new ValidationResult(true, List.of());
        }

        /// Returns a failed validation result carrying the given errors.
        ///
        /// @param errors the non-empty list of validation errors
        /// @return an invalid result carrying the errors
        public static ValidationResult errors(final List<String> errors) {
            if (errors.isEmpty()) {
                throw new IllegalArgumentException("Use ok() for empty errors list");
            }
            return new ValidationResult(false, errors);
        }
    }
}
