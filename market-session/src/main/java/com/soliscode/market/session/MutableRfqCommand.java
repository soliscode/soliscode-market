/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqInstrumentTerms;
import com.soliscode.market.api.RfqRunSettings;

/// Mutable POJO implementation of `RfqCommand` for FIX-to-domain translation.
///
/// One instance per session; reused across messages via `.reset()` to
/// avoid per-message allocation on the order-entry path.
///
/// Thread safety: NOT thread-safe. Session thread (T1) only.
public final class MutableRfqCommand implements RfqCommand {

    private static final int[] NONE = new int[0];
    private static final boolean[] NO_FLAGS = new boolean[0];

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
    /// T-0312: the side a requester's hit or counter names, FIX's 1 or 2; 0 for none.
    private int responseSide;
    private int participantId;
    private int firmId;
    private int accountId;
    private int[] namedDealers = NONE;
    /// T-0355: an RFQ list's lines (or a pass's), in line order; [#lineCount] of them are used.
    private Line[] lines = new Line[0];
    private int lineCount;
    /// ADR 065 (T-0310): the client's own id, the dealer's quote id named, a logon's CompID.
    private CharSequence clientId = "";
    private CharSequence quoteClientId = "";
    private CharSequence compId = "";
    private boolean firmDeals;
    private @Nullable RfqInstrumentTerms instrumentTerms;
    /// ADR 065: the dealer firms' facts, as three arrays of one length, kept, not copied.
    private int[] dealerFirmIds = NONE;
    private boolean[] dealerFirmDeals = NO_FLAGS;
    private boolean[] dealerFirmMayBeAsked = NO_FLAGS;
    private boolean relationshipsRestricted;
    private int[] allowedDealerFirms = NONE;
    private long checkId;
    private int riskVerdict;
    private String riskText = "";
    private int blockedScopeKind;
    private int riskLegs = RfqCommand.RISK_LEGS_BOTH;
    private int blockedScopeId;
    private @Nullable RfqRunSettings runSettings;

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
    @Override public int responseSide() { return responseSide; }
    @Override public int participantId() { return participantId; }
    @Override public int firmId()        { return firmId; }
    @Override public int accountId()     { return accountId; }
    @Override public int namedDealerCount() { return namedDealers.length; }
    @Override public int namedDealer(final int index) { return namedDealers[index]; }
    @Override public int lineCount() { return lineCount; }
    @Override public long lineRfqId(final int line) { return line(line).rfqId; }
    @Override public int lineInstrumentId(final int line) { return line(line).instrumentId; }
    @Override public int lineSide(final int line) { return line(line).side; }
    @Override public long lineQuantity(final int line) { return line(line).quantity; }
    @Override public long lineExpireTimeMs(final int line) { return line(line).expireTimeMs; }
    @Override public int lineQuoteType(final int line) { return line(line).quoteType; }
    @Override public int lineAccountId(final int line) { return line(line).accountId; }
    @Override public int lineNumber(final int line) { return line(line).number; }
    @Override public int lineNamedDealerCount(final int line) { return line(line).namedDealers.length; }
    @Override public int lineNamedDealer(final int line, final int index) {
        return line(line).namedDealers[index];
    }
    @Override public @Nullable RfqInstrumentTerms lineInstrumentTerms(final int line) { return line(line).terms; }
    @Override public CharSequence clientId() { return clientId; }
    @Override public CharSequence quoteClientId() { return quoteClientId; }
    @Override public CharSequence compId() { return compId; }
    @Override public boolean firmDeals() { return firmDeals; }
    @Override public @Nullable RfqInstrumentTerms instrumentTerms() { return instrumentTerms; }
    @Override public int dealerFirmCount() { return dealerFirmIds.length; }
    @Override public int dealerFirmId(final int index) { return dealerFirmIds[index]; }
    @Override public boolean dealerFirmDeals(final int index) { return dealerFirmDeals[index]; }
    @Override public boolean dealerFirmMayBeAsked(final int index) { return dealerFirmMayBeAsked[index]; }
    @Override public boolean relationshipsRestricted() { return relationshipsRestricted; }
    @Override public int allowedDealerFirmCount() { return allowedDealerFirms.length; }
    @Override public int allowedDealerFirm(final int index) { return allowedDealerFirms[index]; }
    @Override public long checkId() { return checkId; }
    @Override public int riskVerdict() { return riskVerdict; }
    @Override public String riskText() { return riskText; }
    @Override public int blockedScopeKind() { return blockedScopeKind; }
    @Override public int riskLegs() { return riskLegs; }
    @Override public int blockedScopeId() { return blockedScopeId; }
    @Override public @Nullable RfqRunSettings runSettings() { return runSettings; }

    private Line line(final int line) {
        if (line < 0 || line >= lineCount) {
            throw new IndexOutOfBoundsException("No line " + line);
        }
        return lines[line];
    }

    /// T-0355: adds a line of an RFQ list, after those added before.
    ///
    /// @param rfqIdArg the line's RFQ id
    /// @param instrumentIdArg its instrument
    /// @param sideArg the requester's side (0 buy, 1 sell, 2 two-way)
    /// @param quantityArg its quantity
    /// @param expireTimeMsArg the requester's ExpireTime, epoch ms, 0 when none
    /// @param quoteTypeArg the QuoteType asked for, 0xFF when not given
    /// @param accountIdArg the requester's account, 0 when none
    /// @param namedDealersArg the dealer firms the line names, each once; kept, not copied
    /// @return this instance for chaining
    public MutableRfqCommand addLine(final long rfqIdArg, final int instrumentIdArg, final int sideArg,
                                     final long quantityArg, final long expireTimeMsArg, final int quoteTypeArg,
                                     final int accountIdArg, final int[] namedDealersArg) {
        return addLine(rfqIdArg, instrumentIdArg, sideArg, quantityArg, expireTimeMsArg, quoteTypeArg,
            accountIdArg, namedDealersArg, lineCount + 1);
    }

    /// T-0379: adds a line of an RFQ list, after those added before, with its place in the request.
    ///
    /// @param rfqIdArg the line's RFQ id
    /// @param instrumentIdArg its instrument
    /// @param sideArg the requester's side (0 buy, 1 sell, 2 two-way)
    /// @param quantityArg its quantity
    /// @param expireTimeMsArg the requester's ExpireTime, epoch ms, 0 when none
    /// @param quoteTypeArg the QuoteType asked for, 0xFF when not given
    /// @param accountIdArg the requester's account, 0 when none
    /// @param namedDealersArg the dealer firms the line names, each once; kept, not copied
    /// @param numberArg the line's place in the request, counted from 1
    /// @return this instance for chaining
    public MutableRfqCommand addLine(final long rfqIdArg, final int instrumentIdArg, final int sideArg,
                                     final long quantityArg, final long expireTimeMsArg, final int quoteTypeArg,
                                     final int accountIdArg, final int[] namedDealersArg, final int numberArg) {
        if (lineCount == lines.length) {
            lines = java.util.Arrays.copyOf(lines, Math.max(4, lines.length * 2));
        }
        Line line = lines[lineCount];
        if (line == null) {
            line = new Line();
            lines[lineCount] = line;
        }
        line.rfqId = rfqIdArg;
        line.instrumentId = instrumentIdArg;
        line.side = sideArg;
        line.quantity = quantityArg;
        line.expireTimeMs = expireTimeMsArg;
        line.quoteType = quoteTypeArg;
        line.accountId = accountIdArg;
        line.namedDealers = namedDealersArg;
        line.number = numberArg;
        line.terms = null;
        lineCount++;
        return this;
    }

    /// T-0355: adds a line known by its RFQ id alone (a dealer's pass of several lines).
    ///
    /// @param rfqIdArg the line's RFQ id
    /// @return this instance for chaining
    public MutableRfqCommand addLine(final long rfqIdArg) {
        return addLine(rfqIdArg, 0, 0, 0L, 0L, 0xFF, 0, NONE);
    }

    /// T-0355: one line of the command.
    private static final class Line {
        private long rfqId;
        private int instrumentId;
        private int side;
        private long quantity;
        private long expireTimeMs;
        private int quoteType = 0xFF;
        private int accountId;
        private int[] namedDealers = NONE;
        private int number;
        private @Nullable RfqInstrumentTerms terms;
    }

    /// ADR 065 (T-0310): sets the instrument terms of line `line`, added before.
    ///
    /// @param line the line's index
    /// @param terms the terms the gateway resolved, or `null`
    /// @return this instance for chaining
    /// @throws IndexOutOfBoundsException when `line` is not below [#lineCount]
    public MutableRfqCommand lineInstrumentTerms(final int line, final @Nullable RfqInstrumentTerms terms) {
        line(line).terms = terms;
        return this;
    }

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

    /// T-0312: sets the side a requester's hit or counter names ([RfqCommand#responseSide]).
    /// @param v FIX's Side, 1 or 2; 0 for none
    /// @return this instance for chaining
    public MutableRfqCommand responseSide(final int v) { this.responseSide = v; return this; }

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

    /// ADR 065 (T-0310): sets the client's own id ([RfqCommand#clientId]); kept, not copied.
    /// @param v the id, empty for none
    /// @return this instance for chaining
    public MutableRfqCommand clientId(final CharSequence v) { this.clientId = v; return this; }

    /// ADR 065: sets the dealer's own QuoteID a cancel or status request names; kept, not copied.
    /// @param v the id, empty for none
    /// @return this instance for chaining
    public MutableRfqCommand quoteClientId(final CharSequence v) { this.quoteClientId = v; return this; }

    /// ADR 065: sets a logon's CompID ([RfqCommand#compId]); kept, not copied.
    /// @param v the CompID, empty for none
    /// @return this instance for chaining
    public MutableRfqCommand compId(final CharSequence v) { this.compId = v; return this; }

    /// ADR 065: sets whether a logging-on participant's firm deals.
    /// @param v `true` when it deals
    /// @return this instance for chaining
    public MutableRfqCommand firmDeals(final boolean v) { this.firmDeals = v; return this; }

    /// ADR 065: sets a single request's instrument terms.
    /// @param v the terms, or `null`
    /// @return this instance for chaining
    public MutableRfqCommand instrumentTerms(final @Nullable RfqInstrumentTerms v) {
        this.instrumentTerms = v;
        return this;
    }

    /// ADR 065: sets the facts about the dealer firms a request names or its lists hold; the arrays,
    /// of one length, are kept, not copied.
    ///
    /// @param firmIds the firms
    /// @param deals whether each is a dealer firm
    /// @param mayBeAsked whether the requester may ask each
    /// @return this instance for chaining
    /// @throws IllegalArgumentException when the arrays' lengths differ
    public MutableRfqCommand dealerFirms(final int[] firmIds, final boolean[] deals, final boolean[] mayBeAsked) {
        if (deals.length != firmIds.length || mayBeAsked.length != firmIds.length) {
            throw new IllegalArgumentException("dealer firms' facts of different lengths: " + firmIds.length
                    + ", " + deals.length + ", " + mayBeAsked.length);
        }
        this.dealerFirmIds = firmIds;
        this.dealerFirmDeals = deals;
        this.dealerFirmMayBeAsked = mayBeAsked;
        return this;
    }

    /// ADR 065: sets the requester's relationship policy; the array is kept, not copied.
    ///
    /// @param restricted `false` when it may ask every dealer firm
    /// @param allowed the dealer firms a restricted requester may ask
    /// @return this instance for chaining
    public MutableRfqCommand relationships(final boolean restricted, final int[] allowed) {
        this.relationshipsRestricted = restricted;
        this.allowedDealerFirms = allowed;
        return this;
    }

    /// ADR 065: sets a risk answer.
    ///
    /// @param checkIdArg the check answered
    /// @param verdict the verdict, a `RISK_` code of [RfqCommand]
    /// @param text the refusal's text, empty for a pass
    /// @return this instance for chaining
    public MutableRfqCommand riskAnswer(final long checkIdArg, final int verdict, final String text) {
        this.checkId = checkIdArg;
        this.riskVerdict = verdict;
        this.riskText = text;
        return this;
    }

    /// T-0614 (ADR 066, section 5): the legs a risk answer answers.
    ///
    /// @param legs [RfqCommand#RISK_LEG_REQUESTER], [RfqCommand#RISK_LEG_DEALER] or both
    /// @return this instance for chaining
    public MutableRfqCommand riskLegs(final int legs) {
        this.riskLegs = legs;
        return this;
    }

    /// ADR 065: sets a blocked dealer's scope.
    ///
    /// @param kind a `BLOCKED_SCOPE_` code of [RfqCommand]
    /// @param id the participant number, firm or account
    /// @return this instance for chaining
    public MutableRfqCommand blockedScope(final int kind, final int id) {
        this.blockedScopeKind = kind;
        this.blockedScopeId = id;
        return this;
    }

    /// ADR 065: sets the start command's run settings.
    /// @param v the settings, or `null`
    /// @return this instance for chaining
    public MutableRfqCommand runSettings(final @Nullable RfqRunSettings v) { this.runSettings = v; return this; }

    /// Resets all fields to defaults for reuse.
    public void reset() {
        riskLegs = RfqCommand.RISK_LEGS_BOTH;
        lineCount = 0;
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
        responseSide = 0;
        participantId = 0;
        firmId = 0;
        accountId = 0;
        namedDealers = NONE;
        clientId = "";
        quoteClientId = "";
        compId = "";
        firmDeals = false;
        instrumentTerms = null;
        dealerFirmIds = NONE;
        dealerFirmDeals = NO_FLAGS;
        dealerFirmMayBeAsked = NO_FLAGS;
        relationshipsRestricted = false;
        allowedDealerFirms = NONE;
        checkId = 0L;
        riskVerdict = RfqCommand.RISK_PASS;
        riskText = "";
        blockedScopeKind = RfqCommand.BLOCKED_SCOPE_NONE;
        blockedScopeId = 0;
        runSettings = null;
    }
}
