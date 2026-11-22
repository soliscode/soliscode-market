/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

/// A fixed-length SBE `char` array read in place as a `CharSequence` (Feature 042 design §5.1): the
/// characters up to the first 0, or the whole array. Reused; valid while the frame it wraps is.
///
/// Thread safety: none; one per view, on the acceptor's thread.
final class SbeChars implements CharSequence {

    private static final DirectBuffer EMPTY = new UnsafeBuffer(new byte[0]);

    private DirectBuffer buffer = EMPTY;
    private int offset;
    private int length;

    /// Wraps an array.
    ///
    /// @param bufferArg holds it
    /// @param offsetArg where it starts
    /// @param capacity its declared length
    /// @return this
    SbeChars wrap(final DirectBuffer bufferArg, final int offsetArg, final int capacity) {
        this.buffer = bufferArg;
        this.offset = offsetArg;
        int n = 0;
        while (n < capacity && bufferArg.getByte(offsetArg + n) != 0) {
            n++;
        }
        this.length = n;
        return this;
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
        return (char) (buffer.getByte(offset + index) & 0xFF);
    }

    @Override
    public CharSequence subSequence(final int start, final int end) {
        return toString().subSequence(start, end);
    }

    @Override
    public String toString() {
        return buffer.getStringWithoutLengthAscii(offset, length);
    }
}
