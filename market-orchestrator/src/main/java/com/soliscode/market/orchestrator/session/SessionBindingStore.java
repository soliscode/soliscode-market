package com.soliscode.market.orchestrator.session;

import java.util.Optional;

import org.jspecify.annotations.Nullable;

/// Abstract CAS-able store for the per-region [SessionBinding].
///
/// Two implementations:
///
///   - `EtcdSessionBindingStore` — production, jetcd-backed at
///     `/market/orchestrator/session/<region>/active-binding`.
///   - In-memory test substitute (in `src/test`) for unit-testing
///     [SessionFailoverPolicy] without etcd.
///
/// CAS-on-modRevision write semantics ensure two coordinators racing
/// the bind decision (e.g. a standby just promoted to active during a
/// flap) cannot both write — the later writer's CAS fails and the
/// caller surfaces the conflict.
public interface SessionBindingStore {

    /// Reads the current binding for `region`. Returns empty when no
    /// binding has ever been written (initial venue startup must seed it).
    Optional<BindingWithRevision> read(String region);

    /// Writes a new binding conditional on the current revision being
    /// `expectedModRevision`. `expectedModRevision == 0` creates the
    /// record. Returns the new revision on success, empty if CAS failed.
    Optional<Long> compareAndWrite(SessionBinding next, long expectedModRevision);

    /// Test-only: removes the binding for cleanup.
    void deleteForTest(String region);

    record BindingWithRevision(SessionBinding binding, long modRevision) {
        public static @Nullable BindingWithRevision orNull(final Optional<BindingWithRevision> opt) {
            return opt.orElse(null);
        }
    }
}
