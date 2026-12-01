/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins.fix50sp2standard;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.fixoe.spi.OeCancelView;
import com.soliscode.market.api.fixoe.spi.OeDecimals;
import com.soliscode.market.api.fixoe.spi.OeMassCancelRequestType;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem.Kind;
import com.soliscode.market.api.fixoe.spi.OeUserRequestView;
import com.soliscode.market.session.fixoe.plugins.AsciiField;

import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/// The FIX 5.0 SP2 decoders, each also its message's view, of an `OrderCancelRequest (35=F)`, an
/// `OrderMassCancelRequest (35=q)` and a `UserRequest (35=BE)` (Feature 040 §6.2).
///
/// Thread safety: not thread-safe; one of each per plugin, on the library's poll thread.
final class Fix50Sp2OtherDecoders {

    private static final int TAG_CL_ORD_ID = 11;
    private static final int TAG_SECURITY_ID_SOURCE = 22;
    private static final int TAG_ORIG_CL_ORD_ID = 41;
    private static final int TAG_SECURITY_ID = 48;
    private static final int TAG_SYMBOL = 55;
    private static final int TAG_MASS_CANCEL_REQUEST_TYPE = 530;
    private static final int TAG_USERNAME = 553;
    private static final int TAG_USER_REQUEST_ID = 923;
    private static final int TAG_USER_REQUEST_TYPE = 924;
    private static final String MASS_CANCEL_REQUEST_TYPE = "MassCancelRequestType";

    private Fix50Sp2OtherDecoders() {
    }

    /// `OrderCancelRequest (35=F)`.
    static final class Cancel implements OeCancelView, Fix50Sp2Walk.Fields {
        private final AsciiField symbol = new AsciiField();
        private final AsciiField securityId = new AsciiField();
        private final AsciiField securityIdSource = new AsciiField();
        private final AsciiField clOrdId = new AsciiField();
        private final AsciiField origClOrdId = new AsciiField();
        private final Fix50Sp2Repeats repeats = Fix50Sp2Repeats.cancel();

        void start() {
            repeats.start();
            symbol.reset();
            securityId.reset();
            securityIdSource.reset();
            clOrdId.reset();
            origClOrdId.reset();
        }

        @Override
        public void onField(final int tag, final MutableAsciiBuffer buffer, final int offset, final int length) {
            repeats.field(tag);
            switch (tag) {
                case TAG_SYMBOL -> symbol.set(buffer, offset, length);
                case TAG_SECURITY_ID -> securityId.set(buffer, offset, length);
                case TAG_SECURITY_ID_SOURCE -> securityIdSource.set(buffer, offset, length);
                case TAG_CL_ORD_ID -> clOrdId.set(buffer, offset, length);
                case TAG_ORIG_CL_ORD_ID -> origClOrdId.set(buffer, offset, length);
                default -> {
                    // not a cancel field this dialect reads
                }
            }
        }

        @Override public CharSequence clOrdId() { return clOrdId; }

        @Override public CharSequence origClOrdId() { return origClOrdId; }

        @Override public CharSequence symbol() { return symbol; }

        @Override public CharSequence securityId() { return securityId; }

        @Override public CharSequence securityIdSource() { return securityIdSource; }

        @Override public @Nullable OeRequestProblem problem() { return repeats.problem(); }
    }

    /// `OrderMassCancelRequest (35=q)`. A field that narrows it and the venue does not use is
    /// refused: ignored, it would cancel orders the client meant to keep.
    static final class MassCancel implements OeMassCancelView, Fix50Sp2Walk.Fields {
        private static final char ONE_SECURITY = '1';
        private static final char ALL_ORDERS = '7';

        private final AsciiField symbol = new AsciiField();
        private final AsciiField securityId = new AsciiField();
        private final AsciiField securityIdSource = new AsciiField();
        private final AsciiField clOrdId = new AsciiField();
        private final Fix50Sp2Repeats repeats = Fix50Sp2Repeats.massCancel();
        private final Fix50Sp2Repeats typeRepeats = Fix50Sp2Repeats.massCancelType();
        private OeMassCancelRequestType type = OeMassCancelRequestType.MISSING;
        private @Nullable OeRequestProblem always;
        private @Nullable OeRequestProblem forAllOrders;
        private boolean forAllOrdersFirst;

        void start() {
            repeats.start();
            typeRepeats.start();
            symbol.reset();
            securityId.reset();
            securityIdSource.reset();
            clOrdId.reset();
            type = OeMassCancelRequestType.MISSING;
            always = null;
            forAllOrders = null;
            forAllOrdersFirst = false;
        }

        @Override
        public void onField(final int tag, final MutableAsciiBuffer buffer, final int offset, final int length) {
            repeats.field(tag);
            typeRepeats.field(tag);
            refuse(tag);
            switch (tag) {
                case TAG_SYMBOL -> symbol.set(buffer, offset, length);
                case TAG_SECURITY_ID -> securityId.set(buffer, offset, length);
                case TAG_SECURITY_ID_SOURCE -> securityIdSource.set(buffer, offset, length);
                case TAG_CL_ORD_ID -> clOrdId.set(buffer, offset, length);
                case TAG_MASS_CANCEL_REQUEST_TYPE ->
                        type = OeMassCancelRequestType.of(buffer.getAscii(offset, length));
                default -> {
                    // refused above, or informational
                }
            }
        }

        /// Keeps the first field refused on every request, and the first refused on one of type 7,
        /// whose type may come after it, and which of the two came first.
        private void refuse(final int tag) {
            if (always == null) {
                String name = Fix50Sp2Fields.MASS_CANCEL.name(tag);
                always = name != null ? new OeRequestProblem(Kind.UNSUPPORTED_FIELD, name, tag, null) : null;
            }
            if (forAllOrders == null) {
                String name = Fix50Sp2Fields.MASS_CANCEL_ALL.name(tag);
                if (name != null) {
                    forAllOrders = new OeRequestProblem(Kind.UNSUPPORTED_FIELD, name, tag, null);
                    forAllOrdersFirst = always == null;
                }
            }
        }

        @Override
        public @Nullable OeRequestProblem problem() {
            if (typeRepeats.problem() != null) { // first, with the next two: no 35=r can be written for them
                return typeRepeats.problem();
            }
            if (type.state() == OeMassCancelRequestType.State.MISSING) {
                return type(Kind.MISSING_FIELD, null);
            }
            if (type.state() == OeMassCancelRequestType.State.TOO_LONG) {
                return type(Kind.INVALID_VALUE, type.raw());
            }
            if (repeats.problem() != null) {
                return repeats.problem();
            }
            boolean all = type.value() == ALL_ORDERS && forAllOrders != null;
            if (all && (forAllOrdersFirst || always == null)) {
                return forAllOrders;
            }
            if (always != null) {
                return always;
            }
            return type.value() == ONE_SECURITY || type.value() == ALL_ORDERS ? null
                    : type(Kind.UNSUPPORTED_VALUE, type.raw());
        }

        private static OeRequestProblem type(final Kind kind, final @Nullable String value) {
            return new OeRequestProblem(kind, MASS_CANCEL_REQUEST_TYPE, TAG_MASS_CANCEL_REQUEST_TYPE, value);
        }

        @Override public CharSequence clOrdId() { return clOrdId; }

        @Override public OeMassCancelRequestType massCancelRequestType() { return type; }

        @Override public boolean hasSymbol() { return symbol.length() > 0; }

        @Override public CharSequence symbol() { return symbol; }

        @Override public CharSequence securityId() { return securityId; }

        @Override public CharSequence securityIdSource() { return securityIdSource; }
    }

    /// `UserRequest (35=BE)`. It reads no password field.
    static final class UserRequest implements OeUserRequestView, Fix50Sp2Walk.Fields {
        private final AsciiField userRequestId = new AsciiField();
        private final AsciiField username = new AsciiField();
        private int userRequestType;

        void start() {
            userRequestId.reset();
            username.reset();
            userRequestType = 0;
        }

        @Override
        public void onField(final int tag, final MutableAsciiBuffer buffer, final int offset, final int length) {
            switch (tag) {
                case TAG_USER_REQUEST_ID -> userRequestId.set(buffer, offset, length);
                case TAG_USERNAME -> username.set(buffer, offset, length);
                case TAG_USER_REQUEST_TYPE -> {
                    long read = length > 0 ? Fix50Sp2Number.read(buffer, offset, length, 0) : 0L;
                    userRequestType = OeDecimals.isValue(read) && read > 0 && read <= Integer.MAX_VALUE
                            ? (int) read : 0;
                }
                default -> {
                    // not read: the passwords are among these
                }
            }
        }

        @Override public CharSequence userRequestId() { return userRequestId; }

        @Override public int userRequestType() { return userRequestType; }

        @Override public CharSequence username() { return username; }
    }
}
