/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import com.soliscode.market.marketdata.fixmd.MdFixAcceptorBridge;

/// T-0307 (Feature 011 Rule MD-1, ADR 049 §8): the field of an RFQ trade print that marks it
/// (`market.market-data.rfq-trade-mark.field`). FIX 4.4's TradeCondition has no value for an RFQ
/// trade, so the venue chooses; real venues mostly show the segment a trade came from.
public enum RfqTradeMarkField {

    /// MDMkt (275), the market of the entry: the default.
    MD_MKT(MdFixAcceptorBridge.RFQ_MARK_MD_MKT),
    /// TradingSessionSubID (625).
    TRADING_SESSION_SUB_ID(MdFixAcceptorBridge.RFQ_MARK_TRADING_SESSION_SUB_ID),
    /// TradeCondition (277), with a value outside FIX 4.4's enumeration.
    TRADE_CONDITION(MdFixAcceptorBridge.RFQ_MARK_TRADE_CONDITION),
    /// No mark: an RFQ print looks like an order-book print.
    NONE(MdFixAcceptorBridge.RFQ_MARK_NONE);

    private final int tag;

    RfqTradeMarkField(final int tagArg) {
        this.tag = tagArg;
    }

    /// The FIX tag, 0 for none.
    ///
    /// @return the tag
    public int tag() {
        return tag;
    }
}
