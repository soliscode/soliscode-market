package com.soliscode.market.session;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class MarketStateManagerTest {

    @Test
    void should_beClosedByDefault() {
        MarketStateManager mgr = new MarketStateManager();
        assertThat(mgr.isOpen()).isFalse();
    }

    @Test
    void should_beOpen_after_open() {
        MarketStateManager mgr = new MarketStateManager();
        mgr.open();
        assertThat(mgr.isOpen()).isTrue();
    }

    @Test
    void should_beClosed_after_close() {
        MarketStateManager mgr = new MarketStateManager();
        mgr.open();
        mgr.close();
        assertThat(mgr.isOpen()).isFalse();
    }

    @Test
    void should_beIdempotent_when_openCalledTwice() {
        MarketStateManager mgr = new MarketStateManager();
        mgr.open();
        mgr.open();
        assertThat(mgr.isOpen()).isTrue();
    }
}
