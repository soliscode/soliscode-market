/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.deploy;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.orchestrator.manifest.ArtifactSpec;
import com.soliscode.market.orchestrator.manifest.DeploymentManifest;
import com.soliscode.market.orchestrator.manifest.HostSpec;
import com.soliscode.market.orchestrator.manifest.ObservabilitySpec;
import com.soliscode.market.orchestrator.manifest.RoleSpec;
import com.soliscode.market.orchestrator.manifest.SecretsSpec;
import com.soliscode.market.orchestrator.manifest.TopologyKind;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [DeployDriver] using an in-memory deploy state store
/// and a fake agent client.
///
/// Scenarios:
///
///   - Start → advance through all 6 transitions → COMPLETED
///   - Precondition failure → BLOCKED with the reason surfaced
///   - Agent failure during start → step ends in STARTUP_FAILED
///   - Abort → all non-terminal steps move to ABORTED
class DeployDriverTest {

    private InMemoryDeployStateStore stateStore;
    private FakeAgentClient agent;
    private DeployStateMachine machine;
    private DeployDriver driver;
    private DeployPreconditionGate openGate; // always-passing gate

    @BeforeEach
    void setUp() {
        stateStore = new InMemoryDeployStateStore();
        agent = new FakeAgentClient();
        machine = new DeployStateMachine();
        openGate = new DeployPreconditionGate(List.of());

        DeployDriver.HostResolver resolver = processId -> {
            String[] parts = processId.split(":", 2);
            return new DeployDriver.ProcessRef(parts[0], parts[1],
                List.of("/bin/echo", "test"));
        };
        DeployDriver.ContextProvider ctx = step -> new DeployPreconditionGate.DeployContext(
            step.deployId(), step.processId(), step.state(),
            /*ageNanos*/ Long.MAX_VALUE, /*quorum*/ 3,
            /*agentHealthy*/ true, /*inFlightMigration*/ false);

        driver = new DeployDriver(stateStore, agent, machine, openGate, ctx, resolver);
    }

    @Test
    @DisplayName("happy path advances to completed")
    void happyPathAdvancesToCompleted() {
        DeploymentManifest m = singleProcessManifest();
        DeployHandle handle = driver.startDeploy(m, "alice");

        DeployStatus initial = handle.status();
        assertThat(initial.overall()).isEqualTo(DeployStatus.Overall.PLANNED);
        assertThat(initial.steps()).hasSize(1);

        // Advance through every transition until terminal
        for (int i = 0; i < 10; i++) {
            DeployStatus s = driver.advance(handle.deployId());
            if (s.overall() == DeployStatus.Overall.COMPLETED) {
                break;
            }
        }

        DeployStatus finalStatus = handle.status();
        assertThat(finalStatus.overall()).isEqualTo(DeployStatus.Overall.COMPLETED);
        assertThat(finalStatus.steps().get(0).state()).isEqualTo(DeployState.ADVANCED);
        assertThat(agent.stopCalls).isEqualTo(1);
        assertThat(agent.startCalls).isEqualTo(1);
    }

    @Test
    @DisplayName("precondition failure blocks deploy")
    void preconditionFailureBlocksDeploy() {
        DeploymentManifest m = singleProcessManifest();
        DeployPreconditionGate failGate = new DeployPreconditionGate(
            List.of(ctx -> Optional.of("simulated blocker")));

        DeployDriver.HostResolver resolver = processId -> {
            String[] parts = processId.split(":", 2);
            return new DeployDriver.ProcessRef(parts[0], parts[1],
                List.of("/bin/echo", "test"));
        };
        DeployDriver.ContextProvider ctx = step -> new DeployPreconditionGate.DeployContext(
            step.deployId(), step.processId(), step.state(),
            Long.MAX_VALUE, 3, true, false);

        DeployDriver blocked = new DeployDriver(stateStore, agent, machine,
            failGate, ctx, resolver);

        DeployHandle handle = blocked.startDeploy(m, "alice");
        DeployStatus status = blocked.advance(handle.deployId());

        assertThat(status.overall()).isEqualTo(DeployStatus.Overall.BLOCKED);
        assertThat(status.blockedReason()).isEqualTo("simulated blocker");
        assertThat(agent.startCalls + agent.stopCalls).as("no agent calls while blocked")
            .isEqualTo(0);
    }

    @Test
    @DisplayName("agent failure rolls back step")
    void agentFailureRollsBackStep() {
        // Rule ROLL-5: STARTUP_FAILED → ROLLED_BACK in one transition;
        // deploy stops advancing past the failed step.
        DeploymentManifest m = singleProcessManifest();
        DeployHandle handle = driver.startDeploy(m, "alice");

        // Drive through STOP/UPGRADE/START — fail on START
        driver.advance(handle.deployId()); // PLANNED → STOPPED
        driver.advance(handle.deployId()); // STOPPED → UPGRADED
        agent.failNextStartProcess = true;
        driver.advance(handle.deployId()); // UPGRADED → STARTED but start fails

        DeployStatus s = handle.status();
        assertThat(s.steps().get(0).state()).isEqualTo(DeployState.ROLLED_BACK);
        assertThat(s.steps().get(0).errorMessage())
            .contains("simulated startProcess failure");
        assertThat(s.overall()).isEqualTo(DeployStatus.Overall.FAILED);
    }

    @Test
    @DisplayName("resume picks up non terminal deploys")
    void resumePicksUpNonTerminalDeploys() {
        DeploymentManifest m = singleProcessManifest();
        DeployHandle handle = driver.startDeploy(m, "alice");
        driver.advance(handle.deployId()); // PLANNED → STOPPED — non-terminal

        // Simulate coordinator crash + restart: a new driver pointed at
        // the same store, asked to resume, continues advancing.
        DeployDriver.HostResolver resolver = processId -> {
            String[] parts = processId.split(":", 2);
            return new DeployDriver.ProcessRef(parts[0], parts[1],
                List.of("/bin/echo", "test"));
        };
        DeployDriver.ContextProvider ctx = step -> new DeployPreconditionGate.DeployContext(
            step.deployId(), step.processId(), step.state(),
            Long.MAX_VALUE, 3, true, false);
        DeployDriver resumed = new DeployDriver(stateStore, agent, machine,
            openGate, ctx, resolver);

        List<DeployStatus> resumedDeploys = resumed.resumeInFlightDeploys(
            List.of(handle.deployId()));
        assertThat(resumedDeploys).hasSize(1);

        // Subsequent advances complete the deploy
        for (int i = 0; i < 10; i++) {
            resumed.advance(handle.deployId());
        }
        assertThat(handle.status().overall())
            .isEqualTo(DeployStatus.Overall.COMPLETED);
    }

    @Test
    @DisplayName("resume skips already complete deploys")
    void resumeSkipsAlreadyCompleteDeploys() {
        DeploymentManifest m = singleProcessManifest();
        DeployHandle handle = driver.startDeploy(m, "alice");
        for (int i = 0; i < 10; i++) {
            DeployStatus s = driver.advance(handle.deployId());
            if (s.overall() == DeployStatus.Overall.COMPLETED) {
                break;
            }
        }
        // Already complete — resume is a no-op
        List<DeployStatus> resumed = driver.resumeInFlightDeploys(
            List.of(handle.deployId()));
        assertThat(resumed).isEmpty();
    }

    @Test
    @DisplayName("abort moves non terminal steps to aborted")
    void abortMovesNonTerminalStepsToAborted() {
        DeploymentManifest m = singleProcessManifest();
        DeployHandle handle = driver.startDeploy(m, "alice");
        driver.advance(handle.deployId()); // PLANNED → STOPPED

        handle.abort();

        DeployStatus s = handle.status();
        assertThat(s.overall()).isEqualTo(DeployStatus.Overall.ABORTED);
        assertThat(s.steps().get(0).state()).isEqualTo(DeployState.ABORTED);
        assertThat(s.steps().get(0).errorMessage()).isEqualTo("operator abort");
    }

    /// T-0092: a process still starting holds its step (the next advance looks again); it used to
    /// fail the step and roll the deploy back.
    @Test
    @DisplayName("a process still starting holds the step until it runs")
    void aProcessStillStartingHoldsTheStepUntilItRuns() {
        agent.probesBeforeRunning = 2;
        DeployHandle handle = driver.startDeploy(singleProcessManifest(), "alice");

        DeployStatus last = null;
        for (int i = 0; i < 20; i++) {
            last = driver.advance(handle.deployId());
            if (last.overall() == DeployStatus.Overall.COMPLETED) {
                break;
            }
        }

        assertThat(last).isNotNull();
        assertThat(last.overall()).isEqualTo(DeployStatus.Overall.COMPLETED);
        assertThat(last.steps().get(0).state()).isEqualTo(DeployState.ADVANCED);
    }

    @Test
    @DisplayName("a process the agent gave up on fails its step")
    void aProcessTheAgentGaveUpOnFailsItsStep() {
        agent.breakerOpens = true;
        DeployHandle handle = driver.startDeploy(singleProcessManifest(), "alice");

        DeployStatus last = null;
        for (int i = 0; i < 20; i++) {
            last = driver.advance(handle.deployId());
        }

        assertThat(last).isNotNull();
        assertThat(last.steps().get(0).state()).isEqualTo(DeployState.ROLLED_BACK);
        assertThat(last.steps().get(0).errorMessage()).contains("keeps exiting");
    }

    /// T-0092: the coordinator runs the deploy; it is not one of its processes.
    @Test
    @DisplayName("the coordinator roles are not deployed")
    void theCoordinatorRolesAreNotDeployed() {
        DeploymentManifest m = new DeploymentManifest(
            1, TopologyKind.A, "test-region",
            new ArtifactSpec("/tmp/test.jar", "/tmp/overlay.yml"),
            List.of(new HostSpec("host-1", "127.0.0.1", List.of(RoleSpec.MATCHING_PRIMARY,
                RoleSpec.ORCHESTRATOR_COORDINATOR_ACTIVE, RoleSpec.ORCHESTRATOR_COORDINATOR_STANDBY,
                RoleSpec.ORCHESTRATOR_AGENT, RoleSpec.ETCD))),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/secrets"),
            new ObservabilitySpec(15, "http://localhost:3100"));

        DeployHandle handle = driver.startDeploy(m, "alice");

        assertThat(driver.status(handle.deployId()).steps()).extracting(DeployStepRecord::processId)
            .containsExactly("host-1:matching-primary");
    }

    /// T-0092: a rolling deploy of some roles only.
    @Test
    @DisplayName("a deploy of some roles plans those only")
    void aDeployOfSomeRolesPlansThoseOnly() {
        DeploymentManifest m = new DeploymentManifest(
            1, TopologyKind.A, "test-region",
            new ArtifactSpec("/tmp/test.jar", "/tmp/overlay.yml"),
            List.of(new HostSpec("host-1", "127.0.0.1", List.of(RoleSpec.MATCHING_PRIMARY, RoleSpec.SESSION_ACTIVE)),
                new HostSpec("host-2", "127.0.0.1", List.of(RoleSpec.MATCHING_STANDBY))),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/secrets"),
            new ObservabilitySpec(15, "http://localhost:3100"));

        DeployHandle handle = driver.startDeploy(m, "alice",
            java.util.Set.of(RoleSpec.MATCHING_PRIMARY, RoleSpec.MATCHING_STANDBY));

        assertThat(driver.status(handle.deployId()).steps()).extracting(DeployStepRecord::processId)
            .containsExactly("host-1:matching-primary", "host-2:matching-standby");
    }

    /// A process the agent has no record of yet holds its step at AWAIT_HEALTH_UP, naming what it
    /// waits for; the deploy moves on once the agent reports it running.
    @Test
    @DisplayName("a process the agent does not know yet holds the step until it runs")
    void aProcessTheAgentDoesNotKnowHoldsTheStep() {
        agent.unknownProbes = 2;
        DeployHandle handle = driver.startDeploy(singleProcessManifest(), "alice");

        java.util.List<String> reasons = new java.util.ArrayList<>();
        DeployStatus status = handle.status();
        for (int i = 0; i < 20 && status.overall() != DeployStatus.Overall.COMPLETED; i++) {
            status = driver.advance(handle.deployId());
            if (status.blockedReason() != null) {
                reasons.add(status.blockedReason());
            }
        }

        assertThat(status.overall()).isEqualTo(DeployStatus.Overall.COMPLETED);
        assertThat(reasons).as("held while unknown").contains("awaiting matching-primary on host host-1");
    }

    /// T-0092: a running process that is not ready yet (a cluster member still catching up) holds
    /// its step at AWAIT_ROLE_READY; the deploy moves on once it is ready.
    @Test
    @DisplayName("a process not ready yet holds the step until it is ready")
    void aProcessNotReadyYetHoldsTheStepUntilItIsReady() {
        agent.probesBeforeReady = 3;
        DeployHandle handle = driver.startDeploy(singleProcessManifest(), "alice");

        java.util.List<String> reasons = new java.util.ArrayList<>();
        DeployStatus status = handle.status();
        for (int i = 0; i < 20 && status.overall() != DeployStatus.Overall.COMPLETED; i++) {
            status = driver.advance(handle.deployId());
            if (status.blockedReason() != null) {
                reasons.add(status.blockedReason());
            }
        }

        assertThat(status.overall()).isEqualTo(DeployStatus.Overall.COMPLETED);
        assertThat(reasons).as("held while not ready").anyMatch(r -> r.contains("awaiting readiness"));
    }

    /// ADR 041: the matching cluster's members deploy first; a session-side process connects to the
    /// cluster at start and needs its leader.
    @Test
    @DisplayName("the cluster members deploy before every other process")
    void theClusterMembersDeployBeforeEveryOtherProcess() {
        DeploymentManifest m = new DeploymentManifest(
            1, TopologyKind.A, "test-region",
            new ArtifactSpec("/tmp/test.jar", "/tmp/overlay.yml"),
            List.of(new HostSpec("host-1", "127.0.0.1", List.of(RoleSpec.ADMIN_ACTIVE, RoleSpec.SESSION_ACTIVE,
                    RoleSpec.MATCHING_MEMBER)),
                new HostSpec("host-2", "127.0.0.1", List.of(RoleSpec.MATCHING_MEMBER))),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/secrets"),
            new ObservabilitySpec(15, "http://localhost:3100"));

        DeployHandle handle = driver.startDeploy(m, "alice");

        assertThat(driver.status(handle.deployId()).steps()).extracting(DeployStepRecord::processId)
            .containsExactly("host-1:matching-member", "host-2:matching-member", "host-1:admin-active",
                "host-1:session-active");
        DeployStatus first = driver.advance(handle.deployId());
        assertThat(first.currentProcessId()).isEqualTo("host-1:matching-member");
    }

    /// T-0513 (ADR 056, section 4): the aggregation replicas deploy after the members and before
    /// every other process; a gateway reads its state back from a replica before it binds.
    @Test
    @DisplayName("the aggregation replicas deploy after the members and before every other process")
    void theAggregationReplicasDeployAfterTheMembersAndBeforeTheRest() {
        DeploymentManifest m = new DeploymentManifest(
            1, TopologyKind.A, "test-region",
            new ArtifactSpec("/tmp/test.jar", "/tmp/overlay.yml"),
            List.of(new HostSpec("host-1", "127.0.0.1", List.of(RoleSpec.ADMIN_ACTIVE, RoleSpec.SESSION_ACTIVE,
                    RoleSpec.MATCHING_MEMBER)),
                new HostSpec("host-2", "127.0.0.1", List.of(RoleSpec.SESSION_COLD_SPARE, RoleSpec.AGGREGATION_REPLICA,
                    RoleSpec.MATCHING_MEMBER)),
                new HostSpec("host-3", "127.0.0.1", List.of(RoleSpec.AGGREGATION_REPLICA, RoleSpec.MATCHING_MEMBER))),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/secrets"),
            new ObservabilitySpec(15, "http://localhost:3100"));

        DeployHandle handle = driver.startDeploy(m, "alice");

        assertThat(driver.status(handle.deployId()).steps()).extracting(DeployStepRecord::processId)
            .containsExactly("host-1:matching-member", "host-2:matching-member", "host-3:matching-member",
                "host-2:aggregation-replica", "host-3:aggregation-replica", "host-1:admin-active",
                "host-1:session-active", "host-2:session-cold-spare");
    }

    /// ADR 041: while the cluster forms, a member that cannot join yet (no other member is ready)
    /// does not hold the deploy; once another member is ready, a member's step waits for its own.
    @Test
    @DisplayName("a members step waits for its readiness only once another member is ready")
    void aMembersStepWaitsForItsReadinessOnlyOnceAnotherMemberIsReady() {
        DeploymentManifest m = new DeploymentManifest(
            1, TopologyKind.A, "test-region",
            new ArtifactSpec("/tmp/test.jar", "/tmp/overlay.yml"),
            List.of(new HostSpec("host-1", "127.0.0.1", List.of(RoleSpec.MATCHING_MEMBER)),
                new HostSpec("host-2", "127.0.0.1", List.of(RoleSpec.MATCHING_MEMBER))),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/secrets"),
            new ObservabilitySpec(15, "http://localhost:3100"));
        agent.probesBeforeReady = Integer.MAX_VALUE; // no member ever reports ready
        DeployHandle handle = driver.startDeploy(m, "alice");

        DeployStatus status = handle.status();
        for (int i = 0; i < 30 && status.overall() != DeployStatus.Overall.COMPLETED; i++) {
            status = driver.advance(handle.deployId());
        }

        assertThat(status.overall()).as("a forming cluster: no member waits").isEqualTo(DeployStatus.Overall.COMPLETED);
    }

    private static DeploymentManifest singleProcessManifest() {
        // Topology B has a fixed canonical role set; for unit testing we
        // only care that DeployDriver iterates over supervised roles, so
        // we use a minimal single-role host that bypasses topology
        // validation (the driver doesn't run the ManifestValidator —
        // that's a separate concern wired in the coordinator API path).
        // We use Topology A explicitly because the validator does NOT
        // enforce role requirements on A.
        return new DeploymentManifest(
            1, TopologyKind.A, "test-region",
            new ArtifactSpec("/tmp/test.jar", "/tmp/overlay.yml"),
            List.of(new HostSpec("host-1", "127.0.0.1",
                List.of(RoleSpec.MATCHING_PRIMARY))),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/secrets"),
            new ObservabilitySpec(15, "http://localhost:3100"));
    }
}
