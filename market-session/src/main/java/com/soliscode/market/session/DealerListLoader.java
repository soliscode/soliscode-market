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
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Loads per-instrument dealer allowlists for the RFQ engine.
///
/// Supports two sources:
///
///   - **YAML** — called by `RfqConfiguration` at startup from
///       `market.instruments[].rfq.dealers` (list of TargetCompIDs).
///       CompIDs are resolved to integer session IDs via
///       `SessionRegistry`.
///   - **JDBC** — called when `market.config.source=JDBC`, reading
///       from a `rfq_dealer_allowlist` table with columns
///       `instrument_id INT` and `dealer_comp_id VARCHAR`.
///
///
/// The resulting `DealerRouter` maps instrumentId to an array of
/// eligible dealer session IDs.
///
/// Thread safety: load methods are called once at startup before any
/// session threads start. The resulting `DealerRouter` is immutable
/// after construction.
public final class DealerListLoader {

    /// Dealer IDs start above 0x10000000 (268 million) to avoid collision with
    /// integer session IDs, which are 16-bit values allocated by `MarketAcceptor`.
    public static final int DEALER_ID_BASE = 0x10000000;

    private static final Logger LOG = LoggerFactory.getLogger(DealerListLoader.class);

    private final SessionRegistry sessionRegistry;
    private final Map<Integer, List<Integer>> instrumentDealerMap = new HashMap<>();
    private final List<Integer> allDealers = new ArrayList<>();

    /// Per-session dealer ID: maps TargetCompID → stable integer dealer ID.
    /// Assigned sequentially; independent of firmId so two dealers in the same
    /// firm get different IDs. Shared with `MarketAcceptor` so logon/logoff
    /// updates in `idToFixSession` route RFQ broadcasts to the correct session.
    private final Map<String, Integer> compIdToDealerId;

    /// Creates a loader backed by the given participant registry, writing dealer
    /// IDs to the provided shared map.
    ///
    /// @param sessionRegistryArg registry used to validate dealer CompIDs
    /// @param compIdToDealerIdArg shared map written by this loader and read by
    ///     `MarketAcceptor` to route RFQ broadcasts at logon time
    public DealerListLoader(final SessionRegistry sessionRegistryArg,
                            final Map<String, Integer> compIdToDealerIdArg) {
        this.sessionRegistry = sessionRegistryArg;
        this.compIdToDealerId = compIdToDealerIdArg;
    }

    /// Registers a dealer CompID for an instrument from the YAML config.
    /// The CompID is resolved to an integer session ID at logon time; for
    /// startup loading we store the CompID and resolve lazily.
    ///
    /// For simplicity in this phase, we store the dealer's firm ID
    /// (from `SessionRegistry`) as the session ID placeholder.
    /// The real session ID is assigned at logon and may differ; the
    /// `DealerRouter` will be refreshed when sessions log on.
    ///
    /// @param instrumentId the instrument to associate the dealer with
    /// @param dealerCompId the dealer's TargetCompID from config
    public void addDealer(final int instrumentId, final String dealerCompId) {
        if (sessionRegistry.findByTargetCompId(dealerCompId) == null) {
            LOG.warn("DealerListLoader: unknown dealer CompID '{}' for instrumentId={}",
                     dealerCompId, instrumentId);
            return;
        }
        // Assign a unique dealer ID per CompID, independent of firmId.
        // Two dealers in the same firm get different IDs so RfqResponsePoller
        // can route broadcasts to the correct individual session.
        int dealerId = dealerIdFor(compIdToDealerId, dealerCompId);
        instrumentDealerMap.computeIfAbsent(instrumentId, k -> new ArrayList<>())
                .add(dealerId);
        if (!allDealers.contains(dealerId)) {
            allDealers.add(dealerId);
        }
    }

    /// T-0304: the stable dealer id of `dealerCompId`, assigned on first use. Ids are never
    /// reassigned or forgotten, so the loader, the order-entry acceptor (at a dealer's logon) and the
    /// RFQ dealer lists (resolved when each RFQ opens) agree on every dealer's id. Thread-safe: any
    /// thread may assign.
    ///
    /// @param compIdToDealerIdArg the venue's shared CompID-to-dealer-id map
    /// @param dealerCompId the dealer's CompID
    /// @return its dealer id
    public static int dealerIdFor(final Map<String, Integer> compIdToDealerIdArg, final String dealerCompId) {
        Integer id = compIdToDealerIdArg.get(dealerCompId);
        if (id != null) {
            return id;
        }
        synchronized (compIdToDealerIdArg) {
            id = compIdToDealerIdArg.get(dealerCompId);
            if (id == null) {
                // Ids are only ever added, so the map's size numbers them uniquely.
                id = DEALER_ID_BASE + compIdToDealerIdArg.size();
                compIdToDealerIdArg.put(dealerCompId, id);
            }
            return id;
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

    /// Returns the per-instrument dealer map (instrumentId to dealer session IDs).
    /// Used by `RfqConfiguration` to construct a `DealerRouter`.
    ///
    /// @return map from instrumentId to array of dealer session IDs
    public Map<Integer, int[]> buildInstrumentDealerMap() {
        Map<Integer, int[]> map = new HashMap<>();
        for (final var entry : instrumentDealerMap.entrySet()) {
            map.put(entry.getKey(), entry.getValue().stream().mapToInt(Integer::intValue).toArray());
        }
        return map;
    }

    /// Returns all known dealer session IDs as a flat array (fallback for
    /// instruments with no per-instrument allowlist).
    ///
    /// @return array of all dealer session IDs
    public int[] buildAllDealers() {
        return allDealers.stream().mapToInt(Integer::intValue).toArray();
    }

    /// Returns the mapping from dealer TargetCompID to stable dealer ID.
    /// Used by `MarketAcceptor` to maintain dealer entries in `idToFixSession`
    /// so `RfqResponsePoller` can route broadcasts to the correct session.
    ///
    /// @return unmodifiable view of the compId → dealerId map
    public Map<String, Integer> compIdToDealerId() {
        return Collections.unmodifiableMap(compIdToDealerId);
    }
}
