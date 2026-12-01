/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe;

/// T-0182: the data fields of FIX 5.0 SP2's order-entry requests. Such a field may have an SOH in it, so
/// its length, in the field just before it, says where it ends. A pair is data only on a message that
/// has it, at any depth: on another it would hide the fields inside it, which must be refused or read.
/// `Sp2CompletenessTest` takes each message's from the dictionaries.
public final class FixDataFields {

    private static final int NEW_ORDER = 'D';
    private static final int REPLACE = 'G';
    private static final int CANCEL = 'F';
    private static final int MASS_CANCEL = 'q';
    private static final int USER_REQUEST = 'B' | 'E' << 8;

    private FixDataFields() {
    }

    /// Returns the data field a length field is for.
    ///
    /// @param msgType the message's type, packed as Artio packs it
    /// @param lengthTag a field's tag
    /// @return the data field's tag, or -1 when the field is not a length on this message
    public static int dataTag(final long msgType, final int lengthTag) {
        int standard = standardDataTag(lengthTag);
        if (standard > 0) {
            return standard;
        }
        if (msgType == USER_REQUEST) {
            return lengthTag == 95 || lengthTag == 1401 || lengthTag == 1403 ? lengthTag + 1 : -1;
        }
        return isOrderMessage(msgType) && isOn(msgType, lengthTag) ? orderDataTag(lengthTag) : -1;
    }

    /// Returns the data field a length field is for, on a FIX 4.4 `OrderMassCancelRequest (35=q)`
    /// (T-0487). The other versions' pairs are not data there: one could hide a field.
    ///
    /// @param msgType the message's type, packed as Artio packs it
    /// @param lengthTag a field's tag
    /// @return the data field's tag, or -1 when the field is not a length on this message
    public static int fix44DataTag(final long msgType, final int lengthTag) {
        int standard = standardDataTag(lengthTag);
        if (standard > 0 || msgType != MASS_CANCEL) {
            return standard;
        }
        return switch (lengthTag) {
            case 348, 350, 354, 362, 364 -> lengthTag + 1;
            default -> -1;
        };
    }

    /// The header's and the trailer's, which every message has.
    private static int standardDataTag(final int lengthTag) {
        return switch (lengthTag) {
            case 90, 212 -> lengthTag + 1;
            case 93 -> 89;
            default -> -1;
        };
    }

    /// Whether an order message has a pair that only some of them have.
    private static boolean isOn(final long msgType, final int lengthTag) {
        return switch (lengthTag) {
            case 2651 -> msgType == NEW_ORDER || msgType == REPLACE;
            case 1525, 2351 -> msgType != MASS_CANCEL;
            default -> true;
        };
    }

    private static int orderDataTag(final int lengthTag) {
        return switch (lengthTag) {
            case 348, 350, 354, 362, 364, 1184, 1578, 1874, 2072, 2287, 2351, 2651, 2715, 2721, 40004, 40008,
                    40982, 40986, 40988, 41083, 41101, 41107, 41256, 41710, 41806, 41811, 41873, 41969, 42025,
                    42171, 42652, 42947 -> lengthTag + 1;
            case 1525 -> 1527;
            case 1678 -> 1697;
            case 43109 -> 42684;
            case 43111 -> 42982;
            default -> -1;
        };
    }

    /// Returns whether a message is a `D`, `F`, `G` or `q`.
    ///
    /// @param msgType the message's type, packed as Artio packs it
    /// @return whether it is one
    public static boolean isOrderMessage(final long msgType) {
        return msgType == NEW_ORDER || msgType == REPLACE || msgType == CANCEL || msgType == MASS_CANCEL;
    }
}
