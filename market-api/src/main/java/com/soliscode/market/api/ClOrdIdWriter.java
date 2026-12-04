/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// T-0543 (ADR 056, section 3) — implemented by a mutable [MatchingCommand] whose `ClOrdID` can be
/// set after it is built. The session layer gives a cancel's command the cancel's own `ClOrdID`
/// this way, so that a matching shard's log, and the reports of the cancel, carry it: a replica
/// keeps it as a used one. `market-session` does not depend on `market-transport`'s mutable
/// command, as with [ParticipantIdWriter].
public interface ClOrdIdWriter {

    /// Sets the command's `ClOrdID`.
    ///
    /// @param clOrdId the `ClOrdID` of the request that the command comes from
    void setClOrdId(String clOrdId);
}
