/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.containertests;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.utility.MountableFile;

import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.marketdata.MarketDataTestClient;

/// Abstract JUnit 5 base class for Phase 1 Topology C container tests.
///
/// Manages the two-container topology (matching-primary + relay), a shared
/// Docker network with named aliases, dynamic port discovery, and FIX client
/// lifecycle. All Phase 1 test classes extend this and call
/// {@link #startPhase1Containers()} from their own {@code @BeforeAll}.
///
/// Container lifecycle: manual {@link GenericContainer#start()} /
/// {@link GenericContainer#stop()} in {@code @BeforeAll} / {@code @AfterAll} —
/// not Testcontainers' {@code @Container} annotation — so Phase 2 can SIGKILL
/// containers mid-test without fighting the extension lifecycle.
///
/// Aeron inter-container addressing: Docker network aliases used as hostnames in
/// {@code aeron:udp?endpoint=<alias>:<port>} URIs. Aliases are stable within a
/// given {@link Network} instance.
@SuppressWarnings("resource")
public abstract class ContainerTestBase {

    // Internal container ports
    protected static final int OE_PORT = 9010;
    protected static final int MD_PORT = 9020;
    protected static final int MANAGEMENT_PORT = 8080;
    protected static final int AERON_MD_PORT = 40001;

    protected static final Duration STARTUP_TIMEOUT = Duration.ofSeconds(120);
    protected static final Duration TEST_TIMEOUT = Duration.ofSeconds(10);

    // Per-test-class state; populated in startPhase1Containers()
    protected static Network network;
    protected static GenericContainer<?> primaryContainer;
    protected static GenericContainer<?> relayContainer;
    protected static FixTestClient orderEntryClient;
    protected static MarketDataTestClient marketDataClient;

    // Market fat JAR image — package-private so HaContainerTestBase can reference it.
    // Built once and shared across all container test classes; ImageFromDockerfile
    // caches the image tag between test runs so a rebuild only happens when the
    // Dockerfile or the fat JAR changes.
    //
    // NOTE: this field initializes before `log` (static initializers run in source
    // order, and DeclarationOrder requires the package-private field ahead of the
    // private one), so buildImage() must NOT reference `log` — it uses a local
    // logger instead.
    static final ImageFromDockerfile MARKET_IMAGE = buildImage();

    private static final Logger LOG = LoggerFactory.getLogger(ContainerTestBase.class);

    // JaCoCo agent injection — populated from Maven failsafe system properties.
    // Null when container tests run outside the Maven build (e.g. from the IDE).
    private static final String JACOCO_AGENT_JAR =
            System.getProperty("jacoco.agent.jar");
    private static final String JACOCO_OUTPUT_DIR =
            System.getProperty("jacoco.output.dir");

    /// Starts the Phase 1 two-container topology and blocks until both containers
    /// are ready. Call from a {@code @BeforeAll} method in each concrete subclass.
    ///
    /// Startup order:
    /// 1. Create Docker network.
    /// 2. Start matching-primary; await {@code recovery} health component UP.
    /// 3. Construct relay Aeron URI from primary network alias.
    /// 4. Start relay; await {@code relayReadiness} health component UP.
    /// 5. Initialise FIX clients.
    @SuppressWarnings("unchecked")
    protected static void startPhase1Containers() throws Exception {
        network = Network.newNetwork();

        primaryContainer = new GenericContainer<>(MARKET_IMAGE)
                .withNetwork(network)
                .withNetworkAliases("matching-primary")
                // ROLE_DRIVEN: MarketApplication must NOT inject a topology profile
                // from MARKET_TOPOLOGY (default SINGLE_PROCESS -> topology-a), which
                // would collide with the topology-c-primary profile set here.
                .withEnv("MARKET_TOPOLOGY", "ROLE_DRIVEN")
                .withEnv("SPRING_PROFILES_ACTIVE", "topology-c-primary")
                .withEnv("MARKET_LEASE_TYPE", "IN_MEMORY")
                .withExposedPorts(OE_PORT, MANAGEMENT_PORT)
                .waitingFor(Wait.forHttp("/actuator/health/liveness")
                        .forPort(MANAGEMENT_PORT)
                        .withStartupTimeout(STARTUP_TIMEOUT));
        applyJacocoAgent(primaryContainer, "jacoco-primary.exec");
        primaryContainer.start();
        LOG.info("matching-primary started; container={}", primaryContainer.getContainerId());

        awaitHealthUp(primaryContainer, MANAGEMENT_PORT, "recovery", STARTUP_TIMEOUT);

        String primaryAeronMdUri = aeronUdpUri("matching-primary", AERON_MD_PORT);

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
        LOG.info("relay started; container={}", relayContainer.getContainerId());

        awaitHealthUp(relayContainer, MANAGEMENT_PORT, "relayReadiness", STARTUP_TIMEOUT);

        initFixClients();
    }

    static void initFixClients() {
        int oePort = primaryContainer.getMappedPort(OE_PORT);
        String host = primaryContainer.getHost();
        orderEntryClient = new FixTestClient(host, oePort, "TEST-OE", "MARKET");
        orderEntryClient.start();

        int mdPort = relayContainer.getMappedPort(MD_PORT);
        String mdHost = relayContainer.getHost();
        marketDataClient = new MarketDataTestClient(mdHost, mdPort, "TEST-MD", "MARKET-MD");
        marketDataClient.start();
    }

    /// Constructs an Aeron UDP endpoint URI for container-to-container communication.
    /// Uses the Docker network alias as the hostname — stable within a given network
    /// across container restarts.
    ///
    /// @param alias        Docker network alias for the target container
    /// @param internalPort the port the Aeron MediaDriver listens on inside the container
    /// @return an Aeron channel URI string
    protected static String aeronUdpUri(final String alias, final int internalPort) {
        return "aeron:udp?endpoint=" + alias + ":" + internalPort;
    }

    /// Polls {@code /actuator/health} on the given container's management port
    /// until the named component reports {@code "UP"} or the timeout elapses.
    /// On timeout, captures container logs and throws {@link AssertionError}.
    ///
    /// @param container      the container to poll
    /// @param managementPort the management port (usually 8080, mapped to a host port)
    /// @param componentName  the Actuator health component name (e.g. "relayReadiness")
    /// @param timeout        maximum wait duration
    protected static void awaitHealthUp(final GenericContainer<?> container, final int managementPort,
                                        final String componentName, final Duration timeout) {
        String host = container.getHost();
        int port = container.getMappedPort(managementPort);
        ContainerReadinessPoller.awaitComponentUp(host, port, componentName, timeout,
                container::getLogs);
    }

    /// Returns the mapped host port for the order-entry FIX acceptor on the primary.
    protected static int orderEntryPort() {
        return primaryContainer.getMappedPort(OE_PORT);
    }

    /// Returns the mapped host port for the market-data FIX acceptor on the relay.
    protected static int marketDataPort() {
        return relayContainer.getMappedPort(MD_PORT);
    }

    /// Phase 1 teardown: stops FIX clients, relay, primary, and the Docker network.
    /// Idempotent — checks {@code isRunning()} before stopping; safe to call after
    /// Phase 2 teardown has already stopped these containers.
    @AfterAll
    static void tearDownPhase1() throws Exception {
        stopClientQuietly(orderEntryClient);
        orderEntryClient = null;
        stopClientQuietly(marketDataClient);
        marketDataClient = null;

        stopContainerQuietly(relayContainer, "relay");
        relayContainer = null;
        stopContainerQuietly(primaryContainer, "matching-primary");
        primaryContainer = null;

        if (network != null) {
            network.close();
            network = null;
        }
    }

    // --------------------------------------------------------------------------
    // Package-private helpers used by HaContainerTestBase
    // --------------------------------------------------------------------------

    static void stopClientQuietly(final Object client) {
        if (client instanceof FixTestClient c) {
            try { c.stop(); } catch (final Exception e) { LOG.warn("Error stopping FixTestClient", e); }
        } else if (client instanceof MarketDataTestClient c) {
            try { c.stop(); } catch (final Exception e) { LOG.warn("Error stopping MarketDataTestClient", e); }
        }
    }

    static void stopContainerQuietly(final GenericContainer<?> container, final String name) {
        if (container != null) {
            try {
                if (container.isRunning()) {
                    container.stop();
                    LOG.info("Stopped container: {}", name);
                }
            } catch (final Exception e) {
                LOG.warn("Error stopping container {}: {}", name, e.getMessage());
            }
        }
    }

    /// Mounts the JaCoCo runtime agent into {@code container} and configures
    /// {@code JAVA_TOOL_OPTIONS} so the JVM picks up the agent on startup.
    /// The exec file is written to {@code /coverage/<execFileName>} inside the
    /// container, which is bind-mounted to {@link #JACOCO_OUTPUT_DIR} on the host.
    ///
    /// No-op when {@link #JACOCO_AGENT_JAR} or {@link #JACOCO_OUTPUT_DIR} is null
    /// (i.e. when container tests run outside the Maven build).
    ///
    /// @param container   container to instrument
    /// @param execFileName name of the output exec file (e.g. {@code jacoco-primary.exec})
    static void applyJacocoAgent(final GenericContainer<?> container, final String execFileName) {
        if (JACOCO_AGENT_JAR == null || JACOCO_OUTPUT_DIR == null) {
            return;
        }
        Path outputDir = Paths.get(JACOCO_OUTPUT_DIR);
        try {
            Files.createDirectories(outputDir);
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to create JaCoCo output dir", e);
        }
        container
                .withCopyFileToContainer(
                        MountableFile.forHostPath(JACOCO_AGENT_JAR),
                        "/jacoco/jacoco-agent.jar")
                .withFileSystemBind(
                        outputDir.toAbsolutePath().toString(),
                        "/coverage/",
                        BindMode.READ_WRITE)
                .withEnv("JAVA_TOOL_OPTIONS",
                        "-javaagent:/jacoco/jacoco-agent.jar"
                        + "=output=file"
                        + ",destfile=/coverage/" + execFileName
                        + ",append=true");
    }

    private static ImageFromDockerfile buildImage() {
        Path fatJar = findFatJar();
        // Local logger: this runs during MARKET_IMAGE's static init, before the
        // `log` field is initialized (see the note on MARKET_IMAGE).
        LoggerFactory.getLogger(ContainerTestBase.class)
                .info("Building container image from fat JAR: {}", fatJar);
        return new ImageFromDockerfile("market-app:test-snapshot", /*deleteOnExit=*/false)
                .withDockerfileFromBuilder(builder -> builder
                        .from("eclipse-temurin:25-jre")
                        .copy("market-app.jar", "/app/market-app.jar")
                        // The app needs the same JVM flags the Maven argLines supply
                        // (Agrona/Aeron reach jdk.internal.misc.Unsafe etc.); without
                        // them the containerized app dies on IllegalAccessError before
                        // any topology can boot. Keep in sync with the module argLines.
                        .entryPoint("java",
                                "--enable-preview",
                                "--sun-misc-unsafe-memory-access=allow",
                                "-XX:+EnableDynamicAgentLoading",
                                "-Xshare:off",
                                "--add-exports=java.base/jdk.internal.ref=ALL-UNNAMED",
                                "--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED",
                                "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
                                "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
                                "--add-opens=java.base/java.lang=ALL-UNNAMED",
                                "-jar", "/app/market-app.jar")
                        .build())
                .withFileFromPath("market-app.jar", fatJar);
    }

    /// Locates the market-app fat JAR by searching the module's target directory.
    /// Fails fast if no JAR is found (mvn package must run before container tests).
    private static Path findFatJar() {
        // Try relative path from market-container-tests module; fall back to repo root
        Path candidate = Paths.get(System.getProperty("user.dir"), "..", "market-app", "target");
        final Path targetDir = Files.isDirectory(candidate)
                ? candidate
                : Paths.get(System.getProperty("user.dir"), "market-app", "target");
        try (Stream<Path> stream = Files.list(targetDir)) {
            // The spring-boot-maven-plugin repackages with <classifier>boot</classifier>,
            // so the runnable fat JAR is market-app-<ver>-boot.jar; the plain
            // market-app-<ver>.jar is the thin (non-executable) main artifact.
            // Match the boot classifier explicitly so we never pick the thin JAR
            // when both are present.
            return stream
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return name.startsWith("market-app-") && name.endsWith("-boot.jar")
                                && !name.contains("sources") && !name.contains("javadoc");
                    })
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException(
                            "market-app boot JAR (market-app-*-boot.jar) not found in " + targetDir
                            + " — run 'mvn package -pl market-app -am' first"));
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to list " + targetDir, e);
        }
    }
}
