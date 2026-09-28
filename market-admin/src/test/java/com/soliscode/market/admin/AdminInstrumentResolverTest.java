package com.soliscode.market.admin;

import java.util.ArrayList;
import java.util.List;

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
    void should_resolveSymbol_toInstrumentId() {
        assertThat(resolver().resolveSymbol("AAPL")).isEqualTo(1);
        assertThat(resolver().resolveSymbol("MSFT")).isEqualTo(2);
    }

    @Test
    void should_resolveId_toSymbol() {
        assertThat(resolver().resolveId(1)).isEqualTo("AAPL");
        assertThat(resolver().resolveId(3)).isEqualTo("GOOG");
    }

    @Test
    void should_throwInstrumentNotFoundException_forUnknownSymbol() {
        assertThatThrownBy(() -> resolver().resolveSymbol("UNKNOWN"))
            .isInstanceOf(InstrumentNotFoundException.class)
            .hasMessageContaining("UNKNOWN");
    }

    @Test
    void should_throwInstrumentNotFoundException_forUnknownId() {
        assertThatThrownBy(() -> resolver().resolveId(999))
            .isInstanceOf(InstrumentNotFoundException.class)
            .hasMessageContaining("999");
    }

    @Test
    void should_returnTrue_forKnownSymbol() {
        assertThat(resolver().isKnownSymbol("AAPL")).isTrue();
    }

    @Test
    void should_returnFalse_forUnknownSymbol() {
        assertThat(resolver().isKnownSymbol("XYZ")).isFalse();
    }

    @Test
    void should_handleEmptyInstrumentList() {
        AdminInstrumentResolver empty = new AdminInstrumentResolver(List.of());
        assertThat(empty.isKnownSymbol("AAPL")).isFalse();
    }

    @Test
    void liveSource_resolvesInstrumentsAddedAfterConstruction() {
        List<AdminInstrumentResolver.InstrumentEntry> live = new ArrayList<>();
        AdminInstrumentResolver resolver = new AdminInstrumentResolver(() -> live);
        assertThat(resolver.isKnownSymbol("AAPL")).isFalse();

        live.add(new AdminInstrumentResolver.InstrumentEntry("AAPL", 1));

        assertThat(resolver.resolveSymbol("AAPL")).isEqualTo(1);
        assertThat(resolver.resolveId(1)).isEqualTo("AAPL");
    }
}
