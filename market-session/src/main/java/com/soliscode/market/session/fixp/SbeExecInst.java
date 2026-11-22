/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

/// A request's `execInst` (`char[8]`, one ExecInst value per character, design §5.1) read as the
/// order-entry view gives it: the FIX 4.4 form, the values separated by single spaces, so that the
/// venue parses and validates it as it does a FIX message's. Reused; valid while the characters it
/// wraps are.
///
/// Thread safety: none; one per view, on the acceptor's thread.
final class SbeExecInst implements CharSequence {

    private CharSequence values = "";

    /// Wraps the values.
    ///
    /// @param valuesArg one ExecInst value per character
    /// @return this
    SbeExecInst wrap(final CharSequence valuesArg) {
        this.values = valuesArg;
        return this;
    }

    @Override
    public int length() {
        int n = values.length();
        return n == 0 ? 0 : 2 * n - 1;
    }

    @Override
    public char charAt(final int index) {
        if (index < 0 || index >= length()) {
            throw new IndexOutOfBoundsException(index);
        }
        return (index & 1) == 0 ? values.charAt(index >> 1) : ' ';
    }

    @Override
    public CharSequence subSequence(final int start, final int end) {
        return toString().subSequence(start, end);
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder(length());
        for (int i = 0; i < length(); i++) {
            sb.append(charAt(i));
        }
        return sb.toString();
    }
}
