/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.agrona.DirectBuffer;
import org.agrona.collections.Long2LongHashMap;

/// T-0456: the last inbound message the order-entry library has taken, per session: its sequence
/// index and `MsgSeqNum`. Kept across the library's reconnects, so that when the engine hands a
/// session back (after it has timed the library out) the library asks it to replay only what came
/// after, not everything since the session's Logon; and so that when the engine cannot replay, the
/// client can be asked for the rest.
///
/// Only one library's messages are recorded ([#library]): the drop-copy engine's session ids
/// overlap order entry's, and its messages go through the same acceptor.
///
/// Thread safety: [#received], [#resendFrom] and [#lastReceived] on the order-entry library's poll
/// thread. [#received] from another library's thread returns before touching the map.
public final class ReceivedSequenceNumbers {

    /// Nothing recorded for the session.
    public static final int NONE = -1;

    private static final int NO_LIBRARY = Integer.MIN_VALUE;
    private static final long MISSING = -1L;
    private static final long SEQ_NUM_MASK = 0xFFFF_FFFFL;
    private static final byte SOH = 1;

    private final Long2LongHashMap lastBySession = new Long2LongHashMap(MISSING);
    /// The highest message taken, those taken while Artio waits for a gap to be filled included.
    private final Long2LongHashMap highestBySession = new Long2LongHashMap(MISSING);
    /// The last message taken from the engine's replay as it handed the session over.
    private final Long2LongHashMap lastReplayedBySession = new Long2LongHashMap(MISSING);
    private volatile int libraryId = NO_LIBRARY;

    /// Names the library whose messages are recorded.
    ///
    /// @param libraryIdArg the order-entry library's id
    public void library(final int libraryIdArg) {
        this.libraryId = libraryIdArg;
    }

    /// Whether a library's messages are recorded.
    ///
    /// @param fromLibraryId the library
    /// @return whether it is the one named by [#library]
    public boolean tracks(final int fromLibraryId) {
        return fromLibraryId == libraryId;
    }

    /// Records a message taken: kept if it is later than the one recorded (a message sent again,
    /// below it, leaves it), or in a later sequence index (after a sequence reset).
    ///
    /// @param fromLibraryId the library it came through
    /// @param sessionId the session's id
    /// @param sequenceIndex its sequence index
    /// @param msgSeqNum its `MsgSeqNum`
    public void received(final int fromLibraryId, final long sessionId, final int sequenceIndex,
            final int msgSeqNum) {
        if (fromLibraryId != libraryId || msgSeqNum <= 0) {
            return;
        }
        advance(lastBySession, sessionId, sequenceIndex, msgSeqNum);
        advance(highestBySession, sessionId, sequenceIndex, msgSeqNum);
    }

    /// Records a message taken from the engine's replay as it handed the session over: as
    /// [#received], and the last replayed ([#lastReplayed]).
    ///
    /// @param fromLibraryId the library it came through
    /// @param sessionId the session's id
    /// @param sequenceIndex its sequence index
    /// @param msgSeqNum its `MsgSeqNum`
    public void receivedReplayed(final int fromLibraryId, final long sessionId, final int sequenceIndex,
            final int msgSeqNum) {
        if (fromLibraryId != libraryId || msgSeqNum <= 0) {
            return;
        }
        advance(lastBySession, sessionId, sequenceIndex, msgSeqNum);
        advance(highestBySession, sessionId, sequenceIndex, msgSeqNum);
        advance(lastReplayedBySession, sessionId, sequenceIndex, msgSeqNum);
    }

    /// The last message taken from the engine's replay of a session, in a sequence index: where a
    /// replay that stopped short got to (live messages taken since do not move it).
    ///
    /// @param sessionId the session's id
    /// @param sequenceIndex the sequence index
    /// @return its `MsgSeqNum`, or [#NONE] when none is recorded in that index
    public int lastReplayed(final long sessionId, final int sequenceIndex) {
        return seqNumIn(lastReplayedBySession.get(sessionId), sequenceIndex);
    }

    /// Records a message taken while Artio waits for the client to fill a gap before it: not the
    /// last message taken (those before it are not taken yet), but the highest ([#highestTaken]).
    ///
    /// @param fromLibraryId the library it came through
    /// @param sessionId the session's id
    /// @param sequenceIndex its sequence index
    /// @param msgSeqNum its `MsgSeqNum`
    public void receivedPastAGap(final int fromLibraryId, final long sessionId, final int sequenceIndex,
            final int msgSeqNum) {
        if (fromLibraryId != libraryId || msgSeqNum <= 0) {
            return;
        }
        advance(highestBySession, sessionId, sequenceIndex, msgSeqNum);
    }

    /// The highest message taken on a session, in a sequence index: a replay of a message at or
    /// below it may be of one taken already.
    ///
    /// @param sessionId the session's id
    /// @param sequenceIndex the sequence index
    /// @return its `MsgSeqNum`, or [#NONE] when none is recorded in that index
    public int highestTaken(final long sessionId, final int sequenceIndex) {
        return seqNumIn(highestBySession.get(sessionId), sequenceIndex);
    }

    private static void advance(final Long2LongHashMap map, final long sessionId, final int sequenceIndex,
            final int msgSeqNum) {
        long last = map.get(sessionId);
        if (last != MISSING) {
            int lastIndex = (int) (last >>> Integer.SIZE);
            int lastSeqNum = (int) (last & SEQ_NUM_MASK);
            if (sequenceIndex < lastIndex || (sequenceIndex == lastIndex && msgSeqNum <= lastSeqNum)) {
                return;
            }
        }
        map.put(sessionId, ((long) sequenceIndex << Integer.SIZE) | (msgSeqNum & SEQ_NUM_MASK));
    }

    private static int seqNumIn(final long recorded, final int sequenceIndex) {
        if (recorded == MISSING || (int) (recorded >>> Integer.SIZE) != sequenceIndex) {
            return NONE;
        }
        return (int) (recorded & SEQ_NUM_MASK);
    }

    /// Where the engine is asked to replay a session from as it hands it to the library: just after
    /// the last message taken, when that is in the logon's sequence index; otherwise from the Logon
    /// (the session's first hand-over after a logon, T-0325, or after a sequence reset).
    ///
    /// The last message taken may be before the Logon: the engine had taken the session back (the
    /// library had stalled) and the client then logged on again. What it sent between was accepted
    /// by the engine and never taken, so it is replayed too. (Otherwise the last message taken is
    /// the one before the Logon, the client's previous connection's last.)
    ///
    /// @param sessionId the session's id
    /// @param logonSeqNum the Logon's `MsgSeqNum`
    /// @param logonSequenceIndex the Logon's sequence index
    /// @return the first `MsgSeqNum` to replay
    public int resendFrom(final long sessionId, final int logonSeqNum, final int logonSequenceIndex) {
        int last = lastReceived(sessionId, logonSequenceIndex);
        return last != NONE ? last + 1 : logonSeqNum;
    }

    /// The last message taken on a session, in a sequence index.
    ///
    /// @param sessionId the session's id
    /// @param sequenceIndex the sequence index
    /// @return its `MsgSeqNum`, or [#NONE] when none is recorded in that index
    public int lastReceived(final long sessionId, final int sequenceIndex) {
        return seqNumIn(lastBySession.get(sessionId), sequenceIndex);
    }

    /// A FIX message's `MsgSeqNum` (34), read from its header without allocating.
    ///
    /// @param buffer the message's buffer
    /// @param offset where it starts
    /// @param length its length
    /// @return the number, or [#NONE] when it has none
    public static int msgSeqNum(final DirectBuffer buffer, final int offset, final int length) {
        int end = offset + length;
        // Each field starts at the message's start or after an SOH.
        for (int i = offset; i + 3 < end; i++) {
            if ((i == offset || buffer.getByte(i - 1) == SOH)
                    && buffer.getByte(i) == '3' && buffer.getByte(i + 1) == '4' && buffer.getByte(i + 2) == '=') {
                return digits(buffer, i + 3, end);
            }
        }
        return NONE;
    }

    private static int digits(final DirectBuffer buffer, final int from, final int end) {
        int value = 0;
        int i = from;
        while (i < end) {
            byte b = buffer.getByte(i);
            if (b < '0' || b > '9') {
                break;
            }
            value = value * 10 + (b - '0');
            i++;
        }
        return i == from ? NONE : value;
    }
}
