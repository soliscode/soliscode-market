/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Matching-side contract for producing a point-in-time snapshot of one
/// instrument's order book.
///
/// Implemented by `market-matching` (via the per-`InstrumentProcessor`
/// snapshot path planned in F-036's design phase); consumed by the
/// orchestrator's `InstrumentMigrator` during the INITIAL_SNAPSHOT phase
/// of ADR-028's live-migration protocol.
///
/// **Hot-path discipline** (ADR-028 §"Subscribe-channel hot-path
/// neutrality rule"): producing a snapshot must not block the
/// matching thread of any other instrument. The expected pattern is
/// that the matching thread copies the per-instrument book state to a
/// pre-allocated buffer at a synchronisation point (one allocation-free
/// memcpy-class operation), then a separate thread serialises and ships
/// it. Implementations that do not respect this discipline violate the
/// venue's hot-path neutrality guarantee.
///
/// **Format**: opaque to the orchestrator. The producer and consumer
/// agree on the wire format (SBE-encoded in production, JSON in tests).
/// The orchestrator treats the snapshot as a byte array plus the
/// seq-num it was taken at.
public interface BookSnapshotProvider {

    /// Captures the order book for `instrumentId` at a known seq-num.
    /// Returns the seq-num and the opaque snapshot bytes.
    ///
    /// May throw if the instrument is not currently owned by this
    /// process (e.g. its book lives on a different shard) or is in a
    /// non-snapshottable state (auction-pending, halted, etc).
    ///
    /// @param instrumentId the instrument whose book to capture
    /// @return the captured snapshot, carrying the seq-num it was taken at
    ///   and the opaque snapshot bytes
    Snapshot snapshot(int instrumentId);

    /// Result of a [#snapshot(int)] call.
    ///
    /// @param instrumentId the instrument the snapshot covers
    /// @param snapshotSeqNum the matching seq-num at which the snapshot
    ///   was taken (the matching primary's `lastAcceptedSeqNum` for the
    ///   instrument at snapshot time)
    /// @param body opaque snapshot bytes — format determined by the
    ///   producer/consumer pair. The `byte[]` component is intentional
    ///   (opaque wire payload, never compared) — ErrorProne's
    ///   `ArrayRecordComponent` check is suppressed accordingly.
    @SuppressWarnings("ArrayRecordComponent")
    record Snapshot(int instrumentId, long snapshotSeqNum, byte[] body) {
        /// Validates that the instrument id is positive, the seq-num is
        /// non-negative, and the body is non-null (it may be empty).
        public Snapshot {
            if (instrumentId <= 0) {
                throw new IllegalArgumentException("instrumentId must be positive");
            }
            if (snapshotSeqNum < 0) {
                throw new IllegalArgumentException("snapshotSeqNum must be non-negative");
            }
            if (body == null) {
                throw new IllegalArgumentException("body required (may be empty)");
            }
        }
    }
}
