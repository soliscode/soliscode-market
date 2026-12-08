/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Loads per-instrument RFQ dealer lists, as the dealers' CompIDs.
///
/// Supports two sources:
///
///   - **YAML** — called by `RfqConfiguration` at startup from `market.instruments[].rfq.dealers` (list of
///       TargetCompIDs).
///   - **JDBC** — called when `market.config.source=JDBC`, reading from a `rfq_dealer_allowlist` table with
///       columns `instrument_id INT` and `dealer_comp_id VARCHAR`.
///
/// ADR 065 (T-0310): an instrument's list travels in each QuoteRequest's entry as the dealers' CompIDs,
/// which the RFQ engine numbers from the logons in its log; no dealer id is given here.
///
/// Thread safety: load methods are called once at startup before any session threads start; the lists
/// built are not changed after.
public final class DealerListLoader {

    private static final Logger LOG = LoggerFactory.getLogger(DealerListLoader.class);

    private final SessionRegistry sessionRegistry;
    private final Map<Integer, List<String>> instrumentDealerMap = new HashMap<>();

    /// Creates a loader backed by the given participant registry.
    ///
    /// @param sessionRegistryArg registry used to validate dealer CompIDs
    public DealerListLoader(final SessionRegistry sessionRegistryArg) {
        this.sessionRegistry = sessionRegistryArg;
    }

    /// Registers a dealer CompID for an instrument. A CompID the registry does not know is left out.
    ///
    /// @param instrumentId the instrument to associate the dealer with
    /// @param dealerCompId the dealer's TargetCompID from config
    public void addDealer(final int instrumentId, final String dealerCompId) {
        if (sessionRegistry.findByTargetCompId(dealerCompId) == null) {
            LOG.warn("DealerListLoader: unknown dealer CompID '{}' for instrumentId={}",
                     dealerCompId, instrumentId);
            return;
        }
        List<String> dealers = instrumentDealerMap.computeIfAbsent(instrumentId, k -> new ArrayList<>());
        if (!dealers.contains(dealerCompId)) {
            dealers.add(dealerCompId);
        }
    }

    /// Loads dealer lists from JDBC.
    ///
    /// @param conn the JDBC connection to read from
    /// @throws SQLException if the query fails
    public void loadFromJdbc(final Connection conn) throws SQLException {
        String sql = "SELECT instrument_id, dealer_comp_id FROM rfq_dealer_allowlist";
        try (PreparedStatement ps = conn.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                int instrumentId = rs.getInt("instrument_id");
                String dealerCompId = rs.getString("dealer_comp_id");
                addDealer(instrumentId, dealerCompId);
            }
        }
        LOG.info("DealerListLoader: loaded {} instrument-dealer mappings from JDBC",
                instrumentDealerMap.values().stream().mapToInt(List::size).sum());
    }

    /// Returns the per-instrument dealer lists (instrumentId to the dealers' CompIDs, in the order added).
    ///
    /// @return an unmodifiable copy of the lists
    public Map<Integer, List<String>> buildInstrumentDealerMap() {
        Map<Integer, List<String>> map = new HashMap<>();
        for (final var entry : instrumentDealerMap.entrySet()) {
            map.put(entry.getKey(), List.copyOf(entry.getValue()));
        }
        return Map.copyOf(map);
    }
}
