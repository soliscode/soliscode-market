/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.handoff;

import java.util.Optional;

import org.jspecify.annotations.Nullable;

/// Abstract CAS-able store for the single [HandoffRecord] the coordinator
/// uses to drive a sequence-number-fenced primary→standby handoff.
///
/// Two implementations exist:
///
///   - `EtcdHandoffStore` — production, backed by jetcd CAS on a
///     well-known key. Used by Topology B/C deployments.
///   - `InMemoryHandoffStore` — spike / unit-test substitute backed by a
///     synchronized in-process map with a monotonic revision counter.
///     Used by `SeqNumFencedHandoffIT` to validate the protocol's logic
///     without depending on a real etcd (which is exercised separately
///     by the T-0082 etcd test harness).
public interface HandoffStore {

    /// Reads the current handoff record + its modRevision. Returns empty
    /// when no record exists (initial state — coordinator must create one).
    ///
    /// @return the current handoff record with its revision, or empty if none exists
    Optional<RecordWithRevision> read();

    /// Writes a new handoff record, conditional on the current record's
    /// modRevision being `expectedModRevision`. Returns the new revision on
    /// success, or empty if the CAS failed (caller must re-read and retry).
    /// Pass `expectedModRevision = 0` for the initial create.
    ///
    /// @param next the handoff record to write
    /// @param expectedModRevision the expected current revision, or 0 to create
    /// @return the new revision on success, or empty if the CAS failed
    Optional<Long> compareAndWrite(HandoffRecord next, long expectedModRevision);

    /// Deletes the handoff record entirely. For test cleanup only.
    void deleteForTest();

    /// A handoff record together with the underlying store's `modRevision`
    /// it was read at. Pass that revision back to [#compareAndWrite] to
    /// perform an atomic state advance.
    ///
    /// @param record the handoff record that was read
    /// @param modRevision the store revision the record was read at
    record RecordWithRevision(HandoffRecord record, long modRevision) {
        /// Unwraps an optional record-with-revision to a nullable reference.
        ///
        /// @param opt the optional to unwrap
        /// @return the contained value, or null if the optional is empty
        public static @Nullable RecordWithRevision orNull(
                final Optional<RecordWithRevision> opt) {
            return opt.orElse(null);
        }
    }
}
