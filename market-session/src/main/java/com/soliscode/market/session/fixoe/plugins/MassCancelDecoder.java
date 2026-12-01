/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.fixoe.spi.OeMassCancelRequestType;
import com.soliscode.market.api.fixoe.spi.OeMassCancelSide;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem.Kind;
import com.soliscode.market.api.fixoe.spi.OeSide;

import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/// The FIX dialects' decoder and view of an `OrderMassCancelRequest (35=q)` (Feature 040 §6.3). A
/// field that narrows the request is used or refused: ignored, it would cancel orders the client
/// meant to keep. Each dialect says which fields it refuses, and what else it finds wrong.
///
/// When a field comes more than once its last value is used, but one that is refused is refused
/// wherever it comes: so is a name of the instrument that is empty or too long.
///
/// Thread safety: not thread-safe; one per plugin, on the library's poll thread.
public abstract class MassCancelDecoder implements OeMassCancelView, FieldWalk.Fields {

    /// The most characters of a ClOrdID that an answer to a mass cancel has. An answer must fit in
    /// the dialects' 8 KiB body (Feature 040 §6.3).
    public static final int MAX_CL_ORD_ID = 1024;

    private static final int TAG_CL_ORD_ID = 11;
    private static final int TAG_SECURITY_ID_SOURCE = 22;
    private static final int TAG_SECURITY_ID = 48;
    private static final int TAG_SIDE = 54;
    private static final int TAG_SYMBOL = 55;
    private static final int TAG_MASS_CANCEL_REQUEST_TYPE = 530;
    private static final char ONE_SECURITY = '1';
    private static final char ALL_ORDERS = '7';
    // the usual values, made once: decoding must not allocate
    private static final OeMassCancelRequestType TYPE_ONE_SECURITY = OeMassCancelRequestType.of("1");
    private static final OeMassCancelRequestType TYPE_ALL_ORDERS = OeMassCancelRequestType.of("7");
    private static final OeMassCancelSide BUY = OeMassCancelSide.of(OeSide.BUY);
    private static final OeMassCancelSide SELL = OeMassCancelSide.of(OeSide.SELL);
    private static final OeMassCancelSide SELL_SHORT = OeMassCancelSide.of(OeSide.SELL_SHORT);
    private static final OeMassCancelSide SELL_SHORT_EXEMPT = OeMassCancelSide.of(OeSide.SELL_SHORT_EXEMPT);
    private static final String MASS_CANCEL_REQUEST_TYPE = "MassCancelRequestType";
    private static final String SIDE = "Side";

    private final RefusedFields refusedAlways;
    private final RefusedFields refusedForAllOrders;
    private final AsciiField symbol = new AsciiField();
    private final AsciiField securityId = new AsciiField();
    private final AsciiField securityIdSource = new AsciiField();
    private final AsciiField clOrdId = new AsciiField(MAX_CL_ORD_ID);
    private OeMassCancelRequestType type = OeMassCancelRequestType.MISSING;
    private OeMassCancelSide side = OeMassCancelSide.ABSENT;
    private @Nullable OeRequestProblem always;
    // the first field refused on type 7 alone; its problem is made only for a request that has one
    private @Nullable String forAllOrdersName;
    private int forAllOrdersTag;
    private boolean forAllOrdersFirst;
    private boolean badSymbol;
    private boolean badSecurityId;
    private boolean badSecurityIdSource;

    /// Creates the decoder.
    ///
    /// @param refusedAlwaysArg the fields refused on every request
    /// @param refusedForAllOrdersArg the fields refused on one of type 7 alone
    protected MassCancelDecoder(final RefusedFields refusedAlwaysArg, final RefusedFields refusedForAllOrdersArg) {
        this.refusedAlways = refusedAlwaysArg;
        this.refusedForAllOrders = refusedForAllOrdersArg;
    }

    /// Starts on a message.
    public void start() {
        symbol.reset();
        securityId.reset();
        securityIdSource.reset();
        clOrdId.reset();
        type = OeMassCancelRequestType.MISSING;
        side = OeMassCancelSide.ABSENT;
        always = null;
        forAllOrdersName = null;
        forAllOrdersTag = 0;
        forAllOrdersFirst = false;
        badSymbol = false;
        badSecurityId = false;
        badSecurityIdSource = false;
    }

    @Override
    public void onField(final int tag, final MutableAsciiBuffer buffer, final int offset, final int length) {
        refuse(tag);
        switch (tag) {
            case TAG_SYMBOL -> {
                symbol.set(buffer, offset, length);
                badSymbol |= emptyOrTooLong(length);
            }
            case TAG_SECURITY_ID -> {
                securityId.set(buffer, offset, length);
                badSecurityId |= emptyOrTooLong(length);
            }
            case TAG_SECURITY_ID_SOURCE -> {
                securityIdSource.set(buffer, offset, length);
                badSecurityIdSource |= emptyOrTooLong(length);
            }
            case TAG_CL_ORD_ID -> clOrdId.set(buffer, offset, length);
            case TAG_SIDE -> readSide(buffer, offset, length);
            case TAG_MASS_CANCEL_REQUEST_TYPE -> type = readType(buffer, offset, length);
            default -> {
                // refused above, or informational
            }
        }
    }

    /// One byte as a character, 0 to 255, so that an answer writes the byte that was sent.
    private static char byteAt(final MutableAsciiBuffer buffer, final int offset) {
        return (char) (buffer.getByte(offset) & 0xFF);
    }

    private static OeMassCancelRequestType readType(final MutableAsciiBuffer buffer, final int offset,
            final int length) {
        if (length != 1) {
            return OeMassCancelRequestType.of(buffer.getAscii(offset, length));
        }
        char value = byteAt(buffer, offset);
        return switch (value) {
            case ONE_SECURITY -> TYPE_ONE_SECURITY;
            case ALL_ORDERS -> TYPE_ALL_ORDERS;
            default -> OeMassCancelRequestType.of(String.valueOf(value));
        };
    }

    private void readSide(final MutableAsciiBuffer buffer, final int offset, final int length) {
        char value = length == 1 ? byteAt(buffer, offset) : 0;
        side = switch (value) {
            case '1' -> BUY;
            case '2' -> SELL;
            case '5' -> SELL_SHORT;
            case '6' -> SELL_SHORT_EXEMPT;
            default -> OeMassCancelSide.INVALID;
        };
        if (always == null && value != '1' && value != '2') {
            // a longer value is not kept: it could make a report too long to send
            always = length == 1 ? new OeRequestProblem(Kind.UNSUPPORTED_VALUE, SIDE, TAG_SIDE, String.valueOf(value))
                    : new OeRequestProblem(Kind.INVALID_VALUE, SIDE, TAG_SIDE, null);
        }
    }

    /// Keeps the first field refused on every request, and the first refused on one of type 7,
    /// whose type may come after it, and which of the two came first.
    private void refuse(final int tag) {
        if (always == null) {
            String name = refusedAlways.name(tag);
            always = name != null ? new OeRequestProblem(Kind.UNSUPPORTED_FIELD, name, tag, null) : null;
        }
        if (forAllOrdersName == null) {
            String name = refusedForAllOrders.name(tag);
            if (name != null) {
                forAllOrdersName = name;
                forAllOrdersTag = tag;
                forAllOrdersFirst = always == null;
            }
        }
    }

    /// What the dialect finds wrong with the type itself, which is answered before anything else.
    ///
    /// @return the problem, or `null`
    protected @Nullable OeRequestProblem typeProblem() {
        return null;
    }

    /// What the dialect finds wrong with the message, which is answered before any one field.
    ///
    /// @return the problem, or `null`
    protected abstract @Nullable OeRequestProblem messageProblem();

    /// What the dialect finds wrong with a type of one character, which is answered last.
    ///
    /// @param value the type
    /// @return whether the dialect refuses it; if not, the platform does when it must
    protected boolean refusesType(final char value) {
        return false;
    }

    @Override
    public final @Nullable OeRequestProblem problem() {
        if (typeProblem() != null) { // first, with the next two: no 35=r can be written for them
            return typeProblem();
        }
        if (type.state() == OeMassCancelRequestType.State.MISSING) {
            return typeProblem(Kind.MISSING_FIELD, null);
        }
        if (type.state() == OeMassCancelRequestType.State.TOO_LONG) {
            return typeProblem(Kind.INVALID_VALUE, null);
        }
        if (messageProblem() != null) {
            return messageProblem();
        }
        OeRequestProblem field = fieldProblem();
        if (field != null) {
            return field;
        }
        return refusesType(type.value()) ? typeProblem(Kind.UNSUPPORTED_VALUE, type.raw()) : null;
    }

    private @Nullable OeRequestProblem fieldProblem() {
        String name = forAllOrdersName;
        if (name != null && type.value() == ALL_ORDERS && (forAllOrdersFirst || always == null)) {
            return new OeRequestProblem(Kind.UNSUPPORTED_FIELD, name, forAllOrdersTag, null);
        }
        if (always != null) {
            return always;
        }
        if (badSymbol) {
            return new OeRequestProblem(Kind.INVALID_VALUE, "Symbol", TAG_SYMBOL, null);
        }
        if (badSecurityId) {
            return new OeRequestProblem(Kind.INVALID_VALUE, "SecurityID", TAG_SECURITY_ID, null);
        }
        return badSecurityIdSource
                ? new OeRequestProblem(Kind.INVALID_VALUE, "SecurityIDSource", TAG_SECURITY_ID_SOURCE, null) : null;
    }

    /// Whether a name of the instrument is refused. Taken as absent, an empty one could remove the
    /// filter. [AsciiField] cuts a long one short, and it could then name another instrument, whose
    /// orders would be cancelled.
    private static boolean emptyOrTooLong(final int length) {
        return length == 0 || length > AsciiField.CAPACITY;
    }

    private static OeRequestProblem typeProblem(final Kind kind, final @Nullable String value) {
        return new OeRequestProblem(kind, MASS_CANCEL_REQUEST_TYPE, TAG_MASS_CANCEL_REQUEST_TYPE, value);
    }

    @Override public final CharSequence clOrdId() { return clOrdId; }

    @Override public final OeMassCancelRequestType massCancelRequestType() { return type; }

    @Override public final OeMassCancelSide side() { return side; }

    @Override public final boolean hasSymbol() { return symbol.length() > 0; }

    @Override public final CharSequence symbol() { return symbol; }

    @Override public final CharSequence securityId() { return securityId; }

    @Override public final CharSequence securityIdSource() { return securityIdSource; }
}
