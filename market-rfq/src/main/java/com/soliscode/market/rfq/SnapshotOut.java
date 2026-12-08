/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

import org.agrona.ExpandableArrayBuffer;
import org.jspecify.annotations.Nullable;

/// ADR 066 (T-0614, section 4): where the RFQ engine's snapshot is written: little-endian values, one after
/// the other, in a buffer that grows. Strings are their UTF-8 length then bytes; a `null` string is length -1.
///
/// Thread safety: the RFQ consumer thread only.
final class SnapshotOut {

    private final ExpandableArrayBuffer buffer = new ExpandableArrayBuffer(4096);
    private int position;

    /// Writes an int.
    ///
    /// @param value the value
    void putInt(final int value) {
        buffer.putInt(position, value, ByteOrder.LITTLE_ENDIAN);
        position += Integer.BYTES;
    }

    /// Writes a long.
    ///
    /// @param value the value
    void putLong(final long value) {
        buffer.putLong(position, value, ByteOrder.LITTLE_ENDIAN);
        position += Long.BYTES;
    }

    /// Writes a double, by its bits.
    ///
    /// @param value the value
    void putDouble(final double value) {
        putLong(Double.doubleToRawLongBits(value));
    }

    /// Writes a boolean as one byte.
    ///
    /// @param value the value
    void putBoolean(final boolean value) {
        buffer.putByte(position++, (byte) (value ? 1 : 0));
    }

    /// Writes a string, or `null`.
    ///
    /// @param value the string, or `null`
    void putString(final @Nullable String value) {
        if (value == null) {
            putInt(-1);
            return;
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        putInt(bytes.length);
        buffer.putBytes(position, bytes);
        position += bytes.length;
    }

    /// Writes an enum constant by its name, or `null`.
    ///
    /// @param value the constant, or `null`
    void putEnum(final @Nullable Enum<?> value) {
        putString(value == null ? null : value.name());
    }

    /// The bytes written.
    ///
    /// @return a copy of them
    byte[] toBytes() {
        byte[] bytes = new byte[position];
        buffer.getBytes(0, bytes);
        return bytes;
    }
}
