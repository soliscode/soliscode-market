/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix;

import java.nio.charset.StandardCharsets;

/// Walks the `tag=value<SOH>` fields of a FIX message's bytes in wire order, repeating-group
/// fields included, which [FixView]'s lookups (the last occurrence of a tag) do not give.
public final class FixFields {

    private static final byte SOH = 0x01;

    private FixFields() {
    }

    /// Receives one field.
    @FunctionalInterface
    public interface Visitor {

        /// One field of the message.
        ///
        /// @param tag the field's tag, or -1 where the tag is not a number
        /// @param bytes the message's bytes
        /// @param valueOffset where the value starts in `bytes`
        /// @param valueLength the value's length
        void field(int tag, byte[] bytes, int valueOffset, int valueLength);
    }

    /// Gives each complete field to `visitor`, in order. The walk stops at a field with no `=`
    /// before its SOH, or with no SOH after its value.
    ///
    /// @param bytes the message's bytes
    /// @param visitor what receives the fields
    public static void forEach(final byte[] bytes, final Visitor visitor) {
        int i = 0;
        while (i < bytes.length) {
            int eq = equalsSign(bytes, i);
            int soh = eq < 0 ? -1 : indexOfSoh(bytes, eq + 1);
            if (soh < 0) {
                return;
            }
            visitor.field(tagNumber(bytes, i, eq), bytes, eq + 1, soh - eq - 1);
            i = soh + 1;
        }
    }

    /// A field's value as ASCII text.
    ///
    /// @param bytes the message's bytes
    /// @param offset where the value starts
    /// @param length the value's length
    /// @return the value
    public static String ascii(final byte[] bytes, final int offset, final int length) {
        return new String(bytes, offset, length, StandardCharsets.US_ASCII);
    }

    /// The tag `from` up to `toExclusive` holds, as a number.
    ///
    /// @param bytes the message's bytes
    /// @param from where the tag starts
    /// @param toExclusive where it ends
    /// @return the tag, or -1 if a byte is not a digit
    static int tagNumber(final byte[] bytes, final int from, final int toExclusive) {
        int value = 0;
        for (int i = from; i < toExclusive; i++) {
            byte b = bytes[i];
            if (b < '0' || b > '9') {
                return -1;
            }
            value = value * 10 + (b - '0');
        }
        return value;
    }

    private static int equalsSign(final byte[] bytes, final int from) {
        for (int j = from; j < bytes.length && bytes[j] != SOH; j++) {
            if (bytes[j] == '=') {
                return j;
            }
        }
        return -1;
    }

    private static int indexOfSoh(final byte[] bytes, final int from) {
        for (int j = from; j < bytes.length; j++) {
            if (bytes[j] == SOH) {
                return j;
            }
        }
        return -1;
    }
}
