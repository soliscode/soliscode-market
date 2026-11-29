/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/// The scheme a SecurityID (48) belongs to: FIX SecurityIDSource (22). Feature 041, T-0294.
@NullMarked
public enum SecurityIdSource {
    /// CUSIP, the U.S. and Canadian identifier (22=1). 9 characters with a check digit.
    CUSIP("1"),
    /// SEDOL, the London Stock Exchange identifier (22=2).
    SEDOL("2"),
    /// ISIN, ISO 6166 (22=4). 12 characters with a check digit.
    ISIN("4"),
    /// Reuters instrument code (22=5).
    RIC("5"),
    /// The exchange's own symbol (22=8).
    EXCHANGE_SYMBOL("8");

    private final String fixValue;

    SecurityIdSource(final String fixValueArg) {
        this.fixValue = fixValueArg;
    }

    /// The FIX SecurityIDSource (22) value.
    ///
    /// @return the value, e.g. `"1"` for CUSIP
    public String fixValue() {
        return fixValue;
    }

    /// The source a FIX SecurityIDSource (22) value names.
    ///
    /// @param value the tag's value
    /// @return the source, or `null` if the venue does not take it
    public static @Nullable SecurityIdSource fromFix(final CharSequence value) {
        for (final SecurityIdSource s : values()) {
            if (s.fixValue.contentEquals(value)) {
                return s;
            }
        }
        return null;
    }

    /// Whether `id` is a well-formed identifier of this scheme, its check digit included where
    /// the scheme has one.
    ///
    /// @param id the identifier
    /// @return the reason it is not, or `null` if it is
    public @Nullable String invalidReason(final String id) {
        if (id.isBlank()) {
            return "is blank";
        }
        return switch (this) {
            case CUSIP -> cusipReason(id);
            case ISIN -> isinReason(id);
            default -> null;
        };
    }

    private static @Nullable String cusipReason(final String id) {
        if (id.length() != 9) {
            return "is not 9 characters";
        }
        int sum = 0;
        for (int i = 0; i < 8; i++) {
            int v = cusipValue(id.charAt(i));
            if (v < 0) {
                return "has a character a CUSIP cannot";
            }
            if (i % 2 == 1) {
                v *= 2;
            }
            sum += v / 10 + v % 10;
        }
        int check = (10 - sum % 10) % 10;
        return id.charAt(8) == (char) ('0' + check) ? null : "has the wrong check digit (expected " + check + ")";
    }

    private static int cusipValue(final char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'A' && c <= 'Z') {
            return c - 'A' + 10;
        }
        return switch (c) {
            case '*' -> 36;
            case '@' -> 37;
            case '#' -> 38;
            default -> -1;
        };
    }

    private static @Nullable String isinReason(final String id) {
        if (id.length() != 12) {
            return "is not 12 characters";
        }
        if (!Character.isUpperCase(id.charAt(0)) || !Character.isUpperCase(id.charAt(1))) {
            return "does not start with a country code";
        }
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < 11; i++) {
            char c = id.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
            } else if (c >= 'A' && c <= 'Z') {
                digits.append(c - 'A' + 10);
            } else {
                return "has a character an ISIN cannot";
            }
        }
        int sum = 0;
        boolean twice = true;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int d = digits.charAt(i) - '0';
            if (twice) {
                d *= 2;
            }
            sum += d / 10 + d % 10;
            twice = !twice;
        }
        int check = (10 - sum % 10) % 10;
        return id.charAt(11) == (char) ('0' + check) ? null : "has the wrong check digit (expected " + check + ")";
    }
}
