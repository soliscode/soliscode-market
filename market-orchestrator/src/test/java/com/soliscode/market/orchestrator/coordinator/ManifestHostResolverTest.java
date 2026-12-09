/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.coordinator;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.orchestrator.deploy.DeployDriver.ProcessRef;
import com.soliscode.market.orchestrator.manifest.ArtifactSpec;
import com.soliscode.market.orchestrator.manifest.DeploymentManifest;
import com.soliscode.market.orchestrator.manifest.EventFeedSpec;
import com.soliscode.market.orchestrator.manifest.HostSpec;
import com.soliscode.market.orchestrator.manifest.MarketDataSpec;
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
    private static final String RFQ_OUTPUT = "market.rfq.output.";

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
    @DisplayName("matching primary role gets chronicle path in command")
    void matchingPrimaryRoleGetsChroniclePathInCommand() {
        ManifestHostResolver resolver = resolverFor(RoleSpec.MATCHING_PRIMARY);

        ProcessRef ref = resolver.resolve("host-1:matching-primary");

        assertThat(ref.hostId()).isEqualTo("host-1");
        assertThat(ref.role()).isEqualTo("matching-primary");
        assertThat(ref.command())
            .contains("--spring.profiles.active=matching-primary")
            .contains("--market.topology=ROLE_DRIVEN")
            .contains("-Dmarket.topology=ROLE_DRIVEN")
            .contains("--market.transport.matching-channel.type=CHRONICLE")
            .contains("--market.transport.matching-channel.chronicle-path="
                + TRANSPORT_ROOT + "/matching");
    }

    @Test
    @DisplayName("matching standby role gets chronicle path in command")
    void matchingStandbyRoleGetsChroniclePathInCommand() {
        ManifestHostResolver resolver = resolverFor(RoleSpec.MATCHING_STANDBY);

        ProcessRef ref = resolver.resolve("host-1:matching-standby");

        assertThat(ref.command())
            .contains("--spring.profiles.active=matching-standby")
            .contains("--market.transport.matching-channel.chronicle-path="
                + TRANSPORT_ROOT + "/matching");
    }

    @Test
    @DisplayName("session active role gets chronicle path in command")
    void sessionActiveRoleGetsChroniclePathInCommand() {
        ManifestHostResolver resolver = resolverFor(RoleSpec.SESSION_ACTIVE);

        ProcessRef ref = resolver.resolve("host-1:session-active");

        assertThat(ref.command())
            .contains("--spring.profiles.active=session-active")
            .contains("--market.transport.matching-channel.chronicle-path="
                + TRANSPORT_ROOT + "/matching");
    }

    @Test
    @DisplayName("matching and session roles share the same chronicle path")
    void matchingAndSessionRolesShareTheSameChroniclePath() {
        ManifestHostResolver resolver = resolverFor(
            RoleSpec.MATCHING_PRIMARY, RoleSpec.SESSION_ACTIVE);

        ProcessRef match = resolver.resolve("host-1:matching-primary");
        ProcessRef sess = resolver.resolve("host-1:session-active");

        String matchPath = pathArg(match.command());
        String sessPath = pathArg(sess.command());

        assertThat(matchPath).isEqualTo(sessPath);
    }

    @Test
    @DisplayName("non matching channel roles get role driven but no matching chronicle path")
    void nonMatchingChannelRolesGetRoleDrivenButNoMatchingChroniclePath() {
        ManifestHostResolver resolver = resolverFor(RoleSpec.RFQ_ACTIVE);

        ProcessRef ref = resolver.resolve("host-1:rfq-active");

        assertThat(ref.command())
            .contains("--market.topology=ROLE_DRIVEN")
            .noneMatch(arg -> arg.startsWith("--market.transport.matching-channel."));
    }

    /// T-0307 (ADR 049 §4): on one host, the audit role records audit trade records from matching's
    /// Chronicle events queue, and the session process does not.
    @Test
    @DisplayName("on one host the audit role records from matchings queue and the session process does not")
    void onOneHostTheAuditRoleRecordsFromMatchingsQueueAndTheSessionProcessDoesNot() {
        ManifestHostResolver resolver = resolverFor(RoleSpec.AUDIT, RoleSpec.SESSION_ACTIVE);

        assertThat(resolver.resolve("host-1:audit").command())
            .contains("--market.audit.record=true")
            .contains("--market.transport.matching-channel.type=CHRONICLE")
            .contains("--market.transport.matching-channel.chronicle-path=" + TRANSPORT_ROOT + "/matching");
        assertThat(resolver.resolve("host-1:session-active").command()).contains("--market.audit.record=false");
    }

    /// T-0307: with no audit role, the session process records (fed by its pollers).
    @Test
    @DisplayName("with no audit role the session process records")
    void withNoAuditRoleTheSessionProcessRecords() {
        ManifestHostResolver resolver = resolverFor(RoleSpec.SESSION_ACTIVE);

        assertThat(resolver.resolve("host-1:session-active").command()).contains("--market.audit.record=true");
    }

    @Test
    @DisplayName("every role gets admin broadcast chronicle args")
    void everyRoleGetsAdminBroadcastChronicleArgs() {
        // Admin-active publishes; every other market-app role subscribes.
        // ManifestHostResolver passes the same args to all so the role-gated
        // AdminBroadcastRoleConfiguration can derive PRIMARY/TAILER from
        // the active profile.
        for (final RoleSpec role : new RoleSpec[] {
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
    @DisplayName("matching and admin chronicle paths are distinct subdirs")
    void matchingAndAdminChroniclePathsAreDistinctSubdirs() {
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
    @DisplayName("command starts with java and required jvm flags")
    void commandStartsWithJavaAndRequiredJvmFlags() {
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
    @DisplayName("resolve rejects process id missing role")
    void resolveRejectsProcessIdMissingRole() {
        ManifestHostResolver resolver = resolverFor(RoleSpec.MATCHING_PRIMARY);
        assertThatThrownBy(() -> resolver.resolve("host-1"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("resolve rejects unknown host")
    void resolveRejectsUnknownHost() {
        ManifestHostResolver resolver = resolverFor(RoleSpec.MATCHING_PRIMARY);
        assertThatThrownBy(() -> resolver.resolve("ghost-host:matching-primary"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("does not declare host");
    }

    @Test
    @DisplayName("resolve rejects role not declared on host")
    void resolveRejectsRoleNotDeclaredOnHost() {
        ManifestHostResolver resolver = resolverFor(RoleSpec.MATCHING_PRIMARY);
        assertThatThrownBy(() -> resolver.resolve("host-1:audit"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("does not declare role");
    }

    @Test
    @DisplayName("resolve fails when manifest missing")
    void resolveFailsWhenManifestMissing() {
        ManifestHostResolver resolver = new ManifestHostResolver(
            Optional::empty, TRANSPORT_ROOT);

        assertThatThrownBy(() -> resolver.resolve("host-1:matching-primary"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("No manifest in etcd");
    }

    @Test
    @DisplayName("event feed role launches the feed jar with its kafka settings")
    void eventFeedRoleLaunchesTheFeedJarWithItsKafkaSettings() {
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
            .noneMatch(arg -> arg.startsWith("--market.topology"))
            .as("T-0524: off a cluster the feed reads the queues").noneMatch(arg -> arg.startsWith(
                "--market.event-feed.cluster."));
    }

    @Test
    @DisplayName("T-0524: on a matching cluster the event feed gets every shard's members and a replay endpoint")
    void onAClusterTheEventFeedGetsTheShardsAndAReplayEndpoint() {
        DeploymentManifest shards = twoShards();
        List<HostSpec> hosts = new java.util.ArrayList<>(shards.hosts());
        hosts.add(new HostSpec("host-4", "10.0.0.4", List.of(RoleSpec.EVENT_FEED)));
        DeploymentManifest manifest = new DeploymentManifest(shards.version(), shards.topology(), shards.region(),
            shards.artifact(), hosts, shards.secrets(), shards.observability(),
            new EventFeedSpec("/path/to/market-event-feed-boot.jar", "kafka-1:9092", "XNAS", 8097, null, List.of()),
            2);
        ManifestHostResolver resolver = new ManifestHostResolver(() -> Optional.of(manifest), TRANSPORT_ROOT, 41000);

        var feed = args(resolver, "host-4:event-feed");
        String f = "market.event-feed.cluster.";
        assertThat(feed).containsEntry(f + "shards", "2")
            .containsEntry(f + "ingress-endpoints", "0=10.0.0.1:41501,1=10.0.0.2:41511,2=10.0.0.3:41521")
            .containsEntry(f + "shard-1.ingress-endpoints", "0=10.0.0.1:41601,1=10.0.0.2:41611,2=10.0.0.3:41621");
        assertThat(feed.get(f + "replay-endpoint")).startsWith("10.0.0.4:");
    }

    @Test
    @DisplayName("event feed role without an event feed section is rejected")
    void eventFeedRoleWithoutAnEventFeedSectionIsRejected() {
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

    // ---- T-0092: Topology C+ channels over Aeron ----

    /// Two hosts: the session, admin and a matching primary on host-1; the matching standby,
    /// market data and audit on host-2.
    private static DeploymentManifest topologyC() {
        return new DeploymentManifest(
            1,
            TopologyKind.C,
            "us-test",
            new ArtifactSpec(JAR, OVERLAY),
            List.of(
                new HostSpec("host-1", "10.0.0.1", List.of(RoleSpec.SESSION_ACTIVE, RoleSpec.ADMIN_ACTIVE,
                    RoleSpec.MATCHING_PRIMARY, RoleSpec.SEQUENCER_ACTIVE)),
                new HostSpec("host-2", "10.0.0.2", List.of(RoleSpec.MATCHING_STANDBY,
                    RoleSpec.MARKET_DATA_PRIMARY, RoleSpec.AUDIT))),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/secrets"),
            new ObservabilitySpec(15, null));
    }

    private static java.util.Map<String, String> args(final ManifestHostResolver resolver, final String processId) {
        java.util.Map<String, String> args = new java.util.LinkedHashMap<>();
        for (final String arg : resolver.resolve(processId).command()) {
            int eq = arg.indexOf('=');
            if (arg.startsWith("--") && eq > 0) {
                args.put(arg.substring(2, eq), arg.substring(eq + 1));
            }
        }
        return args;
    }

    @Test
    @DisplayName("in topology c the matching channel and the admin broadcast run over aeron not chronicle")
    void inTopologyCTheMatchingChannelAndTheAdminBroadcastRunOverAeronNotChronicle() {
        ManifestHostResolver resolver = new ManifestHostResolver(() -> Optional.of(topologyC()), TRANSPORT_ROOT, 41000);

        for (final String process : List.of("host-1:session-active", "host-1:admin-active", "host-1:matching-primary",
                "host-2:matching-standby")) {
            assertThat(args(resolver, process))
                .as(process)
                .containsEntry("market.transport.matching-channel.type", "AERON")
                .containsEntry("market.admin.broadcast-channel.type", "AERON")
                .doesNotContainKey("market.transport.matching-channel.chronicle-path")
                .doesNotContainKey("market.admin.broadcast-channel.chronicle-path");
        }
        assertThat(args(resolver, "host-2:audit"))
            .containsEntry("market.admin.broadcast-channel.type", "AERON")
            .doesNotContainKey("market.transport.matching-channel.type");
    }

    @Test
    @DisplayName("in topology c every publisher sends to every subscribers own endpoint")
    void inTopologyCEveryPublisherSendsToEverySubscribersOwnEndpoint() {
        ManifestHostResolver resolver = new ManifestHostResolver(() -> Optional.of(topologyC()), TRANSPORT_ROOT, 41000);
        String m = "market.transport.matching-channel.aeron.";
        String b = "market.admin.broadcast-channel.aeron.";
        var session = args(resolver, "host-1:session-active");
        var admin = args(resolver, "host-1:admin-active");
        var primary = args(resolver, "host-1:matching-primary");
        var standby = args(resolver, "host-2:matching-standby");
        var audit = args(resolver, "host-2:audit");

        // Commands: each session-side process sends to both matching processes' endpoints.
        assertThat(session.get(m + "commands-channel")).isEqualTo("aeron:udp?control-mode=manual");
        assertThat(List.of(session.get(m + "commands-destinations").split(",")))
            .containsExactly(primary.get(m + "commands-channel"), standby.get(m + "commands-channel"));
        assertThat(admin.get(m + "commands-destinations")).isEqualTo(session.get(m + "commands-destinations"));
        assertThat(standby.get(m + "commands-channel")).startsWith("aeron:udp?endpoint=10.0.0.2:");

        // Events: each matching process sends to the session and the admin process.
        assertThat(List.of(primary.get(m + "events-destinations").split(",")))
            .containsExactly(session.get(m + "events-channel"), admin.get(m + "events-channel"));
        assertThat(standby.get(m + "events-destinations")).isEqualTo(primary.get(m + "events-destinations"));

        // The admin broadcast: the writer sends to every reader; every reader asks the writer.
        assertThat(admin.get(b + "broadcast-channel")).isEqualTo("aeron:udp?control-mode=manual");
        assertThat(List.of(admin.get(b + "broadcast-destinations").split(",")))
            .contains(session.get(b + "broadcast-channel"), primary.get(b + "broadcast-channel"),
                standby.get(b + "broadcast-channel"), audit.get(b + "broadcast-channel"))
            .doesNotContain(admin.get(b + "broadcast-channel"));
        assertThat(List.of(session, primary, standby, audit))
            .allSatisfy(reader -> assertThat(reader.get(b + "request-channel"))
                .isEqualTo(admin.get(b + "request-channel")));
    }

    @Test
    @DisplayName("in topology c no two channels of one host share a port")
    void inTopologyCNoTwoChannelsOfOneHostShareAPort() {
        ManifestHostResolver resolver = new ManifestHostResolver(() -> Optional.of(topologyC()), TRANSPORT_ROOT, 41000);
        java.util.Set<String> subscribed = new java.util.HashSet<>();
        for (final String process : List.of("host-1:session-active", "host-1:admin-active", "host-1:matching-primary",
                "host-2:matching-standby", "host-2:market-data-primary", "host-2:audit")) {
            for (final var entry : args(resolver, process).entrySet()) {
                if (entry.getKey().endsWith("-channel") && entry.getValue().startsWith("aeron:udp?endpoint=")
                        && !entry.getKey().endsWith("request-channel")) {
                    assertThat(subscribed.add(entry.getValue())).as("%s %s", process, entry.getKey()).isTrue();
                }
            }
        }
        assertThat(subscribed).as("session 2, admin 1, each matching 2, market data 1, audit 1").hasSize(9);
    }

    @Test
    @DisplayName("in topology b the channels stay on chronicle")
    void inTopologyBTheChannelsStayOnChronicle() {
        ManifestHostResolver resolver = resolverFor(RoleSpec.SESSION_ACTIVE, RoleSpec.MATCHING_PRIMARY);

        assertThat(args(resolver, "host-1:session-active"))
            .containsEntry("market.transport.matching-channel.type", "CHRONICLE")
            .containsEntry("market.admin.broadcast-channel.type", "CHRONICLE");
    }

    @Test
    @DisplayName("a cold spare session is a session process in cold spare mode watching the regions binding")
    void aColdSpareSessionIsASessionProcessInColdSpareModeWatchingTheRegionsBinding() {
        DeploymentManifest d = new DeploymentManifest(1, TopologyKind.D, "us-test", new ArtifactSpec(JAR, OVERLAY),
            List.of(new HostSpec("host-1", "10.0.0.1", List.of(RoleSpec.SESSION_ACTIVE, RoleSpec.MATCHING_PRIMARY)),
                new HostSpec("host-2", "10.0.0.2", List.of(RoleSpec.SESSION_COLD_SPARE))),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/secrets"), new ObservabilitySpec(15, null));
        ManifestHostResolver resolver = new ManifestHostResolver(() -> Optional.of(d), TRANSPORT_ROOT, 41000,
            "http://etcd:2379", "/market/orchestrator/session/");
        String m = "market.transport.matching-channel.aeron.";

        var spare = args(resolver, "host-2:session-cold-spare");

        assertThat(spare)
            .containsEntry("spring.profiles.active", "session-active")
            .containsEntry("market.session.mode", "COLD_SPARE")
            .containsEntry("market.session.cold-spare.host-id", "host-2")
            .containsEntry("market.session.cold-spare.region", "us-test")
            .containsEntry("market.session.cold-spare.etcd-endpoints", "http://etcd:2379")
            .containsEntry("market.transport.matching-channel.type", "AERON");
        assertThat(spare.get(m + "events-channel")).startsWith("aeron:udp?endpoint=10.0.0.2:");
        assertThat(List.of(args(resolver, "host-1:matching-primary").get(m + "events-destinations").split(",")))
            .as("the matching engine sends its events to the cold spare too")
            .contains(spare.get(m + "events-channel"));
        assertThat(args(resolver, "host-1:matching-primary"))
            .as("the matching lease is held in the orchestrator's etcd")
            .containsEntry("market.lease.type", "ETCD")
            .containsEntry("market.lease.etcd.endpoints", "http://etcd:2379");
        assertThat(spare).doesNotContainKey("market.lease.type");
    }

    // ---- ADR 041: the matching layer as a cluster ----

    /// Three hosts, a matching member on each; the session (with a cold spare on host-2) and admin
    /// processes are its producers.
    private static DeploymentManifest clusterTopology() {
        return new DeploymentManifest(1, TopologyKind.D, "us-test", new ArtifactSpec(JAR, OVERLAY),
            List.of(
                new HostSpec("host-1", "10.0.0.1", List.of(RoleSpec.SESSION_ACTIVE, RoleSpec.ADMIN_ACTIVE,
                    RoleSpec.MATCHING_MEMBER)),
                new HostSpec("host-2", "10.0.0.2", List.of(RoleSpec.SESSION_COLD_SPARE, RoleSpec.MATCHING_MEMBER)),
                new HostSpec("host-3", "10.0.0.3", List.of(RoleSpec.MATCHING_MEMBER))),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/secrets"), new ObservabilitySpec(15, null));
    }

    /// T-0522: two gateways, each with its cold spare, on three members' hosts with two shards.
    private static DeploymentManifest twoGateways() {
        return new DeploymentManifest(1, TopologyKind.D, "us-test", new ArtifactSpec(JAR, OVERLAY),
            List.of(
                new HostSpec("host-1", "10.0.0.1", List.of(RoleSpec.SESSION_ACTIVE, RoleSpec.ADMIN_ACTIVE,
                    RoleSpec.MATCHING_MEMBER)),
                new HostSpec("host-2", "10.0.0.2", List.of(RoleSpec.SESSION_COLD_SPARE, RoleSpec.MATCHING_MEMBER)),
                new HostSpec("host-3", "10.0.0.3", List.of(RoleSpec.SESSION_ACTIVE, RoleSpec.MATCHING_MEMBER), 2),
                new HostSpec("host-4", "10.0.0.4", List.of(RoleSpec.SESSION_COLD_SPARE), 2)),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/secrets"), new ObservabilitySpec(15, null), null, 2);
    }

    @Test
    @DisplayName("T-0614: an rfq-member is given its id, the members' hosts, the cluster's ports and directory; each "
            + "gateway is RFQ's producer and runs RFQ's gateway side")
    void rfqMembersAndGatewaysAreGivenRfqsCluster() {
        DeploymentManifest base = twoGateways();
        List<HostSpec> hosts = new java.util.ArrayList<>();
        for (final HostSpec host : base.hosts().subList(0, 3)) {
            List<RoleSpec> roles = new java.util.ArrayList<>(host.roles());
            roles.add(RoleSpec.RFQ_MEMBER);
            hosts.add(new HostSpec(host.id(), host.address(), roles, host.gateway()));
        }
        hosts.add(base.hosts().get(3));
        DeploymentManifest m = new DeploymentManifest(base.version(), base.topology(), base.region(), base.artifact(),
            hosts, base.secrets(), base.observability(), null, 2);
        ManifestHostResolver resolver = new ManifestHostResolver(() -> Optional.of(m), TRANSPORT_ROOT, 41000,
            "http://etcd:2379", "/market/orchestrator/session/");
        String r = "market.rfq.cluster.";

        var member = args(resolver, "host-2:rfq-member");
        assertThat(member).containsEntry(r + "mode", "MEMBER").containsEntry(r + "member-id", "1")
            .containsEntry(r + "hosts", "10.0.0.1,10.0.0.2,10.0.0.3").containsEntry(r + "base-port", "41400")
            .containsEntry(r + "dir", TRANSPORT_ROOT + "/rfq-cluster/member-1")
            .containsEntry("spring.profiles.active", "rfq-member").containsEntry("market.rfq.enabled", "true");

        var gatewayTwo = args(resolver, "host-3:session-active");
        assertThat(gatewayTwo).containsEntry(r + "mode", "REMOTE").containsEntry(r + "producer-id", "2")
            .containsEntry(r + "hosts", "10.0.0.1,10.0.0.2,10.0.0.3").containsEntry(r + "base-port", "41400")
            .containsEntry(r + "gateway-dir", TRANSPORT_ROOT + "/rfq-gateway")
            .as("T-0617 (ADR 067, section 2): the journal's setting is gone").doesNotContainKey(r + "journal-path")
            .containsEntry("spring.profiles.active", "session-active,rfq-active")
            .as("a gateway reads RFQ's output with its cluster settings").doesNotContainKey("market.rfq.output.hosts");
        assertThat(args(resolver, "host-4:session-cold-spare")).containsEntry(r + "producer-id", "2")
            .containsEntry(r + "gateway-dir", TRANSPORT_ROOT + "/rfq-gateway").doesNotContainKey(r + "journal-path")
            .containsEntry("spring.profiles.active", "session-active,rfq-active");
        assertThat(args(resolver, "host-1:admin-active")).doesNotContainKey(r + "mode");
    }

    @Test
    @DisplayName("T-0522: each gateway's processes are its producer and bind by name; the admin is 4095; no gateway "
            + "follows migrations when there are several")
    void eachGatewayIsItsProducerAndBindsByName() {
        ManifestHostResolver resolver = new ManifestHostResolver(() -> Optional.of(twoGateways()), TRANSPORT_ROOT,
            41000, "http://etcd:2379", "/market/orchestrator/session/");
        String m = "market.transport.matching-channel.cluster.";
        var one = args(resolver, "host-1:session-active");
        var oneSpare = args(resolver, "host-2:session-cold-spare");
        var two = args(resolver, "host-3:session-active");
        var twoSpare = args(resolver, "host-4:session-cold-spare");
        var admin = args(resolver, "host-1:admin-active");

        assertThat(one).containsEntry(m + "producer-id", "1").containsEntry("market.session.mode", "COLD_SPARE")
            .containsEntry("market.session.cold-spare.gateway", "1")
            .containsEntry("market.session.cold-spare.creates-binding", "true")
            .containsEntry("spring.profiles.active", "session-active")
            .containsEntry("market.session.gateways", "2")
            .doesNotContainKey("market.migration.etcd-endpoints");
        assertThat(oneSpare).containsEntry(m + "producer-id", "1")
            .containsEntry("market.session.cold-spare.gateway", "1")
            .doesNotContainKey("market.session.cold-spare.creates-binding");
        assertThat(two).containsEntry(m + "producer-id", "2").containsEntry("market.session.cold-spare.gateway", "2")
            .containsEntry("market.session.cold-spare.creates-binding", "true");
        assertThat(twoSpare).containsEntry(m + "producer-id", "2");
        assertThat(admin).containsEntry(m + "producer-id", "4095").containsEntry("market.session.gateways", "2");
        assertThat(two.get(m + "output-channel")).as("gateway 2 has a port block of its own")
            .isNotEqualTo(one.get(m + "output-channel")).isEqualTo("aeron:udp?endpoint=10.0.0.3:45001");
        assertThat(twoSpare.get(m + "output-channel")).isEqualTo("aeron:udp?endpoint=10.0.0.4:45005");
        assertThat(one.get(m + "shard-1.output-channel")).isNotEqualTo(two.get(m + "shard-1.output-channel"));
        assertThat(two.get(m + "shard-1.output-channel")).isEqualTo("aeron:udp?endpoint=10.0.0.3:46001");
        assertThat(twoGateways().gateways()).isEqualTo(2);
    }

    @Test
    @DisplayName("T-0522: the gateways' ports are checked: past 65535, or shared on one address, the manifest is "
            + "refused")
    void theGatewaysPortsAreChecked() {
        assertThat(new ManifestHostResolver(() -> Optional.empty(), TRANSPORT_ROOT, 41000).problems(twoGateways()))
            .isEmpty();
        assertThat(new ManifestHostResolver(() -> Optional.empty(), TRANSPORT_ROOT, 61000).problems(twoGateways()))
            .as("from a base of 61000 gateway 2's shard output is past 65535")
            .anyMatch(p -> p.contains("past 65535"));
        DeploymentManifest crowded = new DeploymentManifest(1, TopologyKind.C, "us-test",
            new ArtifactSpec(JAR, OVERLAY),
            List.of(
                new HostSpec("host-1", "10.0.0.1", List.of(RoleSpec.SESSION_ACTIVE, RoleSpec.MATCHING_MEMBER)),
                new HostSpec("host-2", "10.0.0.9", List.of(RoleSpec.SESSION_ACTIVE), 2),
                new HostSpec("host-3", "10.0.0.9", List.of(RoleSpec.SESSION_ACTIVE), 127)),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/secrets"), new ObservabilitySpec(15, null), null, 2);
        DeploymentManifest oneShard = new DeploymentManifest(1, TopologyKind.C, "us-test",
            new ArtifactSpec(JAR, OVERLAY), List.of(
                new HostSpec("host-1", "10.0.0.1", List.of(RoleSpec.SESSION_ACTIVE, RoleSpec.MATCHING_MEMBER)),
                new HostSpec("host-2", "10.0.0.2", List.of(RoleSpec.SESSION_ACTIVE), 2)),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/secrets"), new ObservabilitySpec(15, null), null, 1);
        assertThat(new ManifestHostResolver(() -> Optional.empty(), TRANSPORT_ROOT, 61533).problems(oneShard))
            .as("gateway 2's +3 (65536) is the admin process's offset, which a gateway never uses").isEmpty();
        assertThat(new ManifestHostResolver(() -> Optional.empty(), TRANSPORT_ROOT, 41000).problems(crowded))
            .as("gateway 127's block runs into gateway 2's shard outputs on one address")
            .anyMatch(p -> p.contains("would share 10.0.0.9:"));
    }

    @Test
    @DisplayName("each member gets its id every members host the clusters ports and its own directory")
    void eachMemberGetsItsIdEveryMembersHostTheClustersPortsAndItsOwnDirectory() {
        ManifestHostResolver resolver = new ManifestHostResolver(() -> Optional.of(clusterTopology()),
            TRANSPORT_ROOT, 41000);
        String c = "market.cluster.";

        for (int id = 0; id < 3; id++) {
            var member = args(resolver, "host-" + (id + 1) + ":matching-member");
            assertThat(member)
                .containsEntry("spring.profiles.active", "matching-member")
                .containsEntry(c + "member-id", Integer.toString(id))
                .containsEntry(c + "hosts", "10.0.0.1,10.0.0.2,10.0.0.3")
                .containsEntry(c + "base-port", "41500")
                .containsEntry(c + "dir", TRANSPORT_ROOT + "/cluster/member-" + id)
                .doesNotContainKey("market.transport.matching-channel.type")
                .doesNotContainKey("market.lease.type");
        }
    }

    @Test
    @DisplayName("the session side sends to the clusters ingress and every member publishes its output to them")
    void theSessionSideSendsToTheClustersIngressAndEveryMemberPublishesItsOutputToThem() {
        ManifestHostResolver resolver = new ManifestHostResolver(() -> Optional.of(clusterTopology()),
            TRANSPORT_ROOT, 41000);
        String m = "market.transport.matching-channel.cluster.";
        var session = args(resolver, "host-1:session-active");
        var spare = args(resolver, "host-2:session-cold-spare");
        var admin = args(resolver, "host-1:admin-active");

        for (final var producer : List.of(session, spare, admin)) {
            assertThat(producer)
                .containsEntry("market.transport.matching-channel.type", "CLUSTER")
                .containsEntry(m + "ingress-endpoints", "0=10.0.0.1:41501,1=10.0.0.2:41511,2=10.0.0.3:41521")
                .doesNotContainKey("market.transport.matching-channel.aeron.commands-channel");
        }
        assertThat(session).containsEntry(m + "producer-id", "1");
        assertThat(spare).as("a cold spare replaces the session process: same producer, newer epoch")
            .containsEntry(m + "producer-id", "1");
        assertThat(admin).as("T-0522: the admin process is producer 4095").containsEntry(m + "producer-id", "4095");
        assertThat(spare.get(m + "egress-channel")).isEqualTo("aeron:udp?endpoint=10.0.0.2:0");
        // T-0599 (ADR 062): gateway 1 and its spare get settlement's replay endpoint, on their fourth port.
        assertThat(session.get("market.eod.replay-endpoint")).startsWith("10.0.0.1:")
            .isNotEqualTo(session.get(m + "output-channel").substring("aeron:udp?endpoint=".length()));
        assertThat(spare.get("market.eod.replay-endpoint")).startsWith("10.0.0.2:");
        assertThat(admin).doesNotContainKey("market.eod.replay-endpoint");

        List<String> destinations = List.of(args(resolver, "host-3:matching-member")
            .get("market.cluster.output-destinations").split(","));
        assertThat(destinations).as("the output stream reaches each session-side process's own endpoint")
            .containsExactlyInAnyOrder(session.get(m + "output-channel"), spare.get(m + "output-channel"),
                admin.get(m + "output-channel"));
    }

    /// The cluster topology with two matching shards.
    private static DeploymentManifest twoShards() {
        DeploymentManifest one = clusterTopology();
        return new DeploymentManifest(one.version(), one.topology(), one.region(), one.artifact(), one.hosts(),
            one.secrets(), one.observability(), null, 2);
    }

    @Test
    @DisplayName("with two shards each member is a member of both on its own ports and directories")
    void withTwoShardsEachMemberIsAMemberOfBothOnItsOwnPortsAndDirectories() {
        ManifestHostResolver resolver = new ManifestHostResolver(() -> Optional.of(twoShards()), TRANSPORT_ROOT,
            41000);
        String c = "market.cluster.";

        for (int id = 0; id < 3; id++) {
            assertThat(args(resolver, "host-" + (id + 1) + ":matching-member"))
                .containsEntry(c + "shards", "2")
                .containsEntry(c + "base-port", "41500")
                .containsEntry(c + "dir", TRANSPORT_ROOT + "/cluster/member-" + id)
                .containsEntry(c + "shard-1.base-port", "41600")
                .containsEntry(c + "shard-1.dir", TRANSPORT_ROOT + "/cluster/shard-1/member-" + id);
        }
    }

    @Test
    @DisplayName("with two shards the session side reaches each shard and each shards output reaches its own endpoint")
    void withTwoShardsTheSessionSideReachesEachShardAndEachShardsOutputReachesItsOwnEndpoint() {
        ManifestHostResolver resolver = new ManifestHostResolver(() -> Optional.of(twoShards()), TRANSPORT_ROOT,
            41000, "http://etcd:2379", "/market/orchestrator/session/", "/market/orchestrator/migrations/");
        String m = "market.transport.matching-channel.cluster.";
        var session = args(resolver, "host-1:session-active");
        var spare = args(resolver, "host-2:session-cold-spare");
        var admin = args(resolver, "host-1:admin-active");

        for (final var producer : List.of(session, spare, admin)) {
            assertThat(producer)
                .containsEntry(m + "shards", "2")
                .containsEntry(m + "ingress-endpoints", "0=10.0.0.1:41501,1=10.0.0.2:41511,2=10.0.0.3:41521")
                .containsEntry(m + "shard-1.ingress-endpoints", "0=10.0.0.1:41601,1=10.0.0.2:41611,2=10.0.0.3:41621");
            assertThat(producer.get(m + "shard-1.output-channel")).isNotEqualTo(producer.get(m + "output-channel"));
        }
        var member = args(resolver, "host-2:matching-member");
        assertThat(List.of(member.get("market.cluster.shard-1.output-destinations").split(",")))
            .as("shard 1's output stream reaches each session-side process's shard-1 endpoint")
            .containsExactlyInAnyOrder(session.get(m + "shard-1.output-channel"),
                spare.get(m + "shard-1.output-channel"), admin.get(m + "shard-1.output-channel"));
        assertThat(session).as("the session process's migration agent follows the coordinator's records")
            .containsEntry("market.migration.etcd-endpoints", "http://etcd:2379")
            .containsEntry("market.migration.key-prefix", "/market/orchestrator/migrations/");
        assertThat(admin).doesNotContainKey("market.migration.etcd-endpoints");
        assertThat(args(resolver, "host-1:matching-member")).doesNotContainKey("market.migration.etcd-endpoints");
    }

    @Test
    @DisplayName("with one shard nothing names a second shard")
    void withOneShardNothingNamesASecondShard() {
        ManifestHostResolver resolver = new ManifestHostResolver(() -> Optional.of(clusterTopology()),
            TRANSPORT_ROOT, 41000, "http://etcd:2379", "/market/orchestrator/session/",
            "/market/orchestrator/migrations/");

        assertThat(args(resolver, "host-1:session-active")).doesNotContainKey(
            "market.transport.matching-channel.cluster.shard-1.ingress-endpoints")
            .doesNotContainKey("market.migration.etcd-endpoints");
        assertThat(args(resolver, "host-1:matching-member")).containsEntry("market.cluster.shards", "1")
            .doesNotContainKey("market.cluster.shard-1.base-port");
    }

    // ---- T-0617 (ADR 067): the readers of RFQ's output ----

    /// A matching cluster with every reader of RFQ's output that is not a gateway: market data on host-1, the
    /// event feed and a drop-copy instance on host-2, an aggregation replica on host-2 and on host-3; RFQ's one
    /// member on host-1 if `rfq`.
    private static DeploymentManifest rfqReaders(final boolean rfq) {
        List<RoleSpec> first = new java.util.ArrayList<>(List.of(RoleSpec.SESSION_ACTIVE, RoleSpec.ADMIN_ACTIVE,
            RoleSpec.MATCHING_MEMBER, RoleSpec.MARKET_DATA_PRIMARY));
        if (rfq) {
            first.add(RoleSpec.RFQ_MEMBER);
        }
        return new DeploymentManifest(1, TopologyKind.C, "us-test", new ArtifactSpec(JAR, OVERLAY),
            List.of(new HostSpec("host-1", "10.0.0.1", first),
                new HostSpec("host-2", "10.0.0.2", List.of(RoleSpec.MATCHING_MEMBER, RoleSpec.AGGREGATION_REPLICA,
                    RoleSpec.DROP_COPY, RoleSpec.EVENT_FEED), null, null, new HostSpec.DropCopy(0, List.of(5), null)),
                new HostSpec("host-3", "10.0.0.3", List.of(RoleSpec.MATCHING_MEMBER, RoleSpec.AGGREGATION_REPLICA))),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/secrets"), new ObservabilitySpec(15, null),
            new EventFeedSpec("/path/to/market-event-feed-boot.jar", "kafka-1:9092", "XNAS", 8097, null, List.of()),
            1, null);
    }

    @Test
    @DisplayName("T-0617: with rfq-member, the feed, market data, drop copy and each replica read RFQ's output, each "
            + "on a replay port of its own")
    void theReadersOfRfqsOutputAreGivenRfqsCluster() {
        ManifestHostResolver resolver = new ManifestHostResolver(() -> Optional.of(rfqReaders(true)), TRANSPORT_ROOT,
            41000);
        java.util.Map<String, String> replays = new java.util.LinkedHashMap<>();
        replays.put("host-2:event-feed", "10.0.0.2:41053");
        replays.put("host-1:market-data-primary", "10.0.0.1:41025");
        replays.put("host-2:drop-copy", "10.0.0.2:44851");
        replays.put("host-2:aggregation-replica", "10.0.0.2:44700");
        replays.put("host-3:aggregation-replica", "10.0.0.3:44701");
        for (final java.util.Map.Entry<String, String> reader : replays.entrySet()) {
            String host = reader.getValue().substring(0, reader.getValue().indexOf(':'));
            assertThat(args(resolver, reader.getKey())).as(reader.getKey())
                .containsEntry(RFQ_OUTPUT + "hosts", "10.0.0.1")
                .containsEntry(RFQ_OUTPUT + "base-port", "41400")
                .containsEntry(RFQ_OUTPUT + "host", host)
                .containsEntry(RFQ_OUTPUT + "replay-endpoint", reader.getValue())
                .as("%s: an embedded media driver in a directory of its own, the default", reader.getKey())
                .doesNotContainKey(RFQ_OUTPUT + "aeron-dir");
        }
        var feed = args(resolver, "host-2:event-feed");
        assertThat(feed.get(RFQ_OUTPUT + "replay-endpoint")).as("not the feed's matching replay port")
            .isNotEqualTo(feed.get("market.event-feed.cluster.replay-endpoint"));
        var dropCopy = args(resolver, "host-2:drop-copy");
        assertThat(dropCopy.get(RFQ_OUTPUT + "replay-endpoint")).as("not drop copy's matching replay port")
            .isNotEqualTo(dropCopy.get("market.drop-copy.replay-endpoint"));
        for (final String other : List.of("host-1:session-active", "host-1:admin-active", "host-1:matching-member",
                "host-1:rfq-member")) {
            assertThat(args(resolver, other)).as(other).doesNotContainKey(RFQ_OUTPUT + "hosts");
        }
    }

    @Test
    @DisplayName("T-0617: without rfq-member no process is given RFQ's output")
    void withoutRfqNoProcessReadsRfqsOutput() {
        ManifestHostResolver resolver = new ManifestHostResolver(() -> Optional.of(rfqReaders(false)), TRANSPORT_ROOT,
            41000);
        for (final String reader : List.of("host-2:event-feed", "host-1:market-data-primary", "host-2:drop-copy",
                "host-2:aggregation-replica", "host-3:aggregation-replica", "host-1:session-active")) {
            assertThat(args(resolver, reader).keySet()).as(reader).noneMatch(k -> k.startsWith(RFQ_OUTPUT));
        }
    }

    @Test
    @DisplayName("T-0617: a market data process of the layer reads RFQ's output on a port of its block")
    void aMarketDataLayerProcessReadsRfqsOutput() {
        DeploymentManifest base = rfqReaders(true);
        DeploymentManifest layer = new DeploymentManifest(base.version(), base.topology(), base.region(),
            base.artifact(), List.of(new HostSpec("host-1", "10.0.0.1", List.of(RoleSpec.SESSION_ACTIVE,
                RoleSpec.MATCHING_MEMBER, RoleSpec.RFQ_MEMBER, RoleSpec.MARKET_DATA))),
            base.secrets(), base.observability(), null, 1, new MarketDataSpec(2, 0));
        ManifestHostResolver resolver = new ManifestHostResolver(() -> Optional.of(layer), TRANSPORT_ROOT, 41000);

        assertThat(args(resolver, "host-1:market-data-1")).containsEntry(RFQ_OUTPUT + "hosts", "10.0.0.1")
            .containsEntry(RFQ_OUTPUT + "base-port", "41400").containsEntry(RFQ_OUTPUT + "host", "10.0.0.1")
            .as("past its shard outputs (+0..15) and its broadcast (+16)")
            .containsEntry(RFQ_OUTPUT + "replay-endpoint", "10.0.0.1:43037");
    }

    @Test
    @DisplayName("T-0617: in Topology B, off a matching cluster, with rfq-member market-data-primary reads RFQ's "
            + "output; without it, none")
    void inTopologyBMarketDataPrimaryReadsRfqsOutput() {
        ManifestHostResolver resolver = resolverFor(RoleSpec.MARKET_DATA_PRIMARY, RoleSpec.SESSION_ACTIVE,
            RoleSpec.RFQ_MEMBER);

        var marketData = args(resolver, "host-1:market-data-primary");
        assertThat(marketData).containsEntry("spring.profiles.active", "market-data-primary")
            .containsEntry("market.topology", "ROLE_DRIVEN")
            .doesNotContainEntry("market.transport.matching-channel.type", "CLUSTER")
            .containsEntry(RFQ_OUTPUT + "hosts", "127.0.0.1")
            .containsEntry(RFQ_OUTPUT + "base-port", "40400")
            .containsEntry(RFQ_OUTPUT + "host", "127.0.0.1")
            .as("+1 in its block of four").containsEntry(RFQ_OUTPUT + "replay-endpoint", "127.0.0.1:40025")
            .as("an embedded media driver in a directory of its own, the default")
            .doesNotContainKey(RFQ_OUTPUT + "aeron-dir");

        var noRfq = args(resolverFor(RoleSpec.MARKET_DATA_PRIMARY, RoleSpec.SESSION_ACTIVE),
            "host-1:market-data-primary");
        assertThat(noRfq.keySet()).noneMatch(k -> k.startsWith(RFQ_OUTPUT));
    }

    @Test
    @DisplayName("T-0617: on one host the audit role records RFQ from RFQ's output; the session process records none")
    void onOneHostTheAuditRoleRecordsRfq() {
        ManifestHostResolver resolver = resolverFor(RoleSpec.AUDIT, RoleSpec.SESSION_ACTIVE, RoleSpec.RFQ_MEMBER);

        assertThat(args(resolver, "host-1:audit")).containsEntry("market.audit.record", "true")
            .containsEntry("market.audit.rfq.record", "true")
            .containsEntry(RFQ_OUTPUT + "hosts", "127.0.0.1")
            .containsEntry(RFQ_OUTPUT + "base-port", "40400")
            .containsEntry(RFQ_OUTPUT + "host", "127.0.0.1")
            .containsEntry(RFQ_OUTPUT + "replay-endpoint", "127.0.0.1:40041");
        assertThat(args(resolver, "host-1:session-active")).containsEntry("market.audit.record", "false");

        var noRfq = args(resolverFor(RoleSpec.AUDIT, RoleSpec.SESSION_ACTIVE), "host-1:audit");
        assertThat(noRfq).containsEntry("market.audit.record", "true").doesNotContainKey("market.audit.rfq.record")
            .doesNotContainKey(RFQ_OUTPUT + "hosts");
    }

    @Test
    @DisplayName("T-0617: an audit role that does not record reads no RFQ")
    void anAuditRoleThatDoesNotRecordReadsNoRfq() {
        DeploymentManifest c = topologyC();
        List<RoleSpec> first = new java.util.ArrayList<>(c.hosts().get(0).roles());
        first.add(RoleSpec.RFQ_MEMBER);
        DeploymentManifest m = new DeploymentManifest(c.version(), c.topology(), c.region(), c.artifact(),
            List.of(new HostSpec("host-1", "10.0.0.1", first), c.hosts().get(1)), c.secrets(), c.observability());
        ManifestHostResolver resolver = new ManifestHostResolver(() -> Optional.of(m), TRANSPORT_ROOT);

        assertThat(args(resolver, "host-2:audit")).containsEntry("market.audit.record", "false")
            .doesNotContainKey("market.audit.rfq.record").doesNotContainKey(RFQ_OUTPUT + "hosts");
        assertThat(args(resolver, "host-1:session-active")).containsEntry("market.audit.record", "true");
    }
}
