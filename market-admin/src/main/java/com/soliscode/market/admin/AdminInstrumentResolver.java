/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin;

import java.util.Collection;
import java.util.List;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

/// Symbol-to-instrumentId lookup and validation.
///
/// Resolves instrument symbols to IDs and vice versa against a live instrument source, so
/// instruments seeded after this resolver is built, or created at runtime, resolve too. (T-0190: a
/// startup snapshot of the instrument service could be taken before the boot seed ran, leaving every
/// symbol route 404 on Topology B.)
///
/// Thread safety: as thread-safe as the instrument source.
public class AdminInstrumentResolver {

    private final Supplier<? extends Collection<InstrumentEntry>> instruments;

    /// Constructs the resolver from a fixed list of (symbol, instrumentId) pairs.
    ///
    /// @param instrumentsArg list of instrument entries; each entry provides symbol and id
    public AdminInstrumentResolver(final List<InstrumentEntry> instrumentsArg) {
        List<InstrumentEntry> fixed = List.copyOf(instrumentsArg);
        this.instruments = () -> fixed;
    }

    /// Constructs the resolver over a live instrument source, read on every lookup.
    ///
    /// @param instrumentsArg supplies the current instrument entries
    public AdminInstrumentResolver(final Supplier<? extends Collection<InstrumentEntry>> instrumentsArg) {
        this.instruments = instrumentsArg;
    }

    /// Resolves a symbol string to its instrumentId.
    ///
    /// @param symbol the instrument symbol (e.g. "AAPL")
    ///
    /// @return the instrumentId
    /// @throws InstrumentNotFoundException if the symbol is not known
    public int resolveSymbol(final String symbol) {
        InstrumentEntry entry = bySymbol(symbol);
        if (entry == null) {
            throw new InstrumentNotFoundException("Unknown instrument symbol: " + symbol);
        }
        return entry.instrumentId();
    }

    /// Resolves an instrumentId to its symbol string.
    ///
    /// @param instrumentId the integer instrument ID
    ///
    /// @return the symbol string
    /// @throws InstrumentNotFoundException if the ID is not known
    public String resolveId(final int instrumentId) {
        for (final InstrumentEntry entry : instruments.get()) {
            if (entry.instrumentId() == instrumentId) {
                return entry.symbol();
            }
        }
        throw new InstrumentNotFoundException("Unknown instrumentId: " + instrumentId);
    }

    /// Returns true if the given symbol is known.
    ///
    /// @param symbol the instrument symbol to check
    /// @return true if the symbol maps to a known instrument
    public boolean isKnownSymbol(final String symbol) {
        return bySymbol(symbol) != null;
    }

    private @Nullable InstrumentEntry bySymbol(final String symbol) {
        for (final InstrumentEntry entry : instruments.get()) {
            if (entry.symbol().equals(symbol)) {
                return entry;
            }
        }
        return null;
    }

    /// Simple instrument entry for construction.
    ///
    /// @param symbol the instrument symbol
    /// @param instrumentId the integer instrument ID
    public record InstrumentEntry(String symbol, int instrumentId) {}
}
