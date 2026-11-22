/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 041: the default [InstrumentService#findInstrumentBySecurityId] scans every instrument for
/// the one a SecurityID and its source name.
@Tag("unit")
class InstrumentServiceSecurityIdTest {

    private static Instrument instrument(final int id, final InstrumentReference reference) {
        return new Instrument(id, "SYM" + id, PriceScale.UNIT, 0L, 0L, 1L, 0L, TradingMode.ORDER, 1L, 0L,
                false, null, 0, 0L, false, false, "DEFAULT", 0L, 0L, InstrumentConfigOverrides.NONE, reference);
    }

    private static InstrumentReference ref(final String securityId, final SecurityIdSource source) {
        return new InstrumentReference("TNOTE", securityId, source, BigDecimal.ONE, LocalDate.of(2033, 1, 1),
                LocalDate.of(2023, 1, 1), "USD");
    }

    /// A service holding `instruments`, with only its default methods and [InstrumentService#allInstruments].
    private static InstrumentService serviceOf(final List<Instrument> instruments) {
        InvocationHandler handler = (proxy, method, args) -> {
            if (method.isDefault()) {
                return InvocationHandler.invokeDefault(proxy, method, args);
            }
            if (method.getName().equals("allInstruments")) {
                return instruments;
            }
            throw new UnsupportedOperationException(method.getName());
        };
        return (InstrumentService) Proxy.newProxyInstance(InstrumentService.class.getClassLoader(),
                new Class<?>[] {InstrumentService.class}, handler);
    }

    @Test
    @DisplayName("the instrument whose id and source both match is found")
    void theInstrumentWhoseIdAndSourceBothMatchIsFound() {
        Instrument noRef = instrument(1, InstrumentReference.NONE);
        Instrument cusip = instrument(2, ref("91282CJL6", SecurityIdSource.CUSIP));
        Instrument ric = instrument(3, ref("91282CJL6", SecurityIdSource.RIC));
        InstrumentService service = serviceOf(List.of(noRef, cusip, ric));

        assertThat(service.findInstrumentBySecurityId(SecurityIdSource.RIC, "91282CJL6")).contains(ric);
        assertThat(service.findInstrumentBySecurityId(SecurityIdSource.CUSIP, "91282CJL6")).contains(cusip);
    }

    @Test
    @DisplayName("an id no instrument holds under that source finds nothing")
    void anIdNoInstrumentHoldsFindsNothing() {
        InstrumentService service = serviceOf(List.of(instrument(2, ref("91282CJL6", SecurityIdSource.CUSIP))));
        assertThat(service.findInstrumentBySecurityId(SecurityIdSource.CUSIP, "912828ZT6")).isEmpty();
        assertThat(service.findInstrumentBySecurityId(SecurityIdSource.ISIN, "91282CJL6")).isEmpty();
    }
}
