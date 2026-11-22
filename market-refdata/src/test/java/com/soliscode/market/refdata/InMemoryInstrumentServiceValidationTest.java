/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.refdata;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.InstrumentUpdate;
import com.soliscode.market.api.NewInstrumentRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SecurityIdSource;
import com.soliscode.market.api.TradingMode;

import static com.soliscode.market.refdata.RecordWith.with;
import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [InMemoryInstrumentService#validateUpdateInstrument]: each rejection in the order
/// the checks run, and that a field the update keeps or clears is not checked against its bounds.
@Tag("unit")
class InMemoryInstrumentServiceValidationTest {

    private static final Principal ADMIN = new Principal("ops", Set.of("VENUE_OPERATOR"), null);

    private static final InstrumentUpdate NO_CHANGE = new InstrumentUpdate(null, null, null, null, null, null, null,
            null, null, null, null, null, null,
            FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
            FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
            FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
            FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
            FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep());
    private static final InstrumentUpdate TICK = with(NO_CHANGE, "tickSize", 5L);

    private final InMemoryInstrumentService svc = new InMemoryInstrumentService();

    private static InstrumentReference cusip(final String id) {
        return new InstrumentReference("TNOTE", id, SecurityIdSource.CUSIP, new BigDecimal("4.5"),
                LocalDate.of(2033, 11, 15), null, "USD");
    }

    private static NewInstrumentRequest request(final int id, final String symbol,
                                                final InstrumentReference reference) {
        return new NewInstrumentRequest(id, symbol, 1L, 0L, 0L, 1L, 0L, TradingMode.ORDER, 1L, 0L,
                false, null, 0, 0L, null, reference);
    }

    @BeforeEach
    void setUp() throws Exception {
        svc.createInstrument(request(1, "ONE", cusip("91282CJL6")), ADMIN, "list").get();
        svc.createInstrument(request(2, "TWO", cusip("912810TM0")), ADMIN, "list").get();
    }

    @Test
    @DisplayName("a missing or empty update, a missing reason and an unknown instrument are refused first")
    void preconditions() {
        assertThat(svc.validateUpdateInstrument(1, null, ADMIN, "r")).hasMessage("update must not be null");
        assertThat(svc.validateUpdateInstrument(1, NO_CHANGE, ADMIN, "r")).hasMessage("update must not be empty");
        assertThat(svc.validateUpdateInstrument(1, TICK, ADMIN, " ")).hasMessage("reason must not be blank");
        assertThat(svc.validateUpdateInstrument(1, TICK, ADMIN, null)).hasMessage("reason must not be blank");
        assertThat(svc.validateUpdateInstrument(9, TICK, ADMIN, "r")).hasMessage("unknown instrument: 9");
        assertThat(svc.validateUpdateInstrument(1, TICK, ADMIN, "r")).isNull();
    }

    @Test
    @DisplayName("each value the update sets is checked against its bound")
    void fieldBounds() {
        assertThat(problem(with(NO_CHANGE, "tickSize", 0L))).hasMessage("tickSize must be positive: 0");
        assertThat(problem(with(NO_CHANGE, "lotSize", -1L))).hasMessage("lotSize must be positive: -1");
        assertThat(problem(with(NO_CHANGE, "lotSize", 10L))).isNull();
        assertThat(problem(with(NO_CHANGE, "rfqMinDealers", FieldOverride.set(0))))
                .hasMessage("rfqMinDealers must be positive: 0");
        assertThat(problem(with(NO_CHANGE, "contractMultiplier", FieldOverride.set(0L))))
                .hasMessage("contractMultiplier must be 1 or more: 0");
        assertThat(problem(with(NO_CHANGE, "rfqMinQuoteSize", FieldOverride.set(-1L))))
                .hasMessage("rfqMinQuoteSize must be 0 or more: -1");
        assertThat(problem(with(NO_CHANGE, "rfqDealersPerRequestMin", FieldOverride.set(0))))
                .hasMessage("rfqDealersPerRequestMin must be 1 or more: 0");
        assertThat(problem(with(NO_CHANGE, "rfqDealersPerRequestMax", FieldOverride.set(0))))
                .hasMessage("rfqDealersPerRequestMax must be 1 or more: 0");
        assertThat(problem(with(NO_CHANGE, "rfqAnonymousMinDealers", FieldOverride.set(0))))
                .hasMessage("rfqAnonymizationMinDealers must be 1 or more: 0");

        assertThat(problem(with(NO_CHANGE, "rfqMinDealers", FieldOverride.set(2)))).isNull();
        assertThat(problem(with(NO_CHANGE, "contractMultiplier", FieldOverride.set(1L)))).isNull();
        assertThat(problem(with(NO_CHANGE, "rfqMinQuoteSize", FieldOverride.set(0L)))).isNull();
        // Clearing goes back to the group's value, which is not checked here.
        assertThat(problem(with(NO_CHANGE, "rfqMinDealers", FieldOverride.clear()))).isNull();
        assertThat(problem(with(NO_CHANGE, "contractMultiplier", FieldOverride.clear()))).isNull();
        assertThat(problem(with(NO_CHANGE, "rfqMinQuoteSize", FieldOverride.clear()))).isNull();
    }

    @Test
    @DisplayName("a new reference is checked; clearing it or keeping its own security id is not refused")
    void reference() {
        assertThat(problem(with(NO_CHANGE, "reference", FieldOverride.set(cusip("912810TM0")))))
                .hasMessage("reference: security-id 912810TM0 already identifies instrument TWO");
        assertThat(problem(with(NO_CHANGE, "reference", FieldOverride.set(cusip("91282CJL6"))))).isNull();
        assertThat(problem(with(NO_CHANGE, "reference", FieldOverride.clear()))).isNull();
    }

    @Test
    @DisplayName("applyUpdate replaces the fields the update sets and keeps the others")
    void applyUpdate() {
        Instrument existing = svc.findInstrument(1).orElseThrow();
        InstrumentUpdate update = new InstrumentUpdate(2L, 3L, 4L, 5L, 6L, TradingMode.RFQ, 7L, 8L, true,
                "LAST_TRADE", 9, 10L, "G", FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep());

        Instrument all = InMemoryInstrumentService.applyUpdate(existing, update, 42L);
        assertThat(all.tickSize()).isEqualTo(2L);
        assertThat(all.minPrice()).isEqualTo(3L);
        assertThat(all.maxPrice()).isEqualTo(4L);
        assertThat(all.lotSize()).isEqualTo(5L);
        assertThat(all.maxOrderSize()).isEqualTo(6L);
        assertThat(all.tradingMode()).isEqualTo(TradingMode.RFQ);
        assertThat(all.minQty()).isEqualTo(7L);
        assertThat(all.maxQty()).isEqualTo(8L);
        assertThat(all.priceBandEnabled()).isTrue();
        assertThat(all.priceBandReference()).isEqualTo("LAST_TRADE");
        assertThat(all.priceBandWidthBps()).isEqualTo(9);
        assertThat(all.minDisplayQty()).isEqualTo(10L);
        assertThat(all.groupId()).isEqualTo("G");
        assertThat(all.updatedAtNanos()).isEqualTo(42L);

        Instrument none = InMemoryInstrumentService.applyUpdate(existing, NO_CHANGE, 43L);
        assertThat(none).isEqualTo(new Instrument(existing.id(), existing.symbol(), existing.tickSize(),
                existing.minPrice(), existing.maxPrice(), existing.lotSize(), existing.maxOrderSize(),
                existing.tradingMode(), existing.minQty(), existing.maxQty(), existing.priceBandEnabled(),
                existing.priceBandReference(), existing.priceBandWidthBps(), existing.minDisplayQty(),
                existing.halted(), existing.suspended(), existing.groupId(), existing.createdAtNanos(), 43L,
                existing.configOverrides(), existing.reference()));
        assertThat(none.priceBandReference()).isNull();
    }

    private Throwable problem(final InstrumentUpdate update) {
        return svc.validateUpdateInstrument(1, update, ADMIN, "r");
    }
}
