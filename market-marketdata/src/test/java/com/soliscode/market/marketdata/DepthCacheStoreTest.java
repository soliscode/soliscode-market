package com.soliscode.market.marketdata;

import java.util.EnumSet;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class DepthCacheStoreTest {

    private DepthCacheEntry makeEntry() {
        return new DepthCacheEntry(5, "AAPL", EnumSet.of(FieldGroup.DEPTH));
    }

    @Test
    void aSymbol_resolvesToItsInstrument_whateverTheId() {
        DepthCacheStore store = new DepthCacheStore(4);
        store.register(1, makeEntry());
        store.register(3_434, new DepthCacheEntry(5, "MSFT", EnumSet.of(FieldGroup.DEPTH)));

        assertThat(store.instrumentIdOf("AAPL")).isEqualTo(1);
        assertThat(store.instrumentIdOf("MSFT")).isEqualTo(3_434);
        assertThat(store.instrumentIdOf("NONE")).isEqualTo(-1);
    }

    @Test
    void aReRegisteredInstrument_isFoundByItsNewSymbolOnly() {
        DepthCacheStore store = new DepthCacheStore(4);
        store.register(7, makeEntry());
        store.register(7, new DepthCacheEntry(5, "MSFT", EnumSet.of(FieldGroup.DEPTH)));

        assertThat(store.instrumentIdOf("MSFT")).isEqualTo(7);
        assertThat(store.instrumentIdOf("AAPL")).isEqualTo(-1);
    }

    @Test
    void should_returnNull_when_instrumentNotRegistered() {
        DepthCacheStore store = new DepthCacheStore(10);
        assertThat(store.get(99)).isNull();
    }

    @Test
    void should_storeAndRetrieve_when_registered() {
        DepthCacheStore store = new DepthCacheStore(10);
        DepthCacheEntry entry = makeEntry();
        store.register(1, entry);
        assertThat(store.get(1)).isSameAs(entry);
    }

    @Test
    void should_returnCorrectEntry_when_multipleInstrumentsRegistered() {
        DepthCacheStore store = new DepthCacheStore(10);
        DepthCacheEntry e1 = makeEntry();
        DepthCacheEntry e2 = new DepthCacheEntry(5, "MSFT", EnumSet.of(FieldGroup.DEPTH));
        store.register(1, e1);
        store.register(2, e2);
        assertThat(store.get(1)).isSameAs(e1);
        assertThat(store.get(2)).isSameAs(e2);
    }

    @Test
    void should_overwrite_when_sameInstrumentRegisteredTwice() {
        DepthCacheStore store = new DepthCacheStore(10);
        DepthCacheEntry e1 = makeEntry();
        DepthCacheEntry e2 = makeEntry();
        store.register(1, e1);
        store.register(1, e2);
        assertThat(store.get(1)).isSameAs(e2);
    }

    @Test
    void reset_clearsBidCount_onAllRegisteredEntries() {
        DepthCacheStore store = new DepthCacheStore(10);
        DepthCacheEntry e1 = makeEntry();
        DepthCacheEntry e2 = new DepthCacheEntry(5, "MSFT", EnumSet.of(FieldGroup.DEPTH));
        store.register(1, e1);
        store.register(2, e2);
        store.reset();
        assertThat(e1.bidCount()).isEqualTo(0);
        assertThat(e2.bidCount()).isEqualTo(0);
    }
}
