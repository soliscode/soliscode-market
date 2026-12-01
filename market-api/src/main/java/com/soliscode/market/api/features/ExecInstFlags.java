/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

import org.jspecify.annotations.Nullable;

/// Bit-mask helper for FIX 4.4 `ExecInst (tag 18)` flags. The full
/// `ExecInst` value is a space-delimited list of single-character
/// flags (e.g. `"G E F"` = AON + DNI + DNR). Inside the platform we
/// represent the parsed set as an `int` bitmask — one bit per known
/// flag — for allocation-free comparisons on the hot path.
///
/// The bit positions correspond to the [ExecInstFeature] enum
/// constants. New flags added to the enum in future tasks must
/// extend the bit-mapping table here in lockstep (one bit per flag).
///
/// All values in v1 fit in a single byte (6 catalog flags + 2 reserve
/// bits). The wire-level field is therefore a uint8 on
/// `MatchingCommand` (added at offset 65 of the SBE schema) and an
/// `int` in [com.soliscode.market.api.OrderContext] for ergonomic
/// JVM access.
public final class ExecInstFlags {

    /// All-Or-None — `G` in FIX tag 18.
    public static final int AON     = 1 << 0;
    /// Participate Don't Initiate — `6` in FIX tag 18.
    public static final int PDI     = 1 << 1;
    /// Do Not Increase — `E` in FIX tag 18.
    public static final int DNI     = 1 << 2;
    /// Do Not Reduce — `F` in FIX tag 18.
    public static final int DNR     = 1 << 3;
    /// Suspend — `S` in FIX tag 18.
    public static final int SUSPEND = 1 << 4;
    /// Cancel If Not Best — `d` in FIX tag 18.
    public static final int CINB    = 1 << 5;

    /// Empty mask — no flags set.
    public static final int NONE = 0;

    private ExecInstFlags() {
        // utility class
    }

    /// Returns the bit value for a catalog [ExecInstFeature] constant.
    /// The returned int is a single-bit mask (`1 << ordinal`).
    ///
    /// @param feature catalog flag
    /// @return single-bit mask, or 0 if the feature is unrecognised
    public static int bit(final ExecInstFeature feature) {
        return switch (feature) {
            case AON     -> AON;
            case PDI     -> PDI;
            case DNI     -> DNI;
            case DNR     -> DNR;
            case SUSPEND -> SUSPEND;
            case CINB    -> CINB;
        };
    }

    /// True if `mask` carries the bit for `feature`.
    ///
    /// @param mask    parsed flag set
    /// @param feature catalog flag to test
    /// @return whether the flag is set in the mask
    public static boolean has(final int mask, final ExecInstFeature feature) {
        return (mask & bit(feature)) != 0;
    }

    /// Parses the FIX `ExecInst` field text (tag 18) into the bit-mask
    /// representation. The wire format is a space-delimited list of
    /// single-character flag values (FIX 4.4 §6.5):
    ///
    /// ```text
    ///   ExecInst="G E F"        // AON + DNI + DNR
    ///   ExecInst="6"            // PDI
    ///   ExecInst="G"            // AON
    /// ```
    ///
    /// Returns the parsed bitmask. Unrecognised flags produce a
    /// `null` return — the caller is expected to emit a rejection
    /// (catalog gate handles disabled flags; truly unknown flags
    /// should be rejected with `OrdRejReason=11`).
    ///
    /// @param raw FIX tag 18, read in place with no `String` made (T-0182); may be `null` (yields [#NONE])
    /// @return parsed bitmask, or `null` if any token is unrecognised
    public static @Nullable Integer parse(final @Nullable CharSequence raw) {
        if (raw == null || raw.isEmpty()) {
            return NONE;
        }
        int mask = 0;
        // FIX tag 18 is space-delimited; some venues use single-char no-space.
        // Walk the chars directly: every non-whitespace char is a single-character
        // flag token. Two consecutive non-whitespace chars are a multi-character
        // token, which we reject. Avoids String.split's allocation and
        // surprising-edge-case semantics.
        boolean midToken = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (Character.isWhitespace(c)) {
                midToken = false;
                continue;
            }
            if (midToken) {
                // Second non-whitespace char in the same token — multi-character
                // tokens are not used in FIX 4.4's catalog set.
                return null;
            }
            midToken = true;
            int bit = bitForFixChar(c);
            if (bit == 0) {
                return null;
            }
            mask |= bit;
        }
        return mask;
    }

    /// Maps a FIX 4.4 `ExecInst` single-character wire value to its
    /// bit. Returns 0 for unrecognised characters.
    ///
    /// FIX 4.4 §6.5 wire mapping:
    ///
    /// - `G` → AON (All Or None)
    /// - `6` → PDI (Participate Don't Initiate)
    /// - `E` → DNI (Do Not Increase)
    /// - `F` → DNR (Do Not Reduce)
    /// - `S` → SUSPEND (Suspend)
    /// - `d` → CINB (Cancel If Not Best — venue extension; FIX 4.4
    ///   reserves `d` per the standard)
    ///
    /// @param fixChar single FIX wire character
    /// @return single-bit mask, or 0 if unrecognised
    public static int bitForFixChar(final char fixChar) {
        return switch (fixChar) {
            case 'G' -> AON;
            case '6' -> PDI;
            case 'E' -> DNI;
            case 'F' -> DNR;
            case 'S' -> SUSPEND;
            case 'd' -> CINB;
            default  -> 0;
        };
    }

    /// Encodes a bitmask back to the FIX `ExecInst` wire format
    /// (space-delimited single-character tokens). Empty mask yields
    /// the empty string. Used by `ExecutionReportBuilder` and
    /// `TradeCaptureReportBuilder` to echo the parsed flags back to
    /// the participant.
    ///
    /// @param mask parsed bitmask
    /// @return space-delimited FIX wire format
    public static String toFixString(final int mask) {
        if (mask == NONE) {
            return "";
        }
        StringBuilder sb = new StringBuilder(11);
        if ((mask & AON) != 0) {
            appendFlag(sb, 'G');
        }
        if ((mask & PDI) != 0) {
            appendFlag(sb, '6');
        }
        if ((mask & DNI) != 0) {
            appendFlag(sb, 'E');
        }
        if ((mask & DNR) != 0) {
            appendFlag(sb, 'F');
        }
        if ((mask & SUSPEND) != 0) {
            appendFlag(sb, 'S');
        }
        if ((mask & CINB) != 0) {
            appendFlag(sb, 'd');
        }
        return sb.toString();
    }

    private static void appendFlag(final StringBuilder sb, final char flag) {
        if (sb.length() > 0) {
            sb.append(' ');
        }
        sb.append(flag);
    }
}
