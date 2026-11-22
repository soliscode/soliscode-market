/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/// T-0266 / T-0423 — [MarketDataSlots] reads which slot this process holds from the
/// coordinator's bindings, and follows their changes.
@Tag("unit")
final class MarketDataSlotsTest {

    private static final String PREFIX = "/market/orchestrator/market-data/r1/";
    private static final String SLOTS = PREFIX + "slots/";

    private final MockEtcd etcd = new MockEtcd();
    private final List<Integer> heard = new ArrayList<>();

    @Test
    @DisplayName("the lowest slot bound to this process is held, read at start")
    void theLowestSlotBoundToThisProcessIsHeldReadAtStart() {
        etcd.record(SLOTS + "3", "{\"slot\":3,\"process\":2}");
        etcd.record(SLOTS + "1", "{\"slot\":1, \"process\" : 2}");
        etcd.record(SLOTS + "0", "{\"slot\":0,\"process\":5}");
        etcd.record(SLOTS + "x", "{\"process\":2}");
        etcd.record(PREFIX + "other", "{\"process\":2}");

        MarketDataSlots slots = start(2);

        assertThat(slots.slot()).isEqualTo(1);
        assertThat(slots.process()).isEqualTo(2);
        assertThat(heard).containsExactly(1);
    }

    @Test
    @DisplayName("a process bound to no slot is a spare and hears nothing at start")
    void aProcessBoundToNoSlotIsASpareAndHearsNothingAtStart() {
        etcd.record(SLOTS + "0", "{\"slot\":0,\"process\":5}");

        MarketDataSlots slots = start(2);

        assertThat(slots.slot()).isEqualTo(-1);
        assertThat(heard).isEmpty();
    }

    @Test
    @DisplayName("the watch follows bindings put and deleted")
    void theWatchFollowsBindingsPutAndDeleted() {
        MarketDataSlots slots = start(2);

        etcd.deliver(MockEtcd.put(SLOTS + "4", "{\"process\":2}"));
        assertThat(slots.slot()).isEqualTo(4);
        etcd.deliver(MockEtcd.put(SLOTS + "2", "{\"process\":2}"), MockEtcd.put(SLOTS + "5", "{\"process\":2}"));
        assertThat(slots.slot()).isEqualTo(2);
        etcd.deliver(MockEtcd.delete(SLOTS + "2"), MockEtcd.delete(PREFIX + "unrelated"));
        assertThat(slots.slot()).isEqualTo(4);
        etcd.deliver(MockEtcd.put(SLOTS + "4", "{\"process\":7}"));
        assertThat(slots.slot()).isEqualTo(5);
        etcd.deliver(MockEtcd.put(SLOTS + "5", "{}"));
        assertThat(slots.slot()).as("a binding naming no process holds nothing").isEqualTo(-1);
        etcd.deliver(MockEtcd.delete(SLOTS + "9"));

        assertThat(heard).containsExactly(4, 2, 4, 5, -1);
    }

    @Test
    @DisplayName("closing closes the watch")
    void closingClosesTheWatch() {
        MarketDataSlots slots = start(2);

        slots.close();

        verify(etcd.watcher()).close();
    }

    @Test
    @DisplayName("closing before start does nothing")
    void closingBeforeStartDoesNothing() {
        new MarketDataSlots(etcd.client(), PREFIX, 2).close();

        verify(etcd.watcher(), never()).close();
    }

    private MarketDataSlots start(final int process) {
        MarketDataSlots slots = new MarketDataSlots(etcd.client(), PREFIX, process);
        slots.start(heard::add);
        return slots;
    }
}
