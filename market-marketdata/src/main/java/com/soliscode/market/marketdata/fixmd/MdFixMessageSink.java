package com.soliscode.market.marketdata.fixmd;

import quickfix.Message;
import quickfix.SessionID;
import quickfix.SessionNotFound;

/// Strategy interface for sending a fully-prepared QFJ-typed message to a
/// subscriber session.
///
/// In production this wraps `quickfix.Session.sendToTarget` (see
/// [QfjMessageSink]); tests substitute a collecting implementation to inspect
/// the exact message reaching each subscriber — typically capturing
/// `message.toString()` to verify the spliced FIX wire bytes after
/// `calculateString` runs.
///
/// Each call runs on the [MdFixWriter] thread that owns the bound session;
/// implementations may allocate.
@FunctionalInterface
public interface MdFixMessageSink {

    /// Sends the message to the given session.
    ///
    /// @param message   the prepared message (typically a
    ///                  [PreEncodedRawIncrementalRefreshMessage] or
    ///                  [PreEncodedRawSnapshotMessage] whose `buildBody` has
    ///                  already been called)
    /// @param sessionId the target QFJ session
    /// @throws SessionNotFound if QFJ has no registered session for `sessionId`
    void send(Message message, SessionID sessionId) throws SessionNotFound;
}
