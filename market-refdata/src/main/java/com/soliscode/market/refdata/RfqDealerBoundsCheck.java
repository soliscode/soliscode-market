/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.refdata;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentEffectiveConfig;
import com.soliscode.market.api.InstrumentGroup;
import com.soliscode.market.api.InstrumentGroupCatalog;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.refdata.InstrumentEffectiveConfigResolver.InstrumentOverrides;
import com.soliscode.market.refdata.InstrumentEffectiveConfigResolver.VenueDefaultsLookup;

/// The checks on an instrument's RFQ dealers-per-request bounds (T-0311, RQ-11) and its anonymous
/// minimum (T-0313, RQ-13), which every change
/// to an instrument or a group must pass (Feature 033 R-05) and start-up must pass for every
/// instrument.
///
/// An instrument's bounds are refused, whatever its trading mode, when:
/// - its resolved minimum or maximum is below 1;
/// - its resolved minimum is above its resolved maximum;
/// - its resolved maximum is above `market.rfq.max-dealers`;
/// - its resolved window type is `FIRST_RESPONSE` and its resolved minimum is above 1, since
///   Rule W-4 allows one dealer firm under that window and no request could be taken;
/// - its resolved anonymous minimum (T-0313, `anonymization.min-dealers`) is below 1 or above
///   `market.rfq.max-dealers`, since no request could reach it;
/// - its resolved disclosure model is `ANONYMOUS`, its anonymous minimum is above 1 and its window
///   type is `FIRST_RESPONSE`, for the same reason as the minimum under Rule W-4.
///
/// A change of the disclosure model is checked like any other, since it can expose a minimum.
///
/// The wiring builds one with the live instruments, the group catalog, the venue tier and
/// `max-dealers`, and gives it to `InMemoryInstrumentService` and
/// `InMemoryInstrumentGroupService`, whose ingress validation calls it with the state a change
/// would leave. It has no Spring dependency.
public final class RfqDealerBoundsCheck {

    private final Supplier<? extends Collection<Instrument>> instruments;
    private final InstrumentGroupCatalog groups;
    private final VenueDefaultsLookup venueDefaults;
    private final int maxDealers;

    /// Creates the check.
    ///
    /// @param instrumentsArg   the venue's instruments, read at each check
    /// @param groupsArg        the registered groups
    /// @param venueDefaultsArg the venue tier of resolution
    /// @param maxDealersArg    `market.rfq.max-dealers`, the venue's capacity
    public RfqDealerBoundsCheck(final Supplier<? extends Collection<Instrument>> instrumentsArg,
                                final InstrumentGroupCatalog groupsArg,
                                final VenueDefaultsLookup venueDefaultsArg,
                                final int maxDealersArg) {
        this.instruments = instrumentsArg;
        this.groups = groupsArg;
        this.venueDefaults = venueDefaultsArg;
        this.maxDealers = maxDealersArg;
    }

    /// `market.rfq.max-dealers`, as given at wiring.
    ///
    /// @return the venue's capacity
    public int maxDealers() {
        return maxDealers;
    }

    /// The problem an instrument would have in the given state, under the current groups.
    ///
    /// @param instrument the instrument as the change would leave it
    /// @return the problem, or null when it has none
    public @Nullable String checkInstrument(final Instrument instrument) {
        return problem(instrument, groups.find(instrument.groupId()).orElse(null), venueDefaults, maxDealers);
    }

    /// The first problem an instrument of the given group would have if the group were as given.
    ///
    /// @param groupId the group being changed
    /// @param group   the group as the change would leave it, or null when it is deleted
    /// @return the problem, or null when no instrument of the group has one
    public @Nullable String checkGroup(final String groupId, final @Nullable InstrumentGroup group) {
        for (final Instrument instrument : instruments.get()) {
            if (groupId.equals(instrument.groupId())) {
                String problem = problem(instrument, group, venueDefaults, maxDealers);
                if (problem != null) {
                    return problem;
                }
            }
        }
        return null;
    }

    /// Every instrument's problem in the current state, for start-up.
    ///
    /// @return the problems, one per instrument that has one, in instrument-id order
    public List<String> checkAll() {
        return problems(instruments.get(), groups, venueDefaults, maxDealers);
    }

    /// Every instrument's problem in the given state, for start-up.
    ///
    /// @param instruments   the instruments
    /// @param groups        the registered groups
    /// @param venueDefaults the venue tier of resolution
    /// @param maxDealers    `market.rfq.max-dealers`
    /// @return the problems, one per instrument that has one, in instrument-id order
    public static List<String> problems(final Collection<Instrument> instruments,
                                        final InstrumentGroupCatalog groups,
                                        final VenueDefaultsLookup venueDefaults,
                                        final int maxDealers) {
        List<Instrument> sorted = new ArrayList<>(instruments);
        sorted.sort((a, b) -> Integer.compare(a.id(), b.id()));
        List<String> problems = new ArrayList<>();
        for (final Instrument instrument : sorted) {
            String problem = problem(instrument, groups.find(instrument.groupId()).orElse(null), venueDefaults,
                    maxDealers);
            if (problem != null) {
                problems.add(problem);
            }
        }
        return problems;
    }

    /// The problem one instrument has with the given group.
    ///
    /// @param instrument    the instrument
    /// @param group         its group, or null when none is registered under its group id
    /// @param venueDefaults the venue tier of resolution
    /// @param maxDealers    `market.rfq.max-dealers`
    /// @return the problem, naming the instrument, or null when it has none
    public static @Nullable String problem(final Instrument instrument, final @Nullable InstrumentGroup group,
                                           final VenueDefaultsLookup venueDefaults, final int maxDealers) {
        InstrumentEffectiveConfig ec = InstrumentEffectiveConfigResolver.resolve(instrument.id(),
                InstrumentOverrides.of(instrument), group, venueDefaults);
        int min = ec.rfqDealersPerRequestMin();
        int max = ec.rfqDealersPerRequestMax();
        String who = "Instrument " + instrument.id() + " (" + instrument.symbol() + "): ";
        String perRequest = perRequestProblem(who, min, max, ec.rfqQuoteWindowType(), maxDealers);
        return perRequest != null ? perRequest : anonymousProblem(who, ec, maxDealers);
    }

    /// The problem with an instrument's resolved dealers-per-request bounds, or null.
    private static @Nullable String perRequestProblem(final String who, final int min, final int max,
                                                      final RfqWindowType windowType, final int maxDealers) {
        if (min < 1) {
            return who + "rfq dealers-per-request min must be 1 or more: " + min;
        }
        if (max < 1) {
            return who + "rfq dealers-per-request max must be 1 or more: " + max;
        }
        if (min > max) {
            return who + "rfq dealers-per-request min " + min + " is above its max " + max;
        }
        if (max > maxDealers) {
            return who + "rfq dealers-per-request max " + max + " is above market.rfq.max-dealers ("
                    + maxDealers + ")";
        }
        if (windowType == RfqWindowType.FIRST_RESPONSE && min > 1) {
            return who + "rfq dealers-per-request min " + min
                    + " with a FIRST_RESPONSE window: Rule W-4 allows one dealer";
        }
        return null;
    }

    /// The problem with an instrument's resolved anonymization minimum, or null.
    private static @Nullable String anonymousProblem(final String who, final InstrumentEffectiveConfig ec,
                                                     final int maxDealers) {
        int anonymousMin = ec.rfqAnonymousMinDealers();
        if (anonymousMin < 1) {
            return who + "rfq anonymization min-dealers must be 1 or more: " + anonymousMin;
        }
        if (anonymousMin > maxDealers) {
            return who + "rfq anonymization min-dealers " + anonymousMin + " is above market.rfq.max-dealers ("
                    + maxDealers + ")";
        }
        if (ec.rfqDisclosure() == RfqDisclosure.ANONYMOUS && anonymousMin > 1
                && ec.rfqQuoteWindowType() == RfqWindowType.FIRST_RESPONSE) {
            return who + "rfq anonymization min-dealers " + anonymousMin
                    + " for an ANONYMOUS model with a FIRST_RESPONSE window: Rule W-4 allows one dealer";
        }
        return null;
    }
}
