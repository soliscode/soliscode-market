/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.MatchingCommand;

/// Routes sequenced commands to the owning `InstrumentProcessor` or `AdminCommandProcessor`.
///
/// Used by recovery replay. Matching commands go through [MatchingInstruments#dispatch] — the same
/// routing the live `MatchingShard` loop applies (T-0202): fan-out commands (CANCEL_ALL,
/// CANCEL_ALL_DAY, KILL_SWITCH_*, BREACH_LEVEL, RESET, and STATE_TRANSITION for instrument −1) reach every
/// instrument's processor, every other command reaches the processor of its `instrumentId`.
/// Admin commands go to the `AdminCommandProcessor`.
///
/// Thread safety: NOT thread-safe. Called from one thread at a time (recovery, then matching).
public final class InstrumentRouter {

    private final MatchingInstruments instruments;
    private final AdminCommandProcessor adminCommandProcessor;

    /// Creates a router.
    ///
    /// @param instrumentsArg the per-instrument processors
    /// @param adminCommandProcessorArg the admin command handler
    public InstrumentRouter(final MatchingInstruments instrumentsArg,
                            final AdminCommandProcessor adminCommandProcessorArg) {
        this.instruments = instrumentsArg;
        this.adminCommandProcessor = adminCommandProcessorArg;
    }

    /// Routes a sequenced matching command.
    ///
    /// @param seqNo the assigned sequence number
    /// @param command the decoded command
    public void route(final long seqNo, final MatchingCommand command) {
        instruments.dispatch(seqNo, command);
    }

    /// Routes a sequenced admin command.
    ///
    /// @param seqNo the assigned sequence number
    /// @param command the decoded admin command
    public void routeAdmin(final long seqNo, final AdminCommand command) {
        adminCommandProcessor.onCommand(seqNo, command);
    }

    /// T-0210: restores a venue snapshot into the (fresh) processors and the fill index.
    ///
    /// @param snapshot the snapshot bytes
    /// @return the snapshot's sequence number
    public long restoreSnapshot(final byte[] snapshot) {
        return VenueSnapshots.restore(snapshot, instruments, adminCommandProcessor);
    }

    /// T-0404: whether the records commands write to the event log are marked with their command
    /// ([MatchingInstruments#setCommandEventStamp]), which recovery needs to write the ones a command
    /// logged before a stop did not get to write.
    ///
    /// @return `true` where the event log is the journal and stamped
    boolean stampsEventLog() {
        return instruments.commandEventStamp() != null;
    }

    /// Enables or disables recovery mode on all processors.
    /// Called by `MatchingRecoveryCoordinator` around log replay so that
    /// event-log writes (which must run on the matching thread) are skipped
    /// while replay executes on the Spring initialization thread.
    ///
    /// @param enabled `true` before replay; `false` after replay completes
    public void setRecoveryMode(final boolean enabled) {
        instruments.setRecoveryMode(enabled);
    }
}
