/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.deploy;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/// Rule ROLL-2 / ROLL-3 precondition gate.
///
/// A deploy can advance to the next process only if every registered
/// [Predicate] passes. The driver consults the gate before each advance
/// and pauses the deploy with `DEPLOY_BLOCKED` if any predicate fails.
///
/// Predicates are pluggable so per-role and per-phase checks can be
/// added incrementally (Phase 4 adds matching's replication-lag check;
/// future work adds the trading-phase gate from Rule ROLL-3).
///
/// Thread safety: the predicate list is fixed at construction; not
/// modified at runtime. Concurrent `check` calls are safe.
public final class DeployPreconditionGate {

    private final List<Predicate> predicates;

    /// Creates a gate over a fixed list of preconditions.
    ///
    /// @param predicatesArg the preconditions every advance must satisfy
    public DeployPreconditionGate(final List<Predicate> predicatesArg) {
        this.predicates = List.copyOf(predicatesArg);
    }

    /// Evaluates every predicate. Returns the first failure (so the
    /// operator sees the most-relevant blocker first) or an empty
    /// optional if all pass.
    ///
    /// @param ctx the context describing the advance under evaluation
    /// @return the first blocking reason, or empty if all predicates pass
    public Optional<String> check(final DeployContext ctx) {
        for (final Predicate p : predicates) {
            Optional<String> reason = p.check(ctx);
            if (reason.isPresent()) {
                return reason;
            }
        }
        return Optional.empty();
    }

    /// One precondition. Implementations return `Optional.empty()` to
    /// allow advance, or `Optional.of(reason)` to block.
    @FunctionalInterface
    public interface Predicate {
        /// Evaluates this precondition against an advance context.
        ///
        /// @param ctx the context describing the advance
        /// @return a blocking reason, or empty to allow the advance
        Optional<String> check(DeployContext ctx);
    }

    /// Information a predicate may consult when evaluating an advance.
    ///
    /// Passing this as a record avoids the explosion of per-predicate
    /// constructor arguments and makes test setup trivial.
    ///
    /// @param deployId the deploy being evaluated (required)
    /// @param processId the target process id of the deploy (required)
    /// @param currentState the deploy's current state
    /// @param currentStateAgeNanos how long, in nanoseconds, the deploy has been in its current state
    /// @param etcdQuorumSize the currently observed etcd quorum size
    /// @param agentHealthyForHost whether the target host's agent is healthy
    /// @param inFlightMigrationsTargetingHost whether any migration is in flight targeting the host
    public record DeployContext(
        String deployId,
        String processId,
        DeployState currentState,
        long currentStateAgeNanos,
        int etcdQuorumSize,
        boolean agentHealthyForHost,
        boolean inFlightMigrationsTargetingHost
    ) {
        /// Validates that the deploy id, process id, and current state are present.
        public DeployContext {
            if (deployId == null || deployId.isBlank()) {
                throw new IllegalArgumentException("deployId required");
            }
            if (processId == null || processId.isBlank()) {
                throw new IllegalArgumentException("processId required");
            }
            if (currentState == null) {
                throw new IllegalArgumentException("currentState required");
            }
        }
    }

    /// Builder helper for the default precondition set. Per Rule ROLL-2:
    ///
    ///   - `warm-stability-seconds` since the previous step's
    ///     `VERIFIED` state (when advancing past `VERIFIED`)
    ///   - `agent.healthy = true` per the host's most recent report
    ///   - etcd quorum intact (quorumSize >= configured minimum)
    ///   - no in-flight migrations targeting roles on this host
    ///
    /// @param warmStabilitySeconds seconds a `VERIFIED` step must hold before advancing past it
    /// @param minEtcdQuorum the minimum etcd quorum size required to advance
    /// @return a gate wired with the default precondition set
    public static DeployPreconditionGate defaultGate(
            final long warmStabilitySeconds,
            final int minEtcdQuorum) {
        List<Predicate> ps = new ArrayList<>();
        ps.add(warmStability(warmStabilitySeconds));
        ps.add(agentHealthy());
        ps.add(etcdQuorum(minEtcdQuorum));
        ps.add(noConcurrentMigrationOnHost());
        return new DeployPreconditionGate(ps);
    }

    /// Predicate enforcing a warm-stability dwell after `VERIFIED`.
    ///
    /// @param requiredSeconds seconds a step must hold `VERIFIED` before advancing
    /// @return a predicate blocking advance until the dwell elapses
    public static Predicate warmStability(final long requiredSeconds) {
        long requiredNanos = java.time.Duration.ofSeconds(requiredSeconds).toNanos();
        return ctx -> {
            if (ctx.currentState() != DeployState.VERIFIED) {
                return Optional.empty(); // warm-stability gate only applies post-VERIFIED
            }
            if (ctx.currentStateAgeNanos() < requiredNanos) {
                return Optional.of("warm-stability not met: VERIFIED "
                    + (ctx.currentStateAgeNanos() / 1_000_000_000L) + " s, requires "
                    + requiredSeconds + " s");
            }
            return Optional.empty();
        };
    }

    /// Predicate requiring the target host's agent to be healthy.
    ///
    /// @return a predicate blocking advance when the host agent is unhealthy
    public static Predicate agentHealthy() {
        return ctx -> ctx.agentHealthyForHost()
            ? Optional.empty()
            : Optional.of("agent.healthy=false for host owning " + ctx.processId());
    }

    /// Predicate requiring etcd quorum to be at least a minimum size.
    ///
    /// @param minQuorum the minimum acceptable etcd quorum size
    /// @return a predicate blocking advance when quorum is below the minimum
    public static Predicate etcdQuorum(final int minQuorum) {
        return ctx -> ctx.etcdQuorumSize() >= minQuorum
            ? Optional.empty()
            : Optional.of("etcd quorum " + ctx.etcdQuorumSize()
                + " < required " + minQuorum);
    }

    /// Predicate blocking advance while a migration targets the host.
    ///
    /// @return a predicate blocking advance when a migration targets the host
    public static Predicate noConcurrentMigrationOnHost() {
        return ctx -> ctx.inFlightMigrationsTargetingHost()
            ? Optional.of("in-flight instrument migration targeting host owning "
                + ctx.processId() + " — defer deploy advance")
            : Optional.empty();
    }
}
