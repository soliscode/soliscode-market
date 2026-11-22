/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class MarketStateManagerTest {

    @Test
    @DisplayName("should be closed by default")
    void shouldBeClosedByDefault() {
        MarketStateManager mgr = new MarketStateManager();
        assertThat(mgr.isOpen()).isFalse();
    }

    @Test
    @DisplayName("should be open after open")
    void shouldBeOpenAfterOpen() {
        MarketStateManager mgr = new MarketStateManager();
        mgr.open();
        assertThat(mgr.isOpen()).isTrue();
    }

    @Test
    @DisplayName("should be closed after close")
    void shouldBeClosedAfterClose() {
        MarketStateManager mgr = new MarketStateManager();
        mgr.open();
        mgr.close();
        assertThat(mgr.isOpen()).isFalse();
    }

    @Test
    @DisplayName("should be idempotent when open called twice")
    void shouldBeIdempotentWhenOpenCalledTwice() {
        MarketStateManager mgr = new MarketStateManager();
        mgr.open();
        mgr.open();
        assertThat(mgr.isOpen()).isTrue();
    }
}
