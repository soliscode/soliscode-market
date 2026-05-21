package com.soliscode.market.orchestrator.deploy;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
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
    void happyPath_advances_to_completed() {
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
    void preconditionFailure_blocks_deploy() {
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
    void agentFailure_rolls_back_step() {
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
    void resume_picks_up_non_terminal_deploys() {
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
    void resume_skips_already_complete_deploys() {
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
    void abort_moves_non_terminal_steps_to_aborted() {
        DeploymentManifest m = singleProcessManifest();
        DeployHandle handle = driver.startDeploy(m, "alice");
        driver.advance(handle.deployId()); // PLANNED → STOPPED

        handle.abort();

        DeployStatus s = handle.status();
        assertThat(s.overall()).isEqualTo(DeployStatus.Overall.ABORTED);
        assertThat(s.steps().get(0).state()).isEqualTo(DeployState.ABORTED);
        assertThat(s.steps().get(0).errorMessage()).isEqualTo("operator abort");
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
