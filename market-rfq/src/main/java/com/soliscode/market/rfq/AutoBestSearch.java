/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqRiskCheck;

/// T-0308 (Rule RK-7): what an AUTO_BEST search of [RfqProcessor] found besides the quote it chose:
/// whether any quote was tradeable, the requester's refusal to report, and whether a dealer's risk
/// refused a trade. One per processor, reused by each search; it allocates nothing. ADR 065 (T-0310): the
/// search runs across the risk answers of its candidates, one check pending at a time.
final class AutoBestSearch {

    private boolean foundTradeable;
    private @Nullable String requesterRefusal;
    private int requesterVerdict;
    private boolean dealerRefused;

    /// Starts a search: nothing found yet.
    void start() {
        foundTradeable = false;
        requesterRefusal = null;
        requesterVerdict = RfqCommand.RISK_PASS;
        dealerRefused = false;
    }

    /// A tradeable quote, priced on the side traded, was found.
    void tradeable() {
        foundTradeable = true;
    }

    /// The requester's risk refused a trade: a kill switch or suspension is reported before a limit,
    /// otherwise the first refusal.
    ///
    /// @param verdict [RfqCommand#RISK_REQUESTER_BLOCKED] or [RfqCommand#RISK_REQUESTER_LIMIT]
    /// @param text the refusal's text
    /// @return `true` when the search stops: the requester is blocked
    boolean requesterRefused(final int verdict, final String text) {
        if (requesterRefusal == null || (verdict == RfqCommand.RISK_REQUESTER_BLOCKED
                && requesterVerdict != RfqCommand.RISK_REQUESTER_BLOCKED)) {
            requesterRefusal = text;
            requesterVerdict = verdict;
        }
        return requesterBlocked();
    }

    /// Whether the requester was found blocked: the search stops.
    ///
    /// @return `true` when it was
    boolean requesterBlocked() {
        return requesterVerdict == RfqCommand.RISK_REQUESTER_BLOCKED;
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

    /// ADR 066 (T-0614, section 4): writes the search for the engine's snapshot.
    ///
    /// @param out the snapshot
    void write(final SnapshotOut out) {
        out.putBoolean(foundTradeable);
        out.putString(requesterRefusal);
        out.putInt(requesterVerdict);
        out.putBoolean(dealerRefused);
    }

    /// ADR 066: reads what [#write] wrote.
    ///
    /// @param in the snapshot
    void read(final SnapshotIn in) {
        foundTradeable = in.getBoolean();
        requesterRefusal = in.getNullableString();
        requesterVerdict = in.getInt();
        dealerRefused = in.getBoolean();
    }

    /// The search's findings; the state digest's.
    @Override
    public String toString() {
        return "search=" + foundTradeable + '/' + requesterRefusal + '/' + requesterVerdict + '/' + dealerRefused;
    }
}
