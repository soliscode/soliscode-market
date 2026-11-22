/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class AdminInstrumentResolverTest {

    private AdminInstrumentResolver resolver() {
        return new AdminInstrumentResolver(List.of(
            new AdminInstrumentResolver.InstrumentEntry("AAPL", 1),
            new AdminInstrumentResolver.InstrumentEntry("MSFT", 2),
            new AdminInstrumentResolver.InstrumentEntry("GOOG", 3)
        ));
    }

    @Test
    @DisplayName("should resolve symbol to instrument id")
    void shouldResolveSymbolToInstrumentId() {
        assertThat(resolver().resolveSymbol("AAPL")).isEqualTo(1);
        assertThat(resolver().resolveSymbol("MSFT")).isEqualTo(2);
    }

    @Test
    @DisplayName("should resolve id to symbol")
    void shouldResolveIdToSymbol() {
        assertThat(resolver().resolveId(1)).isEqualTo("AAPL");
        assertThat(resolver().resolveId(3)).isEqualTo("GOOG");
    }

    @Test
    @DisplayName("should throw instrument not found exception for unknown symbol")
    void shouldThrowInstrumentNotFoundExceptionForUnknownSymbol() {
        assertThatThrownBy(() -> resolver().resolveSymbol("UNKNOWN"))
            .isInstanceOf(InstrumentNotFoundException.class)
            .hasMessageContaining("UNKNOWN");
    }

    @Test
    @DisplayName("should throw instrument not found exception for unknown id")
    void shouldThrowInstrumentNotFoundExceptionForUnknownId() {
        assertThatThrownBy(() -> resolver().resolveId(999))
            .isInstanceOf(InstrumentNotFoundException.class)
            .hasMessageContaining("999");
    }

    @Test
    @DisplayName("should return true for known symbol")
    void shouldReturnTrueForKnownSymbol() {
        assertThat(resolver().isKnownSymbol("AAPL")).isTrue();
    }

    @Test
    @DisplayName("should return false for unknown symbol")
    void shouldReturnFalseForUnknownSymbol() {
        assertThat(resolver().isKnownSymbol("XYZ")).isFalse();
    }

    @Test
    @DisplayName("should handle empty instrument list")
    void shouldHandleEmptyInstrumentList() {
        AdminInstrumentResolver empty = new AdminInstrumentResolver(List.of());
        assertThat(empty.isKnownSymbol("AAPL")).isFalse();
    }

    @Test
    @DisplayName("live source resolves instruments added after construction")
    void liveSourceResolvesInstrumentsAddedAfterConstruction() {
        List<AdminInstrumentResolver.InstrumentEntry> live = new ArrayList<>();
        AdminInstrumentResolver resolver = new AdminInstrumentResolver(() -> live);
        assertThat(resolver.isKnownSymbol("AAPL")).isFalse();

        live.add(new AdminInstrumentResolver.InstrumentEntry("AAPL", 1));

        assertThat(resolver.resolveSymbol("AAPL")).isEqualTo(1);
        assertThat(resolver.resolveId(1)).isEqualTo("AAPL");
    }
}
