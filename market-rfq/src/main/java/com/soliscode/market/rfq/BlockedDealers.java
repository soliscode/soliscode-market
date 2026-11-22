/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import org.agrona.collections.IntArrayList;

/// T-0308 (Feature 011 Rule RK-5, design "Risk for both sides"): the dealers a risk check found unable
/// to trade during one command, each with the account of its quote. The engine owns it and sweeps
/// every open RFQ for their quotes once the command's processor has returned (a processor ending in
/// the command is reset before then).
///
/// Thread safety: the RFQ engine thread only. Allocates only to grow.
public final class BlockedDealers {

    private final IntArrayList dealers = new IntArrayList();
    private final IntArrayList accounts = new IntArrayList();

    /// Creates an empty list.
    public BlockedDealers() {}

    /// Adds a dealer and account, once.
    ///
    /// @param dealerId the dealer's id, as the engine knows it
    /// @param accountId the account of its quote
    public void add(final int dealerId, final int accountId) {
        for (int i = 0; i < dealers.size(); i++) {
            if (dealers.getInt(i) == dealerId && accounts.getInt(i) == accountId) {
                return;
            }
        }
        dealers.addInt(dealerId);
        accounts.addInt(accountId);
    }

    /// Whether the list is empty.
    ///
    /// @return `true` when no dealer is listed
    public boolean isEmpty() {
        return dealers.isEmpty();
    }

    /// Empties the list.
    public void clear() {
        dealers.clear();
        accounts.clear();
    }
}
