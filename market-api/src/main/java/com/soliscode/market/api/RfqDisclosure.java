/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// T-0313 (RQ-13, Feature 011 design "Disclosure models"): which RFQ messages name the other side.
/// Set per instrument, group or venue: `market.rfq.anonymization.strategy`.
public enum RfqDisclosure {
    /// Each side is named to the other, while quoting and on the fill.
    FULL_DISCLOSURE,
    /// Neither side is named, on any message (the default).
    ANONYMOUS,
    /// Neither side is named while quoting; each is named to the other on the fill.
    POST_TRADE;

    /// Whether the other side is named while quoting: on the invitation, the quotes shown and the
    /// status answers restating them.
    ///
    /// @return `true` under [#FULL_DISCLOSURE]
    public boolean namesWhileQuoting() {
        return this == FULL_DISCLOSURE;
    }

    /// Whether the other side is named on the fill.
    ///
    /// @return `true` under [#FULL_DISCLOSURE] and [#POST_TRADE]
    public boolean namesOnTheFill() {
        return this != ANONYMOUS;
    }
}
