/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.function.IntFunction;
import java.util.function.LongSupplier;
import java.util.function.ToIntFunction;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.features.ExecInstFlags;

/// T-0307 (Feature 011 RQ-7), T-0617 (ADR 067, section 9): an RFQ trade as drop copy reports it, one
/// TradeCaptureReport to both firms' drop-copy sessions, the requester as the aggressor, and its hand-over to
/// [DropCopyService#onRfqTrade] (report id `R` and the trade id). The gateway's [RfqTradeDownstream] and the
/// drop-copy role's reader of RFQ's output both report a trade through it, so that both report it alike.
///
/// Thread safety: one thread (the gateway's RFQ response poller, or the drop-copy role's reader).
public final class RfqDropCopy implements RfqTradeListener {

    private final @Nullable DropCopyService dropCopy;
    private final ToIntFunction<@Nullable String> firmOfCompId;
    private final IntFunction<@Nullable String> accountNames;
    private final IntFunction<String> symbols;
    private final LongSupplier clock;

    /// Creates the reporter.
    ///
    /// @param dropCopyArg drop copy, or `null` when drop copy is off (the record is still built)
    /// @param firmOfCompIdArg a participant's firm from its CompID (0 for none, or `null`)
    /// @param accountNamesArg an account's name from the venue's id, `null` when unknown
    /// @param symbolsArg an instrument's symbol
    /// @param clockArg the venue clock's milliseconds, for a leg journaled before T-0307 (no time)
    public RfqDropCopy(final @Nullable DropCopyService dropCopyArg,
                       final ToIntFunction<@Nullable String> firmOfCompIdArg,
                       final IntFunction<@Nullable String> accountNamesArg,
                       final IntFunction<String> symbolsArg, final LongSupplier clockArg) {
        this.dropCopy = dropCopyArg;
        this.firmOfCompId = firmOfCompIdArg;
        this.accountNames = accountNamesArg;
        this.symbols = symbolsArg;
        this.clock = clockArg;
    }

    @Override
    public void onTrade(final RfqTrade trade) {
        DropCopyService copies = dropCopy;
        if (copies != null) {
            copies.onRfqTrade(record(trade), trade.requesterLeg().instrumentId());
        }
    }

    /// The trade as drop copy reports it: each side's firm from its CompID.
    ///
    /// @param trade the trade
    /// @return the record
    public DropCopyTradeRecord record(final RfqTrade trade) {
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
