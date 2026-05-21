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

    /// `MDReqRejReason` value for "Unknown Symbol" (FIX 4.4: `'0'`).
    public static final char FIX44_UNKNOWN_SYMBOL = '0';
    /// `MDReqRejReason` value for "Duplicate MDReqID" (FIX 4.4: `'2'`).
    public static final char FIX44_DUPLICATE_MDREQID = '2';
    /// `MDReqRejReason` value for "Other" (FIX 4.4: `'9'`).
    public static final char FIX44_OTHER = '9';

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

    /// Translates a canonical [MdRejectReason] to the FIX 4.4 `MDReqRejReason`
    /// wire character.
    ///
    /// @param reason the canonical reason
    /// @return the FIX 4.4 character code
    public static char toFix44(final MdRejectReason reason) {
        return switch (reason) {
            case UNKNOWN_SYMBOL -> FIX44_UNKNOWN_SYMBOL;
            case DUPLICATE_MDREQID -> FIX44_DUPLICATE_MDREQID;
            case UNAUTHORIZED, SUBSCRIPTION_LIMIT_EXCEEDED, FEATURE_NOT_ENABLED -> FIX44_OTHER;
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
