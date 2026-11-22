/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.instrument;

import java.util.Collection;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.refdata.InMemoryInstrumentService;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AdminInstrumentRestControllerGetTest {

    private static final Principal SYSTEM = new Principal("system", Set.of("VENUE_OPERATOR"), null);

    private InMemoryInstrumentService instrumentService;
    private AdminInstrumentRestController controller;

    @BeforeEach
    void setUp() {
        instrumentService = new InMemoryInstrumentService();
        controller = new AdminInstrumentRestController(instrumentService, 100L);
    }

    // ------------------------------------------------------------------
    // GET /admin/instruments
    // ------------------------------------------------------------------

    @Test
    @DisplayName("list instruments empty returns empty list")
    void listInstrumentsEmptyReturnsEmptyList() {
        ResponseEntity<?> response = controller.listInstruments();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertThat(((Collection<?>) body.get("instruments"))).isEmpty();
    }

    @Test
    @DisplayName("list instruments with instruments returns all")
    void listInstrumentsWithInstrumentsReturnsAll() {
        instrumentService.applyInstrumentCreated(instrument(1, "AAPL"), SYSTEM);
        instrumentService.applyInstrumentCreated(instrument(2, "MSFT"), SYSTEM);

        ResponseEntity<?> response = controller.listInstruments();

        @SuppressWarnings("unchecked")
        Collection<?> instruments = (Collection<?>) ((Map<?, ?>) response.getBody()).get("instruments");
        assertThat(instruments).hasSize(2);
    }

    // ------------------------------------------------------------------
    // GET /admin/instruments/{id}
    // ------------------------------------------------------------------

    @Test
    @DisplayName("get instrument existing id returns 200")
    void getInstrumentExistingIdReturns200() {
        instrumentService.applyInstrumentCreated(instrument(1, "AAPL"), SYSTEM);

        ResponseEntity<?> response = controller.getInstrument(1);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertThat(body).containsKey("instrument");
    }

    @Test
    @DisplayName("get instrument unknown id returns 404")
    void getInstrumentUnknownIdReturns404() {
        ResponseEntity<?> response = controller.getInstrument(99);

        assertThat(response.getStatusCode().value()).isEqualTo(404);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertThat(body.get("code")).isEqualTo("NOT_FOUND");
    }

    @Test
    @SuppressWarnings("NullAway")
    @DisplayName("get instrument returns correct symbol")
    void getInstrumentReturnsCorrectSymbol() {
        instrumentService.applyInstrumentCreated(instrument(1, "AAPL"), SYSTEM);

        ResponseEntity<?> response = controller.getInstrument(1);

        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        @SuppressWarnings("unchecked")
        Map<String, Object> instr = (Map<String, Object>) body.get("instrument");
        assertThat(instr.get("symbol")).isEqualTo("AAPL");
    }

    /// T-0290 (ADR 046): prices are decimal strings, exact at 9 decimals; a limit of 0 is omitted.
    @Test
    @SuppressWarnings({"NullAway", "unchecked"})
    @DisplayName("get instrument shows prices as decimal strings")
    void getInstrumentShowsPricesAsDecimalStrings() {
        instrumentService.applyInstrumentCreated(new Instrument(3, "UST10Y",
                3_906_250L, 90_000_000_000L, 0L, 1L, 0L,
                TradingMode.ORDER,
                0L, 0L,
                false, null, 0,
                0L, false, false, "DEFAULT", 0L, 0L), SYSTEM);

        Map<String, Object> instr = (Map<String, Object>) ((Map<String, Object>) controller.getInstrument(3)
                .getBody()).get("instrument");
        assertThat(instr.get("tick")).isEqualTo("0.00390625");
        assertThat(instr.get("lowestPrice")).isEqualTo("90");
        assertThat(instr).doesNotContainKeys("highestPrice", "tickSize", "minPrice", "maxPrice");
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    @SuppressWarnings("NullAway")
    private static Instrument instrument(final int id, final String symbol) {
        return new Instrument(id, symbol,
                100L, 0L, 0L, 1L, 0L,
                TradingMode.ORDER,
                0L, 0L,
                false, null, 0,
                0L, false, false, "DEFAULT", 0L, 0L);
    }
}
