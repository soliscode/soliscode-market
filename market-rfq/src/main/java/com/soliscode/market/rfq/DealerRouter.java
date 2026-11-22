/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.Map;

import org.jspecify.annotations.Nullable;

/// Resolves eligible dealers for an incoming QuoteRequest.
///
/// Two forms:
///
/// - **Fixed** ([#DealerRouter(Map, int[])]): per-instrument dealer lists built once, with a
///   fallback list for an instrument that has none. Used by tests and by a venue without the
///   effective-config resolver.
/// - **Resolved** ([#DealerRouter(Resolver)], T-0304): asked on every QuoteRequest, so a dealer
///   list changed at runtime (an instrument's, or its group's: Features 033 and 039) takes effect
///   for the next RFQ. The resolver may answer "every dealer" ([#EVERY_DEALER]), which the engine
///   reads as every dealer logged on.
///
/// Thread safety: called on the RFQ engine thread only. A resolver must be safe to call from it.
public class DealerRouter {

    /// T-0304: the answer meaning "every dealer": the instrument, its group and the venue name no
    /// list. The engine invites every dealer logged on.
    public static final int[] EVERY_DEALER = new int[0];

    /// T-0352: the answer meaning "refuse": the instrument, its group and the venue name no list, and
    /// the venue is set to refuse such a request (`market.rfq.no-dealer-list: REJECT`).
    public static final int[] NO_DEALER_LIST = new int[0];

    private static final int[] EMPTY = new int[0];

    /// T-0304: resolves an instrument's dealers when an RFQ opens.
    @FunctionalInterface
    public interface Resolver {
        /// The dealer ids eligible for the instrument, or [#EVERY_DEALER] or [#NO_DEALER_LIST].
        ///
        /// @param instrumentId the instrument identifier
        /// @return the eligible dealer ids, or [#EVERY_DEALER] or [#NO_DEALER_LIST]
        int[] dealersFor(int instrumentId);
    }

    // instrumentId -> array of eligible dealer sessionIds (fixed form)
    private final @Nullable Map<Integer, int[]> instrumentDealerMap;
    // fallback when no per-instrument list (fixed form)
    private final int[] allDealers;
    private final @Nullable Resolver resolver;

    /// Creates a router with per-instrument and fallback dealer lists.
    ///
    /// @param instrumentDealerMapArg per-instrument dealer session ID arrays
    /// @param allDealersArg fallback array of all dealer session IDs
    public DealerRouter(final Map<Integer, int[]> instrumentDealerMapArg, final int[] allDealersArg) {
        this.instrumentDealerMap = instrumentDealerMapArg;
        this.allDealers = (allDealersArg != null) ? allDealersArg : EMPTY;
        this.resolver = null;
    }

    /// T-0304: creates a router that asks `resolverArg` on every QuoteRequest.
    ///
    /// @param resolverArg resolves an instrument's dealers
    public DealerRouter(final Resolver resolverArg) {
        this.instrumentDealerMap = null;
        this.allDealers = EMPTY;
        this.resolver = resolverArg;
    }

    /// Returns the array of eligible dealer session IDs for the given instrument, or
    /// [#EVERY_DEALER] or [#NO_DEALER_LIST] when a resolver names no list.
    ///
    /// @param instrumentId the instrument identifier
    /// @return eligible dealer session IDs
    public int[] resolveEligibleDealers(final int instrumentId) {
        if (resolver != null) {
            return resolver.dealersFor(instrumentId);
        }
        int[] perInstrument = instrumentDealerMap != null ? instrumentDealerMap.get(instrumentId) : null;
        return (perInstrument != null) ? perInstrument : allDealers;
    }

    // Identity is the point: each sentinel is its own empty array, told apart from the other and
    // from an empty list by reference.
    /// Whether a resolver's answer is [#NO_DEALER_LIST].
    ///
    /// @param dealers a resolver's answer
    /// @return `true` for the sentinel itself, not for another empty array
    @SuppressWarnings("ReferenceEquality")
    public static boolean isNoDealerList(final int[] dealers) {
        return dealers == NO_DEALER_LIST;
    }

    /// Whether a resolver's answer is [#EVERY_DEALER].
    ///
    /// @param dealers a resolver's answer
    /// @return `true` for the sentinel itself, not for another empty array
    @SuppressWarnings("ReferenceEquality")
    public static boolean isEveryDealer(final int[] dealers) {
        return dealers == EVERY_DEALER;
    }
}
