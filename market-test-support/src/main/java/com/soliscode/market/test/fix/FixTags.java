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

    public static final int ACCOUNT                  = 1;
    public static final int BUSINESS_REJECT_REASON   = 380;
    public static final int CL_ORD_ID                = 11;
    public static final int CUM_QTY                  = 14;
    public static final int EXEC_INST                = 18;
    public static final int EXEC_REF_ID              = 19;
    public static final int EXEC_TYPE                = 150;
    public static final int HANDL_INST               = 21;
    public static final int LAST_PX                  = 31;
    public static final int LAST_QTY                 = 32;
    public static final int LEAVES_QTY               = 151;
    public static final int MASS_CANCEL_REQUEST_TYPE = 530;
    public static final int MASS_CANCEL_RESPONSE     = 531;
    public static final int MAX_FLOOR                = 111;
    public static final int MD_ENTRY_PX              = 270;
    public static final int MD_ENTRY_SIZE            = 271;
    public static final int MD_ENTRY_TYPE            = 269;
    public static final int MD_REQ_ID                = 262;
    public static final int MD_REQ_REJ_REASON        = 281;
    public static final int MD_UPDATE_ACTION         = 279;
    public static final int MIN_QTY                  = 110;
    public static final int MSG_TYPE                 = 35;
    public static final int NO_MD_ENTRIES            = 268;
    public static final int ORDER_ID                 = 37;
    public static final int ORDER_QTY                = 38;
    public static final int ORD_REJ_REASON           = 103;
    public static final int ORD_STATUS               = 39;
    public static final int ORIG_CL_ORD_ID           = 41;
    public static final int PEG_LIMIT_PRICE          = 1096;
    public static final int PEG_PRICE_TYPE           = 1094;
    public static final int QUOTE_ID                 = 117;
    public static final int QUOTE_REQ_ID             = 131;
    public static final int QUOTE_STATUS             = 297;
    public static final int REF_MSG_TYPE             = 372;
    public static final int RPT_SEQ                  = 83;
    public static final int SECURITY_TRADING_STATUS  = 326;
    public static final int SYMBOL                   = 55;
    public static final int TEST_REQ_ID              = 112;
    public static final int TEXT                     = 58;
    public static final int TIME_IN_FORCE            = 59;
    public static final int TOTAL_AFFECTED_ORDERS    = 533;
    public static final int TRADE_REPORT_ID          = 571;

    private FixTags() { }
}
