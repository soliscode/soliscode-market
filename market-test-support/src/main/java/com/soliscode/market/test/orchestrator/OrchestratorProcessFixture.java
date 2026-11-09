package com.soliscode.market.test.orchestrator;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.test.etcd.EtcdTestHarness;
import com.soliscode.market.test.time.VenueTestClock;

/// Test fixture that brings up the full orchestrator process tree for a
/// system test: etcd, a coordinator JVM, and one or more agent JVMs.
///
/// Lifecycle (`AutoCloseable`):
///
///   1. Start etcd via [EtcdTestHarness].
///   2. Spawn the coordinator JVM via `java -jar <orchestrator-boot.jar>
///      coordinator <args>`, with `--server.port` and etcd-endpoint
///      overrides on the CLI.
///   3. Spawn the agent JVM(s) similarly.
///   4. Poll each process's actuator `/health` endpoint until UP.
///   5. Substitute the manifest template's `${marketAppJar}` and
///      `${configOverlay}` tokens, plus any set with [Builder#token], and
///      write the result to the work dir.
///   6. On close: SIGTERM all spawned JVMs with a grace window, escalate
///      to SIGKILL on timeout, then close the etcd handle.
///
/// **Scope**: this fixture spawns the orchestrator pieces. It does NOT
/// spawn the supervised market-app processes — those are spawned by the
/// agent JVM via its `ProcessSupervisor`, in response to a deploy
/// request driven through the coordinator REST surface.
public final class OrchestratorProcessFixture implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(OrchestratorProcessFixture.class);

    private static final Duration HEALTH_TIMEOUT = Duration.ofSeconds(45);
    private static final Duration HEALTH_POLL = Duration.ofMillis(250);
    private static final Duration SIGTERM_GRACE = Duration.ofSeconds(8);

    private final EtcdTestHarness.Handle etcd;
    private final ProcessHandleWithLog coordinator;
    private final Map<String, ProcessHandleWithLog> agents;
    private final Path orchestratorJar;
    private final Path manifestPath;
    private final String coordinatorBaseUrl;
    private final Map<String, String> agentBaseUrls;
    private final String bearerToken;

    private OrchestratorProcessFixture(final EtcdTestHarness.Handle etcdArg,
                                         final ProcessHandleWithLog coordinatorArg,
                                         final Map<String, ProcessHandleWithLog> agentsArg,
                                         final Path orchestratorJarArg,
                                         final Path manifestPathArg,
                                         final String coordinatorBaseUrlArg,
                                         final Map<String, String> agentBaseUrlsArg,
                                         final String bearerTokenArg) {
        this.etcd = etcdArg;
        this.coordinator = coordinatorArg;
        this.agents = new LinkedHashMap<>(agentsArg);
        this.orchestratorJar = orchestratorJarArg;
        this.manifestPath = manifestPathArg;
        this.coordinatorBaseUrl = coordinatorBaseUrlArg;
        this.agentBaseUrls = Map.copyOf(agentBaseUrlsArg);
        this.bearerToken = bearerTokenArg;
    }

    /// Returns a new fixture builder.
    ///
    /// @return a fresh {@link Builder}
    public static Builder builder() {
        return new Builder();
    }

    /// The embedded etcd harness handle.
    ///
    /// @return the embedded etcd harness handle
    public EtcdTestHarness.Handle etcd() { return etcd; }

    /// The path to the generated orchestrator manifest.
    ///
    /// @return the path to the generated orchestrator manifest
    public Path manifestPath() { return manifestPath; }

    /// The coordinator process base URL.
    ///
    /// @return the coordinator process base URL
    public String coordinatorBaseUrl() { return coordinatorBaseUrl; }

    /// The agent process base URL (the first host's, where there are several).
    ///
    /// @return the agent process base URL
    public String agentBaseUrl() { return agentBaseUrls.values().iterator().next(); }

    /// T-0092 — one host's agent URL.
    ///
    /// @param hostId the manifest's host id
    /// @return that host's agent URL
    public @Nullable String agentBaseUrl(final String hostId) { return agentBaseUrls.get(hostId); }

    /// T-0092 — kills one host's agent at once (SIGKILL), as the loss of its host would. The
    /// processes it started keep running; a test kills those it means to lose itself.
    ///
    /// @param hostId the manifest's host id
    public void killAgent(final String hostId) {
        ProcessHandleWithLog agent = agents.get(hostId);
        if (agent != null) {
            agent.process.destroyForcibly();
        }
    }

    /// T-0092 — kills the coordinator at once (SIGKILL), as a crash would. The agents and the
    /// processes they started keep running.
    public void killCoordinator() {
        coordinator.process.destroyForcibly();
    }

    /// The bearer token used to authenticate to coordinator/agent.
    ///
    /// @return the bearer token used to authenticate to coordinator/agent
    public String bearerToken() { return bearerToken; }

    /// The path to the orchestrator jar under test.
    ///
    /// @return the path to the orchestrator jar under test
    public Path orchestratorJar() { return orchestratorJar; }

    @Override
    public void close() {
        LOG.info("Tearing down orchestrator fixture");
        agents.values().forEach(OrchestratorProcessFixture::stopProcess);
        stopProcess(coordinator);
        try { etcd.close(); } catch (final Exception e) { LOG.warn("etcd close failed", e); }
    }

    private static void stopProcess(final ProcessHandleWithLog p) {
        if (p == null || !p.process.isAlive()) {
            return;
        }
        p.process.destroy();
        try {
            if (!p.process.waitFor(SIGTERM_GRACE.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)) {
                LOG.warn("Process {} did not exit on SIGTERM; sending SIGKILL", p.label);
                p.process.destroyForcibly();
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            p.process.destroyForcibly();
        }
    }

    /// Fluent builder that configures and launches an {@link OrchestratorProcessFixture}.
    public static final class Builder {
        private @Nullable Path manifestTemplate;
        private @Nullable Path marketAppJar;
        private @Nullable Path orchestratorJar;
        private @Nullable Path workDir;
        private @Nullable Path configOverlay;
        private String bearerToken = "";
        private int coordinatorPort;
        private int agentPort;
        private final Map<String, Integer> agentHosts = new LinkedHashMap<>();
        private final Map<String, Map<String, String>> hostSystemProperties = new LinkedHashMap<>();
        private final Map<String, String> coordinatorProperties = new LinkedHashMap<>();
        private final Map<String, String> tokens = new LinkedHashMap<>();

        /// Package-private — use {@link OrchestratorProcessFixture#builder()}.
        private Builder() { }

        /// Sets the manifest template to render.
        ///
        /// @param p the manifest template to render
        /// @return this builder
        public Builder manifestTemplate(final Path p) { this.manifestTemplate = p; return this; }

        /// Sets the market-app jar to launch venues from.
        ///
        /// @param p the market-app jar to launch venues from
        /// @return this builder
        public Builder marketAppJar(final Path p) { this.marketAppJar = p; return this; }

        /// Sets the orchestrator jar under test.
        ///
        /// @param p the orchestrator jar under test
        /// @return this builder
        public Builder orchestratorJar(final Path p) { this.orchestratorJar = p; return this; }

        /// Sets the working directory for spawned processes.
        ///
        /// @param p the working directory for spawned processes
        /// @return this builder
        public Builder workDir(final Path p) { this.workDir = p; return this; }

        /// Sets the config overlay applied to launched venues.
        ///
        /// @param p the config overlay applied to launched venues
        /// @return this builder
        public Builder configOverlay(final Path p) { this.configOverlay = p; return this; }

        /// Sets the bearer token for coordinator/agent auth.
        ///
        /// @param t the bearer token for coordinator/agent auth
        /// @return this builder
        public Builder bearerToken(final String t) { this.bearerToken = t; return this; }

        /// Sets the coordinator HTTP port.
        ///
        /// @param p the coordinator HTTP port
        /// @return this builder
        public Builder coordinatorPort(final int p) { this.coordinatorPort = p; return this; }

        /// Sets the agent HTTP port.
        ///
        /// @param p the agent HTTP port
        /// @return this builder
        public Builder agentPort(final int p) { this.agentPort = p; return this; }

        /// T-0092 — an agent for one host of the manifest, on its own port: several simulated hosts
        /// on one machine. Without any, one agent for `host-1` on [#agentPort].
        ///
        /// @param hostId the manifest's host id
        /// @param port the agent's HTTP port
        /// @return this builder
        public Builder agentHost(final String hostId, final int port) { agentHosts.put(hostId, port); return this; }

        /// T-0092 — an agent for one host, whose processes get these system properties (through
        /// `JAVA_TOOL_OPTIONS`, which the agent's children inherit): e.g. a media driver of the
        /// host's own, as a real host would have.
        ///
        /// @param hostId the manifest's host id
        /// @param port the agent's HTTP port
        /// @param systemProperties system properties for the host's processes
        /// @return this builder
        public Builder agentHost(final String hostId, final int port, final Map<String, String> systemProperties) {
            agentHosts.put(hostId, port);
            hostSystemProperties.put(hostId, Map.copyOf(systemProperties));
            return this;
        }

        /// T-0092 — an extra coordinator setting, e.g. `market.orchestrator.coordinator.aeron-base-port`.
        ///
        /// @param key the property
        /// @param value its value
        /// @return this builder
        public Builder coordinatorProperty(final String key, final String value) {
            coordinatorProperties.put(key, value);
            return this;
        }

        /// Sets an extra manifest template token, e.g. `eventFeedJar` for `${eventFeedJar}`.
        ///
        /// @param name the token name, without `${` `}`
        /// @param value its replacement
        /// @return this builder
        public Builder token(final String name, final String value) { tokens.put(name, value); return this; }

        /// Renders the manifest, starts etcd, and launches the coordinator and
        /// agent processes, blocking until both report ready.
        ///
        /// @return the started fixture
        /// @throws IOException if process launch or manifest rendering fails
        /// @throws InterruptedException if interrupted while waiting for readiness
        public OrchestratorProcessFixture start() throws IOException, InterruptedException {
            Path template = require(manifestTemplate, "manifestTemplate");
            Path appJar = require(marketAppJar, "marketAppJar");
            Path launcherJar = require(orchestratorJar, "orchestratorJar");
            Path dir = require(workDir, "workDir");
            Path overlay = require(configOverlay, "configOverlay");
            if (coordinatorPort <= 0) {
                throw new IllegalStateException("coordinatorPort required");
            }
            Map<String, Integer> hosts = new LinkedHashMap<>(agentHosts);
            if (hosts.isEmpty()) {
                if (agentPort <= 0) {
                    throw new IllegalStateException("agentPort required");
                }
                hosts.put("host-1", agentPort);
            }
            Files.createDirectories(dir);

            EtcdTestHarness.Handle etcdHandle = EtcdTestHarness.start();
            LOG.info("etcd up at {}", etcdHandle.clientUrl());

            String coordinatorBaseUrl = "http://127.0.0.1:" + coordinatorPort;
            Map<String, String> agentBaseUrls = new LinkedHashMap<>();
            hosts.forEach((hostId, port) -> agentBaseUrls.put(hostId, "http://127.0.0.1:" + port));

            Map<String, String> coordinatorProps = new LinkedHashMap<>();
            coordinatorProps.put("server.port", String.valueOf(coordinatorPort));
            coordinatorProps.put("market.orchestrator.coordinator.coordinator-id", "test-coordinator");
            coordinatorProps.put("market.orchestrator.coordinator.etcd-endpoints", etcdHandle.clientUrl());
            coordinatorProps.put("market.orchestrator.coordinator.agent-bearer-token", bearerToken);
            coordinatorProps.put("market.orchestrator.coordinator.agent-base-url-pattern",
                agentBaseUrls.values().iterator().next());
            agentBaseUrls.forEach((hostId, url) ->
                coordinatorProps.put("market.orchestrator.coordinator.agent-base-urls." + hostId, url));
            // The coordinator takes 0 as "not set" (30 s); 1 s is the shortest.
            coordinatorProps.put("market.orchestrator.coordinator.warm-stability-seconds", "1");
            coordinatorProps.put("market.orchestrator.coordinator.min-etcd-quorum", "1");
            coordinatorProps.putAll(coordinatorProperties);
            ProcessHandleWithLog coordinator = startJvm(
                "coordinator",
                List.of("coordinator"),
                coordinatorProps,
                dir.resolve("coordinator.log"));
            waitForHealth(coordinatorBaseUrl + "/actuator/health", "coordinator", coordinator);

            Map<String, ProcessHandleWithLog> agents = new LinkedHashMap<>();
            for (final Map.Entry<String, Integer> host : hosts.entrySet()) {
                String label = hosts.size() == 1 ? "agent" : "agent-" + host.getKey();
                ProcessHandleWithLog agent = startJvm(
                    label,
                    List.of("agent"),
                    Map.of(
                        "server.port", String.valueOf(host.getValue()),
                        "market.orchestrator.agent.host-id", host.getKey(),
                        "market.orchestrator.agent.agent-version", "1.0.0-test",
                        "market.orchestrator.etcd.endpoints", etcdHandle.clientUrl()),
                    dir.resolve(label + ".log"),
                    hostSystemProperties.getOrDefault(host.getKey(), Map.of()));
                agents.put(host.getKey(), agent);
                waitForHealth(agentBaseUrls.get(host.getKey()) + "/actuator/health", label, agent);
            }

            Path manifest = substituteManifest(template,
                appJar.toAbsolutePath().toString(),
                overlay.toAbsolutePath().toString(),
                tokens,
                dir.resolve("manifest-substituted.yaml"));

            return new OrchestratorProcessFixture(
                etcdHandle, coordinator, agents, launcherJar,
                manifest, coordinatorBaseUrl, agentBaseUrls, bearerToken);
        }

        private ProcessHandleWithLog startJvm(final String label,
                                                 final List<String> launcherArgs,
                                                 final Map<String, String> springProps,
                                                 final Path logFile) throws IOException {
            return startJvm(label, launcherArgs, springProps, logFile, Map.of());
        }

        private ProcessHandleWithLog startJvm(final String label,
                                                 final List<String> launcherArgs,
                                                 final Map<String, String> springProps,
                                                 final Path logFile,
                                                 final Map<String, String> childSystemProperties) throws IOException {
            List<String> cmd = new ArrayList<>();
            cmd.add(javaExecutable());
            cmd.add("-jar");
            cmd.add(require(orchestratorJar, "orchestratorJar").toAbsolutePath().toString());
            cmd.addAll(launcherArgs);
            springProps.forEach((k, v) -> cmd.add("--" + k + "=" + v));
            LOG.info("Spawning {} JVM: {}", label, String.join(" ", cmd));
            ProcessBuilder pb = new ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
            // T-0218: the venue JVMs the orchestrator starts inherit this and read the test clock.
            String clockOptions = VenueTestClock.javaToolOptions();
            if (!clockOptions.isEmpty()) {
                pb.environment().merge("JAVA_TOOL_OPTIONS", clockOptions, (a, b) -> a + " " + b);
            }
            // T-0092: the host's own settings, for the processes its agent starts (and the agent).
            for (final Map.Entry<String, String> property : childSystemProperties.entrySet()) {
                pb.environment().merge("JAVA_TOOL_OPTIONS", "-D" + property.getKey() + "=" + property.getValue(),
                    (a, b) -> a + " " + b);
            }
            Files.write(logFile, ("=== launch: " + String.join(" ", cmd) + "\n").getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            Process p = pb.start();
            return new ProcessHandleWithLog(label, p, logFile);
        }

        private static String javaExecutable() {
            String javaHome = System.getProperty("java.home");
            Path candidate = Path.of(javaHome, "bin", "java");
            return Files.isExecutable(candidate) ? candidate.toString() : "java";
        }

        private static void waitForHealth(final String url, final String label,
                                              final ProcessHandleWithLog p) throws InterruptedException {
            HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
            long deadline = System.nanoTime() + HEALTH_TIMEOUT.toNanos();
            while (System.nanoTime() < deadline) {
                if (!p.process.isAlive()) {
                    throw new IllegalStateException(
                        label + " JVM exited before health check passed; see " + p.logFile);
                }
                try {
                    HttpResponse<String> resp = http.send(
                        HttpRequest.newBuilder(URI.create(url))
                            .timeout(Duration.ofSeconds(2))
                            .GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                    if (resp.statusCode() == 200 && resp.body().contains("\"status\":\"UP\"")) {
                        LOG.info("{} health UP at {}", label, url);
                        return;
                    }
                } catch (final IOException e) {
                    // not up yet
                }
                LockSupport.parkNanos(HEALTH_POLL.toNanos());
            }
            throw new IllegalStateException(
                label + " did not report UP within " + HEALTH_TIMEOUT
                + "; see " + p.logFile);
        }

        private static Path substituteManifest(final Path template, final String marketAppJar,
                                                  final String configOverlay,
                                                  final Map<String, String> extraTokens,
                                                  final Path out) throws IOException {
            String body = Files.readString(template);
            String substituted = body
                .replace("${marketAppJar}", marketAppJar)
                .replace("${configOverlay}", configOverlay);
            for (final Map.Entry<String, String> token : extraTokens.entrySet()) {
                substituted = substituted.replace("${" + token.getKey() + "}", token.getValue());
            }
            Files.writeString(out, substituted);
            return out;
        }

        private static <T> T require(final @Nullable T value, final String name) {
            if (value == null) {
                throw new IllegalStateException(name + " required");
            }
            return value;
        }
    }

    private record ProcessHandleWithLog(String label, Process process, Path logFile) { }
}
