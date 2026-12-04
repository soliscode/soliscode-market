/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe;

import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.fixoe.spi.OeExecInst;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeExecType;
import com.soliscode.market.api.fixoe.spi.OeOrdStatus;
import com.soliscode.market.api.fixoe.spi.OeSide;
import com.soliscode.market.api.fixoe.spi.OeTimeInForce;

/// Reusable, mutable [OeExecReportView] the platform fills from a matching event and the order's
/// context (or from a rejected request) and hands to the bound dialect plugin to encode (F-040 /
/// ADR-036, Rule ENC-3: no allocation per report).
///
/// Call [#reset()], then the setters for the fields that apply; a setter for an optional field
/// also sets its presence flag.
///
/// Thread safety: not thread-safe; one instance per sending thread.
public final class MutableOeExecReportView implements OeExecReportView {

    private long orderId;
    private CharSequence execId = "";
    private OeExecType execType = OeExecType.NEW;
    private OeOrdStatus ordStatus = OeOrdStatus.NEW;
    private boolean hasClOrdId;
    private CharSequence clOrdId = "";
    private boolean hasOrigClOrdId;
    private CharSequence origClOrdId = "";
    private boolean hasExecRefId;
    private long execRefId;
    private boolean hasSymbol;
    private CharSequence symbol = "";
    private InstrumentReference instrumentReference = InstrumentReference.NONE;
    private OeSide side = OeSide.UNKNOWN;
    private int rawSide;
    private boolean hasOrderDetails;
    private long transactTimeMillis;
    private int orderType;
    private long orderQty;
    private boolean hasPrice;
    private long price;
    private int timeInForce;
    private boolean hasStopPx;
    private long stopPx;
    private CharSequence expireDate = "";
    private long cumQty;
    private long leavesQty;
    private long avgPx;
    private boolean hasFill;
    private long lastPx;
    private long lastQty;
    private boolean hasTradeReportId;
    private long tradeReportId;
    private long tradeIncarnation;
    private boolean hasAccount;
    private CharSequence account = "";
    private int execInstFlags;
    private byte pegType;
    private int pegOffset;
    private long pegLimitPrice;
    private boolean hasText;
    private CharSequence text = "";
    private boolean hasOrdRejReason;
    private int ordRejReason;
    private boolean hasThrottleStatus;
    private int throttleStatus;
    private boolean hasThrottleInst;
    private int throttleInst;
    private boolean hasMassStatusReqId;
    private CharSequence massStatusReqId = "";

    /// Creates an empty view.
    public MutableOeExecReportView() {
    }

    /// Clears every field to its absent or zero value.
    public void reset() {
        orderId = 0L;
        execId = "";
        execType = OeExecType.NEW;
        ordStatus = OeOrdStatus.NEW;
        hasClOrdId = false;
        clOrdId = "";
        hasOrigClOrdId = false;
        origClOrdId = "";
        hasExecRefId = false;
        execRefId = 0L;
        hasSymbol = false;
        symbol = "";
        instrumentReference = InstrumentReference.NONE;
        side = OeSide.UNKNOWN;
        rawSide = 0;
        hasOrderDetails = false;
        transactTimeMillis = 0L;
        orderType = 0;
        orderQty = 0L;
        hasPrice = false;
        price = 0L;
        timeInForce = 0;
        hasStopPx = false;
        stopPx = 0L;
        expireDate = "";
        cumQty = 0L;
        leavesQty = 0L;
        avgPx = 0L;
        hasFill = false;
        lastPx = 0L;
        lastQty = 0L;
        hasTradeReportId = false;
        tradeReportId = 0L;
        tradeIncarnation = 0L;
        hasAccount = false;
        account = "";
        execInstFlags = 0;
        pegType = 0;
        pegOffset = 0;
        pegLimitPrice = 0L;
        hasText = false;
        text = "";
        hasOrdRejReason = false;
        ordRejReason = 0;
        hasThrottleStatus = false;
        throttleStatus = 0;
        hasThrottleInst = false;
        throttleInst = 0;
        hasMassStatusReqId = false;
        massStatusReqId = "";
    }

    /// Sets the server order id.
    ///
    /// @param orderIdArg the value
    public void orderId(final long orderIdArg) {
        this.orderId = orderIdArg;
    }

    /// Sets the execution id.
    ///
    /// @param execIdArg the value
    public void execId(final CharSequence execIdArg) {
        this.execId = execIdArg;
    }

    /// Sets the execution type.
    ///
    /// @param execTypeArg the value
    public void execType(final OeExecType execTypeArg) {
        this.execType = execTypeArg;
    }

    /// Sets the order status.
    ///
    /// @param ordStatusArg the value
    public void ordStatus(final OeOrdStatus ordStatusArg) {
        this.ordStatus = ordStatusArg;
    }

    /// Sets the client order id (and marks it present).
    ///
    /// @param clOrdIdArg the value
    public void clOrdId(final CharSequence clOrdIdArg) {
        this.clOrdId = clOrdIdArg;
        this.hasClOrdId = true;
    }

    /// Sets the original client order id (and marks it present).
    ///
    /// @param origClOrdIdArg the value
    public void origClOrdId(final CharSequence origClOrdIdArg) {
        this.origClOrdId = origClOrdIdArg;
        this.hasOrigClOrdId = true;
    }

    /// Sets the referenced fill id (and marks it present).
    ///
    /// @param execRefIdArg the value
    public void execRefId(final long execRefIdArg) {
        this.execRefId = execRefIdArg;
        this.hasExecRefId = true;
    }

    /// Feature 041: sets the instrument's reference data.
    ///
    /// @param referenceArg the reference data
    public void instrumentReference(final InstrumentReference referenceArg) {
        this.instrumentReference = referenceArg;
    }

    /// Sets the symbol (and marks it present).
    ///
    /// @param symbolArg the value
    public void symbol(final CharSequence symbolArg) {
        this.symbol = symbolArg;
        this.hasSymbol = true;
    }

    /// Sets the side.
    ///
    /// @param sideArg the order's side, or the request's on a report without the order's details
    /// @param rawSideArg its raw value, 0 if the request had none
    public void side(final OeSide sideArg, final int rawSideArg) {
        this.side = sideArg;
        this.rawSide = rawSideArg;
    }

    /// Sets the throttle's status.
    ///
    /// @param throttleStatusArg the `ThrottleStatus (1609)` code
    public void throttleStatus(final int throttleStatusArg) {
        this.throttleStatus = throttleStatusArg;
        this.hasThrottleStatus = true;
    }

    /// Sets the request's throttle instruction.
    ///
    /// @param throttleInstArg the `ThrottleInst (1685)` code
    public void throttleInst(final int throttleInstArg) {
        this.throttleInst = throttleInstArg;
        this.hasThrottleInst = true;
    }

    /// Sets the order's shape and marks the order details present.
    ///
    /// @param orderTypeArg the domain order type
    /// @param orderQtyArg the order quantity
    /// @param timeInForceArg the time-in-force code
    /// @param transactTimeMillisArg the transaction time, epoch milliseconds
    public void orderDetails(final int orderTypeArg, final long orderQtyArg, final int timeInForceArg,
                             final long transactTimeMillisArg) {
        this.hasOrderDetails = true;
        this.orderType = orderTypeArg;
        this.orderQty = orderQtyArg;
        this.timeInForce = timeInForceArg;
        this.transactTimeMillis = transactTimeMillisArg;
    }

    /// Sets the limit price (and marks it present).
    ///
    /// @param priceArg the value
    public void price(final long priceArg) {
        this.price = priceArg;
        this.hasPrice = true;
    }

    /// Sets the stop price (and marks it present).
    ///
    /// @param stopPxArg the value
    public void stopPx(final long stopPxArg) {
        this.stopPx = stopPxArg;
        this.hasStopPx = true;
    }

    /// Sets the expiry date.
    ///
    /// @param expireDateArg the value
    public void expireDate(final CharSequence expireDateArg) {
        this.expireDate = expireDateArg;
    }

    /// Sets the cumulative filled quantity.
    ///
    /// @param cumQtyArg the value
    public void cumQty(final long cumQtyArg) {
        this.cumQty = cumQtyArg;
    }

    /// Sets the remaining quantity.
    ///
    /// @param leavesQtyArg the value
    public void leavesQty(final long leavesQtyArg) {
        this.leavesQty = leavesQtyArg;
    }

    /// Sets the average fill price.
    ///
    /// @param avgPxArg the value
    public void avgPx(final long avgPxArg) {
        this.avgPx = avgPxArg;
    }

    /// Sets the last fill and marks it present.
    ///
    /// @param lastPxArg the fill price
    /// @param lastQtyArg the fill quantity
    public void fill(final long lastPxArg, final long lastQtyArg) {
        this.hasFill = true;
        this.lastPx = lastPxArg;
        this.lastQty = lastQtyArg;
    }

    /// Sets the trade report id (and marks it present).
    ///
    /// @param tradeReportIdArg the value
    public void tradeReportId(final long tradeReportIdArg) {
        this.tradeReportId = tradeReportIdArg;
        this.hasTradeReportId = true;
    }

    /// Sets the log incarnation of the trade of [#tradeReportId] (T-0511).
    ///
    /// @param tradeIncarnationArg the incarnation, or 0
    public void tradeIncarnation(final long tradeIncarnationArg) {
        this.tradeIncarnation = tradeIncarnationArg;
    }

    /// Sets the account (and marks it present).
    ///
    /// @param accountArg the value
    public void account(final CharSequence accountArg) {
        this.account = accountArg;
        this.hasAccount = true;
    }

    /// Sets the execution-instruction flags.
    ///
    /// @param execInstFlagsArg the value
    public void execInstFlags(final int execInstFlagsArg) {
        this.execInstFlags = execInstFlagsArg;
    }

    /// Sets the peg parameters.
    ///
    /// @param pegTypeArg the peg type wire byte
    /// @param pegOffsetArg the peg offset in ticks
    /// @param pegLimitPriceArg the peg price limit
    public void peg(final byte pegTypeArg, final int pegOffsetArg, final long pegLimitPriceArg) {
        this.pegType = pegTypeArg;
        this.pegOffset = pegOffsetArg;
        this.pegLimitPrice = pegLimitPriceArg;
    }

    /// Sets the text (and marks it present).
    ///
    /// @param textArg the value
    public void text(final CharSequence textArg) {
        this.text = textArg;
        this.hasText = true;
    }

    /// Sets the order reject reason (and marks it present).
    ///
    /// @param ordRejReasonArg the value
    public void ordRejReason(final int ordRejReasonArg) {
        this.ordRejReason = ordRejReasonArg;
        this.hasOrdRejReason = true;
    }

    /// Sets the mass status request id (and marks it present).
    ///
    /// @param massStatusReqIdArg the value
    public void massStatusReqId(final CharSequence massStatusReqIdArg) {
        this.massStatusReqId = massStatusReqIdArg;
        this.hasMassStatusReqId = true;
    }

    @Override
    public long orderId() {
        return orderId;
    }

    @Override
    public CharSequence execId() {
        return execId;
    }

    @Override
    public OeExecType execType() {
        return execType;
    }

    @Override
    public OeOrdStatus ordStatus() {
        return ordStatus;
    }

    @Override
    public boolean hasClOrdId() {
        return hasClOrdId;
    }

    @Override
    public CharSequence clOrdId() {
        return clOrdId;
    }

    @Override
    public boolean hasOrigClOrdId() {
        return hasOrigClOrdId;
    }

    @Override
    public CharSequence origClOrdId() {
        return origClOrdId;
    }

    @Override
    public boolean hasExecRefId() {
        return hasExecRefId;
    }

    @Override
    public long execRefId() {
        return execRefId;
    }

    @Override
    public boolean hasSymbol() {
        return hasSymbol;
    }

    @Override
    public CharSequence symbol() {
        return symbol;
    }

    @Override
    public InstrumentReference instrumentReference() {
        return instrumentReference;
    }

    @Override
    public OeSide side() {
        return side;
    }

    @Override
    public int rawSide() {
        return rawSide;
    }

    @Override
    public boolean hasOrderDetails() {
        return hasOrderDetails;
    }

    @Override
    public long transactTimeMillis() {
        return transactTimeMillis;
    }

    @Override
    public int orderType() {
        return orderType;
    }

    @Override
    public long orderQty() {
        return orderQty;
    }

    @Override
    public boolean hasPrice() {
        return hasPrice;
    }

    @Override
    public long price() {
        return price;
    }

    @Override
    public OeTimeInForce timeInForce() {
        return OeNumericCodes.timeInForce(timeInForce);
    }

    @Override
    public int rawTimeInForce() {
        return timeInForce;
    }

    @Override
    public boolean hasStopPx() {
        return hasStopPx;
    }

    @Override
    public long stopPx() {
        return stopPx;
    }

    @Override
    public CharSequence expireDate() {
        return expireDate;
    }

    @Override
    public long cumQty() {
        return cumQty;
    }

    @Override
    public long leavesQty() {
        return leavesQty;
    }

    @Override
    public long avgPx() {
        return avgPx;
    }

    @Override
    public boolean hasFill() {
        return hasFill;
    }

    @Override
    public long lastPx() {
        return lastPx;
    }

    @Override
    public long lastQty() {
        return lastQty;
    }

    @Override
    public boolean hasTradeReportId() {
        return hasTradeReportId;
    }

    @Override
    public long tradeReportId() {
        return tradeReportId;
    }

    @Override
    public long tradeIncarnation() {
        return tradeIncarnation;
    }

    @Override
    public boolean hasAccount() {
        return hasAccount;
    }

    @Override
    public CharSequence account() {
        return account;
    }

    @Override
    public boolean execInst(final OeExecInst instruction) {
        return OeExecInsts.has(execInstFlags, instruction);
    }

    @Override
    public boolean hasThrottleStatus() {
        return hasThrottleStatus;
    }

    @Override
    public int throttleStatus() {
        return throttleStatus;
    }

    @Override
    public boolean hasThrottleInst() {
        return hasThrottleInst;
    }

    @Override
    public int throttleInst() {
        return throttleInst;
    }

    @Override
    public byte pegType() {
        return pegType;
    }

    @Override
    public int pegOffset() {
        return pegOffset;
    }

    @Override
    public long pegLimitPrice() {
        return pegLimitPrice;
    }

    @Override
    public boolean hasText() {
        return hasText;
    }

    @Override
    public CharSequence text() {
        return text;
    }

    @Override
    public boolean hasOrdRejReason() {
        return hasOrdRejReason;
    }

    @Override
    public int ordRejReason() {
        return ordRejReason;
    }

    @Override
    public boolean hasMassStatusReqId() {
        return hasMassStatusReqId;
    }

    @Override
    public CharSequence massStatusReqId() {
        return massStatusReqId;
    }

    /// T-0513 (ADR 056, section 5): a copy of this view that holds its own texts, for a report
    /// that is kept until its session's waiting reports are sent.
    ///
    /// @return the copy
    public MutableOeExecReportView copy() {
        MutableOeExecReportView copy = new MutableOeExecReportView();
        copy.orderId = orderId;
        copy.execId = execId.toString();
        copy.execType = execType;
        copy.ordStatus = ordStatus;
        copy.hasClOrdId = hasClOrdId;
        copy.clOrdId = clOrdId.toString();
        copy.hasOrigClOrdId = hasOrigClOrdId;
        copy.origClOrdId = origClOrdId.toString();
        copy.hasExecRefId = hasExecRefId;
        copy.execRefId = execRefId;
        copy.hasSymbol = hasSymbol;
        copy.symbol = symbol.toString();
        copy.instrumentReference = instrumentReference;
        copy.side = side;
        copy.rawSide = rawSide;
        copy.hasOrderDetails = hasOrderDetails;
        copy.transactTimeMillis = transactTimeMillis;
        copy.orderType = orderType;
        copy.orderQty = orderQty;
        copy.hasPrice = hasPrice;
        copy.price = price;
        copy.timeInForce = timeInForce;
        copy.hasStopPx = hasStopPx;
        copy.stopPx = stopPx;
        copy.expireDate = expireDate.toString();
        copy.cumQty = cumQty;
        copy.leavesQty = leavesQty;
        copy.avgPx = avgPx;
        copy.hasFill = hasFill;
        copy.lastPx = lastPx;
        copy.lastQty = lastQty;
        copy.hasTradeReportId = hasTradeReportId;
        copy.tradeReportId = tradeReportId;
        copy.tradeIncarnation = tradeIncarnation;
        copy.hasAccount = hasAccount;
        copy.account = account.toString();
        copy.execInstFlags = execInstFlags;
        copy.pegType = pegType;
        copy.pegOffset = pegOffset;
        copy.pegLimitPrice = pegLimitPrice;
        copy.hasText = hasText;
        copy.text = text.toString();
        copy.hasOrdRejReason = hasOrdRejReason;
        copy.ordRejReason = ordRejReason;
        copy.hasThrottleStatus = hasThrottleStatus;
        copy.throttleStatus = throttleStatus;
        copy.hasThrottleInst = hasThrottleInst;
        copy.throttleInst = throttleInst;
        copy.hasMassStatusReqId = hasMassStatusReqId;
        copy.massStatusReqId = massStatusReqId.toString();
        return copy;
    }
}
