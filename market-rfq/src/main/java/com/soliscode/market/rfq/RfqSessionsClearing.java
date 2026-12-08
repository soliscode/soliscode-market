/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.rfq.RfqEndedRecords.Ended;

/// ADR 066 (T-0614, section 5): `SESSIONS_CLEARED`, a producer's sessions cleared when the gateway is given a
/// new epoch, under its own command number.
///
/// - **REBUILD**: the sessions are cleared, their dealers taken off the dealers online and their session
///   numbers forgotten, without the disconnect rules; the RFQs go on.
/// - **END**: at once (nothing waits behind a pending selection): each RFQ whose requester's session was on
///   the producer ends, "Requester disconnected" (Rule DC-1), its requester and every dealer it invited told,
///   its pending risk check resolved as ended (`RISK_RESOLVED`, so a late answer is passed over); each live
///   quote of a dealer whose session was on it is withdrawn (Rule DC-2); a pending check holding such a quote on
///   an RFQ that goes on ends as a refusal of the dealer's leg (`DEALER_BLOCKED`, the blocked scope the dealer's
///   participant, ADR 065 section 6): its waiting effects applied in log order, `AUTO_BEST` going on to its next
///   candidate, a held cut counted down. Then each dealer's withdrawals are done (Rule DC-3) and the sessions
///   cleared.
///
/// Thread safety: the RFQ consumer thread only.
final class RfqSessionsClearing {

    private RfqSessionsClearing() {
    }

    /// Applies `SESSIONS_CLEARED` for a producer.
    ///
    /// @param engine the engine
    /// @param producer the producer
    /// @param mode [RfqCommand#SESSIONS_CLEARED_END] or [RfqCommand#SESSIONS_CLEARED_REBUILD]
    static void apply(final RfqEngine engine, final int producer, final int mode) {
        int[] sessions = engine.participants.sessionsOn(producer);
        if (sessions.length == 0) {
            return;
        }
        if (mode == RfqCommand.SESSIONS_CLEARED_END) {
            Set<Integer> gone = new TreeSet<>();
            for (final int session : sessions) {
                gone.add(engine.participants.participantOf(session));
            }
            end(engine, gone);
        }
        for (final int session : sessions) {
            engine.clearSession(session);
        }
    }

    /// A pending check that holds a gone dealer's quote, on an RFQ that goes on.
    private record Held(RfqProcessor processor, int dealer) { }

    private static void end(final RfqEngine engine, final Set<Integer> gone) {
        List<Held> held = new ArrayList<>();
        engine.forEachLive(processor -> {
            int requester = processor.requesterSessionId();
            if (gone.contains(requester)) {
                engine.endPendingCheck(processor);
                engine.requesterDown(processor, requester);
                return;
            }
            for (final int dealer : gone) {
                if (processor.selection().actsOnHeld(dealer, 0L)) {
                    held.add(new Held(processor, dealer));
                } else {
                    engine.dealerDown(processor, dealer);
                }
            }
        });
        for (final Held h : held) {
            RfqProcessor processor = h.processor();
            if (!engine.isRegistered(processor) || !processor.selection().actsOnHeld(h.dealer(), 0L)) {
                continue;
            }
            QuoteEntry live = processor.quoteCollector().liveQuoteOf(h.dealer());
            if (live != null) {
                engine.remember(h.dealer(), new Ended(processor.rfqId(), live.quoteId(), processor.instrumentId(),
                    true, live.bidPrice(), live.askPrice(), live.statedBidQuantity(), live.statedOfferQuantity(),
                    RfqEngine.DEALER_DISCONNECTED));
            }
            engine.resolve(processor, RfqCommand.RISK_DEALER_BLOCKED, RfqEngine.DEALER_DISCONNECTED,
                RfqCommand.BLOCKED_SCOPE_PARTICIPANT, h.dealer());
        }
        for (final int participant : gone) {
            if (engine.participants.factsOf(participant).deals()) {
                engine.withdrawals.disconnected(participant, 0);
            }
            engine.ended.dropIfEmpty(participant);
        }
    }
}
