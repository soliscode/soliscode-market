package com.soliscode.market.orchestrator.manifest;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [ManifestValidator] — exercises each per-topology rule
/// from ADR-027 + Rule TOP-1 in F-036 requirements.
class ManifestValidatorTest {

    private final ManifestValidator validator = new ManifestValidator();

    @Test
    void topologyD_canonicalLayout_validates() {
        DeploymentManifest m = canonicalTopologyD();
        ManifestValidator.ValidationResult result = validator.validate(m);
        assertThat(result.valid()).as("errors: %s", result.errors()).isTrue();
    }

    @Test
    void topologyD_missingColdSpare_rejected() {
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
                    RoleSpec.RFQ_STANDBY,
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
    void topologyB_wrongHostCount_rejected() {
        DeploymentManifest m = canonicalTopologyD(); // 3 hosts
        DeploymentManifest wrongShape = new DeploymentManifest(
            m.version(), TopologyKind.B, m.region(), m.artifact(),
            m.hosts(), m.secrets(), m.observability());
        ManifestValidator.ValidationResult result = validator.validate(wrongShape);
        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).anyMatch(e -> e.contains("exactly 1 host"));
    }

    @Test
    void topologyD_dualSessionActive_rejected() {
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
                    RoleSpec.RFQ_STANDBY,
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
    void topologyD_etcdQuorum_under3_rejected() {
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
    void duplicateHostId_rejected() {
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
    void eventFeed_requiresItsSection_andAtMostOnePerVenue() {
        DeploymentManifest d = canonicalTopologyD();
        List<HostSpec> hosts = new ArrayList<>();
        for (HostSpec h : d.hosts()) {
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
                    RoleSpec.SEQUENCER_ACTIVE,
                    RoleSpec.MATCHING_PRIMARY,
                    RoleSpec.MARKET_DATA_PRIMARY,
                    RoleSpec.RFQ_ACTIVE,
                    RoleSpec.ADMIN_ACTIVE,
                    RoleSpec.ORCHESTRATOR_COORDINATOR_ACTIVE,
                    RoleSpec.ORCHESTRATOR_AGENT,
                    RoleSpec.ETCD)),
                new HostSpec("host-2", "10.1.0.11", List.of(
                    RoleSpec.SESSION_COLD_SPARE,
                    RoleSpec.SEQUENCER_STANDBY,
                    RoleSpec.MATCHING_STANDBY,
                    RoleSpec.MARKET_DATA_STANDBY,
                    RoleSpec.RFQ_STANDBY,
                    RoleSpec.AUDIT,
                    RoleSpec.ADMIN_STANDBY,
                    RoleSpec.ORCHESTRATOR_COORDINATOR_STANDBY,
                    RoleSpec.ORCHESTRATOR_AGENT,
                    RoleSpec.ETCD)),
                new HostSpec("host-3", "10.1.0.12", List.of(
                    RoleSpec.ORCHESTRATOR_AGENT,
                    RoleSpec.ETCD))),
            new SecretsSpec(SecretsSpec.Source.FILE, "/etc/market/secrets/"),
            new ObservabilitySpec(15, "http://loki.us-east-prod.internal:3100"));
    }
}
