package com.soliscode.market.orchestrator.coordinator;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.soliscode.market.orchestrator.deploy.DeployDriver.ProcessRef;
import com.soliscode.market.orchestrator.manifest.ArtifactSpec;
import com.soliscode.market.orchestrator.manifest.DeploymentManifest;
import com.soliscode.market.orchestrator.manifest.EventFeedSpec;
import com.soliscode.market.orchestrator.manifest.HostSpec;
import com.soliscode.market.orchestrator.manifest.ObservabilitySpec;
import com.soliscode.market.orchestrator.manifest.RoleSpec;
import com.soliscode.market.orchestrator.manifest.SecretsSpec;
import com.soliscode.market.orchestrator.manifest.TopologyKind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for [ManifestHostResolver] — locks in the launch command shape
/// produced by T-0091 Phase B-3 plumbing.
class ManifestHostResolverTest {

    private static final String JAR = "/path/to/market-app-boot.jar";
    private static final String OVERLAY = "/path/to/overlay.yml";
    private static final String TRANSPORT_ROOT = "/tmp/test-transport";

    private static DeploymentManifest manifestForRoles(final RoleSpec... roles) {
        return new DeploymentManifest(
            1,
            TopologyKind.B,
            "us-test",
            new ArtifactSpec(JAR, OVERLAY),
            List.of(new HostSpec("host-1", "127.0.0.1", List.of(roles))),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/secrets"),
            new ObservabilitySpec(15, null));
    }

    private static ManifestHostResolver resolverFor(final RoleSpec... rolesOnHost1) {
        return new ManifestHostResolver(
            () -> Optional.of(manifestForRoles(rolesOnHost1)),
            TRANSPORT_ROOT);
    }

    @Test
    void matching_primary_role_gets_chronicle_path_in_command() {
        ManifestHostResolver resolver = resolverFor(RoleSpec.MATCHING_PRIMARY);

        ProcessRef ref = resolver.resolve("host-1:matching-primary");

        assertThat(ref.hostId()).isEqualTo("host-1");
        assertThat(ref.role()).isEqualTo("matching-primary");
        assertThat(ref.command())
            .contains("--spring.profiles.active=matching-primary")
            .contains("--market.topology=ROLE_DRIVEN")
            .contains("--market.transport.matching-channel.type=CHRONICLE")
            .contains("--market.transport.matching-channel.chronicle-path="
                + TRANSPORT_ROOT + "/matching");
    }

    @Test
    void matching_standby_role_gets_chronicle_path_in_command() {
        ManifestHostResolver resolver = resolverFor(RoleSpec.MATCHING_STANDBY);

        ProcessRef ref = resolver.resolve("host-1:matching-standby");

        assertThat(ref.command())
            .contains("--spring.profiles.active=matching-standby")
            .contains("--market.transport.matching-channel.chronicle-path="
                + TRANSPORT_ROOT + "/matching");
    }

    @Test
    void session_active_role_gets_chronicle_path_in_command() {
        ManifestHostResolver resolver = resolverFor(RoleSpec.SESSION_ACTIVE);

        ProcessRef ref = resolver.resolve("host-1:session-active");

        assertThat(ref.command())
            .contains("--spring.profiles.active=session-active")
            .contains("--market.transport.matching-channel.chronicle-path="
                + TRANSPORT_ROOT + "/matching");
    }

    @Test
    void matching_and_session_roles_share_the_same_chronicle_path() {
        ManifestHostResolver resolver = resolverFor(
            RoleSpec.MATCHING_PRIMARY, RoleSpec.SESSION_ACTIVE);

        ProcessRef match = resolver.resolve("host-1:matching-primary");
        ProcessRef sess = resolver.resolve("host-1:session-active");

        String matchPath = pathArg(match.command());
        String sessPath = pathArg(sess.command());

        assertThat(matchPath).isEqualTo(sessPath);
    }

    @Test
    void non_matching_channel_roles_get_role_driven_but_no_matching_chronicle_path() {
        ManifestHostResolver resolver = resolverFor(RoleSpec.AUDIT);

        ProcessRef ref = resolver.resolve("host-1:audit");

        assertThat(ref.command())
            .contains("--market.topology=ROLE_DRIVEN")
            .noneMatch(arg -> arg.startsWith("--market.transport.matching-channel."));
    }

    @Test
    void every_role_gets_admin_broadcast_chronicle_args() {
        // Admin-active publishes; every other market-app role subscribes.
        // ManifestHostResolver passes the same args to all so the role-gated
        // AdminBroadcastRoleConfiguration can derive PRIMARY/TAILER from
        // the active profile.
        for (RoleSpec role : new RoleSpec[] {
                RoleSpec.ADMIN_ACTIVE,
                RoleSpec.SESSION_ACTIVE,
                RoleSpec.MATCHING_PRIMARY,
                RoleSpec.MATCHING_STANDBY,
                RoleSpec.MARKET_DATA_PRIMARY,
                RoleSpec.MARKET_DATA_STANDBY,
                RoleSpec.AUDIT,
                RoleSpec.RFQ_ACTIVE,
                RoleSpec.SEQUENCER_ACTIVE}) {
            ManifestHostResolver resolver = resolverFor(role);
            ProcessRef ref = resolver.resolve("host-1:" + role.wire());

            assertThat(ref.command())
                .as("role=%s should get admin broadcast args", role.wire())
                .contains("--market.admin.broadcast-channel.type=CHRONICLE")
                .contains("--market.admin.broadcast-channel.chronicle-path="
                    + TRANSPORT_ROOT + "/admin");
        }
    }

    @Test
    void matching_and_admin_chronicle_paths_are_distinct_subdirs() {
        ManifestHostResolver resolver = resolverFor(
            RoleSpec.MATCHING_PRIMARY, RoleSpec.ADMIN_ACTIVE);

        ProcessRef matching = resolver.resolve("host-1:matching-primary");
        ProcessRef admin = resolver.resolve("host-1:admin-active");

        String matchingPath = pathArgValue(matching.command(),
            "--market.transport.matching-channel.chronicle-path=");
        String adminPathFromMatching = pathArgValue(matching.command(),
            "--market.admin.broadcast-channel.chronicle-path=");
        String adminPathFromAdmin = pathArgValue(admin.command(),
            "--market.admin.broadcast-channel.chronicle-path=");

        // Matching channel ≠ admin broadcast channel (separate Chronicle Queue dirs)
        assertThat(matchingPath).endsWith("/matching");
        assertThat(adminPathFromMatching).endsWith("/admin");
        // Admin broadcast path is identical regardless of role — required for
        // publisher (admin-active) and subscribers (everyone else) to share
        // the same on-disk queue.
        assertThat(adminPathFromAdmin).isEqualTo(adminPathFromMatching);
    }

    private static String pathArgValue(final List<String> command, final String prefix) {
        return command.stream()
            .filter(s -> s.startsWith(prefix))
            .map(s -> s.substring(prefix.length()))
            .findFirst()
            .orElseThrow();
    }

    @Test
    void command_starts_with_java_and_required_jvm_flags() {
        ManifestHostResolver resolver = resolverFor(RoleSpec.MATCHING_PRIMARY);

        List<String> cmd = resolver.resolve("host-1:matching-primary").command();

        assertThat(cmd.get(0)).isEqualTo("java");
        // Agrona / Chronicle require these on Java 25:
        assertThat(cmd).contains("--enable-preview");
        assertThat(cmd).contains("--sun-misc-unsafe-memory-access=allow");
        assertThat(cmd).contains("--add-opens", "java.base/jdk.internal.misc=ALL-UNNAMED");
        assertThat(cmd).contains("--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED");
        assertThat(cmd).contains("-jar", JAR);
        assertThat(cmd).contains("--spring.config.additional-location=file:" + OVERLAY);
    }

    @Test
    void resolve_rejects_processId_missing_role() {
        ManifestHostResolver resolver = resolverFor(RoleSpec.MATCHING_PRIMARY);
        assertThatThrownBy(() -> resolver.resolve("host-1"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void resolve_rejects_unknown_host() {
        ManifestHostResolver resolver = resolverFor(RoleSpec.MATCHING_PRIMARY);
        assertThatThrownBy(() -> resolver.resolve("ghost-host:matching-primary"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("does not declare host");
    }

    @Test
    void resolve_rejects_role_not_declared_on_host() {
        ManifestHostResolver resolver = resolverFor(RoleSpec.MATCHING_PRIMARY);
        assertThatThrownBy(() -> resolver.resolve("host-1:audit"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("does not declare role");
    }

    @Test
    void resolve_fails_when_manifest_missing() {
        ManifestHostResolver resolver = new ManifestHostResolver(
            Optional::empty, TRANSPORT_ROOT);

        assertThatThrownBy(() -> resolver.resolve("host-1:matching-primary"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("No manifest in etcd");
    }

    @Test
    void event_feed_role_launches_the_feed_jar_with_its_kafka_settings() {
        DeploymentManifest base = manifestForRoles(RoleSpec.SEQUENCER_ACTIVE, RoleSpec.EVENT_FEED);
        DeploymentManifest manifest = new DeploymentManifest(base.version(), base.topology(), base.region(),
            base.artifact(), base.hosts(), base.secrets(), base.observability(),
            new EventFeedSpec("/path/to/market-event-feed-boot.jar", "kafka-1:9092,kafka-2:9092", "XNAS", 8097,
                null, List.of("-Xmx512m")));
        ManifestHostResolver resolver = new ManifestHostResolver(() -> Optional.of(manifest), TRANSPORT_ROOT);

        ProcessRef ref = resolver.resolve("host-1:event-feed");

        assertThat(ref.role()).isEqualTo("event-feed");
        List<String> command = ref.command();
        assertThat(command.get(command.indexOf("-jar") + 1)).isEqualTo("/path/to/market-event-feed-boot.jar");
        assertThat(command.indexOf("-Xmx512m")).isLessThan(command.indexOf("-jar"));
        assertThat(command)
            .contains("--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED")
            .contains("--spring.config.additional-location=file:" + OVERLAY)
            .contains("--server.port=8097")
            .contains("--market.event-feed.venue-id=XNAS")
            .contains("--market.event-feed.bootstrap-servers=kafka-1:9092,kafka-2:9092")
            .contains("--market.event-feed.admin-broadcast-path=" + TRANSPORT_ROOT + "/admin")
            .contains("--market.event-feed.checkpoint-file=" + TRANSPORT_ROOT + "/event-feed/feed.checkpoint")
            .doesNotContain(JAR)
            .noneMatch(arg -> arg.startsWith("--spring.profiles.active"))
            .noneMatch(arg -> arg.startsWith("--market.topology"));
    }

    @Test
    void event_feed_role_without_an_event_feed_section_is_rejected() {
        ManifestHostResolver resolver = resolverFor(RoleSpec.EVENT_FEED);

        assertThatThrownBy(() -> resolver.resolve("host-1:event-feed"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("no eventFeed section");
    }

    private static String pathArg(final List<String> command) {
        return command.stream()
            .filter(s -> s.startsWith("--market.transport.matching-channel.chronicle-path="))
            .findFirst()
            .orElseThrow();
    }
}
