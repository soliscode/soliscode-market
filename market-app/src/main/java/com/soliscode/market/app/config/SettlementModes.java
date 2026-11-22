/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.jspecify.annotations.Nullable;

/// T-0253 (Feature 029 Rules EOD-5, EOD-13) — how each instrument is settled: `EOD_BATCH` (the
/// default; its fills are in the settlement file of the date they traded) or `CONTINUOUS` (in
/// the file of the date they mature). The venue's mode is `market.eod.settlement-mode`; an
/// instrument may override it with `market.instruments[*].eod.settlement-mode`.
public final class SettlementModes {

    /// The keys of the continuous settlement scan T-0253 retired: a `CONTINUOUS` instrument's
    /// fills are in the end-of-day settlement file of the date they mature.
    public static final List<String> RETIRED_KEYS = List.of(
            "market.eod.continuous-settlement-enabled", "market.eod.continuous-settlement-interval-ms");

    private SettlementModes() {
    }

    /// A settlement mode.
    public enum Mode {
        /// The fills of a business date are settled in that date's file.
        EOD_BATCH,
        /// Each fill is settled in the file of the date it matures (trade date plus lag).
        CONTINUOUS
    }

    /// The instruments settled `CONTINUOUS`: those whose own mode, or failing that the venue's,
    /// is `CONTINUOUS`.
    ///
    /// @param venueMode `market.eod.settlement-mode`, or `null` for the default
    /// @param instruments the instrument catalog
    /// @return their ids
    /// @throws IllegalStateException if a mode is neither `EOD_BATCH` nor `CONTINUOUS`, naming its key
    public static Set<Integer> continuousInstruments(final @Nullable String venueMode,
            final InstrumentsProperties instruments) {
        Mode venue = parse(venueMode, "market.eod.settlement-mode");
        Set<Integer> continuous = new HashSet<>();
        if (instruments.instruments() == null) {
            return continuous;
        }
        for (final InstrumentsProperties.InstrumentConfig cfg : instruments.instruments()) {
            Mode own = cfg.eod() == null ? null
                    : parse(cfg.eod().settlementMode(), "market.instruments[" + cfg.symbol() + "].eod.settlement-mode");
            Mode mode = own != null ? own : venue != null ? venue : Mode.EOD_BATCH;
            if (mode == Mode.CONTINUOUS) {
                continuous.add(cfg.id());
            }
        }
        return continuous;
    }

    private static @Nullable Mode parse(final @Nullable String value, final String key) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Mode.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (final IllegalArgumentException e) {
            throw new IllegalStateException(key + ": '" + value + "' is not EOD_BATCH or CONTINUOUS", e);
        }
    }
}
