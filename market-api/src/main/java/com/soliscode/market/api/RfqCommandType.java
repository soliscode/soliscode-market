/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Discriminator for RfqCommand subtypes.
public enum RfqCommandType {
    /// Quote request from requester (FIX 35=R).
    QUOTE_REQUEST(1),
    /// Quote from dealer (FIX 35=S).
    QUOTE(2),
    /// Quote cancel from dealer (FIX 35=Z).
    QUOTE_CANCEL(3),
    /// Quote response from requester (FIX 35=AJ).
    QUOTE_RESPONSE(4),
    /// Synthetic timer expiry (no FIX origin).
    TIMER_EXPIRY(5),
    /// T-0303: a dealer declines to quote (FIX 35=AG, QuoteRequestRejectReason 10, Pass).
    DEALER_PASS(6),
    /// T-0303: a session went down: its RFQs as requester end, and its quotes as dealer are
    /// withdrawn when its `rfq-cancel-on-disconnect` is on ([RfqCommand#side] 1).
    SESSION_DOWN(7),
    /// T-0303: a session logged on: as a dealer it is invited to the RFQs opened from now on.
    SESSION_UP(8),
    /// T-0303: an instrument left continuous trading; its open RFQs end ([RfqCommand#side] 1 for a
    /// halt or suspension, 0 for a close or a break).
    INSTRUMENT_CLOSED(9),
    /// T-0303: a QuoteStatusRequest (FIX 35=a).
    STATUS_REQUEST(10),
    /// T-0303: an instrument entered continuous trading; RFQs may open on it again.
    INSTRUMENT_OPEN(11),
    /// ADR 048 (T-0306), ADR 065 (T-0310): the start command, logged at every start (the first
    /// included) before any other command. It carries the run's venue settings and the mode of
    /// `market.rfq.restart.open-rfqs` ([RfqCommand#runSettings]); under END every RFQ still open ends,
    /// "Venue restarted".
    VENUE_RESTARTED(12),
    /// T-0307 (ADR 049): the end of a business date, sent by the end-of-day run after matching's
    /// `EOD_CUT`; the date as `yyyymmdd` in [RfqCommand#quantity]. The engine writes
    /// [RfqEvent#EOD_CUT] to its journal and changes no RFQ. ADR 067 (T-0617, section 6): the sending gateway's
    /// venue command id ([VenueCommandIds]) in [RfqCommand#rfqId], 0 for none (Topology A, the admin process);
    /// RFQ's cluster admits it by its producer's mark (a repeat writes nothing) and the marker carries it.
    EOD_CUT(13),
    /// ADR 065 (T-0310): the requester's gateway answers the engine's risk check
    /// ([RfqEvent#RISK_CHECK]): [RfqCommand#checkId], [RfqCommand#riskVerdict], [RfqCommand#riskText]
    /// and, for a blocked dealer, [RfqCommand#blockedScopeKind] and [RfqCommand#blockedScopeId].
    RISK_ANSWER(14),
    /// ADR 066 (T-0614): made only by the RFQ cluster's service, never sent by a client: a gateway (a producer
    /// of RFQ's cluster) was given a new epoch, and its sessions are cleared. [RfqCommand#sessionId] carries
    /// the producer (a session `s` is on producer `s >>> 16`), [RfqCommand#side] the mode:
    /// [RfqCommand#SESSIONS_CLEARED_END] or [RfqCommand#SESSIONS_CLEARED_REBUILD].
    SESSIONS_CLEARED(15);

    private final int wireValue;

    RfqCommandType(final int wireValueArg) {
        this.wireValue = wireValueArg;
    }

    /// Returns the SBE wire value for this RFQ command type.
    ///
    /// @return the wire value
    public int wireValue() {
        return wireValue;
    }
}
