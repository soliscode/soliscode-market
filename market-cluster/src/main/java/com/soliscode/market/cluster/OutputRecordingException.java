/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

/// T-0533 — a reader of a member's output recording stopped: it delivers nothing more.
public final class OutputRecordingException extends IllegalStateException {

    /// The serial version.
    private static final long serialVersionUID = 1L;

    /// Why the reader stopped.
    private final Reason reason;

    /// Why a reader stopped.
    public enum Reason {
        /// The reader's place is past the restore boundary of a fork that the recording holds (R4):
        /// it has read output of the lost end of a log, or of the window between a restore and its
        /// fork. An operator decides, and starts the consumer again at or after the fork's record.
        AHEAD_OF_FORK,
        /// The reader's place is before the recording's first record (R8).
        BEHIND,
        /// The reader's place is of another log, or of a part of this log that the recording does
        /// not hold.
        NOT_OF_THIS_LOG,
        /// The recording holds, at the place's number and in its incarnation, another record.
        DISAGREES,
        /// The recording holds bytes that are not a record of this format, or records out of order.
        BROKEN,
        /// The member has no output recording, or its archive ended the replay.
        UNAVAILABLE
    }

    /// Creates the exception.
    ///
    /// @param reasonArg why the reader stopped
    /// @param message what was found
    public OutputRecordingException(final Reason reasonArg, final String message) {
        super(message);
        this.reason = reasonArg;
    }

    /// Why the reader stopped.
    ///
    /// @return the reason
    public Reason reason() {
        return reason;
    }
}
