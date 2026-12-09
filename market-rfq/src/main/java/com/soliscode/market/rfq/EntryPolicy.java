/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.List;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqInstrumentTerms;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqWindowType;

/// ADR 065 (T-0310, section 3): the facts an RFQ opens under, as its QuoteRequest entry carries them (the
/// instrument's terms, the dealer firms' facts, the requester's relationship policy) and as the logons
/// carried the participants' (firm, whether it deals), presented to the processor as a [DealerPolicy] and
/// the instrument's dealers as a [DealerRouter], so that the engine decides and refuses as before and reads
/// no resolver. One instance, set for each request (or line) before it is prepared.
///
/// Thread safety: the RFQ consumer thread only.
final class EntryPolicy implements DealerPolicy {

    /// The terms of an entry that carries none: what an instrument naming nothing gets (every dealer, LIVE,
    /// a TIMER window up to the venue's cap).
    static final RfqInstrumentTerms DEFAULT_TERMS = new RfqInstrumentTerms(RfqDisclosure.ANONYMOUS,
        RfqDealerFeedback.TRADED_AWAY, true, 0L, RfqQuoteLife.PAST_CLOSE, Integer.MAX_VALUE, 1, 1, false, false,
        RfqWindowType.TIMER, 0L, 1, RfqInstrumentTerms.EVERY_DEALER, List.of());

    private final RfqParticipants participants;
    private RfqInstrumentTerms terms = DEFAULT_TERMS;
    private @Nullable RfqCommand entry;
    private int[] listed = new int[16];
    private int listedCount;
    /// The instrument's dealers as [DealerRouter] would give them: the sentinels or [#listed].
    private int[] dealers = DealerRouter.EVERY_DEALER;
    private final DealerRouter router = new DealerRouter(instrumentId -> dealers);

    EntryPolicy(final RfqParticipants participantsArg) {
        this.participants = participantsArg;
    }

    /// Sets the entry and the terms of the request (or line) about to be prepared.
    ///
    /// @param entryArg the QuoteRequest entry
    /// @param termsArg its terms, or the line's; `null` for [#DEFAULT_TERMS]
    void set(final RfqCommand entryArg, final @Nullable RfqInstrumentTerms termsArg) {
        this.entry = entryArg;
        this.terms = termsArg != null ? termsArg : DEFAULT_TERMS;
        dealers = switch (terms.dealerListKind()) {
            case RfqInstrumentTerms.NO_LIST -> DealerRouter.NO_DEALER_LIST;
            case RfqInstrumentTerms.LISTED -> listedDealers(terms.dealerCompIds());
            default -> DealerRouter.EVERY_DEALER;
        };
    }

    /// The terms set.
    ///
    /// @return the terms
    RfqInstrumentTerms terms() {
        return terms;
    }

    /// The instrument's dealers, as the processor asks a [DealerRouter].
    ///
    /// @return the router
    DealerRouter router() {
        return router;
    }

    /// The listed dealers that a logon has numbered, in the list's order; a CompID no logon named cannot be
    /// asked.
    private int[] listedDealers(final List<String> compIds) {
        listedCount = 0;
        for (final String compId : compIds) {
            int participant = participants.numberOf(compId);
            if (participant != 0) {
                if (listedCount == listed.length) {
                    listed = java.util.Arrays.copyOf(listed, listedCount * 2);
                }
                listed[listedCount++] = participant;
            }
        }
        return java.util.Arrays.copyOf(listed, listedCount);
    }

    private RfqCommand entry() {
        RfqCommand e = entry;
        if (e == null) {
            throw new IllegalStateException("No entry set");
        }
        return e;
    }

    @Override
    public int firmOf(final int dealerId) {
        return participants.factsOf(dealerId).firmId();
    }

    @Override
    public boolean isDealerFirm(final int firmId) {
        RfqCommand e = entry();
        for (int i = 0; i < e.dealerFirmCount(); i++) {
            if (e.dealerFirmId(i) == firmId) {
                return e.dealerFirmDeals(i);
            }
        }
        return e.dealerFirmCount() == 0 && anyDealerOf(firmId);
    }

    /// An entry without dealer-firm facts: whether a numbered participant of the firm deals.
    private boolean anyDealerOf(final int firmId) {
        for (int p = 1; p <= participants.count(); p++) {
            RfqParticipants.Facts f = participants.factsOf(p);
            if (f.firmId() == firmId && f.deals()) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean mayAsk(final int requesterFirmId, final int dealerFirmId) {
        RfqCommand e = entry();
        for (int i = 0; i < e.dealerFirmCount(); i++) {
            if (e.dealerFirmId(i) == dealerFirmId) {
                return e.dealerFirmMayBeAsked(i);
            }
        }
        if (!e.relationshipsRestricted()) {
            return true;
        }
        for (int i = 0; i < e.allowedDealerFirmCount(); i++) {
            if (e.allowedDealerFirm(i) == dealerFirmId) {
                return true;
            }
        }
        return false;
    }

    @Override
    public int minDealers(final int instrumentId) {
        return terms.minDealers();
    }

    @Override
    public int maxDealers(final int instrumentId) {
        return terms.maxDealers();
    }

    @Override
    public boolean singleDealerWindow(final int instrumentId) {
        return terms.singleDealerWindow();
    }

    @Override
    public RfqDisclosure disclosure(final int instrumentId) {
        return terms.disclosure();
    }

    @Override
    public int anonymousMinDealers(final int instrumentId) {
        return terms.anonymousMinDealers();
    }

    @Override
    public RfqDealerFeedback dealerFeedback(final int instrumentId) {
        return terms.dealerFeedback();
    }

    @Override
    public boolean showsSize(final int instrumentId) {
        return terms.showsSize();
    }

    @Override
    public long minQuoteSize(final int instrumentId) {
        return terms.minQuoteSize();
    }

    @Override
    public RfqQuoteLife quoteLife(final int instrumentId) {
        return terms.quoteLife();
    }

    @Override
    public RfqWindowType windowType(final int instrumentId) {
        return terms.windowType();
    }

    @Override
    public long windowDurationMs(final int instrumentId) {
        return terms.windowDurationMs();
    }

    @Override
    public int windowMinDealers(final int instrumentId) {
        return terms.windowMinDealers();
    }

    @Override
    public boolean sealedPresentation(final int instrumentId) {
        return terms.sealedPresentation();
    }

    @Override
    public NotionalBasis notionalBasis(final int instrumentId) {
        return terms.notionalBasis();
    }
}
