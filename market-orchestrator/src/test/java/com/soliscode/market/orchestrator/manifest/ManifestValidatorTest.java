/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.manifest;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [ManifestValidator] — exercises each per-topology rule
/// from ADR-027 + Rule TOP-1 in F-036 requirements.
class ManifestValidatorTest {

    /// T-0513: what a cluster with a session process and no aggregation replica is told.
    private static final String READ_BACK_NEEDS_A_REPLICA = "a session process on a matching cluster reads its "
        + "state back from an aggregation replica at every start (ADR 056): the manifest needs at least one "
        + "aggregation-replica role, and two for a venue that must not stop for one";

    private final ManifestValidator validator = new ManifestValidator();

    @Test
    @DisplayName("topology d canonical layout validates")
    void topologyDCanonicalLayoutValidates() {
        DeploymentManifest m = canonicalTopologyD();
        ManifestValidator.ValidationResult result = validator.validate(m);
        assertThat(result.valid()).as("errors: %s", result.errors()).isTrue();
    }

    @Test
    @DisplayName("topology d missing cold spare rejected")
    void topologyDMissingColdSpareRejected() {
        DeploymentManifest m = canonicalTopologyD();
        // Replace host-2's session-cold-spare with admin-active (remove cold spare)
        DeploymentManifest withoutSpare = new DeploymentManifest(
            m.version(), m.topology(), m.region(), m.artifact(),
            List.of(
                m.hosts().get(0),
                new HostSpec("host-2", "10.1.0.11", List.of(
                    RoleSpec.SEQUENCER_STANDBY,
                    RoleSpec.MATCHING_STANDBY,
                    RoleSpec.MARKET_DATA_STANDBY,
                    RoleSpec.AUDIT,
                    RoleSpec.ADMIN_STANDBY,
                    RoleSpec.ORCHESTRATOR_COORDINATOR_STANDBY,
                    RoleSpec.ORCHESTRATOR_AGENT,
                    RoleSpec.ETCD)),
                m.hosts().get(2)),
            m.secrets(), m.observability());
        ManifestValidator.ValidationResult result = validator.validate(withoutSpare);
        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).anyMatch(e -> e.contains("session-cold-spare"));
    }

    @Test
    @DisplayName("topology b wrong host count rejected")
    void topologyBWrongHostCountRejected() {
        DeploymentManifest m = canonicalTopologyD(); // 3 hosts
        DeploymentManifest wrongShape = new DeploymentManifest(
            m.version(), TopologyKind.B, m.region(), m.artifact(),
            m.hosts(), m.secrets(), m.observability());
        ManifestValidator.ValidationResult result = validator.validate(wrongShape);
        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).anyMatch(e -> e.contains("exactly 1 host"));
    }

    @Test
    @DisplayName("topology d dual session active rejected")
    void topologyDDualSessionActiveRejected() {
        DeploymentManifest m = canonicalTopologyD();
        DeploymentManifest dualSession = new DeploymentManifest(
            m.version(), m.topology(), m.region(), m.artifact(),
            List.of(
                m.hosts().get(0),
                // host-2 promoted: session-active rather than cold-spare → 2 actives
                new HostSpec("host-2", "10.1.0.11", List.of(
                    RoleSpec.SESSION_ACTIVE,
                    RoleSpec.SEQUENCER_STANDBY,
                    RoleSpec.MATCHING_STANDBY,
                    RoleSpec.MARKET_DATA_STANDBY,
                    RoleSpec.AUDIT,
                    RoleSpec.ADMIN_STANDBY,
                    RoleSpec.ORCHESTRATOR_COORDINATOR_STANDBY,
                    RoleSpec.ORCHESTRATOR_AGENT,
                    RoleSpec.ETCD)),
                m.hosts().get(2)),
            m.secrets(), m.observability());
        ManifestValidator.ValidationResult result = validator.validate(dualSession);
        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).anyMatch(e -> e.contains("session-active"));
    }

    @Test
    @DisplayName("topology d etcd quorum under 3 rejected")
    void topologyDEtcdQuorumUnder3Rejected() {
        DeploymentManifest m = canonicalTopologyD();
        // Strip etcd from host-3
        DeploymentManifest twoEtcd = new DeploymentManifest(
            m.version(), m.topology(), m.region(), m.artifact(),
            List.of(
                m.hosts().get(0),
                m.hosts().get(1),
                new HostSpec("host-3", "10.1.0.12", List.of(
                    RoleSpec.ORCHESTRATOR_AGENT))),
            m.secrets(), m.observability());
        ManifestValidator.ValidationResult result = validator.validate(twoEtcd);
        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).anyMatch(e -> e.contains("etcd"));
    }

    @Test
    @DisplayName("an aggregation replica needs a matching cluster, and is allowed beside one (T-0539)")
    void anAggregationReplicaNeedsAMatchingCluster() {
        DeploymentManifest m = canonicalTopologyD();
        // The canonical layout has a replica beside the members on host-2 and host-3.
        assertThat(m.hosts().get(1).roles()).contains(RoleSpec.MATCHING_MEMBER, RoleSpec.AGGREGATION_REPLICA);
        assertThat(validator.validate(m).errors()).noneMatch(e -> e.contains("aggregation-replica"));

        DeploymentManifest without = new DeploymentManifest(m.version(), m.topology(), m.region(), m.artifact(),
            List.of(toggled(m.hosts().get(0), RoleSpec.MATCHING_MEMBER),
                toggled(m.hosts().get(1), RoleSpec.MATCHING_MEMBER),
                toggled(m.hosts().get(2), RoleSpec.MATCHING_MEMBER)),
            m.secrets(), m.observability());
        ManifestValidator.ValidationResult result = validator.validate(without);
        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).anyMatch(e -> e.contains("aggregation-replica reads a matching cluster's "
            + "recordings"));
    }

    /// T-0513 (ADR 056, section 4): a gateway on a matching cluster reads its state back from an
    /// aggregation replica at every start, so a cluster with a session process needs one.
    @Test
    @DisplayName("a cluster with an active session and no aggregation replica is refused (ADR 056)")
    void aClusterWithAnActiveSessionAndNoReplicaIsRefused() {
        DeploymentManifest m = withoutReplicas(canonicalTopologyD());

        ManifestValidator.ValidationResult result = validator.validate(m);

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).containsExactly(READ_BACK_NEEDS_A_REPLICA);
    }

    @Test
    @DisplayName("a cluster with only a cold-spare session and no aggregation replica is refused (ADR 056)")
    void aClusterWithOnlyAColdSpareAndNoReplicaIsRefused() {
        DeploymentManifest d = withoutReplicas(canonicalTopologyD());
        DeploymentManifest spareOnly = new DeploymentManifest(d.version(), d.topology(), d.region(), d.artifact(),
            List.of(toggled(d.hosts().get(0), RoleSpec.SESSION_ACTIVE), d.hosts().get(1), d.hosts().get(2)),
            d.secrets(), d.observability());

        assertThat(validator.validate(spareOnly).errors()).contains(READ_BACK_NEEDS_A_REPLICA);

        // And with no session process at all, the cluster needs no replica.
        DeploymentManifest noSession = new DeploymentManifest(d.version(), d.topology(), d.region(), d.artifact(),
            List.of(toggled(d.hosts().get(0), RoleSpec.SESSION_ACTIVE),
                toggled(d.hosts().get(1), RoleSpec.SESSION_COLD_SPARE), d.hosts().get(2)),
            d.secrets(), d.observability());
        assertThat(validator.validate(noSession).errors()).doesNotContain(READ_BACK_NEEDS_A_REPLICA);
    }

    @Test
    @DisplayName("a cluster with a session process and one aggregation replica validates")
    void aClusterWithASessionProcessAndOneReplicaValidates() {
        DeploymentManifest d = withoutReplicas(canonicalTopologyD());
        DeploymentManifest one = new DeploymentManifest(d.version(), d.topology(), d.region(), d.artifact(),
            List.of(d.hosts().get(0), d.hosts().get(1), toggled(d.hosts().get(2), RoleSpec.AGGREGATION_REPLICA)),
            d.secrets(), d.observability());

        ManifestValidator.ValidationResult result = validator.validate(one);

        assertThat(result.valid()).as("errors: %s", result.errors()).isTrue();
    }

    @Test
    @DisplayName("a manifest with no cluster and no aggregation replica is not asked for one")
    void aManifestWithNoClusterAndNoReplicaIsUnaffected() {
        DeploymentManifest b = new DeploymentManifest(1, TopologyKind.B, "us-east-test",
            new ArtifactSpec("/a.jar", "/o.yml"),
            List.of(new HostSpec("host-1", "127.0.0.1", List.of(RoleSpec.SESSION_ACTIVE, RoleSpec.SEQUENCER_ACTIVE,
                RoleSpec.SEQUENCER_STANDBY, RoleSpec.MATCHING_PRIMARY, RoleSpec.MATCHING_STANDBY,
                RoleSpec.MARKET_DATA_PRIMARY, RoleSpec.MARKET_DATA_STANDBY, RoleSpec.ORCHESTRATOR_AGENT,
                RoleSpec.ORCHESTRATOR_COORDINATOR_ACTIVE, RoleSpec.ETCD))),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/secrets"), new ObservabilitySpec(15, null));

        ManifestValidator.ValidationResult result = validator.validate(b);

        assertThat(result.valid()).as("errors: %s", result.errors()).isTrue();
    }

    /// The manifest with the aggregation-replica role taken off every host.
    private static DeploymentManifest withoutReplicas(final DeploymentManifest m) {
        List<HostSpec> hosts = new ArrayList<>();
        for (final HostSpec host : m.hosts()) {
            hosts.add(host.roles().contains(RoleSpec.AGGREGATION_REPLICA)
                ? toggled(host, RoleSpec.AGGREGATION_REPLICA) : host);
        }
        return new DeploymentManifest(m.version(), m.topology(), m.region(), m.artifact(), hosts, m.secrets(),
            m.observability());
    }

    @Test
    @DisplayName("a cluster topology needs three members and no matching pair or sequencer")
    void aClusterTopologyNeedsThreeMembersAndNoMatchingPairOrSequencer() {
        DeploymentManifest m = canonicalTopologyD();
        DeploymentManifest legacy = new DeploymentManifest(
            m.version(), m.topology(), m.region(), m.artifact(),
            List.of(
                toggled(m.hosts().get(0), RoleSpec.MATCHING_MEMBER, RoleSpec.MATCHING_PRIMARY,
                    RoleSpec.SEQUENCER_ACTIVE),
                m.hosts().get(1),
                toggled(m.hosts().get(2), RoleSpec.MATCHING_MEMBER)),
            m.secrets(), m.observability());

        ManifestValidator.ValidationResult result = validator.validate(legacy);

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).anyMatch(e -> e.contains("exactly 3 matching-member"))
            .anyMatch(e -> e.contains("no matching-primary"))
            .anyMatch(e -> e.contains("no sequencer-active"));
    }

    @Test
    @DisplayName("topology c is three full hosts")
    void topologyCIsThreeFullHosts() {
        DeploymentManifest d = canonicalTopologyD();
        DeploymentManifest c = new DeploymentManifest(d.version(), TopologyKind.C, d.region(), d.artifact(),
            List.of(d.hosts().get(0),
                new HostSpec("host-2", "10.1.0.11", List.of(RoleSpec.MATCHING_MEMBER, RoleSpec.MARKET_DATA_STANDBY,
                    RoleSpec.ORCHESTRATOR_AGENT, RoleSpec.ETCD)),
                d.hosts().get(2)),
            d.secrets(), d.observability());
        assertThat(validator.validate(c).valid()).as("errors: %s", validator.validate(c).errors()).isTrue();

        DeploymentManifest twoHosts = new DeploymentManifest(c.version(), c.topology(), c.region(), c.artifact(),
            c.hosts().subList(0, 2), c.secrets(), c.observability());
        assertThat(validator.validate(twoHosts).errors()).anyMatch(e -> e.contains("exactly 3 hosts"))
            .anyMatch(e -> e.contains("exactly 3 matching-member"));
    }

    /// The host with each of `toggle` removed if it has it, added if not.
    private static HostSpec toggled(final HostSpec host, final RoleSpec... toggle) {
        List<RoleSpec> roles = new ArrayList<>(host.roles());
        for (final RoleSpec role : toggle) {
            if (!roles.remove(role)) {
                roles.add(role);
            }
        }
        return new HostSpec(host.id(), host.address(), roles);
    }

    @Test
    @DisplayName("duplicate host id rejected")
    void duplicateHostIdRejected() {
        DeploymentManifest m = canonicalTopologyD();
        DeploymentManifest dup = new DeploymentManifest(
            m.version(), m.topology(), m.region(), m.artifact(),
            List.of(
                m.hosts().get(0),
                new HostSpec("host-1", "10.1.0.11", List.of(RoleSpec.ORCHESTRATOR_AGENT)),
                m.hosts().get(2)),
            m.secrets(), m.observability());
        ManifestValidator.ValidationResult result = validator.validate(dup);
        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).anyMatch(e -> e.contains("Duplicate host id"));
    }

    @Test
    @DisplayName("event feed requires its section and at most one per venue")
    void eventFeedRequiresItsSectionAndAtMostOnePerVenue() {
        DeploymentManifest d = canonicalTopologyD();
        List<HostSpec> hosts = new ArrayList<>();
        for (final HostSpec h : d.hosts()) {
            List<RoleSpec> roles = new ArrayList<>(h.roles());
            roles.add(RoleSpec.EVENT_FEED);
            hosts.add(new HostSpec(h.id(), h.address(), roles));
        }
        DeploymentManifest twoFeedsNoSection = new DeploymentManifest(d.version(), d.topology(), d.region(),
            d.artifact(), hosts, d.secrets(), d.observability());

        ManifestValidator.ValidationResult result = validator.validate(twoFeedsNoSection);

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).anyMatch(e -> e.contains("At most 1 event-feed"))
            .anyMatch(e -> e.contains("no eventFeed section"));

        List<HostSpec> oneFeed = new ArrayList<>(d.hosts());
        List<RoleSpec> roles = new ArrayList<>(oneFeed.get(0).roles());
        roles.add(RoleSpec.EVENT_FEED);
        oneFeed.set(0, new HostSpec(oneFeed.get(0).id(), oneFeed.get(0).address(), roles));
        DeploymentManifest valid = new DeploymentManifest(d.version(), d.topology(), d.region(), d.artifact(),
            oneFeed, d.secrets(), d.observability(),
            new EventFeedSpec("/opt/market-event-feed-boot.jar", "kafka:9092", "XNAS", 8097, null, null));
        assertThat(validator.validate(valid).valid()).isTrue();
    }

    /// Topology D as ADR 027 and ADR 041 have it, with an aggregation replica on each host that does
    /// not hold the active session (T-0513, ADR 056): the gateways read their state back from one.
    @Test
    @DisplayName("T-0522: several gateways need one active and, in D, one spare each, numbered 1 to N; RFQ runs with "
        + "them")
    void severalGatewaysAreChecked() {
        DeploymentManifest base = canonicalTopologyD();
        List<HostSpec> hosts = new java.util.ArrayList<>();
        for (final HostSpec host : base.hosts()) {
            hosts.add(new HostSpec(host.id(), host.address(), host.roles().stream()
                .filter(r -> r != RoleSpec.RFQ_MEMBER).toList()));
        }
        hosts.add(new HostSpec("host-4", "10.1.0.13", List.of(RoleSpec.SESSION_ACTIVE, RoleSpec.ORCHESTRATOR_AGENT),
            2));
        DeploymentManifest noSpare = with(base, hosts);
        assertThat(validator.validate(noSpare).errors())
            .anyMatch(e -> e.contains("gateway 2 needs exactly 1 session-cold-spare"));

        hosts.add(new HostSpec("host-5", "10.1.0.14", List.of(RoleSpec.SESSION_COLD_SPARE,
            RoleSpec.ORCHESTRATOR_AGENT), 2));
        assertThat(validator.validate(with(base, hosts)).errors()).noneMatch(e -> e.contains("gateway"));

        List<HostSpec> withRfq = new java.util.ArrayList<>(base.hosts());
        withRfq.addAll(hosts.subList(3, 5));
        // T-0614 (ADR 066): RFQ's cluster serves several gateways (Topology D's spares are refused beside it, T-0626).
        assertThat(validator.validate(with(base, withRfq)).errors())
            .noneMatch(e -> e.contains("RFQ cannot run with several gateways"));

        List<HostSpec> gap = new java.util.ArrayList<>(hosts.subList(0, 3));
        gap.add(new HostSpec("host-4", "10.1.0.13", List.of(RoleSpec.SESSION_ACTIVE, RoleSpec.ORCHESTRATOR_AGENT),
            3));
        gap.add(new HostSpec("host-5", "10.1.0.14", List.of(RoleSpec.SESSION_COLD_SPARE,
            RoleSpec.ORCHESTRATOR_AGENT), 3));
        gap.add(new HostSpec("host-6", "10.1.0.15", List.of(RoleSpec.ORCHESTRATOR_AGENT), 2));
        assertThat(validator.validate(with(base, gap)).errors())
            .anyMatch(e -> e.contains("gateway 2 needs exactly 1 session-active host (got 0)"))
            .anyMatch(e -> e.contains("Host host-6 names gateway 2 but has no session role"));

        List<HostSpec> tooMany = new java.util.ArrayList<>(hosts.subList(0, 3));
        tooMany.add(new HostSpec("host-4", "10.1.0.13", List.of(RoleSpec.SESSION_ACTIVE), 4094));
        assertThat(validator.validate(with(base, tooMany)).errors())
            .anyMatch(e -> e.contains("gateways go up to 4093 (4094 is the deciding replica's producer id"));

        List<HostSpec> zero = new java.util.ArrayList<>(hosts);
        zero.add(new HostSpec("host-8", "10.1.0.17", List.of(RoleSpec.SESSION_COLD_SPARE), 0));
        assertThat(validator.validate(with(base, zero)).errors()).anyMatch(e -> e.contains("gateways start at 1"));

        DeploymentManifest b = new DeploymentManifest(1, TopologyKind.B, "r", base.artifact(), List.of(
            new HostSpec("b-1", "10.2.0.1", List.of(RoleSpec.SESSION_ACTIVE)),
            new HostSpec("b-2", "10.2.0.2", List.of(RoleSpec.SESSION_ACTIVE), 2)), base.secrets(),
            base.observability());
        assertThat(validator.validate(b).errors()).anyMatch(e -> e.contains("Topology B has none"));
    }

    @Test
    @DisplayName("T-0606: drop-copy partitions name their firms, once each, never firm 0, on a cluster without RFQ")
    void dropCopyPartitions() {
        DeploymentManifest base = canonicalTopologyD();
        List<HostSpec> hosts = base.hosts();
        assertThat(validator.validate(with(base, List.of(noRfq(hosts.get(0), null),
            noRfq(hosts.get(1), new HostSpec.DropCopy(0, List.of(5, 6), null)),
            noRfq(hosts.get(2), new HostSpec.DropCopy(0, List.of(6, 5), null))))).errors()).isEmpty();

        assertThat(validator.validate(with(base, List.of(noRfq(hosts.get(0), new HostSpec.DropCopy(0, List.of(5, 6),
            null)), noRfq(hosts.get(1), new HostSpec.DropCopy(0, List.of(5), null)),
            noRfq(hosts.get(2), new HostSpec.DropCopy(1, List.of(6, 0), null))))).errors()).containsExactly(
            "drop-copy partition 0: its instances serve different firms ([5, 6] and [5])",
            "host host-3: firm 0 (sessions with no firm) is in no drop-copy partition: its reports would mix "
                + "unrelated clients",
            "firm 6 is in drop-copy partitions 0 and 1; a firm is in one partition");

        HostSpec unnamed = new HostSpec("host-3", hosts.get(2).address(), dropCopyRoles(hosts.get(2)),
            hosts.get(2).gateway(), hosts.get(2).orderEntryPort());
        assertThat(validator.validate(with(base, List.of(noRfq(hosts.get(0), null), noRfq(hosts.get(1), null),
            unnamed))).errors()).containsExactly("host host-3: a drop-copy role names its partition and the firms "
                + "it serves (dropCopy.partition, dropCopy.firms)");

    }

    @Test
    @DisplayName("T-0617 (ADR 067, section 9): drop-copy runs beside rfq-member, reading RFQ's output")
    void dropCopyRunsBesideRfq() {
        DeploymentManifest base = canonicalTopologyD();
        List<HostSpec> hosts = base.hosts();
        // The only refusal is the spare's beside RFQ (T-0626), which canonical Topology D has.
        List<RoleSpec> first = new java.util.ArrayList<>(hosts.get(0).roles());
        first.add(RoleSpec.RFQ_MEMBER);
        assertThat(validator.validate(with(base, List.of(new HostSpec("host-1", hosts.get(0).address(), first),
            hosts.get(1), new HostSpec("host-3", hosts.get(2).address(), dropCopyRoles(hosts.get(2)), null, null,
                new HostSpec.DropCopy(0, List.of(5), null))))).errors()).containsExactly(
            "rfq-member cannot run beside a session-cold-spare yet: a spare's RFQ gateway opens its epoch "
                + "at its start and fences its active gateway's (T-0626)");
    }

    /// The host without RFQ roles, with a drop-copy role if `spec` is given.
    private static HostSpec noRfq(final HostSpec host, final HostSpec.@Nullable DropCopy spec) {
        List<RoleSpec> roles = new java.util.ArrayList<>(host.roles().stream()
            .filter(r -> r != RoleSpec.RFQ_MEMBER).toList());
        if (spec != null) {
            roles.add(RoleSpec.DROP_COPY);
        }
        return new HostSpec(host.id(), host.address(), roles, host.gateway(), host.orderEntryPort(), spec);
    }

    private static List<RoleSpec> dropCopyRoles(final HostSpec host) {
        List<RoleSpec> roles = new java.util.ArrayList<>(host.roles().stream()
            .filter(r -> r != RoleSpec.RFQ_MEMBER).toList());
        roles.add(RoleSpec.DROP_COPY);
        return roles;
    }

    private static DeploymentManifest with(final DeploymentManifest base, final List<HostSpec> hosts) {
        return new DeploymentManifest(base.version(), base.topology(), base.region(), base.artifact(), hosts,
            base.secrets(), base.observability(), base.eventFeed(), base.matchingShards(), base.marketData());
    }

    @Test
    @DisplayName("T-0614: RFQ runs as one or three rfq-member; rfq-active and rfq-standby are refused")
    void rfqRunsAsOneOrThreeMembers() {
        DeploymentManifest base = withRfqMembers(canonicalTopologyD(), 3);
        assertThat(validator.validate(base).errors()).as("T-0626: not beside a spare yet")
            .contains("rfq-member cannot run beside a session-cold-spare yet: a spare's RFQ gateway opens its epoch "
                + "at its start and fences its active gateway's (T-0626)");
        assertThat(validator.validate(base).errors()).filteredOn(e -> e.contains("rfq")).hasSize(1);

        List<HostSpec> two = new java.util.ArrayList<>(base.hosts().subList(0, 2));
        two.add(noRfq(base.hosts().get(2), null));
        assertThat(validator.validate(with(base, two)).errors())
            .contains("RFQ's cluster has one or three rfq-member (got 2; ADR 066: three, so that a majority survives "
                + "the loss of one)");

        List<HostSpec> old = new java.util.ArrayList<>(base.hosts());
        HostSpec third = base.hosts().get(2);
        List<RoleSpec> roles = new java.util.ArrayList<>(third.roles());
        roles.add(RoleSpec.RFQ_ACTIVE);
        old.set(2, new HostSpec(third.id(), third.address(), roles));
        assertThat(validator.validate(with(base, old)).errors())
            .contains("rfq-active and rfq-standby are removed: RFQ runs as rfq-member processes, one or three "
                + "(ADR 066)");
    }

    @Test
    @DisplayName("T-0617 (ADR 067, section 4): rfq-member runs beside a one-host audit role, which audits RFQ")
    void rfqRunsBesideAOneHostAuditRole() {
        DeploymentManifest base = canonicalTopologyD();
        HostSpec host = new HostSpec("host-1", "10.1.0.10", List.of(RoleSpec.SESSION_ACTIVE, RoleSpec.SEQUENCER_ACTIVE,
            RoleSpec.MATCHING_PRIMARY, RoleSpec.MARKET_DATA_PRIMARY, RoleSpec.SEQUENCER_STANDBY,
            RoleSpec.MATCHING_STANDBY, RoleSpec.MARKET_DATA_STANDBY, RoleSpec.AUDIT, RoleSpec.ADMIN_ACTIVE,
            RoleSpec.RFQ_MEMBER, RoleSpec.ORCHESTRATOR_AGENT, RoleSpec.ORCHESTRATOR_COORDINATOR_ACTIVE, RoleSpec.ETCD));
        DeploymentManifest oneHost = new DeploymentManifest(base.version(), TopologyKind.B, base.region(),
            base.artifact(), List.of(host), base.secrets(), base.observability());
        assertThat(validator.validate(oneHost).errors()).isEmpty();
    }

    /// The manifest with an rfq-member on its first `count` hosts.
    private static DeploymentManifest withRfqMembers(final DeploymentManifest base, final int count) {
        List<HostSpec> hosts = new java.util.ArrayList<>();
        for (int i = 0; i < base.hosts().size(); i++) {
            HostSpec host = base.hosts().get(i);
            List<RoleSpec> roles = new java.util.ArrayList<>(host.roles());
            if (i < count) {
                roles.add(RoleSpec.RFQ_MEMBER);
            }
            hosts.add(new HostSpec(host.id(), host.address(), roles, host.gateway(), host.orderEntryPort()));
        }
        return with(base, hosts);
    }

    private static DeploymentManifest canonicalTopologyD() {
        return new DeploymentManifest(
            1,
            TopologyKind.D,
            "us-east-prod",
            new ArtifactSpec("/var/lib/market/artifacts/market-app-1.0.jar",
                "/etc/market/overlays/us-east-prod.yml"),
            List.of(
                new HostSpec("host-1", "10.1.0.10", List.of(
                    RoleSpec.SESSION_ACTIVE,
                    RoleSpec.MATCHING_MEMBER,
                    RoleSpec.MARKET_DATA_PRIMARY,
                    RoleSpec.ADMIN_ACTIVE,
                    RoleSpec.ORCHESTRATOR_COORDINATOR_ACTIVE,
                    RoleSpec.ORCHESTRATOR_AGENT,
                    RoleSpec.ETCD)),
                new HostSpec("host-2", "10.1.0.11", List.of(
                    RoleSpec.SESSION_COLD_SPARE,
                    RoleSpec.MATCHING_MEMBER,
                    RoleSpec.AGGREGATION_REPLICA,
                    RoleSpec.MARKET_DATA_STANDBY,
                    RoleSpec.AUDIT,
                    RoleSpec.ADMIN_STANDBY,
                    RoleSpec.ORCHESTRATOR_COORDINATOR_STANDBY,
                    RoleSpec.ORCHESTRATOR_AGENT,
                    RoleSpec.ETCD)),
                new HostSpec("host-3", "10.1.0.12", List.of(
                    RoleSpec.MATCHING_MEMBER,
                    RoleSpec.AGGREGATION_REPLICA,
                    RoleSpec.ORCHESTRATOR_AGENT,
                    RoleSpec.ETCD))),
            new SecretsSpec(SecretsSpec.Source.FILE, "/etc/market/secrets/"),
            new ObservabilitySpec(15, "http://loki.us-east-prod.internal:3100"));
    }
}
