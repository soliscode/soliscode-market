/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class DealerListLoaderTest {

    private SessionRegistry registry;
    private DealerListLoader loader;

    @BeforeEach
    void setUp() {
        registry = new SessionRegistry();
        registry.register(new SessionRegistry.SessionInfo(
                "MARKET", "DEALER1", 10, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), false));
        registry.register(new SessionRegistry.SessionInfo(
                "MARKET", "DEALER2", 20, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), false));
        loader = new DealerListLoader(registry);
    }

    @Test
    @DisplayName("add dealer known comp id registers it for the instrument by its CompID")
    void addDealerKnownCompIdRegistersForInstrument() {
        loader.addDealer(1, "DEALER1");

        Map<Integer, List<String>> map = loader.buildInstrumentDealerMap();

        assertThat(map).containsOnlyKeys(1);
        assertThat(map.get(1)).containsExactly("DEALER1");
    }

    @Test
    @DisplayName("add dealer unknown comp id is ignored")
    void addDealerUnknownCompIdIsIgnored() {
        loader.addDealer(1, "UNKNOWN_DEALER");

        assertThat(loader.buildInstrumentDealerMap()).isEmpty();
    }

    @Test
    @DisplayName("add dealer multiple instruments registered independently, in the order added, once each")
    void addDealerMultipleInstrumentsRegisteredIndependently() {
        loader.addDealer(1, "DEALER2");
        loader.addDealer(1, "DEALER1");
        loader.addDealer(1, "DEALER2");
        loader.addDealer(2, "DEALER2");

        Map<Integer, List<String>> map = loader.buildInstrumentDealerMap();

        assertThat(map.get(1)).containsExactly("DEALER2", "DEALER1");
        assertThat(map.get(2)).containsExactly("DEALER2");
    }

    @Test
    @DisplayName("build instrument dealer map returns empty map when no add called")
    void buildInstrumentDealerMapReturnsEmptyMapWhenNoAddCalled() {
        assertThat(loader.buildInstrumentDealerMap()).isEmpty();
    }
}
