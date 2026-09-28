package com.soliscode.market.api;

/// Discriminator for MatchingEvent subtypes. The byte-0 field in the MatchingEvent SBE payload
/// is named `eventType`. The SBE message envelope uses a separate `templateId` value;
/// `eventType` is the payload-level discriminator used by application code.
public enum EventType {
    /// Execution report (new, fill, cancel, reject, replace, expire).
    EXEC_REPORT(1),
    /// Book-changed depth snapshot for market data.
    BOOK_CHANGED(2),
    /// Price reference update (e.g. auction reference price).
    PRICE_REFERENCE(3),
    /// Bust or correction event (Feature 022).
    BUST_CORRECTION(4),
    /// Instrument or market phase transition notification (Feature 016).
    PHASE_CHANGE(5),
    /// Acknowledgement from matching layer after kill switch (Feature 020).
    KILL_SWITCH_ACK(6);

    private final int wireValue;

    EventType(final int wireValueArg) {
        this.wireValue = wireValueArg;
    }

    /// Returns the SBE wire value for this event type.
    ///
    /// @return the wire value
    public int wireValue() {
        return wireValue;
    }

    /// Returns whether an event-log / matching-event `eventType` is an execution report: an order
    /// ack, fill, cancel, reject, replace, expire, bust or correction (T-0190). Readers that act on
    /// orders (session catch-up, audit) must skip every other type — `PHASE_CHANGE`,
    /// `KILL_SWITCH_ACK`, `PRICE_REFERENCE`, the recovery fence — whose `orderId` / `execType`
    /// fields carry other data. `0` is accepted as an unset legacy value.
    ///
    /// @param eventType the event's type discriminator
    /// @return `true` for execution reports
    public static boolean isExecutionReport(final int eventType) {
        return eventType == EXEC_REPORT.wireValue || eventType == 0;
    }
}
