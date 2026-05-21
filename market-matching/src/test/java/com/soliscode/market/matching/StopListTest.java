package com.soliscode.market.matching;

import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class StopListTest {

    private StopList stopList;
    private StopEntryPool entryPool;

    @BeforeEach
    void setUp() {
        entryPool = new StopEntryPool(64);
        ArrayDequePool<StopEntry> dequePool = new ArrayDequePool<>(32, 8);
        stopList = new StopList(32, 64, entryPool, dequePool, 10);
    }

    private StopEntry buyStop(final long orderId, final long stopPrice) {
        StopEntry e = Objects.requireNonNull(entryPool.claim());
        e.orderId(orderId).side(0).stopPrice(stopPrice).quantity(100L).orderType(4);
        return e;
    }

    private StopEntry sellStop(final long orderId, final long stopPrice) {
        StopEntry e = Objects.requireNonNull(entryPool.claim());
        e.orderId(orderId).side(1).stopPrice(stopPrice).quantity(100L).orderType(4);
        return e;
    }

    @Test
    void should_beEmpty_afterConstruction() {
        assertThat(stopList.isEmpty()).isTrue();
        assertThat(stopList.size()).isEqualTo(0);
    }

    @Test
    void should_addBuyStop() {
        stopList.add(buyStop(1L, 10000L));
        assertThat(stopList.size()).isEqualTo(1);
        assertThat(stopList.isEmpty()).isFalse();
    }

    @Test
    void should_addSellStop() {
        stopList.add(sellStop(1L, 10000L));
        assertThat(stopList.size()).isEqualTo(1);
    }

    @Test
    void should_removeByOrderId() {
        stopList.add(buyStop(1L, 10000L));
        StopEntry removed = Objects.requireNonNull(stopList.remove(1L));
        assertThat(removed.orderId()).isEqualTo(1L);
        assertThat(stopList.isEmpty()).isTrue();
    }

    @Test
    void should_returnNull_whenRemovingUnknown() {
        assertThat(stopList.remove(999L)).isNull();
    }

    @Test
    void should_triggerBuyStop_whenHighPxReachesStopPrice() {
        stopList.add(buyStop(1L, 10000L));
        List<StopEntry> triggered = stopList.checkTriggers(10000L, 9500L);
        assertThat(triggered).hasSize(1);
        assertThat(triggered.get(0).orderId()).isEqualTo(1L);
    }

    @Test
    void should_notTriggerBuyStop_whenHighPxBelowStopPrice() {
        stopList.add(buyStop(1L, 10000L));
        List<StopEntry> triggered = stopList.checkTriggers(9999L, 9000L);
        assertThat(triggered).isEmpty();
    }

    @Test
    void should_triggerSellStop_whenLowPxReachesStopPrice() {
        stopList.add(sellStop(1L, 10000L));
        List<StopEntry> triggered = stopList.checkTriggers(10500L, 10000L);
        assertThat(triggered).hasSize(1);
        assertThat(triggered.get(0).orderId()).isEqualTo(1L);
    }

    @Test
    void should_notTriggerSellStop_whenLowPxAboveStopPrice() {
        stopList.add(sellStop(1L, 10000L));
        List<StopEntry> triggered = stopList.checkTriggers(10500L, 10001L);
        assertThat(triggered).isEmpty();
    }

    @Test
    void should_triggerMultipleBuyStops_atDifferentPrices() {
        stopList.add(buyStop(1L, 9800L));
        stopList.add(buyStop(2L, 9900L));
        stopList.add(buyStop(3L, 10100L));  // above high px

        List<StopEntry> triggered = stopList.checkTriggers(10000L, 9000L);
        assertThat(triggered).hasSize(2);
    }

    @Test
    void should_triggerMultipleSellStops_atDifferentPrices() {
        stopList.add(sellStop(1L, 10200L));
        stopList.add(sellStop(2L, 10100L));
        stopList.add(sellStop(3L, 9800L));  // below low px

        List<StopEntry> triggered = stopList.checkTriggers(11000L, 10000L);
        assertThat(triggered).hasSize(2);
    }

    @Test
    void should_removeTriggeredEntries() {
        stopList.add(buyStop(1L, 9800L));
        stopList.add(buyStop(2L, 9900L));
        List<StopEntry> triggered = stopList.checkTriggers(10000L, 9000L);
        stopList.removeTriggered(triggered);
        assertThat(stopList.isEmpty()).isTrue();
    }

    @Test
    void should_removeOnlyTriggeredEntries() {
        stopList.add(buyStop(1L, 9800L));
        stopList.add(buyStop(2L, 10200L));  // not triggered
        List<StopEntry> triggered = stopList.checkTriggers(10000L, 9000L);
        stopList.removeTriggered(triggered);
        assertThat(stopList.size()).isEqualTo(1);
    }

    @Test
    void should_triggerBothBuyAndSellStops_inSameSweep() {
        stopList.add(buyStop(1L, 9500L));
        stopList.add(sellStop(2L, 10500L));
        List<StopEntry> triggered = stopList.checkTriggers(10500L, 9500L);
        assertThat(triggered).hasSize(2);
    }

    @Test
    void should_handleMultipleStopsAtSamePrice() {
        stopList.add(buyStop(1L, 10000L));
        stopList.add(buyStop(2L, 10000L));
        stopList.add(buyStop(3L, 10000L));
        List<StopEntry> triggered = stopList.checkTriggers(10000L, 9000L);
        assertThat(triggered).hasSize(3);
    }

    @Test
    void should_returnEmptyList_whenNoStopsExist() {
        List<StopEntry> triggered = stopList.checkTriggers(10000L, 9000L);
        assertThat(triggered).isEmpty();
    }

    @Test
    void should_reuseTriggeredList_betweenCalls() {
        stopList.add(buyStop(1L, 10000L));
        List<StopEntry> first = stopList.checkTriggers(10000L, 9000L);
        stopList.removeTriggered(first);

        stopList.add(buyStop(2L, 9500L));
        List<StopEntry> second = stopList.checkTriggers(10000L, 9000L);
        assertThat(second).isSameAs(first); // same pre-allocated list
    }

    // ---- AC-ST-01: buy stop triggers when highPx >= stopPx ----
    @Test
    void should_triggerBuyStop_when_highPxEqualsStopPx() {
        // AC-ST-01: exact boundary
        stopList.add(buyStop(1L, 10200L));
        List<StopEntry> triggered = stopList.checkTriggers(10200L, 10100L);
        assertThat(triggered).hasSize(1);
        assertThat(triggered.get(0).orderId()).isEqualTo(1L);
    }

    // AC-ST-02: sell stop triggers when lowPx <= stopPx
    @Test
    void should_triggerSellStop_when_lowPxEqualsStopPx() {
        stopList.add(sellStop(1L, 9800L));
        List<StopEntry> triggered = stopList.checkTriggers(10000L, 9800L);
        assertThat(triggered).hasSize(1);
        assertThat(triggered.get(0).orderId()).isEqualTo(1L);
    }

    // AC-ST-08: buy stops returned in ascending stop price order
    @Test
    void should_returnBuyStopsInAscendingOrder() {
        stopList.add(buyStop(3L, 10100L));
        stopList.add(buyStop(1L, 9800L));
        stopList.add(buyStop(2L, 10000L));

        List<StopEntry> triggered = stopList.checkTriggers(10200L, 9000L);
        assertThat(triggered).hasSize(3);
        // Ascending stop price order: 9800, 10000, 10100
        assertThat(triggered.get(0).stopPrice()).isEqualTo(9800L);
        assertThat(triggered.get(1).stopPrice()).isEqualTo(10000L);
        assertThat(triggered.get(2).stopPrice()).isEqualTo(10100L);
    }

    // AC-ST-09: sell stops returned in descending stop price order
    @Test
    void should_returnSellStopsInDescendingOrder() {
        stopList.add(sellStop(1L, 9800L));
        stopList.add(sellStop(2L, 10000L));
        stopList.add(sellStop(3L, 10200L));

        List<StopEntry> triggered = stopList.checkTriggers(11000L, 9700L);
        assertThat(triggered).hasSize(3);
        // Sell stops: highest trigger price first (descending order)
        assertThat(triggered.get(0).stopPrice()).isEqualTo(10200L);
        assertThat(triggered.get(1).stopPrice()).isEqualTo(10000L);
        assertThat(triggered.get(2).stopPrice()).isEqualTo(9800L);
    }

    // AC-ST-08: FIFO within price level
    @Test
    void should_returnFifoWithinPriceLevel_when_twoStopsAtSamePrice() {
        StopEntry first = buyStop(1L, 10000L);
        first.entryNanos(100L);
        stopList.add(first);

        StopEntry second = buyStop(2L, 10000L);
        second.entryNanos(200L);
        stopList.add(second);

        List<StopEntry> triggered = stopList.checkTriggers(10000L, 9000L);
        assertThat(triggered).hasSize(2);
        // First inserted should be first
        assertThat(triggered.get(0).orderId()).isEqualTo(1L);
        assertThat(triggered.get(1).orderId()).isEqualTo(2L);
    }

    // AC-ST-16: Topology A — triggered pending immediately advances to removed
    @Test
    void should_advanceToRemoved_when_syntheticCommandApplied() {
        stopList.add(buyStop(1L, 10000L));
        List<StopEntry> triggered = stopList.checkTriggers(10000L, 9000L);
        stopList.removeTriggered(triggered);

        assertThat(stopList.size()).isEqualTo(0);
        assertThat(stopList.getTriggeredPendingCount()).isEqualTo(0);
    }

    // Stop-limit entry
    @Test
    void should_addStopLimit_and_trigger() {
        StopEntry entry = Objects.requireNonNull(entryPool.claim());
        entry.orderId(1L).side(0).stopPrice(10000L).limitPrice(10050L)
                .quantity(100L).orderType(5); // STOP_LIMIT
        stopList.add(entry);

        assertThat(stopList.size()).isEqualTo(1);
        List<StopEntry> triggered = stopList.checkTriggers(10000L, 9000L);
        assertThat(triggered).hasSize(1);
        assertThat(triggered.get(0).orderType()).isEqualTo(5);
        assertThat(triggered.get(0).limitPrice()).isEqualTo(10050L);
    }

    // Index lookup
    @Test
    void should_containOrderIdInStopIndex_when_added() {
        stopList.add(buyStop(42L, 10000L));
        assertThat(stopList.containsOrder(42L)).isTrue();
    }

    @Test
    void should_removeFromStopIndex_when_removed() {
        stopList.add(buyStop(42L, 10000L));
        stopList.remove(42L);
        assertThat(stopList.containsOrder(42L)).isFalse();
    }

    // Partial trigger: only stops at or below highPx triggered
    @Test
    void should_triggerOnlyEligibleBuyStops_when_highPxPartial() {
        stopList.add(buyStop(1L, 10000L));
        stopList.add(buyStop(2L, 10200L));
        stopList.add(buyStop(3L, 10500L));

        List<StopEntry> triggered = stopList.checkTriggers(10200L, 9000L);
        assertThat(triggered).hasSize(2);
        stopList.removeTriggered(triggered);
        assertThat(stopList.size()).isEqualTo(1);
    }
}
