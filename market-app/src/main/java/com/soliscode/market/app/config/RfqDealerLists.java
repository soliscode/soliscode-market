/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.agrona.collections.Int2ObjectHashMap;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.GroupableField;
import com.soliscode.market.api.InstrumentEffectiveConfig;
import com.soliscode.market.api.ResolutionTier;
import com.soliscode.market.api.RfqInstrumentTerms;
import com.soliscode.market.refdata.InstrumentEffectiveConfigResolver;

/// T-0304 (Feature 011 Rule RF-WF; Features 033 and 039): the dealers an RFQ on an instrument is
/// sent to, resolved when each RFQ is requested, so a list changed at runtime takes effect for the next
/// RFQ. ADR 065 (T-0310, section 3): the gateway resolves them and carries them in the QuoteRequest's entry
/// ([com.soliscode.market.api.RfqInstrumentTerms]), as the dealers' CompIDs.
///
/// The list is the first of:
///
/// 1. the instrument's own list (`market.instruments[*].rfq.dealers`, or `rfqDealers` set through
///    `PATCH /admin/instruments/{id}`);
/// 2. the instrument's rows in the `rfq_dealer_allowlist` table, when the venue's configuration is
///    in the database (`market.config.source=JDBC`);
/// 3. its group's list (`market.instrument-groups.groups[*].rfq-dealers`, or the group's
///    `rfqDealers` set through the admin API);
/// 4. otherwise, by `market.rfq.no-dealer-list` (T-0352): `EVERYONE`, the default, every dealer:
///    every session whose RFQ role lets it quote (`DEALER` or `BOTH`) that is logged on
///    ([RfqInstrumentTerms#EVERY_DEALER]); `REJECT`, none: the request is refused
///    ([RfqInstrumentTerms#NO_LIST]).
///
/// An empty list counts as none at every tier.
///
/// Thread safety: called on the order-entry library thread only. Allocates only when an instrument's
/// resolved configuration has changed since its last RFQ.
public final class RfqDealerLists {

    /// An instrument's dealers.
    ///
    /// @param kind [RfqInstrumentTerms#NO_LIST], [RfqInstrumentTerms#EVERY_DEALER] or
    ///     [RfqInstrumentTerms#LISTED]
    /// @param compIds under LISTED, the dealers' CompIDs, sorted; else empty
    public record Dealers(int kind, List<String> compIds) {

        /// Keeps an unmodifiable copy of the CompIDs.
        public Dealers {
            compIds = List.copyOf(compIds);
        }
    }

    private static final Dealers EVERY = new Dealers(RfqInstrumentTerms.EVERY_DEALER, List.of());
    private static final Dealers NONE = new Dealers(RfqInstrumentTerms.NO_LIST, List.of());

    private final InstrumentEffectiveConfigResolver resolver;
    private final Map<Integer, List<String>> databaseLists;
    private final Dealers unlisted;
    /// Per instrument: the resolved configuration its cached list was built from, and the list.
    private final Int2ObjectHashMap<Cached> cache = new Int2ObjectHashMap<>();

    /// Creates the lists.
    ///
    /// @param resolverArg the instrument → group → venue configuration
    /// @param databaseListsArg the `rfq_dealer_allowlist` lists by instrument, as CompIDs; empty unless the
    ///     configuration is in the database
    /// @param noDealerListArg what an instrument naming no list gets (`market.rfq.no-dealer-list`);
    ///     null means EVERYONE
    public RfqDealerLists(final InstrumentEffectiveConfigResolver resolverArg,
                          final Map<Integer, List<String>> databaseListsArg,
                          final RfqProperties.@Nullable NoDealerList noDealerListArg) {
        this.resolver = resolverArg;
        this.databaseLists = databaseListsArg;
        this.unlisted = noDealerListArg == RfqProperties.NoDealerList.REJECT ? NONE : EVERY;
    }

    /// The instrument's dealers, as resolved now.
    ///
    /// @param instrumentId the instrument
    /// @return its dealers
    // The resolver replaces an instrument's configuration with a new object whenever it changes, so
    // identity says whether the cached list is current, without comparing the lists.
    @SuppressWarnings("ReferenceEquality")
    public Dealers dealersFor(final int instrumentId) {
        InstrumentEffectiveConfig ec = resolver.effective(instrumentId);
        if (ec == null) {
            return unlisted; // an instrument the resolver does not know
        }
        Cached cached = cache.get(instrumentId);
        if (cached != null && cached.source == ec) {
            return cached.dealers;
        }
        Dealers dealers = resolve(instrumentId, ec);
        cache.put(instrumentId, new Cached(ec, dealers));
        return dealers;
    }

    private Dealers resolve(final int instrumentId, final InstrumentEffectiveConfig ec) {
        Set<String> compIds = ec.rfqDealers();
        boolean own = ec.sourceTier().get(GroupableField.RFQ_DEALERS) == ResolutionTier.INSTRUMENT;
        if (own && !compIds.isEmpty()) {
            return listed(compIds);
        }
        List<String> fromDatabase = databaseLists.get(instrumentId);
        if (fromDatabase != null && !fromDatabase.isEmpty()) {
            return listed(fromDatabase);
        }
        if (compIds.isEmpty()) {
            return unlisted;
        }
        return listed(compIds);
    }

    /// A list of CompIDs, sorted (as the dealer ids were, so that the invitations' order does not depend on
    /// the settings' order).
    ///
    /// @param compIds the dealers' CompIDs
    /// @return the dealers, LISTED
    static Dealers listed(final Collection<String> compIds) {
        return new Dealers(RfqInstrumentTerms.LISTED, compIds.stream().sorted().distinct().toList());
    }

    private static final class Cached {
        private final InstrumentEffectiveConfig source;
        private final Dealers dealers;

        private Cached(final InstrumentEffectiveConfig sourceArg, final Dealers dealersArg) {
            this.source = sourceArg;
            this.dealers = dealersArg;
        }
    }
}
