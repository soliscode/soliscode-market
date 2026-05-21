package com.soliscode.market.rfq;

import java.util.Map;

/// Resolves eligible dealers for an incoming QuoteRequest.
///
/// Uses per-instrument dealer allowlists (from config) when present.
/// Falls back to all participants with DEALER or BOTH role.
///
/// Thread safety: read-only after construction. Dealer lists are loaded
/// from config at startup and not modified at runtime.
public class DealerRouter {

    private static final int[] EMPTY = new int[0];

    // instrumentId -> array of eligible dealer sessionIds
    private final Map<Integer, int[]> instrumentDealerMap;
    // fallback when no per-instrument list
    private final int[] allDealers;

    /// Creates a router with per-instrument and fallback dealer lists.
    ///
    /// @param instrumentDealerMapArg per-instrument dealer session ID arrays
    /// @param allDealersArg fallback array of all dealer session IDs
    public DealerRouter(final Map<Integer, int[]> instrumentDealerMapArg, final int[] allDealersArg) {
        this.instrumentDealerMap = instrumentDealerMapArg;
        this.allDealers = (allDealersArg != null) ? allDealersArg : EMPTY;
    }

    /// Returns the array of eligible dealer session IDs for the given instrument.
    ///
    /// @param instrumentId the instrument identifier
    /// @return eligible dealer session IDs
    public int[] resolveEligibleDealers(final int instrumentId) {
        int[] perInstrument = instrumentDealerMap.get(instrumentId);
        return (perInstrument != null) ? perInstrument : allDealers;
    }
}
