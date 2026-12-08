/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqCommandType;

/// ADR 066 (T-0614, section 5): the `SESSIONS_CLEARED` command the RFQ cluster's service makes when a gateway
/// (a producer) is given a new epoch: every session of that producer (a session `s` is on producer `s >>> 16`,
/// or 1 when that is 0) is cleared, under `END` with the disconnect rules, under `REBUILD` without them. Never
/// sent by a client.
/// The producer travels in [RfqCommand#sessionId], the mode in [RfqCommand#side].
public final class SessionsCleared {

    /// `market.rfq.restart.open-rfqs` END: the producer's sessions end with the disconnect rules.
    public static final int END = RfqCommand.SESSIONS_CLEARED_END;
    /// REBUILD: the sessions are cleared without the disconnect rules; the RFQs go on.
    public static final int REBUILD = RfqCommand.SESSIONS_CLEARED_REBUILD;

    private SessionsCleared() {
    }

    /// The command for a producer's new epoch.
    ///
    /// @param producer the producer (gateway) id
    /// @param mode [#END] or [#REBUILD]
    /// @return the command
    public static RfqCommand of(final int producer, final int mode) {
        return new Command(producer, mode);
    }

    /// The command: its producer and mode.
    ///
    /// @param sessionId the producer
    /// @param side the mode
    private record Command(int sessionId, int side) implements RfqCommand {
        @Override public int commandType()  { return RfqCommandType.SESSIONS_CLEARED.wireValue(); }
        @Override public int timerType()    { return 0; }
        @Override public int quoteType()    { return 0; }
        @Override public long rfqId()       { return 0L; }
        @Override public long quoteId()     { return 0L; }
        @Override public int instrumentId() { return 0; }
        @Override public long bidPrice()    { return 0L; }
        @Override public long askPrice()    { return 0L; }
        @Override public long bidQuantity() { return 0L; }
        @Override public long askQuantity() { return 0L; }
        @Override public long quantity()    { return 0L; }
    }
}
