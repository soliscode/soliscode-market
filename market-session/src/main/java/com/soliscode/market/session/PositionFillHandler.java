package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.EffectiveConfigLookup;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.NotionalBasis;

/// Updates `PositionStore` and `DailyVolumeStore` on every fill
/// event (partial or full).
///
/// Invoked from `SessionResponsePoller.routeToSession` on the single
/// response-poller thread, after the event has been routed to the owning
/// `SessionHandler`. This placement matches the
/// `ExposureReleaseHandler` and `TradePairingCoordinator` patterns.
///
/// Unlike `ExposureReleaseHandler` which fires only on terminal
/// events, this handler fires on every fill (ExecType=1 PartialFill and
/// ExecType=2 Fill) because positions and daily volumes accumulate
/// incrementally.
///
/// Thread safety: NOT thread-safe. Called exclusively from the poller thread.
public final class PositionFillHandler {

    private final PositionStore positionStore;
    private final DailyVolumeStore dailyVolumeStore;
    private final OrderContextStore orderContextStore;
    /// T-0289: each instrument's notional basis; `null` counts every instrument per unit, × 1.
    private volatile @Nullable EffectiveConfigLookup notionalBases;

    /// Creates a fill handler wired to the given stores.
    ///
    /// @param positionStoreArg the position store to update
    /// @param dailyVolumeStoreArg the daily volume store to update
    /// @param orderContextStoreArg the order context store for lookups
    public PositionFillHandler(
            final PositionStore positionStoreArg,
            final DailyVolumeStore dailyVolumeStoreArg,
            final OrderContextStore orderContextStoreArg) {
        this.positionStore = positionStoreArg;
        this.dailyVolumeStore = dailyVolumeStoreArg;
        this.orderContextStore = orderContextStoreArg;
    }

    /// T-0289: where each instrument's price basis and contract multiplier come from, for the
    /// daily notional of its fills.
    ///
    /// @param lookup the effective-config lookup
    public void setNotionalBasisLookup(final EffectiveConfigLookup lookup) {
        this.notionalBases = lookup;
    }

    /// Called for every `MatchingEvent` drained from the matching
    /// outbound transport. Only fill events update the stores.
    ///
    /// @param event the matching event to process
    public void onEvent(final MatchingEvent event) {
        int execType = event.execType();
        // ExecType: 1=PartialFill, 2=Fill
        if (execType != 1 && execType != 2) {
            return;
        }

        MutableOrderContext ctx = orderContextStore.get(event.orderId());
        if (ctx == null) {
            return;
        }

        long fillQty = event.fillQuantity();
        int accountId = ctx.accountId();
        int instrumentId = ctx.instrumentId();
        // T-0289: in currency × 10,000 on the instrument's basis; a notional too large to hold
        // saturates the day's total, which then refuses further orders.
        EffectiveConfigLookup bases = notionalBases;
        NotionalBasis basis = bases != null ? bases.notionalBasis(instrumentId) : NotionalBasis.DEFAULT;
        long fillNotional = basis.notional(fillQty, event.fillPrice());
        int side = ctx.side();

        positionStore.onFill(accountId, instrumentId, side, fillQty);
        dailyVolumeStore.onFill(accountId, instrumentId, fillQty, fillNotional);
    }
}
