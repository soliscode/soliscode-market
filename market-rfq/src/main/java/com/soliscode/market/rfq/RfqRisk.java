/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import com.soliscode.market.api.RfqRiskCheck;

/// T-0308 (Feature 011 Rule RK): what an RFQ's processor needs to check a trade's risk: the check,
/// where to list the dealers found unable to trade, and what a refusal for the dealer's limits does
/// to its quote (`market.rfq.risk.dealer-limit-refusal`).
///
/// @param check the risk check
/// @param blocked the engine's list of dealers found unable to trade
/// @param withdrawOnDealerLimit `true` for `WITHDRAW_QUOTE`, `false` for `KEEP_QUOTE`
public record RfqRisk(RfqRiskCheck check, BlockedDealers blocked, boolean withdrawOnDealerLimit) {

    /// No check: every trade passes.
    ///
    /// @return a context whose check passes everything
    public static RfqRisk none() {
        return new RfqRisk(RfqRiskCheck.NONE, new BlockedDealers(), false);
    }
}
