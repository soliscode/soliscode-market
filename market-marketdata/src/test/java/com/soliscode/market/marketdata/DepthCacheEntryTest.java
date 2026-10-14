package com.soliscode.market.marketdata;

import java.util.EnumSet;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class DepthCacheEntryTest {

    private DepthCacheEntry entry() {
        return new DepthCacheEntry(5, "AAPL", EnumSet.of(FieldGroup.DEPTH));
    }

    private DepthCacheEntry entryWithOrderCounts() {
        return new DepthCacheEntry(5, "AAPL", EnumSet.of(FieldGroup.DEPTH, FieldGroup.ORDER_COUNT));
    }

    @Test
    void should_returnConfiguredDepthAndSymbol() {
        DepthCacheEntry e = entry();
        assertThat(e.depth()).isEqualTo(5);
        assertThat(e.symbol()).isEqualTo("AAPL");
    }

    @Test
    void should_startWithZeroCounts() {
        DepthCacheEntry e = entry();
        assertThat(e.bidCount()).isEqualTo(0);
        assertThat(e.askCount()).isEqualTo(0);
    }

    /// T-0259: the matching engine reports up to ten levels a side. The entry keeps its depth and
    /// drops the rest; it used to throw on the sixth level and leave its seq-lock odd, so that no
    /// snapshot of the instrument could be read again.
    @Test
    void aBookDeeperThanTheEntry_isCutToItsDepth_andLeavesTheEntryReadable() {
        DepthCacheEntry e = entry();
        BookChanged ten = new BookChanged() {
            @Override public int instrumentId() { return 1; }
            @Override public int bidLevelCount() { return 10; }
            @Override public int askLevelCount() { return 8; }
            @Override public long bidPrice(final int level) { return 10_000L - level; }
            @Override public long bidQuantity(final int level) { return 100L + level; }
            @Override public long askPrice(final int level) { return 10_100L + level; }
            @Override public long askQuantity(final int level) { return 200L + level; }
        };

        e.updateFromBookChanged(ten);

        assertThat(e.bidCount()).isEqualTo(5);
        assertThat(e.askCount()).isEqualTo(5);
        assertThat(e.bidPrice(4)).isEqualTo(9_996L);
        assertThat(e.askQty(4)).isEqualTo(204L);
        assertThat(e.generation() % 2).as("the seq-lock is closed: readers can read").isZero();
    }

    /// T-0259: a failing update still closes the seq-lock.
    @Test
    void anUpdateThatFails_stillLeavesTheEntryReadable() {
        DepthCacheEntry e = entry();
        BookChanged broken = new BookChanged() {
            @Override public int instrumentId() { return 1; }
            @Override public int bidLevelCount() { return 1; }
            @Override public int askLevelCount() { return 0; }
            @Override public long bidPrice(final int level) { throw new IllegalStateException("broken"); }
            @Override public long bidQuantity(final int level) { return 0L; }
            @Override public long askPrice(final int level) { return 0L; }
            @Override public long askQuantity(final int level) { return 0L; }
        };

        assertThatThrownBy(() -> e.updateFromBookChanged(broken))
                .isInstanceOf(IllegalStateException.class);

        assertThat(e.generation() % 2).isZero();
    }

    @Test
    void should_updateFromBookChanged() {
        DepthCacheEntry e = entry();
        BookChanged bc = new BookChanged() {
            @Override public int instrumentId() { return 1; }
            @Override public int bidLevelCount() { return 1; }
            @Override public int askLevelCount() { return 1; }
            @Override public long bidPrice(final int level) { return 10000L; }
            @Override public long bidQuantity(final int level) { return 100L; }
            @Override public long askPrice(final int level) { return 10100L; }
            @Override public long askQuantity(final int level) { return 200L; }
        };

        e.updateFromBookChanged(bc);

        assertThat(e.bidCount()).isEqualTo(1);
        assertThat(e.askCount()).isEqualTo(1);
        assertThat(e.bidPrice(0)).isEqualTo(10000L);
        assertThat(e.bidQty(0)).isEqualTo(100L);
        assertThat(e.askPrice(0)).isEqualTo(10100L);
        assertThat(e.askQty(0)).isEqualTo(200L);
    }

    @Test
    void should_updateSessionStatsFromFill() {
        DepthCacheEntry e = entry();
        e.updateFromFill(10000L, 50L);
        assertThat(e.lastPx()).isEqualTo(10000L);
        assertThat(e.lastQty()).isEqualTo(50L);
        assertThat(e.highPx()).isEqualTo(10000L);
        assertThat(e.lowPx()).isEqualTo(10000L);
        assertThat(e.openPx()).isEqualTo(10000L);
        assertThat(e.totalVolume()).isEqualTo(50L);
    }

    @Test
    void should_trackHighAndLowPx_acrossMultipleFills() {
        DepthCacheEntry e = entry();
        e.updateFromFill(10000L, 50L);
        e.updateFromFill(10500L, 30L);
        e.updateFromFill(9500L, 20L);
        assertThat(e.highPx()).isEqualTo(10500L);
        assertThat(e.lowPx()).isEqualTo(9500L);
        assertThat(e.totalVolume()).isEqualTo(100L);
    }

    @Test
    void should_setOpenPxOnlyOnce() {
        DepthCacheEntry e = entry();
        e.updateFromFill(10000L, 50L);
        e.updateFromFill(10500L, 30L);
        assertThat(e.openPx()).isEqualTo(10000L);
    }

    @Test
    void should_resetSessionStats() {
        DepthCacheEntry e = entry();
        e.updateFromFill(10000L, 50L);
        e.resetSessionStats();
        assertThat(e.highPx()).isEqualTo(0L);
        assertThat(e.lowPx()).isEqualTo(0L);
        assertThat(e.openPx()).isEqualTo(0L);
        assertThat(e.totalVolume()).isEqualTo(0L);
    }

    @Test
    void should_setAndGetTradingStatus() {
        DepthCacheEntry e = entry();
        e.setTradingStatus(2);
        assertThat(e.tradingStatus()).isEqualTo(2);
    }

    @Test
    void should_setAndGetClosePx() {
        DepthCacheEntry e = entry();
        e.setClosePx(15000L);
        assertThat(e.closePx()).isEqualTo(15000L);
    }

    @Test
    void should_haveOrderCounts_whenEnabled() {
        DepthCacheEntry e = entryWithOrderCounts();
        assertThat(e.hasOrderCounts()).isTrue();
    }

    @Test
    void should_notHaveOrderCounts_whenDisabled() {
        DepthCacheEntry e = entry();
        assertThat(e.hasOrderCounts()).isFalse();
    }

    @Test
    void should_returnZeroOrderCount_whenDisabled() {
        DepthCacheEntry e = entry();
        assertThat(e.bidOrderCount(0)).isEqualTo(0);
        assertThat(e.askOrderCount(0)).isEqualTo(0);
    }

    @Test
    void should_accumulateTotalVolume() {
        DepthCacheEntry e = entry();
        e.updateFromFill(100L, 10L);
        e.updateFromFill(100L, 20L);
        e.updateFromFill(100L, 30L);
        assertThat(e.totalVolume()).isEqualTo(60L);
    }
}
