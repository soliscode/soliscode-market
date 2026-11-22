/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

/// T-0355 (RQ-21, Feature 011 design "Lists"): how the engine decides and times an RFQ list, from the
/// venue's `market.rfq.list.*` settings.
///
/// @param rejectWholeList `market.rfq.list.reject-mode: WHOLE_LIST`: a line refused refuses every line
///     of its list; `false` (`INVALID_LINES`) refuses only that line
/// @param wholeListInvitation `market.rfq.list.invitation: WHOLE_LIST`: each dealer's invitations to a
///     list's lines are published as one group, after every line has opened; `false` (`PER_LINE`)
///     invites each line's dealers as a single request's
/// @param quoteWindowSeconds `market.rfq.list.quote-window-seconds`: a line without ExpireTime closes
///     this many seconds after the request; 0 when unset, the line's instrument's window applying
/// @param selectionTimeoutSeconds `market.rfq.list.selection-timeout-seconds`: a line's selection
///     timeout, 0 for none; -1 when unset, the venue's `market.rfq.selection-timeout-seconds` applying
public record RfqListSettings(boolean rejectWholeList, boolean wholeListInvitation, int quoteWindowSeconds,
                              int selectionTimeoutSeconds) {

    /// The defaults: `INVALID_LINES`, `PER_LINE`, and the single request's window and timeout.
    public static final RfqListSettings DEFAULTS = new RfqListSettings(false, false, 0, -1);
}
