package com.soliscode.market.session;

import com.soliscode.market.api.RfqCommand;

/// Mutable POJO implementation of `RfqCommand` for FIX-to-domain translation.
///
/// One instance per session; reused across messages via `.reset()` to
/// avoid per-message allocation on the order-entry path.
///
/// Thread safety: NOT thread-safe. Session thread (T1) only.
public final class MutableRfqCommand implements RfqCommand {

    private static final int[] NONE = new int[0];

    private int commandType;
    private int sessionId;
    private int side;
    private int timerType;
    private int quoteType = 0xFF;
    private long rfqId;
    private long quoteId;
    private int instrumentId;
    private long bidPrice;
    private long askPrice;
    private long bidQuantity;
    private long askQuantity;
    private long quantity;
    private long expireTimeMs;
    private int dealerId;
    private long requestRef;
    private int participantId;
    private int firmId;
    private int accountId;
    private int[] namedDealers = NONE;

    /// Creates a new mutable RFQ command with default field values.
    public MutableRfqCommand() {}

    @Override public int commandType()  { return commandType; }
    @Override public int sessionId()    { return sessionId; }
    @Override public int side()         { return side; }
    @Override public int timerType()    { return timerType; }
    @Override public int quoteType()    { return quoteType; }
    @Override public long rfqId()       { return rfqId; }
    @Override public long quoteId()     { return quoteId; }
    @Override public int instrumentId() { return instrumentId; }
    @Override public long bidPrice()    { return bidPrice; }
    @Override public long askPrice()    { return askPrice; }
    @Override public long bidQuantity() { return bidQuantity; }
    @Override public long askQuantity() { return askQuantity; }
    @Override public long quantity()    { return quantity; }
    @Override public long expireTimeMs() { return expireTimeMs; }
    @Override public int dealerId()     { return dealerId; }
    @Override public long requestRef()  { return requestRef; }
    @Override public int participantId() { return participantId; }
    @Override public int firmId()        { return firmId; }
    @Override public int accountId()     { return accountId; }
    @Override public int namedDealerCount() { return namedDealers.length; }
    @Override public int namedDealer(final int index) { return namedDealers[index]; }

    // --- Fluent mutators ---

    /// Sets the command type.
    /// @param v the command type value
    /// @return this instance for chaining
    public MutableRfqCommand commandType(final int v)  { this.commandType = v; return this; }
    /// Sets the session identifier.
    /// @param v the session identifier
    /// @return this instance for chaining
    public MutableRfqCommand sessionId(final int v)    { this.sessionId = v; return this; }
    /// Sets the order side.
    /// @param v the side value
    /// @return this instance for chaining
    public MutableRfqCommand side(final int v)         { this.side = v; return this; }
    /// Sets the timer type.
    /// @param v the timer type value
    /// @return this instance for chaining
    public MutableRfqCommand timerType(final int v)    { this.timerType = v; return this; }
    /// Sets the quote type.
    /// @param v the quote type value
    /// @return this instance for chaining
    public MutableRfqCommand quoteType(final int v)    { this.quoteType = v; return this; }
    /// Sets the RFQ identifier.
    /// @param v the RFQ identifier
    /// @return this instance for chaining
    public MutableRfqCommand rfqId(final long v)       { this.rfqId = v; return this; }
    /// Sets the quote identifier.
    /// @param v the quote identifier
    /// @return this instance for chaining
    public MutableRfqCommand quoteId(final long v)     { this.quoteId = v; return this; }
    /// Sets the instrument identifier.
    /// @param v the instrument identifier
    /// @return this instance for chaining
    public MutableRfqCommand instrumentId(final int v) { this.instrumentId = v; return this; }
    /// Sets the bid price.
    /// @param v the bid price (fixed-point x 10,000)
    /// @return this instance for chaining
    public MutableRfqCommand bidPrice(final long v)    { this.bidPrice = v; return this; }
    /// Sets the ask price.
    /// @param v the ask price (fixed-point x 10,000)
    /// @return this instance for chaining
    public MutableRfqCommand askPrice(final long v)    { this.askPrice = v; return this; }
    /// Sets the bid quantity.
    /// @param v the bid quantity
    /// @return this instance for chaining
    public MutableRfqCommand bidQuantity(final long v) { this.bidQuantity = v; return this; }
    /// Sets the ask quantity.
    /// @param v the ask quantity
    /// @return this instance for chaining
    public MutableRfqCommand askQuantity(final long v) { this.askQuantity = v; return this; }
    /// Sets the quantity.
    /// @param v the quantity
    /// @return this instance for chaining
    public MutableRfqCommand quantity(final long v)    { this.quantity = v; return this; }

    /// T-0303: sets the expiry (ExpireTime or ValidUntilTime, epoch ms; 0 for none).
    /// @param v the expiry
    /// @return this instance for chaining
    public MutableRfqCommand expireTimeMs(final long v) { this.expireTimeMs = v; return this; }

    /// T-0303: sets the id the RFQ engine knows the session by as a dealer.
    /// @param v the dealer id
    /// @return this instance for chaining
    public MutableRfqCommand dealerId(final int v)     { this.dealerId = v; return this; }

    /// T-0303: sets the session layer's reference of the request.
    /// @param v the reference
    /// @return this instance for chaining
    public MutableRfqCommand requestRef(final long v)  { this.requestRef = v; return this; }

    /// T-0363: sets the participant behind the session ([RfqCommand#participantId]).
    /// @param v the participant id
    /// @return this instance for chaining
    public MutableRfqCommand participantId(final int v) { this.participantId = v; return this; }

    /// T-0311: sets the requesting session's firm ([RfqCommand#firmId]).
    /// @param v the firm id, 0 for none
    /// @return this instance for chaining
    public MutableRfqCommand firmId(final int v) { this.firmId = v; return this; }

    /// T-0307: sets the sender's account.
    ///
    /// @param v the account id, 0 for none
    /// @return this
    public MutableRfqCommand accountId(final int v) { this.accountId = v; return this; }

    /// T-0311: sets the dealer firms a QuoteRequest names ([RfqCommand#namedDealer]), each once; the
    /// array is kept, not copied.
    /// @param v the firm ids; empty to ask all
    /// @return this instance for chaining
    public MutableRfqCommand namedDealers(final int[] v) { this.namedDealers = v; return this; }

    /// Resets all fields to defaults for reuse.
    public void reset() {
        commandType = 0;
        sessionId = 0;
        side = 0;
        timerType = 0;
        quoteType = 0xFF;
        rfqId = 0;
        quoteId = 0;
        instrumentId = 0;
        bidPrice = 0;
        askPrice = 0;
        bidQuantity = 0;
        askQuantity = 0;
        quantity = 0;
        expireTimeMs = 0;
        dealerId = 0;
        requestRef = 0;
        participantId = 0;
        firmId = 0;
        accountId = 0;
        namedDealers = NONE;
    }
}
