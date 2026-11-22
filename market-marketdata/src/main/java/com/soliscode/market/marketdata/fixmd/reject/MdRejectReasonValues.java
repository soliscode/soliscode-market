/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd.reject;

import java.nio.charset.StandardCharsets;

import com.soliscode.market.api.fixmd.spi.MdRejectReason;

/// FIX 4.4 `MDReqRejReason (281)` codes and suggested `Text (58)` tokens from Rule
/// SUB-8's translation table.
///
/// Pre-encoded ASCII byte arrays avoid string allocation on the reject hot path —
/// the plugin copies them into the outbound buffer with `System.arraycopy`. Arrays
/// are immutable in practice (final references; callers MUST NOT mutate).
public final class MdRejectReasonValues {

    /// `MDReqRejReason` `0`: unknown symbol.
    public static final char FIX44_UNKNOWN_SYMBOL = '0';
    /// `MDReqRejReason` `1`: duplicate MDReqID.
    public static final char FIX44_DUPLICATE_MDREQID = '1';
    /// `MDReqRejReason` `2`: insufficient bandwidth. The closest FIX 4.4 value for a request
    /// that exceeds one of the venue's limits (subscriptions per session, symbols per request).
    public static final char FIX44_INSUFFICIENT_BANDWIDTH = '2';
    /// `MDReqRejReason` `3`: insufficient permissions.
    public static final char FIX44_INSUFFICIENT_PERMISSIONS = '3';
    /// `MDReqRejReason` `4`: unsupported SubscriptionRequestType.
    public static final char FIX44_UNSUPPORTED_SUBSCRIPTION_REQUEST_TYPE = '4';
    /// `MDReqRejReason` `5`: unsupported MarketDepth.
    public static final char FIX44_UNSUPPORTED_MARKET_DEPTH = '5';
    /// `MDReqRejReason` `6`: unsupported MDUpdateType.
    public static final char FIX44_UNSUPPORTED_MD_UPDATE_TYPE = '6';
    /// `MDReqRejReason` `7`: unsupported AggregatedBook.
    public static final char FIX44_UNSUPPORTED_AGGREGATED_BOOK = '7';
    /// `MDReqRejReason` `8`: unsupported MDEntryType.
    public static final char FIX44_UNSUPPORTED_MD_ENTRY_TYPE = '8';
    /// No `MDReqRejReason`: none of the FIX 4.4 values describes the refusal, so the field
    /// (which is optional) is left out and `Text (58)` carries the explanation. FIX 4.4 has no
    /// "other" value; `99`, which the venue used to send, is not one of its values (T-0217).
    public static final char FIX44_NONE = 0;

    private static final byte[] TEXT_UNKNOWN_INSTRUMENT_BYTES =
            "Unknown instrument".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TEXT_NOT_ENTITLED_BYTES =
            "Not entitled".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TEXT_SUBSCRIPTION_LIMIT_EXCEEDED_BYTES =
            "Subscription limit exceeded".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TEXT_DUPLICATE_MDREQID_BYTES =
            "Duplicate MDReqID".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TEXT_FEATURE_NOT_ENABLED_BYTES =
            "Feature not enabled".getBytes(StandardCharsets.US_ASCII);

    private MdRejectReasonValues() { }

    /// Whether `value` is one of the FIX 4.4 `MDReqRejReason (281)` values: `0` to `9`, `A`,
    /// `B`, `C`.
    ///
    /// @param value the candidate wire character
    /// @return `true` if FIX 4.4 defines it
    public static boolean isFix44Value(final char value) {
        return (value >= '0' && value <= '9') || (value >= 'A' && value <= 'C');
    }

    /// Translates a canonical [MdRejectReason] to the FIX 4.4 `MDReqRejReason`
    /// wire character, or [#FIX44_NONE] when no FIX 4.4 value fits and the field is to be
    /// left out.
    ///
    /// @param reason the canonical reason
    /// @return the FIX 4.4 character code, or [#FIX44_NONE]
    public static char toFix44(final MdRejectReason reason) {
        return switch (reason) {
            // An entitlement failure is reported as an unknown symbol, so that a session cannot
            // learn which instruments exist from the reject (Rule SUB-8).
            case UNKNOWN_SYMBOL, UNAUTHORIZED -> FIX44_UNKNOWN_SYMBOL;
            case DUPLICATE_MDREQID -> FIX44_DUPLICATE_MDREQID;
            case SUBSCRIPTION_LIMIT_EXCEEDED -> FIX44_INSUFFICIENT_BANDWIDTH;
            case FEATURE_NOT_ENABLED -> FIX44_NONE;
        };
    }

    /// Returns a defensive copy of the suggested `Text (58)` token for the given
    /// reason. Used at boot to populate plugin-private constants; callers on the
    /// reject hot path should cache the returned array as a final field.
    ///
    /// @param reason the canonical reason
    /// @return a fresh ASCII byte array
    public static byte[] textTokenBytes(final MdRejectReason reason) {
        final byte[] src = switch (reason) {
            case UNKNOWN_SYMBOL -> TEXT_UNKNOWN_INSTRUMENT_BYTES;
            case UNAUTHORIZED -> TEXT_NOT_ENTITLED_BYTES;
            case SUBSCRIPTION_LIMIT_EXCEEDED -> TEXT_SUBSCRIPTION_LIMIT_EXCEEDED_BYTES;
            case DUPLICATE_MDREQID -> TEXT_DUPLICATE_MDREQID_BYTES;
            case FEATURE_NOT_ENABLED -> TEXT_FEATURE_NOT_ENABLED_BYTES;
        };
        final byte[] copy = new byte[src.length];
        System.arraycopy(src, 0, copy, 0, src.length);
        return copy;
    }
}
