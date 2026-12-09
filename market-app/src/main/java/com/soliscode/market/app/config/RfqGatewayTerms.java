/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.util.function.IntFunction;
import java.util.function.IntPredicate;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.GroupableField;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.RfqInstrumentTerms;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.refdata.InstrumentEffectiveConfigResolver;
import com.soliscode.market.session.RfqEntryTerms;

/// ADR 065 (T-0310, section 3): the facts an RFQ opens under, as the gateway resolves them when it sends a
/// QuoteRequest, from the venue's reference data: the instrument's values ([RfqDealerPolicy], instrument →
/// group → venue), its quote window (`market.rfq.quote-window`, or the instrument's resolved window type,
/// duration and minimum quotes), its presentation, its dealer list ([RfqDealerLists], or the lists loaded at
/// start-up), whether a firm deals, a dealer's firm, and the requester firm's relationships
/// ([RfqDealerRelationships]), and (ADR 067, section 10) the instrument's notional basis, which the engine writes
/// into the RFQ's trade. The RFQ engine reads no resolver: it decides from what the entry carries.
///
/// Thread safety: called on the order-entry library thread.
public final class RfqGatewayTerms implements RfqEntryTerms {

    private final RfqDealerPolicy policy;
    private final RfqDealerRelationships relationships;
    private final IntFunction<RfqDealerLists.Dealers> dealers;
    private final @Nullable InstrumentEffectiveConfigResolver resolver;
    private final RfqProperties.QuoteWindow venueWindow;
    private final IntPredicate sealed;

    /// Creates the terms.
    ///
    /// @param policyArg the instruments' values, a firm's dealing and a dealer's firm
    /// @param relationshipsArg the firms' dealer relationships
    /// @param dealersArg an instrument's dealers
    /// @param resolverArg the instrument → group → venue configuration, when wired
    /// @param venueWindowArg `market.rfq.quote-window`, for a venue without the resolver and the defaults
    /// @param sealedArg whether an instrument's quotes are presented SEALED
    public RfqGatewayTerms(final RfqDealerPolicy policyArg, final RfqDealerRelationships relationshipsArg,
                           final IntFunction<RfqDealerLists.Dealers> dealersArg,
                           final @Nullable InstrumentEffectiveConfigResolver resolverArg,
                           final RfqProperties.QuoteWindow venueWindowArg, final IntPredicate sealedArg) {
        this.policy = policyArg;
        this.relationships = relationshipsArg;
        this.dealers = dealersArg;
        this.resolver = resolverArg;
        this.venueWindow = venueWindowArg;
        this.sealed = sealedArg;
    }

    @Override
    public RfqInstrumentTerms terms(final int instrumentId) {
        RfqWindowType type = windowType(instrumentId);
        long seconds = windowSeconds(instrumentId);
        RfqDealerLists.Dealers listed = dealers.apply(instrumentId);
        return new RfqInstrumentTerms(policy.disclosure(instrumentId), policy.dealerFeedback(instrumentId),
                policy.showsSize(instrumentId), policy.minQuoteSize(instrumentId), policy.quoteLife(instrumentId),
                policy.maxDealers(instrumentId), policy.minDealers(instrumentId),
                policy.anonymousMinDealers(instrumentId), policy.singleDealerWindow(instrumentId),
                sealed.test(instrumentId), type,
                // T-0303 (Rule W-3): the requester closes the window by acting; the engine's cap bounds it.
                type == RfqWindowType.REQUESTER_CLOSE ? 0L : seconds * 1000L,
                type == RfqWindowType.MIN_DEALER ? windowMinDealers(instrumentId) : 1,
                listed.kind(), listed.compIds(), notionalBasis(instrumentId));
    }

    /// ADR 067 (T-0617, section 10): the instrument's notional basis, from the same lookup the gateway counts its
    /// fills on (the effective-config resolver's `notionalBasis`); the default basis without the resolver.
    private NotionalBasis notionalBasis(final int instrumentId) {
        InstrumentEffectiveConfigResolver r = resolver;
        return r != null ? r.notionalBasis(instrumentId) : NotionalBasis.DEFAULT;
    }

    @Override
    public boolean isDealerFirm(final int firmId) {
        return policy.isDealerFirm(firmId);
    }

    @Override
    public int firmOf(final String compId) {
        return policy.firmOf(compId);
    }

    @Override
    public int @Nullable [] allowedDealerFirms(final int requesterFirmId) {
        return relationships.allowed(requesterFirmId);
    }

    /// The instrument's window type: its resolved one (TIMER when it has none), else the venue's.
    private RfqWindowType windowType(final int instrumentId) {
        InstrumentEffectiveConfigResolver r = resolver;
        if (r == null) {
            return RfqConfiguration.venueWindowType(venueWindow);
        }
        RfqWindowType type = r.effectiveValue(instrumentId, GroupableField.RFQ_QUOTE_WINDOW_TYPE);
        return type != null ? type : RfqWindowType.TIMER;
    }

    /// The instrument's window, in seconds: its resolved one, else the venue's.
    private long windowSeconds(final int instrumentId) {
        InstrumentEffectiveConfigResolver r = resolver;
        Duration d = r != null ? r.effectiveValue(instrumentId, GroupableField.RFQ_QUOTE_WINDOW) : null;
        return d != null && d.toSeconds() > 0 ? d.toSeconds() : venueWindow.timerSeconds();
    }

    /// The quotes a MIN_DEALER window waits for: the instrument's resolved minimum (1 when it has none),
    /// else the venue's.
    private int windowMinDealers(final int instrumentId) {
        InstrumentEffectiveConfigResolver r = resolver;
        if (r == null) {
            return venueWindow.minDealers();
        }
        Integer resolved = r.effectiveValue(instrumentId, GroupableField.RFQ_MIN_DEALERS);
        return resolved != null && resolved > 0 ? resolved : 1;
    }
}
