/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.function.IntFunction;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.function.ToIntFunction;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.features.ExecInstFlags;

/// T-0307 (Feature 011 RQ-7, ADR 049): what the session layer does with an RFQ trade, once both its
/// legs are read: drop copy (one TradeCaptureReport to both firms' drop-copy sessions, the requester
/// as the aggressor), daily volume and positions (each leg on its own account), and the instrument's
/// RFQ last price (Rule MD-3, the slot stop triggers never read).
///
/// Thread safety: called on the RFQ response poller's thread only.
public final class RfqTradeDownstream implements RfqTradeListener {

    private final PositionFillHandler positions;
    private final LastTradePriceCache lastPrices;
    private final @Nullable DropCopyService dropCopy;
    private final ToIntFunction<@Nullable String> firmOfCompId;
    private final IntFunction<@Nullable String> accountNames;
    private final IntFunction<String> symbols;
    private final LongSupplier clock;
    private volatile LongConsumer settled = tradeId -> { };

    /// Creates the downstream.
    ///
    /// @param positionsArg updates positions and daily volume
    /// @param lastPricesArg the last trade prices
    /// @param dropCopyArg drop copy (T-0606), or `null` when drop copy is off
    /// @param firmOfCompIdArg a participant's firm from its CompID (0 for none, or `null`)
    /// @param accountNamesArg an account's name from the venue's id, `null` when unknown
    /// @param symbolsArg an instrument's symbol
    /// @param clockArg the venue clock's milliseconds, for a leg journaled before T-0307 (no time)
    public RfqTradeDownstream(final PositionFillHandler positionsArg, final LastTradePriceCache lastPricesArg,
                              final @Nullable DropCopyService dropCopyArg,
                              final ToIntFunction<@Nullable String> firmOfCompIdArg,
                              final IntFunction<@Nullable String> accountNamesArg,
                              final IntFunction<String> symbolsArg, final LongSupplier clockArg) {
        this.positions = positionsArg;
        this.lastPrices = lastPricesArg;
        this.dropCopy = dropCopyArg;
        this.firmOfCompId = firmOfCompIdArg;
        this.accountNames = accountNamesArg;
        this.symbols = symbolsArg;
        this.clock = clockArg;
    }

    /// T-0308: told each trade's id once both its legs are in positions and daily volume, so that the
    /// RFQ risk check no longer counts it as in flight ([RfqPreTradeRisk#settled]).
    ///
    /// @param settledArg receives the trade id
    public void setSettled(final LongConsumer settledArg) {
        this.settled = settledArg;
    }

    @Override
    public void onTrade(final RfqTrade trade) {
        RfqEvent requester = trade.requesterLeg();
        RfqEvent dealer = trade.dealerLeg();
        positions.onRfqTrade(requester.accountId(), requester.instrumentId(), requester.side(),
                requester.quantity(), requester.price());
        positions.onRfqTrade(dealer.accountId(), dealer.instrumentId(), dealer.side(), dealer.quantity(),
                dealer.price());
        // T-0308 (design "Trades in flight"): counted now, so no longer in flight.
        settled.accept(requester.tradeId());
        lastPrices.updateRfq(requester.instrumentId(), requester.price());
        DropCopyService copies = dropCopy;
        if (copies != null) {
            copies.onRfqTrade(record(trade), requester.instrumentId());
        }
    }

    /// The trade as drop copy reports it.
    DropCopyTradeRecord record(final RfqTrade trade) {
        RfqEvent requester = trade.requesterLeg();
        RfqEvent dealer = trade.dealerLeg();
        long time = requester.transactTimeMs() != 0L ? requester.transactTimeMs() : clock.getAsLong();
        return new DropCopyTradeRecord(
                /* transType = New */ 0,
                requester.price(),
                requester.quantity(),
                time,
                firmOfCompId.applyAsInt(trade.requesterCompId()),
                firmOfCompId.applyAsInt(trade.dealerCompId()),
                symbols.apply(requester.instrumentId()),
                side(requester, trade.requesterOrderId(), trade.requesterClOrdId()),
                side(dealer, trade.dealerOrderId(), trade.dealerClOrdId()),
                DropCopyTradeRecord.RFQ,
                requester.tradeId(),
                requester.tradeId(),
                // T-0313: the requester's leg names the dealer whenever the RFQ disclosed at the trade.
                requester.counterpartyId() == 0);
    }

    private DropCopyTradeRecord.DropCopySideSnapshot side(final RfqEvent leg, final String orderId,
                                                         final @Nullable String clOrdId) {
        String account = leg.accountId() != 0 ? accountNames.apply(leg.accountId()) : null;
        return new DropCopyTradeRecord.DropCopySideSnapshot(leg.side(), 0L, clOrdId, leg.quantity(), 0L, account,
                ExecInstFlags.NONE, '2', orderId);
    }
}
