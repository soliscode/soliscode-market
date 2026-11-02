package com.soliscode.market.session;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.BeforeEach;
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
    void addDealer_knownCompId_registersForInstrument() {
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
    void addDealer_unknownCompId_isIgnored() {
        loader.addDealer(1, "UNKNOWN_DEALER");

        Map<Integer, int[]> map = loader.buildInstrumentDealerMap();

        assertThat(map).isEmpty();
    }

    @Test
    void addDealer_multipleInstruments_registeredIndependently() {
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
    void addDealer_sameDealerTwice_deduplicatedInAllDealers() {
        loader.addDealer(1, "DEALER1");
        loader.addDealer(2, "DEALER1"); // same dealer, different instrument

        int[] allDealers = loader.buildAllDealers();
        // DEALER1 should appear only once in the global list
        assertThat(allDealers).hasSize(1);
        assertThat(allDealers[0]).isEqualTo(loader.compIdToDealerId().get("DEALER1"));
    }

    @Test
    void buildAllDealers_returnsAllUniqueSessionIds() {
        loader.addDealer(1, "DEALER1");
        loader.addDealer(2, "DEALER2");

        int[] allDealers = loader.buildAllDealers();
        Map<String, Integer> ids = loader.compIdToDealerId();

        assertThat(allDealers).containsExactlyInAnyOrder(
                ids.get("DEALER1"), ids.get("DEALER2"));
    }

    @Test
    void buildInstrumentDealerMap_returnsEmptyMap_whenNoAddCalled() {
        Map<Integer, int[]> map = loader.buildInstrumentDealerMap();
        assertThat(map).isEmpty();
    }

    @Test
    void buildAllDealers_returnsEmptyArray_whenNoAddCalled() {
        int[] all = loader.buildAllDealers();
        assertThat(all).isEmpty();
    }

    @Test
    void dealerIds_areUniquePerCompId_notPerFirm() {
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
    void dealerIdFor_isStableAndUnique_whoeverAssignsIt() {
        Map<String, Integer> ids = new ConcurrentHashMap<>();
        int first = DealerListLoader.dealerIdFor(ids, "DEALER1");
        int second = DealerListLoader.dealerIdFor(ids, "DEALER2");

        assertThat(first).isNotEqualTo(second);
        assertThat(DealerListLoader.dealerIdFor(ids, "DEALER1")).isEqualTo(first);
        assertThat(first).isGreaterThanOrEqualTo(0x10000000);
        assertThat(ids).containsOnlyKeys("DEALER1", "DEALER2");
    }
}
