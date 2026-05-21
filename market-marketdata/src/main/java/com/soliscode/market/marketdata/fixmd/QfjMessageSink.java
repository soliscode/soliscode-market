package com.soliscode.market.marketdata.fixmd;

import quickfix.Message;
import quickfix.Session;
import quickfix.SessionID;
import quickfix.SessionNotFound;

/// Production [MdFixMessageSink] that delegates to `quickfix.Session.sendToTarget`.
///
/// Stateless — a single instance can serve every [MdFixWriter] in the pool. QFJ
/// stamps the standard FIX header (`8=BeginString | 9=BodyLength | 35=MsgType |
/// 34=MsgSeqNum | 49=SenderCompID | 56=TargetCompID | 52=SendingTime`) and
/// trailer (`10=Checksum`) around the body bytes the typed message writes via
/// `calculateString`.
public final class QfjMessageSink implements MdFixMessageSink {

    @Override
    public void send(final Message message, final SessionID sessionId) throws SessionNotFound {
        Session.sendToTarget(message, sessionId);
    }
}
