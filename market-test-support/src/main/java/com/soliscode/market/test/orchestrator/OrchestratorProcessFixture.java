package com.soliscode.market.test.orchestrator;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;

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

    private static final Logger log = LoggerFactory.getLogger(OrchestratorProcessFixture.class);

    private static final Duration HEALTH_TIMEOUT = Duration.ofSeconds(45);
    private static final Duration HEALTH_POLL = Duration.ofMillis(250);
    private static final Duration SIGTERM_GRACE = Duration.ofSeconds(8);

    private final EtcdTestHarness.Handle etcd;
    private final ProcessHandleWithLog coordinator;
    private final ProcessHandleWithLog agent;
    private final Path orchestratorJar;
    private final Path manifestPath;
    private final String coordinatorBaseUrl;
    private final String agentBaseUrl;
    private final String bearerToken;

    private OrchestratorProcessFixture(final EtcdTestHarness.Handle etcdArg,
                                         final ProcessHandleWithLog coordinatorArg,
                                         final ProcessHandleWithLog agentArg,
                                         final Path orchestratorJarArg,
                                         final Path manifestPathArg,
                                         final String coordinatorBaseUrlArg,
                                         final String agentBaseUrlArg,
                                         final String bearerTokenArg) {
        this.etcd = etcdArg;
        this.coordinator = coordinatorArg;
        this.agent = agentArg;
        this.orchestratorJar = orchestratorJarArg;
        this.manifestPath = manifestPathArg;
        this.coordinatorBaseUrl = coordinatorBaseUrlArg;
        this.agentBaseUrl = agentBaseUrlArg;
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

    /// The agent process base URL.
    ///
    /// @return the agent process base URL
    public String agentBaseUrl() { return agentBaseUrl; }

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
        log.info("Tearing down orchestrator fixture");
        stopProcess(agent);
        stopProcess(coordinator);
        try { etcd.close(); } catch (Exception e) { log.warn("etcd close failed", e); }
    }

    private static void stopProcess(final ProcessHandleWithLog p) {
        if (p == null || !p.process.isAlive()) {
            return;
        }
        p.process.destroy();
        try {
            if (!p.process.waitFor(SIGTERM_GRACE.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)) {
                log.warn("Process {} did not exit on SIGTERM; sending SIGKILL", p.label);
                p.process.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.process.destroyForcibly();
        }
    }

    /// Fluent builder that configures and launches an {@link OrchestratorProcessFixture}.
    public static final class Builder {
        private Path manifestTemplate;
        private Path marketAppJar;
        private Path orchestratorJar;
        private Path workDir;
        private Path configOverlay;
        private String bearerToken = "";
        private int coordinatorPort;
        private int agentPort;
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
            require(manifestTemplate, "manifestTemplate");
            require(marketAppJar, "marketAppJar");
            require(orchestratorJar, "orchestratorJar");
            require(workDir, "workDir");
            require(configOverlay, "configOverlay");
            if (coordinatorPort <= 0) {
                throw new IllegalStateException("coordinatorPort required");
            }
            if (agentPort <= 0) {
                throw new IllegalStateException("agentPort required");
            }
            Files.createDirectories(workDir);

            EtcdTestHarness.Handle etcdHandle = EtcdTestHarness.start();
            log.info("etcd up at {}", etcdHandle.clientUrl());

            String coordinatorBaseUrl = "http://127.0.0.1:" + coordinatorPort;
            String agentBaseUrl = "http://127.0.0.1:" + agentPort;

            ProcessHandleWithLog coordinator = startJvm(
                "coordinator",
                List.of("coordinator"),
                Map.of(
                    "server.port", String.valueOf(coordinatorPort),
                    "market.orchestrator.coordinator.coordinator-id", "test-coordinator",
                    "market.orchestrator.coordinator.etcd-endpoints", etcdHandle.clientUrl(),
                    "market.orchestrator.coordinator.agent-bearer-token", bearerToken,
                    "market.orchestrator.coordinator.agent-base-url-pattern", agentBaseUrl,
                    "market.orchestrator.coordinator.warm-stability-seconds", "0",
                    "market.orchestrator.coordinator.min-etcd-quorum", "1"),
                workDir.resolve("coordinator.log"));
            waitForHealth(coordinatorBaseUrl + "/actuator/health", "coordinator", coordinator);

            ProcessHandleWithLog agent = startJvm(
                "agent",
                List.of("agent"),
                Map.of(
                    "server.port", String.valueOf(agentPort),
                    "market.orchestrator.agent.host-id", "host-1",
                    "market.orchestrator.agent.agent-version", "1.0.0-test",
                    "market.orchestrator.etcd.endpoints", etcdHandle.clientUrl()),
                workDir.resolve("agent.log"));
            waitForHealth(agentBaseUrl + "/actuator/health", "agent", agent);

            Path manifest = substituteManifest(manifestTemplate,
                marketAppJar.toAbsolutePath().toString(),
                configOverlay.toAbsolutePath().toString(),
                tokens,
                workDir.resolve("topology-b-substituted.yaml"));

            return new OrchestratorProcessFixture(
                etcdHandle, coordinator, agent, orchestratorJar,
                manifest, coordinatorBaseUrl, agentBaseUrl, bearerToken);
        }

        private ProcessHandleWithLog startJvm(final String label,
                                                 final List<String> launcherArgs,
                                                 final Map<String, String> springProps,
                                                 final Path logFile) throws IOException {
            List<String> cmd = new ArrayList<>();
            cmd.add(javaExecutable());
            cmd.add("-jar");
            cmd.add(orchestratorJar.toAbsolutePath().toString());
            cmd.addAll(launcherArgs);
            springProps.forEach((k, v) -> cmd.add("--" + k + "=" + v));
            log.info("Spawning {} JVM: {}", label, String.join(" ", cmd));
            ProcessBuilder pb = new ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
            // T-0218: the venue JVMs the orchestrator starts inherit this and read the test clock.
            String clockOptions = VenueTestClock.javaToolOptions();
            if (!clockOptions.isEmpty()) {
                pb.environment().merge("JAVA_TOOL_OPTIONS", clockOptions, (a, b) -> a + " " + b);
            }
            Files.write(logFile, ("=== launch: " + String.join(" ", cmd) + "\n").getBytes(),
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
                        log.info("{} health UP at {}", label, url);
                        return;
                    }
                } catch (IOException e) {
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
            for (Map.Entry<String, String> token : extraTokens.entrySet()) {
                substituted = substituted.replace("${" + token.getKey() + "}", token.getValue());
            }
            Files.writeString(out, substituted);
            return out;
        }

        private static void require(final Object value, final String name) {
            if (value == null) {
                throw new IllegalStateException(name + " required");
            }
        }
    }

    private record ProcessHandleWithLog(String label, Process process, Path logFile) { }
}
