/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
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
    ///
    /// @param region the region to read
    /// @return the region's current binding with its revision, or empty if none exists
    default Optional<BindingWithRevision> read(final String region) {
        return read(region, 1);
    }

    /// T-0522 (ADR 057, section 6): reads the binding of one gateway of `region`.
    ///
    /// @param region the region to read
    /// @param gateway the gateway, from 1
    /// @return the gateway's current binding with its revision, or empty if none exists
    Optional<BindingWithRevision> read(String region, int gateway);

    /// Writes a new binding conditional on the current revision being
    /// `expectedModRevision`. `expectedModRevision == 0` creates the
    /// record. Returns the new revision on success, empty if CAS failed.
    ///
    /// @param next the binding to write
    /// @param expectedModRevision the expected current revision, or 0 to create
    /// @return the new revision on success, or empty if the CAS failed
    default Optional<Long> compareAndWrite(final SessionBinding next, final long expectedModRevision) {
        return compareAndWrite(next, expectedModRevision, 1);
    }

    /// T-0522 (ADR 057, section 6): as [#compareAndWrite(SessionBinding, long)], for one gateway.
    ///
    /// @param next the binding to write
    /// @param expectedModRevision the expected current revision, or 0 to create
    /// @param gateway the gateway, from 1
    /// @return the new revision on success, or empty if the CAS failed
    Optional<Long> compareAndWrite(SessionBinding next, long expectedModRevision, int gateway);

    /// Test-only: removes the binding for cleanup.
    ///
    /// @param region the region whose binding to remove
    void deleteForTest(String region);

    /// A session binding paired with its underlying-store revision.
    ///
    /// @param binding the session binding that was read
    /// @param modRevision the store revision the binding was read at
    record BindingWithRevision(SessionBinding binding, long modRevision) {
        /// Unwraps an optional binding-with-revision to a nullable reference.
        ///
        /// @param opt the optional to unwrap
        /// @return the contained value, or null if the optional is empty
        public static @Nullable BindingWithRevision orNull(final Optional<BindingWithRevision> opt) {
            return opt.orElse(null);
        }
    }
}
