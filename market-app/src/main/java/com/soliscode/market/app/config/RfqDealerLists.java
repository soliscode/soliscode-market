/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;

import org.agrona.collections.Int2ObjectHashMap;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.GroupableField;
import com.soliscode.market.api.InstrumentEffectiveConfig;
import com.soliscode.market.api.ResolutionTier;
import com.soliscode.market.refdata.InstrumentEffectiveConfigResolver;
import com.soliscode.market.rfq.DealerRouter;
import com.soliscode.market.session.DealerListLoader;

/// T-0304 (Feature 011 Rule RF-WF; Features 033 and 039): the dealers an RFQ on an instrument is
/// sent to, resolved when each RFQ opens, so a list changed at runtime takes effect for the next
/// RFQ.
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
///    ([DealerRouter#EVERY_DEALER]); `REJECT`, none: the request is refused
///    ([DealerRouter#NO_DEALER_LIST]).
///
/// An empty list counts as none at every tier. The CompIDs are turned into the dealer ids the engine knows
/// dealers by ([DealerListLoader#dealerIdFor]).
///
/// Thread safety: called on the RFQ engine thread only. Allocates only when an instrument's
/// resolved configuration has changed since its last RFQ.
public final class RfqDealerLists implements DealerRouter.Resolver {

    private final InstrumentEffectiveConfigResolver resolver;
    private final Map<Integer, int[]> databaseLists;
    private final Map<String, Integer> dealerIds;
    private final int[] unlisted;
    /// Per instrument: the resolved configuration its cached list was built from, and the list.
    private final Int2ObjectHashMap<Cached> cache = new Int2ObjectHashMap<>();

    /// Creates the lists.
    ///
    /// @param resolverArg the instrument → group → venue configuration
    /// @param databaseListsArg the `rfq_dealer_allowlist` lists by instrument, as dealer ids; empty
    ///     unless the configuration is in the database
    /// @param dealerIdsArg the venue's shared CompID-to-dealer-id map
    /// @param noDealerListArg what an instrument naming no list gets (`market.rfq.no-dealer-list`);
    ///     null means EVERYONE
    public RfqDealerLists(final InstrumentEffectiveConfigResolver resolverArg,
                          final Map<Integer, int[]> databaseListsArg,
                          final Map<String, Integer> dealerIdsArg,
                          final RfqProperties.@Nullable NoDealerList noDealerListArg) {
        this.resolver = resolverArg;
        this.databaseLists = databaseListsArg;
        this.dealerIds = dealerIdsArg;
        this.unlisted = noDealerListArg == RfqProperties.NoDealerList.REJECT
                ? DealerRouter.NO_DEALER_LIST : DealerRouter.EVERY_DEALER;
    }

    // The resolver replaces an instrument's configuration with a new object whenever it changes, so
    // identity says whether the cached list is current, without comparing the lists.
    @SuppressWarnings("ReferenceEquality")
    @Override
    public int[] dealersFor(final int instrumentId) {
        InstrumentEffectiveConfig ec = resolver.effective(instrumentId);
        Cached cached = cache.get(instrumentId);
        if (cached != null && cached.source == ec) {
            return cached.dealers;
        }
        int[] dealers = resolve(instrumentId, ec);
        cache.put(instrumentId, new Cached(ec, dealers));
        return dealers;
    }

    private int[] resolve(final int instrumentId, final InstrumentEffectiveConfig ec) {
        Set<String> compIds = ec.rfqDealers();
        boolean own = ec.sourceTier().get(GroupableField.RFQ_DEALERS) == ResolutionTier.INSTRUMENT;
        if (own && !compIds.isEmpty()) {
            return idsOf(compIds);
        }
        int[] fromDatabase = databaseLists.get(instrumentId);
        if (fromDatabase != null && fromDatabase.length > 0) {
            return fromDatabase;
        }
        if (compIds.isEmpty()) {
            return unlisted;
        }
        return idsOf(compIds);
    }

    private int[] idsOf(final Set<String> compIds) {
        int[] ids = new int[compIds.size()];
        int i = 0;
        for (final String compId : compIds) {
            ids[i++] = DealerListLoader.dealerIdFor(dealerIds, compId);
        }
        Arrays.sort(ids);
        return ids;
    }

    private static final class Cached {
        private final InstrumentEffectiveConfig source;
        private final int[] dealers;

        private Cached(final InstrumentEffectiveConfig sourceArg, final int[] dealersArg) {
            this.source = sourceArg;
            this.dealers = dealersArg;
        }
    }
}
