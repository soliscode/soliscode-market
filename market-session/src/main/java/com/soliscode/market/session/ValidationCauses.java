/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import com.soliscode.market.api.RejectCause;
import com.soliscode.market.api.RfqRiskCheck;

/// The cause of a [PreTradeValidator] refusal, told from its text, so that the order's reject code
/// says why it was refused (moved out of [ArtioFixTranslator] by T-0311).
///
/// Thread safety: stateless.
final class ValidationCauses {

    private ValidationCauses() {
    }

    /// The cause of a [PreTradeValidator] refusal, from its text.
    ///
    /// @param text the refusal's text
    /// @return its cause; `VALIDATION_FAILED` for a text with no finer cause
    static RejectCause infer(final String text) {
        if (text.startsWith(BreachLevelStep.TEXT_PREFIX)) {
            return RejectCause.BREACH_LEVEL; // T-0587 (ADR 059, section 5)
        }
        if (text.startsWith("Kill switch") || "Firm suspended".equals(text)) {
            return RejectCause.KILL_SWITCH_ACTIVE;
        }
        if (isWrongTradingPhase(text)) {
            return RejectCause.WRONG_TRADING_PHASE;
        }
        // T-0260, T-0264: an order that exceeds a limit (price, quantity, notional, position,
        // daily volume, open orders).
        if (PreTradeValidator.exceedsLimit(text) || RfqRiskCheck.DEALER_LIMIT_TEXT.equals(text)) {
            return RejectCause.EXCEEDS_LIMIT;
        }
        return orderCause(text);
    }

    /// [#infer] for a refusal that is not for the kill switch, the phase or a limit.
    private static RejectCause orderCause(final String text) {
        if ("Auction freeze in effect".equals(text)) {
            return RejectCause.AUCTION_FREEZE;
        }
        if ("Unsupported TimeInForce".equals(text) || PreTradeValidator.GTD_TOO_FAR_AHEAD.equals(text)) {
            return RejectCause.UNSUPPORTED_TIME_IN_FORCE;
        }
        if ("Unknown instrument".equals(text)) {
            return RejectCause.UNKNOWN_SYMBOL;
        }
        if (text.startsWith("Peg orders not enabled")
                || text.startsWith("Peg type not supported")) {
            return RejectCause.UNSUPPORTED_PEG_TYPE;
        }
        if (isIncoherentOrderShape(text)) {
            return RejectCause.INCOHERENT_TIF_ORDTYPE;
        }
        if ("Price required for this order type".equals(text)) {
            return RejectCause.MISSING_REQUIRED_PRICE;
        }
        if (text.startsWith("PDI ")) {
            return RejectCause.UNSUPPORTED_EXEC_INST;
        }
        return RejectCause.VALIDATION_FAILED;
    }

    /// Whether a refusal is for the instrument's or the market's phase.
    private static boolean isWrongTradingPhase(final String text) {
        return text.startsWith("Instrument does not allow")
                || text.startsWith("Instrument not available")
                || "Instrument halted".equals(text)
                || "Instrument suspended".equals(text)
                || "Market not open for trading".equals(text)
                || text.startsWith("Order type not permitted in current market phase")
                || text.startsWith("Auction TIF not valid in current trading phase")
                || "Peg orders not permitted in current market phase".equals(text);
    }

    /// Whether a refusal is for an order type, TIF or quantity instruction that do not go together.
    private static boolean isIncoherentOrderShape(final String text) {
        return text.startsWith("Peg orders do not support")
                || text.startsWith("Peg not supported for this order type")
                || text.startsWith("MOO requires")
                || text.startsWith("MOC requires")
                || text.startsWith("LOO requires")
                || text.startsWith("LOC requires")
                || text.startsWith("MinQty not permitted")
                || text.startsWith("MaxFloor not permitted");
    }
}
