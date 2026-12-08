/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqRunSettings;

/// ADR 065 (T-0310, section 5): the start command ([com.soliscode.market.api.RfqCommandType#VENUE_RESTARTED]),
/// logged at every start with the run's settings.
///
/// @param runSettings the run's settings
record RfqStartCommand(RfqRunSettings runSettings) implements RfqCommand {
    @Override public int commandType() { return 12; }
    @Override public int sessionId() { return 0; }
    @Override public int side() { return 0; }
    @Override public int timerType() { return 0; }
    @Override public int quoteType() { return 0xFF; }
    @Override public long rfqId() { return 0L; }
    @Override public long quoteId() { return 0L; }
    @Override public int instrumentId() { return 0; }
    @Override public long bidPrice() { return 0L; }
    @Override public long askPrice() { return 0L; }
    @Override public long bidQuantity() { return 0L; }
    @Override public long askQuantity() { return 0L; }
    @Override public long quantity() { return 0L; }
}
