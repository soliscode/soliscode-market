/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.jspecify.annotations.Nullable;

/// T-0404 — Marks the event-log records a logged command writes with the command's sequence
/// number and each record's index within the command, so that recovery can tell which logged
/// commands have all of their events in the log ([EventLogWriter#scanTail]).
///
/// [MatchingInstruments#dispatch] brackets each command with [#begin] and [#end]. Only the events
/// the command itself determines are counted: an instrument's state announcement, its best
/// prices and a lease promotion's output are written between [#pause] and [#resume], since a
/// replay of the command does not make them again. Records written on another thread, or outside
/// a command, are not counted either.
///
/// Thread safety: [#begin], [#end], [#pause] and [#resume] are called on the thread that applies
/// the command (the matching thread, or the recovery thread).
public interface CommandEventStamp {

    /// The records that follow, on the calling thread, are the command's.
    ///
    /// @param seqNo the command's sequence number
    void begin(long seqNo);

    /// The command is applied: records that follow are not counted.
    void end();

    /// Records that follow are not counted, until the matching [#resume] (calls nest).
    void pause();

    /// Ends the matching [#pause].
    void resume();

    /// [#pause]s `stamp`, if there is one. A command that throws while paused leaves the rest of its
    /// records uncounted until the next [#begin], as its replay, throwing at the same point, would.
    ///
    /// @param stamp the stamp, or `null`
    static void pauseIfAny(final @Nullable CommandEventStamp stamp) {
        if (stamp != null) {
            stamp.pause();
        }
    }

    /// [#resume]s `stamp`, if there is one.
    ///
    /// @param stamp the stamp, or `null`
    static void resumeIfAny(final @Nullable CommandEventStamp stamp) {
        if (stamp != null) {
            stamp.resume();
        }
    }
}
