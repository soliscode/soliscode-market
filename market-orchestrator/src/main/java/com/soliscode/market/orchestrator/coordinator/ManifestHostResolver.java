/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.coordinator;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;


import com.soliscode.market.orchestrator.agent.SupervisedProcess;
import com.soliscode.market.orchestrator.deploy.DeployDriver;
import com.soliscode.market.orchestrator.manifest.ArtifactSpec;
import com.soliscode.market.orchestrator.manifest.DeploymentManifest;
import com.soliscode.market.orchestrator.manifest.EventFeedSpec;
import com.soliscode.market.orchestrator.manifest.HostSpec;
import com.soliscode.market.orchestrator.manifest.MarketDataSpec;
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
/// The venue's command log and event log paths come from the shared overlay. T-0524 (ADR 063, section 4): on a
/// matching cluster it reads every shard's output recording, and is also given
/// `--market.event-feed.cluster.shards`, each shard's `[shard-<n>.]ingress-endpoints` and a `replay-endpoint` on
/// the first port of its role's block.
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
/// channel (`--market.transport.matching-channel.type=CLUSTER`), each as a producer: a gateway's
/// session process and its cold spare share its producer id, the gateway's number (T-0522; a cold
/// spare that takes over starts a newer epoch), the admin process is producer 4095.
///
/// **Market-data layer** (T-0266): a manifest with a `marketData` section runs `actives + spares`
/// market-data processes on its `market-data` hosts ([MarketDataSpec]), supervised as
/// `market-data-<n>`. Each is a `market-data-primary` venue process on the cluster's output streams
/// (`--market.transport.matching-channel.type=CLUSTER`, no producer of its own), with its FIX port
/// `processBasePort + n`, unbound until the coordinator gives it a slot
/// (`--market.market-data.slots.*`, in the orchestrator's etcd), and a readiness file it writes
/// once every shard's books have arrived. Process `n`'s Aeron endpoints are in a block of its own,
/// from `aeronBasePort + 2000 + 20 n`: shard `s`'s output at `+ s`, the admin broadcast at `+ 16`.
///
/// **The gateways' read-back** (T-0513, ADR 056): with the matching cluster, each session process
/// (`session-active` and `session-cold-spare`) is given every aggregation replica's endpoint for
/// gateways (`--market.session.read-back.replicas`), from which it reads its state back at each
/// start and at a takeover.
public final class ManifestHostResolver implements DeployDriver.HostResolver {

    /// The first port of the Aeron channels unless the coordinator configures another.
    public static final int DEFAULT_AERON_BASE_PORT = 40000;

    /// T-0266: the prefix of the market-data layer's records in etcd (`<prefix><region>/`).
    public static final String MARKET_DATA_KEY_PREFIX = "/market/orchestrator/market-data/";

    /// Where the matching cluster's ports start, from the Aeron base port (past every role's block).
    static final int CLUSTER_PORT_OFFSET = 500;
    /// T-0614 (ADR 066, section 7): RFQ's cluster's first port: member `i` uses `+ 10 i + 1..5`.
    static final int RFQ_CLUSTER_PORT_OFFSET = 400;

    /// T-0522 (ADR 057, section 1): the admin process's producer id.
    static final int ADMIN_PRODUCER_ID = 4095;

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
        RoleSpec.RFQ_STANDBY, RoleSpec.DROP_COPY);

    private static final String MATCHING_AERON = "--market.transport.matching-channel.aeron.";
    private static final String MATCHING_CLUSTER = "--market.transport.matching-channel.cluster.";
    private static final String CLUSTER = "--market.cluster.";
    private static final String RFQ_CLUSTER = "--market.rfq.cluster.";
    private static final String RFQ_OUTPUT = "--market.rfq.output.";
    /// T-0617 (ADR 067, section 1): the aggregation replicas' RFQ replay ports, from `aeronBasePort + 3700`: one
    /// for each replica, by its place among the replicas (two may share an address).
    private static final int AGGREGATION_RFQ_OFFSET = 3_700;
    /// T-0617: the RFQ replay port in a market-data process's block (past its shards' outputs and the broadcast).
    private static final int MARKET_DATA_RFQ_REPLAY = 17;
    /// T-0617: the RFQ replay port in a role's block of four (`+0` is a matching role's commands, `+1` a session
    /// process's events, `+2` the admin broadcast, `+3` the admin process's requests): no reader of RFQ's output
    /// given it here is session-side, so `+1` is free in its block.
    private static final int RFQ_REPLAY_OFFSET = 1;
    private static final String AGGREGATION = "--market.aggregation.";
    private static final String UDP_ENDPOINT = "aeron:udp?endpoint=";
    /// T-0539: the aggregation replicas' ports, from `aeronBasePort + 3500`: three for each replica
    /// (T-0543 added the third, where it answers gateways).
    private static final int AGGREGATION_OFFSET = 3_500;
    private static final int AGGREGATION_PORTS = 3;
    private static final String DROP_COPY = "--market.drop-copy.";
    /// T-0606: the drop-copy instances' replay ports, from `aeronBasePort + 3800`: one for each instance.
    private static final int DROP_COPY_OFFSET = 3_800;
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
    /// T-0522: where the port blocks of the session processes of gateway 2 and more start.
    private static final int GATEWAY_PORT_OFFSET = 4_000;
    /// T-0522: where their shard outputs start.
    private static final int GATEWAY_SHARD_OUTPUT_OFFSET = 5_000;
    /// The highest UDP port.
    private static final int MAX_PORT = 65_535;
    /// Shards per session-side process in that block.
    private static final int MAX_SHARDS = 16;
    /// T-0266: the start of the market-data processes' endpoint blocks.
    private static final int MARKET_DATA_OFFSET = 2_000;
    /// T-0266: the ports of one market-data process's block.
    private static final int MARKET_DATA_STRIDE = 20;
    /// T-0266: the first of the market-data processes' Artio library streams, four each.
    private static final int MARKET_DATA_LIBRARY_STREAMS = 6_000;
    /// T-0266: the admin broadcast's port in a market-data process's block.
    private static final int MARKET_DATA_BROADCAST = 16;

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
        RoleSpec role = RoleSpec.ofProcess(roleWire);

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
        if (role == RoleSpec.MARKET_DATA) {
            int number = MarketDataSpec.processOf(roleWire);
            MarketDataSpec.LayerProcess process = MarketDataSpec.processes(m).stream()
                .filter(p -> p.number() == number && p.host().id().equals(hostId))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                    "Manifest places no market-data process " + roleWire + " on host " + hostId));
            return new DeployDriver.ProcessRef(hostId, roleWire, buildMarketDataCommand(m, process));
        }
        if (role == RoleSpec.EVENT_FEED) {
            EventFeedSpec feed = m.eventFeed();
            if (feed == null) {
                throw new IllegalStateException(
                    "Manifest declares " + processId + " but has no eventFeed section");
            }
            return new DeployDriver.ProcessRef(hostId, roleWire, buildEventFeedCommand(m, host, feed));
        }
        return new DeployDriver.ProcessRef(hostId, roleWire, buildCommand(m, host, role));
    }

    private List<String> buildEventFeedCommand(final DeploymentManifest m, final HostSpec host,
            final EventFeedSpec feed) {
        ArtifactSpec artifact = m.artifact();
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
        addEventFeedClusterArgs(cmd, m, host);
        addRfqOutputArgs(cmd, m, host.address(), endpoint(host, RoleSpec.EVENT_FEED, RFQ_REPLAY_OFFSET));
        return cmd;
    }

    /// T-0524 (ADR 063, section 4): on a matching cluster the feed reads every shard's output recording: it is given
    /// each shard's members, and the members' archives replay to the first port of the feed's block.
    private void addEventFeedClusterArgs(final List<String> cmd, final DeploymentManifest m, final HostSpec host) {
        if (!isCluster(m)) {
            return;
        }
        List<HostRole> members = processes(m, EnumSet.of(RoleSpec.MATCHING_MEMBER));
        int shards = m.matchingShards();
        cmd.add("--market.event-feed.cluster.shards=" + shards);
        for (int shard = 0; shard < shards; shard++) {
            cmd.add("--market.event-feed.cluster." + (shard == 0 ? "" : "shard-" + shard + ".") + "ingress-endpoints="
                + ingressEndpoints(members, shard));
        }
        cmd.add("--market.event-feed.cluster.replay-endpoint="
            + endpoint(host, RoleSpec.EVENT_FEED, 0).substring(UDP_ENDPOINT.length()));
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
        if (role == RoleSpec.SESSION_COLD_SPARE || bindsByName(m, role)) {
            // T-0092 (Feature 036 §7): a session process, its acceptor unbound until the
            // orchestrator names this host active. T-0522 (ADR 057, section 6): on a matching cluster
            // with etcd the manifest's active starts so too, and binds only if its gateway's binding
            // names it; it creates the binding, naming itself, only if none exists.
            cmd.add("--spring.profiles.active=" + RoleSpec.SESSION_ACTIVE.wire() + rfqProfile(m));
            cmd.add("--market.session.mode=COLD_SPARE");
            cmd.add("--market.session.cold-spare.host-id=" + host.id());
            cmd.add("--market.session.cold-spare.region=" + m.region());
            cmd.add("--market.session.cold-spare.etcd-endpoints=" + etcdEndpoints);
            cmd.add("--market.session.cold-spare.key-prefix=" + sessionBindingsKeyPrefix);
            cmd.add("--market.session.cold-spare.gateway=" + host.gatewayOrDefault());
            if (role == RoleSpec.SESSION_ACTIVE) {
                cmd.add("--market.session.cold-spare.creates-binding=true");
            }
        } else {
            cmd.add("--spring.profiles.active=" + role.wire()
                + (role == RoleSpec.SESSION_ACTIVE ? rfqProfile(m) : ""));
        }
        // T-0522 (ADR 057, section 5): the number of gateways, which every venue process's start-up
        // check of the sessions' gateways and the admin process's membership API read.
        cmd.add("--market.session.gateways=" + m.gateways());
        if ((role == RoleSpec.SESSION_ACTIVE || role == RoleSpec.SESSION_COLD_SPARE) && host.orderEntryPort() != null) {
            cmd.add("--market.order-entry.port=" + host.orderEntryPort());
        }
        cmd.add("--market.topology=ROLE_DRIVEN");
        if (isCluster(m)) {
            addClusterArgs(cmd, m, host, role);
            addReadBackArgs(cmd, m, role);
            addAggregationArgs(cmd, m, host, role);
            addDropCopyArgs(cmd, m, host, role);
        }
        addRfqArgs(cmd, m, host, role);
        addAuditArgs(cmd, m, role);
        addRfqReaderArgs(cmd, m, host, role);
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

    /// T-0307 (ADR 049 §4): exactly one process of the venue records the audit trade records. The
    /// audit role does where it can tail matching's events durably: on one host (Chronicle queues
    /// are host-local), not on the matching cluster, with matching's Chronicle channel. Otherwise the
    /// session-active process does, fed by its pollers (durable audit in Topology C is #367). A cold
    /// spare never does.
    ///
    /// T-0617 (ADR 067, section 4): where the audit role records and the manifest has RFQ's cluster, it records
    /// RFQ's trades too, from RFQ's output (`market.audit.rfq.record`, with the reader's settings of
    /// [#addRfqReaderArgs]); the session process, given `market.audit.record=false`, then records no RFQ either.
    private void addAuditArgs(final List<String> cmd, final DeploymentManifest m, final RoleSpec role) {
        boolean auditRoleRecords = auditRoleRecords(m);
        if (role == RoleSpec.AUDIT) {
            cmd.add("--market.audit.record=" + auditRoleRecords);
            if (auditRoleRecords) {
                cmd.add("--market.transport.matching-channel.type=CHRONICLE");
                cmd.add("--market.transport.matching-channel.chronicle-path=" + matchingChroniclePath());
                if (hasRfqCluster(m)) {
                    cmd.add("--market.audit.rfq.record=true");
                }
            }
        } else if (role == RoleSpec.SESSION_ACTIVE) {
            cmd.add("--market.audit.record=" + !auditRoleRecords);
        } else if (role == RoleSpec.SESSION_COLD_SPARE) {
            cmd.add("--market.audit.record=false");
        }
    }

    /// Whether the `audit` role records (T-0307): on one host, off a matching cluster, where the manifest has one.
    private static boolean auditRoleRecords(final DeploymentManifest m) {
        return !crossesHosts(m.topology()) && !isCluster(m)
            && m.hosts().stream().anyMatch(h -> h.hasRole(RoleSpec.AUDIT));
    }

    /// T-0617 (ADR 067, sections 1, 3, 4, 9 and 10): the venue processes other than a gateway that read RFQ's
    /// output when the manifest has RFQ's cluster: the recording `audit` role, `market-data-primary`, `drop-copy`
    /// and `aggregation-replica`. Each is given a replay port of its own: a role's in its block of four
    /// ([#endpoint(DeploymentManifest, HostSpec, RoleSpec, int)]: drop copy's by its place among the deployment's
    /// instances), an aggregation replica's by its place among the replicas, from `aeronBasePort + 3700`.
    private void addRfqReaderArgs(final List<String> cmd, final DeploymentManifest m, final HostSpec host,
            final RoleSpec role) {
        String replay;
        if ((role == RoleSpec.AUDIT && auditRoleRecords(m)) || role == RoleSpec.MARKET_DATA_PRIMARY
                || role == RoleSpec.DROP_COPY) {
            replay = endpoint(m, host, role, RFQ_REPLAY_OFFSET);
        } else if (role == RoleSpec.AGGREGATION_REPLICA) {
            List<HostRole> replicas = processes(m, EnumSet.of(RoleSpec.AGGREGATION_REPLICA));
            int index = 0;
            while (!replicas.get(index).host().id().equals(host.id())) {
                index++;
            }
            replay = UDP_ENDPOINT + host.address() + ":" + (aeronBasePort + AGGREGATION_RFQ_OFFSET + index);
        } else {
            return;
        }
        addRfqOutputArgs(cmd, m, host.address(), replay);
    }

    /// T-0617 (ADR 067, section 1, "Settings"): a reader of RFQ's output that is not a gateway is given RFQ's
    /// members' hosts and first port (as a gateway has them), its own address and the endpoint RFQ's archive replays
    /// to (`aeron:udp?endpoint=host:port`, given as `host:port`); its media driver is an embedded one in a directory
    /// of its own (`aeron-dir`'s default: none of these roles is given a media driver's directory). Nothing when
    /// the manifest has no RFQ cluster: the process reads no RFQ.
    private void addRfqOutputArgs(final List<String> cmd, final DeploymentManifest m, final String address,
            final String replayEndpoint) {
        List<HostRole> members = processes(m, EnumSet.of(RoleSpec.RFQ_MEMBER));
        if (members.isEmpty()) {
            return;
        }
        cmd.add(RFQ_OUTPUT + "hosts=" + String.join(",", members.stream().map(p -> p.host().address()).toList()));
        cmd.add(RFQ_OUTPUT + "base-port=" + (aeronBasePort + RFQ_CLUSTER_PORT_OFFSET));
        cmd.add(RFQ_OUTPUT + "host=" + address);
        cmd.add(RFQ_OUTPUT + "replay-endpoint=" + replayEndpoint.substring(UDP_ENDPOINT.length()));
    }

    // MarketDataSpec's constructor sets the default when the manifest names none.
    private static int processBasePort(final MarketDataSpec layer) {
        return Objects.requireNonNull(layer.processBasePort());
    }

    /// T-0266: a process of the market-data layer.
    private List<String> buildMarketDataCommand(final DeploymentManifest m, final MarketDataSpec.LayerProcess process) {
        MarketDataSpec layer = Objects.requireNonNull(m.marketData());
        HostSpec host = process.host();
        int n = process.number();
        List<String> cmd = new ArrayList<>();
        cmd.add("java");
        cmd.addAll(JVM_FLAGS);
        cmd.add("-Dmarket.topology=ROLE_DRIVEN");
        cmd.add("-jar");
        cmd.add(m.artifact().jar());
        cmd.add("--spring.config.additional-location=file:" + m.artifact().configOverlay());
        // T-0522: every venue process checks the sessions' gateways against the number of gateways (a
        // Spring argument, after the jar: before it the java launcher would take it for a JVM option).
        cmd.add("--market.session.gateways=" + m.gateways());
        cmd.add("--spring.profiles.active=" + RoleSpec.MARKET_DATA_PRIMARY.wire());
        cmd.add("--market.topology=ROLE_DRIVEN");
        cmd.add("--market.market-data.port=" + (processBasePort(layer) + n));
        // Market data is on here only: the overlay leaves it off for the other processes.
        cmd.add("--market.artio.market-data.enabled=true");
        cmd.add("--market.md-fix.enabled=true");
        // Two of the layer's processes on one host share its media driver: each its own library streams.
        cmd.add("--market.artio.market-data.inbound-library-stream=" + (MARKET_DATA_LIBRARY_STREAMS + 4 * n));
        cmd.add("--market.artio.market-data.outbound-library-stream=" + (MARKET_DATA_LIBRARY_STREAMS + 4 * n + 1));
        if (Boolean.TRUE.equals(layer.sbe())) {
            cmd.add("--market.md-sbe.enabled=true");
            cmd.add("--market.md-sbe.control-plane.fix.port=" + (processBasePort(layer) + 100 + n));
            cmd.add("--market.md-sbe.control-plane.inbound-library-stream="
                + (MARKET_DATA_LIBRARY_STREAMS + 4 * n + 2));
            cmd.add("--market.md-sbe.control-plane.outbound-library-stream="
                + (MARKET_DATA_LIBRARY_STREAMS + 4 * n + 3));
        }
        cmd.add("--market.market-data.slots.process=" + n);
        cmd.add("--market.market-data.slots.etcd-endpoints=" + etcdEndpoints);
        cmd.add("--market.market-data.slots.key-prefix=" + MARKET_DATA_KEY_PREFIX + m.region() + "/");
        List<HostRole> members = processes(m, EnumSet.of(RoleSpec.MATCHING_MEMBER));
        int shards = m.matchingShards();
        cmd.add("--market.transport.matching-channel.type=CLUSTER");
        cmd.add(MATCHING_CLUSTER + "shards=" + shards);
        for (int shard = 0; shard < shards; shard++) {
            String key = MATCHING_CLUSTER + (shard == 0 ? "" : "shard-" + shard + ".");
            cmd.add(key + "ingress-endpoints=" + ingressEndpoints(members, shard));
            cmd.add(key + "output-channel=" + marketDataOutput(process, shard));
        }
        cmd.add(MATCHING_CLUSTER + "egress-channel=aeron:udp?endpoint=" + host.address() + ":0");
        cmd.add(MATCHING_CLUSTER + "producer-id=0"); // sends no commands
        Optional<String> requests = processes(m, EnumSet.of(RoleSpec.ADMIN_ACTIVE)).stream().findFirst()
            .map(admin -> endpoint(admin.host(), admin.role(), 3));
        if (requests.isPresent()) {
            cmd.add("--market.admin.broadcast-channel.type=AERON");
            cmd.add(BROADCAST_AERON + "broadcast-channel=" + marketDataBroadcast(process));
            cmd.add(BROADCAST_AERON + "request-channel=" + requests.get());
        }
        // T-0617 (ADR 067, section 3): it prints RFQ's trades from RFQ's output.
        addRfqOutputArgs(cmd, m, host.address(), UDP_ENDPOINT + host.address() + ":"
            + (aeronBasePort + MARKET_DATA_OFFSET + MARKET_DATA_STRIDE * n + MARKET_DATA_RFQ_REPLAY));
        cmd.add(SupervisedProcess.READINESS_FILE_OPTION + transportRoot + "/ready/" + host.id() + "-"
            + process.role());
        return cmd;
    }

    /// T-0266: market-data process `n`'s endpoint of a shard's output stream.
    private String marketDataOutput(final MarketDataSpec.LayerProcess process, final int shard) {
        return "aeron:udp?endpoint=" + process.host().address() + ":"
            + (aeronBasePort + MARKET_DATA_OFFSET + MARKET_DATA_STRIDE * process.number() + shard);
    }

    /// T-0266: market-data process `n`'s endpoint of the admin broadcast.
    private String marketDataBroadcast(final MarketDataSpec.LayerProcess process) {
        return "aeron:udp?endpoint=" + process.host().address() + ":"
            + (aeronBasePort + MARKET_DATA_OFFSET + MARKET_DATA_STRIDE * process.number() + MARKET_DATA_BROADCAST);
    }

    /// The members' ingress endpoints of a shard, `id=host:port,...`.
    private String ingressEndpoints(final List<HostRole> members, final int shard) {
        List<String> ingress = new ArrayList<>();
        for (int id = 0; id < members.size(); id++) {
            ingress.add(id + "=" + members.get(id).host().address() + ":" + (clusterBasePort(shard) + 10 * id + 1));
        }
        return String.join(",", ingress);
    }

    /// Whether the deployment's hosts share no file system, so its channels run over Aeron.
    private static boolean crossesHosts(final TopologyKind topology) {
        return topology == TopologyKind.C || topology == TopologyKind.D || topology == TopologyKind.E;
    }

    /// Whether the manifest runs its matching layer as a cluster (ADR 041).
    /// T-0522 (ADR 057, section 6): whether a session role binds by name: on a matching cluster with
    /// the orchestrator's etcd, every session process does, whatever its role.
    private boolean bindsByName(final DeploymentManifest m, final RoleSpec role) {
        return role == RoleSpec.SESSION_ACTIVE && isCluster(m) && !etcdEndpoints.isBlank();
    }

    /// T-0614 (ADR 066, section 7): RFQ's cluster. A member is given its id (its place among the manifest's
    /// `rfq-member`s), every member's host, the cluster's first port and its directory; a gateway's session process
    /// (and its cold spare) the members' hosts and first port, its producer id (its gateway's number), the
    /// endpoint RFQ's output is replayed to (its block's first port) and, T-0617 (ADR 067, section 2), its RFQ
    /// directory (`gateway-dir`, which holds its `session-position`), and RFQ is on in it.
    private void addRfqArgs(final List<String> cmd, final DeploymentManifest m, final HostSpec host,
            final RoleSpec role) {
        List<HostRole> members = processes(m, EnumSet.of(RoleSpec.RFQ_MEMBER));
        if (members.isEmpty()) {
            return;
        }
        String hosts = String.join(",", members.stream().map(p -> p.host().address()).toList());
        if (role == RoleSpec.RFQ_MEMBER) {
            int memberId = 0;
            while (!members.get(memberId).host().id().equals(host.id())) {
                memberId++;
            }
            cmd.add(RFQ_CLUSTER + "mode=MEMBER");
            cmd.add(RFQ_CLUSTER + "member-id=" + memberId);
            cmd.add(RFQ_CLUSTER + "hosts=" + hosts);
            cmd.add(RFQ_CLUSTER + "base-port=" + (aeronBasePort + RFQ_CLUSTER_PORT_OFFSET));
            cmd.add(RFQ_CLUSTER + "dir=" + transportRoot + "/rfq-cluster/member-" + memberId);
            cmd.add("--market.rfq.enabled=true");
        } else if (role == RoleSpec.SESSION_ACTIVE || role == RoleSpec.SESSION_COLD_SPARE) {
            cmd.add("--market.rfq.enabled=true");
            cmd.add(RFQ_CLUSTER + "mode=REMOTE");
            cmd.add(RFQ_CLUSTER + "hosts=" + hosts);
            cmd.add(RFQ_CLUSTER + "base-port=" + (aeronBasePort + RFQ_CLUSTER_PORT_OFFSET));
            cmd.add(RFQ_CLUSTER + "producer-id=" + host.gatewayOrDefault());
            cmd.add(RFQ_CLUSTER + "replay-endpoint=" + endpoint(host, role, 0).substring(UDP_ENDPOINT.length()));
            cmd.add(RFQ_CLUSTER + "host=" + host.address());
            cmd.add(RFQ_CLUSTER + "gateway-dir=" + transportRoot + "/rfq-gateway");
        }
    }

    /// T-0614: a gateway runs RFQ's gateway side (`rfq-active`) when the manifest has RFQ's cluster.
    private static String rfqProfile(final DeploymentManifest m) {
        return hasRfqCluster(m) ? ",rfq-active" : "";
    }

    /// Whether the manifest runs RFQ's cluster (`rfq-member` roles, ADR 066).
    private static boolean hasRfqCluster(final DeploymentManifest m) {
        return !processes(m, EnumSet.of(RoleSpec.RFQ_MEMBER)).isEmpty();
    }

    private static boolean isCluster(final DeploymentManifest m) {
        return !processes(m, EnumSet.of(RoleSpec.MATCHING_MEMBER)).isEmpty();
    }

    /// ADR 041: a member's settings, or a session-side process's connection to the cluster.
    private void addClusterArgs(final List<String> cmd, final DeploymentManifest m, final HostSpec host,
            final RoleSpec role) {
        List<HostRole> members = processes(m, EnumSet.of(RoleSpec.MATCHING_MEMBER));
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
                String key = MATCHING_CLUSTER + (shard == 0 ? "" : "shard-" + shard + ".");
                cmd.add(key + "ingress-endpoints=" + ingressEndpoints(members, shard));
                cmd.add(key + "output-channel=" + shardOutput(host, role, shard));
            }
            cmd.add(MATCHING_CLUSTER + "egress-channel=aeron:udp?endpoint=" + host.address() + ":0");
            addSettlementReplay(cmd, host, role);
            // T-0522 (ADR 057, section 1): a session process is its gateway's producer (its cold spare
            // shares it); the admin process is producer 4095.
            cmd.add(MATCHING_CLUSTER + "producer-id=" + (role == RoleSpec.ADMIN_ACTIVE ? ADMIN_PRODUCER_ID
                : host.gatewayOrDefault()));
            // T-0522 (ADR 057, section 5): with several gateways no gateway follows migrations, and the
            // coordinator refuses a live move until T-0525 removes it.
            if (shards > 1 && role == RoleSpec.SESSION_ACTIVE && !etcdEndpoints.isBlank() && m.gateways() == 1) {
                // ADR 041 "Migration": the session's agent moves instruments between the shards,
                // following the coordinator's migration records.
                cmd.add("--market.migration.etcd-endpoints=" + etcdEndpoints);
                cmd.add("--market.migration.key-prefix=" + migrationsKeyPrefix);
            }
        }
    }

    /// T-0539 (ADR 055): an aggregation replica's settings. It finds each shard's members by the
    /// cluster's hosts and base ports, as a member does. Each replica has three ports of its own, by
    /// its place among the replicas (from `aeronBasePort + 3500`): its replays arrive at the first,
    /// a peer's requests for a checkpoint at the second, and the gateways' requests at the third
    /// (T-0543, ADR 056). Its peers are the other replicas, and its directory is its own, beside the
    /// cluster's.
    ///
    /// **It declares no readiness file.** A replica with no checkpoint waits for every peer to
    /// answer before it reads, and a deploy starts processes one at a time and waits for each one's
    /// readiness: the first replica of a new deployment would wait for a peer that the deploy had
    /// not started, and the deploy for the first replica. So the deploy waits only until a replica
    /// runs; `aggregation.replica.ready` says when it reads.
    private void addAggregationArgs(final List<String> cmd, final DeploymentManifest m, final HostSpec host,
            final RoleSpec role) {
        if (role != RoleSpec.AGGREGATION_REPLICA) {
            return;
        }
        List<HostRole> members = processes(m, EnumSet.of(RoleSpec.MATCHING_MEMBER));
        List<HostRole> replicas = processes(m, EnumSet.of(RoleSpec.AGGREGATION_REPLICA));
        int shards = m.matchingShards();
        cmd.add(AGGREGATION + "dir=" + transportRoot + "/aggregation/" + host.id());
        cmd.add(AGGREGATION + "hosts=" + String.join(",", members.stream().map(p -> p.host().address()).toList()));
        cmd.add(AGGREGATION + "shards=" + shards);
        for (int shard = 0; shard < shards; shard++) {
            cmd.add(AGGREGATION + (shard == 0 ? "" : "shard-" + shard + ".") + "base-port=" + clusterBasePort(shard));
        }
        List<String> peers = new ArrayList<>();
        for (int index = 0; index < replicas.size(); index++) {
            HostSpec replica = replicas.get(index).host();
            if (replica.id().equals(host.id())) {
                cmd.add(AGGREGATION + "replay-endpoint=" + aggregationEndpoint(replica, index, 0));
                cmd.add(AGGREGATION + "checkpoint-endpoint=" + aggregationEndpoint(replica, index, 1));
                cmd.add(AGGREGATION + "gateway-endpoint=" + aggregationEndpoint(replica, index, 2));
            } else {
                peers.add(aggregationEndpoint(replica, index, 1));
            }
        }
        if (!peers.isEmpty()) {
            cmd.add(AGGREGATION + "peers=" + String.join(",", peers));
        }
        addDeciderArgs(cmd, m, host, replicas);
    }

    /// T-0606 (ADR 064, section 2): a drop-copy instance reads every shard's output from followers, as the replicas
    /// do: it is given each shard's members (as a gateway has them), a replay port of its own (from
    /// `aeronBasePort + 3800`, by its place among the deployment's drop-copy instances), its partition, the firms the
    /// partition serves and its FIX port.
    private void addDropCopyArgs(final List<String> cmd, final DeploymentManifest m, final HostSpec host,
            final RoleSpec role) {
        if (role != RoleSpec.DROP_COPY) {
            return;
        }
        List<HostRole> members = processes(m, EnumSet.of(RoleSpec.MATCHING_MEMBER));
        List<HostRole> instances = processes(m, EnumSet.of(RoleSpec.DROP_COPY));
        int shards = m.matchingShards();
        cmd.add(MATCHING_CLUSTER + "shards=" + shards);
        for (int shard = 0; shard < shards; shard++) {
            cmd.add(MATCHING_CLUSTER + (shard == 0 ? "" : "shard-" + shard + ".") + "ingress-endpoints="
                + ingressEndpoints(members, shard));
        }
        int index = 0;
        while (!instances.get(index).host().id().equals(host.id())) {
            index++;
        }
        cmd.add(DROP_COPY + "replay-endpoint=" + host.address() + ":" + (aeronBasePort + DROP_COPY_OFFSET + index));
        HostSpec.DropCopy spec = host.dropCopy();
        if (spec != null) {
            cmd.add(DROP_COPY + "partition=" + spec.partition());
            cmd.add(DROP_COPY + "firms=" + String.join(",", spec.firms().stream().map(String::valueOf).toList()));
            if (spec.port() != null) {
                cmd.add(DROP_COPY + "port=" + spec.port());
            }
        }
    }

    /// T-0588 (ADR 060, section 1): the deciding replica. With etcd every replica campaigns for the
    /// lease; without it the first replica, in the manifest's order, decides with no lease (`always`)
    /// and the others never do.
    private void addDeciderArgs(final List<String> cmd, final DeploymentManifest m, final HostSpec host,
            final List<HostRole> replicas) {
        if (!etcdEndpoints.isBlank()) {
            cmd.add(AGGREGATION + "decider.mode=lease");
            cmd.add(AGGREGATION + "decider.etcd-endpoints=" + etcdEndpoints);
            cmd.add(AGGREGATION + "decider.region=" + m.region());
            cmd.add(AGGREGATION + "decider.holder-id=" + host.id());
        } else if (replicas.get(0).host().id().equals(host.id())) {
            cmd.add(AGGREGATION + "decider.mode=always");
        }
    }

    /// One of the three ports of the replica at `index` among the deployment's replicas, as `host:port`.
    private String aggregationEndpoint(final HostSpec host, final int index, final int offset) {
        return host.address() + ":" + (aeronBasePort + AGGREGATION_OFFSET + AGGREGATION_PORTS * index + offset);
    }

    /// T-0513 (ADR 056, section 4): a session process reads its state back from an aggregation
    /// replica, so it is given the endpoint of each one, in the manifest's order.
    private void addReadBackArgs(final List<String> cmd, final DeploymentManifest m, final RoleSpec role) {
        if (role != RoleSpec.SESSION_ACTIVE && role != RoleSpec.SESSION_COLD_SPARE) {
            return;
        }
        List<HostRole> replicas = processes(m, EnumSet.of(RoleSpec.AGGREGATION_REPLICA));
        List<String> endpoints = new ArrayList<>();
        for (int index = 0; index < replicas.size(); index++) {
            endpoints.add(aggregationEndpoint(replicas.get(index).host(), index, 2));
        }
        if (!endpoints.isEmpty()) {
            cmd.add("--market.session.read-back.replicas=" + String.join(",", endpoints));
        }
    }

    /// T-0599 (ADR 062, "Settings"): gateway 1 and its spare settle, where settlement is configured, from every
    /// shard's recording: the members' archives replay to the process's fourth port.
    private void addSettlementReplay(final List<String> cmd, final HostSpec host, final RoleSpec role) {
        if (role != RoleSpec.ADMIN_ACTIVE && host.gatewayOrDefault() == 1) {
            cmd.add("--market.eod.replay-endpoint=" + endpoint(host, role, 3).substring(UDP_ENDPOINT.length()));
        }
    }

    /// The first port of a shard's cluster: shard 0's at `aeronBasePort + 500`, each next one 100
    /// further (member `i` uses `+ 10 i + 1..5`).
    private int clusterBasePort(final int shard) {
        return aeronBasePort + CLUSTER_PORT_OFFSET + SHARD_PORT_STRIDE * shard;
    }

    /// T-0606: as [#endpoint(HostSpec, RoleSpec, int)], but a drop-copy instance's ports are by its place among the
    /// deployment's instances (from `aeronBasePort + 3850`, four each), since two may share an address.
    private String endpoint(final DeploymentManifest m, final HostSpec host, final RoleSpec role, final int offset) {
        if (role != RoleSpec.DROP_COPY) {
            return endpoint(host, role, offset);
        }
        List<HostRole> instances = processes(m, EnumSet.of(RoleSpec.DROP_COPY));
        int index = 0;
        while (index < instances.size() && !instances.get(index).host().id().equals(host.id())) {
            index++;
        }
        return UDP_ENDPOINT + host.address() + ":" + (aeronBasePort + DROP_COPY_OFFSET + 50 + 4 * index + offset);
    }

    // A role's ordinal is its port block in the deployment's documented port layout.
    /// A session-side process's endpoint of a shard's output stream: shard 0's is its port at
    /// offset 1; shard `n`'s is in a block of its own, from `aeronBasePort + 1000`.
    @SuppressWarnings("EnumOrdinal")
    private String shardOutput(final HostSpec host, final RoleSpec role, final int shard) {
        if (shard == 0) {
            return endpoint(host, role, 1);
        }
        int gatewayBlock = gatewayBlock(host, role);
        return "aeron:udp?endpoint=" + host.address() + ":" + (gatewayBlock < 0
            ? aeronBasePort + SHARD_OUTPUT_OFFSET + MAX_SHARDS * role.ordinal() + shard
            : aeronBasePort + GATEWAY_SHARD_OUTPUT_OFFSET + MAX_SHARDS * gatewayBlock + shard);
    }

    /// Every session-side process's endpoint of a shard's output stream, and (T-0266) every
    /// market-data process's, comma-separated.
    private String shardOutputsOf(final DeploymentManifest m, final int shard) {
        List<String> outputs = new ArrayList<>(processes(m, SESSION_SIDE_ROLES).stream()
            .map(p -> shardOutput(p.host(), p.role(), shard)).toList());
        for (final MarketDataSpec.LayerProcess process : MarketDataSpec.processes(m)) {
            outputs.add(marketDataOutput(process, shard));
        }
        return String.join(",", outputs);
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
            List<String> readers = new ArrayList<>();
            readers.add(endpointsOf(m, BROADCAST_READER_ROLES, 2));
            for (final MarketDataSpec.LayerProcess process : MarketDataSpec.processes(m)) {
                readers.add(marketDataBroadcast(process)); // T-0266
            }
            cmd.add(BROADCAST_AERON + "broadcast-destinations="
                + String.join(",", readers.stream().filter(r -> !r.isEmpty()).toList()));
            cmd.add(BROADCAST_AERON + "request-channel=" + requests.get());
        } else if (BROADCAST_READER_ROLES.contains(role)) {
            cmd.add("--market.admin.broadcast-channel.type=AERON");
            cmd.add(BROADCAST_AERON + "broadcast-channel=" + endpoint(m, host, role, 2));
            cmd.add(BROADCAST_AERON + "request-channel=" + requests.get());
        }
    }

    // A role's ordinal is its port block in the deployment's documented port layout.
    /// `aeron:udp?endpoint=<host address>:<port>` of one of a process's four ports.
    @SuppressWarnings("EnumOrdinal")
    private String endpoint(final HostSpec host, final RoleSpec role, final int offset) {
        int gatewayBlock = gatewayBlock(host, role);
        int port = gatewayBlock < 0 ? aeronBasePort + 4 * role.ordinal() + offset
            : aeronBasePort + GATEWAY_PORT_OFFSET + 4 * gatewayBlock + offset;
        return UDP_ENDPOINT + host.address() + ":" + port;
    }

    /// T-0522: the ports a manifest's gateways of 2 and more would get are valid, and no two of their
    /// processes on one address share one (the gateways' blocks run into each other past 125 gateways
    /// on one address, and past the port range sooner from a high base port).
    @Override
    public List<String> problems(final DeploymentManifest m) {
        List<String> problems = new ArrayList<>();
        java.util.Map<String, String> owners = new java.util.HashMap<>();
        for (final HostRole process : processes(m, EnumSet.of(RoleSpec.SESSION_ACTIVE, RoleSpec.SESSION_COLD_SPARE))) {
            if (gatewayBlock(process.host(), process.role()) < 0) {
                continue;
            }
            // The endpoints a session process listens on: its events (+1) and the admin broadcast (+2); +0 is
            // a matching role's, +3 the admin process's.
            List<String> endpoints = new ArrayList<>();
            endpoints.add(endpoint(process.host(), process.role(), 1));
            endpoints.add(endpoint(m, process.host(), process.role(), 2));
            for (int shard = 1; shard < m.matchingShards(); shard++) {
                endpoints.add(shardOutput(process.host(), process.role(), shard));
            }
            String name = process.host().id() + ":" + process.role().wire();
            for (final String endpoint : endpoints) {
                String address = endpoint.substring(endpoint.indexOf("endpoint=") + "endpoint=".length());
                int port = Integer.parseInt(address.substring(address.lastIndexOf(':') + 1));
                String owner = owners.putIfAbsent(address, name);
                if (port > MAX_PORT) {
                    problems.add(name + " (gateway " + process.host().gatewayOrDefault() + ") would get port " + port
                        + ", past " + MAX_PORT + ": fewer gateways, or a lower aeron-base-port");
                } else if (owner != null && !owner.equals(name)) {
                    problems.add(name + " and " + owner + " would share " + address
                        + ": put gateways on more addresses");
                }
            }
        }
        return problems;
    }

    /// T-0522 (ADR 057, section 5): a session process of gateway 2 or more has a port block of its own
    /// (its active's, then its spare's), from `aeronBasePort + 4000`, and its shard outputs from
    /// `aeronBasePort + 5000`, so that gateways on one address do not share ports (gateway 1 keeps
    /// the role's block); -1 for any other process.
    private static int gatewayBlock(final HostSpec host, final RoleSpec role) {
        boolean spare = role == RoleSpec.SESSION_COLD_SPARE;
        if ((!spare && role != RoleSpec.SESSION_ACTIVE) || host.gatewayOrDefault() <= 1) {
            return -1;
        }
        return 2 * (host.gatewayOrDefault() - 2) + (spare ? 1 : 0);
    }

    /// The endpoints, at `offset`, of every process of the deployment that runs one of `roles`,
    /// comma-separated.
    private String endpointsOf(final DeploymentManifest m, final Set<RoleSpec> roles, final int offset) {
        List<String> endpoints = new ArrayList<>();
        for (final HostRole process : processes(m, roles)) {
            endpoints.add(endpoint(m, process.host(), process.role(), offset));
        }
        return String.join(",", endpoints);
    }

    private static List<HostRole> processes(final DeploymentManifest m, final Set<RoleSpec> roles) {
        List<HostRole> processes = new ArrayList<>();
        for (final HostSpec host : m.hosts()) {
            for (final RoleSpec role : host.roles()) {
                if (roles.contains(role)) {
                    processes.add(new HostRole(host, role));
                }
            }
        }
        return processes;
    }

    /// One role on one host.
    private record HostRole(HostSpec host, RoleSpec role) {
    }

    private String matchingChroniclePath() {
        return transportRoot + "/matching";
    }

    private String adminChroniclePath() {
        return transportRoot + "/admin";
    }
}
