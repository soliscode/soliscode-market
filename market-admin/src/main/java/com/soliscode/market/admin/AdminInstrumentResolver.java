package com.soliscode.market.admin;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/// Symbol-to-instrumentId lookup and validation.
///
/// Resolves instrument symbols to IDs and vice versa. Loaded from
/// instrument configuration at startup. Immutable after construction.
///
/// Thread safety: shared-read — immutable after construction.
public class AdminInstrumentResolver {

    private final Map<String, Integer> symbolToId;
    private final Map<Integer, String> idToSymbol;

    /// Constructs the resolver from a list of (symbol, instrumentId) pairs.
    ///
    /// @param instruments list of instrument entries; each entry provides symbol and id
    public AdminInstrumentResolver(final List<InstrumentEntry> instruments) {
        symbolToId = new HashMap<>(instruments.size() * 2);
        idToSymbol = new HashMap<>(instruments.size() * 2);
        for (InstrumentEntry entry : instruments) {
            symbolToId.put(entry.symbol(), entry.instrumentId());
            idToSymbol.put(entry.instrumentId(), entry.symbol());
        }
    }

    /// Resolves a symbol string to its instrumentId.
    ///
    /// @param symbol the instrument symbol (e.g. "AAPL")
    ///
    /// @return the instrumentId
    /// @throws InstrumentNotFoundException if the symbol is not known
    public int resolveSymbol(final String symbol) {
        Integer id = symbolToId.get(symbol);
        if (id == null) {
            throw new InstrumentNotFoundException("Unknown instrument symbol: " + symbol);
        }
        return id;
    }

    /// Resolves an instrumentId to its symbol string.
    ///
    /// @param instrumentId the integer instrument ID
    ///
    /// @return the symbol string
    /// @throws InstrumentNotFoundException if the ID is not known
    public String resolveId(final int instrumentId) {
        String symbol = idToSymbol.get(instrumentId);
        if (symbol == null) {
            throw new InstrumentNotFoundException("Unknown instrumentId: " + instrumentId);
        }
        return symbol;
    }

    /// Returns true if the given symbol is known.
    ///
    /// @param symbol the instrument symbol to check
    /// @return true if the symbol maps to a known instrument
    public boolean isKnownSymbol(final String symbol) {
        return symbolToId.containsKey(symbol);
    }

    /// Simple instrument entry for construction.
    ///
    /// @param symbol the instrument symbol
    /// @param instrumentId the integer instrument ID
    public record InstrumentEntry(String symbol, int instrumentId) {}
}
