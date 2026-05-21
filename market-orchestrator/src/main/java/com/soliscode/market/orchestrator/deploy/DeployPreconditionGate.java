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

    public DeployPreconditionGate(final List<Predicate> predicatesArg) {
        this.predicates = List.copyOf(predicatesArg);
    }

    /// Evaluates every predicate. Returns the first failure (so the
    /// operator sees the most-relevant blocker first) or an empty
    /// optional if all pass.
    public Optional<String> check(final DeployContext ctx) {
        for (Predicate p : predicates) {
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
        Optional<String> check(DeployContext ctx);
    }

    /// Information a predicate may consult when evaluating an advance.
    ///
    /// Passing this as a record avoids the explosion of per-predicate
    /// constructor arguments and makes test setup trivial.
    public record DeployContext(
        String deployId,
        String processId,
        DeployState currentState,
        long currentStateAgeNanos,
        int etcdQuorumSize,
        boolean agentHealthyForHost,
        boolean inFlightMigrationsTargetingHost
    ) {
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

    public static Predicate agentHealthy() {
        return ctx -> ctx.agentHealthyForHost()
            ? Optional.empty()
            : Optional.of("agent.healthy=false for host owning " + ctx.processId());
    }

    public static Predicate etcdQuorum(final int minQuorum) {
        return ctx -> ctx.etcdQuorumSize() >= minQuorum
            ? Optional.empty()
            : Optional.of("etcd quorum " + ctx.etcdQuorumSize()
                + " < required " + minQuorum);
    }

    public static Predicate noConcurrentMigrationOnHost() {
        return ctx -> ctx.inFlightMigrationsTargetingHost()
            ? Optional.of("in-flight instrument migration targeting host owning "
                + ctx.processId() + " — defer deploy advance")
            : Optional.empty();
    }
}
