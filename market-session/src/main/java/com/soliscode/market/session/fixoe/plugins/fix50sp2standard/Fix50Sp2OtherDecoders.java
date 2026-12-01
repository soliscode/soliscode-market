/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins.fix50sp2standard;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.fixoe.spi.OeCancelView;
import com.soliscode.market.api.fixoe.spi.OeDecimals;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem;
import com.soliscode.market.api.fixoe.spi.OeUserRequestView;
import com.soliscode.market.session.fixoe.plugins.AsciiField;
import com.soliscode.market.session.fixoe.plugins.FieldWalk;
import com.soliscode.market.session.fixoe.plugins.MassCancelDecoder;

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
    private static final int TAG_USERNAME = 553;
    private static final int TAG_USER_REQUEST_ID = 923;
    private static final int TAG_USER_REQUEST_TYPE = 924;

    private Fix50Sp2OtherDecoders() {
    }

    /// `OrderCancelRequest (35=F)`.
    static final class Cancel implements OeCancelView, FieldWalk.Fields {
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

    /// `OrderMassCancelRequest (35=q)`. A malformed field is skipped, and a repeated one refused.
    static final class MassCancel extends MassCancelDecoder {
        private static final char ONE_SECURITY = '1';
        private static final char ALL_ORDERS = '7';

        private final Fix50Sp2Repeats repeats = Fix50Sp2Repeats.massCancel();
        private final Fix50Sp2Repeats typeRepeats = Fix50Sp2Repeats.massCancelType();

        MassCancel() {
            super(Fix50Sp2Fields.MASS_CANCEL, Fix50Sp2Fields.MASS_CANCEL_ALL);
        }

        @Override
        public void start() {
            super.start();
            repeats.start();
            typeRepeats.start();
        }

        @Override
        public void onField(final int tag, final MutableAsciiBuffer buffer, final int offset, final int length) {
            repeats.field(tag);
            typeRepeats.field(tag);
            super.onField(tag, buffer, offset, length);
        }

        @Override protected @Nullable OeRequestProblem typeProblem() { return typeRepeats.problem(); }

        @Override protected @Nullable OeRequestProblem messageProblem() { return repeats.problem(); }

        @Override
        protected boolean refusesType(final char value) {
            return value != ONE_SECURITY && value != ALL_ORDERS;
        }
    }

    /// `UserRequest (35=BE)`. It reads no password field.
    static final class UserRequest implements OeUserRequestView, FieldWalk.Fields {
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
