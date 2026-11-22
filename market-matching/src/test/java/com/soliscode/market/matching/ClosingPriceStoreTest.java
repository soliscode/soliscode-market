/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0258: the closing-price store holds a price for any instrument id. It was a fixed array of
/// 1,024: an instrument with a larger id threw at its closing auction.
@Tag("unit")
class ClosingPriceStoreTest {

    @Test
    @DisplayName("an instrument id past the initial size grows the store and keeps the others")
    void anInstrumentIdPastTheInitialSizeGrowsTheStoreAndKeepsTheOthers() {
        ClosingPriceStore store = new ClosingPriceStore(4);
        store.set(1, 100L);

        store.set(5_000, 250L);

        assertThat(store.get(5_000)).isEqualTo(250L);
        assertThat(store.get(1)).isEqualTo(100L);
    }

    @Test
    @DisplayName("an instrument with no closing price reads zero whatever its id")
    void anInstrumentWithNoClosingPriceReadsZeroWhateverItsId() {
        ClosingPriceStore store = new ClosingPriceStore(4);

        assertThat(store.get(3)).isZero();
        assertThat(store.get(70_000)).isZero();
    }

    @Test
    @DisplayName("reset clears every price")
    void resetClearsEveryPrice() {
        ClosingPriceStore store = new ClosingPriceStore(4);
        store.set(2_000, 7L);

        store.resetAll();

        assertThat(store.get(2_000)).isZero();
    }
}
