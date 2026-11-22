/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqRiskCheck;

/// T-0308 (Rule RK-7): what an AUTO_BEST search of [RfqProcessor] found besides the quote it chose:
/// whether any quote was tradeable, the requester's refusal to report, and whether a dealer's risk
/// refused a trade. One per processor, reused by each search; it allocates nothing.
final class AutoBestSearch {

    private boolean foundTradeable;
    private @Nullable String requesterRefusal;
    private int requesterVerdict;
    private boolean dealerRefused;

    /// Starts a search: nothing found yet.
    void start() {
        foundTradeable = false;
        requesterRefusal = null;
        requesterVerdict = RfqRiskCheck.PASS;
        dealerRefused = false;
    }

    /// A tradeable quote, priced on the side traded, was found.
    void tradeable() {
        foundTradeable = true;
    }

    /// The requester's risk refused a trade: a kill switch or suspension is reported before a limit,
    /// otherwise the first refusal.
    ///
    /// @param verdict [RfqRiskCheck#REQUESTER_BLOCKED] or [RfqRiskCheck#REQUESTER_LIMIT]
    /// @param check the risk check that refused, for its text
    /// @return `true` when the search stops: the requester is blocked
    boolean requesterRefused(final int verdict, final RfqRiskCheck check) {
        if (requesterRefusal == null || (verdict == RfqRiskCheck.REQUESTER_BLOCKED
                && requesterVerdict != RfqRiskCheck.REQUESTER_BLOCKED)) {
            requesterRefusal = check.refusal();
            requesterVerdict = verdict;
        }
        return verdict == RfqRiskCheck.REQUESTER_BLOCKED;
    }

    /// A dealer's risk refused a trade.
    void dealerRefused() {
        dealerRefused = true;
    }

    /// Whether the search found a tradeable quote.
    ///
    /// @return `true` if it did
    boolean foundTradeable() {
        return foundTradeable;
    }

    /// Why no quote traded when some were tradeable: the requester's refusal, else the dealer's text.
    ///
    /// @return the reason, empty when there is none
    String why() {
        String requester = requesterRefusal;
        if (requester != null) {
            return requester;
        }
        return dealerRefused ? RfqRiskCheck.DEALER_LIMIT_TEXT : "";
    }
}
