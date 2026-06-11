package com.soliscode.market.session.fixoe;

import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeExecType;
import com.soliscode.market.api.fixoe.spi.OeOrdStatus;

/// Reusable, mutable [OeExecReportView] the platform populates from a matching
/// event + `OrderContext` and hands to the plugin's
/// [com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin#encodeExecutionReportBody]
/// (F-040 / ADR-036). Single-threaded use on the outbound path; [#reset()] clears
/// it between reports so no per-report allocation is required.
public final class MutableOeExecReportView implements OeExecReportView {

    private long orderId;
    private CharSequence execId = "";
    private OeExecType execType = OeExecType.NEW;
    private OeOrdStatus ordStatus = OeOrdStatus.NEW;
    private CharSequence clOrdId = "";
    private boolean hasOrigClOrdId;
    private CharSequence origClOrdId = "";
    private boolean hasExecRefId;
    private long execRefId;
    private CharSequence symbol = "";
    private int side;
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
    private boolean hasAccount;
    private CharSequence account = "";
    private int execInstFlags;
    private byte pegType;
    private int pegOffset;
    private long pegLimitPrice;
    private boolean hasText;
    private CharSequence text = "";

    /// Clears every field back to its default so the instance can be reused.
    public void reset() {
        orderId = 0L;
        execId = "";
        execType = OeExecType.NEW;
        ordStatus = OeOrdStatus.NEW;
        clOrdId = "";
        hasOrigClOrdId = false;
        origClOrdId = "";
        hasExecRefId = false;
        execRefId = 0L;
        symbol = "";
        side = 0;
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
        hasAccount = false;
        account = "";
        execInstFlags = 0;
        pegType = 0;
        pegOffset = 0;
        pegLimitPrice = 0L;
        hasText = false;
        text = "";
    }

    // --- setters (platform side) ---

    /// Sets the server order id.
    /// @param value the server order id
    public void orderId(final long value) { this.orderId = value; }

    /// Sets the `ExecID`.
    /// @param value the `ExecID`
    public void execId(final CharSequence value) { this.execId = value; }

    /// Sets the domain exec type.
    /// @param value the domain exec type
    public void execType(final OeExecType value) { this.execType = value; }

    /// Sets the domain order status.
    /// @param value the domain order status
    public void ordStatus(final OeOrdStatus value) { this.ordStatus = value; }

    /// Sets the `ClOrdID`.
    /// @param value the `ClOrdID`
    public void clOrdId(final CharSequence value) { this.clOrdId = value; }

    /// Sets the `OrigClOrdID` (sets the presence flag).
    /// @param value the `OrigClOrdID` (sets the presence flag)
    public void origClOrdId(final CharSequence value) {
        this.origClOrdId = value;
        this.hasOrigClOrdId = true;
    }

    /// Sets the referenced fill id for bust/correct (sets the presence flag).
    /// @param value the referenced fill id for bust/correct (sets the presence flag)
    public void execRefId(final long value) {
        this.execRefId = value;
        this.hasExecRefId = true;
    }

    /// Sets the `Symbol`.
    /// @param value the `Symbol`
    public void symbol(final CharSequence value) { this.symbol = value; }

    /// Sets domain side (0=Buy, 1=Sell).
    /// @param value domain side (0=Buy, 1=Sell)
    public void side(final int value) { this.side = value; }

    /// Sets domain order-type wire value.
    /// @param value domain order-type wire value
    public void orderType(final int value) { this.orderType = value; }

    /// Sets the order quantity.
    /// @param value the order quantity
    public void orderQty(final long value) { this.orderQty = value; }

    /// Sets the limit price (sets the presence flag).
    /// @param value the limit price (sets the presence flag)
    public void price(final long value) {
        this.price = value;
        this.hasPrice = true;
    }

    /// Sets domain time-in-force wire value.
    /// @param value domain time-in-force wire value
    public void timeInForce(final int value) { this.timeInForce = value; }

    /// Sets the stop price (sets the presence flag).
    /// @param value the stop price (sets the presence flag)
    public void stopPx(final long value) {
        this.stopPx = value;
        this.hasStopPx = true;
    }

    /// Sets the raw FIX `ExpireDate`.
    /// @param value the raw FIX `ExpireDate`
    public void expireDate(final CharSequence value) { this.expireDate = value; }

    /// Sets the cumulative filled quantity.
    /// @param value the cumulative filled quantity
    public void cumQty(final long value) { this.cumQty = value; }

    /// Sets the remaining open quantity.
    /// @param value the remaining open quantity
    public void leavesQty(final long value) { this.leavesQty = value; }

    /// Sets the average fill price.
    /// @param value the average fill price
    public void avgPx(final long value) { this.avgPx = value; }

    /// Marks a fill on this report.
    ///
    /// @param lastPxValue  the last fill price
    /// @param lastQtyValue the last fill quantity
    public void fill(final long lastPxValue, final long lastQtyValue) {
        this.lastPx = lastPxValue;
        this.lastQty = lastQtyValue;
        this.hasFill = true;
    }

    /// Sets the fill id for `TradeReportID` (sets the presence flag).
    /// @param value the fill id for `TradeReportID` (sets the presence flag)
    public void tradeReportId(final long value) {
        this.tradeReportId = value;
        this.hasTradeReportId = true;
    }

    /// Sets the `Account` (sets the presence flag).
    /// @param value the `Account` (sets the presence flag)
    public void account(final CharSequence value) {
        this.account = value;
        this.hasAccount = true;
    }

    /// Sets the `ExecInst` flags bitmask.
    /// @param value the `ExecInst` flags bitmask
    public void execInstFlags(final int value) { this.execInstFlags = value; }

    /// Sets the peg state.
    ///
    /// @param pegTypeValue   the `PegType` wire byte
    /// @param pegOffsetValue the signed peg tick offset
    /// @param pegLimitValue  the peg price cap
    public void peg(final byte pegTypeValue, final int pegOffsetValue, final long pegLimitValue) {
        this.pegType = pegTypeValue;
        this.pegOffset = pegOffsetValue;
        this.pegLimitPrice = pegLimitValue;
    }

    /// Sets the `Text` (sets the presence flag).
    /// @param value the `Text` (sets the presence flag)
    public void text(final CharSequence value) {
        this.text = value;
        this.hasText = true;
    }

    // --- OeExecReportView ---

    @Override public long orderId() { return orderId; }

    @Override public CharSequence execId() { return execId; }

    @Override public OeExecType execType() { return execType; }

    @Override public OeOrdStatus ordStatus() { return ordStatus; }

    @Override public CharSequence clOrdId() { return clOrdId; }

    @Override public boolean hasOrigClOrdId() { return hasOrigClOrdId; }

    @Override public CharSequence origClOrdId() { return origClOrdId; }

    @Override public boolean hasExecRefId() { return hasExecRefId; }

    @Override public long execRefId() { return execRefId; }

    @Override public CharSequence symbol() { return symbol; }

    @Override public int side() { return side; }

    @Override public int orderType() { return orderType; }

    @Override public long orderQty() { return orderQty; }

    @Override public boolean hasPrice() { return hasPrice; }

    @Override public long price() { return price; }

    @Override public int timeInForce() { return timeInForce; }

    @Override public boolean hasStopPx() { return hasStopPx; }

    @Override public long stopPx() { return stopPx; }

    @Override public CharSequence expireDate() { return expireDate; }

    @Override public long cumQty() { return cumQty; }

    @Override public long leavesQty() { return leavesQty; }

    @Override public long avgPx() { return avgPx; }

    @Override public boolean hasFill() { return hasFill; }

    @Override public long lastPx() { return lastPx; }

    @Override public long lastQty() { return lastQty; }

    @Override public boolean hasTradeReportId() { return hasTradeReportId; }

    @Override public long tradeReportId() { return tradeReportId; }

    @Override public boolean hasAccount() { return hasAccount; }

    @Override public CharSequence account() { return account; }

    @Override public int execInstFlags() { return execInstFlags; }

    @Override public byte pegType() { return pegType; }

    @Override public int pegOffset() { return pegOffset; }

    @Override public long pegLimitPrice() { return pegLimitPrice; }

    @Override public boolean hasText() { return hasText; }

    @Override public CharSequence text() { return text; }
}
