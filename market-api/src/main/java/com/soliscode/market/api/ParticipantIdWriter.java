/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Mix-in interface implemented by mutable [MatchingCommand]
/// implementations that allow late-stage stamping of the
/// `participantId` field. Lets the session layer set the participantId
/// on a freshly-built command without breaking layer isolation
/// (`market-session` does not depend on `market-transport`'s
/// `MutableMatchingCommand`).
///
/// ADR 023 / T-0062.
public interface ParticipantIdWriter {

    /// Sets the participantId on this command.
    ///
    /// @param participantId stable per-participant identifier (`0` =
    ///                       sentinel, no per-participant indexing)
    void setParticipantId(int participantId);
}
