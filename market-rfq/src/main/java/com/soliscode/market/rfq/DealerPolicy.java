/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqWindowType;

/// T-0311 (RQ-11, Feature 011 design "Dealer selection"): what the engine needs to know of firms when
/// an RFQ opens, to decide which dealers it may invite: the firm behind each dealer, which firms are
/// dealers, whom a requester firm may ask, and each instrument's bounds on the dealer firms.
///
/// A firm id is 1 or more; 0 stands for a session with no firm (`market.sessions.list`), which counts
/// as a dealer firm of its own, one per session, can't be named and is in no relationship.
///
/// Thread safety: called on the RFQ engine thread only, once per RFQ opened. Implementations must
/// not allocate per call once warm (NFR N-10).
public interface DealerPolicy {

    /// No firm: a session outside `market.firms`.
    int NO_FIRM = 0;

    /// The policy when the venue wires none: every dealer a firm of its own, any dealer askable, no
    /// named dealer known, a minimum of 1 and no maximum beyond the venue's capacity.
    DealerPolicy OPEN = new DealerPolicy() {
        @Override
        public int firmOf(final int dealerId) {
            return NO_FIRM;
        }

        @Override
        public boolean isDealerFirm(final int firmId) {
            return false;
        }

        @Override
        public boolean mayAsk(final int requesterFirmId, final int dealerFirmId) {
            return true;
        }

        @Override
        public int minDealers(final int instrumentId) {
            return 1;
        }

        @Override
        public int maxDealers(final int instrumentId) {
            return Integer.MAX_VALUE;
        }

        @Override
        public boolean singleDealerWindow(final int instrumentId) {
            return false;
        }
    };

    /// The firm of a dealer.
    ///
    /// @param dealerId the id the engine knows the dealer by
    /// @return its firm id, or [#NO_FIRM]
    int firmOf(int dealerId);

    /// Whether a firm has a session whose RFQ role lets it quote.
    ///
    /// @param firmId a firm id, 1 or more
    /// @return `true` for a dealer firm
    boolean isDealerFirm(int firmId);

    /// Whether the requester firm's relationships let it ask the dealer firm. A firm with none may
    /// ask any; a firm with some may ask only those, never a session with no firm.
    ///
    /// @param requesterFirmId the requesting session's firm, or [#NO_FIRM]
    /// @param dealerFirmId the dealer's firm, or [#NO_FIRM]
    /// @return `true` if it may ask
    boolean mayAsk(int requesterFirmId, int dealerFirmId);

    /// The fewest dealer firms a request on the instrument must reach (`dealers-per-request.min`,
    /// resolved from the instrument, its group, then the venue).
    ///
    /// @param instrumentId the instrument
    /// @return the minimum, 1 or more
    int minDealers(int instrumentId);

    /// The most dealer firms a request on the instrument may name (`dealers-per-request.max`).
    ///
    /// @param instrumentId the instrument
    /// @return the maximum, 1 or more
    int maxDealers(int instrumentId);

    /// Whether the instrument's quote window is FIRST_RESPONSE, under which (Rule W-4) exactly one
    /// dealer firm may be invited.
    ///
    /// @param instrumentId the instrument
    /// @return `true` under a FIRST_RESPONSE window
    boolean singleDealerWindow(int instrumentId);

    /// T-0313 (RQ-13): the instrument's disclosure model (`anonymization.strategy`, resolved from the
    /// instrument, its group, then the venue). The default is [RfqDisclosure#ANONYMOUS].
    ///
    /// @param instrumentId the instrument
    /// @return the model an RFQ opening on it is under
    default RfqDisclosure disclosure(final int instrumentId) {
        return RfqDisclosure.ANONYMOUS;
    }

    /// T-0313 (RQ-13): the fewest dealer firms an anonymous request on the instrument must reach
    /// (`anonymization.min-dealers`, resolved as [#disclosure]). The default is 1.
    ///
    /// @param instrumentId the instrument
    /// @return the minimum, 1 or more
    default int anonymousMinDealers(final int instrumentId) {
        return 1;
    }

    /// T-0314 (RQ-14): what the instrument's losing dealers learn when an RFQ on it trades
    /// (`dealer-feedback`, resolved from the instrument, its group, then the venue). The default is
    /// [RfqDealerFeedback#TRADED_AWAY].
    ///
    /// @param instrumentId the instrument
    /// @return the level an RFQ opening on it is under
    default RfqDealerFeedback dealerFeedback(final int instrumentId) {
        return RfqDealerFeedback.TRADED_AWAY;
    }

    /// T-0312 (RQ-12): whether the instrument's RFQ invitations tell dealers the requested size
    /// (`show-size-to-dealers`, resolved from the instrument, its group, then the venue). The default is
    /// `true`.
    ///
    /// @param instrumentId the instrument
    /// @return `true` if an RFQ opening on it shows dealers the size
    default boolean showsSize(final int instrumentId) {
        return true;
    }

    /// T-0358: the smallest size a quote on the instrument may state and an acceptance take, below the
    /// size asked (`min-quote-size`, resolved from the instrument, its group, then the venue). The default
    /// is 0, no minimum.
    ///
    /// @param instrumentId the instrument
    /// @return the minimum quote size an RFQ opening on it keeps for its life; 0 for none
    default long minQuoteSize(final int instrumentId) {
        return 0L;
    }

    /// T-0361: whether a quote on the instrument may stay good after quoting closes (`quote-life`,
    /// resolved from the instrument, its group, then the venue). The default is
    /// [RfqQuoteLife#PAST_CLOSE].
    ///
    /// @param instrumentId the instrument
    /// @return the quote life an RFQ opening on it keeps for its life
    default RfqQuoteLife quoteLife(final int instrumentId) {
        return RfqQuoteLife.PAST_CLOSE;
    }

    /// ADR 065 (T-0310): the instrument's quote window type, as the entry's terms give it; `null` to leave
    /// the window to the window manager's own strategy (a processor driven without terms).
    ///
    /// @param instrumentId the instrument
    /// @return the window type, or `null`
    default @Nullable RfqWindowType windowType(final int instrumentId) {
        return null;
    }

    /// ADR 065: the instrument's quote window duration, milliseconds.
    ///
    /// @param instrumentId the instrument
    /// @return the duration
    default long windowDurationMs(final int instrumentId) {
        return 0L;
    }

    /// ADR 065: the quotes a MIN_DEALER window waits for.
    ///
    /// @param instrumentId the instrument
    /// @return the number of quotes
    default int windowMinDealers(final int instrumentId) {
        return 1;
    }

    /// ADR 065: whether the instrument's quotes are presented SEALED.
    ///
    /// @param instrumentId the instrument
    /// @return `true` for SEALED
    default boolean sealedPresentation(final int instrumentId) {
        return false;
    }

    /// ADR 067 (T-0617, section 10): the instrument's notional basis, as the entry's terms give it; the RFQ keeps
    /// it for its life and writes it into both legs of its trade. The default is [NotionalBasis#DEFAULT].
    ///
    /// @param instrumentId the instrument
    /// @return the notional basis
    default NotionalBasis notionalBasis(final int instrumentId) {
        return NotionalBasis.DEFAULT;
    }
}
