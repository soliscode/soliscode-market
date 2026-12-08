/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// T-0308 (Feature 011 Rule RK, RQ-8): the risk check of both sides of an RFQ trade, and the verdicts'
/// codes and texts. ADR 065 (T-0310, section 6): the engine no longer calls it; it asks the requester's
/// gateway (`RISK_CHECK`), whose `RfqPreTradeRisk` (`market-session`) checks both legs and answers with
/// these codes. The engine's tests still play the gateway with it.
///
/// The engine knows a requester by its session id and a dealer by its dealer id; the implementation
/// finds their firms.
///
/// Thread safety: [#check], [#refusal], [#dealerBlocked] and [#executing] are called on the RFQ engine
/// thread only; an implementation may be told on another thread when a trade has been counted.
public interface RfqRiskCheck {

    /// The trade may go ahead.
    int PASS = 0;
    /// The requester can't trade: a kill switch on it or its firm suspended.
    int REQUESTER_BLOCKED = 1;
    /// The trade would break one of the requester's limits.
    int REQUESTER_LIMIT = 2;
    /// The dealer can't trade: a kill switch on it or its firm suspended.
    int DEALER_BLOCKED = 3;
    /// The trade would break one of the dealer's limits.
    int DEALER_LIMIT = 4;

    /// The refusal's text when the dealer's limits refuse the trade. It doesn't say which limit.
    String DEALER_LIMIT_TEXT = "Refused by the dealer's risk limits";
    /// The refusal's text when the dealer can't trade.
    String DEALER_BLOCKED_TEXT = "Quote no longer active: the dealer cannot trade";

    /// The check when the venue wires none: every trade passes.
    RfqRiskCheck NONE = new RfqRiskCheck() {
        @Override
        public int check(final int instrumentId, final int requesterId, final int requesterFirmId,
                         final int requesterAccountId, final int requesterSide, final int dealerId,
                         final int dealerAccountId, final long price, final long quantity) {
            return PASS;
        }

        @Override
        public String refusal() {
            return "";
        }

        @Override
        public boolean dealerBlocked(final int dealerId, final int dealerAccountId) {
            return false;
        }

        @Override
        public void executing(final long tradeId, final int instrumentId, final int requesterAccountId,
                              final int requesterSide, final int dealerAccountId, final long price,
                              final long quantity) {
            // nothing to count
        }
    };

    /// Checks a trade, the requester's side first: whether it can trade and its limits, then the
    /// dealer's.
    ///
    /// @param instrumentId the instrument
    /// @param requesterId the requester's session id
    /// @param requesterFirmId the requester's firm, as its QuoteRequest carried it; 0 for none
    /// @param requesterAccountId the account its QuoteRequest named, 0 for none
    /// @param requesterSide the side the requester takes (0 buy, 1 sell); the dealer takes the other
    /// @param dealerId the dealer's id, as the engine knows it
    /// @param dealerAccountId the account the dealer's quote named, 0 for none
    /// @param price the execution price, fixed-point
    /// @param quantity the execution quantity
    /// @return [#PASS], or the kind of refusal
    int check(int instrumentId, int requesterId, int requesterFirmId, int requesterAccountId, int requesterSide,
              int dealerId, int dealerAccountId, long price, long quantity);

    /// The text of the last refusal [#check] returned.
    ///
    /// @return the text for the requester
    String refusal();

    /// Whether a dealer can no longer trade (a kill switch on its session, firm or account, or its firm
    /// suspended).
    ///
    /// @param dealerId the dealer's id, as the engine knows it
    /// @param dealerAccountId the account its quote named, 0 for none
    /// @return `true` when it can't trade
    boolean dealerBlocked(int dealerId, int dealerAccountId);

    /// A trade is about to be published: it counts toward later checks until it has been counted where
    /// the limits are kept. Called before the trade's first event is published.
    ///
    /// @param tradeId the trade's id
    /// @param instrumentId the instrument
    /// @param requesterAccountId the requester's account, 0 for none
    /// @param requesterSide the side the requester takes (0 buy, 1 sell)
    /// @param dealerAccountId the dealer's account, 0 for none
    /// @param price the execution price, fixed-point
    /// @param quantity the execution quantity
    void executing(long tradeId, int instrumentId, int requesterAccountId, int requesterSide,
                   int dealerAccountId, long price, long quantity);
}
