/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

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
        loader = new DealerListLoader(registry, new ConcurrentHashMap<>());
    }

    @Test
    @DisplayName("add dealer known comp id registers for instrument")
    void addDealerKnownCompIdRegistersForInstrument() {
        loader.addDealer(1, "DEALER1");

        Map<Integer, int[]> map = loader.buildInstrumentDealerMap();

        assertThat(map).containsKey(1);
        assertThat(map.get(1)).hasSize(1);
        // Dealer ID is stable and comes from the compIdToDealerId map
        assertThat(loader.compIdToDealerId()).containsKey("DEALER1");
        assertThat(Objects.requireNonNull(map.get(1))[0])
                .isEqualTo(loader.compIdToDealerId().get("DEALER1"));
    }

    @Test
    @DisplayName("add dealer unknown comp id is ignored")
    void addDealerUnknownCompIdIsIgnored() {
        loader.addDealer(1, "UNKNOWN_DEALER");

        Map<Integer, int[]> map = loader.buildInstrumentDealerMap();

        assertThat(map).isEmpty();
    }

    @Test
    @DisplayName("add dealer multiple instruments registered independently")
    void addDealerMultipleInstrumentsRegisteredIndependently() {
        loader.addDealer(1, "DEALER1");
        loader.addDealer(2, "DEALER2");

        Map<Integer, int[]> map = loader.buildInstrumentDealerMap();
        Map<String, Integer> ids = loader.compIdToDealerId();

        assertThat(map.get(1)).containsExactly(ids.get("DEALER1"));
        assertThat(map.get(2)).containsExactly(ids.get("DEALER2"));
        // Two dealers in different firms get different IDs
        assertThat(ids.get("DEALER1")).isNotEqualTo(ids.get("DEALER2"));
    }

    @Test
    @DisplayName("add dealer same dealer twice deduplicated in all dealers")
    void addDealerSameDealerTwiceDeduplicatedInAllDealers() {
        loader.addDealer(1, "DEALER1");
        loader.addDealer(2, "DEALER1"); // same dealer, different instrument

        int[] allDealers = loader.buildAllDealers();
        // DEALER1 should appear only once in the global list
        assertThat(allDealers).hasSize(1);
        assertThat(allDealers[0]).isEqualTo(loader.compIdToDealerId().get("DEALER1"));
    }

    @Test
    @DisplayName("build all dealers returns all unique session ids")
    void buildAllDealersReturnsAllUniqueSessionIds() {
        loader.addDealer(1, "DEALER1");
        loader.addDealer(2, "DEALER2");

        int[] allDealers = loader.buildAllDealers();
        Map<String, Integer> ids = loader.compIdToDealerId();

        assertThat(allDealers).containsExactlyInAnyOrder(
                ids.get("DEALER1"), ids.get("DEALER2"));
    }

    @Test
    @DisplayName("build instrument dealer map returns empty map when no add called")
    void buildInstrumentDealerMapReturnsEmptyMapWhenNoAddCalled() {
        Map<Integer, int[]> map = loader.buildInstrumentDealerMap();
        assertThat(map).isEmpty();
    }

    @Test
    @DisplayName("build all dealers returns empty array when no add called")
    void buildAllDealersReturnsEmptyArrayWhenNoAddCalled() {
        int[] all = loader.buildAllDealers();
        assertThat(all).isEmpty();
    }

    @Test
    @DisplayName("dealer ids are unique per comp id not per firm")
    void dealerIdsAreUniquePerCompIdNotPerFirm() {
        // DEALER1 and DEALER2 both belong to different firms (10, 20), but the
        // important invariant is that each CompID gets a unique dealer ID even
        // if two CompIDs happened to share a firmId.
        loader.addDealer(1, "DEALER1");
        loader.addDealer(1, "DEALER2");

        Map<Integer, int[]> map = loader.buildInstrumentDealerMap();
        Map<String, Integer> ids = loader.compIdToDealerId();

        assertThat(map.get(1)).hasSize(2);
        assertThat(ids.get("DEALER1")).isNotEqualTo(ids.get("DEALER2"));
    }

    /// T-0304: a dealer's id is stable and unique, whoever assigns it first: the loader at start-up,
    /// the acceptor at the dealer's logon, or a dealer list resolved when an RFQ opens.
    @Test
    @DisplayName("dealer id for is stable and unique whoever assigns it")
    void dealerIdForIsStableAndUniqueWhoeverAssignsIt() {
        Map<String, Integer> ids = new ConcurrentHashMap<>();
        int first = DealerListLoader.dealerIdFor(ids, "DEALER1");
        int second = DealerListLoader.dealerIdFor(ids, "DEALER2");

        assertThat(first).isNotEqualTo(second);
        assertThat(DealerListLoader.dealerIdFor(ids, "DEALER1")).isEqualTo(first);
        assertThat(first).isGreaterThanOrEqualTo(0x10000000);
        assertThat(ids).containsOnlyKeys("DEALER1", "DEALER2");
    }
}
