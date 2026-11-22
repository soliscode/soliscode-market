/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import com.soliscode.market.api.RejectCause;

/// Maps a semantic `RejectCause` to the FIX-wire `OrdRejReason`
/// numeric value for the configured venue. Implementations are
/// stateless after construction; lookup is allocation-free
/// (indexes a pre-built `int[]` keyed by `cause.ordinal()`).
///
/// See ADR 021 (`docs/system-design/system/decisions/021-configurable-reject-codes.md`)
/// and the tech design under `docs/tech-design/reference/reject-code-mapping.md`.
@FunctionalInterface
public interface RejectCodeMapper {

    /// Returns the FIX-wire `OrdRejReason` (tag 103) for the given
    /// cause. Implementations must not allocate.
    ///
    /// @param cause the semantic rejection cause
    /// @return the FIX 4.4 `OrdRejReason` wire value
    int ordRejReason(RejectCause cause);
}
