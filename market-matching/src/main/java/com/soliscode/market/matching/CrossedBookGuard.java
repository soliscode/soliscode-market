/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AuctionResult;
import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.TradingState;

/// T-0213 — what an [InstrumentProcessor] does about a crossed book (F-001 Rule 10).
///
/// Orders that cross may rest while matching is off: an auction call collects them, and so do
/// pre-open and a halt taken during a call. The book must not be crossed while matching is on.
/// Two things keep it so:
///
///   - [#uncrossBeforeMatching]: a transition that switches matching on first uncrosses the book.
///   - [#onBreach]: if a command still ends with the book crossed while matching is on, the
///     engine has cancelled the command's order; if that did not help, the instrument is halted.
///
/// Neither throws. A command is in the command log before it is applied, so an exception would
/// repeat on every replay of the log and stop the venue from starting. Both act only on the
/// command and the book, so a replay reaches the same state and emits the same events.
///
/// Thread safety: stateless; called on the processor's matching thread.
final class CrossedBookGuard {

    private static final Logger LOG = LoggerFactory.getLogger(CrossedBookGuard.class);

    private CrossedBookGuard() {
    }

    /// Uncrosses the book before a transition that switches matching on, if it is crossed. The
    /// crossing orders trade at one price chosen by the instrument's auction strategy, exactly as
    /// in an auction uncross; nothing else about the transition changes.
    ///
    /// @param processor the instrument's processor
    /// @param target the matching state being entered
    /// @return `false` if the book is still crossed, so matching must stay off and the
    ///         transition is refused
    static boolean uncrossBeforeMatching(final InstrumentProcessor processor, final TradingState target) {
        ClobMatchingEngine engine = processor.matchingEngine;
        if (!engine.isCrossed()) {
            return true;
        }
        TradingState from = processor.stateStore().getState();
        LOG.info("Instrument {}: book crossed on entering {} from {} (bestBid={} bestAsk={}); uncrossing first",
                processor.instrumentId, target, from, engine.bids().bestPrice(), engine.asks().bestPrice());
        AuctionResult result = processor.auctionManager().runAuction(
                engine.bids(), engine.asks(), engine.lastTradePx(), false, processor.pegTickSize);
        if (result.hasCrossing()) {
            processor.applyAuctionFills(result);
            processor.emitPriceReference(result.executionPrice(), InstrumentProcessor.PRICE_REFERENCE_AUCTION_UNCROSS);
            processor.emitBookChangedIfNeeded();
        }
        if (engine.isCrossed()) {
            LOG.error("Instrument {}: book still crossed after uncrossing (bestBid={} bestAsk={});"
                    + " transition {} -> {} refused, matching stays off", processor.instrumentId,
                    engine.bids().bestPrice(), engine.asks().bestPrice(), from, target);
            return false;
        }
        return true;
    }

    /// Handles a command that ended with the book crossed while matching was on. The engine has
    /// already cancelled what the command's order left resting. If the book is crossed even so,
    /// the cross was there before the command and matching over it cannot continue: the
    /// instrument is halted. Resuming it uncrosses the book first.
    ///
    /// @param processor the instrument's processor
    /// @param command the command that tripped the check
    static void onBreach(final InstrumentProcessor processor, final MatchingCommand command) {
        ClobMatchingEngine engine = processor.matchingEngine;
        boolean stillCrossed = engine.isCrossed();
        LOG.error("Instrument {}: crossed-book check failed on commandType={} orderId={} (bestBid={} bestAsk={}); {}",
                processor.instrumentId, command.commandType(), command.orderId(),
                engine.bids().bestPrice(), engine.asks().bestPrice(),
                stillCrossed ? "book still crossed, halting the instrument" : "order cancelled, book restored");
        if (stillCrossed) {
            processor.handleStateTransition(TradingState.HALTED, AuctionSubPhase.NONE);
        }
    }
}
