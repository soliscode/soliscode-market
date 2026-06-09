package com.soliscode.market.orchestrator.deploy;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.orchestrator.coordinator.AgentClient;
import com.soliscode.market.orchestrator.deploy.DeployStateStore.StepWithRevision;
import com.soliscode.market.orchestrator.manifest.DeploymentManifest;
import com.soliscode.market.orchestrator.manifest.HostSpec;
import com.soliscode.market.orchestrator.manifest.RoleSpec;

/// Rolling-deploy driver per F-036 design.md §3.2 — owns the rolling
/// deploy state machine for the venue.
///
/// Workflow:
///
///   1. `startDeploy(manifest, operator)` writes a [DeployPlan] derived
///      from the manifest's host/role list, persists initial `PLANNED`
///      step records, returns a [DeployHandle].
///   2. The driver's `tick()` (called from a scheduled task in the
///      coordinator, or from the IT thread in tests) calls
///      `advance(deployId)` for each in-flight deploy.
///   3. `advance` looks up the current process, checks preconditions,
///      runs the action for the current state via [DeployStateMachine],
///      and writes the next state record via CAS.
///   4. When all processes reach `ADVANCED`, the deploy is `COMPLETED`.
///   5. If any precondition fails, the deploy enters `BLOCKED` and stays
///      there until the precondition clears or the operator aborts.
///
/// Coordinator restart resumes cleanly because all state lives in etcd.
/// The new (or promoted-standby) coordinator reads the steps via
/// `readAll`, picks up the cursor, and continues.
///
/// Thread safety: each `advance` call is sequential per deployId. Two
/// deploys can run in parallel; the underlying CAS-on-modRevision
/// prevents two coordinators racing the same step.
public final class DeployDriver {

    private static final Logger log = LoggerFactory.getLogger(DeployDriver.class);

    private final DeployStateStore stateStore;
    private final AgentClient agent;
    private final DeployStateMachine stateMachine;
    private final DeployPreconditionGate gate;
    private final ContextProvider contextProvider;
    private final HostResolver hostResolver;

    /// Creates a deploy driver over its collaborating services.
    ///
    /// @param stateStoreArg the store holding per-process deploy step records
    /// @param agentArg the agent client used to stop/upgrade/start processes
    /// @param stateMachineArg the deploy state machine governing transitions
    /// @param gateArg the precondition gate consulted before each advance
    /// @param contextProviderArg supplies the precondition context per step
    /// @param hostResolverArg resolves a process id to its host and role
    public DeployDriver(final DeployStateStore stateStoreArg,
                          final AgentClient agentArg,
                          final DeployStateMachine stateMachineArg,
                          final DeployPreconditionGate gateArg,
                          final ContextProvider contextProviderArg,
                          final HostResolver hostResolverArg) {
        this.stateStore = stateStoreArg;
        this.agent = agentArg;
        this.stateMachine = stateMachineArg;
        this.gate = gateArg;
        this.contextProvider = contextProviderArg;
        this.hostResolver = hostResolverArg;
    }

    /// Starts a new deploy. Computes the per-process plan, writes
    /// initial `PLANNED` step records, returns a handle.
    ///
    /// @param manifest the manifest to deploy
    /// @param operator the operator initiating the deploy
    /// @return a handle to the started deploy
    public DeployHandle startDeploy(final DeploymentManifest manifest, final String operator) {
        String deployId = nextDeployId();
        DeployPlan plan = planFor(deployId, manifest);
        for (String processId : plan.processIds()) {
            DeployStepRecord initial = DeployStepRecord.initial(deployId, processId);
            stateStore.compareAndWrite(initial, 0);
        }
        log.info("Deploy {} started by {} — {} processes to advance",
            deployId, operator, plan.processIds().size());
        return new DeployHandle(deployId, this::status, () -> abort(deployId));
    }

    /// Advances the next step of `deployId` by one transition.
    /// Returns the new overall status; `BLOCKED` means the next step's
    /// preconditions are unmet.
    ///
    /// @param deployId the deploy to advance
    /// @return the deploy's overall status after the attempted advance
    public DeployStatus advance(final String deployId) {
        List<DeployStepRecord> steps = stateStore.readAll(deployId);
        if (steps.isEmpty()) {
            throw new IllegalArgumentException("no deploy with id " + deployId);
        }
        steps.sort((a, b) -> a.processId().compareTo(b.processId()));

        // Find the first non-terminal step
        Optional<DeployStepRecord> nextStep = steps.stream()
            .filter(s -> !stateMachine.isTerminal(s.state()))
            .findFirst();
        if (nextStep.isEmpty()) {
            return buildStatus(deployId, steps);
        }

        DeployStepRecord current = nextStep.get();
        DeployStateMachine.StepAction action = stateMachine.actionFor(current.state());
        if (action == DeployStateMachine.StepAction.NONE) {
            return buildStatus(deployId, steps);
        }

        // Check preconditions before any advance
        DeployPreconditionGate.DeployContext ctx = contextProvider.contextFor(current);
        Optional<String> blockedReason = gate.check(ctx);
        if (blockedReason.isPresent()) {
            log.info("Deploy {} blocked at {}: {}",
                deployId, current.processId(), blockedReason.get());
            return buildStatus(deployId, steps, blockedReason.get(), null);
        }

        // Execute the action and CAS the next state
        try {
            executeAction(action, current);
            DeployState next = stateMachine.successorOnSuccess(current.state());
            if (next != null) {
                DeployStepRecord advanced = current.withState(next);
                StepWithRevision rec = stateStore.read(deployId, current.processId())
                    .orElseThrow();
                stateStore.compareAndWrite(advanced, rec.modRevision());
            }
        } catch (AgentClient.AgentCallException e) {
            log.warn("Deploy {} step {} action {} failed: {}",
                deployId, current.processId(), action, e.getMessage());
            // Rule ROLL-5: STARTUP_FAILED → ROLLED_BACK in one transition.
            // v1 has no real artifact-stage step to revert (Phase 8b will
            // add it), so the rollback is recorded as a state-machine
            // terminal that stops further advance for this deploy.
            DeployStepRecord failed = current.withError(DeployState.STARTUP_FAILED,
                e.getMessage());
            StepWithRevision rec = stateStore.read(deployId, current.processId())
                .orElseThrow();
            stateStore.compareAndWrite(failed, rec.modRevision());
            StepWithRevision rec2 = stateStore.read(deployId, current.processId())
                .orElseThrow();
            DeployStepRecord rolledBack = failed.withState(DeployState.ROLLED_BACK);
            stateStore.compareAndWrite(rolledBack, rec2.modRevision());
            log.info("Deploy {} step {} rolled back: {}",
                deployId, current.processId(), e.getMessage());
        }

        return status(deployId);
    }

    /// Reads all in-flight deploys from the store and resumes advancing
    /// each one. Called on coordinator startup (or after a standby
    /// promotion) so a deploy that was mid-flight when the coordinator
    /// crashed continues to advance under the new active coordinator
    /// (Rule CRD-4 durability promise).
    ///
    /// **Note**: v1 reads deploys via a hint — the store interface
    /// doesn't currently expose a list-all-deployIds method. The caller
    /// passes the set of deployIds to resume (typically read from etcd
    /// via a prefix scan that lives in the production binding). Tests
    /// inject the deployIds directly.
    ///
    /// @param candidateDeployIds the deploy ids to consider resuming
    /// @return the status of each deploy that was actually resumed
    public List<DeployStatus> resumeInFlightDeploys(final List<String> candidateDeployIds) {
        List<DeployStatus> resumed = new ArrayList<>();
        for (String deployId : candidateDeployIds) {
            List<DeployStepRecord> steps = stateStore.readAll(deployId);
            if (steps.isEmpty()) {
                continue;
            }
            boolean hasNonTerminal = steps.stream()
                .anyMatch(s -> !stateMachine.isTerminal(s.state()));
            if (!hasNonTerminal) {
                continue;
            }
            log.info("Resuming in-flight deploy {} with {} steps", deployId, steps.size());
            resumed.add(advance(deployId));
        }
        return resumed;
    }

    /// Aborts an in-flight deploy. All non-terminal steps move to
    /// `ABORTED`. The operator may then start a new deploy with the
    /// previous version's manifest to roll back, or investigate.
    ///
    /// @param deployId the deploy to abort
    public void abort(final String deployId) {
        List<DeployStepRecord> steps = stateStore.readAll(deployId);
        for (DeployStepRecord s : steps) {
            if (stateMachine.isTerminal(s.state())) {
                continue;
            }
            DeployStepRecord aborted = s.withError(DeployState.ABORTED, "operator abort");
            StepWithRevision rec = stateStore.read(deployId, s.processId()).orElseThrow();
            stateStore.compareAndWrite(aborted, rec.modRevision());
        }
        log.info("Deploy {} aborted", deployId);
    }

    /// Returns the current overall status of a deploy.
    ///
    /// @param deployId the deploy to query
    /// @return the deploy's current overall status
    public DeployStatus status(final String deployId) {
        List<DeployStepRecord> steps = stateStore.readAll(deployId);
        return buildStatus(deployId, steps);
    }

    // ---- internals ----

    private void executeAction(final DeployStateMachine.StepAction action,
                                 final DeployStepRecord current) {
        ProcessRef ref = hostResolver.resolve(current.processId());
        switch (action) {
            case STOP_OLD_PROCESS -> agent.stopProcess(ref.hostId(), ref.role());
            case UPGRADE_ARTIFACT -> {
                // v1: artifact assumed pre-staged on the host by an external
                // distribution path. The transition is a no-op at this layer;
                // Phase 8 hardening adds a real artifact-stage step.
            }
            case START_NEW_PROCESS -> agent.startProcess(ref.hostId(), ref.role(),
                ref.command());
            case AWAIT_HEALTH_UP -> {
                // Probe the agent's view of the process; if the agent
                // reports it healthy, the state advances. Otherwise the
                // next tick re-evaluates.
                Optional<AgentClient.ProcessStatusResult> st =
                    agent.processStatus(ref.hostId(), ref.role());
                if (st.isEmpty() || !st.get().running()) {
                    throw new AgentClient.AgentCallException(
                        "process not running yet on host " + ref.hostId());
                }
            }
            case AWAIT_ROLE_READY -> {
                // v1 default: pass-through. Phase 4 wires in matching's
                // replication-lag check.
            }
            case WRITE_ADVANCED -> {
                // No external action; state transition only.
            }
            case NONE -> { /* terminal */ }
        }
    }

    private DeployPlan planFor(final String deployId, final DeploymentManifest manifest) {
        List<String> processIds = new ArrayList<>();
        for (HostSpec host : manifest.hosts()) {
            for (RoleSpec role : host.roles()) {
                if (isSupervisedRole(role)) {
                    processIds.add(host.id() + ":" + role.wire());
                }
            }
        }
        return new DeployPlan(deployId, processIds, manifest.version());
    }

    private static boolean isSupervisedRole(final RoleSpec role) {
        // Etcd + the orchestrator's own agent are deployed outside the
        // rolling-deploy state machine (operator restarts those manually
        // because the orchestrator depends on them).
        return role != RoleSpec.ETCD
            && role != RoleSpec.ORCHESTRATOR_AGENT;
    }

    private DeployStatus buildStatus(final String deployId, final List<DeployStepRecord> steps) {
        return buildStatus(deployId, steps, null, null);
    }

    private DeployStatus buildStatus(final String deployId,
                                       final List<DeployStepRecord> steps,
                                       final String blockedReason,
                                       final String errorMessage) {
        if (steps.isEmpty()) {
            return new DeployStatus(deployId, DeployStatus.Overall.PLANNED,
                null, steps, blockedReason, errorMessage);
        }
        steps.sort((a, b) -> a.processId().compareTo(b.processId()));
        boolean anyAborted = steps.stream().anyMatch(s -> s.state() == DeployState.ABORTED);
        boolean anyFailed = steps.stream().anyMatch(s ->
            s.state() == DeployState.STARTUP_FAILED || s.state() == DeployState.ROLLED_BACK);
        boolean allAdvanced = steps.stream().allMatch(s -> s.state() == DeployState.ADVANCED);
        boolean anyPastPlanned = steps.stream().anyMatch(s -> s.state() != DeployState.PLANNED);
        String currentProcessId = steps.stream()
            .filter(s -> !stateMachine.isTerminal(s.state()))
            .findFirst()
            .map(DeployStepRecord::processId)
            .orElse(null);
        DeployStatus.Overall overall;
        if (anyAborted) {
            overall = DeployStatus.Overall.ABORTED;
        } else if (anyFailed) {
            overall = DeployStatus.Overall.FAILED;
        } else if (allAdvanced) {
            overall = DeployStatus.Overall.COMPLETED;
        } else if (blockedReason != null) {
            overall = DeployStatus.Overall.BLOCKED;
        } else if (anyPastPlanned) {
            overall = DeployStatus.Overall.IN_PROGRESS;
        } else {
            overall = DeployStatus.Overall.PLANNED;
        }
        return new DeployStatus(deployId, overall, currentProcessId,
            steps, blockedReason, errorMessage);
    }

    private static String nextDeployId() {
        return System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /// Resolves `<hostId>:<role>` ids to the launch command + host
    /// address. Injected by the coordinator's configuration; in tests,
    /// a simple in-memory map suffices.
    public interface HostResolver {
        /// Resolves a process id to its host, role, and launch command.
        ///
        /// @param processId the `<hostId>:<role>` process id to resolve
        /// @return the process's host, role, and launch command
        ProcessRef resolve(String processId);
    }

    /// A resolved process: the host it runs on, its role, and its launch command.
    ///
    /// @param hostId the host the process runs on (required)
    /// @param role the process role (required)
    /// @param command the launch command, as argv tokens
    public record ProcessRef(String hostId, String role, List<String> command) {
        /// Validates the host and role and defensively copies the command.
        public ProcessRef {
            if (hostId == null || hostId.isBlank()) {
                throw new IllegalArgumentException("hostId required");
            }
            if (role == null || role.isBlank()) {
                throw new IllegalArgumentException("role required");
            }
            command = List.copyOf(command);
        }
    }

    /// Builds the [DeployPreconditionGate.DeployContext] for a given step.
    /// Indirected so tests can inject canned contexts and production can
    /// consult etcd quorum, host reports, and the migration store.
    public interface ContextProvider {
        /// Builds the precondition context for the given deploy step.
        ///
        /// @param step the deploy step to build a context for
        /// @return the precondition context for the step
        DeployPreconditionGate.DeployContext contextFor(DeployStepRecord step);
    }
}
