/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.assertion;

import java.math.BigDecimal;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.fix.ArtioFixView;
import com.soliscode.market.test.fix.FakeFixVenue;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// The market-data snapshot and incremental assertions, on messages as the venue frames them.
@Tag("unit")
class FixViewMarketDataAssertTest {

    private static final FixView SNAPSHOT = view("35=W|55=AAPL|268=3|"
            + "269=0|270=99.5|271=10|269=0|270=99|271=20|269=1|270=100.5|271=15|");
    private static final FixView INCREMENTAL = view("35=X|55=AAPL|268=3|"
            + "279=0|269=0|270=96|271=75|279=1|269=1|270=101|271=5|279=2|269=0|270=95|271=0|");

    @Test
    void aSnapshotsLevelsAreReadFromEveryEntry() {
        new FixViewMarketDataSnapshotAssert(SNAPSHOT).hasSymbol("AAPL").hasBidLevels(2).hasAskLevels(1)
                .hasTotalLevels(3)
                .hasBidAtPrice(new BigDecimal("99.50"), new BigDecimal("10"))
                .hasBidAtPrice(new BigDecimal("99"), new BigDecimal("20"))
                .hasAskAtPrice(new BigDecimal("100.5"), new BigDecimal("15"));
    }

    @Test
    void aSnapshotEntryNotThereFailsListingTheEntries() {
        assertThatThrownBy(() -> new FixViewMarketDataSnapshotAssert(SNAPSHOT)
                .hasAskAtPrice(new BigDecimal("99.5"), new BigDecimal("10")))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("Expected ask entry at price=99.5 size=10")
                .hasMessageContaining("[bid@99.5x10, bid@99x20, ask@100.5x15]");
        assertThatThrownBy(() -> new FixViewMarketDataSnapshotAssert(SNAPSHOT)
                .hasBidAtPrice(new BigDecimal("99.5"), new BigDecimal("11")))
                .isInstanceOf(AssertionError.class).hasMessageContaining("Expected bid entry");
    }

    @Test
    void aSnapshotsCountsAndSymbolAreChecked() {
        assertThatThrownBy(() -> new FixViewMarketDataSnapshotAssert(SNAPSHOT).hasBidLevels(3))
                .isInstanceOf(AssertionError.class).hasMessageContaining("Expected 3 bid levels but found 2");
        assertThatThrownBy(() -> new FixViewMarketDataSnapshotAssert(SNAPSHOT).hasAskLevels(0))
                .isInstanceOf(AssertionError.class).hasMessageContaining("Expected 0 ask levels but found 1");
        assertThatThrownBy(() -> new FixViewMarketDataSnapshotAssert(SNAPSHOT).hasTotalLevels(2))
                .isInstanceOf(AssertionError.class).hasMessageContaining("Expected 2 total levels but found 3");
        assertThatThrownBy(() -> new FixViewMarketDataSnapshotAssert(SNAPSHOT).hasSymbol("MSFT"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("Expected Symbol <MSFT> but was <AAPL>");
        assertThatThrownBy(() -> new FixViewMarketDataSnapshotAssert(view("35=W|268=0|")).hasSymbol("AAPL"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("Symbol (tag 55) not found");
    }

    @Test
    void anEmptySnapshotHasAnEmptyBook() {
        new FixViewMarketDataSnapshotAssert(view("35=W|55=AAPL|")).hasEmptyBook().hasTotalLevels(0);
        assertThatThrownBy(() -> new FixViewMarketDataSnapshotAssert(SNAPSHOT).hasEmptyBook())
                .isInstanceOf(AssertionError.class);
    }

    @Test
    void anEntryOfAnotherTypeIsListedByItsType() {
        FixView withTrade = view("35=W|55=AAPL|268=2|269=2|270=100|271=1|269=1|270=101|271=2|");

        assertThatThrownBy(() -> new FixViewMarketDataSnapshotAssert(withTrade)
                .hasBidAtPrice(BigDecimal.ONE, BigDecimal.ONE))
                .isInstanceOf(AssertionError.class).hasMessageContaining("[2@100x1, ask@101x2]");
    }

    @Test
    void aViewNotCapturedAsBytesHasNoEntries() {
        FixView view = mock(FixView.class);
        when(view.isSetField(FixTags.NO_MD_ENTRIES)).thenReturn(false);

        new FixViewMarketDataSnapshotAssert(view).hasBidLevels(0).hasTotalLevels(0);
        new FixViewMarketDataIncrementalAssert(view).hasEntryCount(0);
    }

    @Test
    void anIncrementalsEntriesCarryTheirActions() {
        new FixViewMarketDataIncrementalAssert(INCREMENTAL).hasSymbol("AAPL").hasEntryCount(3)
                .hasAddBidAt(new BigDecimal("96"), new BigDecimal("75"))
                .hasEntry(FixViewMarketDataIncrementalAssert.UPDATE_ACTION_CHANGE,
                        FixViewMarketDataIncrementalAssert.ENTRY_TYPE_ASK, new BigDecimal("101"), new BigDecimal("5"))
                .hasEntry(FixViewMarketDataIncrementalAssert.UPDATE_ACTION_DELETE,
                        FixViewMarketDataIncrementalAssert.ENTRY_TYPE_BID, new BigDecimal("95"), BigDecimal.ZERO);
    }

    @Test
    void anIncrementalEntryNotThereFailsListingTheEntries() {
        assertThatThrownBy(() -> new FixViewMarketDataIncrementalAssert(INCREMENTAL)
                .hasAddAskAt(new BigDecimal("101"), new BigDecimal("5")))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("action=0 bid@96x75, action=1 ask@101x5, action=2 bid@95x0");
        for (final FixView wrong : new FixView[] {
            view("35=X|268=1|279=0|269=0|270=96|271=74|"),
            view("35=X|268=1|279=0|269=0|270=97|271=75|"),
            view("35=X|268=1|279=0|269=1|270=96|271=75|"),
            view("35=X|268=1|279=1|269=0|270=96|271=75|")}) {
            assertThatThrownBy(() -> new FixViewMarketDataIncrementalAssert(wrong)
                    .hasAddBidAt(new BigDecimal("96"), new BigDecimal("75")))
                    .isInstanceOf(AssertionError.class);
        }
    }

    @Test
    void anIncrementalEntryOfAnotherTypeOrWithoutOneIsListedAsItIs() {
        FixView odd = view("35=X|268=2|279=0|269=2|270=100|271=1|279=0|269=10|270=1|271=1|");

        assertThatThrownBy(() -> new FixViewMarketDataIncrementalAssert(odd)
                .hasAddBidAt(BigDecimal.ONE, BigDecimal.ONE))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("action=0 2@100x1, action=0 \u0000@1x1");
    }

    @Test
    void anIncrementalsCountAndSymbolAreChecked() {
        assertThatThrownBy(() -> new FixViewMarketDataIncrementalAssert(INCREMENTAL).hasEntryCount(1))
                .isInstanceOf(AssertionError.class).hasMessageContaining("Expected 1 delta entries but found 3");
        assertThatThrownBy(() -> new FixViewMarketDataIncrementalAssert(INCREMENTAL).hasSymbol("MSFT"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("but was <AAPL>");
        assertThatThrownBy(() -> new FixViewMarketDataIncrementalAssert(view("35=X|268=0|")).hasSymbol("AAPL"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("not found");
    }

    private static FixView view(final String fields) {
        return new ArtioFixView(FakeFixVenue.frame(fields));
    }
}
