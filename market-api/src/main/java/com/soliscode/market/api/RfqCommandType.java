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
    /// ADR 048 (T-0306): the venue restarted; with `market.rfq.restart.open-rfqs` END every RFQ the
    /// RFQ event journal shows open ends, "Venue restarted". Logged and applied at start-up, before
    /// any other command.
    VENUE_RESTARTED(12),
    /// T-0307 (ADR 049): the end of a business date, sent by the end-of-day run after matching's
    /// `EOD_CUT`; the date as `yyyymmdd` in [RfqCommand#quantity]. The engine writes
    /// [RfqEvent#EOD_CUT] to its journal and changes no RFQ.
    EOD_CUT(13);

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
