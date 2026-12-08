/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.List;
import java.util.Objects;

/// ADR 065 (T-0310): the facts about an instrument that an RFQ opens under, resolved by the gateway
/// (instrument, then group, then venue) when it sends the QuoteRequest, and carried in its command-log
/// entry ([RfqCommand#instrumentTerms], [RfqCommand#lineInstrumentTerms]), so that the engine reads no
/// resolver and a replay opens the RFQ as it was opened.
///
/// @param disclosure the disclosure model (`market.rfq.anonymization.strategy`, T-0313)
/// @param dealerFeedback what a dealer is told of the outcome (`market.rfq.dealer-feedback`, T-0314)
/// @param showsSize whether invitations carry the size (`market.rfq.show-size-to-dealers`, T-0312)
/// @param minQuoteSize the smallest size a quote may show, 0 for none (`market.rfq.min-quote-size`, T-0358)
/// @param quoteLife whether a quote stays good past quoting's close (`market.rfq.quote-life`, T-0361)
/// @param maxDealers the most dealers a request may ask (`market.rfq.dealers-per-request.max`)
/// @param minDealers the fewest dealers a request must reach (`market.rfq.dealers-per-request.min`)
/// @param anonymousMinDealers the fewest dealers an anonymous RFQ needs
///     (`market.rfq.anonymization.min-dealers`)
/// @param singleDealerWindow whether the window closes at the first quote (as the resolver gives it:
///     the window type is FIRST_RESPONSE)
/// @param sealedPresentation whether quotes are presented SEALED (`market.rfq.quote-presentation`)
/// @param windowType the quote window's type (`market.rfq.quote-window.default-type`)
/// @param windowDurationMs the quote window's duration, milliseconds (`market.rfq.quote-window`)
/// @param windowMinDealers the quotes a MIN_DEALER window waits for
/// @param dealerListKind the instrument's dealer list: [#NO_LIST], [#EVERY_DEALER] or [#LISTED]
/// @param dealerCompIds under [#LISTED], the listed dealers' CompIDs, in the list's order; else empty
public record RfqInstrumentTerms(RfqDisclosure disclosure, RfqDealerFeedback dealerFeedback, boolean showsSize,
                                 long minQuoteSize, RfqQuoteLife quoteLife, int maxDealers, int minDealers,
                                 int anonymousMinDealers, boolean singleDealerWindow, boolean sealedPresentation,
                                 RfqWindowType windowType, long windowDurationMs, int windowMinDealers,
                                 int dealerListKind, List<String> dealerCompIds) {

    /// The instrument names no dealer list.
    public static final int NO_LIST = 0;
    /// The instrument is quoted by every dealer logged on.
    public static final int EVERY_DEALER = 1;
    /// The instrument is quoted by the dealers its list names ([#dealerCompIds]).
    public static final int LISTED = 2;

    /// Keeps an unmodifiable copy of the dealers' CompIDs.
    ///
    /// @throws NullPointerException when an enum value or a CompID is `null`
    public RfqInstrumentTerms {
        Objects.requireNonNull(disclosure, "disclosure");
        Objects.requireNonNull(dealerFeedback, "dealerFeedback");
        Objects.requireNonNull(quoteLife, "quoteLife");
        Objects.requireNonNull(windowType, "windowType");
        dealerCompIds = List.copyOf(dealerCompIds);
    }
}
