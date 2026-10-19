package com.soliscode.market.orchestrator.coordinator;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import com.soliscode.market.orchestrator.agent.SupervisedProcess;
import com.soliscode.market.orchestrator.deploy.DeployDriver;
import com.soliscode.market.orchestrator.manifest.ArtifactSpec;
import com.soliscode.market.orchestrator.manifest.DeploymentManifest;
import com.soliscode.market.orchestrator.manifest.EventFeedSpec;
import com.soliscode.market.orchestrator.manifest.HostSpec;
import com.soliscode.market.orchestrator.manifest.RoleSpec;
import com.soliscode.market.orchestrator.manifest.TopologyKind;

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
///
/// **Aeron channels** (T-0092): in Topology C, D and E the hosts share no file system, so the
/// matching channel and the admin broadcast run over Aeron
/// (`--market.transport.matching-channel.type=AERON`, `--market.admin.broadcast-channel.type=AERON`)
/// instead of Chronicle Queue. Every process of the deployment works out the same channels from
/// the manifest: each process (a role on a host) has a block of four UDP ports on its host's
/// address, `aeronBasePort + 4 × role.ordinal()`, used as
///
/// | Offset | Subscribed to by | Published to by |
/// |--------|------------------|-----------------|
/// | +0 | a matching role: the commands | every session-side role ([#SESSION_SIDE_ROLES]) |
/// | +1 | a session-side role: the events | every matching role |
/// | +2 | an admin broadcast reader: the broadcast | `admin-active` |
/// | +3 | `admin-active`: replay requests | every admin broadcast reader |
///
/// A publisher's channel is a manual multi-destination one (`aeron:udp?control-mode=manual`) with
/// each subscriber's endpoint as a destination, so several publishers reach several subscribers
/// with no shared control port. Two roles on one host get different blocks; one role is on one
/// host at most once (the validator's rule), so the ports do not collide.
///
/// **Matching cluster** (ADR 041): a manifest that declares `matching-member`s runs its matching
/// layer as an Aeron Cluster. Each member gets its id (its place among the manifest's members),
/// every member's host, the cluster's ports (from `aeronBasePort + 500`: member `i` uses
/// `+ 10 i + 1..5`), its directory, and the output stream's consumers (each session-side process's
/// +1 port). The session-side processes send to the cluster's ingress instead of the matching
/// channel (`--market.transport.matching-channel.type=CLUSTER`), each as a producer: the session
/// process and its cold spare share producer 1 (a cold spare that takes over starts a newer epoch),
/// the admin process is producer 2.
public final class ManifestHostResolver implements DeployDriver.HostResolver {

    /// The first port of the Aeron channels unless the coordinator configures another.
    public static final int DEFAULT_AERON_BASE_PORT = 40000;

    /// Where the matching cluster's ports start, from the Aeron base port (past every role's block).
    static final int CLUSTER_PORT_OFFSET = 500;

    /// Roles that send commands to the matching engine and receive its events: the session layer,
    /// and the admin process (its trading scheduler sends the schedule's transitions).
    private static final Set<RoleSpec> SESSION_SIDE_ROLES =
        EnumSet.of(RoleSpec.SESSION_ACTIVE, RoleSpec.SESSION_COLD_SPARE, RoleSpec.ADMIN_ACTIVE);

    /// Roles that run a matching engine.
    private static final Set<RoleSpec> MATCHING_ROLES =
        EnumSet.of(RoleSpec.MATCHING_PRIMARY, RoleSpec.MATCHING_STANDBY);

    /// Roles that read the admin broadcast (`AdminBroadcastRoleConfiguration`'s profiles but the writer).
    private static final Set<RoleSpec> BROADCAST_READER_ROLES = EnumSet.of(
        RoleSpec.ADMIN_STANDBY, RoleSpec.SESSION_ACTIVE, RoleSpec.SESSION_COLD_SPARE, RoleSpec.MATCHING_PRIMARY,
        RoleSpec.MATCHING_STANDBY,
        RoleSpec.MARKET_DATA_PRIMARY, RoleSpec.MARKET_DATA_STANDBY, RoleSpec.AUDIT, RoleSpec.RFQ_ACTIVE,
        RoleSpec.RFQ_STANDBY);

    private static final String MATCHING_AERON = "--market.transport.matching-channel.aeron.";
    private static final String MATCHING_CLUSTER = "--market.transport.matching-channel.cluster.";
    private static final String CLUSTER = "--market.cluster.";
    private static final String BROADCAST_AERON = "--market.admin.broadcast-channel.aeron.";
    private static final String MANUAL_MDC = "aeron:udp?control-mode=manual";

    /// Roles that need the matching-channel Chronicle Queue transport.
    private static final Set<RoleSpec> MATCHING_CHANNEL_ROLES = EnumSet.of(
        RoleSpec.MATCHING_PRIMARY,
        RoleSpec.MATCHING_STANDBY,
        RoleSpec.SESSION_ACTIVE,
        RoleSpec.SESSION_COLD_SPARE);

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

    /// The ports between two shards' clusters.
    private static final int SHARD_PORT_STRIDE = 100;
    /// The start of the block of session-side endpoints for shards 1 and up.
    private static final int SHARD_OUTPUT_OFFSET = 1_000;
    /// Shards per session-side process in that block.
    private static final int MAX_SHARDS = 16;

    private final Supplier<Optional<DeploymentManifest>> manifestRead;
    private final String transportRoot;
    private final int aeronBasePort;
    private final String etcdEndpoints;
    private final String sessionBindingsKeyPrefix;
    private final String migrationsKeyPrefix;

    /// Creates a resolver that derives launch commands from the current manifest.
    ///
    /// @param manifestReadArg read-only handle to the current manifest; in
    ///     production this wraps `EtcdManifestStore.read()` so the resolver
    ///     stays free of the store class for unit testing.
    /// @param transportRootArg root dir for cross-JVM transport artefacts
    ///     (Chronicle Queue files etc.)
    public ManifestHostResolver(final Supplier<Optional<DeploymentManifest>> manifestReadArg,
                                  final String transportRootArg) {
        this(manifestReadArg, transportRootArg, DEFAULT_AERON_BASE_PORT);
    }

    /// Creates a resolver with the first port of the Aeron channels of Topology C+ (T-0092).
    ///
    /// @param manifestReadArg read-only handle to the current manifest
    /// @param transportRootArg root dir for cross-JVM transport artefacts
    /// @param aeronBasePortArg the first UDP port of the Aeron channels
    public ManifestHostResolver(final Supplier<Optional<DeploymentManifest>> manifestReadArg,
                                  final String transportRootArg, final int aeronBasePortArg) {
        this(manifestReadArg, transportRootArg, aeronBasePortArg, "", "/market/orchestrator/session/");
    }

    /// Creates a resolver that can also launch a cold-spare session (T-0092, Topology D), which
    /// watches the region's active binding in the orchestrator's etcd.
    ///
    /// @param manifestReadArg read-only handle to the current manifest
    /// @param transportRootArg root dir for cross-JVM transport artefacts
    /// @param aeronBasePortArg the first UDP port of the Aeron channels
    /// @param etcdEndpointsArg the orchestrator's etcd endpoints
    /// @param sessionBindingsKeyPrefixArg the prefix of the session binding records
    public ManifestHostResolver(final Supplier<Optional<DeploymentManifest>> manifestReadArg,
                                  final String transportRootArg, final int aeronBasePortArg,
                                  final String etcdEndpointsArg, final String sessionBindingsKeyPrefixArg) {
        this(manifestReadArg, transportRootArg, aeronBasePortArg, etcdEndpointsArg, sessionBindingsKeyPrefixArg,
            "/market/orchestrator/migrations/");
    }

    /// Creates a resolver whose session process also follows instrument migrations (ADR 041,
    /// "Migration"): it reads the coordinator's migration records and writes its progress beside
    /// them ([com.soliscode.market.orchestrator.migration.MigrationProgress]).
    ///
    /// @param manifestReadArg read-only handle to the current manifest
    /// @param transportRootArg root dir for cross-JVM transport artefacts
    /// @param aeronBasePortArg the first UDP port of the Aeron channels
    /// @param etcdEndpointsArg the orchestrator's etcd endpoints
    /// @param sessionBindingsKeyPrefixArg the prefix of the session binding records
    /// @param migrationsKeyPrefixArg the prefix of the migration records
    public ManifestHostResolver(final Supplier<Optional<DeploymentManifest>> manifestReadArg,
                                  final String transportRootArg, final int aeronBasePortArg,
                                  final String etcdEndpointsArg, final String sessionBindingsKeyPrefixArg,
                                  final String migrationsKeyPrefixArg) {
        this.manifestRead = manifestReadArg;
        this.transportRoot = transportRootArg;
        this.aeronBasePort = aeronBasePortArg;
        this.etcdEndpoints = etcdEndpointsArg;
        this.sessionBindingsKeyPrefix = sessionBindingsKeyPrefixArg;
        this.migrationsKeyPrefix = migrationsKeyPrefixArg;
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
        return new DeployDriver.ProcessRef(hostId, roleWire, buildCommand(m, host, role));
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

    private List<String> buildCommand(final DeploymentManifest m, final HostSpec host, final RoleSpec role) {
        ArtifactSpec artifact = m.artifact();
        List<String> cmd = new ArrayList<>();
        cmd.add("java");
        cmd.addAll(JVM_FLAGS);
        // T-0092: `MarketApplication.main` reads the topology from a system property, before
        // Spring sees the arguments; given only as `--market.topology` below, every launched
        // process started as Topology A with every role's profile.
        cmd.add("-Dmarket.topology=ROLE_DRIVEN");
        cmd.add("-jar");
        cmd.add(artifact.jar());
        cmd.add("--spring.config.additional-location=file:" + artifact.configOverlay());
        if (role == RoleSpec.SESSION_COLD_SPARE) {
            // T-0092 (Feature 036 §7): a session process, its acceptor unbound until the
            // orchestrator names this host active.
            cmd.add("--spring.profiles.active=" + RoleSpec.SESSION_ACTIVE.wire());
            cmd.add("--market.session.mode=COLD_SPARE");
            cmd.add("--market.session.cold-spare.host-id=" + host.id());
            cmd.add("--market.session.cold-spare.region=" + m.region());
            cmd.add("--market.session.cold-spare.etcd-endpoints=" + etcdEndpoints);
            cmd.add("--market.session.cold-spare.key-prefix=" + sessionBindingsKeyPrefix);
        } else {
            cmd.add("--spring.profiles.active=" + role.wire());
        }
        cmd.add("--market.topology=ROLE_DRIVEN");
        if (isCluster(m)) {
            addClusterArgs(cmd, m, host, role);
        }
        if (MATCHING_ROLES.contains(role) && !etcdEndpoints.isBlank()) {
            // T-0092: a primary and its standby both receive the commands; only the holder of the
            // matching lease, in the orchestrator's etcd, emits events.
            cmd.add("--market.lease.type=ETCD");
            cmd.add("--market.lease.etcd.endpoints=" + etcdEndpoints);
        }
        if (crossesHosts(m.topology())) {
            addAeronChannels(cmd, m, host, role);
            return cmd;
        }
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

    /// Whether the deployment's hosts share no file system, so its channels run over Aeron.
    private static boolean crossesHosts(final TopologyKind topology) {
        return topology == TopologyKind.C || topology == TopologyKind.D || topology == TopologyKind.E;
    }

    /// Whether the manifest runs its matching layer as a cluster (ADR 041).
    private static boolean isCluster(final DeploymentManifest m) {
        return !processes(m, EnumSet.of(RoleSpec.MATCHING_MEMBER)).isEmpty();
    }

    /// ADR 041: a member's settings, or a session-side process's connection to the cluster.
    private void addClusterArgs(final List<String> cmd, final DeploymentManifest m, final HostSpec host,
            final RoleSpec role) {
        List<Process> members = processes(m, EnumSet.of(RoleSpec.MATCHING_MEMBER));
        int shards = m.matchingShards();
        if (role == RoleSpec.MATCHING_MEMBER) {
            int memberId = 0;
            while (!members.get(memberId).host().id().equals(host.id())) {
                memberId++;
            }
            cmd.add(CLUSTER + "member-id=" + memberId);
            cmd.add(CLUSTER + "hosts=" + String.join(",", members.stream().map(p -> p.host().address()).toList()));
            cmd.add(CLUSTER + "output-channel=" + MANUAL_MDC);
            cmd.add(CLUSTER + "shards=" + shards);
            for (int shard = 0; shard < shards; shard++) {
                String key = CLUSTER + (shard == 0 ? "" : "shard-" + shard + ".");
                cmd.add(key + "base-port=" + clusterBasePort(shard));
                cmd.add(key + "dir=" + transportRoot + "/cluster/" + (shard == 0 ? "" : "shard-" + shard + "/")
                    + "member-" + memberId);
                cmd.add(key + "output-destinations=" + shardOutputsOf(m, shard));
            }
            // Ready once joined and caught up: a rolling deploy waits for it before the next member.
            cmd.add(SupervisedProcess.READINESS_FILE_OPTION + transportRoot + "/ready/" + host.id() + "-"
                + role.wire());
        } else if (SESSION_SIDE_ROLES.contains(role)) {
            cmd.add("--market.transport.matching-channel.type=CLUSTER");
            cmd.add(MATCHING_CLUSTER + "shards=" + shards);
            for (int shard = 0; shard < shards; shard++) {
                List<String> ingress = new ArrayList<>();
                for (int id = 0; id < members.size(); id++) {
                    ingress.add(id + "=" + members.get(id).host().address() + ":"
                        + (clusterBasePort(shard) + 10 * id + 1));
                }
                String key = MATCHING_CLUSTER + (shard == 0 ? "" : "shard-" + shard + ".");
                cmd.add(key + "ingress-endpoints=" + String.join(",", ingress));
                cmd.add(key + "output-channel=" + shardOutput(host, role, shard));
            }
            cmd.add(MATCHING_CLUSTER + "egress-channel=aeron:udp?endpoint=" + host.address() + ":0");
            cmd.add(MATCHING_CLUSTER + "producer-id=" + (role == RoleSpec.ADMIN_ACTIVE ? 2 : 1));
            if (shards > 1 && role == RoleSpec.SESSION_ACTIVE && !etcdEndpoints.isBlank()) {
                // ADR 041 "Migration": the session's agent moves instruments between the shards,
                // following the coordinator's migration records.
                cmd.add("--market.migration.etcd-endpoints=" + etcdEndpoints);
                cmd.add("--market.migration.key-prefix=" + migrationsKeyPrefix);
            }
        }
    }

    /// The first port of a shard's cluster: shard 0's at `aeronBasePort + 500`, each next one 100
    /// further (member `i` uses `+ 10 i + 1..5`).
    private int clusterBasePort(final int shard) {
        return aeronBasePort + CLUSTER_PORT_OFFSET + SHARD_PORT_STRIDE * shard;
    }

    /// A session-side process's endpoint of a shard's output stream: shard 0's is its port at
    /// offset 1; shard `n`'s is in a block of its own, from `aeronBasePort + 1000`.
    private String shardOutput(final HostSpec host, final RoleSpec role, final int shard) {
        if (shard == 0) {
            return endpoint(host, role, 1);
        }
        return "aeron:udp?endpoint=" + host.address() + ":"
            + (aeronBasePort + SHARD_OUTPUT_OFFSET + MAX_SHARDS * role.ordinal() + shard);
    }

    /// Every session-side process's endpoint of a shard's output stream, comma-separated.
    private String shardOutputsOf(final DeploymentManifest m, final int shard) {
        return String.join(",", processes(m, SESSION_SIDE_ROLES).stream()
            .map(p -> shardOutput(p.host(), p.role(), shard)).toList());
    }

    private void addAeronChannels(final List<String> cmd, final DeploymentManifest m, final HostSpec host,
            final RoleSpec role) {
        if (!isCluster(m) && (SESSION_SIDE_ROLES.contains(role) || MATCHING_ROLES.contains(role))) {
            cmd.add("--market.transport.matching-channel.type=AERON");
            if (MATCHING_ROLES.contains(role)) {
                cmd.add(MATCHING_AERON + "commands-channel=" + endpoint(host, role, 0));
                cmd.add(MATCHING_AERON + "events-channel=" + MANUAL_MDC);
                cmd.add(MATCHING_AERON + "events-destinations=" + endpointsOf(m, SESSION_SIDE_ROLES, 1));
            } else {
                cmd.add(MATCHING_AERON + "commands-channel=" + MANUAL_MDC);
                cmd.add(MATCHING_AERON + "commands-destinations=" + endpointsOf(m, MATCHING_ROLES, 0));
                cmd.add(MATCHING_AERON + "events-channel=" + endpoint(host, role, 1));
            }
        }
        Optional<String> requests = processes(m, EnumSet.of(RoleSpec.ADMIN_ACTIVE)).stream().findFirst()
            .map(admin -> endpoint(admin.host(), admin.role(), 3));
        if (requests.isEmpty()) {
            // No admin process: nothing writes the broadcast.
            return;
        }
        if (role == RoleSpec.ADMIN_ACTIVE) {
            cmd.add("--market.admin.broadcast-channel.type=AERON");
            cmd.add(BROADCAST_AERON + "broadcast-channel=" + MANUAL_MDC);
            cmd.add(BROADCAST_AERON + "broadcast-destinations=" + endpointsOf(m, BROADCAST_READER_ROLES, 2));
            cmd.add(BROADCAST_AERON + "request-channel=" + requests.get());
        } else if (BROADCAST_READER_ROLES.contains(role)) {
            cmd.add("--market.admin.broadcast-channel.type=AERON");
            cmd.add(BROADCAST_AERON + "broadcast-channel=" + endpoint(host, role, 2));
            cmd.add(BROADCAST_AERON + "request-channel=" + requests.get());
        }
    }

    /// `aeron:udp?endpoint=<host address>:<port>` of one of a process's four ports.
    private String endpoint(final HostSpec host, final RoleSpec role, final int offset) {
        return "aeron:udp?endpoint=" + host.address() + ":" + (aeronBasePort + 4 * role.ordinal() + offset);
    }

    /// The endpoints, at `offset`, of every process of the deployment that runs one of `roles`,
    /// comma-separated.
    private String endpointsOf(final DeploymentManifest m, final Set<RoleSpec> roles, final int offset) {
        List<String> endpoints = new ArrayList<>();
        for (Process process : processes(m, roles)) {
            endpoints.add(endpoint(process.host(), process.role(), offset));
        }
        return String.join(",", endpoints);
    }

    private static List<Process> processes(final DeploymentManifest m, final Set<RoleSpec> roles) {
        List<Process> processes = new ArrayList<>();
        for (HostSpec host : m.hosts()) {
            for (RoleSpec role : host.roles()) {
                if (roles.contains(role)) {
                    processes.add(new Process(host, role));
                }
            }
        }
        return processes;
    }

    /// One role on one host.
    private record Process(HostSpec host, RoleSpec role) {
    }

    private String matchingChroniclePath() {
        return transportRoot + "/matching";
    }

    private String adminChroniclePath() {
        return transportRoot + "/admin";
    }
}
