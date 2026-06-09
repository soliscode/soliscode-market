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
public record SessionUpdate(
        @Nullable Set<Integer> allowedInstrumentIds,
        @Nullable Boolean cancelOnDisconnect
) {

    /// Returns true if every field is null — i.e. the update is a no-op.
    ///
    /// @return `true` when no field is set and the update would change nothing
    public boolean isEmpty() {
        return allowedInstrumentIds == null && cancelOnDisconnect == null;
    }
}
