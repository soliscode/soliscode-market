/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import com.soliscode.market.api.BreachLimit;

/// T-0587 (ADR 059, section 1) — the venue's breach levels: a list for each limit for the whole
/// venue, and a firm's own list for a limit, which replaces the venue's whole (an empty one turns
/// that limit's levels off for the firm). Read at start only.
///
/// Immutable.
public final class BreachLevelLists {

    /// No levels anywhere: off.
    public static final BreachLevelLists OFF = new BreachLevelLists(Map.of(), Map.of());

    private final Map<BreachLimit, BreachLevelList> venue;
    private final Map<Integer, Map<BreachLimit, BreachLevelList>> firms;

    /// Creates the lists.
    ///
    /// @param venueArg the venue's list for each limit; a limit left out has none
    /// @param firmsArg each firm's own lists, by firm id, each for the limits it replaces
    public BreachLevelLists(final Map<BreachLimit, BreachLevelList> venueArg,
            final Map<Integer, Map<BreachLimit, BreachLevelList>> firmsArg) {
        Map<BreachLimit, BreachLevelList> v = new EnumMap<>(BreachLimit.class);
        v.putAll(venueArg);
        this.venue = Map.copyOf(v);
        Map<Integer, Map<BreachLimit, BreachLevelList>> f = new HashMap<>();
        firmsArg.forEach((firm, lists) -> f.put(firm, Map.copyOf(lists)));
        this.firms = Map.copyOf(f);
    }

    /// The list of a firm for a limit: its own if it has one, else the venue's.
    ///
    /// @param firm the firm
    /// @param limit the limit
    /// @return the list; [BreachLevelList#EMPTY] when the limit has no levels for the firm
    public BreachLevelList listFor(final int firm, final BreachLimit limit) {
        Map<BreachLimit, BreachLevelList> own = firms.get(firm);
        if (own != null) {
            BreachLevelList list = own.get(limit);
            if (list != null) {
                return list;
            }
        }
        BreachLevelList list = venue.get(limit);
        return list == null ? BreachLevelList.EMPTY : list;
    }

    /// Whether no list has a level: breach levels are off.
    ///
    /// @return `true` when off
    public boolean isOff() {
        return venue.values().stream().allMatch(BreachLevelList::isEmpty)
                && firms.values().stream().allMatch(m -> m.values().stream().allMatch(BreachLevelList::isEmpty));
    }

    /// Whether the venue has a list with a level for a limit, which applies to every firm without
    /// its own.
    ///
    /// @param limit the limit
    /// @return `true` if so
    public boolean venueHasLevels(final BreachLimit limit) {
        BreachLevelList list = venue.get(limit);
        return list != null && !list.isEmpty();
    }

    /// The firms with a list of their own.
    ///
    /// @return the firm ids
    public Set<Integer> firmsWithOwnLists() {
        return firms.keySet();
    }

    @Override
    public String toString() {
        return "venue " + venue + ", firms " + firms;
    }
}
