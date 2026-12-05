/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins.fix50sp2standard;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.api.fixoe.spi.OeCancelReplaceView;
import com.soliscode.market.api.fixoe.spi.OeDecimals;
import com.soliscode.market.api.fixoe.spi.OeExecInst;
import com.soliscode.market.api.fixoe.spi.OeOrdType;
import com.soliscode.market.api.fixoe.spi.OePriceType;
import com.soliscode.market.api.fixoe.spi.OeQtyType;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem.Kind;
import com.soliscode.market.api.fixoe.spi.OeSide;
import com.soliscode.market.api.fixoe.spi.OeTimeInForce;
import com.soliscode.market.session.fixoe.OeExecInsts;
import com.soliscode.market.session.fixoe.plugins.AsciiField;
import com.soliscode.market.session.fixoe.plugins.ContractMultiplierField;
import com.soliscode.market.session.fixoe.plugins.FieldWalk;
import com.soliscode.market.session.fixoe.plugins.PriceTypeField;
import com.soliscode.market.session.fixoe.plugins.QtyTypeField;
import com.soliscode.market.session.fixoe.plugins.RefusedFields;
import com.soliscode.market.session.fixoe.plugins.TradingSessionFields;

import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/// Decoder and view for `NewOrderSingle (35=D)` and `OrderCancelReplaceRequest (35=G)` in FIX 5.0
/// SP2 (Feature 040 §6.2). Its codes have SP2's meanings, not the venue's or FIX 4.4's: `M` and `C`
/// are not market on open and on close, `59=7` is at the close, and `18=Z` is cancel if not best.
///
/// It reports one problem: a missing required field, then an unsupported field or value, the first
/// in the message, then a number it cannot read (or an `OrderQty (38)` that is not more than 0).
///
/// Thread safety: not thread-safe; one per plugin, on the library's poll thread.
final class Fix50Sp2OrderDecoder implements OeCancelReplaceView, FieldWalk.Fields {

    private static final int TAG_ACCOUNT = 1;
    private static final int TAG_CL_ORD_ID = 11;
    private static final int TAG_EXEC_INST = 18;
    private static final int TAG_HANDL_INST = 21;
    private static final int TAG_SECURITY_ID_SOURCE = 22;
    private static final int TAG_ORDER_QTY = 38;
    private static final int TAG_ORD_TYPE = 40;
    private static final int TAG_ORIG_CL_ORD_ID = 41;
    private static final int TAG_PRICE = 44;
    private static final int TAG_SECURITY_ID = 48;
    private static final int TAG_SIDE = 54;
    private static final int TAG_SYMBOL = 55;
    private static final int TAG_TIME_IN_FORCE = 59;
    private static final int TAG_STOP_PX = 99;
    private static final int TAG_MIN_QTY = 110;
    private static final int TAG_MAX_FLOOR = 111;
    private static final int TAG_EXPIRE_TIME = 126;
    private static final int TAG_EXPIRE_DATE = 432;
    private static final int TAG_DISPLAY_QTY = 1138;
    private static final int TAG_THROTTLE_INST = 1685;
    private static final int TAG_PRICE_TYPE = 423;
    private static final int TAG_QTY_TYPE = 854;
    private static final int TAG_CONTRACT_MULTIPLIER = 231;
    private static final int HANDL_INST_OTHER = -1;

    private final AsciiField symbol = new AsciiField();
    private final AsciiField securityId = new AsciiField();
    private final AsciiField securityIdSource = new AsciiField();
    private final AsciiField clOrdId = new AsciiField();
    private final AsciiField origClOrdId = new AsciiField();
    private final AsciiField account = new AsciiField();
    private final AsciiField expireDate = new AsciiField();
    private final AsciiField expireTime = new AsciiField();
    private final AsciiField execInst = new AsciiField();
    private final AsciiField priceType = new AsciiField(PriceTypeField.CAPACITY);
    private final AsciiField qtyType = new AsciiField(QtyTypeField.CAPACITY);
    private final AsciiField contractMultiplier = new AsciiField(ContractMultiplierField.CAPACITY);
    private final TradingSessionFields tradingSessions = new TradingSessionFields(); // T-0485
    private final Fix50Sp2Repeats newOrderRepeats = Fix50Sp2Repeats.newOrder();
    private final Fix50Sp2Repeats replaceRepeats = Fix50Sp2Repeats.replace();
    private Fix50Sp2Repeats repeats = newOrderRepeats;
    private RefusedFields refused = Fix50Sp2Fields.NEW_ORDER;
    private OeSide side = OeSide.UNKNOWN;
    private int rawSide;
    private boolean hasSide;
    private OeOrdType ordType = OeOrdType.UNKNOWN;
    private int rawOrdType;
    private boolean hasOrdType;
    private OeTimeInForce tif = OeTimeInForce.UNKNOWN;
    private int rawTif;
    private boolean hasTif;
    private int execInstFlags;
    private int handlInst;
    private boolean hasHandlInst;
    private long price;
    private boolean hasPrice;
    private long stopPx;
    private boolean hasStopPx;
    private long orderQty;
    private boolean hasOrderQty;
    private long maxFloor;
    private boolean hasMaxFloor;
    private long displayQty;
    private boolean hasDisplayQty;
    private long minQty;
    private boolean hasMinQty;
    private int throttleInst;
    private boolean hasThrottleInst;
    private @Nullable OeRequestProblem unsupported;
    private @Nullable OeRequestProblem unreadable;
    private @Nullable String inexact;
    private boolean inexactTooLarge;

    /// Starts on a message.
    ///
    /// @param refusedArg the fields it refuses
    void start(final RefusedFields refusedArg) {
        refused = refusedArg;
        repeats = refusedArg == Fix50Sp2Fields.REPLACE ? replaceRepeats : newOrderRepeats;
        repeats.start();
        symbol.reset();
        securityId.reset();
        securityIdSource.reset();
        clOrdId.reset();
        origClOrdId.reset();
        account.reset();
        expireDate.reset();
        expireTime.reset();
        execInst.reset();
        priceType.reset();
        qtyType.reset();
        contractMultiplier.reset();
        tradingSessions.reset();
        side = OeSide.UNKNOWN;
        rawSide = 0;
        hasSide = false;
        ordType = OeOrdType.UNKNOWN;
        rawOrdType = 0;
        hasOrdType = false;
        tif = OeTimeInForce.UNKNOWN;
        rawTif = 0;
        hasTif = false;
        execInstFlags = ExecInstFlags.NONE;
        handlInst = 0;
        hasHandlInst = false;
        startNumbers();
        unsupported = null;
        unreadable = null;
        inexact = null;
        inexactTooLarge = false;
    }

    private void startNumbers() {
        price = 0L;
        hasPrice = false;
        stopPx = 0L;
        hasStopPx = false;
        orderQty = 0L;
        hasOrderQty = false;
        maxFloor = 0L;
        hasMaxFloor = false;
        displayQty = 0L;
        hasDisplayQty = false;
        minQty = 0L;
        hasMinQty = false;
        throttleInst = 0;
        hasThrottleInst = false;
    }

    /// A malformed field ends the trading-session group, as any other field does (T-0485, Codex's MR review).
    @Override
    public void onMalformed() {
        tradingSessions.onOtherField();
    }

    @Override
    public void onField(final int tag, final MutableAsciiBuffer buffer, final int offset, final int length) {
        repeats.field(tag);
        String refusedName = refused.name(tag);
        if (refusedName != null) {
            tradingSessions.onOtherField(); // T-0485: it ends the group
            if (unsupported == null) {
                unsupported = new OeRequestProblem(Kind.UNSUPPORTED_FIELD, refusedName, tag, null);
            }
        } else if (!tradingSessions.read(tag, buffer, offset, length) && !text(tag, buffer, offset, length)
                && !code(tag, buffer, offset, length) && length > 0) {
            number(tag, buffer, offset, length);
        }
    }

    /// Keeps a text field.
    ///
    /// @return whether the tag is one
    private boolean text(final int tag, final MutableAsciiBuffer buffer, final int offset, final int length) {
        switch (tag) {
            case TAG_SYMBOL -> symbol.set(buffer, offset, length);
            case TAG_SECURITY_ID -> securityId.set(buffer, offset, length);
            case TAG_SECURITY_ID_SOURCE -> securityIdSource.set(buffer, offset, length);
            case TAG_CL_ORD_ID -> clOrdId.set(buffer, offset, length);
            case TAG_ORIG_CL_ORD_ID -> origClOrdId.set(buffer, offset, length);
            case TAG_ACCOUNT -> account.set(buffer, offset, length);
            case TAG_EXPIRE_DATE -> expireDate.set(buffer, offset, length);
            case TAG_EXPIRE_TIME -> expireTime.set(buffer, offset, length);
            case TAG_PRICE_TYPE -> priceType(buffer, offset, length);
            case TAG_QTY_TYPE -> qtyType(buffer, offset, length);
            case TAG_CONTRACT_MULTIPLIER -> contractMultiplier(buffer, offset, length);
            default -> {
                return false;
            }
        }
        return true;
    }

    /// Reads `PriceType (423)` (T-0482, Feature 040 §6.4). Unlike every other field here, an empty one
    /// is not missing: it is unreadable, because a missing type would read the prices in the
    /// instrument's own basis.
    private void priceType(final MutableAsciiBuffer buffer, final int offset, final int length) {
        priceType.set(buffer, offset, length);
        if (!PriceTypeField.readable(priceType)) {
            unreadable("PriceType", TAG_PRICE_TYPE, buffer, offset, length);
        }
    }

    /// Reads `QtyType (854)` (T-0483, Feature 040 §6.5). Like `PriceType (423)`, an empty one is not
    /// missing: it is unreadable, because a missing type would count the quantities as contracts.
    private void qtyType(final MutableAsciiBuffer buffer, final int offset, final int length) {
        qtyType.set(buffer, offset, length);
        if (!QtyTypeField.readable(qtyType)) {
            unreadable("QtyType", TAG_QTY_TYPE, buffer, offset, length);
        }
    }

    /// Reads `ContractMultiplier (231)` (T-0483, Feature 040 §6.5). An empty one is unreadable, not
    /// missing, like 854's.
    private void contractMultiplier(final MutableAsciiBuffer buffer, final int offset, final int length) {
        contractMultiplier.set(buffer, offset, length);
        if (!ContractMultiplierField.readable(contractMultiplier)) {
            unreadable("ContractMultiplier", TAG_CONTRACT_MULTIPLIER, buffer, offset, length);
        }
    }

    /// Reads a code. An empty one is missing, and one of several characters is never read as another.
    ///
    /// @return whether the tag is a code's
    private boolean code(final int tag, final MutableAsciiBuffer buffer, final int offset, final int length) {
        char c = length == 1 ? (char) (buffer.getByte(offset) & 0xFF) : 0;
        switch (tag) {
            case TAG_SIDE -> {
                hasSide = length > 0;
                side = Fix50Sp2Codes.side(c);
                rawSide = Fix50Sp2Codes.raw(c);
                unsupportedValue(hasSide && side == OeSide.UNKNOWN, "Side", tag, buffer, offset, length);
            }
            case TAG_ORD_TYPE -> {
                hasOrdType = length > 0;
                ordType = Fix50Sp2Codes.ordType(c);
                rawOrdType = Fix50Sp2Codes.raw(c);
                unsupportedValue(hasOrdType && ordType == OeOrdType.UNKNOWN, "OrdType", tag, buffer, offset,
                        length);
            }
            case TAG_TIME_IN_FORCE -> {
                hasTif = length > 0;
                tif = Fix50Sp2Codes.timeInForce(c);
                rawTif = Fix50Sp2Codes.raw(c);
                unsupportedValue(hasTif && tif == OeTimeInForce.UNKNOWN, "TimeInForce", tag, buffer, offset,
                        length);
            }
            case TAG_EXEC_INST -> execInst(buffer, offset, length);
            case TAG_HANDL_INST -> {
                hasHandlInst = length > 0;
                handlInst = c >= '0' && c <= '9' ? c - '0' : HANDL_INST_OTHER;
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    private void unsupportedValue(final boolean is, final String name, final int tag,
            final MutableAsciiBuffer buffer, final int offset, final int length) {
        if (is && unsupported == null) {
            unsupported = new OeRequestProblem(Kind.UNSUPPORTED_VALUE, name, tag, buffer.getAscii(offset, length));
        }
    }

    /// Reads every instruction, each one character, with spaces between. The first that is not
    /// supported is the problem.
    private void execInst(final MutableAsciiBuffer buffer, final int offset, final int length) {
        execInst.set(buffer, offset, length);
        execInstFlags = ExecInstFlags.NONE;
        int at = offset;
        final int end = offset + length;
        while (at < end) {
            int stop = at;
            while (stop < end && buffer.getByte(stop) != ' ') {
                stop++;
            }
            if (stop > at) {
                OeExecInst instruction = stop - at == 1
                        ? Fix50Sp2Codes.execInst((char) (buffer.getByte(at) & 0xFF)) : OeExecInst.UNKNOWN;
                unsupportedValue(instruction == OeExecInst.UNKNOWN, "ExecInst", TAG_EXEC_INST, buffer, at,
                        stop - at);
                execInstFlags |= OeExecInsts.flag(instruction);
            }
            at = stop + 1;
        }
    }

    /// Reads a number, which is not empty. One that cannot be read is a problem, never a value.
    private void number(final int tag, final MutableAsciiBuffer buffer, final int offset, final int length) {
        switch (tag) {
            case TAG_PRICE -> {
                price = exact("Price", tag, buffer, offset, length, OeDecimals.PRICE_DECIMALS);
                hasPrice = true;
            }
            case TAG_STOP_PX -> {
                stopPx = exact("StopPx", tag, buffer, offset, length, OeDecimals.PRICE_DECIMALS);
                hasStopPx = true;
            }
            case TAG_ORDER_QTY -> orderQty(buffer, offset, length);
            case TAG_MIN_QTY -> {
                minQty = exact("MinQty", tag, buffer, offset, length, 0);
                hasMinQty = true;
            }
            case TAG_MAX_FLOOR -> {
                maxFloor = exact("MaxFloor", tag, buffer, offset, length, 0);
                hasMaxFloor = true;
            }
            case TAG_DISPLAY_QTY -> {
                displayQty = exact("DisplayQty", tag, buffer, offset, length, 0);
                hasDisplayQty = true;
            }
            case TAG_THROTTLE_INST -> {
                long read = Fix50Sp2Number.read(buffer, offset, length, 0);
                boolean is = OeDecimals.isValue(read) && read >= 0 && read <= Integer.MAX_VALUE;
                throttleInst = is ? (int) read : 0;
                hasThrottleInst = is;
                if (!is) {
                    unreadable("ThrottleInst", tag, buffer, offset, length);
                }
            }
            default -> {
                // informational, or not a field of the message
            }
        }
    }

    /// Reads `OrderQty (38)`, which must be more than 0 (the user's decision): the venue's shared checks
    /// refuse 0 only when the instrument has a minimum. One with a fraction or too large to hold
    /// keeps its own text, unless it is negative.
    private void orderQty(final MutableAsciiBuffer buffer, final int offset, final int length) {
        orderQty = exact("OrderQty", TAG_ORDER_QTY, buffer, offset, length, 0);
        hasOrderQty = true;
        boolean zero = Fix50Sp2Number.read(buffer, offset, length, 0) == 0L;
        if (zero || buffer.getByte(offset) == '-') {
            unreadable("OrderQty", TAG_ORDER_QTY, buffer, offset, length);
        }
    }

    /// A number, exactly; else 0, and the first of each kind of failure is kept.
    private long exact(final String name, final int tag, final MutableAsciiBuffer buffer, final int offset,
            final int length, final int decimals) {
        long value = Fix50Sp2Number.read(buffer, offset, length, decimals);
        if (value == Fix50Sp2Number.UNREADABLE) { // first: it would pass for a value
            unreadable(name, tag, buffer, offset, length);
            return 0L;
        }
        if (OeDecimals.isValue(value)) {
            return value;
        }
        if (inexact == null) {
            String sent = buffer.getAscii(offset, length);
            inexactTooLarge = value == OeDecimals.TOO_LARGE;
            inexact = inexactTooLarge ? OeDecimals.tooLarge(name, sent)
                    : decimals == 0 ? OeDecimals.notWhole(name, sent) : OeDecimals.tooManyDecimals(name, sent);
        }
        return 0L;
    }

    private void unreadable(final String name, final int tag, final MutableAsciiBuffer buffer, final int offset,
            final int length) {
        if (unreadable == null) {
            unreadable = new OeRequestProblem(Kind.INVALID_VALUE, name, tag, buffer.getAscii(offset, length));
        }
    }

    @Override
    public @Nullable OeRequestProblem problem() {
        if (repeats.problem() != null) { // first: the other problems could be with either value
            return repeats.problem();
        }
        if (!hasOrdType) {
            return missing("OrdType", TAG_ORD_TYPE);
        }
        if (!hasSide) {
            return missing("Side", TAG_SIDE);
        }
        if (!hasOrderQty) {
            return missing("OrderQty", TAG_ORDER_QTY);
        }
        return unsupported != null ? unsupported : unreadable;
    }

    private static OeRequestProblem missing(final String name, final int tag) {
        return new OeRequestProblem(Kind.MISSING_FIELD, name, tag, null);
    }

    @Override public CharSequence clOrdId() { return clOrdId; }

    @Override public CharSequence origClOrdId() { return origClOrdId; }

    @Override public boolean hasSymbol() { return symbol.length() > 0; }

    @Override public CharSequence symbol() { return symbol; }

    @Override public CharSequence securityId() { return securityId; }

    @Override public CharSequence securityIdSource() { return securityIdSource; }

    @Override public OeSide side() { return side; }

    @Override public int rawSide() { return rawSide; }

    @Override public boolean hasOrderType() { return hasOrdType; }

    @Override public OeOrdType orderType() { return ordType; }

    @Override public int rawOrderType() { return rawOrdType; }

    @Override public boolean hasHandlInst() { return hasHandlInst; }

    @Override public int handlInst() { return handlInst; }

    @Override public boolean hasTimeInForce() { return hasTif; }

    @Override public OeTimeInForce timeInForce() { return tif; }

    @Override public int rawTimeInForce() { return rawTif; }

    @Override public boolean hasPrice() { return hasPrice; }

    @Override public long price() { return price; }

    @Override public boolean hasStopPx() { return hasStopPx; }

    @Override public long stopPx() { return stopPx; }

    @Override public long orderQty() { return orderQty; }

    @Override public boolean hasDisplayQty() { return hasDisplayQty || hasMaxFloor; }

    @Override public long displayQty() { return hasDisplayQty ? displayQty : maxFloor; }

    @Override public boolean hasMinQty() { return hasMinQty; }

    @Override public long minQty() { return minQty; }

    @Override public boolean hasAccount() { return account.length() > 0; }

    @Override public CharSequence account() { return account; }

    @Override public boolean hasExecInst() { return execInst.length() > 0; }

    @Override
    public boolean execInst(final OeExecInst instruction) {
        return OeExecInsts.has(execInstFlags, instruction);
    }

    @Override public CharSequence rawExecInst() { return execInst; }

    @Override public boolean hasPriceType() { return priceType.present(); }

    @Override public OePriceType priceType() { return PriceTypeField.of(priceType); }

    @Override public CharSequence rawPriceType() { return priceType; }

    @Override public boolean hasQtyType() { return qtyType.present(); }

    @Override public OeQtyType qtyType() { return QtyTypeField.of(qtyType); }

    @Override public CharSequence rawQtyType() { return qtyType; }

    @Override public boolean hasContractMultiplier() { return contractMultiplier.present(); }

    @Override public CharSequence rawContractMultiplier() { return contractMultiplier; }

    @Override public int noTradingSessionsCount() { return tradingSessions.noTradingSessionsCount(); }

    @Override public CharSequence rawNoTradingSessions() { return tradingSessions.rawNoTradingSessions(); }

    @Override public int tradingSessionIdCount() { return tradingSessions.tradingSessionIdCount(); }

    @Override public CharSequence rawTradingSessionId() { return tradingSessions.rawTradingSessionId(); }

    @Override public int tradingSessionSubIdCount() { return tradingSessions.tradingSessionSubIdCount(); }

    @Override public CharSequence rawTradingSessionSubId() { return tradingSessions.rawTradingSessionSubId(); }

    @Override public boolean tradingSessionsInPlace() { return tradingSessions.inPlace(); }

    @Override public boolean hasPegPriceType() { return false; }

    @Override public int pegPriceType() { return 0; }

    @Override public boolean hasPegOffset() { return false; }

    @Override public int pegOffset() { return 0; }

    @Override public boolean hasPegLimitPrice() { return false; }

    @Override public long pegLimitPrice() { return 0L; }

    @Override public boolean hasExpireDate() { return expireDate.length() > 0; }

    @Override public CharSequence expireDate() { return expireDate; }

    @Override public boolean hasExpireTime() { return expireTime.length() > 0; }

    @Override public CharSequence expireTime() { return expireTime; }

    @Override public boolean hasThrottleInst() { return hasThrottleInst; }

    @Override public int throttleInst() { return throttleInst; }

    @Override public @Nullable String inexactValue() { return inexact; }

    @Override public boolean inexactValueTooLarge() { return inexactTooLarge; }
}
