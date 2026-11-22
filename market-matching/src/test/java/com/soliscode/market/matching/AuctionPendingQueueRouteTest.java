/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.EntryPolicy;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.matching.AuctionPendingQueue.RoutingDecision;

import static org.assertj.core.api.Assertions.assertThat;

/// F-035 Rules POL-1 / POL-2 (ADR 018): where `AuctionPendingQueue.route` sends a NEW_ORDER of an
/// auction-only order type, under each entry policy, in each trading state and auction sub-phase.
@Tag("unit")
class AuctionPendingQueueRouteTest {

    @ParameterizedTest(name = "{0} {1} in {2}/{3} -> {4}")
    @CsvSource({
            // Not an auction-only order type: always the book.
            "STRICT, LIMIT, CLOSED,          NONE,       BOOK",
            "STAGED, MARKET, HALTED,         NONE,       BOOK",
            // STRICT: the book in the order type's entry window, refused outside it.
            "STRICT, MOO,   PRE_OPEN,        NONE,       BOOK",
            "STRICT, LOO,   OPENING_AUCTION, COLLECTING, BOOK",
            "STRICT, MOO,   OPENING_AUCTION, UNCROSSING, REJECT",
            "STRICT, LOO,   CONTINUOUS,      NONE,       REJECT",
            "STRICT, MOO,   PRE_CLOSE,       NONE,       REJECT",
            "STRICT, LOC,   PRE_CLOSE,       NONE,       BOOK",
            "STRICT, MOC,   CLOSING_AUCTION, COLLECTING, BOOK",
            "STRICT, MOC,   CLOSING_AUCTION, UNCROSSING, REJECT",
            "STRICT, LOC,   OPENING_AUCTION, COLLECTING, REJECT",
            "STRICT, MOC,   CONTINUOUS,      NONE,       REJECT",
            // STAGED: refused while closed, halted, suspended or uncrossing ...
            "STAGED, MOO,   CLOSED,          NONE,       REJECT",
            "STAGED, MOC,   HALTED,          NONE,       REJECT",
            "STAGED, LOC,   SUSPENDED,       NONE,       REJECT",
            "STAGED, LOO,   OPENING_AUCTION, UNCROSSING, REJECT",
            "STAGED, MOC,   CLOSING_AUCTION, UNCROSSING, REJECT",
            // ... the book in the entry window ...
            "STAGED, LOO,   PRE_OPEN,        NONE,       BOOK",
            "STAGED, MOO,   OPENING_AUCTION, COLLECTING, BOOK",
            "STAGED, MOC,   PRE_CLOSE,       NONE,       BOOK",
            "STAGED, LOC,   CLOSING_AUCTION, COLLECTING, BOOK",
            // ... and staged in the queue at any other time.
            "STAGED, MOO,   CONTINUOUS,      NONE,       QUEUE",
            "STAGED, MOO,   PRE_CLOSE,       NONE,       QUEUE",
            "STAGED, MOC,   PRE_OPEN,        NONE,       QUEUE",
            "STAGED, LOC,   OPENING_AUCTION, COLLECTING, QUEUE",
            "STAGED, LOO,   CLOSING_AUCTION, COLLECTING, QUEUE",
            "STAGED, MOC,   POST_CLOSE,      NONE,       QUEUE"
    })
    @DisplayName("an auction-only order is routed by its entry window and the policy")
    void anAuctionOnlyOrderIsRoutedByItsEntryWindowAndThePolicy(final EntryPolicy policy, final OrderType orderType,
            final TradingState state, final AuctionSubPhase subPhase, final RoutingDecision expected) {
        assertThat(AuctionPendingQueue.route(orderType.wireValue(), state, subPhase, policy)).isEqualTo(expected);
    }
}
