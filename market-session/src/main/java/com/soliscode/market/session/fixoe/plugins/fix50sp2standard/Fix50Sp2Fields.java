/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins.fix50sp2standard;

import com.soliscode.market.session.fixoe.plugins.RefusedFields;

/// The fields the dialect refuses, by message, with their names (Feature 040 §6.2, "Unsupported
/// instructions", "Pegged orders" and "Mass cancels"). They are in a resource file, because a
/// mass cancel's are some 2,560: every field of the instrument and the underlying.
///
/// Thread safety: each set is filled when the class is initialised and not changed.
final class Fix50Sp2Fields {

    private static final String RESOURCE = "/fixoe/fix50sp2-refused-fields.txt";

    /// Refused on a `NewOrderSingle (35=D)`.
    static final RefusedFields NEW_ORDER = new RefusedFields(RESOURCE, 'D');
    /// Refused on an `OrderCancelReplaceRequest (35=G)`.
    static final RefusedFields REPLACE = new RefusedFields(RESOURCE, 'G');
    /// Refused on every `OrderMassCancelRequest (35=q)`.
    static final RefusedFields MASS_CANCEL = new RefusedFields(RESOURCE, 'q');
    /// Refused on an `OrderMassCancelRequest (35=q)` of type 7 alone.
    static final RefusedFields MASS_CANCEL_ALL = new RefusedFields(RESOURCE, '7');

    private Fix50Sp2Fields() {
    }
}
