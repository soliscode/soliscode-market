/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Set;

import org.jspecify.annotations.Nullable;

/// Partial-update DTO for `MembershipService.updateSession(targetCompId, ...)`.
///
/// Every field is nullable; null means "leave unchanged." Removal is done
/// via a dedicated `removeSession` command rather than a flag on this DTO.
/// Changing `senderCompId`, `firmId` or `sessionType` is not permitted in
/// Phase 4 — an operator wanting a different acceptor or firm affiliation
/// should `removeSession` then `addSession` with the new values.
///
/// @param allowedInstrumentIds new allowed-instrument set, or null to leave
///                             unchanged. Empty set means "all allowed";
///                             pass an explicit empty set if you want to
///                             widen to all (vs. null = no change)
/// @param cancelOnDisconnect   new COD flag, or null to leave unchanged
/// @param rfqRole              new RFQ role (T-0301), or null to leave unchanged
/// @param rfqCancelOnDisconnect new RFQ cancel-on-disconnect flag (T-0303), or null to leave unchanged
public record SessionUpdate(
        @Nullable Set<Integer> allowedInstrumentIds,
        @Nullable Boolean cancelOnDisconnect,
        @Nullable RfqRole rfqRole,
        @Nullable Boolean rfqCancelOnDisconnect
) {

    /// An update as before T-0303, leaving the RFQ cancel-on-disconnect flag unchanged.
    ///
    /// @param allowedInstrumentIdsArg new allowed-instrument set, or null
    /// @param cancelOnDisconnectArg new COD flag, or null
    /// @param rfqRoleArg new RFQ role, or null
    public SessionUpdate(final @Nullable Set<Integer> allowedInstrumentIdsArg,
            final @Nullable Boolean cancelOnDisconnectArg, final @Nullable RfqRole rfqRoleArg) {
        this(allowedInstrumentIdsArg, cancelOnDisconnectArg, rfqRoleArg, null);
    }

    /// An update as before T-0301, leaving the RFQ role unchanged.
    ///
    /// @param allowedInstrumentIdsArg new allowed-instrument set, or null
    /// @param cancelOnDisconnectArg new COD flag, or null
    public SessionUpdate(final @Nullable Set<Integer> allowedInstrumentIdsArg,
            final @Nullable Boolean cancelOnDisconnectArg) {
        this(allowedInstrumentIdsArg, cancelOnDisconnectArg, null);
    }

    /// Returns true if every field is null — i.e. the update is a no-op.
    ///
    /// @return `true` when no field is set and the update would change nothing
    public boolean isEmpty() {
        return allowedInstrumentIds == null && cancelOnDisconnect == null && rfqRole == null
                && rfqCancelOnDisconnect == null;
    }
}
