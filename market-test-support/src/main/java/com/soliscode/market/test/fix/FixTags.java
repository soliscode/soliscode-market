/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix;

/// Numeric FIX 4.4 tag constants used by `market-test-support` and the
/// `market-system-tests` suite. Replaces direct references to QFJ's
/// `QuickFIX/J field.<X>.FIELD` constants so the test code can compile
/// once `QuickFIX/J *` retires from the test classpath (T-0131 closure
/// gate).
///
/// **Coverage scope.** Only tags actually referenced by tests via the
/// `m.getString(tag)` / `m.getInt(tag)` style — enumerated by grepping
/// `*.FIELD` across `market-test-support` and `market-system-tests`.
/// New constants are added on demand by the system-test sweep step;
/// this is not a full FIX 4.4 dictionary copy.
///
/// **Sort order.** Alphabetical by constant name (per Checkstyle's
/// `DeclarationOrder`). The numeric values are the canonical FIX 4.4
/// tag numbers and never change.
public final class FixTags {

    /// FIX tag 1 — Account.
    public static final int ACCOUNT                  = 1;
    /// FIX tag 6 — AvgPx.
    public static final int AVG_PX                   = 6;
    /// FIX tag 380 — BusinessRejectReason.
    public static final int BUSINESS_REJECT_REASON   = 380;
    /// FIX tag 11 — ClOrdID.
    public static final int CL_ORD_ID                = 11;
    /// FIX tag 14 — CumQty.
    public static final int CUM_QTY                  = 14;
    /// FIX tag 18 — ExecInst.
    public static final int EXEC_INST                = 18;
    /// FIX tag 19 — ExecRefID.
    public static final int EXEC_REF_ID              = 19;
    /// FIX tag 150 — ExecType.
    public static final int EXEC_TYPE                = 150;
    /// FIX tag 21 — HandlInst.
    public static final int HANDL_INST               = 21;
    /// FIX tag 31 — LastPx.
    public static final int LAST_PX                  = 31;
    /// FIX tag 32 — LastQty.
    public static final int LAST_QTY                 = 32;
    /// FIX tag 151 — LeavesQty.
    public static final int LEAVES_QTY               = 151;
    /// FIX tag 530 — MassCancelRequestType.
    public static final int MASS_CANCEL_REQUEST_TYPE = 530;
    /// FIX tag 531 — MassCancelResponse.
    public static final int MASS_CANCEL_RESPONSE     = 531;
    /// FIX tag 111 — MaxFloor.
    public static final int MAX_FLOOR                = 111;
    /// FIX tag 270 — MDEntryPx.
    public static final int MD_ENTRY_PX              = 270;
    /// FIX tag 271 — MDEntrySize.
    public static final int MD_ENTRY_SIZE            = 271;
    /// FIX tag 269 — MDEntryType.
    public static final int MD_ENTRY_TYPE            = 269;
    /// FIX tag 262 — MDReqID.
    public static final int MD_REQ_ID                = 262;
    /// FIX tag 281 — MDReqRejReason.
    public static final int MD_REQ_REJ_REASON        = 281;
    /// FIX tag 279 — MDUpdateAction.
    public static final int MD_UPDATE_ACTION         = 279;
    /// FIX tag 110 — MinQty.
    public static final int MIN_QTY                  = 110;
    /// FIX tag 35 — MsgType.
    public static final int MSG_TYPE                 = 35;
    /// FIX tag 268 — NoMDEntries.
    public static final int NO_MD_ENTRIES            = 268;
    /// FIX tag 37 — OrderID.
    public static final int ORDER_ID                 = 37;
    /// FIX tag 38 — OrderQty.
    public static final int ORDER_QTY                = 38;
    /// FIX tag 103 — OrdRejReason.
    public static final int ORD_REJ_REASON           = 103;
    /// FIX tag 39 — OrdStatus.
    public static final int ORD_STATUS               = 39;
    /// FIX tag 41 — OrigClOrdID.
    public static final int ORIG_CL_ORD_ID           = 41;
    /// FIX tag 1096 — PegLimitPrice.
    public static final int PEG_LIMIT_PRICE          = 1096;
    /// FIX tag 1094 — PegPriceType.
    public static final int PEG_PRICE_TYPE           = 1094;
    /// FIX tag 44 — Price.
    public static final int PRICE                    = 44;
    /// FIX tag 117 — QuoteID.
    public static final int QUOTE_ID                 = 117;
    /// FIX tag 131 — QuoteReqID.
    public static final int QUOTE_REQ_ID             = 131;
    /// FIX tag 297 — QuoteStatus.
    public static final int QUOTE_STATUS             = 297;
    /// FIX tag 537 — QuoteType.
    public static final int QUOTE_TYPE               = 537;
    /// FIX tag 372 — RefMsgType.
    public static final int REF_MSG_TYPE             = 372;
    /// FIX tag 83 — RptSeq.
    public static final int RPT_SEQ                  = 83;
    /// FIX tag 326 — SecurityTradingStatus.
    public static final int SECURITY_TRADING_STATUS  = 326;
    /// FIX tag 55 — Symbol.
    public static final int SYMBOL                   = 55;
    /// FIX tag 112 — TestReqID.
    public static final int TEST_REQ_ID              = 112;
    /// FIX tag 58 — Text.
    public static final int TEXT                     = 58;
    /// FIX tag 59 — TimeInForce.
    public static final int TIME_IN_FORCE            = 59;
    /// FIX tag 533 — TotalAffectedOrders.
    public static final int TOTAL_AFFECTED_ORDERS    = 533;
    /// FIX tag 571 — TradeReportID.
    public static final int TRADE_REPORT_ID          = 571;

    private FixTags() { }
}
