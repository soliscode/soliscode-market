/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins;

import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/// Reads a message's fields in order, **to its end whatever is in it**: a value that cannot be read,
/// or a field that is malformed, never hides the fields after it. That is why this is not Artio's
/// on-the-fly parser, which can stop at one (#446): a field that must be refused could be missed.
///
/// A data field, which may have an SOH in it, is read by its length, but only if that length comes just
/// before it, is its own (`EncodedTextLen (354)` for `EncodedText (355)`) and ends at an SOH. Otherwise
/// it ends at the next SOH, so a wrong length does not hide what follows. Which fields are data is the
/// dialect's to say, by message.
///
/// Every value the dialect reads is in one place in its message and in no repeating group, so the
/// groups' fields need no special care (`Sp2CompletenessTest` checks it). The one exception is the
/// `NoTradingSessions (386)` group on orders (T-0485): its fields are read flat, each counted, and the
/// platform checks the group's shape.
///
/// Thread safety: not thread-safe; one per plugin, on the library's poll thread.
public final class FieldWalk {

    private static final byte SOH = 1;
    private static final int MAX_TAG_DIGITS = 9;

    private final MutableAsciiBuffer buffer = new MutableAsciiBuffer(new byte[0]);
    private final DataFields dataFields;

    /// Says which fields are data, in one FIX version.
    @FunctionalInterface
    public interface DataFields {

        /// Returns the data field a length field is for.
        ///
        /// @param msgType the message's type, packed as Artio packs it
        /// @param lengthTag a field's tag
        /// @return the data field's tag, or -1 when the field is not a length on this message
        int dataTag(long msgType, int lengthTag);
    }

    /// Receives each field.
    @FunctionalInterface
    public interface Fields {

        /// Receives a field.
        ///
        /// @param tag the tag
        /// @param buffer the message
        /// @param offset where the value starts
        /// @param length the value's length, 0 when it is empty
        void onField(int tag, MutableAsciiBuffer buffer, int offset, int length);

        /// Notes a malformed field: one with no `=`, or whose tag is not a positive number of at most
        /// nine digits. The walk goes on after it. A dialect that skips it does nothing here.
        default void onMalformed() { }
    }

    /// Creates a walk.
    ///
    /// @param dataFieldsArg says which fields are data
    public FieldWalk(final DataFields dataFieldsArg) {
        this.dataFields = dataFieldsArg;
    }

    /// Reads a message.
    ///
    /// @param msgType the message's type, packed as Artio packs it
    /// @param message the message's bytes
    /// @param offset where it starts
    /// @param length its length
    /// @param fields receives each field whose tag is a number
    public void read(final long msgType, final byte[] message, final int offset, final int length,
            final Fields fields) {
        buffer.wrap(message);
        final int end = offset + length;
        int at = offset;
        int dataTag = -1; // the data field the field before this one is the length of
        int dataLength = -1;
        while (at < end) {
            int stop = at;
            int equals = -1;
            while (stop < end && message[stop] != SOH) {
                if (equals < 0 && message[stop] == '=') {
                    equals = stop;
                }
                stop++;
            }
            int tag = equals < 0 ? -1 : tag(message, at, equals);
            if (tag > 0 && tag == dataTag) {
                stop = dataEnd(message, equals + 1, dataLength, stop, end);
            }
            dataTag = dataFields.dataTag(msgType, tag);
            dataLength = dataTag < 0 ? -1 : tag(message, equals + 1, stop); // a length reads as a tag does
            if (tag > 0) {
                fields.onField(tag, buffer, equals + 1, stop - equals - 1);
            } else {
                fields.onMalformed();
            }
            at = stop + 1;
        }
    }

    /// Where a data field ends: where its length says, if an SOH is there, or else at the next SOH.
    private static int dataEnd(final byte[] message, final int from, final int length, final int nextSoh,
            final int end) {
        return length >= 0 && length < end - from && message[from + length] == SOH ? from + length : nextSoh;
    }

    /// Returns a tag, or -1 when it is not a number.
    private static int tag(final byte[] message, final int from, final int to) {
        if (to <= from || to - from > MAX_TAG_DIGITS) {
            return -1;
        }
        int tag = 0;
        for (int i = from; i < to; i++) {
            int digit = message[i] - '0';
            if (digit < 0 || digit > 9) {
                return -1;
            }
            tag = tag * 10 + digit;
        }
        return tag;
    }
}
