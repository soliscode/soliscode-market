/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

/// ADR 066 (T-0614, section 4): reads what [SnapshotOut] wrote, in the same order.
///
/// Thread safety: the RFQ consumer thread only.
final class SnapshotIn {

    private final UnsafeBuffer buffer;
    private final int length;
    private int position;

    /// Reads `bytes`.
    ///
    /// @param bytes the snapshot
    SnapshotIn(final byte[] bytes) {
        this.buffer = new UnsafeBuffer(bytes);
        this.length = bytes.length;
    }

    private void need(final int bytes) {
        if (position + bytes > length) {
            throw new IllegalStateException("RFQ snapshot truncated at byte " + position + " of " + length);
        }
    }

    /// Reads an int.
    ///
    /// @return the value
    int getInt() {
        need(Integer.BYTES);
        int value = buffer.getInt(position, ByteOrder.LITTLE_ENDIAN);
        position += Integer.BYTES;
        return value;
    }

    /// Reads a long.
    ///
    /// @return the value
    long getLong() {
        need(Long.BYTES);
        long value = buffer.getLong(position, ByteOrder.LITTLE_ENDIAN);
        position += Long.BYTES;
        return value;
    }

    /// Reads a double.
    ///
    /// @return the value
    double getDouble() {
        return Double.longBitsToDouble(getLong());
    }

    /// Reads a boolean.
    ///
    /// @return the value
    boolean getBoolean() {
        need(1);
        return buffer.getByte(position++) != 0;
    }

    /// Reads a string, or `null`.
    ///
    /// @return the string, or `null`
    @Nullable String getNullableString() {
        int n = getInt();
        if (n < 0) {
            return null;
        }
        need(n);
        byte[] bytes = new byte[n];
        buffer.getBytes(position, bytes);
        position += n;
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /// Reads a string written not `null`.
    ///
    /// @return the string
    String getString() {
        String value = getNullableString();
        return value != null ? value : "";
    }

    /// Reads an enum constant written by [SnapshotOut#putEnum].
    ///
    /// @param type the enum
    /// @param <E> the enum
    /// @return the constant, or `null`
    <E extends Enum<E>> @Nullable E getEnum(final Class<E> type) {
        String name = getNullableString();
        return name == null ? null : Enum.valueOf(type, name);
    }

    /// Whether every byte was read.
    ///
    /// @return `true` at the end
    boolean atEnd() {
        return position == length;
    }
}
