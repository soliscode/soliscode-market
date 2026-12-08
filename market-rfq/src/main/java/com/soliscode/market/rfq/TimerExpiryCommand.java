/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import com.soliscode.market.api.RfqCommand;

/// ADR 065 (T-0310, section 2), ADR 066 (T-0614): a timer's expiry, a [com.soliscode.market.api.RfqCommandType]
/// `TIMER_EXPIRY` command carrying only what a timer names: its RFQ, its payload in the quote id (a quote's id,
/// a selection generation, a countered quote or a risk check's id), its type and its deadline.
///
/// @param rfqId the RFQ
/// @param quoteId the timer's payload
/// @param timerType one of the timer types of [RfqTimers]
/// @param expireTimeMs the deadline, epoch ms
public record TimerExpiryCommand(long rfqId, long quoteId, int timerType, long expireTimeMs) implements RfqCommand {

    @Override public int commandType()  { return 5; /* TIMER_EXPIRY */ }
    @Override public int sessionId()    { return 0; }
    @Override public int side()         { return 0; }
    @Override public int quoteType()    { return 0; }
    @Override public int instrumentId() { return 0; }
    @Override public long bidPrice()    { return 0; }
    @Override public long askPrice()    { return 0; }
    @Override public long bidQuantity() { return 0; }
    @Override public long askQuantity() { return 0; }
    @Override public long quantity()    { return 0; }
}
