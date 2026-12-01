/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins;

import java.nio.charset.StandardCharsets;

import uk.co.real_logic.artio.util.AsciiBuffer;

/// A reusable ASCII field value: a fixed byte array filled from the inbound message and read as
/// a `CharSequence`. Values longer than its capacity are truncated, as the pre-plugin decoder
/// did.
///
/// Thread safety: not thread-safe; owned by one decoder on the Artio library poll thread.
public final class AsciiField implements CharSequence {

    /// A field's usual capacity in bytes (the pre-plugin decoder's limit).
    public static final int CAPACITY = 64;

    private final byte[] bytes;
    private int length;
    private boolean present;

    /// Creates an absent field of the usual capacity.
    public AsciiField() {
        this(CAPACITY);
    }

    /// Creates an absent field.
    ///
    /// @param capacity its capacity in bytes
    public AsciiField(final int capacity) {
        this.bytes = new byte[capacity];
    }

    /// Makes the field absent.
    public void reset() {
        length = 0;
        present = false;
    }

    /// Keeps a field's bytes, up to its capacity.
    ///
    /// @param buffer the message
    /// @param offset where the value starts
    /// @param fieldLength the value's length
    public void set(final AsciiBuffer buffer, final int offset, final int fieldLength) {
        length = Math.min(fieldLength, bytes.length);
        buffer.getBytes(bytes, offset, length);
        present = true;
    }

    /// Returns whether the message had the field.
    ///
    /// @return whether it did
    public boolean present() {
        return present;
    }

    @Override
    public int length() {
        return length;
    }

    @Override
    public char charAt(final int index) {
        if (index < 0 || index >= length) {
            throw new IndexOutOfBoundsException(index);
        }
        return (char) (bytes[index] & 0xFF);
    }

    @Override
    public CharSequence subSequence(final int start, final int end) {
        return toString().subSequence(start, end);
    }

    @Override
    public String toString() {
        return new String(bytes, 0, length, StandardCharsets.US_ASCII);
    }
}
