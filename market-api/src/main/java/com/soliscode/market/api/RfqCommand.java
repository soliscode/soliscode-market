package com.soliscode.market.api;

/// A command from the session layer to the RFQ engine.
///
/// Implementations may be flyweights backed by a buffer or standalone POJOs.
public interface RfqCommand {

    /// Command type discriminator: an [RfqCommandType] wire value.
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

    /// T-0303: an expiry, epoch milliseconds on the venue clock: the requester's ExpireTime (126) on
    /// a QuoteRequest, the dealer's ValidUntilTime (62) on a Quote; 0 when none.
    ///
    /// @return the expiry, or 0
    default long expireTimeMs() {
        return 0L;
    }

    /// T-0303: the id the RFQ engine knows the sending session by as a dealer, where it differs
    /// from [#sessionId] (a QuoteStatusRequest, a session going down or up); 0 when none.
    ///
    /// @return the dealer id, or 0
    default int dealerId() {
        return 0;
    }

    /// T-0303: the session layer's reference for a request the engine answers (a
    /// QuoteStatusRequest); echoed on the events that answer it.
    ///
    /// @return the reference, or 0
    default long requestRef() {
        return 0L;
    }

    /// T-0363: the participant behind the sending session, the same on every logon of its CompID (a
    /// QuoteStatusRequest, a session going down); 0 when not known. A requester's session id is new
    /// at each logon, so what a disconnect ended is kept under this id. It is RFQ's own numbering of
    /// CompIDs, not the matching layer's participant id (ADR 023), which may not be wired.
    ///
    /// @return the participant id, or 0
    default int participantId() {
        return 0;
    }

    /// T-0311 (RQ-11): on a QuoteRequest, the requesting session's firm (`market.firms[*].id`); 0 for
    /// a session with no firm, or where not given.
    ///
    /// @return the firm id, or 0
    default int firmId() {
        return 0;
    }

    /// T-0311 (RQ-11): on a QuoteRequest, how many dealer firms it names (Parties, PartyRole 35), each
    /// once; 0 asks every eligible dealer.
    ///
    /// @return the number of named dealer firms
    default int namedDealerCount() {
        return 0;
    }

    /// T-0311 (RQ-11): the named dealer firm at `index`, from 0 to [#namedDealerCount] less one.
    ///
    /// @param index the position among the named firms
    /// @return the firm id
    /// @throws IndexOutOfBoundsException when `index` is not below [#namedDealerCount]
    default int namedDealer(final int index) {
        throw new IndexOutOfBoundsException("No named dealer " + index);
    }

    /// T-0307 (RQ-7, ADR 049): the sender's account, the venue's id for the Account (1) it sent: the
    /// requester's on a QuoteRequest, the dealer's on a Quote; 0 when none, or unknown, or on any
    /// other command.
    ///
    /// @return the account id, or 0
    default int accountId() {
        return 0;
    }
}
