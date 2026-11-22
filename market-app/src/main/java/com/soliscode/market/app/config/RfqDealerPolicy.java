/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Map;

import org.agrona.collections.Int2IntHashMap;
import org.agrona.collections.IntHashSet;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.InstrumentEffectiveConfig;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.SessionProtocol;
import com.soliscode.market.refdata.InstrumentEffectiveConfigResolver;
import com.soliscode.market.rfq.DealerPolicy;
import com.soliscode.market.session.SessionRegistry;

/// T-0311 (RQ-11, Feature 011 design "Dealer selection"): the venue's [DealerPolicy], answered from
/// the session registry, the shared CompID → dealer-id map, the firms' relationships and each
/// instrument's resolved configuration (Feature 033).
///
/// - **A dealer's firm** is found the first time the policy meets its dealer id (ids are given out
///   lazily, at a dealer's first logon or when a list naming it is first resolved): its CompID from
///   the shared map, the CompID's firm from the registry. Kept until the registry changes.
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
/// Thread safety: called on the RFQ engine thread only. Allocates only after a change of the
/// registry, or on meeting a dealer id for the first time.
public final class RfqDealerPolicy implements DealerPolicy {

    private static final int UNKNOWN = -1;

    private final SessionRegistry sessions;
    private final Map<String, Integer> dealerIds;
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

    private final Int2IntHashMap firmByDealer = new Int2IntHashMap(UNKNOWN);
    private final IntHashSet dealerFirms = new IntHashSet();
    private long seenVersion = -1L;

    /// Creates the policy, with the venue's default dealer-feedback level (TRADED_AWAY).
    ///
    /// @param sessionsArg the session registry
    /// @param dealerIdsArg the venue's shared CompID → dealer-id map
    /// @param relationshipsArg the firms' relationships
    /// @param resolverArg the instrument → group → venue configuration, when wired
    /// @param venueMinArg `market.rfq.dealers-per-request.min`, for a venue without the resolver
    /// @param venueMaxArg `market.rfq.dealers-per-request.max`, for a venue without the resolver
    /// @param venueWindowType `market.rfq.quote-window.default-type`, for a venue without the resolver
    /// @param venueDisclosureArg `market.rfq.anonymization.strategy`, for a venue without the resolver
    /// @param venueAnonymousMinArg `market.rfq.anonymization.min-dealers`, for a venue without the resolver
    public RfqDealerPolicy(final SessionRegistry sessionsArg, final Map<String, Integer> dealerIdsArg,
                           final RfqDealerRelationships relationshipsArg,
                           final @Nullable InstrumentEffectiveConfigResolver resolverArg,
                           final int venueMinArg, final int venueMaxArg,
                           final @Nullable RfqWindowType venueWindowType,
                           final RfqDisclosure venueDisclosureArg, final int venueAnonymousMinArg) {
        this(sessionsArg, dealerIdsArg, relationshipsArg, resolverArg, venueMinArg, venueMaxArg, venueWindowType,
                venueDisclosureArg, venueAnonymousMinArg, RfqDealerFeedback.TRADED_AWAY);
    }

    /// Creates the policy, invitations carrying the size by default (T-0312).
    ///
    /// @param sessionsArg the session registry
    /// @param dealerIdsArg the venue's shared CompID → dealer-id map
    /// @param relationshipsArg the firms' relationships
    /// @param resolverArg the instrument → group → venue configuration, when wired
    /// @param venueMinArg `market.rfq.dealers-per-request.min`, for a venue without the resolver
    /// @param venueMaxArg `market.rfq.dealers-per-request.max`, for a venue without the resolver
    /// @param venueWindowType `market.rfq.quote-window.default-type`, for a venue without the resolver
    /// @param venueDisclosureArg `market.rfq.anonymization.strategy`, for a venue without the resolver
    /// @param venueAnonymousMinArg `market.rfq.anonymization.min-dealers`, for a venue without the resolver
    /// @param venueFeedbackArg `market.rfq.dealer-feedback`, for a venue without the resolver
    public RfqDealerPolicy(final SessionRegistry sessionsArg, final Map<String, Integer> dealerIdsArg,
                           final RfqDealerRelationships relationshipsArg,
                           final @Nullable InstrumentEffectiveConfigResolver resolverArg,
                           final int venueMinArg, final int venueMaxArg,
                           final @Nullable RfqWindowType venueWindowType,
                           final RfqDisclosure venueDisclosureArg, final int venueAnonymousMinArg,
                           final RfqDealerFeedback venueFeedbackArg) {
        this(sessionsArg, dealerIdsArg, relationshipsArg, resolverArg, venueMinArg, venueMaxArg, venueWindowType,
                venueDisclosureArg, venueAnonymousMinArg, venueFeedbackArg, true);
    }

    /// Creates the policy, with no minimum quote size by default (T-0358).
    ///
    /// @param sessionsArg the session registry
    /// @param dealerIdsArg the venue's shared CompID → dealer-id map
    /// @param relationshipsArg the firms' relationships
    /// @param resolverArg the instrument → group → venue configuration, when wired
    /// @param venueMinArg `market.rfq.dealers-per-request.min`, for a venue without the resolver
    /// @param venueMaxArg `market.rfq.dealers-per-request.max`, for a venue without the resolver
    /// @param venueWindowType `market.rfq.quote-window.default-type`, for a venue without the resolver
    /// @param venueDisclosureArg `market.rfq.anonymization.strategy`, for a venue without the resolver
    /// @param venueAnonymousMinArg `market.rfq.anonymization.min-dealers`, for a venue without the resolver
    /// @param venueFeedbackArg `market.rfq.dealer-feedback`, for a venue without the resolver
    /// @param venueShowsSizeArg `market.rfq.show-size-to-dealers`, for a venue without the resolver
    public RfqDealerPolicy(final SessionRegistry sessionsArg, final Map<String, Integer> dealerIdsArg,
                           final RfqDealerRelationships relationshipsArg,
                           final @Nullable InstrumentEffectiveConfigResolver resolverArg,
                           final int venueMinArg, final int venueMaxArg,
                           final @Nullable RfqWindowType venueWindowType,
                           final RfqDisclosure venueDisclosureArg, final int venueAnonymousMinArg,
                           final RfqDealerFeedback venueFeedbackArg, final boolean venueShowsSizeArg) {
        this(sessionsArg, dealerIdsArg, relationshipsArg, resolverArg, venueMinArg, venueMaxArg, venueWindowType,
                venueDisclosureArg, venueAnonymousMinArg, venueFeedbackArg, venueShowsSizeArg, 0L);
    }

    /// Creates the policy, quotes staying good past quoting's close by default (T-0361).
    ///
    /// @param sessionsArg the session registry
    /// @param dealerIdsArg the venue's shared CompID → dealer-id map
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
    public RfqDealerPolicy(final SessionRegistry sessionsArg, final Map<String, Integer> dealerIdsArg,
                           final RfqDealerRelationships relationshipsArg,
                           final @Nullable InstrumentEffectiveConfigResolver resolverArg,
                           final int venueMinArg, final int venueMaxArg,
                           final @Nullable RfqWindowType venueWindowType,
                           final RfqDisclosure venueDisclosureArg, final int venueAnonymousMinArg,
                           final RfqDealerFeedback venueFeedbackArg, final boolean venueShowsSizeArg,
                           final long venueMinQuoteSizeArg) {
        this(sessionsArg, dealerIdsArg, relationshipsArg, resolverArg, venueMinArg, venueMaxArg, venueWindowType,
                venueDisclosureArg, venueAnonymousMinArg, venueFeedbackArg, venueShowsSizeArg, venueMinQuoteSizeArg,
                RfqQuoteLife.PAST_CLOSE);
    }

    /// Creates the policy.
    ///
    /// @param sessionsArg the session registry
    /// @param dealerIdsArg the venue's shared CompID → dealer-id map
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
    public RfqDealerPolicy(final SessionRegistry sessionsArg, final Map<String, Integer> dealerIdsArg,
                           final RfqDealerRelationships relationshipsArg,
                           final @Nullable InstrumentEffectiveConfigResolver resolverArg,
                           final int venueMinArg, final int venueMaxArg,
                           final @Nullable RfqWindowType venueWindowType,
                           final RfqDisclosure venueDisclosureArg, final int venueAnonymousMinArg,
                           final RfqDealerFeedback venueFeedbackArg, final boolean venueShowsSizeArg,
                           final long venueMinQuoteSizeArg, final RfqQuoteLife venueQuoteLifeArg) {
        this.sessions = sessionsArg;
        this.dealerIds = dealerIdsArg;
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

    @Override
    public int firmOf(final int dealerId) {
        refresh();
        int firm = firmByDealer.get(dealerId);
        if (firm != UNKNOWN) {
            return firm;
        }
        firm = NO_FIRM;
        for (final Map.Entry<String, Integer> e : dealerIds.entrySet()) {
            if (e.getValue() == dealerId) {
                SessionRegistry.SessionInfo info = sessions.findByTargetCompId(e.getKey());
                firm = info != null ? info.firmId() : NO_FIRM;
                break;
            }
        }
        firmByDealer.put(dealerId, firm);
        return firm;
    }

    @Override
    public boolean isDealerFirm(final int firmId) {
        refresh();
        return firmId > 0 && dealerFirms.contains(firmId);
    }

    @Override
    public boolean mayAsk(final int requesterFirmId, final int dealerFirmId) {
        return relationships.mayAsk(requesterFirmId, dealerFirmId);
    }

    @Override
    public int minDealers(final int instrumentId) {
        InstrumentEffectiveConfig ec = effective(instrumentId);
        return ec != null ? ec.rfqDealersPerRequestMin() : venueMin;
    }

    @Override
    public int maxDealers(final int instrumentId) {
        InstrumentEffectiveConfig ec = effective(instrumentId);
        return ec != null ? ec.rfqDealersPerRequestMax() : venueMax;
    }

    @Override
    public boolean singleDealerWindow(final int instrumentId) {
        InstrumentEffectiveConfig ec = effective(instrumentId);
        return ec != null ? ec.rfqQuoteWindowType() == RfqWindowType.FIRST_RESPONSE : venueSingleDealer;
    }

    @Override
    public RfqDisclosure disclosure(final int instrumentId) {
        InstrumentEffectiveConfig ec = effective(instrumentId);
        return ec != null ? ec.rfqDisclosure() : venueDisclosure;
    }

    @Override
    public int anonymousMinDealers(final int instrumentId) {
        InstrumentEffectiveConfig ec = effective(instrumentId);
        return ec != null ? ec.rfqAnonymousMinDealers() : venueAnonymousMin;
    }

    @Override
    public RfqDealerFeedback dealerFeedback(final int instrumentId) {
        InstrumentEffectiveConfig ec = effective(instrumentId);
        return ec != null ? ec.rfqDealerFeedback() : venueFeedback;
    }

    @Override
    public boolean showsSize(final int instrumentId) {
        InstrumentEffectiveConfig ec = effective(instrumentId);
        return ec != null ? ec.rfqShowSizeToDealers() : venueShowsSize;
    }

    @Override
    public long minQuoteSize(final int instrumentId) {
        InstrumentEffectiveConfig ec = effective(instrumentId);
        return ec != null ? ec.rfqMinQuoteSize() : venueMinQuoteSize;
    }

    @Override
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
        firmByDealer.clear();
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
