package com.soliscode.market.orchestrator.coordinator;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import com.soliscode.market.orchestrator.deploy.DeployDriver;
import com.soliscode.market.orchestrator.manifest.ArtifactSpec;
import com.soliscode.market.orchestrator.manifest.DeploymentManifest;
import com.soliscode.market.orchestrator.manifest.EventFeedSpec;
import com.soliscode.market.orchestrator.manifest.HostSpec;
import com.soliscode.market.orchestrator.manifest.RoleSpec;

/// Resolves `<hostId>:<role>` process ids to launch commands from the
/// current manifest in etcd.
///
/// Command shape (T-0091 Phase B-3 + C-6 plumbing):
/// ```
/// java <JVM-flags>
///      -jar <artifact.jar>
///      --spring.config.additional-location=file:<configOverlay>
///      --spring.profiles.active=<role.wire()>
///      --market.topology=ROLE_DRIVEN
///      [matching-channel flags for matching/session roles]
///      [admin-broadcast-channel flags for admin/session/matching/etc.]
/// ```
///
/// **JVM flags** include the `--add-opens` / `--add-exports` needed by Agrona
/// and Chronicle Queue on Java 25, plus `--enable-preview` and the
/// `sun-misc-unsafe-memory-access=allow` flag. These match
/// `OrchestratorProcessFixture`'s spawn flags so coordinator-driven launches
/// have the same runtime environment as fixture-driven ones.
///
/// **Matching-channel chronicle path** (Phase B-3): roles that talk to the
/// matching engine via the cross-JVM matching transport (`matching-primary`,
/// `matching-standby`, `session-active`) receive
/// `--market.transport.matching-channel.type=CHRONICLE` + a shared
/// `chronicle-path` under `<transportRoot>/matching`. Matching and session
/// JVMs for the same deployment must agree on the path; the resolver derives
/// it from the coordinator's `transportRoot` so they automatically do.
///
/// **Admin-broadcast chronicle path** (Phase C-6): every market-app role
/// receives `--market.admin.broadcast-channel.type=CHRONICLE` + a shared
/// `chronicle-path` under `<transportRoot>/admin`. `admin-active` publishes
/// (PRIMARY, derived from active profile in `AdminBroadcastRoleConfiguration`);
/// every other market-app role subscribes (TAILER). Roles not in the
/// broadcast config's profile list (sequencer-active/standby, orchestrator
/// roles, etcd) receive the property too but ignore it — the role-gated
/// bean simply doesn't activate.
///
/// **Event feed** (T-0197): `event-feed` launches the feed's own artefact
/// ([EventFeedSpec#jar]), not the venue jar, with the same JVM flags (the
/// feed tails Chronicle queues):
/// ```
/// java <JVM-flags> [eventFeed.jvmOptions]
///      -jar <eventFeed.jar>
///      --spring.config.additional-location=file:<configOverlay>
///      --server.port=<eventFeed.httpPort>
///      --market.event-feed.venue-id=<eventFeed.venueId>
///      --market.event-feed.bootstrap-servers=<eventFeed.bootstrapServers>
///      --market.event-feed.admin-broadcast-path=<transportRoot>/admin
///      --market.event-feed.checkpoint-file=<eventFeed.checkpointFile | transportRoot/event-feed/feed.checkpoint>
/// ```
/// The venue's command log and event log paths come from the shared overlay.
public final class ManifestHostResolver implements DeployDriver.HostResolver {

    /// Roles that need the matching-channel Chronicle Queue transport.
    private static final Set<RoleSpec> MATCHING_CHANNEL_ROLES = EnumSet.of(
        RoleSpec.MATCHING_PRIMARY,
        RoleSpec.MATCHING_STANDBY,
        RoleSpec.SESSION_ACTIVE);

    /// Standard JVM flags required by Agrona / Chronicle Queue on Java 25.
    private static final List<String> JVM_FLAGS = List.of(
        "--enable-preview",
        "--sun-misc-unsafe-memory-access=allow",
        "-XX:+EnableDynamicAgentLoading",
        "-Xshare:off",
        "--add-exports", "java.base/jdk.internal.ref=ALL-UNNAMED",
        "--add-opens", "java.base/jdk.internal.misc=ALL-UNNAMED",
        "--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED",
        "--add-opens", "java.base/java.lang.reflect=ALL-UNNAMED",
        "--add-opens", "java.base/java.lang=ALL-UNNAMED");

    private final Supplier<Optional<DeploymentManifest>> manifestRead;
    private final String transportRoot;

    /// Creates a resolver that derives launch commands from the current manifest.
    ///
    /// @param manifestReadArg read-only handle to the current manifest; in
    ///     production this wraps `EtcdManifestStore.read()` so the resolver
    ///     stays free of the store class for unit testing.
    /// @param transportRootArg root dir for cross-JVM transport artefacts
    ///     (Chronicle Queue files etc.)
    public ManifestHostResolver(final Supplier<Optional<DeploymentManifest>> manifestReadArg,
                                  final String transportRootArg) {
        this.manifestRead = manifestReadArg;
        this.transportRoot = transportRootArg;
    }

    @Override
    public DeployDriver.ProcessRef resolve(final String processId) {
        int sep = processId.indexOf(':');
        if (sep <= 0 || sep >= processId.length() - 1) {
            throw new IllegalArgumentException(
                "processId must be '<hostId>:<role>' — got " + processId);
        }
        String hostId = processId.substring(0, sep);
        String roleWire = processId.substring(sep + 1);
        RoleSpec role = RoleSpec.fromWire(roleWire);

        Optional<DeploymentManifest> manifest = manifestRead.get();
        if (manifest.isEmpty()) {
            throw new IllegalStateException(
                "No manifest in etcd — cannot resolve " + processId);
        }
        DeploymentManifest m = manifest.get();
        HostSpec host = m.hosts().stream()
            .filter(h -> h.id().equals(hostId))
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException(
                "Manifest does not declare host " + hostId));
        if (!host.hasRole(role)) {
            throw new IllegalArgumentException(
                "Host " + hostId + " does not declare role " + roleWire);
        }
        if (role == RoleSpec.EVENT_FEED) {
            EventFeedSpec feed = m.eventFeed();
            if (feed == null) {
                throw new IllegalStateException(
                    "Manifest declares " + processId + " but has no eventFeed section");
            }
            return new DeployDriver.ProcessRef(hostId, roleWire, buildEventFeedCommand(m.artifact(), feed));
        }
        return new DeployDriver.ProcessRef(hostId, roleWire, buildCommand(m.artifact(), role));
    }

    private List<String> buildEventFeedCommand(final ArtifactSpec artifact, final EventFeedSpec feed) {
        List<String> cmd = new ArrayList<>();
        cmd.add("java");
        cmd.addAll(JVM_FLAGS);
        cmd.addAll(feed.jvmOptions());
        cmd.add("-jar");
        cmd.add(feed.jar());
        cmd.add("--spring.config.additional-location=file:" + artifact.configOverlay());
        cmd.add("--server.port=" + feed.httpPort());
        cmd.add("--market.event-feed.venue-id=" + feed.venueId());
        cmd.add("--market.event-feed.bootstrap-servers=" + feed.bootstrapServers());
        cmd.add("--market.event-feed.admin-broadcast-path=" + adminChroniclePath());
        String checkpoint = feed.checkpointFile();
        cmd.add("--market.event-feed.checkpoint-file="
            + (checkpoint != null ? checkpoint : transportRoot + "/event-feed/feed.checkpoint"));
        return cmd;
    }

    private List<String> buildCommand(final ArtifactSpec artifact, final RoleSpec role) {
        List<String> cmd = new ArrayList<>();
        cmd.add("java");
        cmd.addAll(JVM_FLAGS);
        cmd.add("-jar");
        cmd.add(artifact.jar());
        cmd.add("--spring.config.additional-location=file:" + artifact.configOverlay());
        cmd.add("--spring.profiles.active=" + role.wire());
        cmd.add("--market.topology=ROLE_DRIVEN");
        if (MATCHING_CHANNEL_ROLES.contains(role)) {
            cmd.add("--market.transport.matching-channel.type=CHRONICLE");
            cmd.add("--market.transport.matching-channel.chronicle-path=" + matchingChroniclePath());
        }
        // Admin broadcast channel — every market-app role gets the args;
        // `AdminBroadcastRoleConfiguration` chooses PRIMARY (admin-active)
        // vs TAILER (others) from the active profile. Roles not in the
        // broadcast config's @Profile list receive the property but the
        // role-gated bean doesn't activate, so it's a no-op.
        cmd.add("--market.admin.broadcast-channel.type=CHRONICLE");
        cmd.add("--market.admin.broadcast-channel.chronicle-path=" + adminChroniclePath());
        return cmd;
    }

    private String matchingChroniclePath() {
        return transportRoot + "/matching";
    }

    private String adminChroniclePath() {
        return transportRoot + "/admin";
    }
}
