package com.soliscode.market.api;

/// A command from the session layer to the RFQ engine.
///
/// Implementations may be flyweights backed by a buffer or standalone POJOs.
public interface RfqCommand {

    /// Command type discriminator (1=QuoteRequest, 2=Quote, 3=QuoteCancel, 4=QuoteResponse, 5=TimerExpiry).
    ///
    /// @return the command type wire value
    int commandType();

    /// Session identity of the sender.
    ///
    /// @return the session ID
    int sessionId();

    /// Side: 0=Buy, 1=Sell, 2=TwoWay.
    ///
    /// @return the side value
    int side();

    /// Timer type: 1=WindowExpired, 2=QuoteExpired; 0 if not a timer command.
    ///
    /// @return the timer type, or 0
    int timerType();

    /// Quote type: 0xFF=NotSpecified, 0=Indicative, 1=Tradeable.
    ///
    /// @return the quote type
    int quoteType();

    /// RFQ session identity.
    ///
    /// @return the RFQ ID
    long rfqId();

    /// Quote identity (for Quote, QuoteCancel, QuoteResponse).
    ///
    /// @return the quote ID
    long quoteId();

    /// Integer instrument identifier.
    ///
    /// @return the instrument ID
    int instrumentId();

    /// Bid price; fixed-point x 10,000; 0 if not applicable.
    ///
    /// @return the bid price, or 0
    long bidPrice();

    /// Ask price; fixed-point x 10,000; 0 if not applicable.
    ///
    /// @return the ask price, or 0
    long askPrice();

    /// Bid quantity; 0 if not applicable.
    ///
    /// @return the bid quantity, or 0
    long bidQuantity();

    /// Ask quantity; 0 if not applicable.
    ///
    /// @return the ask quantity, or 0
    long askQuantity();

    /// Single-sided quantity for QuoteRequest; 0 if two-sided.
    ///
    /// @return the quantity, or 0
    long quantity();
}
