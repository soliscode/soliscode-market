/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

/// T-0513 (ADR 056, section 5) — what a gateway on a matching cluster does with a session's reports
/// when the session logs on and off. The gateway keeps no report for a participant that is logged
/// off: at its Logon the reports that wait are fetched from a replica and sent, and only then is
/// the session's logon entry sent to the shards.
public interface SessionReports {

    /// A session's Logon is answered and the session is registered. The reports that wait for it
    /// are sent, and then `logonEntry` is run.
    ///
    /// @param compId the participant's CompID
    /// @param connectionId the connection of the session that is registered
    /// @param logonEntry sends the session's logon entry to the shards
    void loggedOn(String compId, long connectionId, Runnable logonEntry);

    /// A participant's session has ended, and the participant has no other.
    ///
    /// @param compId the participant's CompID
    /// @param connectionId the connection of the session that ended
    void loggedOff(String compId, long connectionId);
}
