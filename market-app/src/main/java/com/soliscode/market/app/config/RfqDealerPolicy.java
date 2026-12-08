/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.agrona.collections.IntHashSet;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.InstrumentEffectiveConfig;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.SessionProtocol;
import com.soliscode.market.refdata.InstrumentEffectiveConfigResolver;
import com.soliscode.market.session.SessionRegistry;

/// T-0311 (RQ-11, Feature 011 design "Dealer selection"): the venue's dealer policy, answered from the
/// session registry, the firms' relationships and each instrument's resolved configuration (Feature 033).
/// ADR 065 (T-0310, section 3): the gateway reads it when it sends a QuoteRequest ([RfqGatewayTerms]) and
/// carries what it resolves in the request's entry; the RFQ engine reads no resolver.
///
/// - **A dealer's firm** is its CompID's in the registry.
/// - **The dealer firms** (with a session whose RFQ role lets it quote) are drawn from the registry
///   again whenever its version has moved.
/// - **The bounds and the window type** are the instrument's resolved ones, read when each RFQ
///   opens, so a runtime change applies to the next RFQ.
/// - **The disclosure model and the anonymous minimum** (T-0313, RQ-13) likewise: the instrument's
///   resolved ones, read when each RFQ opens.
/// - **The dealer-feedback level** (T-0314, RQ-14) likewise.
/// - **Size disclosure** (T-0312, RQ-12) likewise.
/// - **The minimum quote size** (T-0358) likewise.
/// - **The quote life** (T-0361) likewise.
///
/// Thread safety: called on the order-entry library thread only. Allocates only after a change of the
/// registry.
public final class RfqDealerPolicy {

    /// The firm of a session with none.
    public static final int NO_FIRM = 0;

    private final SessionRegistry sessions;
    private final RfqDealerRelationships relationships;
    private final @Nullable InstrumentEffectiveConfigResolver resolver;
    private final int venueMin;
    private final int venueMax;
    private final boolean venueSingleDealer;
    private final RfqDisclosure venueDisclosure;
    private final int venueAnonymousMin;
    private final RfqDealerFeedback venueFeedback;
    private final boolean venueShowsSize;
    private final long venueMinQuoteSize;
    private final RfqQuoteLife venueQuoteLife;

    private final IntHashSet dealerFirms = new IntHashSet();
    private long seenVersion = -1L;

    /// Creates the policy, with the venue's default dealer-feedback level (TRADED_AWAY).
    ///
    /// @param sessionsArg the session registry
    /// @param relationshipsArg the firms' relationships
    /// @param resolverArg the instrument → group → venue configuration, when wired
    /// @param venueMinArg `market.rfq.dealers-per-request.min`, for a venue without the resolver
    /// @param venueMaxArg `market.rfq.dealers-per-request.max`, for a venue without the resolver
    /// @param venueWindowType `market.rfq.quote-window.default-type`, for a venue without the resolver
    /// @param venueDisclosureArg `market.rfq.anonymization.strategy`, for a venue without the resolver
    /// @param venueAnonymousMinArg `market.rfq.anonymization.min-dealers`, for a venue without the resolver
    public RfqDealerPolicy(final SessionRegistry sessionsArg,
                           final RfqDealerRelationships relationshipsArg,
                           final @Nullable InstrumentEffectiveConfigResolver resolverArg,
                           final int venueMinArg, final int venueMaxArg,
                           final @Nullable RfqWindowType venueWindowType,
                           final RfqDisclosure venueDisclosureArg, final int venueAnonymousMinArg) {
        this(sessionsArg, relationshipsArg, resolverArg, venueMinArg, venueMaxArg, venueWindowType,
                venueDisclosureArg, venueAnonymousMinArg, RfqDealerFeedback.TRADED_AWAY);
    }

    /// Creates the policy, invitations carrying the size by default (T-0312).
    ///
    /// @param sessionsArg the session registry
    /// @param relationshipsArg the firms' relationships
    /// @param resolverArg the instrument → group → venue configuration, when wired
    /// @param venueMinArg `market.rfq.dealers-per-request.min`, for a venue without the resolver
    /// @param venueMaxArg `market.rfq.dealers-per-request.max`, for a venue without the resolver
    /// @param venueWindowType `market.rfq.quote-window.default-type`, for a venue without the resolver
    /// @param venueDisclosureArg `market.rfq.anonymization.strategy`, for a venue without the resolver
    /// @param venueAnonymousMinArg `market.rfq.anonymization.min-dealers`, for a venue without the resolver
    /// @param venueFeedbackArg `market.rfq.dealer-feedback`, for a venue without the resolver
    public RfqDealerPolicy(final SessionRegistry sessionsArg,
                           final RfqDealerRelationships relationshipsArg,
                           final @Nullable InstrumentEffectiveConfigResolver resolverArg,
                           final int venueMinArg, final int venueMaxArg,
                           final @Nullable RfqWindowType venueWindowType,
                           final RfqDisclosure venueDisclosureArg, final int venueAnonymousMinArg,
                           final RfqDealerFeedback venueFeedbackArg) {
        this(sessionsArg, relationshipsArg, resolverArg, venueMinArg, venueMaxArg, venueWindowType,
                venueDisclosureArg, venueAnonymousMinArg, venueFeedbackArg, true);
    }

    /// Creates the policy, with no minimum quote size by default (T-0358).
    ///
    /// @param sessionsArg the session registry
    /// @param relationshipsArg the firms' relationships
    /// @param resolverArg the instrument → group → venue configuration, when wired
    /// @param venueMinArg `market.rfq.dealers-per-request.min`, for a venue without the resolver
    /// @param venueMaxArg `market.rfq.dealers-per-request.max`, for a venue without the resolver
    /// @param venueWindowType `market.rfq.quote-window.default-type`, for a venue without the resolver
    /// @param venueDisclosureArg `market.rfq.anonymization.strategy`, for a venue without the resolver
    /// @param venueAnonymousMinArg `market.rfq.anonymization.min-dealers`, for a venue without the resolver
    /// @param venueFeedbackArg `market.rfq.dealer-feedback`, for a venue without the resolver
    /// @param venueShowsSizeArg `market.rfq.show-size-to-dealers`, for a venue without the resolver
    public RfqDealerPolicy(final SessionRegistry sessionsArg,
                           final RfqDealerRelationships relationshipsArg,
                           final @Nullable InstrumentEffectiveConfigResolver resolverArg,
                           final int venueMinArg, final int venueMaxArg,
                           final @Nullable RfqWindowType venueWindowType,
                           final RfqDisclosure venueDisclosureArg, final int venueAnonymousMinArg,
                           final RfqDealerFeedback venueFeedbackArg, final boolean venueShowsSizeArg) {
        this(sessionsArg, relationshipsArg, resolverArg, venueMinArg, venueMaxArg, venueWindowType,
                venueDisclosureArg, venueAnonymousMinArg, venueFeedbackArg, venueShowsSizeArg, 0L);
    }

    /// Creates the policy, quotes staying good past quoting's close by default (T-0361).
    ///
    /// @param sessionsArg the session registry
    /// @param relationshipsArg the firms' relationships
    /// @param resolverArg the instrument → group → venue configuration, when wired
    /// @param venueMinArg `market.rfq.dealers-per-request.min`, for a venue without the resolver
    /// @param venueMaxArg `market.rfq.dealers-per-request.max`, for a venue without the resolver
    /// @param venueWindowType `market.rfq.quote-window.default-type`, for a venue without the resolver
    /// @param venueDisclosureArg `market.rfq.anonymization.strategy`, for a venue without the resolver
    /// @param venueAnonymousMinArg `market.rfq.anonymization.min-dealers`, for a venue without the resolver
    /// @param venueFeedbackArg `market.rfq.dealer-feedback`, for a venue without the resolver
    /// @param venueShowsSizeArg `market.rfq.show-size-to-dealers`, for a venue without the resolver
    /// @param venueMinQuoteSizeArg `market.rfq.min-quote-size`, for a venue without the resolver
    public RfqDealerPolicy(final SessionRegistry sessionsArg,
                           final RfqDealerRelationships relationshipsArg,
                           final @Nullable InstrumentEffectiveConfigResolver resolverArg,
                           final int venueMinArg, final int venueMaxArg,
                           final @Nullable RfqWindowType venueWindowType,
                           final RfqDisclosure venueDisclosureArg, final int venueAnonymousMinArg,
                           final RfqDealerFeedback venueFeedbackArg, final boolean venueShowsSizeArg,
                           final long venueMinQuoteSizeArg) {
        this(sessionsArg, relationshipsArg, resolverArg, venueMinArg, venueMaxArg, venueWindowType,
                venueDisclosureArg, venueAnonymousMinArg, venueFeedbackArg, venueShowsSizeArg, venueMinQuoteSizeArg,
                RfqQuoteLife.PAST_CLOSE);
    }

    /// Creates the policy.
    ///
    /// @param sessionsArg the session registry
    /// @param relationshipsArg the firms' relationships
    /// @param resolverArg the instrument → group → venue configuration, when wired
    /// @param venueMinArg `market.rfq.dealers-per-request.min`, for a venue without the resolver
    /// @param venueMaxArg `market.rfq.dealers-per-request.max`, for a venue without the resolver
    /// @param venueWindowType `market.rfq.quote-window.default-type`, for a venue without the resolver
    /// @param venueDisclosureArg `market.rfq.anonymization.strategy`, for a venue without the resolver
    /// @param venueAnonymousMinArg `market.rfq.anonymization.min-dealers`, for a venue without the resolver
    /// @param venueFeedbackArg `market.rfq.dealer-feedback`, for a venue without the resolver
    /// @param venueShowsSizeArg `market.rfq.show-size-to-dealers`, for a venue without the resolver
    /// @param venueMinQuoteSizeArg `market.rfq.min-quote-size`, for a venue without the resolver
    /// @param venueQuoteLifeArg `market.rfq.quote-life`, for a venue without the resolver
    public RfqDealerPolicy(final SessionRegistry sessionsArg,
                           final RfqDealerRelationships relationshipsArg,
                           final @Nullable InstrumentEffectiveConfigResolver resolverArg,
                           final int venueMinArg, final int venueMaxArg,
                           final @Nullable RfqWindowType venueWindowType,
                           final RfqDisclosure venueDisclosureArg, final int venueAnonymousMinArg,
                           final RfqDealerFeedback venueFeedbackArg, final boolean venueShowsSizeArg,
                           final long venueMinQuoteSizeArg, final RfqQuoteLife venueQuoteLifeArg) {
        this.sessions = sessionsArg;
        this.relationships = relationshipsArg;
        this.resolver = resolverArg;
        this.venueMin = venueMinArg;
        this.venueMax = venueMaxArg;
        this.venueSingleDealer = venueWindowType == RfqWindowType.FIRST_RESPONSE;
        this.venueDisclosure = venueDisclosureArg;
        this.venueAnonymousMin = venueAnonymousMinArg;
        this.venueFeedback = venueFeedbackArg;
        this.venueShowsSize = venueShowsSizeArg;
        this.venueMinQuoteSize = venueMinQuoteSizeArg;
        this.venueQuoteLife = venueQuoteLifeArg;
    }

    /// A session's firm, by its CompID.
    ///
    /// @param compId the session's CompID
    /// @return its firm, or [#NO_FIRM]
    public int firmOf(final String compId) {
        SessionRegistry.SessionInfo info = sessions.findByTargetCompId(compId);
        return info != null ? info.firmId() : NO_FIRM;
    }

    /// Whether a firm is a dealer firm: it has a FIX order-entry session whose RFQ role may quote.
    ///
    /// @param firmId the firm
    /// @return `true` when it deals
    public boolean isDealerFirm(final int firmId) {
        refresh();
        return firmId > 0 && dealerFirms.contains(firmId);
    }

    /// Whether the requester firm may ask the dealer firm (its relationships).
    ///
    /// @param requesterFirmId the requester's firm, 0 for none
    /// @param dealerFirmId the dealer's firm, 0 for none
    /// @return `true` when it may
    public boolean mayAsk(final int requesterFirmId, final int dealerFirmId) {
        return relationships.mayAsk(requesterFirmId, dealerFirmId);
    }

    /// The fewest dealers a request on the instrument must reach.
    ///
    /// @param instrumentId the instrument
    /// @return the value
    public int minDealers(final int instrumentId) {
        InstrumentEffectiveConfig ec = effective(instrumentId);
        return ec != null ? ec.rfqDealersPerRequestMin() : venueMin;
    }

    /// The most dealers a request on the instrument may ask.
    ///
    /// @param instrumentId the instrument
    /// @return the value
    public int maxDealers(final int instrumentId) {
        InstrumentEffectiveConfig ec = effective(instrumentId);
        return ec != null ? ec.rfqDealersPerRequestMax() : venueMax;
    }

    /// Whether the instrument's window closes at the first quote (FIRST_RESPONSE).
    ///
    /// @param instrumentId the instrument
    /// @return the value
    public boolean singleDealerWindow(final int instrumentId) {
        InstrumentEffectiveConfig ec = effective(instrumentId);
        return ec != null ? ec.rfqQuoteWindowType() == RfqWindowType.FIRST_RESPONSE : venueSingleDealer;
    }

    /// The instrument's disclosure model.
    ///
    /// @param instrumentId the instrument
    /// @return the value
    public RfqDisclosure disclosure(final int instrumentId) {
        InstrumentEffectiveConfig ec = effective(instrumentId);
        return ec != null ? ec.rfqDisclosure() : venueDisclosure;
    }

    /// The fewest dealers an anonymous RFQ on the instrument needs.
    ///
    /// @param instrumentId the instrument
    /// @return the value
    public int anonymousMinDealers(final int instrumentId) {
        InstrumentEffectiveConfig ec = effective(instrumentId);
        return ec != null ? ec.rfqAnonymousMinDealers() : venueAnonymousMin;
    }

    /// What a dealer is told of the outcome on the instrument.
    ///
    /// @param instrumentId the instrument
    /// @return the value
    public RfqDealerFeedback dealerFeedback(final int instrumentId) {
        InstrumentEffectiveConfig ec = effective(instrumentId);
        return ec != null ? ec.rfqDealerFeedback() : venueFeedback;
    }

    /// Whether invitations on the instrument carry the size.
    ///
    /// @param instrumentId the instrument
    /// @return the value
    public boolean showsSize(final int instrumentId) {
        InstrumentEffectiveConfig ec = effective(instrumentId);
        return ec != null ? ec.rfqShowSizeToDealers() : venueShowsSize;
    }

    /// The smallest size a quote on the instrument may show, 0 for none.
    ///
    /// @param instrumentId the instrument
    /// @return the value
    public long minQuoteSize(final int instrumentId) {
        InstrumentEffectiveConfig ec = effective(instrumentId);
        return ec != null ? ec.rfqMinQuoteSize() : venueMinQuoteSize;
    }

    /// Whether a quote on the instrument stays good past quoting's close.
    ///
    /// @param instrumentId the instrument
    /// @return the value
    public RfqQuoteLife quoteLife(final int instrumentId) {
        InstrumentEffectiveConfig ec = effective(instrumentId);
        return ec != null ? ec.rfqQuoteLife() : venueQuoteLife;
    }

    private @Nullable InstrumentEffectiveConfig effective(final int instrumentId) {
        return resolver != null ? resolver.effective(instrumentId) : null;
    }

    /// Draws the dealer firms from the registry again, and forgets the dealers' firms, when the
    /// registry has changed since they were drawn.
    private void refresh() {
        long version = sessions.version();
        if (version == seenVersion) {
            return;
        }
        seenVersion = version;
        dealerFirms.clear();
        for (final SessionRegistry.SessionInfo info : sessions.sessions()) {
            // T-0439: a FIXP session cannot quote (the binary schema carries no RFQ, Feature 042 SET-4).
            if (info.firmId() > 0 && info.rfqRole().mayQuote() && info.protocol() == SessionProtocol.FIX
                    && info.sessionType() == SessionRegistry.SessionType.ORDER_ENTRY) {
                dealerFirms.add(info.firmId());
            }
        }
    }
}
