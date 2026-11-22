/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.agent;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import com.soliscode.market.orchestrator.etcd.EtcdHostStateStore;

import io.etcd.jetcd.Client;

/// Per-host orchestrator agent — Spring Boot main.
///
/// One instance runs on every host in topologies B/C/D/E (Topology A
/// doesn't run the orchestrator). Supervises locally-resident JVMs via
/// [ProcessSupervisor], polls their health via [HealthProbe], publishes
/// state to etcd via [AgentReporter], and exposes lifecycle commands via
/// [AgentRestApi].
///
/// The agent itself is supervised by an OS-level parent (systemd /
/// dumb-init / equivalent) per Rule AGT-7. The Java side relies on the
/// parent to respawn on crash; on respawn, the agent reads etcd state to
/// recover and re-attaches to existing PIDs rather than restarting them.
@SpringBootApplication
@EnableConfigurationProperties(AgentProperties.class)
public class OrchestratorAgentApplication {

    /// Creates the agent application bean definitions holder.
    public OrchestratorAgentApplication() {
    }

    /// Boots the per-host orchestrator agent.
    ///
    /// @param args the command-line arguments
    public static void main(final String[] args) {
        SpringApplication.run(OrchestratorAgentApplication.class, args);
    }

    /// Builds the shared jetcd client from the configured endpoints.
    ///
    /// @param endpoints comma-separated etcd client endpoints
    /// @return the jetcd client bean
    @Bean
    public Client etcdClient(final @Value("${market.orchestrator.etcd.endpoints}") String endpoints) {
        return Client.builder()
            .endpoints(endpoints.split(","))
            .build();
    }

    /// Builds the etcd-backed host-state store the agent publishes to.
    ///
    /// @param etcd the jetcd client
    /// @param props the agent configuration
    /// @return the host-state store bean
    @Bean
    public EtcdHostStateStore hostStateStore(final Client etcd, final AgentProperties props) {
        return new EtcdHostStateStore(etcd, props.etcdHostsKeyPrefix(), props.etcdHostsTtlSeconds());
    }

    /// Builds the process supervisor with a configured circuit-breaker factory.
    ///
    /// @param props the agent configuration
    /// @return the process supervisor bean
    @Bean
    public ProcessSupervisor processSupervisor(final AgentProperties props) {
        ProcessSupervisor.CircuitBreakerFactory factory = () ->
            new CircuitBreaker(props.circuitBreakerConsecutiveFailures(),
                props.circuitBreakerWindow());
        return new ProcessSupervisor(props.gracefulShutdownTimeout(), factory,
            (role, event) -> {
                // v1: log; v2 wires to AuditWriter once that lands in
                // Phase 6 of the F-036 implementation plan.
            });
    }

    /// Map of role → actuator port. v1 reads this from the agent's local
    /// configuration; production replaces this with a dynamic mapping
    /// populated by the supervised process at start time (via a small
    /// `port-bind` write to a per-process file the agent watches).
    ///
    /// @param mapping comma-separated `role:port` entries, possibly empty
    /// @return a function resolving a role to its actuator port
    @Bean
    public Function<String, Integer> actuatorPortFor(
            final @Value("${market.orchestrator.agent.actuator-ports:}") String mapping) {
        Map<String, Integer> ports = new HashMap<>();
        if (mapping != null && !mapping.isBlank()) {
            for (final String entry : mapping.split(",", -1)) {
                String[] parts = entry.split(":", -1);
                if (parts.length == 2) {
                    ports.put(parts[0].trim(), Integer.parseInt(parts[1].trim()));
                }
            }
        }
        return role -> {
            Integer p = ports.get(role);
            if (p == null) {
                throw new IllegalArgumentException(
                    "No actuator port configured for role " + role
                    + " (set market.orchestrator.agent.actuator-ports)");
            }
            return p;
        };
    }

    /// Builds and starts the health probe.
    ///
    /// @param props the agent configuration
    /// @param ports resolves a role to its actuator port
    /// @return the started health-probe bean
    @Bean
    public HealthProbe healthProbe(final AgentProperties props, final Function<String, Integer> ports) {
        HealthProbe probe = new HealthProbe(
            props.healthPollInterval(),
            props.healthFailureThreshold(),
            ports);
        probe.start();
        return probe;
    }

    /// Builds and starts the agent reporter.
    ///
    /// @param props the agent configuration
    /// @param supervisor the process supervisor whose state is reported
    /// @param probe the health probe supplying per-role health
    /// @param store the etcd store reports are published to
    /// @return the started agent-reporter bean
    @Bean
    public AgentReporter agentReporter(final AgentProperties props,
                                          final ProcessSupervisor supervisor,
                                          final HealthProbe probe,
                                          final EtcdHostStateStore store) {
        AgentReporter reporter = new AgentReporter(
            props.hostId(), props.agentVersion(),
            supervisor, probe, store, props.reportInterval());
        reporter.start();
        return reporter;
    }

    /// Builds the agent's REST API surface.
    ///
    /// @param supervisor the process supervisor backing the API
    /// @param reporter the reporter supplying host state snapshots
    /// @return the agent REST API bean
    @Bean
    public AgentRestApi agentRestApi(final ProcessSupervisor supervisor, final AgentReporter reporter) {
        return new AgentRestApi(supervisor, reporter);
    }
}
