/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin;

/// Resolves a participant CompID to the integer session id the session layer keys its admin state
/// by (T-0193).
///
/// Admin commands are handled in-process (`InProcessAdminTransport`), so the resolver reads the
/// same session registry the routed command will act on. Only a currently-bound session resolves:
/// the integer id is assigned at logon.
@FunctionalInterface
public interface AdminSessionResolver {

    /// Returns the live session id for `compId`.
    ///
    /// @param compId the participant's CompID (its FIX `SenderCompID`)
    /// @return the session id, or `-1` if no session is bound for `compId`
    int sessionIdForCompId(String compId);
}
