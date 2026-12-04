/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.OrderContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0513 (ADR 056, sections 1 and 4) — the parts that take a gateway's state as it is read back:
/// the open exposure and the resting-order counts take an order with no limit applied, the
/// `ClOrdID` index takes a used `ClOrdID` for the retention without displacing an entry it has,
/// and the gateway's own `ExecID`s are its fence record's identity, a full stop and a count from 1.
@Tag("unit")
class ReadBackStatePartsTest {

    @Test
    @DisplayName("an installed order is tracked over the session's limit, and a later order is refused by it")
    void anInstalledOrderIsTrackedOverTheLimit() {
        OpenOrderTrackers trackers = new OpenOrderTrackers(500_000L);

        trackers.installOrder(1, 101L, 400_000L);
        trackers.installOrder(1, 102L, 400_000L);

        assertThat(trackers.exposureOf(1)).as("no limit applies to an order that is open already")
                .isEqualTo(800_000L);
        assertThat(trackers.notionalOf(102L)).isEqualTo(400_000L);
        assertThat(trackers.ordersTracked()).isEqualTo(2);
        assertThat(trackers.tryAddOrder(1, 103L, 1L)).as("a new order is checked as usual").isFalse();
        assertThat(trackers.exposureOf(2)).as("another session").isZero();
    }

    @Test
    @DisplayName("installing an order again replaces what was counted for it, and its end releases it")
    void installingAgainReplacesWhatWasCounted() {
        OpenOrderTrackers trackers = new OpenOrderTrackers(0L);
        trackers.installOrder(1, 101L, 400_000L);
        trackers.installOrder(1, 101L, 150_000L);
        assertThat(trackers.exposureOf(1)).isEqualTo(150_000L);
        assertThat(trackers.totalExposure()).isEqualTo(150_000L);
        assertThat(trackers.ordersTracked()).isEqualTo(1);

        trackers.removeOrder(101L);
        assertThat(trackers.exposureOf(1)).isZero();
        assertThat(trackers.notionalOf(101L)).isEqualTo(-1L);

        OpenOrderTracker one = new OpenOrderTracker(100L);
        one.installOrder(7L, 300L);
        one.installOrder(7L, 250L);
        one.installOrder(8L, 50L);
        assertThat(one.getExposure()).isEqualTo(300L);
        assertThat(one.getRestingCount()).isEqualTo(2);
        one.removeOrder(7L);
        assertThat(one.getExposure()).isEqualTo(50L);
    }

    @Test
    @DisplayName("an installed order is counted over every limit, once, and per firm only when it has a firm")
    void anInstalledOrderIsCountedOverEveryLimit() {
        RestingOrderCounts counts = new RestingOrderCounts(1, 1, 1);

        counts.install(1L, 5, 10);
        counts.install(2L, 5, 10);
        counts.install(2L, 5, 10);
        counts.install(3L, 6, 0);

        assertThat(counts.countOfSession(5)).isEqualTo(2);
        assertThat(counts.countOfFirm(10)).isEqualTo(2);
        assertThat(counts.countOfSession(6)).isEqualTo(1);
        assertThat(counts.countOfFirm(0)).as("no firm: not counted per firm").isZero();
        assertThat(counts.total()).isEqualTo(3);
        assertThat(counts.tryAdd(4L, 5, 10)).as("a new order is checked as usual")
                .isEqualTo(RestingOrderCounts.Layer.SESSION);

        counts.remove(2L);
        counts.remove(3L);
        assertThat(counts.countOfSession(5)).isEqualTo(1);
        assertThat(counts.countOfFirm(10)).isEqualTo(1);
        assertThat(counts.total()).isEqualTo(1);
    }

    @Test
    @DisplayName("a used ClOrdID is kept for the ClOrdID retention; an empty one is ignored, and one that is in "
            + "the index already keeps its order")
    void aUsedClOrdIdIsKeptForTheRetention() {
        OrderContextStore store = new OrderContextStore();
        store.retention(1_000L, 10, 5_000L, 100);
        store.put(new MutableOrderContext(new OrderContext(11L, "OPEN", 1, 1, 0, 0, 0, 10_000L, 100L, 0L, 0L, 0, 7,
                0L, 0L, null, 0L, (byte) 0, 0, 0L, 0), "AAPL", null));

        store.installUsedClOrdId("", 12L, 50_000L);
        assertThat(store.isClOrdIdUsed("")).isFalse();
        assertThat(store.retiredClOrdIds()).isZero();

        store.installUsedClOrdId("OPEN", 99L, 50_000L);
        assertThat(store.lookupByClOrdId("OPEN")).as("the open order's entry is not overwritten").isEqualTo(11L);
        assertThat(store.retiredClOrdIds()).as("and it is not given an end").isZero();

        store.installUsedClOrdId("USED", 12L, 50_000L);
        store.installUsedClOrdId("USED", 13L, 60_000L);
        assertThat(store.lookupByClOrdId("USED")).as("the first one's").isEqualTo(12L);
        assertThat(store.retiredClOrdIds()).isEqualTo(1);

        assertThat(store.expire(54_999L)).isZero();
        assertThat(store.isClOrdIdUsed("USED")).isTrue();
        store.expire(55_000L);
        assertThat(store.isClOrdIdUsed("USED")).as("released after the retention, from when it was read back")
                .isFalse();
        assertThat(store.isClOrdIdUsed("OPEN")).isTrue();
    }

    @Test
    @DisplayName("a gateway's own ExecIDs are decimal numbers until it has a fence record, then the record's "
            + "identity, a full stop and a count from 1")
    void execIdsUnderAFenceRecord() {
        ExecIdGenerator ids = new ExecIdGenerator(41L);
        assertThat(ids.next()).isEqualTo("42");
        assertThat(ids.next()).isEqualTo("43");

        ids.under("0000A1000000000077");
        assertThat(ids.current()).isZero();
        assertThat(ids.next()).isEqualTo("0000A1000000000077.1");
        assertThat(ids.next()).isEqualTo("0000A1000000000077.2");
        assertThat(ids.current()).isEqualTo(2L);

        ids.under("B2");
        assertThat(ids.next()).as("another fence record: the count starts again").isEqualTo("B2.1");
    }

    @Test
    @DisplayName("an identity that is empty or has a full stop is refused, and the ids go on as before")
    void anIdentityThatIsNotARecordsIsRefused() {
        ExecIdGenerator ids = new ExecIdGenerator(0L);

        assertThatThrownBy(() -> ids.under("")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ids.under("A.1")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("A.1");

        assertThat(ids.next()).isEqualTo("1");
    }
}
