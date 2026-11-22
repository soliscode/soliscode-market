/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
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
/// Thread safety: [#onEvent] from the outbound poller's thread, [#onRfqTrade] from the RFQ response
/// poller's (T-0307); each touches only the stores, which take both.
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

    /// T-0307 (Feature 011 RQ-7, ADR 049): one leg of an RFQ trade, which has no order context: the
    /// leg's own account, instrument and side, counted as a fill is (the same notional basis). Called
    /// on the RFQ response poller's thread; the stores take a second writer (copy-on-write maps).
    ///
    /// @param accountId the leg's account, 0 when none
    /// @param instrumentId the instrument
    /// @param side 0 buy, 1 sell
    /// @param quantity the quantity
    /// @param price the price (`PriceScale`)
    public void onRfqTrade(final int accountId, final int instrumentId, final int side, final long quantity,
                           final long price) {
        EffectiveConfigLookup bases = notionalBases;
        NotionalBasis basis = bases != null ? bases.notionalBasis(instrumentId) : NotionalBasis.DEFAULT;
        positionStore.onFill(accountId, instrumentId, side, quantity);
        dailyVolumeStore.onFill(accountId, instrumentId, quantity, basis.notional(quantity, price));
    }
}
