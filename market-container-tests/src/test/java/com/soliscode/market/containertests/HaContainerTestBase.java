/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.containertests;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;

import com.github.dockerjava.api.command.KillContainerCmd;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Volume;

/// Abstract JUnit 5 base class for Phase 2 HA container tests.
///
/// Extends {@link ContainerTestBase} to add an etcd container, a matching-standby
/// container, and a shared named Docker volume. Overrides the startup sequence to
/// launch containers in etcd-first order (CT-08). Provides helpers for SIGKILL,
/// standby lag polling, and promotion detection.
///
/// Teardown: {@code @AfterAll} in this class stops all Phase 2 containers and the
/// shared volume, then nulls out fields so the inherited
/// {@code ContainerTestBase.tearDownPhase1()} skips already-stopped containers.
@SuppressWarnings("resource")
public abstract class HaContainerTestBase extends ContainerTestBase {

    protected static final int ETCD_CLIENT_PORT = 2379;

    /// Default etcd lease TTL / heartbeat for HA container tests. The
    /// validator requires {@code ttl >= 2 && heartbeat < ttl/2} (integer
    /// seconds), so these are the floor-ish defaults. RTO-sensitive tests
    /// override via {@link #startPhase2Containers(int, int)} to shrink the
    /// unplanned-failover lease-expiry window.
    protected static final int DEFAULT_LEASE_TTL_SECONDS = 10;
    protected static final int DEFAULT_LEASE_HEARTBEAT_SECONDS = 3;

    protected static GenericContainer<?> etcdContainer;
    protected static GenericContainer<?> standbyContainer;
    protected static String sharedVolumeName;

    private static final Logger LOG = LoggerFactory.getLogger(HaContainerTestBase.class);

    /// Starts the Phase 2 four-container topology and blocks until all containers
    /// are ready. Call from {@code @BeforeAll} in the concrete subclass.
    ///
    /// Startup order (CT-08):
    /// 1. Create Docker network and shared volume name.
    /// 2. Start etcd; await health endpoint.
    /// 3. Start matching-primary (lease=ETCD, volume mounted); await {@code recovery} UP.
    /// 4. Start matching-standby (same volume, standby role); await liveness.
    /// 5. Start relay; await {@code relayReadiness} UP.
    /// 6. Await standby lag metric availability; init FIX clients.
    protected static void startPhase2Containers() throws Exception {
        startPhase2Containers(DEFAULT_LEASE_TTL_SECONDS, DEFAULT_LEASE_HEARTBEAT_SECONDS);
    }

    /// Variant allowing the etcd lease TTL + heartbeat to be tuned. RTO tests
    /// pass a short TTL (e.g. 2 s) to bound the unplanned-failover lease-expiry
    /// wait; the validator constraint is {@code ttl >= 2 && heartbeat < ttl/2}.
    ///
    /// @param leaseTtlSeconds       etcd lease TTL in seconds (>= 2)
    /// @param leaseHeartbeatSeconds primary heartbeat interval (< ttl/2)
    @SuppressWarnings("unchecked")
    protected static void startPhase2Containers(final int leaseTtlSeconds,
                                                final int leaseHeartbeatSeconds) throws Exception {
        network = Network.newNetwork();
        sharedVolumeName = "market-ct-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);

        // 1. Start etcd
        etcdContainer = new GenericContainer<>("quay.io/coreos/etcd:v3.5.17")
                .withNetwork(network)
                .withNetworkAliases("etcd")
                .withCommand("etcd",
                        "--listen-client-urls=http://0.0.0.0:" + ETCD_CLIENT_PORT,
                        "--advertise-client-urls=http://etcd:" + ETCD_CLIENT_PORT)
                .withExposedPorts(ETCD_CLIENT_PORT)
                .waitingFor(Wait.forHttp("/health").forPort(ETCD_CLIENT_PORT)
                        .withStartupTimeout(STARTUP_TIMEOUT));
        etcdContainer.start();
        LOG.info("etcd started; container={}", etcdContainer.getContainerId());

        Bind sharedBind = new Bind(sharedVolumeName, new Volume("/data/market"));

        // 2. Start matching-primary
        primaryContainer = new GenericContainer<>(MARKET_IMAGE)
                .withNetwork(network)
                .withNetworkAliases("matching-primary")
                // ROLE_DRIVEN so MarketApplication honours SPRING_PROFILES_ACTIVE and
                // does not inject topology-a (the MARKET_TOPOLOGY default), which would
                // collide with the topology-c-primary bean set.
                .withEnv("MARKET_TOPOLOGY", "ROLE_DRIVEN")
                .withEnv("SPRING_PROFILES_ACTIVE", "topology-c-primary")
                .withEnv("MARKET_LEASE_TYPE", "ETCD")
                .withEnv("MARKET_LEASE_ETCD_ENDPOINTS", "http://etcd:" + ETCD_CLIENT_PORT)
                .withEnv("MARKET_LEASE_ETCD_TTL_SECONDS", Integer.toString(leaseTtlSeconds))
                .withEnv("MARKET_LEASE_ETCD_HEARTBEAT_INTERVAL_SECONDS",
                        Integer.toString(leaseHeartbeatSeconds))
                .withCreateContainerCmdModifier(cmd ->
                        cmd.withHostConfig(new HostConfig().withBinds(sharedBind)))
                .withExposedPorts(OE_PORT, MANAGEMENT_PORT)
                .waitingFor(Wait.forHttp("/actuator/health/liveness")
                        .forPort(MANAGEMENT_PORT)
                        .withStartupTimeout(STARTUP_TIMEOUT));
        applyJacocoAgent(primaryContainer, "jacoco-primary.exec");
        primaryContainer.start();
        LOG.info("matching-primary started (HA); container={}", primaryContainer.getContainerId());

        awaitHealthUp(primaryContainer, MANAGEMENT_PORT, "recovery", STARTUP_TIMEOUT);

        String primaryAeronMdUri = aeronUdpUri("matching-primary", AERON_MD_PORT);

        // 3. Start standby
        standbyContainer = new GenericContainer<>(MARKET_IMAGE)
                .withNetwork(network)
                .withNetworkAliases("matching-standby")
                .withEnv("MARKET_TOPOLOGY", "ROLE_DRIVEN")
                .withEnv("SPRING_PROFILES_ACTIVE", "topology-c-primary")
                .withEnv("MARKET_MATCHING_ROLE", "standby")
                .withEnv("MARKET_LEASE_TYPE", "ETCD")
                .withEnv("MARKET_LEASE_ETCD_ENDPOINTS", "http://etcd:" + ETCD_CLIENT_PORT)
                .withEnv("MARKET_LEASE_ETCD_TTL_SECONDS", Integer.toString(leaseTtlSeconds))
                .withEnv("MARKET_LEASE_ETCD_HEARTBEAT_INTERVAL_SECONDS",
                        Integer.toString(leaseHeartbeatSeconds))
                .withCreateContainerCmdModifier(cmd ->
                        cmd.withHostConfig(new HostConfig().withBinds(sharedBind)))
                // Expose the OE port so an HA failover test can re-point its FIX
                // client at the promoted standby's order-entry acceptor (T-0130).
                .withExposedPorts(OE_PORT, MANAGEMENT_PORT)
                .waitingFor(Wait.forHttp("/actuator/health/liveness")
                        .forPort(MANAGEMENT_PORT)
                        .withStartupTimeout(STARTUP_TIMEOUT));
        applyJacocoAgent(standbyContainer, "jacoco-standby.exec");
        standbyContainer.start();
        LOG.info("matching-standby started; container={}", standbyContainer.getContainerId());

        // 4. Start relay
        relayContainer = new GenericContainer<>(MARKET_IMAGE)
                .withNetwork(network)
                .withNetworkAliases("relay")
                .withEnv("MARKET_TOPOLOGY", "ROLE_DRIVEN")
                .withEnv("SPRING_PROFILES_ACTIVE", "topology-c-relay")
                .withEnv("MARKET_MARKETDATA_RELAY_CHANNEL_AERON_ENDPOINT", primaryAeronMdUri)
                .withExposedPorts(MD_PORT, MANAGEMENT_PORT)
                .waitingFor(Wait.forHttp("/actuator/health/liveness")
                        .forPort(MANAGEMENT_PORT)
                        .withStartupTimeout(STARTUP_TIMEOUT));
        applyJacocoAgent(relayContainer, "jacoco-relay.exec");
        relayContainer.start();
        LOG.info("relay started (HA); container={}", relayContainer.getContainerId());

        // Await standby lag metric to confirm standby is replicating
        awaitStandbyLagBelow(Long.MAX_VALUE, STARTUP_TIMEOUT);

        awaitHealthUp(relayContainer, MANAGEMENT_PORT, "relayReadiness", STARTUP_TIMEOUT);

        initFixClients();
    }

    /// Issues SIGKILL to the matching-primary container. Returns immediately;
    /// does not wait for the container to stop.
    protected static void triggerPrimaryKill() {
        LOG.info("SIGKILL matching-primary: container={}", primaryContainer.getContainerId());
        try (KillContainerCmd killCmd = primaryContainer.getDockerClient()
                .killContainerCmd(primaryContainer.getContainerId())) {
            killCmd.exec();
        }
    }

    /// Gracefully stops the matching-primary container (SIGTERM, then SIGKILL
    /// after {@code graceSeconds}). Unlike {@link #triggerPrimaryKill()}, this
    /// gives the primary's Spring context a chance to shut down cleanly and
    /// **voluntarily release its etcd lease** — modelling a *planned* failover,
    /// whose RTO skips the TTL-expiry wait (the standby acquires on its next
    /// poll). Returns immediately.
    ///
    /// @param graceSeconds seconds Docker waits after SIGTERM before SIGKILL
    protected static void triggerPrimaryGracefulStop(final int graceSeconds) {
        LOG.info("SIGTERM (graceful stop) matching-primary: container={}",
                primaryContainer.getContainerId());
        primaryContainer.getDockerClient()
                .stopContainerCmd(primaryContainer.getContainerId())
                .withTimeout(graceSeconds)
                .exec();
    }

    /// Re-points the shared order-entry FIX client at the promoted standby's
    /// OE acceptor and re-establishes the session. Call after
    /// {@link #awaitPromotion(Duration)}. The standby serves OE on the same
    /// internal {@link #OE_PORT} but a distinct host-mapped port (no virtual-IP
    /// — the zero-reconnect handoff is Path-B / T-0137), so the client must
    /// reconnect to a new endpoint.
    protected static void reconnectOrderEntryClientToStandby() {
        String host = standbyContainer.getHost();
        int oePort = standbyContainer.getMappedPort(OE_PORT);
        LOG.info("Reconnecting order-entry client to promoted standby at {}:{}", host, oePort);
        orderEntryClient.reconnect(host, oePort);
    }

    /// Host the standby's OE acceptor is reachable on (mapped from {@link #OE_PORT}).
    protected static String standbyOrderEntryHost() {
        return standbyContainer.getHost();
    }

    /// Host-mapped port for the standby's OE acceptor.
    protected static int standbyOrderEntryPort() {
        return standbyContainer.getMappedPort(OE_PORT);
    }

    /// Polls the standby's lag metric until its value is &lt;= {@code threshold}.
    /// Uses the mapped management port on the standby container and HTTP GET on
    /// {@code /actuator/metrics/matching.standby.lag}.
    ///
    /// @param threshold maximum acceptable lag value; pass {@code Long.MAX_VALUE}
    ///                  to wait for the metric to become available regardless of value
    /// @param timeout   maximum wait duration
    protected static void awaitStandbyLagBelow(final long threshold, final Duration timeout) {
        String host = standbyContainer.getHost();
        int port = standbyContainer.getMappedPort(MANAGEMENT_PORT);
        ContainerReadinessPoller.awaitMetricBelow(
                host, port, "matching.standby.lag",
                threshold, timeout, standbyContainer::getLogs);
    }

    /// Polls the standby's health endpoint until the matching {@code recovery}
    /// component reports {@code "UP"}, indicating the standby has been promoted
    /// to primary role.
    ///
    /// @param timeout maximum wait duration
    protected static void awaitPromotion(final Duration timeout) {
        LOG.info("Awaiting standby promotion to primary role...");
        awaitHealthUp(standbyContainer, MANAGEMENT_PORT, "recovery", timeout);
        LOG.info("Standby promotion confirmed");
    }

    /// Phase 2 teardown: stops FIX clients and all four containers in reverse
    /// startup order, removes the shared named volume, then nulls all references
    /// so the inherited {@code ContainerTestBase.tearDownPhase1()} skips them.
    @AfterAll
    static void tearDownPhase2() throws Exception {
        stopPhase2Containers();
    }

    /// Stops the four Phase 2 containers in reverse startup order, removes the
    /// shared named volume, and nulls all references. Idempotent — safe to call
    /// from an {@code @AfterEach} (for tests that boot a fresh topology per
    /// method, e.g. destructive kill-scenario RTO tests) and again from the
    /// inherited {@code @AfterAll} teardown.
    protected static void stopPhase2Containers() throws Exception {
        stopClientQuietly(orderEntryClient);
        orderEntryClient = null;
        stopClientQuietly(marketDataClient);
        marketDataClient = null;

        stopContainerQuietly(relayContainer, "relay");
        relayContainer = null;
        stopContainerQuietly(standbyContainer, "matching-standby");
        standbyContainer = null;
        stopContainerQuietly(primaryContainer, "matching-primary");
        primaryContainer = null;
        stopContainerQuietly(etcdContainer, "etcd");
        etcdContainer = null;

        if (network != null) {
            network.close();
            network = null;
        }

        if (sharedVolumeName != null) {
            try {
                DockerClientFactory.lazyClient()
                        .removeVolumeCmd(sharedVolumeName)
                        .exec();
                LOG.info("Removed shared volume: {}", sharedVolumeName);
            } catch (final Exception e) {
                LOG.warn("Failed to remove shared volume {}: {}", sharedVolumeName, e.getMessage());
            }
            sharedVolumeName = null;
        }
    }
}
