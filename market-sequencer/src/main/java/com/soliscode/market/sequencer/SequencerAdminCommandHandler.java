/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.sequencer;

import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.api.LeaseManager;

/// Processes `AdminCommand` frames after `SequencerProcessor` has assigned them a
/// sequence number and written them to the Chronicle Queue log.
///
/// This class is called exclusively from the sequencer thread.
///
/// Responsibilities:
///
///   - Validates the fencing token on state-mutating commands (Rule AD-15).
///   - Constructs and delivers the synchronous `AdminResponse`(`OK, seqNo=N`) to
///       the waiting admin process via the callback.
///
///
///
/// The matching layer's `AdminCommandProcessor` applies the actual business logic when
/// it reads the frame from the sequencer log. This class does not inspect the command beyond
/// the command type for fencing token validation.
///
/// Thread safety: NOT thread-safe. Called exclusively from the `SequencerProcessor`
/// event loop thread.
public final class SequencerAdminCommandHandler {

    private final LeaseManager leaseManager;

    /// Creates a handler that validates fencing tokens via the given lease manager.
    ///
    /// @param leaseManagerArg the sequencer's own lease manager, used to validate the
    ///                     fencing token before acknowledging state-mutating admin
    ///                     commands in Topology B/C
    public SequencerAdminCommandHandler(final LeaseManager leaseManagerArg) {
        this.leaseManager = leaseManagerArg;
    }

    /// Called by `SequencerProcessor` after a frame has been successfully appended to the
    /// Chronicle Queue log and assigned sequence number `seqNo`.
    ///
    /// @param seqNo the sequence number assigned to this frame
    /// @param command the decoded `AdminCommand`
    /// @param responseCallback callback to deliver `AdminResponse` to the waiting caller
    public void onSequenced(
            final long seqNo,
            final AdminCommand command,
            final @Nullable Consumer<AdminResponse> responseCallback) {
        if (responseCallback == null) {
            return;
        }

        // For state-mutating commands, validate the fencing token
        int cmdType = command.commandType();
        boolean isStateMutating = cmdType >= 1 && cmdType <= 13;
        if (isStateMutating && !leaseManager.isHeld()) {
            responseCallback.accept(notLeader(command.correlationId()));
            return;
        }

        responseCallback.accept(ok(command.correlationId(), seqNo));
    }

    // --- response builders ---

    private static AdminResponse ok(final long correlationId, final long sequenceNumber) {
        return new AdminResponse() {
            @Override public int status()          { return AdminResponseStatus.OK.wireValue(); }
            @Override public long correlationId()  { return correlationId; }
            @Override public long sequenceNumber() { return sequenceNumber; }
            @Override public String payload()      { return ""; }
        };
    }

    private static AdminResponse notLeader(final long correlationId) {
        return new AdminResponse() {
            @Override public int status()          { return AdminResponseStatus.NOT_LEADER.wireValue(); }
            @Override public long correlationId()  { return correlationId; }
            @Override public long sequenceNumber() { return 0L; }
            @Override public String payload()      { return "Sequencer does not hold lease"; }
        };
    }
}
