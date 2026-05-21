package com.soliscode.market.api;

/// An event from the RFQ engine to the session layer.
///
/// Implementations may be flyweights backed by a buffer or standalone POJOs.
public interface RfqEvent {

    /// Event type discriminator (1=QuoteRequestBroadcast, 2=QuoteStatusUpdate,
    /// 3=QuotePresented, 4=TradeExecuted, 5=RfqCancelled, 6=QuoteExpired).
    ///
    /// @return the event type wire value
    int eventType();

    /// Target session identity for this event.
    ///
    /// @return the target session ID
    int targetSessionId();

    /// Status code (event-type specific).
    ///
    /// @return the status code
    int status();

    /// RFQ session identity.
    ///
    /// @return the RFQ ID
    long rfqId();

    /// Quote identity (where applicable).
    ///
    /// @return the quote ID
    long quoteId();

    /// Integer instrument identifier.
    ///
    /// @return the instrument ID
    int instrumentId();

    /// Side: 0=Buy, 1=Sell.
    ///
    /// @return the side value
    int side();

    /// Price; fixed-point x 10,000.
    ///
    /// @return the price
    long price();

    /// Quantity.
    ///
    /// @return the quantity
    long quantity();
}
