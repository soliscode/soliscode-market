/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.deploy;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.orchestrator.agentclient.AgentClient;
import com.soliscode.market.orchestrator.deploy.DeployStateStore.StepWithRevision;
import com.soliscode.market.orchestrator.manifest.DeploymentManifest;
import com.soliscode.market.orchestrator.manifest.HostSpec;
import com.soliscode.market.orchestrator.manifest.MarketDataSpec;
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

    /// The order the steps of a deploy advance in: by process id, except that the matching cluster's
    /// members go first (ADR 041), since a session-side process connects to the cluster at start
    /// and needs a leader, which needs a majority of the members; and the aggregation replicas go
    /// next (T-0513, ADR 056 section 4), since a gateway reads its state back from one before it
    /// binds.
    private static final String MATCHING_MEMBER = "matching-member";
    private static final String AGGREGATION_REPLICA = "aggregation-replica";
    /// A process's place: the members, then the replicas, then every other process.
    private static final Comparator<DeployStepRecord> DEPLOY_ORDER = Comparator
        .comparingInt((DeployStepRecord step) -> step.processId().endsWith(":" + MATCHING_MEMBER) ? 0
            : step.processId().endsWith(":" + AGGREGATION_REPLICA) ? 1 : 2)
        .thenComparing(DeployStepRecord::processId);

    private static final Logger LOG = LoggerFactory.getLogger(DeployDriver.class);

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
        return startDeploy(manifest, operator, Set.of());
    }

    /// T-0092 — starts a deploy of some roles only (a rolling deploy of the matching role).
    ///
    /// @param manifest the manifest to deploy
    /// @param operator the operator initiating the deploy
    /// @param roles the roles to deploy; empty for every supervised role
    /// @return a handle to the started deploy
    public DeployHandle startDeploy(final DeploymentManifest manifest, final String operator,
                                    final Set<RoleSpec> roles) {
        return startDeploy(manifest, operator, roles, processId -> true);
    }

    /// T-0266 — starts a deploy of some processes only: those of `roles` that `include` accepts (a
    /// market-data layer scaled up deploys its new processes only, leaving the others running).
    ///
    /// @param manifest the manifest to deploy
    /// @param operator the operator initiating the deploy
    /// @param roles the roles to deploy; empty for every supervised role
    /// @param include which of their processes, by process id
    /// @return a handle to the started deploy
    public DeployHandle startDeploy(final DeploymentManifest manifest, final String operator,
                                    final Set<RoleSpec> roles, final Predicate<String> include) {
        String deployId = nextDeployId();
        DeployPlan plan = planFor(deployId, manifest, roles, include);
        for (final String processId : plan.processIds()) {
            DeployStepRecord initial = DeployStepRecord.initial(deployId, processId);
            stateStore.compareAndWrite(initial, 0);
        }
        LOG.info("Deploy {} started by {} — {} processes to advance",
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
        steps.sort(DEPLOY_ORDER);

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
            LOG.info("Deploy {} blocked at {}: {}",
                deployId, current.processId(), blockedReason.get());
            return buildStatus(deployId, steps, blockedReason.get(), null);
        }

        // Execute the action and CAS the next state
        try {
            Optional<String> waiting = executeAction(action, current);
            if (waiting.isPresent()) {
                // T-0092: the step is not done yet (a process still starting); the next advance
                // looks again. Nothing changes.
                return buildStatus(deployId, steps, waiting.get(), null);
            }
            DeployState next = stateMachine.successorOnSuccess(current.state());
            if (next != null) {
                DeployStepRecord advanced = current.withState(next);
                StepWithRevision rec = stateStore.read(deployId, current.processId())
                    .orElseThrow();
                stateStore.compareAndWrite(advanced, rec.modRevision());
            }
        } catch (final AgentClient.AgentCallException e) {
            LOG.warn("Deploy {} step {} action {} failed: {}",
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
            LOG.info("Deploy {} step {} rolled back: {}",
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
        for (final String deployId : candidateDeployIds) {
            List<DeployStepRecord> steps = stateStore.readAll(deployId);
            if (steps.isEmpty()) {
                continue;
            }
            boolean hasNonTerminal = steps.stream()
                .anyMatch(s -> !stateMachine.isTerminal(s.state()));
            if (!hasNonTerminal) {
                continue;
            }
            LOG.info("Resuming in-flight deploy {} with {} steps", deployId, steps.size());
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
        for (final DeployStepRecord s : steps) {
            if (stateMachine.isTerminal(s.state())) {
                continue;
            }
            DeployStepRecord aborted = s.withError(DeployState.ABORTED, "operator abort");
            StepWithRevision rec = stateStore.read(deployId, s.processId()).orElseThrow();
            stateStore.compareAndWrite(aborted, rec.modRevision());
        }
        LOG.info("Deploy {} aborted", deployId);
    }

    /// Returns the current overall status of a deploy.
    ///
    /// @param deployId the deploy to query
    /// @return the deploy's current overall status
    public DeployStatus status(final String deployId) {
        return statusOf(deployId);
    }

    /// T-0522: why `manifest` cannot be resolved ([HostResolver#problems]), empty when it can.
    ///
    /// @param manifest the manifest
    /// @return the problems
    public List<String> problems(final DeploymentManifest manifest) {
        return hostResolver.problems(manifest);
    }

    private DeployStatus statusOf(final String deployId) {
        List<DeployStepRecord> steps = stateStore.readAll(deployId);
        return buildStatus(deployId, steps);
    }

    // ---- internals ----

    /// Runs a step's action.
    ///
    /// @return why the step must wait (it is not done yet, and the next advance looks again), or
    ///     empty if it is done
    /// @throws AgentClient.AgentCallException if it failed
    private Optional<String> executeAction(final DeployStateMachine.StepAction action,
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
                // next tick re-evaluates (T-0092: it used to fail the step,
                // and roll the deploy back, on a process still starting).
                // A process the agent has given up restarting fails it.
                Optional<AgentClient.ProcessStatusResult> st =
                    agent.processStatus(ref.hostId(), ref.role());
                if (st.isPresent() && st.get().circuitBreakerOpen()) {
                    throw new AgentClient.AgentCallException("process " + ref.role() + " on host "
                        + ref.hostId() + " keeps exiting (last exit code " + st.get().lastExitCode()
                        + "); the agent stopped restarting it");
                }
                if (st.isEmpty() || !st.get().running()) {
                    return Optional.of("awaiting " + ref.role() + " on host " + ref.hostId());
                }
            }
            case AWAIT_ROLE_READY -> {
                // T-0092: a process that declares a readiness file is ready once it has written it
                // (a matching cluster member: once it has joined the cluster and caught up, so that
                // a rolling deploy never stops a second member while the first is still catching
                // up). Every other process is ready once it runs.
                Optional<AgentClient.ProcessStatusResult> st =
                    agent.processStatus(ref.hostId(), ref.role());
                if ((st.isEmpty() || !st.get().ready()) && mustAwaitReadiness(current)) {
                    return Optional.of("awaiting readiness of " + ref.role() + " on host " + ref.hostId());
                }
            }
            case WRITE_ADVANCED -> {
                // No external action; state transition only.
            }
            case NONE -> { /* terminal */ }
        }
        return Optional.empty();
    }

    private DeployPlan planFor(final String deployId, final DeploymentManifest manifest,
                               final Set<RoleSpec> roles, final Predicate<String> include) {
        List<String> processIds = new ArrayList<>();
        for (final HostSpec host : manifest.hosts()) {
            for (final RoleSpec role : host.roles()) {
                if (!isSupervisedRole(role) || !(roles.isEmpty() || roles.contains(role))) {
                    continue;
                }
                if (role == RoleSpec.MARKET_DATA) {
                    // T-0266: the host's processes of the market-data layer.
                    for (final MarketDataSpec.LayerProcess process : MarketDataSpec.processes(manifest)) {
                        if (process.host().id().equals(host.id())) {
                            processIds.add(process.processId());
                        }
                    }
                } else {
                    processIds.add(host.id() + ":" + role.wire());
                }
            }
        }
        processIds.removeIf(include.negate());
        return new DeployPlan(deployId, processIds, manifest.version());
    }

    private static boolean isSupervisedRole(final RoleSpec role) {
        // Etcd + the orchestrator's own agent are deployed outside the
        // rolling-deploy state machine (operator restarts those manually
        // because the orchestrator depends on them). T-0092: so is the
        // coordinator, which runs the deploy; it used to be launched as a
        // venue process with the coordinator's role as its profile.
        return role != RoleSpec.ETCD
            && role != RoleSpec.ORCHESTRATOR_AGENT
            && role != RoleSpec.ORCHESTRATOR_COORDINATOR_ACTIVE
            && role != RoleSpec.ORCHESTRATOR_COORDINATOR_STANDBY;
    }

    /// ADR 041: a matching cluster member is ready once it has joined the cluster, which needs a
    /// majority of the members running. While the cluster forms (no other member of this deploy is
    /// ready), a member cannot join yet, so its step does not wait; once one is ready, there is a
    /// cluster to join, and the step waits for it (a rolling restart: the next member is stopped
    /// only after this one has caught up). Every other process waits for its readiness.
    private boolean mustAwaitReadiness(final DeployStepRecord step) {
        if (!step.processId().endsWith(":" + MATCHING_MEMBER)) {
            return true;
        }
        List<DeployStepRecord> peers = stateStore.readAll(step.deployId()).stream()
            .filter(other -> other.processId().endsWith(":" + MATCHING_MEMBER))
            .filter(other -> !other.processId().equals(step.processId()))
            .toList();
        if (peers.isEmpty()) {
            return true; // a member deployed alone joins a running cluster
        }
        return peers.stream().anyMatch(peer -> {
            String[] parts = peer.processId().split(":", 2);
            return agent.processStatus(parts[0], parts[1]).map(AgentClient.ProcessStatusResult::ready)
                .orElse(false);
        });
    }

    private DeployStatus buildStatus(final String deployId, final List<DeployStepRecord> steps) {
        return buildStatus(deployId, steps, null, null);
    }

    private DeployStatus buildStatus(final String deployId,
                                       final List<DeployStepRecord> steps,
                                       final @Nullable String blockedReason,
                                       final @Nullable String errorMessage) {
        if (steps.isEmpty()) {
            return new DeployStatus(deployId, DeployStatus.Overall.PLANNED,
                null, steps, blockedReason, errorMessage);
        }
        steps.sort(DEPLOY_ORDER);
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

        /// T-0522: why a manifest cannot be resolved, before it is recorded (ports out of range, or two
        /// processes on one address with one port); empty when it can.
        ///
        /// @param manifest the manifest
        /// @return the problems, empty for none
        default List<String> problems(final DeploymentManifest manifest) {
            return List.of();
        }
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
