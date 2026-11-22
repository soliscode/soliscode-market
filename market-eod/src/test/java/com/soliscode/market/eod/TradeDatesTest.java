/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.time.LocalDate;
import java.util.TreeMap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0246 — a fill's trade date is the business date whose cut closed it out.
@Tag("unit")
class TradeDatesTest {

    private static final LocalDate MONDAY = LocalDate.of(2026, 1, 5);

    @Test
    @DisplayName("an event belongs to the first cut at or after it and to the open date after every cut")
    void anEventBelongsToTheFirstCutAtOrAfterItAndToTheOpenDateAfterEveryCut() {
        TreeMap<LocalDate, Long> cuts = new TreeMap<>();
        cuts.put(MONDAY, 10L);
        cuts.put(MONDAY.plusDays(1), 10L);
        cuts.put(MONDAY.plusDays(2), 25L);
        TradeDates dates = TradeDates.of(cuts, MONDAY.plusDays(3));

        assertThat(dates.dateOf(1L)).isEqualTo(MONDAY);
        assertThat(dates.dateOf(10L)).isEqualTo(MONDAY);
        assertThat(dates.dateOf(11L)).isEqualTo(MONDAY.plusDays(2));
        assertThat(dates.dateOf(25L)).isEqualTo(MONDAY.plusDays(2));
        assertThat(dates.dateOf(26L)).isEqualTo(MONDAY.plusDays(3));
        assertThat(dates.yyyymmddOf(26L)).isEqualTo(20260108L);
    }

    @Test
    @DisplayName("with no cut every event is of the open date")
    void withNoCutEveryEventIsOfTheOpenDate() {
        TradeDates dates = TradeDates.of(new TreeMap<>(), MONDAY);

        assertThat(dates.dateOf(1L)).isEqualTo(MONDAY);
        assertThat(dates.yyyymmddOf(Long.MAX_VALUE)).isEqualTo(20260105L);
    }
}
