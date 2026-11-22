/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.refdata;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Set;
import java.util.concurrent.ExecutionException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.InstrumentUpdate;
import com.soliscode.market.api.NewInstrumentRequest;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SecurityIdSource;
import com.soliscode.market.api.TradingMode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Feature 041 (T-0294): instruments found by SecurityID, and their reference data validated.
@Tag("unit")
class InMemoryInstrumentServiceReferenceTest {

    private static final Principal ADMIN = new Principal("ops", Set.of("VENUE_OPERATOR"), null);

    private final InMemoryInstrumentService svc = new InMemoryInstrumentService();

    private static InstrumentReference cusip(final String id) {
        return new InstrumentReference("TNOTE", id, SecurityIdSource.CUSIP, new BigDecimal("4.5"),
                LocalDate.of(2033, 11, 15), null, "USD");
    }

    private static NewInstrumentRequest request(final int id, final String symbol,
            final InstrumentReference reference) {
        return new NewInstrumentRequest(id, symbol, 3_906_250L, 0L, 0L, 1L, 0L, TradingMode.ORDER, 1L, 0L,
                false, null, 0, 0L, null, reference);
    }

    private static InstrumentUpdate referenceUpdate(final FieldOverride<InstrumentReference> reference) {
        return new InstrumentUpdate(null, null, null, null, null, null, null, null, null, null, null, null, null,
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), reference);
    }

    @Test
    @DisplayName("an instrument created with a cusip is found by it")
    void anInstrumentCreatedWithACusipIsFoundByIt() throws Exception {
        svc.createInstrument(request(10, "UST10Y", cusip("91282CJL6")), ADMIN, "list").get();

        assertThat(svc.findInstrumentBySecurityId(SecurityIdSource.CUSIP, "91282CJL6"))
                .hasValueSatisfying(i -> assertThat(i.symbol()).isEqualTo("UST10Y"));
        assertThat(svc.findInstrumentBySecurityId(SecurityIdSource.ISIN, "91282CJL6")).as("another scheme")
                .isEmpty();
        assertThat(svc.findInstrument(10).orElseThrow().tickSize()).isEqualTo(3_906_250L);
    }

    @Test
    @DisplayName("changing or clearing the cusip moves or drops the index entry")
    void changingOrClearingTheCusipMovesOrDropsTheIndexEntry() throws Exception {
        svc.createInstrument(request(10, "UST10Y", cusip("91282CJL6")), ADMIN, "list").get();

        svc.updateInstrument(10, referenceUpdate(FieldOverride.set(cusip("912810TM0"))), ADMIN, "reissue").get();
        assertThat(svc.findInstrumentBySecurityId(SecurityIdSource.CUSIP, "91282CJL6")).isEmpty();
        assertThat(svc.findInstrumentBySecurityId(SecurityIdSource.CUSIP, "912810TM0")).isPresent();

        svc.updateInstrument(10, referenceUpdate(FieldOverride.set(InstrumentReference.NONE)), ADMIN, "clear").get();
        assertThat(svc.findInstrumentBySecurityId(SecurityIdSource.CUSIP, "912810TM0")).isEmpty();
        assertThat(svc.findInstrument(10).orElseThrow().reference().isEmpty()).isTrue();
    }

    @Test
    @DisplayName("an update without a reference keeps it")
    void anUpdateWithoutAReferenceKeepsIt() throws Exception {
        svc.createInstrument(request(10, "UST10Y", cusip("91282CJL6")), ADMIN, "list").get();
        svc.updateInstrument(10, new InstrumentUpdate(PriceScale.parse("0.0078125"), null, null, null, null, null,
                null, null, null, null, null, null, null), ADMIN, "tick").get();
        assertThat(svc.findInstrument(10).orElseThrow().reference().securityId()).isEqualTo("91282CJL6");
    }

    @Test
    @DisplayName("an invalid reference or a cusip another instrument has is refused")
    void anInvalidReferenceOrACusipAnotherInstrumentHasIsRefused() throws Exception {
        assertThatThrownBy(() -> svc.createInstrument(request(10, "UST10Y", cusip("91282CJL7")), ADMIN, "x").get())
                .isInstanceOf(ExecutionException.class)
                .hasMessageContaining("reference: security-id 91282CJL7 has the wrong check digit");

        svc.createInstrument(request(10, "UST10Y", cusip("91282CJL6")), ADMIN, "list").get();
        assertThatThrownBy(() -> svc.createInstrument(request(11, "UST10Y-2", cusip("91282CJL6")), ADMIN, "x").get())
                .hasMessageContaining("security-id 91282CJL6 already identifies instrument UST10Y");

        svc.createInstrument(request(11, "UST30Y", cusip("912810TM0")), ADMIN, "list").get();
        assertThatThrownBy(() -> svc.updateInstrument(11, referenceUpdate(FieldOverride.set(cusip("91282CJL6"))),
                ADMIN, "x").get()).hasMessageContaining("already identifies instrument UST10Y");
        svc.updateInstrument(10, referenceUpdate(FieldOverride.set(cusip("91282CJL6"))), ADMIN, "same id, itself")
                .get();
    }
}
